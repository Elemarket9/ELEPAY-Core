package com.elepay.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.security.MakerCheckerService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Staff roles are never taken from the token alone (they are intersected with auth_account on every request), and the
 * most powerful switches need a fresh security-key sign-in. Tokens here look like ELEPAY sign-in tokens.
 */
class StaffAccessZeroTrustIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired JdbcClient db;
    @Autowired StaffAccountBinding binding;
    @Autowired MakerCheckerService makerChecker;

    TestApi api;

    @BeforeEach
    void setUp() {
        api = new TestApi(port);
    }

    private List<String> rolesSeen(String token) {
        var me = api.call("GET", "/v1/auth/me", token, null, null);
        assertThat(me.status()).as(String.valueOf(me.body())).isEqualTo(200);
        return me.body().get("roles").valueStream().map(n -> n.asString()).toList();
    }

    @Test
    void tokenStaffRolesAreCutDownToTheRolesTheServerHolds() {
        var agent = StaffTokens.account(db, "support_agent", "active");
        String inflated = StaffTokens.codesSignIn(agent, "support_agent", "ops_admin", "main_admin", "finance_ops");
        assertThat(rolesSeen(inflated)).containsExactly("support_agent");
        assertThat(api.call("GET", "/v1/auth/admin/accounts", inflated, null, null).status()).isEqualTo(403);
        assertThat(api.call("GET", "/v1/ops/complaints", inflated, null, null).status()).isEqualTo(200);

        // A role removed on the server is gone from the next request once the cache is cleared (at most 30 s otherwise).
        db.sql("UPDATE auth_account SET roles = 'user' WHERE id = :id").param("id", agent.id()).update();
        binding.evictAll();
        assertThat(rolesSeen(inflated)).isEmpty();
        assertThat(api.call("GET", "/v1/ops/complaints", inflated, null, null).status()).isEqualTo(403);
    }

    @Test
    void suspendedAccountsAreRefusedAndUnknownAccountsGetNoStaffRole() {
        var suspended = StaffTokens.account(db, "ops_admin", "suspended");
        assertThat(api.call("GET", "/v1/auth/me", StaffTokens.keySignIn(suspended, "ops_admin"), null, null).status())
                .isEqualTo(401);

        var pending = StaffTokens.account(db, "finance_ops", "pending_verification");
        assertThat(rolesSeen(StaffTokens.codesSignIn(pending, "finance_ops"))).isEmpty();

        var ghost = new StaffTokens.Account(UUID.randomUUID(), "ghost-" + UUID.randomUUID() + "@elepay.test");
        assertThat(rolesSeen(StaffTokens.codesSignIn(ghost, "ops_admin", "user"))).containsExactly("user");

        // uid and subject must name the same account.
        var admin = StaffTokens.account(db, "ops_admin", "active");
        var mismatched = new StaffTokens.Account(admin.id(), "someone-else@elepay.test");
        assertThat(rolesSeen(StaffTokens.codesSignIn(mismatched, "ops_admin"))).isEmpty();
    }

    @Test
    void staffRolesFromAnotherIssuerAreDropped() {
        var admin = StaffTokens.account(db, "ops_admin", "active");
        String foreign = StaffTokens.token("https://login.attacker.example", admin.id(), admin.email(),
                List.of("ops_admin", "user"), List.of("hwk"), Instant.now());
        assertThat(rolesSeen(foreign)).containsExactly("user");
        assertThat(api.call("GET", "/v1/auth/admin/accounts", foreign, null, null).status()).isEqualTo(403);
        assertThat(rolesSeen(StaffTokens.codesSignIn(admin, "ops_admin"))).containsExactly("ops_admin");
    }

    @Test
    void mainAdminIsPinnedToTheOneStoredAccount() {
        var admin = StaffTokens.account(db, "ops_admin", "active");
        assertThat(rolesSeen(StaffTokens.keySignIn(admin, "ops_admin", "main_admin"))).containsExactly("ops_admin");
        assertThat(api.call("PUT", "/v1/ops/custody-mode/platform", StaffTokens.keySignIn(admin, "ops_admin", "main_admin"),
                null, Map.of("enabled", true, "reason", "not the owner")).status()).isEqualTo(403);
    }

    @Test
    void powerfulSwitchesNeedAFreshSecurityKeySignIn() throws Exception {
        var admin = StaffTokens.account(db, "ops_admin", "active");
        var target = StaffTokens.account(db, "user", "active");
        String rolesPath = "/v1/auth/admin/accounts/" + target.id() + "/roles";
        var helpEditor = Map.of("roles", List.of("help_editor"));

        var codesOnly = api.call("PATCH", rolesPath, StaffTokens.codesSignIn(admin, "ops_admin"), null, helpEditor);
        assertThat(codesOnly.status()).isEqualTo(403);
        assertThat(codesOnly.body().get("code").asString()).isEqualTo(FreshStrongAuth.PROBLEM_CODE);
        assertThat(codesOnly.body().get("reason").asString()).isEqualTo("security_key_not_used");

        String stale = StaffTokens.token("elepay-native", admin.id(), admin.email(), List.of("ops_admin"),
                List.of("pwd", "hwk"), Instant.now().minusSeconds(600));
        var tooOld = api.call("PATCH", rolesPath, stale, null, helpEditor);
        assertThat(tooOld.status()).isEqualTo(403);
        assertThat(tooOld.body().get("reason").asString()).isEqualTo("sign_in_too_old");
        for (var call : List.of(
                api.call("PUT", "/v1/ops/custody-mode/platform", stale, null, Map.of("enabled", false, "reason", "x")),
                api.call("POST", "/v1/auth/admin/accounts/" + target.id() + "/security-keys/reset", stale, null, Map.of()),
                api.call("POST", "/v1/auth/admin/main-admin/claim", stale, null, null))) {
            assertThat(call.status()).isEqualTo(403);
            assertThat(call.body().get("code").asString()).isEqualTo(FreshStrongAuth.PROBLEM_CODE);
        }
        assertThat(db.sql("SELECT roles FROM auth_account WHERE id = :id").param("id", target.id())
                .query(String.class).single()).isEqualTo("user");

        // A fresh key sign-in passes, and the grant is recorded with who gave it.
        var done = api.call("PATCH", rolesPath, StaffTokens.keySignIn(admin, "ops_admin"), null, helpEditor);
        assertThat(done.status()).as(done.body().toString()).isEqualTo(200);
        var grant = db.sql("""
                SELECT role, action, kind, granted_by_account_id FROM staff_role_grant WHERE account_id = :a""")
                .param("a", target.id()).query((rs, i) -> List.of(rs.getString(1), rs.getString(2), rs.getString(3),
                        String.valueOf(rs.getObject(4)))).single();
        assertThat(grant).containsExactly("help_editor", "GRANT", "direct", admin.id().toString());

        // Approving a platform-setting change needs it too.
        var proposal = makerChecker.propose("PLATFORM_SETTING_CHANGE", "platform_setting", "zt.test.setting", null,
                Map.of("key", "zt.test.setting", "value", "1"), "test", "someone-else");
        try {
            var approve = api.call("POST", "/v1/ops/maker-checker/proposals/" + proposal.id() + "/approve",
                    StaffTokens.codesSignIn(admin, "ops_admin"), null, Map.of());
            assertThat(approve.status()).isEqualTo(403);
            assertThat(approve.body().get("code").asString()).isEqualTo(FreshStrongAuth.PROBLEM_CODE);
        } finally {
            makerChecker.reject(proposal.id(), "cleanup", "test");
        }
        // Staff role grants and key resets are asked for only through their own screens.
        assertThat(api.call("POST", "/v1/ops/maker-checker/proposals", StaffTokens.keySignIn(admin, "ops_admin"), null,
                Map.of("actionType", "STAFF_ROLE_GRANT", "resourceType", "auth_account", "resourceId",
                        target.id().toString(), "payload", Map.of("roles", List.of("ops_admin")))).status())
                .isEqualTo(400);
    }
}
