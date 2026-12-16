package com.elepay.risk;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.TestSettings;
import com.elepay.common.PlatformSettings;
import com.elepay.common.VerificationDelivery;
import com.elepay.ledger.Ledger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Over real HTTP: the extra check, the adjustable limits, and the record left by a payment that was stopped. */
class PaymentGateIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired JdbcClient db;
    @Autowired Ledger ledger;
    @Autowired TransactionTemplate tx;
    @Autowired PlatformSettings settings;
    @Autowired VerificationDelivery delivery;
    @Autowired ObjectMapper json;

    private TestApi api;
    private String ops, sender, phone;
    private UUID from, to;

    @BeforeEach
    void setUp() {
        api = new TestApi(port);
        ops = api.token("ops-gate", "ops", "ops_admin");
        String s = UUID.randomUUID().toString();
        sender = api.token("gate-" + s);
        phone = TestApi.uniquePhone();
        from = api.enroll(ops, "gate-" + s, phone, "Payer");
        to = api.enroll(ops, "gate-to-" + s, TestApi.uniquePhone(), "Payee");
        db.sql("UPDATE customer SET kyc_tier = 3 WHERE id IN (:a, :b)").param("a", from).param("b", to).update();
        tx.executeWithoutResult(t -> ledger.post(Ledger.Posting.of("gate-fund", from.toString(), "test_fund", List.of(
                Ledger.Leg.debit(Ledger.clearing("sandbox"), 900_000),
                Ledger.Leg.credit(Ledger.code("customer", from, "available", Ledger.GHS), 900_000)))));
    }

    private record Answer(int status, JsonNode body) {}

    private Answer send(String token, long amount, UUID recipient, String key, String check) {
        try {
            var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/wallet/transfers"))
                    .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                    .header("Idempotency-Key", key)
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("recipient", recipient, "amount", amount))));
            if (check != null) b.header(PaymentGate.CHECK_HEADER, check);
            var r = HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
            return new Answer(r.statusCode(), json.readTree(r.body()));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private long balance() { return ledger.balance(Ledger.code("customer", from, "available", Ledger.GHS)); }

    private int confirm(String token, String check, String code) {
        return api.call("POST", "/v1/payment-checks/" + check + "/confirm", token, null, Map.of("code", code)).status();
    }

    @Test
    void aRiskyTransferNeedsTheCodeSentToThePayersPhoneForThatExactPayment() {
        String key = UUID.randomUUID().toString();
        var asked = send(sender, 250_000, to, key, null);
        assertThat(asked.status()).as(asked.body().toString()).isEqualTo(403);
        assertThat(asked.body().get("code").asString()).isEqualTo("verification_required");
        assertThat(asked.body().toString()).doesNotContain(phone);
        assertThat(balance()).isEqualTo(900_000);
        String check = asked.body().get("check").asString();
        var sms = delivery.lastDispatchedForTest("sms", phone);
        assertThat(sms.subject()).contains("2500.00");
        assertThat(asked.body().toString()).doesNotContain(sms.code());

        assertThat(send(sender, 250_000, to, key, check).status()).as("not confirmed yet").isEqualTo(403);
        assertThat(confirm(sender, check, "000000")).isEqualTo(400);
        assertThat(confirm(api.token("someone-else"), check, sms.code())).as("another person").isEqualTo(400);
        assertThat(confirm(sender, check, sms.code())).isEqualTo(200);

        assertThat(send(sender, 260_000, to, UUID.randomUUID().toString(), check).status()).as("other amount").isEqualTo(403);
        assertThat(balance()).isEqualTo(900_000);
        assertThat(send(sender, 250_000, to, key, check).status()).isEqualTo(200);
        assertThat(balance()).isEqualTo(650_000);
        assertThat(send(sender, 250_000, to, key, check).status()).as("same request repeated").isEqualTo(200);
        assertThat(send(sender, 240_000, to, UUID.randomUUID().toString(), check).status()).as("check used once").isEqualTo(403);
        assertThat(balance()).isEqualTo(650_000);
    }

    @Test
    void threeWrongCodesEndTheCheckEvenThoughNothingElseIsSaved() {
        String check = send(sender, 250_000, to, UUID.randomUUID().toString(), null).body().get("check").asString();
        String right = delivery.lastDispatchedForTest("sms", phone).code();
        for (int i = 0; i < 3; i++) assertThat(confirm(sender, check, "000000")).isEqualTo(400);
        assertThat(confirm(sender, check, right)).isEqualTo(400);
    }

    @Test
    void codesCannotBeRequestedWithoutEnd() {
        for (int i = 0; i < 5; i++) assertThat(send(sender, 250_000, to, UUID.randomUUID().toString(), null).status()).isEqualTo(403);
        var sixth = send(sender, 250_000, to, UUID.randomUUID().toString(), null);
        assertThat(sixth.status()).isEqualTo(429);
        assertThat(sixth.body().get("code").asString()).isEqualTo("too_many_codes");
    }

    @Test
    void limitsAreChangedInSettingsAndAStoppedPaymentLeavesARecordForSupport() {
        TestSettings.set(settings, RiskSettings.WALLET_LIMITS.get(1), 150_000);
        try {
            var stopped = send(sender, 160_000, to, UUID.randomUUID().toString(), null);
            assertThat(stopped.status()).isEqualTo(403);
            assertThat(stopped.body().get("code").asString()).isEqualTo("risk_blocked");
            assertThat(stopped.body().get("detail").asString()).contains("GHS 1500.00 in one hour");
        } finally {
            TestSettings.set(settings, RiskSettings.WALLET_LIMITS.get(1), 500_000);
        }
        assertThat(send(sender, 160_000, to, UUID.randomUUID().toString(), null).status()).isEqualTo(200);

        String path = "/v1/ops/payment-stops?customerId=" + from;
        var seen = api.call("GET", path, api.token("agent-gate", "support_agent"), null, null);
        assertThat(seen.status()).isEqualTo(200);
        assertThat(seen.body().size()).isEqualTo(1);
        assertThat(seen.body().get(0).get("stopped").asBoolean()).isTrue();
        assertThat(seen.body().get(0).get("reason").asString()).isEqualTo("more than GHS 1500.00 in one hour");
        assertThat(api.call("GET", path, api.token("tech-gate", "technical_ops"), null, null).status()).isEqualTo(403);
        assertThat(api.call("GET", path, sender, null, null).status()).isEqualTo(403);
    }

    @Test
    void theExtraCheckCanBeSwitchedOff() {
        TestSettings.set(settings, RiskSettings.EXTRA_CHECK, false);
        try {
            assertThat(send(sender, 250_000, to, UUID.randomUUID().toString(), null).status()).isEqualTo(200);
        } finally {
            TestSettings.set(settings, RiskSettings.EXTRA_CHECK, true);
        }
    }
}
