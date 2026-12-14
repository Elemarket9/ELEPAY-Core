package com.elepay.merchant;

import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.elepay.common.Idempotency;
import com.elepay.identity.Actor;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

/** An invitation grants only the waiter role, on one branch, to the verified recipient. */
@RestController
@RequestMapping("/v1/merchants")
class WaiterInvites {
    private static final SecureRandom RANDOM = new SecureRandom();

    record Issue(@NotNull UUID branchId, @NotBlank @Email @Size(max = 254) String email) {}
    record Issued(UUID id, String token, OffsetDateTime expiresAt) {}
    record Redeem(@NotBlank @Pattern(regexp = "[A-Za-z0-9_-]{43}") String token) {}
    record Accepted(UUID merchantId, UUID branchId) {}
    record Pending(UUID id, String email, UUID branchId, OffsetDateTime expiresAt) {}
    private record Invite(UUID id, UUID merchantId, UUID branchId, String email, String issuedBy) {}

    private final JdbcClient db;
    private final MerchantAccess access;
    private final Audit audit;

    WaiterInvites(JdbcClient db, MerchantAccess access, Audit audit) {
        this.db = db;
        this.access = access;
        this.audit = audit;
    }

    @PostMapping("/{merchantId}/waiter-invites")
    @Transactional
    public ResponseEntity<Issued> issue(@PathVariable UUID merchantId, @Valid @RequestBody Issue request) {
        var manager = access.require(merchantId, MerchantAccess.Permission.MANAGE);
        manager.actor().requireUser();
        requireActiveAndLock(merchantId);
        // Match the membership-update order; recheck authority after taking the merchant lock.
        access.require(merchantId, MerchantAccess.Permission.MANAGE);
        requireBranch(merchantId, request.branchId());

        String email = request.email().toLowerCase(Locale.ROOT);
        db.sql("""
                UPDATE restaurant_waiter_invite SET revoked_at = now()
                WHERE merchant_id = :merchant AND recipient_email = :email
                  AND redeemed_at IS NULL AND revoked_at IS NULL AND expires_at > now()
                """).param("merchant", merchantId).param("email", email).update();
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        UUID id = UUID.randomUUID();
        OffsetDateTime expires = db.sql("""
                INSERT INTO restaurant_waiter_invite
                    (id, merchant_id, branch_id, recipient_email, token_hash, issued_by, expires_at)
                VALUES (:id, :merchant, :branch, :email, :hash, :issuer, now() + interval '24 hours')
                RETURNING expires_at
                """).param("id", id).param("merchant", merchantId).param("branch", request.branchId())
                .param("email", email).param("hash", Idempotency.sha256(token))
                .param("issuer", manager.actor().subject()).query(OffsetDateTime.class).single();
        audit.record(manager.actor().subject(), "merchant.waiter_invite_issued", "merchant:" + merchantId,
                Map.of("invite", id.toString(), "branch", request.branchId().toString()));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Issued(id, token, expires));
    }

    @GetMapping("/{merchantId}/waiter-invites")
    public ResponseEntity<List<Pending>> pending(@PathVariable UUID merchantId) {
        access.require(merchantId, MerchantAccess.Permission.MANAGE).actor().requireUser();
        var rows = db.sql("""
                SELECT id, recipient_email, branch_id, expires_at FROM restaurant_waiter_invite
                WHERE merchant_id = :merchant AND redeemed_at IS NULL AND revoked_at IS NULL AND expires_at > now()
                ORDER BY created_at DESC LIMIT 100
                """).param("merchant", merchantId).query((rs, row) -> new Pending(rs.getObject(1, UUID.class),
                    rs.getString(2), rs.getObject(3, UUID.class), rs.getObject(4, OffsetDateTime.class))).list();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(rows);
    }

    @DeleteMapping("/{merchantId}/waiter-invites/{inviteId}")
    @Transactional
    public ResponseEntity<Void> revoke(@PathVariable UUID merchantId, @PathVariable UUID inviteId) {
        var manager = access.require(merchantId, MerchantAccess.Permission.MANAGE);
        manager.actor().requireUser();
        lockMerchant(merchantId);
        access.require(merchantId, MerchantAccess.Permission.MANAGE);
        int deleted = db.sql("""
                UPDATE restaurant_waiter_invite SET revoked_at = now()
                WHERE merchant_id = :merchant AND id = :id AND redeemed_at IS NULL AND revoked_at IS NULL
                """).param("merchant", merchantId).param("id", inviteId).update();
        if (deleted != 0) audit.record(manager.actor().subject(), "merchant.waiter_invite_revoked",
                "merchant:" + merchantId, Map.of("invite", inviteId.toString()));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/waiter-invites/accept")
    @Transactional
    public Accepted accept(@Valid @RequestBody Redeem request) {
        Actor actor = Actor.current();
        actor.requireUser();
        String email = verifiedEmail();
        String hash = Idempotency.sha256(request.token());
        UUID merchantId = db.sql("""
                SELECT merchant_id FROM restaurant_waiter_invite WHERE token_hash = :hash AND recipient_email = :email
                """).param("hash", hash).param("email", email).query(UUID.class).optional().orElseThrow(WaiterInvites::unavailable);
        requireActiveAndLock(merchantId);
        Invite invite = db.sql("""
                SELECT id, merchant_id, branch_id, recipient_email, issued_by FROM restaurant_waiter_invite
                WHERE token_hash = :hash AND recipient_email = :email
                  AND redeemed_at IS NULL AND revoked_at IS NULL AND expires_at > now()
                FOR UPDATE
                """).param("hash", hash).param("email", email).query((rs, row) -> new Invite(
                    rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                    rs.getString(4), rs.getString(5))).optional().orElseThrow(WaiterInvites::unavailable);
        boolean issuerCanManage = db.sql("""
                SELECT EXISTS (SELECT 1 FROM merchant_member
                    WHERE merchant_id = :merchant AND subject = :issuer AND role IN ('owner', 'admin'))
                """).param("merchant", merchantId).param("issuer", invite.issuedBy()).query(Boolean.class).single();
        if (!issuerCanManage) throw unavailable();
        requireBranch(merchantId, invite.branchId());

        int inserted = db.sql("""
                INSERT INTO merchant_member (merchant_id, subject, role, branch_id)
                VALUES (:merchant, :subject, 'waiter', :branch)
                ON CONFLICT (merchant_id, subject) DO NOTHING
                """).param("merchant", merchantId).param("subject", actor.subject()).param("branch", invite.branchId()).update();
        if (inserted == 0) {
            boolean alreadyAssigned = db.sql("""
                    SELECT EXISTS (SELECT 1 FROM merchant_member
                        WHERE merchant_id = :merchant AND subject = :subject AND role = 'waiter' AND branch_id = :branch)
                    """).param("merchant", merchantId).param("subject", actor.subject()).param("branch", invite.branchId())
                    .query(Boolean.class).single();
            if (!alreadyAssigned) throw ApiException.conflict("staff_role_exists", "Your existing role or branch will not be replaced. Ask the manager to review it.");
        }
        db.sql("UPDATE restaurant_waiter_invite SET redeemed_at = now() WHERE id = :id").param("id", invite.id()).update();
        audit.record(actor.subject(), "merchant.waiter_invite_accepted", "merchant:" + merchantId,
                Map.of("invite", invite.id().toString(), "branch", invite.branchId().toString()));
        return new Accepted(merchantId, invite.branchId());
    }

    static String verifiedEmail() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication instanceof JwtAuthenticationToken jwt
                && Boolean.TRUE.equals(jwt.getToken().getClaims().get("email_verified"))
                && jwt.getToken().getClaims().get("email") instanceof String email && !email.isBlank()) {
            return email.toLowerCase(Locale.ROOT);
        }
        throw ApiException.forbidden("Sign in to an ELEPAY account with a verified email to accept this invite");
    }

    private String lockMerchant(UUID merchantId) {
        return db.sql("SELECT status FROM merchant WHERE id = :merchant FOR UPDATE")
                .param("merchant", merchantId).query(String.class).optional()
                .orElseThrow(() -> ApiException.notFound("Merchant not found"));
    }

    private void requireActiveAndLock(UUID merchantId) {
        if (!"active".equals(lockMerchant(merchantId))) {
            throw ApiException.conflict("merchant_not_active", "An active merchant is required");
        }
    }

    private void requireBranch(UUID merchantId, UUID branchId) {
        boolean open = db.sql("""
                SELECT active FROM merchant_branch WHERE id = :branch AND merchant_id = :merchant FOR SHARE
                """).param("merchant", merchantId).param("branch", branchId).query(Boolean.class).optional().orElse(false);
        if (!open) throw ApiException.badRequest("unknown_branch", "Choose an active branch");
    }

    private static ApiException unavailable() {
        return ApiException.notFound("This invitation is unavailable. Check the account you signed in with or ask for a new invite.");
    }
}
