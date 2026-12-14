package com.elepay.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Custody is on from launch; ops admins switch it off, only the main admin switches it on. */
class CustodySwitchAndMainAdminIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired JdbcClient db;
    @Autowired com.elepay.common.PaymentCustody custody;

    TestApi api;
    String s;

    @AfterEach
    void restore() {
        // Through the service, so its cache is reset and later test classes see custody on immediately.
        custody.setPlatformEnabled(true, "test restore", "test");
    }

    String opsAdmin() { return api.token("admin-" + s + "@elepay.gh", "ops", "ops_admin"); }
    String mainAdmin() { return api.token("owner-" + s + "@elepay.gh", "ops", "ops_admin", "main_admin"); }

    @Test
    void custodyIsOnFromLaunchAndOnlyMainAdminSwitchesItBackOn() {
        api = new TestApi(port);
        s = UUID.randomUUID().toString().substring(0, 8);

        var platform = api.call("GET", "/v1/ops/custody-mode/platform", opsAdmin(), null, null);
        assertThat(platform.status()).isEqualTo(200);
        assertThat(platform.body().get("enabled").asBoolean()).isTrue();
        assertThat(platform.body().get("effectiveMode").asString()).isEqualTo("CUSTODIAL");

        var off = api.call("PUT", "/v1/ops/custody-mode/platform", opsAdmin(), null,
                Map.of("enabled", false, "reason", "incident drill"));
        assertThat(off.status()).as(off.body().toString()).isEqualTo(200);
        assertThat(off.body().get("effectiveMode").asString()).isEqualTo("NON_CUSTODIAL");
        assertThat(api.call("GET", "/v1/ops/custody-mode", opsAdmin(), null, null).body()
                .get("custodial").asBoolean()).isFalse();

        var opsOn = api.call("PUT", "/v1/ops/custody-mode/platform", opsAdmin(), null,
                Map.of("enabled", true, "reason", "back on"));
        assertThat(opsOn.status()).isEqualTo(403);

        var noReason = api.call("PUT", "/v1/ops/custody-mode/platform", mainAdmin(), null, Map.of("enabled", true));
        assertThat(noReason.status()).isEqualTo(400);

        var mainOn = api.call("PUT", "/v1/ops/custody-mode/platform", mainAdmin(), null,
                Map.of("enabled", true, "reason", "drill over"));
        assertThat(mainOn.status()).as(mainOn.body().toString()).isEqualTo(200);
        assertThat(mainOn.body().get("effectiveMode").asString()).isEqualTo("CUSTODIAL");
    }

    @Test
    void onlyMainAdminMovesAMerchantOntoRails() {
        api = new TestApi(port);
        s = UUID.randomUUID().toString().substring(0, 8);
        String owner = api.token("m-" + s);
        UUID merchant = UUID.fromString(api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Rest " + s,
                "tradingName", "Rest " + s, "kind", "merchant", "contactPhone", "0241234567")).body().get("id").asString());
        String path = "/v1/ops/merchants/" + merchant + "/custody-mode";

        var pinOff = api.call("PUT", path, opsAdmin(), null, Map.of("mode", "NON_CUSTODIAL", "reason", "no agreement yet"));
        assertThat(pinOff.status()).as(pinOff.body().toString()).isEqualTo(200);
        assertThat(pinOff.body().get("effectiveMode").asString()).isEqualTo("NON_CUSTODIAL");

        assertThat(api.call("PUT", path, opsAdmin(), null, Map.of("mode", "CUSTODIAL", "reason", "agreement"))
                .status()).isEqualTo(403);
        var pinOn = api.call("PUT", path, mainAdmin(), null, Map.of("mode", "CUSTODIAL", "reason", "agreement MA-1"));
        assertThat(pinOn.status()).as(pinOn.body().toString()).isEqualTo(200);
        assertThat(pinOn.body().get("effectiveMode").asString()).isEqualTo("CUSTODIAL");
    }

    @Test
    void mainAdminIsOneAccountThatOnlyItsHolderCanHandOn() {
        api = new TestApi(port);
        s = UUID.randomUUID().toString().substring(0, 8);
        // Start from no holder so the claim path can be exercised.
        db.sql("""
                UPDATE auth_account SET roles = array_to_string(array_remove(regexp_split_to_array(trim(roles), '\\s*,\\s*'), 'main_admin'), ',')
                WHERE 'main_admin' = ANY (regexp_split_to_array(trim(roles), '\\s*,\\s*'))""").update();
        String a = "first-" + s + "@elepay.gh", b = "second-" + s + "@elepay.gh", c = "third-" + s + "@elepay.gh";
        // Roles typed by hand with spaces must still be recognised.
        UUID aId = account(a, "ops, ops_admin"), bId = account(b, "ops,ops_admin"), cId = account(c, "ops,ops_admin");

        String tokenA = api.token(a, "ops", "ops_admin");
        String tokenB = api.token(b, "ops", "ops_admin");

        // An ops admin cannot grant main_admin.
        assertThat(api.call("PATCH", "/v1/auth/admin/accounts/" + aId + "/roles", tokenB, null,
                Map.of("roles", List.of("ops", "ops_admin", "main_admin"))).status()).isEqualTo(403);

        // While unassigned, an ops admin can claim it once.
        assertThat(api.call("POST", "/v1/auth/admin/main-admin/claim", tokenA, null, null).status()).isEqualTo(200);
        assertThat(roles(aId)).contains("main_admin");
        assertThat(api.call("POST", "/v1/auth/admin/main-admin/claim", tokenB, null, null).status()).isEqualTo(409);

        // Claiming signs A out everywhere; sign in again after the revocation instant.
        try { Thread.sleep(1_100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        // The holder hands it on; it moves, it is not copied.
        String mainA = api.token(a, "ops", "ops_admin", "main_admin");
        var handOver = api.call("PATCH", "/v1/auth/admin/accounts/" + bId + "/roles", mainA, null,
                Map.of("roles", List.of("ops", "ops_admin", "main_admin")));
        assertThat(handOver.status()).as(handOver.body().toString()).isEqualTo(200);
        assertThat(roles(bId)).contains("main_admin");
        assertThat(roles(aId)).doesNotContain("main_admin").contains("ops_admin");

        // Other ops admins cannot suspend or demote the main admin.
        String tokenC = api.token(c, "ops", "ops_admin");
        assertThat(api.call("PATCH", "/v1/auth/admin/accounts/" + bId + "/roles", tokenC, null,
                Map.of("roles", List.of("ops", "ops_admin", "main_admin"), "status", "suspended")).status()).isEqualTo(403);

        // main_admin is never handed to an inactive account. (B was signed out by the hand-over.)
        try { Thread.sleep(1_100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        String mainB = api.token(b, "ops", "ops_admin", "main_admin");
        assertThat(api.call("PATCH", "/v1/auth/admin/accounts/" + cId + "/roles", mainB, null,
                Map.of("roles", List.of("ops", "ops_admin", "main_admin"), "status", "suspended")).status()).isEqualTo(400);
        assertThat(db.sql("SELECT count(*) FROM auth_account WHERE 'main_admin' = ANY (regexp_split_to_array(trim(roles), '\\s*,\\s*'))")
                .query(Long.class).single()).isEqualTo(1L);
    }

    private UUID account(String email, String roles) {
        UUID id = UUID.randomUUID();
        db.sql("""
                INSERT INTO auth_account (id, email, phone, full_name, password_hash, roles, status)
                VALUES (:id, :email, :phone, 'Admin', 'x', :roles, 'active')""")
                .param("id", id).param("email", email).param("phone", "+233" + Math.abs(id.hashCode() % 1_000_000_000))
                .param("roles", roles).update();
        return id;
    }

    private String roles(UUID id) {
        return db.sql("SELECT roles FROM auth_account WHERE id = :id").param("id", id).query(String.class).single();
    }
}
