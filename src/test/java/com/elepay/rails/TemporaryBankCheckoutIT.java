package com.elepay.rails;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.common.qr.EmvcoQr;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Import(TemporaryBankCheckoutIT.BankTestConfiguration.class)
@TestPropertySource(properties = {
    "elepay.rails.temporary-bank-accounts.enabled=true",
    "elepay.rails.temporary-bank-accounts.rail=bank-fixture",
    "elepay.rails.recovery-enabled=false",
    "elepay.checkout.jobs-enabled=false",
    "elepay.ingestion.callbacks.async=true"
})
class TemporaryBankCheckoutIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired JdbcClient db;
    @Autowired TestBank bank;

    TestApi api;
    String ops, owner, merchant;

    @BeforeEach void setup() {
        api = new TestApi(port);
        ops = api.token("bankops-" + UUID.randomUUID(), "ops");
        owner = api.token("bankowner-" + UUID.randomUUID());
        merchant = api.call("POST", "/v1/merchants", owner, null, Map.of(
                "legalName", "Temporary account buyer test", "tradingName", "Temporary account test",
                "kind", "merchant", "contactPhone", "0241234567")).body().path("id").asString();
        assertThat(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", ops, null,
                Map.of("decision", "approve")).status()).isEqualTo(200);
    }

    @Test void oneAccountPerOrderAndAnExactSignedBankCreditCompletesItOnce() {
        String checkout = checkout("ORDER-1042", null);
        JsonNode page = publicCheckout(checkout).body();
        assertThat(page.path("methods").findValues("method").stream().map(JsonNode::asString).toList()).contains("bank");
        int before = bank.issued.get();
        bank.nextQr = QrMode.VALID;
        String key = UUID.randomUUID().toString();
        var pending = pay(checkout, key);
        assertThat(pending.status()).as(pending.body().toString()).isEqualTo(200);
        assertThat(pending.body().path("status").asString()).isEqualTo("processing");
        assertThat(pending.body().path("total").asLong()).isEqualTo(12_000);
        JsonNode instructions = pending.body().path("bankInstructions");
        assertThat(instructions.path("accountNumber").asString()).matches("[0-9]{6,34}");
        assertThat(instructions.path("bankName").asString()).isEqualTo("Test Bank, not a live account");
        String encoded = instructions.path("qrPayload").asString();
        assertThat(encoded).isEqualTo(bank.accounts.get(railRef(checkout)).qr().payload());
        assertThat(EmvcoQr.decode(encoded).valid()).isTrue();
        assertThat(EmvcoQr.decode(encoded).amount()).isEqualTo("120.00");
        assertThat(status(checkout).path("bankInstructions").path("qrPayload").asString()).isEqualTo(encoded);
        assertThat(OffsetDateTime.parse(instructions.path("expiresAt").asString()))
                .isBeforeOrEqualTo(OffsetDateTime.parse(page.path("expiresAt").asString()));
        assertThat(creditEvents(checkout)).isZero();
        assertThat(pay(checkout, key).body().path("bankInstructions")).isEqualTo(instructions);
        assertThat(pay(checkout, UUID.randomUUID().toString()).body().path("bankInstructions")).isEqualTo(instructions);
        assertThat(bank.issued.get()).isEqualTo(before + 1);
        assertThat(order("ORDER-1042").path("status").asString()).isEqualTo("processing");

        String internalRef = railRef(checkout);
        String creditId = UUID.randomUUID().toString();
        var notice = bank.deposit(internalRef, creditId, 12_000, "GHS");
        assertThat(callback(notice).status()).isEqualTo(200);
        assertThat(callback(notice).body().path("status").asString()).isEqualTo("duplicate");
        assertThat(callback(new Notice(UUID.randomUUID().toString(), notice.reference(), notice.credit(),
                notice.assignment(), notice.amount(), notice.currency(), notice.receivedAt(), notice.extra())).status())
                .isEqualTo(200);
        assertThat(order("ORDER-1042").path("status").asString()).isEqualTo("paid");
        assertThat(status(checkout).path("bankInstructions").isNull()).isTrue();
        assertThat(creditEvents(checkout)).isOne();
        assertThat(db.sql("""
                SELECT count(*) FROM rail_callback WHERE rail = :rail AND reference = :reference AND payload = '{}'::jsonb""")
                .param("rail", bank.name()).param("reference", internalRef).query(Long.class).single()).isEqualTo(2);
    }

    @Test void missingOrUnsuitableIssuerQrPreservesManualInstructions() {
        for (QrMode mode : List.of(QrMode.NONE, QrMode.WRONG_AMOUNT, QrMode.BAD_CRC, QrMode.WRONG_BINDING,
                                   QrMode.STATIC, QrMode.LINK, QrMode.SURCHARGE, QrMode.SECOND_RECIPIENT)) {
            bank.nextQr = mode;
            String checkout = checkout("ORDER-QR-" + mode.name(), null);
            var pending = pay(checkout, UUID.randomUUID().toString());
            assertThat(pending.status()).as(mode + ": " + pending.body()).isEqualTo(200);
            assertThat(pending.body().path("status").asString()).isEqualTo("processing");
            var instructions = pending.body().path("bankInstructions");
            assertThat(instructions.path("accountNumber").asString()).matches("[0-9]{6,34}");
            assertThat(instructions.path("qrPayload").isNull()).as(mode.name()).isTrue();
            assertThat(status(checkout).path("bankInstructions").path("qrPayload").isNull()).isTrue();
            assertThat(creditEvents(checkout)).isZero();
        }
    }

    @Test void issuerCannotReuseTheSameCodeForAnotherAssignment() {
        bank.nextQr = QrMode.VALID;
        String first = checkout("ORDER-QR-FIRST", null);
        var one = pay(first, UUID.randomUUID().toString());
        assertThat(one.body().path("bankInstructions").path("qrPayload").asString()).isNotBlank();
        bank.reuseNextQr = one.body().path("bankInstructions").path("qrPayload").asString();
        bank.nextQr = QrMode.VALID;
        String second = checkout("ORDER-QR-SECOND", null);
        var two = pay(second, UUID.randomUUID().toString());
        assertThat(two.status()).as(two.body().toString()).isEqualTo(200);
        assertThat(two.body().path("bankInstructions").path("accountNumber").asString())
                .isNotEqualTo(one.body().path("bankInstructions").path("accountNumber").asString()).isNotBlank();
        assertThat(two.body().path("bankInstructions").path("qrPayload").isNull()).isTrue();
    }

    @Test void timedOutProvisioningRecoversBySameReferenceWithoutTheBrowser() {
        bank.timeoutNext = true;
        String checkout = checkout("ORDER-OFFLINE", null);
        int before = bank.issued.get();
        var pending = pay(checkout, UUID.randomUUID().toString());
        assertThat(pending.status()).as(pending.body().toString()).isEqualTo(200);
        assertThat(pending.body().path("status").asString()).isEqualTo("processing");
        assertThat(pending.body().path("bankInstructions").isNull()).isTrue();
        assertThat(api.call("POST", "/v1/ops/rails/recover", ops, null, null).status()).isEqualTo(200);
        assertThat(status(checkout).path("bankInstructions").path("accountNumber").asString()).matches("[0-9]{6,34}");
        bank.deposit(railRef(checkout), UUID.randomUUID().toString(), 12_000, "GHS");
        // This is provider status polling, not a buyer or provider webhook request.
        assertThat(api.call("POST", "/v1/ops/rails/recover", ops, null, null).status()).isEqualTo(200);
        assertThat(order("ORDER-OFFLINE").path("status").asString()).isEqualTo("paid");
        assertThat(bank.issued.get()).isEqualTo(before + 1);
        assertThat(creditEvents(checkout)).isOne();
    }

    @Test void wrongAmountIsHeldAndCannotBeReusedForAnotherPayment() {
        String checkout = checkout("ORDER-WRONG", null);
        assertThat(pay(checkout, UUID.randomUUID().toString()).status()).isEqualTo(200);
        String creditId = UUID.randomUUID().toString();
        var wrong = bank.deposit(railRef(checkout), creditId, 11_900, "GHS");
        assertThat(callback(wrong).status()).isEqualTo(200);
        assertThat(order("ORDER-WRONG").path("status").asString()).isEqualTo("processing");
        assertThat(creditEvents(checkout)).isZero();
        assertThat(status(checkout).path("bankInstructions").isNull()).isTrue();
        assertThat(status(checkout).path("message").asString()).contains("needs review");
        String followUp = UUID.randomUUID().toString();
        assertThat(callback(bank.deposit(railRef(checkout), followUp, 12_000, "GHS")).status()).isEqualTo(200);
        assertThat(order("ORDER-WRONG").path("status").asString()).isEqualTo("processing");
        assertThat(creditEvents(checkout)).isZero();
        assertThat(db.sql("SELECT disposition FROM temporary_bank_account_credit WHERE rail = :r AND credit_id = :id")
                .param("r", bank.name()).param("id", followUp).query(String.class).single()).isEqualTo("suspense");
        assertThat(db.sql("SELECT disposition FROM temporary_bank_account_credit WHERE rail = :r AND credit_id = :id")
                .param("r", bank.name()).param("id", creditId).query(String.class).single()).isEqualTo("suspense");

        String second = checkout("ORDER-OTHER", null);
        assertThat(pay(second, UUID.randomUUID().toString()).status()).isEqualTo(200);
        assertThat(callback(bank.deposit(railRef(second), creditId, 12_000, "GHS")).status()).isEqualTo(200);
        assertThat(order("ORDER-OTHER").path("status").asString()).isEqualTo("processing");
        assertThat(creditEvents(second)).isZero();
    }

    @Test void aRealLateCreditNeverFulfilsTheOrderEvenWhenTheAmountIsExact() throws InterruptedException {
        String checkout = checkout("ORDER-LATE", null);
        bank.shortenNext = true;
        bank.nextQr = QrMode.VALID;
        var pending = pay(checkout, UUID.randomUUID().toString());
        assertThat(pending.status()).as(pending.body().toString()).isEqualTo(200);
        assertThat(pending.body().path("bankInstructions").path("qrPayload").asString()).isNotBlank();
        String ref = railRef(checkout);
        OffsetDateTime deadline = bank.accounts.get(ref).expiresAt();
        // Wait until the fake issuing bank's window ends, without modifying the system clock or DB.
        for (int i = 0; i < 50 && !OffsetDateTime.now().isAfter(deadline); i++) Thread.sleep(100);
        assertThat(OffsetDateTime.now()).isAfter(deadline);
        var ended = status(checkout);
        assertThat(ended.path("bankInstructions").isNull()).isTrue();
        assertThat(ended.path("message").asString()).contains("window ended");
        String creditId = UUID.randomUUID().toString();
        assertThat(callback(bank.deposit(ref, creditId, 12_000, "GHS")).status()).isEqualTo(200);
        assertThat(order("ORDER-LATE").path("status").asString()).isEqualTo("processing");
        assertThat(creditEvents(checkout)).isZero();
        assertThat(db.sql("SELECT disposition FROM temporary_bank_account_credit WHERE rail = :r AND credit_id = :id")
                .param("r", bank.name()).param("id", creditId).query(String.class).single()).isEqualTo("suspense");
    }

    @Test void wrongCurrencyIsRecordedForReconciliationOnly() {
        String checkout = checkout("ORDER-CURRENCY", null);
        assertThat(pay(checkout, UUID.randomUUID().toString()).status()).isEqualTo(200);
        String creditId = UUID.randomUUID().toString();
        assertThat(callback(bank.deposit(railRef(checkout), creditId, 12_000, "USD")).status()).isEqualTo(200);
        assertThat(order("ORDER-CURRENCY").path("status").asString()).isEqualTo("processing");
        assertThat(creditEvents(checkout)).isZero();
        assertThat(db.sql("SELECT disposition FROM temporary_bank_account_credit WHERE rail = :r AND credit_id = :id")
                .param("r", bank.name()).param("id", creditId).query(String.class).single())
                .isEqualTo("reconciliation");
    }

    @Test void confirmedUnpaidClosureReopensOnlyACheckoutStillInItsPaymentWindow() {
        String liveCheckout = checkout("ORDER-UNPAID-LIVE", null);
        assertThat(pay(liveCheckout, UUID.randomUUID().toString()).body().path("status").asString())
                .isEqualTo("processing");
        bank.closeUnpaid(railRef(liveCheckout));
        assertThat(api.call("POST", "/v1/ops/rails/recover", ops, null, null).status()).isEqualTo(200);
        assertThat(status(liveCheckout).path("status").asString()).isEqualTo("open");
        assertThat(order("ORDER-UNPAID-LIVE").path("status").asString()).isEqualTo("open");
        assertThat(creditEvents(liveCheckout)).isZero();

        String expiredCheckout = checkout("ORDER-UNPAID-EXPIRED", null);
        var pending = pay(expiredCheckout, UUID.randomUUID().toString());
        assertThat(pending.body().path("status").asString()).isEqualTo("processing");
        String originalRail = railRef(expiredCheckout);
        // Advance only the fixture's deadline; the real expiry job is disabled for this test.
        // No ledger, payment, or provider outcome is written through the database.
        endCheckoutWindow(expiredCheckout);
        assertThat(status(expiredCheckout).path("status").asString()).isEqualTo("processing");
        bank.closeUnpaid(originalRail);
        assertThat(api.call("POST", "/v1/ops/rails/recover", ops, null, null).status()).isEqualTo(200);
        assertThat(status(expiredCheckout).path("status").asString()).isEqualTo("expired");
        assertThat(publicCheckout(expiredCheckout).body().path("status").asString()).isEqualTo("expired");
        assertThat(order("ORDER-UNPAID-EXPIRED").path("status").asString()).isEqualTo("expired");
        assertThat(status(expiredCheckout).path("bankInstructions").isNull()).isTrue();
        int issued = bank.issued.get();
        assertThat(pay(expiredCheckout, UUID.randomUUID().toString()).status()).isEqualTo(409);
        assertThat(bank.issued.get()).isEqualTo(issued);
        assertThat(railRef(expiredCheckout)).isEqualTo(originalRail);
        assertThat(creditEvents(expiredCheckout)).isZero();
    }

    @Test void confirmsAnOnTimeCreditEvenAfterTheCheckoutWindowEnds() {
        String checkout = checkout("ORDER-ON-TIME-CONFIRMED-LATER", null);
        assertThat(pay(checkout, UUID.randomUUID().toString()).body().path("status").asString())
                .isEqualTo("processing");
        var received = bank.deposit(railRef(checkout), UUID.randomUUID().toString(), 12_000, "GHS");
        endCheckoutWindow(checkout);
        // No reset or expiry sweep can decide the outcome of a still-pending payment.
        assertThat(status(checkout).path("status").asString()).isEqualTo("processing");
        assertThat(callback(received).status()).isEqualTo(200);
        assertThat(order("ORDER-ON-TIME-CONFIRMED-LATER").path("status").asString()).isEqualTo("paid");
        assertThat(creditEvents(checkout)).isOne();
    }

    private void endCheckoutWindow(String checkout) {
        assertThat(db.sql("UPDATE checkout SET expires_at = clock_timestamp() WHERE reference = :ref")
                .param("ref", checkout).update()).isOne();
    }

    @Test void checkoutWithAPayerPhoneDoesNotOfferUnverifiedBankTransfer() {
        String checkout = checkout("ORDER-BOUND", "0241234567");
        assertThat(publicCheckout(checkout).body().path("methods").findValues("method").stream().map(JsonNode::asString).toList())
                .doesNotContain("bank");
        assertThat(pay(checkout, UUID.randomUUID().toString()).status()).isEqualTo(422);
    }

    private String checkout(String order, String phone) {
        var body = new java.util.HashMap<String, Object>(Map.of("amount", 12_000, "orderReference", order));
        if (phone != null) body.put("payerPhone", phone);
        var out = api.call("POST", "/v1/merchants/" + merchant + "/checkouts", owner, UUID.randomUUID().toString(), body);
        assertThat(out.status()).as(out.body().toString()).isEqualTo(200);
        return out.body().path("reference").asString();
    }

    private TestApi.Response pay(String reference, String key) {
        return api.call("POST", "/v1/public/checkouts/" + reference + "/pay", null, key, Map.of("method", "bank"));
    }

    private TestApi.Response publicCheckout(String reference) {
        return api.call("GET", "/v1/public/checkouts/" + reference, null, null, null);
    }

    private JsonNode status(String reference) {
        return api.call("GET", "/v1/public/checkouts/" + reference + "/status", null, null, null).body();
    }

    private JsonNode order(String order) {
        return api.call("GET", "/v1/merchants/" + merchant + "/orders/" + order, owner, null, null).body();
    }

    private String railRef(String checkout) {
        return db.sql("""
                SELECT r.reference FROM rail_transaction r JOIN payment_attempt p ON p.rail_tx = r.id
                JOIN checkout c ON c.id = p.checkout_id WHERE c.reference = :reference""")
                .param("reference", checkout).query(String.class).single();
    }

    private long creditEvents(String reference) {
        return db.sql("SELECT count(*) FROM outbox_event WHERE aggregate_id = :reference AND event_type = 'checkout.paid'")
                .param("reference", reference).query(Long.class).single();
    }

    private TestApi.Response callback(Notice notice) {
        String raw = bank.json.writeValueAsString(notice);
        return api.http.post().uri("/v1/rails/{rail}/callbacks", bank.name())
                .contentType(MediaType.APPLICATION_JSON).header("X-Test-Bank-Signature", bank.sign(raw)).body(raw)
                .exchange((request, response) -> new TestApi.Response(response.getStatusCode().value(),
                        bank.json.readTree(response.getBody().readAllBytes())));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class BankTestConfiguration {
        @Bean TestBank testBank(ObjectMapper json) { return new TestBank(json); }
    }

    record Notice(String event, String reference, String credit, String assignment, long amount, String currency,
                  String receivedAt, String extra) {}

    enum QrMode { NONE, VALID, WRONG_AMOUNT, BAD_CRC, WRONG_BINDING, STATIC, LINK, SURCHARGE, SECOND_RECIPIENT }

    /** No HTTP traffic or real account issuance. The callback uses an isolated test-only signing key. */
    static final class TestBank implements TemporaryBankAccountRail {
        final ObjectMapper json;
        final AtomicInteger issued = new AtomicInteger();
        final Map<String, Assignment> accounts = new ConcurrentHashMap<>();
        final Map<String, Result> outcomes = new ConcurrentHashMap<>();
        volatile boolean timeoutNext;
        volatile boolean shortenNext;
        volatile QrMode nextQr = QrMode.NONE;
        volatile String reuseNextQr;

        TestBank(ObjectMapper json) { this.json = json; }

        @Override public String name() { return "bank-fixture"; }

        @Override public Result provisionTemporaryAccount(AccountRequest request) {
            boolean shortWindow = shortenNext;
            shortenNext = false;
            QrMode mode = nextQr;
            nextQr = QrMode.NONE;
            String reused = reuseNextQr;
            reuseNextQr = null;
            var assignment = accounts.computeIfAbsent(request.reference(), ref -> {
                issued.incrementAndGet();
                // Unique even when this test suite is run twice against the same persistent test database.
                String testNumber = "99999000" + Long.toUnsignedString(UUID.randomUUID().getLeastSignificantBits());
                var expiry = shortWindow ? OffsetDateTime.now().plusSeconds(3).truncatedTo(ChronoUnit.MICROS) : request.expiresAt();
                String id = "A-" + ref;
                TransferQr qr = mode == QrMode.NONE ? null : new TransferQr(
                        mode == QrMode.WRONG_BINDING ? "other-assignment" : id, testNumber,
                        request.amount(), request.currency(), expiry,
                        reused != null ? reused : qrPayload(mode, ref, request.amount()));
                return new Assignment(id, "Test Bank, not a live account", "Synthetic checkout", testNumber, expiry, qr);
            });
            if (timeoutNext) {
                timeoutNext = false;
                return Result.unknown("Synthetic connection time-out");
            }
            return Result.bankAssigned(assignment);
        }

        private String qrPayload(QrMode mode, String ref, long amount) {
            String payload = EmvcoQr.builder().schemeId("org.synthetic-issuer").merchantCode("pay-" + ref)
                    .pointOfInitiation(mode == QrMode.STATIC ? EmvcoQr.POINT_STATIC : EmvcoQr.POINT_DYNAMIC)
                    .amount(BigDecimal.valueOf(mode == QrMode.WRONG_AMOUNT ? amount - 1 : amount, 2).toPlainString())
                    .merchantName(mode == QrMode.LINK ? "https://invalid.example" : "Synthetic checkout").build();
            if (mode == QrMode.BAD_CRC) return payload.substring(0, payload.length() - 1) + "Z";
            String extra = switch (mode) {
                case SURCHARGE -> EmvcoQr.tlv("55", "02") + EmvcoQr.tlv("56", "1.00");
                case SECOND_RECIPIENT -> EmvcoQr.tlv("27", EmvcoQr.tlv("00", "org.synthetic-issuer") + EmvcoQr.tlv("01", "different"));
                default -> "";
            };
            if (!extra.isEmpty()) {
                String updated = payload.substring(0, payload.length() - 8) + extra + "6304";
                return updated + EmvcoQr.calculateCrc(updated);
            }
            return payload;
        }

        Notice deposit(String reference, String creditId, long value, String currency) {
            var notice = new Notice(UUID.randomUUID().toString(), reference, creditId, accounts.get(reference).id(),
                    value, currency, OffsetDateTime.now().truncatedTo(ChronoUnit.MICROS).toString(), "not stored");
            outcomes.put(reference, confirmation(notice));
            return notice;
        }

        void closeUnpaid(String reference) {
            outcomes.put(reference, Result.bankClosedUnpaid(accounts.get(reference).id()));
        }

        @Override public Result query(String direction, String reference, String providerReference) {
            var assignment = accounts.get(reference);
            return outcomes.getOrDefault(reference, assignment != null
                    ? Result.bankAssigned(assignment) : Result.bankClosedUnpaid(null));
        }

        @Override public boolean callbacksAreAuthoritative() { return true; }

        @Override public Callback verifyCallback(Map<String, String> headers, String body) {
            String claimed = headers.get("x-test-bank-signature");
            if (claimed == null || !MessageDigest.isEqual(claimed.getBytes(StandardCharsets.UTF_8),
                    sign(body).getBytes(StandardCharsets.UTF_8))) {
                throw new InvalidCallbackException("Invalid test bank signature");
            }
            var notice = json.readValue(body, Notice.class);
            return new Callback(notice.event(), "test.deposit", "charge", notice.reference(), notice.credit(),
                    confirmation(notice));
        }

        private Result confirmation(Notice notice) {
            return Result.bankCredit(notice.credit(), notice.amount(), notice.currency(), 0L,
                    new Credit(notice.assignment(), OffsetDateTime.parse(notice.receivedAt())));
        }

        String sign(String message) {
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec("temporary-bank-test-only-key".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                return HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
