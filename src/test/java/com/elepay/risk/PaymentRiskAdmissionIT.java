package com.elepay.risk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;

class PaymentRiskAdmissionIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired JdbcClient db;
    @Autowired RiskEngineService engine;
    @Autowired RuleEngineService rules;

    @Test
    void reviewDoesNotStartCheckoutAndRecordsOpsCase() {
        var api = new TestApi(port);
        var tag = UUID.randomUUID().toString().substring(0,8);
        String owner = api.token("review-merchant-"+tag);
        var shop = api.call("POST", "/v1/merchants", owner, null,
                Map.of("legalName","Review fixture "+tag,"tradingName","Review fixture "+tag,
                        "kind","merchant","contactPhone","0241234567")).body();
        String merchant = shop.get("id").asString();
        assertThat(api.call("POST","/v1/ops/merchants/"+merchant+"/review",
                api.token("review-ops-"+tag,"ops"),null,Map.of("decision","approve")).status()).isEqualTo(200);
        var order = api.call("POST","/v1/public/merchant-codes/"+shop.get("merchantCode").asString()+"/checkouts",
                null,null,Map.of("amount",500));
        assertThat(order.status()).isEqualTo(200);
        String reference = order.body().get("reference").asString();
        var payment = api.call("POST","/v1/public/checkouts/"+reference+"/pay",null,UUID.randomUUID().toString(),
                Map.of("method","momo","phone",TestApi.uniquePhone(),"network","mtn"));
        assertThat(payment.status()).isEqualTo(409);
        assertThat(payment.body().get("code").asString()).isEqualTo("risk_review_required");
        assertThat(db.sql("SELECT status FROM checkout WHERE reference=:ref")
                .param("ref",reference).query(String.class).single()).isEqualTo("open");
        assertThat(db.sql("""
                SELECT count(*) FROM payment_attempt p JOIN checkout c ON p.checkout_id=c.id
                WHERE c.reference=:ref
                """).param("ref",reference).query(Long.class).single()).isZero();
        assertThat(db.sql("""
                SELECT count(*) FROM ops_item WHERE kind='payment_risk_denial'
                AND details->>'reference'=:ref AND details->>'decision'='REVIEW'
                """).param("ref",reference).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void documentedSandboxMomoFixtureStillAdmitsCheckout() {
        var api = new TestApi(port);
        String tag = UUID.randomUUID().toString().substring(0, 8);
        String owner = api.token("momo-merchant-" + tag);
        String ops = api.token("momo-ops-" + tag, "ops");
        var shop = api.call("POST", "/v1/merchants", owner, null,
                Map.of("legalName", "Fixture merchant", "tradingName", "Fixture merchant",
                        "kind", "merchant", "contactPhone", "0241234567")).body();
        assertThat(api.call("POST", "/v1/ops/merchants/" + shop.get("id").asString() + "/review", ops,
                null, Map.of("decision", "approve")).status()).isEqualTo(200);
        String ref = api.call("POST", "/v1/public/merchant-codes/" + shop.get("merchantCode").asString() + "/checkouts",
                null, null, Map.of("amount", 500)).body().get("reference").asString();
        var payment = api.call("POST", "/v1/public/checkouts/" + ref + "/pay", null, UUID.randomUUID().toString(),
                Map.of("method", "momo", "phone", "0240000000", "network", "mtn"));
        assertThat(payment.status()).isEqualTo(200);
        api.call("POST", "/v1/ops/rails/recover", ops, null, null);
        assertThat(api.call("GET", "/v1/public/checkouts/" + ref + "/status", null, null, null)
                .body().get("status").asString()).isEqualTo("paid");
    }

    @Test
    void stepUpPreconditionDoesNotIssueUnusableChallenge() {
        String actor = "step-up-"+UUID.randomUUID();
        var req = new RiskEngineService.AssessmentRequest(actor,"test-step-"+UUID.randomUUID(),
                "WALLET_TRANSFER", 350_000, "GHS", "test-recipient", null,null,null,null,null,
                false,false,false,false,false,null);
        assertThatThrownBy(() -> engine.authorizePayment(req)).isInstanceOfSatisfying(PaymentRiskDenied.class,
                error -> assertThat(error.code()).isEqualTo("risk_step_up_required"));
    }

    @Test
    void experimentalPredictionIsShadowOnly() {
        String ref = UUID.randomUUID().toString();
        var prediction = new GradientBoostedFraudModel.PredictionResult(
                ref,"test-model","test-version",4.0,0.98,true, Map.of(),RiskDecision.REJECT);
        var eval = rules.evaluate(new RuleEngineService.RiskContext("test-"+ref,ref,"CHECKOUT_CARD",
                100,"GHS",null,null,null,null,null,null,prediction));
        assertThat(eval.decision()).isEqualTo(RiskDecision.ALLOW);
        assertThat(eval.triggeredRules()).isEmpty();
    }
}
