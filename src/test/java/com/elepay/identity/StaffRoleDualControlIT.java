package com.elepay.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.common.ApiException;
import com.elepay.security.MakerCheckerService;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * One person cannot pass dual control alone: granting a role that makes or checks approvals is itself a
 * maker-checker request, every grant is recorded, and an approval is refused when the checker granted the maker's
 * role or either role is still cooling. The first administrators can still be set up (bootstrap).
 */
@TestPropertySource(properties = "elepay.security.dual-control.enforced=true")
class StaffRoleDualControlIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired JdbcClient db;
    @Autowired MakerCheckerService makerChecker;
    @Autowired NativeAuthService accounts;
    @Autowired StaffRoleGrants grants;
    @Autowired PlatformTransactionManager txManager;
    @Autowired JwtDecoder jwtDecoder;

    TestApi api;
    StaffTokens.Account adminA, adminB, adminC;

    @BeforeEach
    void setUp() {
        api = new TestApi(port);
        // Administrators set up before the grant record existed: no grant rows, so no cooling period.
        adminA = StaffTokens.account(db, "ops_admin", "active");
        adminB = StaffTokens.account(db, "ops_admin", "active");
        adminC = StaffTokens.account(db, "ops_admin", "active");
    }

    private String key(StaffTokens.Account a) {
        return StaffTokens.keySignIn(a, "ops_admin");
    }

    private String roles(UUID id) {
        return db.sql("SELECT roles FROM auth_account WHERE id = :id").param("id", id).query(String.class).single();
    }

    private UUID pendingProposal(String action, UUID resource) {
        return db.sql("""
                SELECT id FROM maker_checker_proposal WHERE action_type = :a AND resource_id = :r AND status = 'PENDING'""")
                .param("a", action).param("r", resource.toString()).query(UUID.class).single();
    }

    private TestApi.Response approve(UUID proposal, String token) {
        return api.call("POST", "/v1/ops/maker-checker/proposals/" + proposal + "/approve", token, null, Map.of());
    }

    @Test
    void aPrivilegedGrantWaitsForADifferentAdministrator() {
        var target = StaffTokens.account(db, "user", "active");
        var held = api.call("PATCH", "/v1/auth/admin/accounts/" + target.id() + "/roles", key(adminA), null,
                Map.of("roles", List.of("finance_ops")));
        assertThat(held.status()).as(held.body().toString()).isEqualTo(202);
        assertThat(held.body().get("code").asString()).isEqualTo("pending_approval");
        assertThat(roles(target.id())).isEqualTo("user");
        UUID proposal = pendingProposal("STAFF_ROLE_GRANT", target.id());

        assertThat(approve(proposal, key(adminA)).status()).as("maker approves own grant").isEqualTo(403);
        assertThat(approve(proposal, StaffTokens.codesSignIn(adminB, "ops_admin")).status())
                .as("no fresh key").isEqualTo(403);
        var ok = approve(proposal, key(adminB));
        assertThat(ok.status()).as(ok.body().toString()).isEqualTo(200);
        assertThat(roles(target.id())).isEqualTo("finance_ops");

        var grant = grants.history(target.id()).getLast();
        assertThat(grant.role()).isEqualTo("finance_ops");
        assertThat(grant.kind()).isEqualTo("dual_control");
        assertThat(grant.grantedByAccountId()).isEqualTo(adminA.id());
        assertThat(grant.approvedByAccountId()).isEqualTo(adminB.id());
        assertThat(grant.proposalId()).isEqualTo(proposal);

        // Non-privileged roles and removals do not wait.
        var helper = StaffTokens.account(db, "user", "active");
        assertThat(api.call("PATCH", "/v1/auth/admin/accounts/" + helper.id() + "/roles", key(adminA), null,
                Map.of("roles", List.of("help_editor"))).status()).isEqualTo(200);
        assertThat(api.call("PATCH", "/v1/auth/admin/accounts/" + target.id() + "/roles", key(adminA), null,
                Map.of("roles", List.of("user"))).status()).isEqualTo(200);
        assertThat(grants.history(target.id()).getLast().action()).isEqualTo("REVOKE");
    }

    @Test
    void aGrantCannotBeApprovedByItsBeneficiaryAndGoesStaleIfTheAccountChanges() {
        // adminB asks for finance_ops on adminC's account: adminC may not approve it.
        assertThat(api.call("PATCH", "/v1/auth/admin/accounts/" + adminC.id() + "/roles", key(adminB), null,
                Map.of("roles", List.of("ops_admin", "finance_ops"))).status()).isEqualTo(202);
        UUID forC = pendingProposal("STAFF_ROLE_GRANT", adminC.id());
        var own = approve(forC, key(adminC));
        assertThat(own.status()).isEqualTo(403);
        assertThat(own.body().get("code").asString()).isEqualTo("maker_checker_self_approval");

        // The account changes before approval: the request is stale and nothing is applied.
        db.sql("UPDATE auth_account SET roles = 'ops_admin,risk_compliance' WHERE id = :id").param("id", adminC.id()).update();
        var stale = approve(forC, key(adminA));
        assertThat(stale.status()).isEqualTo(409);
        assertThat(stale.body().get("code").asString()).isEqualTo("staff_role_change_stale");
        assertThat(roles(adminC.id())).isEqualTo("ops_admin,risk_compliance");
        makerChecker.reject(forC, "cleanup", "test");
    }

    @Test
    void theCheckerCannotBeWhoeverGrantedTheMakersRoleNorUseAFreshRole() {
        // A finance officer whose role adminA granted (and adminB approved) four days ago.
        var finance = StaffTokens.account(db, "finance_ops", "active");
        insertGrant(finance.id(), "finance_ops", adminA.id(), adminB.id(), OffsetDateTime.now().minusDays(4));
        var proposal = makerChecker.propose("SETTLEMENT_RULE_CHANGE", "settlement_rule", "zt-" + UUID.randomUUID(),
                null, Map.of("rule", "test"), "test", finance.email());

        var byGrantor = approve(proposal.id(), key(adminA));
        assertThat(byGrantor.status()).isEqualTo(403);
        assertThat(byGrantor.body().get("code").asString()).isEqualTo("maker_checker_grantor_conflict");

        // A checker whose own ops_admin role is a day old is still cooling.
        var newAdmin = StaffTokens.account(db, "ops_admin", "active");
        insertGrant(newAdmin.id(), "ops_admin", adminB.id(), adminA.id(), OffsetDateTime.now().minusDays(1));
        var cooling = approve(proposal.id(), key(newAdmin));
        assertThat(cooling.status()).isEqualTo(403);
        assertThat(cooling.body().get("code").asString()).isEqualTo("maker_checker_cooling_period");

        var ok = approve(proposal.id(), key(adminC));
        assertThat(ok.status()).as(ok.body().toString()).isEqualTo(200);

        // adminB only approved the finance officer's role, so adminB may check their requests.
        var second = makerChecker.propose("SETTLEMENT_RULE_CHANGE", "settlement_rule", "zt-" + UUID.randomUUID(),
                null, Map.of("rule", "test"), "test", finance.email());
        var byApprover = approve(second.id(), key(adminB));
        assertThat(byApprover.status()).as(byApprover.body().toString()).isEqualTo(200);

        // A maker whose role is still cooling cannot have anything approved.
        var freshFinance = StaffTokens.account(db, "finance_ops", "active");
        insertGrant(freshFinance.id(), "finance_ops", adminA.id(), adminB.id(), OffsetDateTime.now().minusHours(2));
        var early = makerChecker.propose("SETTLEMENT_RULE_CHANGE", "settlement_rule", "zt-" + UUID.randomUUID(),
                null, Map.of("rule", "test"), "test", freshFinance.email());
        assertThat(approve(early.id(), key(adminC)).body().get("code").asString())
                .isEqualTo("maker_checker_cooling_period");
        makerChecker.reject(early.id(), "cleanup", "test");
    }

    @Test
    void whoeverGrantedTheCheckersRoleCannotHaveTheirOwnRequestsCheckedByThem() {
        // adminA set up a second administrator four days ago, and adminB approved it.
        var second = StaffTokens.account(db, "ops_admin", "active");
        insertGrant(second.id(), "ops_admin", adminA.id(), adminB.id(), OffsetDateTime.now().minusDays(4));

        var fromGrantor = makerChecker.propose("SETTLEMENT_RULE_CHANGE", "settlement_rule", "zt-" + UUID.randomUUID(),
                null, Map.of("rule", "test"), "test", adminA.email());
        var refused = approve(fromGrantor.id(), key(second));
        assertThat(refused.status()).isEqualTo(403);
        assertThat(refused.body().get("code").asString()).isEqualTo("maker_checker_grantor_conflict");
        makerChecker.reject(fromGrantor.id(), "cleanup", "test");

        // adminB only approved that role, so the second administrator may check adminB's requests.
        var fromApprover = makerChecker.propose("SETTLEMENT_RULE_CHANGE", "settlement_rule", "zt-" + UUID.randomUUID(),
                null, Map.of("rule", "test"), "test", adminB.email());
        var allowed = approve(fromApprover.id(), key(second));
        assertThat(allowed.status()).as(allowed.body().toString()).isEqualTo(200);
        // Someone with no part in the second administrator's role is checked by them as normal.
        var fromC = makerChecker.propose("SETTLEMENT_RULE_CHANGE", "settlement_rule", "zt-" + UUID.randomUUID(),
                null, Map.of("rule", "test"), "test", adminC.email());
        var ok = approve(fromC.id(), key(second));
        assertThat(ok.status()).as(ok.body().toString()).isEqualTo(200);
    }

    @Test
    void resettingAnotherAdministratorsKeysGoesThroughMakerChecker() {
        var held = api.call("POST", "/v1/auth/admin/accounts/" + adminB.id() + "/security-keys/reset", key(adminA),
                null, Map.of("reason", "lost key"));
        assertThat(held.status()).as(held.body().toString()).isEqualTo(202);
        UUID proposal = pendingProposal("SECURITY_KEY_RESET", adminB.id());
        assertThat(approve(proposal, key(adminA)).status()).isEqualTo(403);
        assertThat(approve(proposal, key(adminB)).body().get("code").asString()).isEqualTo("maker_checker_self_approval");
        var ok = approve(proposal, key(adminC));
        assertThat(ok.status()).as(ok.body().toString()).isEqualTo(200);
        assertThat(db.sql("""
                SELECT count(*) FROM audit_log WHERE action = 'auth.security_keys_reset_by_admin' AND subject = :s""")
                .param("s", "auth_account:" + adminB.id()).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void theFirstAdministratorsAreSetUpWithoutASecondPerson() {
        var target = StaffTokens.account(db, "user", "active");
        var tx = new TransactionTemplate(txManager);
        try {
            tx.executeWithoutResult(status -> {
                status.setRollbackOnly();
                // A fresh install: no main administrator and adminA is the only administrator.
                db.sql("""
                        UPDATE auth_account SET roles = 'user'
                        WHERE id <> :a AND ('ops_admin' = ANY (regexp_split_to_array(trim(roles), '\\s*,\\s*'))
                                         OR 'main_admin' = ANY (regexp_split_to_array(trim(roles), '\\s*,\\s*')))""")
                        .param("a", adminA.id()).update();
                signIn(adminA);
                var actor = Actor.current();
                var view = accounts.updateAccountRolesAndStatus(actor, target.id(), List.of("ops_admin"), null);
                assertThat(view.roles()).containsExactly("ops_admin");
                var grant = grants.history(target.id()).getLast();
                assertThat(grant.kind()).isEqualTo("bootstrap");
                assertThat(grant.grantedByAccountId()).isEqualTo(adminA.id());
                // The new administrator's role still cools before it can be used to approve anything.
                assertThat(grants.approvalConflict(Set.of(adminA.id()), Set.of(target.id())))
                        .hasValueSatisfying(c -> assertThat(c.code()).isEqualTo("maker_checker_cooling_period"));

            });
        } finally {
            SecurityContextHolder.clearContext();
            db.sql("UPDATE maker_checker_proposal SET status = 'REJECTED' WHERE action_type = 'STAFF_ROLE_GRANT' "
                    + "AND status = 'PENDING' AND payload ->> 'email' LIKE 'zt-%'").update();
        }
        assertThat(roles(target.id())).isEqualTo("user");
    }

    @Test
    void suspendingTheOtherAdministratorsDoesNotUnlockABootstrapGrant() {
        var target = StaffTokens.account(db, "user", "active");
        // adminA and adminB become the only administrators, and there is no main administrator. The change is
        // committed (dual control holds in a transaction of its own) and put back afterwards.
        record Saved(UUID id, String roles) {}
        List<Saved> others = db.sql("""
                SELECT id, roles FROM auth_account
                WHERE id NOT IN (:a, :b) AND ('ops_admin' = ANY (regexp_split_to_array(trim(roles), '\\s*,\\s*'))
                                 OR 'main_admin' = ANY (regexp_split_to_array(trim(roles), '\\s*,\\s*')))""")
                .param("a", adminA.id()).param("b", adminB.id())
                .query((rs, i) -> new Saved(rs.getObject("id", UUID.class), rs.getString("roles"))).list();
        try {
            for (Saved o : others) {
                db.sql("UPDATE auth_account SET roles = 'user' WHERE id = :id").param("id", o.id()).update();
            }
            signIn(adminA);
            var actor = Actor.current();
            // Suspending adminB is a direct change...
            accounts.updateAccountRolesAndStatus(actor, adminB.id(), List.of("ops_admin"), "suspended");
            // ...but adminB still counts, so a new administrator still needs a second person.
            assertThatThrownBy(() -> accounts.updateAccountRolesAndStatus(actor, target.id(), List.of("ops_admin"), null))
                    .isInstanceOfSatisfying(ApiException.class,
                            e -> assertThat(e.code()).isEqualTo("pending_approval"));
            assertThat(grants.history(target.id())).noneMatch(g -> "bootstrap".equals(g.kind()));
            assertThat(roles(target.id())).isEqualTo("user");
        } finally {
            SecurityContextHolder.clearContext();
            for (Saved o : others) {
                db.sql("UPDATE auth_account SET roles = :r WHERE id = :id").param("r", o.roles()).param("id", o.id()).update();
            }
            db.sql("UPDATE maker_checker_proposal SET status = 'REJECTED' WHERE action_type = 'STAFF_ROLE_GRANT' "
                    + "AND status = 'PENDING' AND resource_id = :r").param("r", target.id().toString()).update();
        }
    }

    private void signIn(StaffTokens.Account a) {
        var jwt = jwtDecoder.decode(StaffTokens.keySignIn(a, "ops_admin"));
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt,
                List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ops_admin"))));
    }

    private void insertGrant(UUID account, String role, UUID grantedBy, UUID approvedBy, OffsetDateTime at) {
        db.sql("""
                INSERT INTO staff_role_grant (id, account_id, role, action, kind, granted_by, granted_by_account_id,
                                              approved_by, approved_by_account_id, effective_at)
                VALUES (:id, :a, :role, 'GRANT', 'dual_control', 'test', :by, 'test', :ap, :at)""")
                .param("id", UUID.randomUUID()).param("a", account).param("role", role)
                .param("by", grantedBy).param("ap", approvedBy).param("at", at).update();
    }
}
