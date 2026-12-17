package com.elepay.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A fresh install gets its first administrator from deployment configuration, once, and never again. Each case
 * runs in a transaction that is rolled back, because the shared test database already has administrators.
 */
class FirstAdminBootstrapIT extends PostgresTestBase {

    @Autowired private JdbcClient db;
    @Autowired private PlatformTransactionManager txManager;
    @Autowired private StaffRoleGrants grants;
    @Autowired private StaffAccountBinding binding;

    @Test
    void theNamedVerifiedAccountBecomesTheFirstAdministratorOnce() {
        inFreshInstall(() -> {
            String email = "first-admin-" + UUID.randomUUID() + "@example.test";
            UUID account = account(email, "active", true);
            FirstAdminBootstrap bootstrap = bootstrap(email.toUpperCase());

            assertThat(bootstrap.grantIfFirst()).isEqualTo(FirstAdminBootstrap.Outcome.GRANTED);
            assertThat(roles(account)).isEqualTo("user,ops_admin,main_admin");
            assertThat(db.sql("""
                    SELECT count(*) FROM staff_role_grant
                    WHERE account_id = :id AND kind = 'bootstrap' AND granted_by = :by AND action = 'GRANT'""")
                    .param("id", account).param("by", FirstAdminBootstrap.GRANTED_BY).query(Long.class).single())
                    .isEqualTo(2);

            // Running again, or naming another account later, adds nobody.
            String other = "second-admin-" + UUID.randomUUID() + "@example.test";
            UUID second = account(other, "active", true);
            assertThat(bootstrap.grantIfFirst()).isEqualTo(FirstAdminBootstrap.Outcome.ADMIN_EXISTS);
            assertThat(bootstrap(other).grantIfFirst()).isEqualTo(FirstAdminBootstrap.Outcome.ADMIN_EXISTS);
            assertThat(roles(second)).isEqualTo("user");
        });
    }

    @Test
    void anUnverifiedOrInactiveAccountIsNotMadeAdministrator() {
        inFreshInstall(() -> {
            String unverified = "unverified-" + UUID.randomUUID() + "@example.test";
            UUID a = account(unverified, "active", false);
            assertThat(bootstrap(unverified).grantIfFirst()).isEqualTo(FirstAdminBootstrap.Outcome.NO_ACCOUNT);
            assertThat(roles(a)).isEqualTo("user");

            String pending = "pending-" + UUID.randomUUID() + "@example.test";
            UUID b = account(pending, "pending_verification", true);
            assertThat(bootstrap(pending).grantIfFirst()).isEqualTo(FirstAdminBootstrap.Outcome.NO_ACCOUNT);
            assertThat(roles(b)).isEqualTo("user");

            assertThat(bootstrap("nobody-" + UUID.randomUUID() + "@example.test").grantIfFirst())
                    .isEqualTo(FirstAdminBootstrap.Outcome.NO_ACCOUNT);
        });
    }

    @Test
    void anExistingAdministratorEvenSuspendedTurnsTheSettingOff() {
        inFreshInstall(() -> {
            String admin = "suspended-admin-" + UUID.randomUUID() + "@example.test";
            UUID existing = account(admin, "suspended", true);
            db.sql("UPDATE auth_account SET roles = 'user,ops_admin' WHERE id = :id").param("id", existing).update();
            String email = "late-" + UUID.randomUUID() + "@example.test";
            UUID late = account(email, "active", true);

            assertThat(bootstrap(email).grantIfFirst()).isEqualTo(FirstAdminBootstrap.Outcome.ADMIN_EXISTS);
            assertThat(roles(late)).isEqualTo("user");
        });
    }

    @Test
    void withNoEmailConfiguredNothingHappens() {
        inFreshInstall(() -> {
            UUID account = account("blank-" + UUID.randomUUID() + "@example.test", "active", true);
            bootstrap(" ").run();
            assertThat(roles(account)).isEqualTo("user");
        });
    }

    private void inFreshInstall(Runnable body) {
        new TransactionTemplate(txManager).executeWithoutResult(status -> {
            db.sql("""
                    UPDATE auth_account
                    SET roles = array_to_string(array_remove(array_remove(
                            regexp_split_to_array(trim(roles), '\\s*,\\s*'), 'ops_admin'), 'main_admin'), ',')
                    WHERE regexp_split_to_array(trim(roles), '\\s*,\\s*') && ARRAY['ops_admin', 'main_admin']""")
                    .update();
            try {
                body.run();
            } finally {
                status.setRollbackOnly();
            }
        });
    }

    private FirstAdminBootstrap bootstrap(String email) {
        FirstAdminBootstrap b = new FirstAdminBootstrap(db, txManager, email);
        b.setCollaborators(grants, binding, null);
        return b;
    }

    private UUID account(String email, String status, boolean verified) {
        UUID id = UUID.randomUUID();
        db.sql("""
                INSERT INTO auth_account (id, email, phone, full_name, password_hash, roles, status, email_verified_at)
                VALUES (:id, :email, :phone, 'First Admin Test', 'x', 'user', :status,
                        CASE WHEN :verified THEN now() END)""")
                .param("id", id).param("email", email)
                .param("phone", "+23320" + (1_000_000 + (int) (Math.random() * 8_999_999)))
                .param("status", status).param("verified", verified).update();
        return id;
    }

    private String roles(UUID account) {
        return db.sql("SELECT roles FROM auth_account WHERE id = :id").param("id", account)
                .query(String.class).single();
    }
}
