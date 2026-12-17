package com.elepay.identity;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;

/**
 * The record of who gave which staff role to whom, when, and who approved it ({@code staff_role_grant}).
 *
 * <p>Maker-checker asks this before every approval: neither person may have granted (or approved the grant of)
 * the other's current role, and neither person's role may still be in its cooling period. Together with dual
 * control on the grant itself, this stops one person from creating a second account and approving their own work.
 */
@Service
public class StaffRoleGrants {

    /** Duties that make or check a maker-checker request. A role holding any of them is granted under dual control. */
    static final Set<Duty> APPROVAL_DUTIES = EnumSet.of(Duty.SUPPORT, Duty.APPROVE_SUPPORT, Duty.COMPLAINTS,
            Duty.OPEN_DISPUTES, Duty.RESOLVE_DISPUTES, Duty.ONBOARD, Duty.FINANCE, Duty.RISK, Duty.CHANGE_ROUTES,
            Duty.RUN_PLATFORM, Duty.CHANGE_FINANCE_SETTINGS, Duty.CHANGE_RISK_SETTINGS, Duty.ADMINISTER);

    /** Every staff role that can make or check maker-checker requests (all but the help editor and the auditor). */
    public static final Set<String> DUAL_CONTROL_ROLES = Arrays.stream(StaffRole.values())
            .filter(r -> APPROVAL_DUTIES.stream().anyMatch(d -> d.heldBy(r)))
            .map(StaffRole::code)
            .collect(Collectors.toUnmodifiableSet());

    public record Grant(UUID id, UUID accountId, String role, String action, String kind, String grantedBy,
                        UUID grantedByAccountId, String approvedBy, UUID approvedByAccountId, UUID proposalId,
                        OffsetDateTime effectiveAt) {}

    /** Why an approval must be refused, with a stable problem code. */
    public record Conflict(String code, String message) {}

    private final JdbcClient db;
    private final Duration coolingPeriod;

    @Autowired
    public StaffRoleGrants(JdbcClient db,
                           @Value("${elepay.security.staff-role-grant.cooling-period-hours:72}") long coolingHours) {
        this.db = db;
        this.coolingPeriod = Duration.ofHours(Math.max(0, coolingHours));
    }

    public static boolean needsDualControl(String role) {
        return role != null && DUAL_CONTROL_ROLES.contains(role);
    }

    public Duration coolingPeriod() {
        return coolingPeriod;
    }

    // ---- recording -------------------------------------------------------------------------------------------

    void record(UUID accountId, String role, String action, String kind, String grantedBy, UUID grantedByAccountId,
                String approvedBy, UUID approvedByAccountId, UUID proposalId) {
        db.sql("""
                INSERT INTO staff_role_grant (id, account_id, role, action, kind, granted_by, granted_by_account_id,
                                              approved_by, approved_by_account_id, proposal_id, effective_at)
                VALUES (:id, :account, :role, :action, :kind, :by, :byAccount, :approvedBy, :approvedByAccount,
                        :proposal, clock_timestamp())""")
                .param("id", UUID.randomUUID()).param("account", accountId).param("role", role)
                .param("action", action).param("kind", kind)
                .param("by", grantedBy == null || grantedBy.isBlank() ? "unknown" : grantedBy)
                .param("byAccount", grantedByAccountId)
                .param("approvedBy", approvedBy).param("approvedByAccount", approvedByAccountId)
                .param("proposal", proposalId)
                .update();
    }

    /** Records every staff role added (GRANT) or removed (REVOKE) between {@code before} and {@code after}. */
    void recordChanges(UUID accountId, List<String> before, List<String> after, String kind, String grantedBy,
                       UUID grantedByAccountId, String approvedBy, UUID approvedByAccountId, UUID proposalId) {
        for (String role : after) {
            if (!before.contains(role) && StaffRole.of(role).isPresent()) {
                record(accountId, role, "GRANT", kind, grantedBy, grantedByAccountId, approvedBy, approvedByAccountId,
                        proposalId);
            }
        }
        for (String role : before) {
            if (!after.contains(role) && StaffRole.of(role).isPresent()) {
                record(accountId, role, "REVOKE", kind, grantedBy, grantedByAccountId, approvedBy,
                        approvedByAccountId, proposalId);
            }
        }
    }

    public List<Grant> history(UUID accountId) {
        return db.sql("""
                SELECT id, account_id, role, action, kind, granted_by, granted_by_account_id, approved_by,
                       approved_by_account_id, proposal_id, effective_at
                FROM staff_role_grant WHERE account_id = :a ORDER BY effective_at, id""")
                .param("a", accountId).query(StaffRoleGrants::map).list();
    }

    // ---- identity --------------------------------------------------------------------------------------------

    /** Auth accounts matching any of these identifiers (account id or e-mail, compared case-insensitively). */
    public Set<UUID> accountsFor(Collection<String> identities) {
        List<String> ids = identities == null ? List.of() : identities.stream()
                .filter(s -> s != null && !s.isBlank())
                .map(s -> s.trim().toLowerCase(Locale.ROOT))
                .distinct().toList();
        if (ids.isEmpty()) return Set.of();
        return new LinkedHashSet<>(db.sql("""
                SELECT id FROM auth_account WHERE id::text IN (:ids) OR lower(email) IN (:ids)""")
                .param("ids", ids).query(UUID.class).list());
    }

