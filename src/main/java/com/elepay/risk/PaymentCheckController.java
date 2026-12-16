package com.elepay.risk;

import com.elepay.common.ApiException;
import com.elepay.identity.Actor;
import com.elepay.identity.Duty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

/** The payer confirms the code they were sent; support sees why a payment did not go through. */
@RestController
class PaymentCheckController {
    private final StepUpAuthService checks;
    private final RuleEngineService rules;

    PaymentCheckController(StepUpAuthService checks, RuleEngineService rules) {
        this.checks = checks;
        this.rules = rules;
    }

    record CodeRequest(@NotBlank @Size(max = 10) String code) {}

    @PostMapping("/v1/payment-checks/{token}/confirm")
    Map<String, Boolean> confirmPaymentCheck(@PathVariable String token, @Valid @RequestBody CodeRequest request) {
        Actor actor = Actor.current();
        actor.requireUser();
        var result = checks.confirm(token, request.code().trim(), actor.subject());
        if (!result.verified()) throw ApiException.badRequest("wrong_code", result.reason());
        return Map.of("confirmed", true);
    }

    /** A customer's or merchant's recent payments that were refused or needed an extra check. */
    @GetMapping("/v1/ops/payment-stops")
    List<RuleEngineService.RecordedDecision> paymentStops(@RequestParam(required = false) UUID customerId,
                                                          @RequestParam(required = false) String phone,
                                                          @RequestParam(required = false) UUID merchantId) {
        Actor actor = Actor.current();
        List<String> actors = new ArrayList<>();
        if (merchantId != null) {
            actor.require(Duty.VIEW_MERCHANT_MONEY);
            actors.add("merchant:" + merchantId);
        } else if (customerId != null) {
            actor.require(Duty.SUPPORT, Duty.VIEW_RISK);
            actors.add(customerId.toString());
            if (phone != null && phone.matches("233[0-9]{9}")) actors.add(phone); // Checkouts know payers by number.
        } else {
            throw ApiException.badRequest("missing_subject", "Give a customer or a merchant");
        }
        return rules.recentConcerns(actors);
    }
}
