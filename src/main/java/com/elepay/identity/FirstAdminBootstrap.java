package com.elepay.identity;

import com.elepay.common.Audit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Sets up the first administrator of a fresh install from deployment configuration, so nobody has to edit the
 * database by hand.
 *
 * <p>The operator sets {@code ELEPAY_FIRST_ADMIN_EMAIL} ({@code elepay.security.first-admin-email}) before the
 * first start. Once an active account with that email exists and has verified the email, it receives
 * {@code ops_admin} and {@code main_admin}. This happens at most once per install: as soon as any account holds
 * either role (active, suspended or unverified), the setting is ignored for good, so it cannot be used later to
 * add a second administrator. There is no API for it; only whoever controls the deployment's configuration can
 * name the account, and only its owner can verify the email.
 *
 * <p>The grant is recorded as a {@code bootstrap} grant by {@code deployment}, audited, and is subject to the
 * usual cooling period like every other bootstrap grant.
 */
@Component
public class FirstAdminBootstrap {

    static final String GRANTED_BY = "deployment:first-admin-email";
    private static final Logger log = LoggerFactory.getLogger(FirstAdminBootstrap.class);

    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final String email;
    private volatile boolean settled;

    private StaffRoleGrants grants;
    private StaffAccountBinding binding;
    private Audit audit;

    public FirstAdminBootstrap(JdbcClient db, PlatformTransactionManager txManager,
                               @Value("${elepay.security.first-admin-email:}") String email) {
        this.db = db;
        this.tx = new TransactionTemplate(txManager);
        this.email = email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
        this.settled = this.email.isEmpty();
    }

    @Autowired(required = false)
    void setCollaborators(StaffRoleGrants grants, StaffAccountBinding binding, Audit audit) {
        this.grants = grants;
        this.binding = binding;
        this.audit = audit;
    }

    @EventListener(ApplicationReadyEvent.class)
    void onReady() {
        run();
    }

    /** The named account may sign up and verify after the first start, so keep looking until an admin exists. */
    @Scheduled(fixedDelayString = "${elepay.security.first-admin.check-ms:60000}",
               initialDelayString = "${elepay.security.first-admin.check-ms:60000}")
    void poll() {
        run();
    }

    void run() {
        if (settled) return;
        try {
            Outcome outcome = tx.execute(st -> grantIfFirst());
            if (outcome == Outcome.GRANTED || outcome == Outcome.ADMIN_EXISTS) settled = true;
        } catch (RuntimeException e) {
            log.warn("First administrator setup failed; it will be tried again", e);
        }
    }

    enum Outcome { GRANTED, ADMIN_EXISTS, NO_ACCOUNT }

    Outcome grantIfFirst() {
        if (email.isEmpty()) return Outcome.ADMIN_EXISTS;
        db.sql("SELECT pg_advisory_xact_lock(hashtext('elepay:main-admin'))").query((rs, i) -> true).single();
        boolean adminExists = db.sql("""
                SELECT EXISTS (SELECT 1 FROM auth_account
                WHERE regexp_split_to_array(trim(roles), '\\s*,\\s*') && ARRAY['ops_admin', 'main_admin'])""")
                .query(Boolean.class).single();
        if (adminExists) return Outcome.ADMIN_EXISTS;
        List<Map.Entry<UUID, String>> accounts = db.sql("""
                SELECT id, roles FROM auth_account
                WHERE lower(email) = :email AND status = 'active' AND email_verified_at IS NOT NULL
                LIMIT 2""")
                .param("email", email)
                .query((rs, i) -> Map.entry(rs.getObject("id", UUID.class),
                        rs.getString("roles") == null ? "" : rs.getString("roles")))
                .list();
        if (accounts.size() != 1) return Outcome.NO_ACCOUNT;
        UUID accountId = accounts.get(0).getKey();
        List<String> roles = new ArrayList<>(Arrays.stream(accounts.get(0).getValue().split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList());
        for (String role : List.of(Actor.OPS_ADMIN, Actor.MAIN_ADMIN)) {
            if (!roles.contains(role)) roles.add(role);
        }
        db.sql("UPDATE auth_account SET roles = :roles, updated_at = now() WHERE id = :id")
                .param("roles", String.join(",", roles)).param("id", accountId).update();
        if (grants != null) {
            grants.record(accountId, Actor.OPS_ADMIN, "GRANT", "bootstrap", GRANTED_BY, null, null, null, null);
            grants.record(accountId, Actor.MAIN_ADMIN, "GRANT", "bootstrap", GRANTED_BY, null, null, null, null);
        }
        if (audit != null) {
            audit.record(GRANTED_BY, "auth.first_admin_bootstrapped", "auth_account:" + accountId,
                    Map.of("roles", List.of(Actor.OPS_ADMIN, Actor.MAIN_ADMIN)));
        }
        if (binding != null) binding.evictAll();
        log.info("First administrator set up from deployment configuration (account {})", accountId);
        return Outcome.GRANTED;
    }
}
