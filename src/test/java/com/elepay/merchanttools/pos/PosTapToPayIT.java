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
        var shown = ok(show(first)).body();
        String firstRef = shown.get("checkoutRef").asString();
        var repeated = ok(show(first)).body();
        assertThat(repeated.get("checkoutRef").asString()).isEqualTo(firstRef);
        assertThat(repeated.get("expiresAt").asString()).isEqualTo(shown.get("expiresAt").asString());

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

    // ---- signed tags (NTAG 424 DNA) -----------------------------------------------------------

    private static final String UID = "04DE5F1EACC040";

    /** Signs like the tag does, written separately from the code under test. */
    private static Map<String, Object> signedTap(String keyHex, String uid, int counter) throws Exception {
        var hex = java.util.HexFormat.of();
        String ctr = String.format("%06X", counter);
        byte[] c = hex.parseHex(ctr);
        byte[] session = cmac(hex.parseHex(keyHex), hex.parseHex("3CC300010080" + uid + hex.formatHex(new byte[] {c[2], c[1], c[0]})));
        byte[] full = cmac(session, new byte[0]);
        byte[] mac = new byte[8];
        for (int i = 0; i < 8; i++) mac[i] = full[2 * i + 1];
        return Map.of("uid", uid, "counter", ctr, "mac", hex.formatHex(mac));
    }

    private static byte[] cmac(byte[] key, byte[] message) throws Exception {
        var mac = javax.crypto.Mac.getInstance("AESCMAC", new org.bouncycastle.jce.provider.BouncyCastleProvider());
        mac.init(new javax.crypto.spec.SecretKeySpec(key, "AES"));
        return mac.doFinal(message);
    }

    private record SignedTag(String token, String key) {}

    private SignedTag issueSigned() {
        var body = ok(api.call("POST", "/v1/pos/terminals/" + till + "/tap-point", owner, null, Map.of("signed", true))).body();
        assertThat(body.get("signed").asBoolean()).isTrue();
        String url = body.get("url").asString();
        assertThat(url).endsWith("?u=00000000000000&c=000000&m=0000000000000000");
        return new SignedTag(url.substring(url.lastIndexOf('/') + 1, url.indexOf('?')), body.get("signingKey").asString());
    }

    private TestApi.Response tap(String tag, Map<String, Object> proof) {
        return api.call("POST", "/v1/public/tap/" + tag, null, null, proof);
    }

    private static void refused(TestApi.Response r) {
        assertThat(r.status()).isEqualTo(409);
        assertThat(r.body().get("code").asString()).isEqualTo("tap_again");
        assertThat(r.body().toString()).doesNotContain("EP-");
    }

    @Test
    @DisplayName("A signed tag opens the bill once per tap: copies, replays, forgeries and older taps are refused")
    void signedTagRefusesCopies() throws Exception {
        SignedTag tag = issueSigned();
        UUID order = order(2_500);
        String ref = ok(show(order)).body().get("checkoutRef").asString();

        refused(tap(tag.token())); // the bare address, as someone who copied it would send
        refused(tap(tag.token(), signedTap("00000000000000000000000000000000", UID, 5)));

        var first = signedTap(tag.key(), UID, 5);
        assertThat(ok(tap(tag.token(), first)).body().get("reference").asString()).isEqualTo(ref);
        refused(tap(tag.token(), first));
        refused(tap(tag.token(), signedTap(tag.key(), UID, 4)));
        refused(tap(tag.token(), signedTap(tag.key(), "04AAAAAAAAAA80", 6))); // a second tag with the same key
        assertThat(ok(tap(tag.token(), signedTap(tag.key(), UID, 6))).body().get("reference").asString()).isEqualTo(ref);
    }

    @Test
    @DisplayName("A signed tap made early waits for its bill, then can never open the next customer's")
    void signedTapWaitsForOneBill() throws Exception {
        SignedTag tag = issueSigned();
        var early = ok(tap(tag.token(), signedTap(tag.key(), UID, 1))).body();
        assertThat(early.get("state").asString()).isEqualTo("WAITING");
        Map<String, Object> pass = Map.of("pass", early.get("pass").asString());
        assertThat(ok(tap(tag.token(), pass)).body().get("state").asString()).isEqualTo("WAITING");

        UUID mine = order(1_000);
        String ref = ok(show(mine)).body().get("checkoutRef").asString();
        assertThat(ok(tap(tag.token(), pass)).body().get("reference").asString()).isEqualTo(ref);
        assertThat(ok(tap(tag.token(), pass)).body().get("reference").asString()).as("same bill after a lost reply").isEqualTo(ref);

        ok(show(order(9_000)));
        refused(tap(tag.token(), pass));
        db.sql("UPDATE pos_tap_pass SET expires_at = now() - interval '1 second', tap_session_id = NULL WHERE id = :p::uuid")
                .param("p", pass.get("pass")).update();
        refused(tap(tag.token(), pass));
        refused(tap(tag.token(), Map.of("pass", UUID.randomUUID().toString())));
    }

    @Test
    @DisplayName("Two phones replaying one signed tap at the same moment: exactly one gets the bill")
    void signedTapIsSingleUseUnderConcurrency() throws Exception {
        SignedTag tag = issueSigned();
        ok(show(order(1_000)));
        var proof = signedTap(tag.key(), UID, 1);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(8)) {
            var calls = new java.util.ArrayList<java.util.concurrent.Future<Integer>>();
            for (int i = 0; i < 8; i++) calls.add(pool.submit(() -> tap(tag.token(), proof).status()));
            int opened = 0;
            for (var c : calls) if (c.get() == 200) opened++;
            assertThat(opened).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("The signing key is shown once and stored encrypted")
    void signingKeyIsShownOnce() {
        SignedTag tag = issueSigned();
        var again = ok(api.call("GET", "/v1/pos/terminals/" + till + "/tap-point", owner, null, null)).body();
        assertThat(again.get("signed").asBoolean()).isTrue();
        assertThat(again.get("signingKey").isNull()).isTrue();
        String stored = db.sql("SELECT signing_key FROM pos_tap_point WHERE tag_token = :t").param("t", tag.token())
                .query(String.class).single();
        assertThat(stored).startsWith("ENC:v2:").doesNotContain(tag.key());
        assertThat(db.sql("SELECT count(*) FROM audit_log WHERE details::text LIKE :k").param("k", "%" + tag.key() + "%")
                .query(Long.class).single()).isZero();
    }
}
