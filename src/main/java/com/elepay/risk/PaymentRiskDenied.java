package com.elepay.risk;

import com.elepay.common.ApiException;
import com.elepay.common.Idempotency;
import org.springframework.http.HttpStatus;

/** Transfers a bounded denial summary across the rolled-back payment transaction. */
final class PaymentRiskDenied extends ApiException {
    private final RiskDecision decision;
    private final String action;
    private final String subject;
    private final String reference;
    private final long amount;

    PaymentRiskDenied(RiskEngineService.AssessmentRequest request, RiskDecision decision) {
        super(decision == RiskDecision.REJECT && "WALLET_TRANSFER".equals(request.actionType())
                        ? HttpStatus.FORBIDDEN : HttpStatus.CONFLICT,
                switch (decision) {
                    case REVIEW -> "risk_review_required";
                    case STEP_UP -> "risk_step_up_required";
                    case REJECT -> "risk_blocked";
                    case ALLOW -> throw new IllegalArgumentException("Allowed payment cannot be denied");
                },
                switch (decision) {
                    case REVIEW -> "Payment was not started. Contact support for review.";
                    case STEP_UP -> "Payment was not started. Additional verification is required.";
                    case REJECT -> "Payment was not started.";
                    case ALLOW -> throw new IllegalArgumentException("Allowed payment cannot be denied");
                });
        this.decision = decision;
        this.action = request.actionType();
        this.reference = request.referenceId();
        this.amount = request.amountMinorUnits();
        this.subject = "payment-risk:" + Idempotency.sha256(action + ":" + request.actorId());
    }

    RiskDecision decision() { return decision; }
    String action() { return action; }
    String subject() { return subject; }
    String reference() { return reference; }
    long amount() { return amount; }
}
