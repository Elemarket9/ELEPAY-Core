package com.elepay.risk;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** The fraud model watches payments. It must never be able to stop one, by its opinion or by breaking. */
class FraudModelIsAdvisoryIT extends PostgresTestBase {
    @Autowired RiskEngineService engine;
    @Autowired RuleEngineService rules;
    @Autowired JdbcClient db;
    @Autowired PlatformTransactionManager tm;

    @Test
    void aCertainFraudVerdictChangesNothing() {
        var certain = new GradientBoostedFraudModel.PredictionResult("t", "m", "v", 9, 0.9999, true, Map.of(), RiskDecision.REJECT);
        var with = rules.evaluate(context(certain));
        var without = rules.evaluate(context(null));
        assertThat(with.decision()).isEqualTo(RiskDecision.ALLOW).isEqualTo(without.decision());
        assertThat(with.overallRiskScore()).isZero();
        assertThat(with.triggeredRules()).isEmpty();
    }

    @Test
    void aPaymentGoesThroughWhenTheModelCannotSaveItsOpinion() {
        String reference = "ml-down-" + UUID.randomUUID();
        db.sql("ALTER TABLE risk_model_predictions RENAME TO risk_model_predictions_off").update();
        try {
            // As in a payment: the assessment shares the transaction that moves the money, and that must still commit.
            new TransactionTemplate(tm).executeWithoutResult(s -> {
                var result = engine.assessTransaction(new RiskEngineService.AssessmentRequest(UUID.randomUUID().toString(),
                        reference, "WALLET_TRANSFER", 1_000, "GHS", "recipient", null, null, null, null, null,
                        false, false, false, false, false, null));
                assertThat(result.decision()).isEqualTo(RiskDecision.ALLOW);
                assertThat(result.mlResult()).isNull();
            });
        } finally {
            db.sql("ALTER TABLE risk_model_predictions_off RENAME TO risk_model_predictions").update();
        }
        assertThat(db.sql("SELECT count(*) FROM risk_evaluations WHERE reference_id = :r").param("r", reference)
                .query(Long.class).single()).isEqualTo(1);
    }

    private static RuleEngineService.RiskContext context(GradientBoostedFraudModel.PredictionResult ml) {
        return new RuleEngineService.RiskContext("actor-" + UUID.randomUUID(), "ref", "WALLET_TRANSFER", 1_000, "GHS",
                null, null, null, null, null, null, ml);
    }
}