    /**
     * The auth account of the signed-in caller: the {@code uid} of an ELEPAY token, otherwise the account whose
     * e-mail is the token's subject or verified e-mail. Empty for API keys and callers without an account.
     */
    public Optional<UUID> currentCallerAccount(String subject) {
        List<String> ids = new ArrayList<>();
        if (subject != null) ids.add(subject);
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof JwtAuthenticationToken jwt) {
            var token = jwt.getToken();
            if (token.getSubject() != null) ids.add(token.getSubject());
            String uid = token.getClaimAsString("uid");
            if (uid != null) ids.add(uid);
            String email = token.getClaimAsString("email");
            if (email != null && !Boolean.FALSE.equals(token.getClaims().get("email_verified"))) ids.add(email);
        }
        Set<UUID> found = accountsFor(ids);
        return found.size() == 1 ? Optional.of(found.iterator().next()) : Optional.empty();
    }

    // ---- maker-checker ---------------------------------------------------------------------------------------

    /** The latest grant of each staff role the account still holds and that can make or check approvals. */
    public List<Grant> currentGrants(UUID accountId) {
        String csv = db.sql("SELECT roles FROM auth_account WHERE id = :id").param("id", accountId)
                .query(String.class).optional().orElse("");
        Set<String> held = Arrays.stream(csv.split(",")).map(String::trim).filter(StaffRoleGrants::needsDualControl)
                .collect(Collectors.toSet());
        if (held.isEmpty()) return List.of();
        return db.sql("""
                SELECT DISTINCT ON (role) id, account_id, role, action, kind, granted_by, granted_by_account_id,
                       approved_by, approved_by_account_id, proposal_id, effective_at
                FROM staff_role_grant WHERE account_id = :a
                ORDER BY role, effective_at DESC, id""")
                .param("a", accountId).query(StaffRoleGrants::map).list().stream()
                .filter(g -> "GRANT".equals(g.action()) && held.contains(g.role()))
                .toList();
    }

    /**
     * Why the checker may not approve the maker's request, if at all: the same account on both sides, either person
     * granted the other's current role, or either person's role is still cooling. Approving someone's role grant is
     * not a link: the approver may check that person's requests, so a small team is not left with nobody to check.
     */
    public Optional<Conflict> approvalConflict(Set<UUID> makerAccounts, Set<UUID> checkerAccounts) {
        for (UUID maker : makerAccounts) {
            if (checkerAccounts.contains(maker)) {
                return Optional.of(new Conflict("maker_checker_self_approval",
                        "Dual control violation: the maker and the checker are the same account"));
            }
        }
        // Both ways: a second account set up by one person must neither check that person's requests nor
        // have its own requests checked by them. The reverse direction leaves out bootstrap grants: those were made
        // when nobody else could check them (audited and still cooling), and the first administrators must be able
        // to check each other, as before.
        for (UUID maker : makerAccounts) {
            for (Grant g : currentGrants(maker)) {
                if (linked(g, checkerAccounts)) {
                    return Optional.of(new Conflict("maker_checker_grantor_conflict",
                            "Dual control violation: you granted the " + g.role()
                                    + " role of the person who made this request; someone else must approve it"));
                }
            }
        }
        for (UUID checker : checkerAccounts) {
            for (Grant g : currentGrants(checker)) {
                if (!"bootstrap".equals(g.kind()) && linked(g, makerAccounts)) {
                    return Optional.of(new Conflict("maker_checker_grantor_conflict",
                            "Dual control violation: the person who made this request granted your "
                                    + g.role() + " role; someone else must approve it"));
                }
            }
        }
        OffsetDateTime coolingStart = OffsetDateTime.now().minus(coolingPeriod);
        for (Set<UUID> side : List.of(makerAccounts, checkerAccounts)) {
            for (UUID account : side) {
                for (Grant g : currentGrants(account)) {
                    if (g.effectiveAt().isAfter(coolingStart)) {
                        boolean isChecker = side == checkerAccounts;
                        return Optional.of(new Conflict("maker_checker_cooling_period",
                                "The " + g.role() + " role of the " + (isChecker ? "checker" : "maker")
                                        + " was granted less than " + coolingPeriod.toHours()
                                        + " hours ago; it cannot be used for approvals until "
                                        + g.effectiveAt().plus(coolingPeriod)));
                    }
                }
            }
        }
        return Optional.empty();
    }

    /** Whether any of these accounts granted this role. Approving the grant does not count. */
    private static boolean linked(Grant g, Set<UUID> accounts) {
        return g.grantedByAccountId() != null && accounts.contains(g.grantedByAccountId());
    }

    private static Grant map(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Grant(rs.getObject("id", UUID.class), rs.getObject("account_id", UUID.class),
                rs.getString("role"), rs.getString("action"), rs.getString("kind"), rs.getString("granted_by"),
                rs.getObject("granted_by_account_id", UUID.class), rs.getString("approved_by"),
                rs.getObject("approved_by_account_id", UUID.class), rs.getObject("proposal_id", UUID.class),
                rs.getObject("effective_at", OffsetDateTime.class));
    }
}
