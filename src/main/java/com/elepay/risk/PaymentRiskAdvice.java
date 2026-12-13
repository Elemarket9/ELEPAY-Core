package com.elepay.risk;

import com.elepay.common.OpsQueue;
import java.util.Map;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** The transaction has already rolled back when MVC records a denied payment. */
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(basePackages = "com.elepay")
class PaymentRiskAdvice {
    private final OpsQueue ops;

    PaymentRiskAdvice(OpsQueue ops) {
        this.ops = ops;
    }

    @ExceptionHandler(PaymentRiskDenied.class)
    ProblemDetail denied(PaymentRiskDenied error) {
        try {
            ops.raise("payment_risk_denial", "medium", error.subject(),
                    Map.of("decision", error.decision().name(), "action", error.action(),
                            "reference", error.reference(), "amountMinorUnits", error.amount(),
                            "paymentStarted", false));
        } catch (RuntimeException ex) {
            // A failed operations note never authorizes the payment.
            LoggerFactory.getLogger(getClass()).warn("Unable to record denied payment {}", error.subject());
        }
        var problem = ProblemDetail.forStatusAndDetail(error.status(), error.getMessage());
        problem.setProperty("code", error.code());
        return problem;
    }
}
