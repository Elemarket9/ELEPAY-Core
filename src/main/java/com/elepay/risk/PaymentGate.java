package com.elepay.risk;

import com.elepay.common.ApiException;
import com.elepay.common.SettingValues;
import com.elepay.common.VerificationDelivery;
import com.elepay.common.VerifiedPhone;
import com.elepay.identity.Actor;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * The one place that acts on a risk decision before money moves. It lets a payment go, refuses it, or asks the payer
 * for a code sent to their own phone. Whatever it stops is recorded after the payment has rolled back.
 */
@Service
public class PaymentGate {
    /** The client sends the confirmed check here when it repeats the payment. */
    public static final String CHECK_HEADER = "X-Elepay-Check";
    private static final Logger log = LoggerFactory.getLogger(PaymentGate.class);
    private static final Pattern VELOCITY = Pattern.compile("Exceeded (\\S+) (transaction count|cumulative amount) limit \\((\\d+)\\)");
    private static final int MAX_CODES_PER_HOUR = 5;

    private final RiskEngineService engine;
    private final RuleEngineService rules;
    private final StepUpAuthService checks;
    private final VerificationDelivery delivery;
    private final List<VerifiedPhone> phones;
    private final SettingValues settings;
    private final TransactionTemplate afterwards;

    @Autowired
    PaymentGate(RiskEngineService engine, RuleEngineService rules, StepUpAuthService checks, VerificationDelivery delivery,
                List<VerifiedPhone> phones, com.elepay.common.PlatformSettings settings, PlatformTransactionManager tm) {
        this.engine = engine;
        this.rules = rules;
        this.checks = checks;
        this.delivery = delivery;
        this.phones = phones;
        this.settings = settings;
        this.afterwards = new TransactionTemplate(tm);
        this.afterwards.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * Returns only if the payment may go ahead.
     *
     * @param payer who is acting: a wallet customer's or staff member's subject when they asked for this themselves
     * @param boundTo everything else that must not change between the code and the payment, such as the recipients
     * @param approved a second person has already approved this exact payment
     */
    @Transactional
    public void admit(RiskEngineService.AssessmentRequest request, String payer, String boundTo, boolean approved) {
        var assessment = engine.assessPayment(request);
        if (approved) return;
        if (assessment.decision() == RiskDecision.REJECT) {
            String reason = reason(assessment);
            record(assessment, request, reason, null);
            throw new PaymentStopped("WALLET_TRANSFER".equals(request.actionType()) ? HttpStatus.FORBIDDEN : HttpStatus.CONFLICT,
                    "risk_blocked", assessment.velocityResult().allowed()
                            ? "We could not allow this payment. Contact support if you need help."
                            : "This goes over a payment limit: " + reason + ". Send less, or try again later.", Map.of());
        }
        if (assessment.decision() == RiskDecision.STEP_UP && settings.getFlag(RiskSettings.EXTRA_CHECK)) {
            rules.noteExtraCheck(assessment.evaluationId(), requireCheck(assessment, request, payer, boundTo));
        }
    }

    /** How the extra check was met. Stops the payment when the payer still has to enter a code. */
    private String requireCheck(RiskEngineService.ComprehensiveRiskAssessment assessment,
                                RiskEngineService.AssessmentRequest request, String payer, String boundTo) {
        String action = request.actionType();
        // The payer approves these on their own phone or with their bank, which is a stronger check than our code.
        if (action.startsWith("CHECKOUT_") && !"CHECKOUT_WALLET".equals(action)) return "approved with the payer's network or bank";
        Actor actor = Actor.optional().orElse(null);
        if (actor == null) return "PIN entered on the payer's phone, or an automatic payment";
        if (actor.isApiKey()) return "API key";
        if (payer == null || !payer.equals(actor.subject())) return "automatic payment";

        boolean wallet = !action.equals("PAYOUT") || !request.actorId().startsWith("merchant:");
        String phone = phones.stream().map(p -> p.verifiedPhone(payer, wallet)).flatMap(Optional::stream).findFirst().orElse(null);
        if (phone == null) return "company sign-in"; // An outside identity provider checked this person.

        var payload = new StepUpAuthService.ActionPayload(payer, action, boundTo, request.amountMinorUnits(), request.currency(), null);
        String token = suppliedToken();
        if (token != null && checks.use(token, payload)) return "code entered from " + VerificationDelivery.maskPhone(phone);
        if (checks.recentlyIssued(payer) >= MAX_CODES_PER_HOUR) {
            record(assessment, request, "Asked for too many codes in an hour", null);
            throw new PaymentStopped(HttpStatus.TOO_MANY_REQUESTS, "too_many_codes",
                    "You have asked for too many codes. Try again in an hour.", Map.of());
        }
        var check = checks.prepare(payload);
        record(assessment, request, "Waiting for the payer to enter a code", () -> {
            checks.save(check);
            // Sent once the check is saved, and naming the amount so a stolen code is easy to notice.
            delivery.sendSms(phone, "payment of GHS " + java.math.BigDecimal.valueOf(request.amountMinorUnits(), 2), check.code());
        });
        throw new PaymentStopped(HttpStatus.FORBIDDEN, "verification_required",
                "Enter the code we sent to your phone to finish this payment.",
                Map.of("check", check.token(), "phone", VerificationDelivery.maskPhone(phone)));
    }

    private static String suppliedToken() {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes web)) return null;
        String token = web.getRequest().getHeader(CHECK_HEADER);
        return token == null || token.isBlank() || token.length() > 100 ? null : token.trim();
    }

    /** Runs after the payment's transaction is over, because everything written inside it is about to be undone. */
    private void record(RiskEngineService.ComprehensiveRiskAssessment assessment, RiskEngineService.AssessmentRequest request,
                        String reason, Runnable also) {
        Runnable work = () -> {
            try {
                afterwards.executeWithoutResult(s -> {
                    rules.saveStopped(assessment.ruleEvaluation(), request, reason);
                    if (also != null) also.run();
                });
            } catch (RuntimeException e) {
                log.error("Could not record stopped payment {}: {}", request.referenceId(), e.toString());
            }
        };
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) { work.run(); }
        });
    }

    /** In words support can read to a customer. */
    static String reason(RiskEngineService.ComprehensiveRiskAssessment a) {
        if (!a.velocityResult().allowed()) {
            var m = VELOCITY.matcher(String.valueOf(a.velocityResult().violationReason()));
            if (m.find()) {
                String window = switch (m.group(1)) { case "1-hour" -> "one hour"; case "24-hour" -> "24 hours"; default -> "7 days"; };
                return m.group(2).startsWith("transaction") ? "more than " + m.group(3) + " payments in " + window
                        : "more than GHS " + java.math.BigDecimal.valueOf(Long.parseLong(m.group(3)), 2) + " in " + window;
            }
        }
        return a.ruleEvaluation().triggeredRules().stream()
                .filter(r -> r.overrideDecision() == RiskDecision.REJECT).map(RuleEngineService.RuleHit::ruleName)
                .findFirst().orElse("several warning signs together");
    }
}
