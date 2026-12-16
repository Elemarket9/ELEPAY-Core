package com.elepay.wallet;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.common.PushService;
import com.elepay.identity.KillSwitchService;
import com.elepay.identity.NativeAuthService;
import com.elepay.ledger.Ledger;
import com.elepay.merchant.MerchantAccess;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Regression tests for the 2026-12-13 audit fixes. */
class AuditFixesIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired Ledger ledger;
    @Autowired JdbcClient db;
    @Autowired NativeAuthService nativeAuth;
    @Autowired PushService push;
    @Autowired MerchantAccess merchantAccess;
    @Autowired(required = false) KillSwitchService killSwitch;
    @Autowired TransferLimits limits;

    TestApi api;
    String s;
    String ops;

    @BeforeEach
    void setUp() {
        if (killSwitch != null) killSwitch.setModuleEnabled("consumer-wallet", true, "test setup", "test");
        api = new TestApi(port);
        s = UUID.randomUUID().toString().substring(0, 8);
        ops = api.token("ops-" + s, "ops", "risk_compliance");
    }

    @Test
    void topUpThatWouldBreachTierCapIsReturnedToThePayer() {
        String sub = "cust-" + s;
        String token = api.token(sub);
        UUID customer = api.enroll(ops, sub, TestApi.uniquePhone(), "Esi Over");
        String available = Ledger.code("customer", customer, "available", Ledger.GHS);

        // Top-up accepted while the wallet is empty; the rail has not confirmed yet.
        var topUp = api.call("POST", "/v1/wallet/topups", token, "topup-" + s,
                Map.of("amount", 20_000, "method", "momo", "phone", "0245550005", "network", "mtn"));
        assertThat(topUp.status()).as("topup: %s", topUp.body()).isEqualTo(200);
        UUID op = UUID.fromString(topUp.body().get("id").asString());

        // Meanwhile the wallet fills up to GHS 900 of its GHS 1,000 Tier 1 cap.
        ledger.post(Ledger.Posting.of("fund-" + s, "fill", "topup", List.of(
                Ledger.Leg.debit(Ledger.clearing("sandbox"), 90_000),
                Ledger.Leg.credit(available, 90_000))));
        long inFlightBefore = ledger.balance(Ledger.REFUNDS_IN_FLIGHT);

        // Rail confirms the GHS 200: crediting it would breach the cap, so it is sent back.
        api.call("POST", "/v1/ops/rails/recover", ops, null, null);
        assertThat(db.sql("SELECT status FROM wallet_operation WHERE id = :id").param("id", op)
                .query(String.class).single()).isEqualTo("returned");
        assertThat(ledger.balance(available)).isEqualTo(90_000);
        String refundStatus = db.sql("""
                SELECT status FROM rail_transaction
                WHERE purpose = 'wallet_topup_refund' AND purpose_id = :id AND direction = 'refund'""")
                .param("id", op).query(String.class).single();
        assertThat(refundStatus).isIn("created", "pending", "succeeded");

        // Once the return settles, nothing is left held for it.
        api.call("POST", "/v1/ops/rails/recover", ops, null, null);
        assertThat(db.sql("""
                SELECT status FROM rail_transaction
                WHERE purpose = 'wallet_topup_refund' AND purpose_id = :id""")
                .param("id", op).query(String.class).single()).isEqualTo("succeeded");
        assertThat(ledger.balance(Ledger.REFUNDS_IN_FLIGHT)).isEqualTo(inFlightBefore);
        assertThat(ledger.integrity().ok()).isTrue();
    }

    @Test
    void merchantPaymentAlertsReachOnlyCurrentMembers() {
        String owner = api.token("owner-" + s);
        var created = api.call("POST", "/v1/merchants", owner, null, Map.of(
                "legalName", "Push " + s + " Ltd", "tradingName", "Push " + s, "kind", "merchant",
                "contactPhone", "0241234567"));
        UUID merchant = UUID.fromString(created.body().get("id").asString());

        // An operations user who is not a member cannot subscribe a phone to the merchant's alerts.
        String opsToken = "ops-device-token-" + s + "-abcdefghijkl";
        var opsRegister = api.call("POST", "/v1/notifications/devices", ops, null,
                Map.of("token", opsToken, "platform", "android", "merchantId", merchant.toString()));
        assertThat(opsRegister.status()).isEqualTo(404);

        String ownerToken = "owner-device-token-" + s + "-abcdefghijkl";
        assertThat(api.call("POST", "/v1/notifications/devices", owner, null,
                Map.of("token", ownerToken, "platform", "android", "merchantId", merchant.toString()))
                .status()).isEqualTo(201);

        // A device left behind by someone no longer on the team.
        String leaverToken = "leaver-device-token-" + s + "-abcdefghijkl";
        db.sql("""
                INSERT INTO push_device_token (id, subject, merchant_id, platform, fcm_token, app_id, active)
                VALUES (:id, :sub, :m, 'android', :t, 'merchant-app', TRUE)""")
                .param("id", UUID.randomUUID()).param("sub", "leaver-" + s).param("m", merchant)
                .param("t", leaverToken).update();

        var result = push.sendToMerchant(merchant, merchantAccess.memberSubjects(merchant),
                "Payment Received", "test " + s, Map.of());
        assertThat(result.attempted()).isEqualTo(1);
        assertThat(result.delivered()).isZero();
        assertThat(push.sendToMerchant(merchant, List.of(), "t", "b", Map.of()).attempted()).isZero();
    }

    @Test
    void staleUnverifiedSignUpNoLongerBlocksTheRealOwner() {
        String email = "owner-" + s + "@example.com";
        String squatterPhone = TestApi.uniquePhone();
        UUID squatter = UUID.randomUUID();
        db.sql("""
                INSERT INTO auth_account (id, email, phone, full_name, password_hash, roles, status, created_at, updated_at)
                VALUES (:id, :e, :p, 'Squatter', 'x', 'user', 'pending_verification',
                        now() - interval '2 hours', now() - interval '2 hours')""")
                .param("id", squatter).param("e", email).param("p", squatterPhone).update();

        var challenge = nativeAuth.register("Real Owner", email, TestApi.uniquePhone(), "a-long-passphrase-2026");
        assertThat(challenge).isNotNull();

        var released = db.sql("SELECT email, status FROM auth_account WHERE id = :id").param("id", squatter)
                .query((rs, i) -> new String[]{rs.getString(1), rs.getString(2)}).single();
        assertThat(released[0]).startsWith("released:");
        assertThat(released[1]).isEqualTo("suspended");
    }

    @Test
    void freshUnverifiedSignUpStillHoldsItsEmail() {
        String email = "fresh-" + s + "@example.com";
        nativeAuth.register("First", email, TestApi.uniquePhone(), "a-long-passphrase-2026");
        var second = api.http.post().uri("/v1/auth/register")
                .body(Map.of("fullName", "Second", "email", email, "phone", TestApi.uniquePhone(),
                        "password", "a-long-passphrase-2026"))
                .exchange((req, res) -> res.getStatusCode().value());
        assertThat(second).isEqualTo(409);
    }

    @Test
    void riskOfficerCanMoveAWalletToTier2() {
        String sub = "kyc-" + s;
        UUID customer = api.enroll(ops, sub, TestApi.uniquePhone(), "Kofi Tier");
        var support = api.token("support-" + s, "support_agent");
        assertThat(api.call("PUT", "/v1/ops/customers/" + customer + "/kyc-tier", support, null,
                Map.of("tier", 2, "reason", "upgrade", "evidence", "GHA-000000000-0")).status()).isEqualTo(403);

        var res = api.call("PUT", "/v1/ops/customers/" + customer + "/kyc-tier", ops, null,
                Map.of("tier", 2, "reason", "Ghana Card verified in branch", "evidence", "GHA-000000000-0"));
        assertThat(res.status()).as("kyc: %s", res.body()).isEqualTo(200);
        assertThat(db.sql("SELECT kyc_tier FROM customer WHERE id = :id").param("id", customer)
                .query(Integer.class).single()).isEqualTo(2);
        assertThat(api.call("PUT", "/v1/ops/customers/" + customer + "/kyc-tier", ops, null,
                Map.of("tier", 4, "reason", "x", "evidence", "y")).status()).isEqualTo(400);
    }

    @Test
    void tierCapCountsEveryBucketTheCustomerHolds() {
        UUID customer = api.enroll(ops, "buckets-" + s, TestApi.uniquePhone(), "Ama Buckets");
        ledger.open("customer", customer, "reserved", Ledger.GHS);
        ledger.post(Ledger.Posting.of("fund-" + s, "reserved", "topup", List.of(
                Ledger.Leg.debit(Ledger.clearing("sandbox"), 95_000),
                Ledger.Leg.credit(Ledger.code("customer", customer, "reserved", Ledger.GHS), 95_000))));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> limits.checkCredit(customer, 10_000))
                .hasMessageContaining("maximum balance");
        limits.checkCredit(customer, 5_000);
    }
}
