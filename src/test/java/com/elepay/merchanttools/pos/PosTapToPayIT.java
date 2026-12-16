package com.elepay.merchanttools.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.identity.KillSwitchService;
import com.elepay.ledger.Ledger;
import com.elepay.rails.RailTransactions;
import com.elepay.wallet.Wallets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The customer taps their phone on the till's NFC tag, the live bill opens, and they pay it. */
class PosTapToPayIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired KillSwitchService killSwitch;
    @Autowired JdbcClient db;
    @Autowired Ledger ledger;
    @Autowired RailTransactions rails;

    TestApi api;
    String s, ops, owner, admin;
    UUID merchant, till;

    @BeforeEach
    void setUp() {
        killSwitch.resetForTesting();
        api = new TestApi(port);
        s = UUID.randomUUID().toString().substring(0, 8);
        ops = api.token("ops-" + s, "ops");
        admin = api.token("admin-" + s, "ops", "ops_admin", "risk");
        owner = api.token("owner-" + s);
        merchant = merchant(owner, "Tap Shop " + s);
        till = till(owner, merchant, "TAP-" + s);
    }

    @AfterEach
    void restore() {
        killSwitch.resetForTesting();
    }

    private UUID merchant(String token, String name) {
        UUID id = UUID.fromString(ok(api.call("POST", "/v1/merchants", token, null, Map.of("legalName", name,
                "tradingName", name, "kind", "merchant", "contactPhone", "0241234567"))).body().get("id").asString());
        ok(api.call("POST", "/v1/ops/merchants/" + id + "/review", ops, null, Map.of("decision", "approve")));
        return id;
    }

    private UUID till(String token, UUID merchantId, String serial) {
        var r = ok(api.call("POST", "/v1/pos/terminals/register", token, null, Map.of("merchantId", merchantId,
                "serialNumber", serial, "model", "ELEPAY-T1", "city", "Accra", "region", "Greater Accra",
                "country", "GH", "connectionType", "NETWORK", "manufacturer", "ELEPAY", "manufactureYear", 2026,
                "deviceName", serial)));
        ok(api.call("POST", "/v1/pos/terminals/pair", token, null, Map.of("serialNumber", serial,
                "pairingCode", r.body().get("pairingCode").asString(), "hardwareFingerprint", "fp-" + serial)));
        return UUID.fromString(r.body().get("id").asString());
    }

    private static TestApi.Response ok(TestApi.Response r) {
        assertThat(r.status()).as(String.valueOf(r.body())).isEqualTo(200);
        return r;
    }

    private UUID order(long price) {
        Map<String, Object> body = new HashMap<>();
        body.put("merchantId", merchant.toString());
        body.put("terminalId", till.toString());
        body.put("orderType", "TAKEAWAY");
        body.put("items", List.of(Map.of("itemName", "Waakye", "quantity", 1, "unitPricePesewas", price,
                "discountPesewas", 0, "taxPesewas", 0)));
        body.put("discountPesewas", 0);
        body.put("taxPesewas", 0);
        body.put("tipPesewas", 0);
        return UUID.fromString(ok(api.call("POST", "/v1/pos/orders", owner, UUID.randomUUID().toString(), body))
                .body().get("id").asString());
    }

    private String issueTag() {
        String url = ok(api.call("POST", "/v1/pos/terminals/" + till + "/tap-point", owner, null, null))
                .body().get("url").asString();
        assertThat(url).matches("https?://[^/]+/pay/t/[A-Za-z0-9_-]{22}");
        return url.substring(url.lastIndexOf('/') + 1);
    }

    private TestApi.Response show(UUID order) {
        return api.call("POST", "/v1/pos/orders/" + order + "/tap", owner, null, Map.of("terminalId", till));
    }

    /** The customer's phone is anonymous: no token at all. */
    private TestApi.Response tap(String tag) {
        return api.call("POST", "/v1/public/tap/" + tag, null, null, null);
    }

    private String tapState(String tag) {
        return ok(tap(tag)).body().get("state").asString();
    }

    private String orderStatus(UUID order) {
        return ok(api.call("GET", "/v1/pos/orders/" + order, owner, null, null)).body().get("status").asString();
    }

    private void awaitPaid(UUID order) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!"PAID".equals(orderStatus(order)) && System.nanoTime() < deadline) Thread.sleep(200);
        assertThat(orderStatus(order)).isEqualTo("PAID");
    }

    private void payWithMomo(String reference) {
        ok(api.call("POST", "/v1/public/checkouts/" + reference + "/pay", null, UUID.randomUUID().toString(),
                Map.of("method", "momo", "phone", "0241000000", "network", "mtn")));
        rails.recover(100, true); // the network reports that the customer entered their MoMo PIN
    }

    /** One sale is one inflow: counting it twice doubles the merchant's volume and raises false AML cases. */
    private void assertMonitoredOnce(long amount) {
        assertThat(db.sql("SELECT source || ':' || amount_pesewas FROM aml_monitoring_event WHERE subject_id = :m")
                .param("m", merchant).query(String.class).list()).containsExactly("checkout:" + amount);
    }

    @Test
    @DisplayName("Tap, approve with MoMo: the order is marked paid without the till asking, and the tag goes quiet")
    void tapThenMomo() throws Exception {
        String tag = issueTag();
        assertThat(tapState(tag)).isEqualTo("WAITING");

        UUID order = order(3_000);
        var shown = ok(show(order));
        assertThat(shown.body().get("amountPesewas").asLong()).isEqualTo(3_000);
        var status = ok(api.call("GET", "/v1/pos/orders/" + order + "/tap", owner, null, null)).body();
        assertThat(status.get("waiting").asBoolean()).isTrue();
        assertThat(status.get("tapped").asBoolean()).isFalse();

        var tapped = ok(tap(tag)).body();
        assertThat(tapped.get("state").asString()).isEqualTo("READY");
        assertThat(tapped.get("reference").asString()).isEqualTo(shown.body().get("checkoutRef").asString());
        assertThat(orderStatus(order)).as("a tap alone moves no money").isEqualTo("PENDING");
        assertThat(ok(api.call("GET", "/v1/pos/orders/" + order + "/tap", owner, null, null))
                .body().get("tapped").asBoolean()).isTrue();

        payWithMomo(tapped.get("reference").asString());
        awaitPaid(order);
        assertThat(tapState(tag)).as("the next customer must not see a paid bill").isEqualTo("WAITING");
        assertThat(db.sql("SELECT tender_type FROM pos_tender_payment WHERE order_id = :o").param("o", order)
                .query(String.class).list()).containsExactly("MOMO");
        assertThat(show(order).status()).isEqualTo(409);
        assertMonitoredOnce(3_000);
    }

    @Test
    @DisplayName("Tap, approve with the ELEPAY wallet: the order is marked paid without the till asking")
    void tapThenWallet() throws Exception {
        String tag = issueTag();
        UUID order = order(4_000);
        ok(show(order));
        String reference = ok(tap(tag)).body().get("reference").asString();

        String customerToken = api.token("cust-" + s);
        UUID customer = api.enroll(ops, "cust-" + s, TestApi.uniquePhone(), "Ama Tapper");
        ledger.post(Ledger.Posting.of("tap-fund-" + s, UUID.randomUUID().toString(), "topup", List.of(
                Ledger.Leg.debit(Ledger.clearing("sandbox"), 50_000),
                Ledger.Leg.credit(Wallets.available(customer), 50_000))));
        ok(api.call("POST", "/v1/checkouts/" + reference + "/pay/wallet", customerToken,
                UUID.randomUUID().toString(), Map.of()));

        awaitPaid(order);
        assertThat(db.sql("SELECT tender_type || ':' || amount_pesewas FROM pos_tender_payment WHERE order_id = :o")
                .param("o", order).query(String.class).list()).containsExactly("WALLET:4000");
        // The till's own confirmation arriving late must not record the payment twice.
        ok(api.call("POST", "/v1/pos/orders/" + order + "/digital-checkout/confirm", owner, null, null));
        assertThat(db.sql("SELECT count(*) FROM pos_tender_payment WHERE order_id = :o").param("o", order)
                .query(Long.class).single()).isEqualTo(1);
        assertMonitoredOnce(4_000);
    }

    @Test
    @DisplayName("Showing the same bill again reuses its checkout; showing another bill replaces it on the tag")
    void onlyTheCurrentBillIsShown() {
        String tag = issueTag();
        UUID first = order(1_000);
        String firstRef = ok(show(first)).body().get("checkoutRef").asString();
        assertThat(ok(show(first)).body().get("checkoutRef").asString()).isEqualTo(firstRef);

        UUID second = order(2_000);
        String secondRef = ok(show(second)).body().get("checkoutRef").asString();
        assertThat(secondRef).isNotEqualTo(firstRef);
        assertThat(ok(tap(tag)).body().get("reference").asString()).isEqualTo(secondRef);

        assertThat(api.call("POST", "/v1/pos/orders/" + second + "/digital-checkout/cancel", owner, null, null)
                .status()).isEqualTo(204);
        assertThat(tapState(tag)).isEqualTo("WAITING");
    }

    @Test
    @DisplayName("The tap window closes by itself, and an expired bill can be shown again with a new checkout")
    void windowsExpire() {
        String tag = issueTag();
        UUID order = order(1_500);
        String ref = ok(show(order)).body().get("checkoutRef").asString();
        db.sql("UPDATE pos_tap_session SET expires_at = now() - interval '1 second' WHERE order_id = :o")
                .param("o", order).update();
        assertThat(tapState(tag)).isEqualTo("WAITING");
        assertThat(ok(show(order)).body().get("checkoutRef").asString()).isEqualTo(ref);
        assertThat(tapState(tag)).isEqualTo("READY");

        db.sql("UPDATE checkout SET expires_at = now() - interval '1 minute' WHERE reference = :r").param("r", ref).update();
        assertThat(tapState(tag)).isEqualTo("WAITING");
        String renewed = ok(show(order)).body().get("checkoutRef").asString();
        assertThat(renewed).isNotEqualTo(ref);
        assertThat(ok(tap(tag)).body().get("reference").asString()).isEqualTo(renewed);
    }

    @Test
    @DisplayName("A replaced or revoked tag stops working at once, and a till without a tag says so")
    void tagLifecycle() {
        UUID order = order(1_000);
        var missing = show(order);
        assertThat(missing.status()).isEqualTo(409);
        assertThat(missing.body().get("code").asString()).isEqualTo("tap_tag_missing");

        String old = issueTag();
        String current = issueTag();
        assertThat(tap(old).status()).isEqualTo(404);
        assertThat(tapState(current)).isEqualTo("WAITING");
        assertThat(ok(api.call("DELETE", "/v1/pos/terminals/" + till + "/tap-point", owner, null, null))
                .body().get("active").asBoolean()).isFalse();
        assertThat(tap(current).status()).isEqualTo(404);
        assertThat(tap("not-a-real-tag").status()).isEqualTo(404);
    }

    @Test
    @DisplayName("Another merchant cannot read, replace or use this till's tag")
    void merchantsAreIsolated() {
        issueTag();
        String rival = api.token("rival-" + s);
        UUID rivalMerchant = merchant(rival, "Rival " + s);
        UUID rivalTill = till(rival, rivalMerchant, "RIV-" + s);
        for (String method : List.of("GET", "POST", "DELETE")) {
            assertThat(api.call(method, "/v1/pos/terminals/" + till + "/tap-point", rival, null, null).status())
                    .as(method).isIn(403, 404);
        }
        UUID order = order(1_000);
        assertThat(api.call("POST", "/v1/pos/orders/" + order + "/tap", rival, null, Map.of("terminalId", rivalTill))
                .status()).isIn(403, 404);
        assertThat(api.call("POST", "/v1/pos/orders/" + order + "/tap", owner, null, Map.of("terminalId", rivalTill))
                .status()).isEqualTo(404);
        assertThat(api.call("GET", "/v1/pos/orders/" + order + "/tap", rival, null, null).status()).isIn(403, 404);
        assertThat(api.call("POST", "/v1/pos/orders/" + order + "/tap", null, null, Map.of("terminalId", till))
                .status()).isEqualTo(401);
    }

    @Test
    @DisplayName("Switching ELEPAY payments off stops new tap bills and hides one already on the tag")
    void followsThePaymentSwitch() {
        String tag = issueTag();
        UUID order = order(1_000);
        ok(show(order));
        ok(api.call("POST", "/v1/ops/kill-switch/modules/" + KillSwitchService.POS_ELEPAY_TENDERS, admin, null,
                Map.of("enabled", false, "reason", "cash-only launch")));
        assertThat(show(order).status()).isEqualTo(403);
        var hidden = ok(tap(tag)).body();
        assertThat(hidden.get("state").asString()).isEqualTo("UNAVAILABLE");
        assertThat(hidden.get("reference").isNull()).isTrue();
    }
}
