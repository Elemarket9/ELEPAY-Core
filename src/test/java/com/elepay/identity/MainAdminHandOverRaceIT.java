package com.elepay.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.common.ApiException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Two hand-overs of main_admin at the same moment must still leave exactly one holder. */
class MainAdminHandOverRaceIT extends PostgresTestBase {
    private static final List<String> MAIN = List.of("ops", "ops_admin", "main_admin");

    @Autowired JdbcClient db;
    @Autowired NativeAuthService accounts;
    @Autowired PlatformTransactionManager txManager;
    @Autowired JwtDecoder jwtDecoder;

    @Test
    void twoHandOversAtOnceLeaveOneMainAdministrator() throws Exception {
        db.sql("""
                UPDATE auth_account SET roles = array_to_string(array_remove(regexp_split_to_array(trim(roles), '\\s*,\\s*'), 'main_admin'), ',')
                WHERE 'main_admin' = ANY (regexp_split_to_array(trim(roles), '\\s*,\\s*'))""").update();
        var holder = StaffTokens.account(db, "ops,ops_admin,main_admin", "active");
        var first = StaffTokens.account(db, "ops,ops_admin", "active");
        var second = StaffTokens.account(db, "ops,ops_admin", "active");
        // Both requests were signed in while the holder still held main_admin.
        var actor = new Actor(holder.email(), Set.copyOf(MAIN), null, Set.of());

        var firstDone = new CountDownLatch(1);
        var commitFirst = new CountDownLatch(1);
        var firstError = new AtomicReference<Throwable>();
        var secondError = new AtomicReference<Throwable>();

        Thread one = new Thread(() -> {
            try {
                signIn(holder);
                new TransactionTemplate(txManager).executeWithoutResult(status -> {
                    accounts.updateAccountRolesAndStatus(actor, first.id(), MAIN, null);
                    firstDone.countDown();
                    try {
                        commitFirst.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            } catch (Throwable t) {
                firstError.set(t);
                firstDone.countDown();
            } finally {
                SecurityContextHolder.clearContext();
            }
        });
        Thread two = new Thread(() -> {
            try {
                signIn(holder);
                accounts.updateAccountRolesAndStatus(actor, second.id(), MAIN, null);
            } catch (Throwable t) {
                secondError.set(t);
            } finally {
                SecurityContextHolder.clearContext();
            }
        });

        one.start();
        assertThat(firstDone.await(30, TimeUnit.SECONDS)).isTrue();
        assertThat(firstError.get()).isNull();
        // The second hand-over starts while the first is still open, then waits for it.
        two.start();
        Thread.sleep(1_500);
        commitFirst.countDown();
        one.join(30_000);
        two.join(30_000);

        assertThat(firstError.get()).isNull();
        assertThat(db.sql("""
                SELECT id FROM auth_account WHERE 'main_admin' = ANY (regexp_split_to_array(trim(roles), '\\s*,\\s*'))""")
                .query(UUID.class).list()).containsExactly(first.id());
        assertThat(secondError.get()).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo("main_admin_moved"));
    }

    private void signIn(StaffTokens.Account a) {
        var jwt = jwtDecoder.decode(StaffTokens.keySignIn(a, "ops", "ops_admin", "main_admin"));
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    }
}
