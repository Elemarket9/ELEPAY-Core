package com.elepay.risk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.security.MakerCheckerService;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** The whole life of a model on made-up history: too little data, training, approval, an alert, and switching off. */
class FraudModelIT extends PostgresTestBase {
    @Autowired FraudModel model;
    @Autowired MakerCheckerService makerChecker;
    @Autowired RiskEngineService engine;
    @Autowired JdbcClient db;
    @Autowired TransactionTemplate tx;
    @LocalServerPort int port;

    private final String run = UUID.randomUUID().toString().substring(0, 8);

    private UUID payment(String actor, String target, long amount, double daysAgo) {
        UUID id = UUID.randomUUID();
        db.sql("""
                INSERT INTO risk_evaluations (id, actor_id, reference_id, action_type, amount_minor_units, risk_score, decision,
                    rule_version, triggered_rules_json, created_at, target)
                VALUES (:id, :a, :ref, 'WALLET_TRANSFER', :amount, 0, 'ALLOW', 'test', '[]', now() - make_interval(secs => :s), :t)""")
                .param("id", id).param("a", run + actor).param("ref", "FM-" + id).param("amount", amount)
                .param("s", daysAgo * 86_400).param("t", run + target).update();
        return id;
    }

    /** Ordinary people pay a few regulars. Fraud is a receiver that several strangers pay within hours. */
    private void history(int genuine, int rings) {
        var r = new Random(42);
        tx.executeWithoutResult(s -> {
            for (int i = 0; i < genuine; i++) {
                int person = r.nextInt(150);
                payment("p" + person, "friend" + person + "-" + r.nextInt(3), 2_000 + r.nextInt(60_000), 50 + r.nextDouble() * 110);
            }
            for (int ring = 0; ring < rings; ring++) {
                double day = 50 + r.nextDouble() * 110;
                for (int v = 0; v < 6; v++) {
                    UUID id = payment("p" + r.nextInt(150), "mule" + ring, 20_000 + r.nextInt(60_000), day - v * 0.02);
                    if (v > 0) model.judge(id, true, "ring", "risk-it");
                }
            }
        });
    }

    @Test
    void learnsFromJudgedPaymentsAndOnlyEverRaisesAlerts() {
        var api = new TestApi(port);
        String risk = api.token("risk-it", "risk_compliance");
        history(200, 2);
        var early = api.call("POST", "/v1/ops/fraud/models", risk, null, null);
        assertThat(early.status()).isEqualTo(422);
        assertThat(early.body().get("code").asString()).isEqualTo("not_enough_examples");

        history(3_000, 40);
        assertThat(api.call("POST", "/v1/ops/fraud/models", api.token("agent-it", "support_agent"), null, null).status()).isEqualTo(403);
        var trained = api.call("POST", "/v1/ops/fraud/models", risk, null, null);
        assertThat(trained.status()).as(trained.body().toString()).isEqualTo(200);
        var results = trained.body().get("results");
        assertThat(trained.body().get("status").asString()).as(results.toString()).isEqualTo("candidate");
        assertThat(results.get("auc").asDouble()).isGreaterThan(0.85);
        assertThat(results.get("averagePrecision").asDouble()).isGreaterThan(results.get("amountOnlyAveragePrecision").asDouble());
        UUID id = UUID.fromString(trained.body().get("id").asString());
        assertThat(model.scoreRecent()).as("not in use yet").isZero();

        var proposal = makerChecker.propose(FraudModelController.ACTION, "fraud_model", id.toString(), null,
                Map.of("model", id.toString()), "passed its test", "risk-it");
        assertThatThrownBy(() -> makerChecker.approve(proposal.id(), "risk-it", null)).hasMessageContaining("cannot approve their own");
        makerChecker.approve(proposal.id(), "admin-it", null);
        try {
            UUID last = null;
            for (int v = 0; v < 8; v++) last = payment("fresh" + v, "fresh-mule", 50_000, 0.2 - v * 0.02);
            UUID usual = payment("p1", "friend1-0", 10_000, 0.01);
            for (int i = 0; i < 40 && score(usual) == null; i++) model.scoreRecent();
            assertThat(score(last)).isGreaterThan(10 * score(usual));
            assertThat(alerts(last)).isEqualTo(1);
            assertThat(alerts(usual)).isZero();
            UUID suspicious = last;
            var listed = model.toReview().stream().filter(x -> x.id().equals(suspicious)).findFirst().orElseThrow();
            assertThat(listed.because()).contains("other payers paying this receiver in the last day");
            assertThat(api.call("POST", "/v1/ops/fraud/reviews/" + last, risk, null, Map.of("fraud", true)).status()).isEqualTo(200);
            assertThat(model.toReview()).noneMatch(x -> x.id().equals(suspicious));

            // The most suspicious payment there could be is still decided by the rules alone.
            var decision = engine.assessTransaction(new RiskEngineService.AssessmentRequest(run + "fresh9", "FM-live-" + run,
                    "WALLET_TRANSFER", 50_000, "GHS", run + "fresh-mule", null, null, null, null, null,
                    false, false, false, false, false, null));
            assertThat(decision.decision()).isEqualTo(RiskDecision.ALLOW);
        } finally {
            assertThat(api.call("POST", "/v1/ops/fraud/models/switch-off", risk, null, null).status()).isEqualTo(200);
        }
        assertThat(model.scoreRecent()).isZero();
    }

    private Double score(UUID evaluation) {
        return db.sql("SELECT fraud_probability FROM risk_model_predictions WHERE evaluation_id = :id").param("id", evaluation)
                .query(Double.class).optional().orElse(null);
    }

    private long alerts(UUID evaluation) {
        return db.sql("SELECT count(*) FROM ops_item WHERE kind = 'fraud_model_alert' AND subject = :s")
                .param("s", "payment:" + evaluation).query(Long.class).single();
    }
}
