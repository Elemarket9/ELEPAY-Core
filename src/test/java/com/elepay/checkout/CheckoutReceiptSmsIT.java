package com.elepay.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.common.References;
import com.elepay.common.VerificationDelivery;
import com.elepay.identity.KillSwitchService;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.AopTestUtils;

class CheckoutReceiptSmsIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired JdbcClient db;
    @Autowired CheckoutCompletionService completion;
    @Autowired CheckoutReceiptSms disabledReceiptSms;
    @Autowired KillSwitchService killSwitch;

    @Test
    void committedWalletPaymentQueuesOnePrivateReceiptAndRetryReusesTheSameGatewayKey() {
        // This worker is driven manually against a fake SMS relay. The test application's
        // scheduled worker stays disabled; no test ever submits an SMS to the network.
        var relay = mock(VerificationDelivery.class);
        var worker = new CheckoutReceiptSms(db, relay,
                new MockEnvironment().withProperty("elepay.environment", "production"), true);
        var completionTarget = AopTestUtils.<CheckoutCompletionService>getTargetObject(completion);
        completionTarget.setReceiptSms(worker);
        try {
            TestApi api = new TestApi(port);
            String suffix = UUID.randomUUID().toString();
            String owner = api.token("sms-merchant-" + suffix);
            String customerSubject = "sms-payer-" + suffix;
            String customer = api.token(customerSubject);
            String ops = api.token("sms-ops-" + suffix, "ops");
            killSwitch.setModuleEnabled("consumer-wallet", true, "test setup", "test");
            UUID merchant = UUID.fromString(api.call("POST", "/v1/merchants", owner, null,
                    Map.of("legalName", "SMS store", "tradingName", "SMS store", "kind", "merchant",
                            "contactPhone", "0241234567")).body().get("id").asString());
            assertThat(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", ops, null,
                    Map.of("decision", "approve")).status()).isEqualTo(200);
            String phone = TestApi.uniquePhone();
            api.enroll(ops, customerSubject, phone, "Buyer");
            assertThat(api.call("POST", "/v1/wallet/topups", customer, UUID.randomUUID().toString(),
                    Map.of("amount", 20000, "method", "momo", "phone", "0245550005", "network", "mtn")).status())
                    .isEqualTo(200);
            assertThat(api.call("POST", "/v1/ops/rails/recover", ops, null, null).status()).isEqualTo(200);

            String createPath = "/v1/merchants/" + merchant + "/checkouts";
            var opened = api.call("POST", createPath, owner, UUID.randomUUID().toString(), Map.of("amount", 2500));
            assertThat(opened.status()).as(opened.body().toString()).isEqualTo(200);
            String reference = opened.body().get("reference").asString();
            assertThat(queueCount(reference)).isZero();
            String payPath = "/v1/checkouts/" + reference + "/pay/wallet";
            String payKey = UUID.randomUUID().toString();
            var paid = api.call("POST", payPath, customer, payKey, null);
            assertThat(paid.status()).as(paid.body().toString()).isEqualTo(200);
            assertThat(paid.body().get("status").asString()).isEqualTo("paid");
            assertThat(api.call("POST", payPath, customer, payKey, null).body()).isEqualTo(paid.body());
            assertThat(queueCount(reference)).isOne();

            UUID eventId = db.sql("""
                    SELECT event_id FROM checkout_payment_receipt_sms
                    WHERE checkout_id = (SELECT id FROM checkout WHERE reference = :reference)""")
                    .param("reference", reference).query(UUID.class).single();
            assertThat(db.sql("SELECT payload::text FROM outbox_event WHERE id = :event")
                    .param("event", eventId).query(String.class).single())
                    .doesNotContain(References.msisdn(phone), "recipient", "payerPhone");
            String gatewayKey = "checkout-receipt-" + eventId;
            long total = paid.body().get("total").asLong();
            String text = "ELEPAY: Payment of GHS %d.%02d confirmed.".formatted(total / 100, total % 100);
            doThrow(new IllegalStateException("relay unavailable")).doNothing()
                    .when(relay).sendPaymentReceiptSms(anyString(), anyString(), anyString());

            worker.poll();
            verify(relay).sendPaymentReceiptSms(References.msisdn(phone), text, gatewayKey);
            assertThat(queueStatus(eventId)).isEqualTo("pending");

            // Advance only the private retry queue clock and verify the same delivery key.
            db.sql("UPDATE checkout_payment_receipt_sms SET next_attempt_at = now() WHERE event_id = :event")
                    .param("event", eventId).update();
            worker.poll();
            worker.poll();
            verify(relay, times(2)).sendPaymentReceiptSms(References.msisdn(phone), text, gatewayKey);
            assertThat(queueStatus(eventId)).isEqualTo("accepted");
            assertThat(db.sql("""
                    SELECT recipient IS NULL AND body IS NULL FROM checkout_payment_receipt_sms WHERE event_id = :event""")
                    .param("event", eventId).query(Boolean.class).single()).isTrue();

            var simulation = api.call("POST", createPath, owner, UUID.randomUUID().toString(), Map.of("amount", 2500));
            String simulationRef = simulation.body().get("reference").asString();
            assertThat(api.call("POST", "/v1/public/checkouts/" + simulationRef + "/pay", null,
                    UUID.randomUUID().toString(),
                    Map.of("method", "momo", "phone", "0245550005", "network", "mtn")).status()).isEqualTo(200);
            assertThat(api.call("POST", "/v1/ops/rails/recover", ops, null, null).status()).isEqualTo(200);
            assertThat(api.call("GET", "/v1/public/checkouts/" + simulationRef + "/status",
                    null, null, null).body().get("status").asString()).isEqualTo("paid");
            assertThat(queueCount(simulationRef)).isZero();
        } finally {
            completionTarget.setReceiptSms(disabledReceiptSms);
        }
    }

    @Test
    void testProfileCannotSendReceiptEvenIfEnabled() {
        var relay = mock(VerificationDelivery.class);
        var env = new MockEnvironment();
        env.setActiveProfiles("sandbox");
        var worker = new CheckoutReceiptSms(db, relay, env, true);
        assertThat(worker.enabled()).isFalse();
        worker.queue(UUID.randomUUID(), UUID.randomUUID(), "233245550005", 100);
        worker.poll();
        verifyNoInteractions(relay);
    }

    private long queueCount(String reference) {
        return db.sql("""
                SELECT count(*) FROM checkout_payment_receipt_sms s JOIN checkout c ON c.id = s.checkout_id
                WHERE c.reference = :reference""").param("reference", reference).query(Long.class).single();
    }

    private String queueStatus(UUID eventId) {
        return db.sql("SELECT status FROM checkout_payment_receipt_sms WHERE event_id = :event")
                .param("event", eventId).query(String.class).single();
    }
}
