package com.elepay.identity;

import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.yubico.webauthn.AssertionRequest;
import com.yubico.webauthn.AssertionResult;
import com.yubico.webauthn.CredentialRepository;
import com.yubico.webauthn.FinishAssertionOptions;
import com.yubico.webauthn.FinishRegistrationOptions;
import com.yubico.webauthn.RegisteredCredential;
import com.yubico.webauthn.RegistrationResult;
import com.yubico.webauthn.RelyingParty;
import com.yubico.webauthn.StartAssertionOptions;
import com.yubico.webauthn.StartRegistrationOptions;
import com.yubico.webauthn.data.AttestationConveyancePreference;
import com.yubico.webauthn.data.AuthenticatorSelectionCriteria;
import com.yubico.webauthn.data.AuthenticatorTransport;
import com.yubico.webauthn.data.ByteArray;
import com.yubico.webauthn.data.PublicKeyCredential;
import com.yubico.webauthn.data.PublicKeyCredentialCreationOptions;
import com.yubico.webauthn.data.PublicKeyCredentialDescriptor;
import com.yubico.webauthn.data.RelyingPartyIdentity;
import com.yubico.webauthn.data.ResidentKeyRequirement;
import com.yubico.webauthn.data.UserIdentity;
import com.yubico.webauthn.data.UserVerificationRequirement;
import com.yubico.webauthn.exception.AssertionFailedException;
import com.yubico.webauthn.exception.RegistrationFailedException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Optional FIDO2 / WebAuthn security keys for privileged staff ({@code ops_admin}, {@code finance_ops}).
 *
 * <ul>
 *   <li>Opt-in: an eligible account registers a key (hardware key or platform passkey). Until then it signs in
 *       with password + email code + SMS code, exactly as before.</li>
 *   <li>Once an account has an active key, the key (or a one-time recovery code) is required on every sign-in,
 *       on top of the password and both codes. It cannot be skipped, or a phisher would simply skip it.</li>
 *   <li>{@code elepay.auth.security-key.required=true} makes keys mandatory: privileged roles are only placed in
 *       the token when the sign-in used a key or recovery code.</li>
 *   <li>Recovery: a backup key, ten one-time recovery codes issued with the first key, and a reset by another
 *       {@code ops_admin}.</li>
 * </ul>
 * Keys are bound to the relying-party ID (the ELEPAY domain), so a look-alike phishing site cannot use them.
 */
@Service
public class SecurityKeyService {

    public static final Set<String> ELIGIBLE_ROLES = Set.of(Actor.OPS_ADMIN, Actor.FINANCE_OPS);
    public static final String AMR_KEY = "hwk";
    public static final String AMR_RECOVERY = "recovery_code";
    static final int RECOVERY_CODE_COUNT = 10;
    static final int MAX_KEYS_PER_ACCOUNT = 10;
    private static final int CEREMONY_TTL_MINUTES = 5;
    private static final char[] RECOVERY_ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();

    public record SecurityKeyView(UUID id, String nickname, OffsetDateTime createdAt, OffsetDateTime lastUsedAt,
                                  List<String> transports) {}

    public record Status(boolean enabled, boolean eligible, boolean required, boolean keyRequiredAtSignIn,
                         List<SecurityKeyView> keys, int recoveryCodesRemaining) {}

    public record RegistrationStart(UUID ceremonyId, String publicKeyOptionsJson) {}

    public record RegistrationFinish(SecurityKeyView key, List<String> recoveryCodes) {}

    public record LoginOptions(UUID ceremonyId, String publicKeyOptionsJson) {}

    private final JdbcClient db;
    private final Audit audit;
    private final DistributedSessionService sessions;
    private final RelyingParty relyingParty;
    private final boolean required;
    private final int ceremonyTtlMinutes;
    private final int maxKeysPerAccount;
    private final int recoveryCodeCount;

    public SecurityKeyService(
            JdbcClient db,
            Audit audit,
            DistributedSessionService sessions,
            String rpId,
            String rpName,
            String origins,
            boolean required) {
        this(db, audit, sessions, rpId, rpName, origins, required,
                CEREMONY_TTL_MINUTES, MAX_KEYS_PER_ACCOUNT, RECOVERY_CODE_COUNT);
    }

    @Autowired
    public SecurityKeyService(
            JdbcClient db,
            @Autowired(required = false) Audit audit,
            @Autowired(required = false) DistributedSessionService sessions,
            @Value("${elepay.auth.security-key.rp-id:}") String rpId,
            @Value("${elepay.auth.security-key.rp-name:ELEPAY}") String rpName,
            @Value("${elepay.auth.security-key.origins:}") String origins,
            @Value("${elepay.auth.security-key.required:false}") boolean required,
            @Value("${elepay.auth.security-key.ceremony-ttl-minutes:5}") int ceremonyTtlMinutes,
            @Value("${elepay.auth.security-key.max-keys-per-account:10}") int maxKeysPerAccount,
            @Value("${elepay.auth.security-key.recovery-code-count:10}") int recoveryCodeCount) {
        this.db = db;
        this.audit = audit;
        this.sessions = sessions;
        this.required = required;
        this.ceremonyTtlMinutes = Math.max(1, ceremonyTtlMinutes);
        this.maxKeysPerAccount = Math.max(1, maxKeysPerAccount);
        this.recoveryCodeCount = Math.max(1, recoveryCodeCount);
        this.relyingParty = buildRelyingParty(db, rpId, rpName, origins);
    }

    static RelyingParty buildRelyingParty(JdbcClient db, String rpId, String rpName, String origins) {
        String id = rpId == null ? "" : rpId.trim();
        Set<String> originSet = Arrays.stream(origins == null ? new String[0] : origins.split(","))
                .map(String::trim).filter(s -> !s.isEmpty())
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (id.isEmpty() || originSet.isEmpty()) {
            return null;
        }
        return RelyingParty.builder()
                .identity(RelyingPartyIdentity.builder().id(id).name(rpName == null || rpName.isBlank() ? "ELEPAY" : rpName).build())
                .credentialRepository(new Repository(db))
                .origins(originSet)
                .attestationConveyancePreference(AttestationConveyancePreference.NONE)
                .allowUntrustedAttestation(true)
                .validateSignatureCounter(true)
                .build();
    }

    // ---- status --------------------------------------------------------------------------------------------

    /** True when WebAuthn is configured (relying-party ID and allowed origins). */
    public boolean enabled() {
        return relyingParty != null;
    }

    /** True when keys are mandatory for privileged roles. */
    public boolean required() {
        return required;
    }

    public static boolean eligible(List<String> roles) {
        return roles != null && roles.stream().anyMatch(ELIGIBLE_ROLES::contains);
    }

    /** Sign-in must include the key step when the account has at least one active key. */
    public boolean keyRequiredAtSignIn(UUID accountId) {
        return activeKeyCount(accountId) > 0;
    }

    public int activeKeyCount(UUID accountId) {
        Integer n = db.sql("SELECT count(*) FROM auth_security_key WHERE account_id = :a AND revoked_at IS NULL")
                .param("a", accountId).query(Integer.class).single();
        return n == null ? 0 : n;
    }

    public Status status(NativeSession session) {
        List<String> dbRoles = rolesOf(session.accountId());
        return new Status(enabled(), eligible(dbRoles), required, keyRequiredAtSignIn(session.accountId()),
                listKeys(session.accountId()), remainingRecoveryCodes(session.accountId()));
    }

    public List<SecurityKeyView> listKeys(UUID accountId) {
        return db.sql("""
                SELECT id, nickname, created_at, last_used_at, transports FROM auth_security_key
                WHERE account_id = :a AND revoked_at IS NULL ORDER BY created_at""")
                .param("a", accountId)
                .query((rs, i) -> new SecurityKeyView(
                        rs.getObject("id", UUID.class), rs.getString("nickname"),
                        rs.getObject("created_at", OffsetDateTime.class),
                        rs.getObject("last_used_at", OffsetDateTime.class),
                        splitTransports(rs.getString("transports"))))
                .list();
    }

    // ---- registration ----------------------------------------------------------------------------------------

    @Transactional
    public RegistrationStart startRegistration(NativeSession session) {
        requireEnabled();
        Account account = requireEligibleAccount(session);
        requireStrongSessionIfKeysExist(session, account.id());
        if (activeKeyCount(account.id()) >= maxKeysPerAccount) {
            throw ApiException.badRequest("too_many_security_keys",
                    "An account can have at most " + maxKeysPerAccount + " security keys");
        }
        ByteArray userHandle = ensureUserHandle(account.id());
        PublicKeyCredentialCreationOptions options = relyingParty.startRegistration(StartRegistrationOptions.builder()
                .user(UserIdentity.builder().name(account.email()).displayName(account.fullName()).id(userHandle).build())
                .authenticatorSelection(AuthenticatorSelectionCriteria.builder()
                        .residentKey(ResidentKeyRequirement.DISCOURAGED)
                        .userVerification(UserVerificationRequirement.PREFERRED)
                        .build())
                .timeout(ceremonyTtlMinutes * 60_000L)
                .build());
        UUID ceremonyId = UUID.randomUUID();
        try {
            db.sql("""
                    INSERT INTO auth_security_key_ceremony (id, account_id, kind, request_json, expires_at)
                    VALUES (:id, :a, 'register', :json, now() + make_interval(mins => :ttl))""")
                    .param("id", ceremonyId).param("a", account.id()).param("json", options.toJson())
                    .param("ttl", ceremonyTtlMinutes).update();
            return new RegistrationStart(ceremonyId, options.toCredentialsCreateJson());
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Could not serialise WebAuthn registration options", e);
        }
    }

    @Transactional
    public RegistrationFinish finishRegistration(NativeSession session, UUID ceremonyId, String credentialJson,
                                                 String nickname) {
        requireEnabled();
        Account account = requireEligibleAccount(session);
        requireStrongSessionIfKeysExist(session, account.id());
        String name = nickname == null ? "" : nickname.strip();
        if (name.isEmpty()) name = "Security key";
        if (name.length() > 60) name = name.substring(0, 60);

        String requestJson = consumeCeremony(ceremonyId, account.id(), "register", null);
        RegistrationResult result;
        try {
            var options = PublicKeyCredentialCreationOptions.fromJson(requestJson);
            result = relyingParty.finishRegistration(FinishRegistrationOptions.builder()
                    .request(options)
                    .response(PublicKeyCredential.parseRegistrationResponseJson(requireJson(credentialJson)))
                    .build());
        } catch (RegistrationFailedException | java.io.IOException e) {
            throw ApiException.badRequest("security_key_registration_failed",
                    "The security key could not be registered. Try again.");
        }

        boolean first = activeKeyCount(account.id()) == 0;
        UUID keyId = UUID.randomUUID();
        String transports = result.getKeyId().getTransports()
                .map(set -> set.stream().map(AuthenticatorTransport::getId).sorted().collect(Collectors.joining(",")))
                .orElse(null);
        db.sql("""
                INSERT INTO auth_security_key
                    (id, account_id, credential_id, public_key_cose, signature_count, aaguid, transports, nickname)
                VALUES (:id, :a, :cid, :pk, :count, :aaguid, :transports, :name)""")
                .param("id", keyId).param("a", account.id())
                .param("cid", result.getKeyId().getId().getBytes())
                .param("pk", result.getPublicKeyCose().getBytes())
                .param("count", result.getSignatureCount())
                .param("aaguid", result.getAaguid().getBytes())
                .param("transports", transports)
                .param("name", name)
                .update();

        List<String> codes = first ? issueRecoveryCodes(account.id()) : null;
        audit("auth.security_key_registered", session, account.id(),
                Map.of("keyId", keyId.toString(), "nickname", name, "firstKey", first));
        if (first && sessions != null) {
            // Sessions opened before the key existed were not key-protected; end them (this one included).
            sessions.revokeAllForUser(account.id().toString(), account.email());
        }
        return new RegistrationFinish(listKeys(account.id()).stream()
                .filter(k -> k.id().equals(keyId)).findFirst().orElseThrow(), codes);
    }

    @Transactional
    public void removeKey(NativeSession session, UUID keyId) {
        Account account = requireAccount(session.accountId());
        requireStrongSessionIfKeysExist(session, account.id());
        int active = activeKeyCount(account.id());
        boolean eligibleNow = eligible(rolesOf(account.id()));
        if (active <= 1 && required && eligibleNow) {
            throw ApiException.badRequest("last_security_key",
                    "Security keys are mandatory; register another key before removing this one");
        }
        int updated = db.sql("""
                UPDATE auth_security_key SET revoked_at = now(), revoked_by = :by, revoked_reason = 'removed_by_owner'
                WHERE id = :id AND account_id = :a AND revoked_at IS NULL""")
                .param("by", session.subject()).param("id", keyId).param("a", account.id()).update();
        if (updated != 1) {
            throw ApiException.notFound("Security key not found");
        }
        if (active == 1) {
            revokeRecoveryCodes(account.id());
        }
        audit("auth.security_key_removed", session, account.id(), Map.of("keyId", keyId.toString(), "lastKey", active == 1));
    }

    @Transactional
    public List<String> regenerateRecoveryCodes(NativeSession session) {
        Account account = requireAccount(session.accountId());
        if (activeKeyCount(account.id()) == 0) {
            throw ApiException.badRequest("no_security_key", "Register a security key before creating recovery codes");
        }
        requireStrongSessionIfKeysExist(session, account.id());
        List<String> codes = issueRecoveryCodes(account.id());
        audit("auth.recovery_codes_regenerated", session, account.id(), Map.of("count", codes.size()));
        return codes;
    }

    /**
     * Another ops_admin removes every key and recovery code of an account (lost keys). The request needs a fresh
     * security-key sign-in and, with dual control on, a different administrator's approval before anything changes.
     */
    @Transactional
    public int adminReset(Actor actor, UUID callerAccountId, UUID targetAccountId, String reason) {
        actor.requireOpsAdmin();
        if (freshAuth != null) freshAuth.require("reset another person's security keys");
        if (callerAccountId != null && callerAccountId.equals(targetAccountId)) {
            throw ApiException.forbidden("Another ops admin must reset your security keys");
        }
        Account target = requireAccount(targetAccountId);
        if (isSameOperatorEmail(target.email(), actor.subject())) {
            throw ApiException.forbidden("Another ops admin must reset your security keys");
        }
        String why = cleanReason(reason);
        DualControlGate gate = dualControl == null ? null : dualControl.getIfAvailable();
        if (gate != null && gate.enforced()) {
            Map<String, Object> payload = new java.util.LinkedHashMap<>();
            payload.put("accountId", target.id().toString());
            payload.put("email", target.email());
            payload.put("reason", why);
            if (callerAccountId != null) payload.put("makerAccountId", callerAccountId.toString());
            gate.hold(DualControlGate.SECURITY_KEY_RESET, "auth_account", target.id().toString(), payload,
                    "Reset security keys of " + target.email() + ": " + why, actor);
        }
        return revokeAll(actor.subject(), target, why, Map.of());
    }

    /** Runs an approved {@link DualControlGate#SECURITY_KEY_RESET}; the checker may not be the key holder. */
    @Transactional
    public int applyApprovedReset(UUID targetAccountId, String reason, String makerSubject, String checkerSubject,
                                  UUID checkerAccountId) {
        Account target = requireAccount(targetAccountId);
        if ((checkerAccountId != null && checkerAccountId.equals(target.id()))
                || isSameOperatorEmail(target.email(), checkerSubject)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "maker_checker_self_approval",
                    "You cannot approve a reset of your own security keys");
        }
        return revokeAll(makerSubject, target, cleanReason(reason), Map.of("approvedBy", checkerSubject));
    }

    private int revokeAll(String bySubject, Account target, String why, Map<String, Object> extra) {
        int revoked = db.sql("""
                UPDATE auth_security_key SET revoked_at = now(), revoked_by = :by, revoked_reason = :why
                WHERE account_id = :a AND revoked_at IS NULL""")
                .param("by", bySubject).param("why", "admin_reset: " + why).param("a", target.id()).update();
        revokeRecoveryCodes(target.id());
        if (sessions != null) sessions.revokeAllForUser(target.id().toString(), target.email());
        if (audit != null) {
            Map<String, Object> details = new java.util.LinkedHashMap<>(Map.of(
                    "email", target.email(), "revokedKeys", revoked, "reason", why));
            details.putAll(extra);
            audit.record(bySubject, "auth.security_keys_reset_by_admin", "auth_account:" + target.id(), details);
        }
        return revoked;
    }

    private static String cleanReason(String reason) {
        String why = reason == null || reason.isBlank() ? "admin_reset" : reason.strip();
        return why.length() > 200 ? why.substring(0, 200) : why;
    }

    private FreshStrongAuth freshAuth;
    private org.springframework.beans.factory.ObjectProvider<DualControlGate> dualControl;

    @Autowired(required = false)
    void setStepUpAndDualControl(FreshStrongAuth freshAuth,
                                 org.springframework.beans.factory.ObjectProvider<DualControlGate> dualControl) {
        this.freshAuth = freshAuth;
        this.dualControl = dualControl;
    }

    static boolean isSameOperatorEmail(String targetEmail, String actorSubject) {
        if (targetEmail == null || targetEmail.isBlank()) return false;
        String normalizedTarget = targetEmail.trim().toLowerCase(Locale.ROOT);
        if (actorSubject != null && normalizedTarget.equals(actorSubject.trim().toLowerCase(Locale.ROOT))) {
            return true;
        }
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken jwt) {
            for (String claim : List.of("email", "preferred_username", "sub")) {
                String value = jwt.getToken().getClaimAsString(claim);
                if (value != null && normalizedTarget.equals(value.trim().toLowerCase(Locale.ROOT))) {
                    return true;
                }
            }
        }
        return false;
    }

    // ---- sign-in -------------------------------------------------------------------------------------------

    /** Starts the key step for an OTP-verified sign-in challenge; null when WebAuthn is not configured. */
    @Transactional
    public LoginOptions startLogin(UUID accountId, UUID loginChallengeId) {
        if (!enabled()) return null;
        AssertionRequest request = relyingParty.startAssertion(StartAssertionOptions.builder()
                .username(accountId.toString())
                .userVerification(UserVerificationRequirement.PREFERRED)
                .timeout(ceremonyTtlMinutes * 60_000L)
                .build());
        UUID ceremonyId = UUID.randomUUID();
        try {
            db.sql("""
                    UPDATE auth_security_key_ceremony SET consumed_at = now()
                    WHERE login_challenge_id = :c AND consumed_at IS NULL""")
                    .param("c", loginChallengeId).update();
            db.sql("""
                    INSERT INTO auth_security_key_ceremony (id, account_id, kind, login_challenge_id, request_json, expires_at)
                    VALUES (:id, :a, 'login', :c, :json, now() + make_interval(mins => :ttl))""")
                    .param("id", ceremonyId).param("a", accountId).param("c", loginChallengeId)
                    .param("json", request.toJson()).param("ttl", ceremonyTtlMinutes).update();
            return new LoginOptions(ceremonyId, request.toCredentialsGetJson());
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Could not serialise WebAuthn assertion request", e);
        }
    }

    /** Verifies a key assertion for the sign-in challenge. Returns false on any failure. */
    @Transactional(noRollbackFor = ApiException.class)
    public boolean finishLogin(UUID accountId, UUID loginChallengeId, String credentialJson) {
        if (!enabled()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "security_key_unavailable",
                    "Security key sign-in is not configured; use a recovery code");
        }
        record Ceremony(UUID id, String requestJson) {}
        Optional<Ceremony> ceremony = db.sql("""
                SELECT id, request_json FROM auth_security_key_ceremony
                WHERE login_challenge_id = :c AND account_id = :a AND kind = 'login'
                  AND consumed_at IS NULL AND expires_at > now()
                ORDER BY created_at DESC LIMIT 1
                FOR UPDATE""")
                .param("c", loginChallengeId).param("a", accountId)
                .query((rs, i) -> new Ceremony(rs.getObject(1, UUID.class), rs.getString(2)))
                .optional();
        if (ceremony.isEmpty()) {
            return false;
        }
        try {
            AssertionResult result = relyingParty.finishAssertion(FinishAssertionOptions.builder()
                    .request(AssertionRequest.fromJson(ceremony.get().requestJson()))
                    .response(PublicKeyCredential.parseAssertionResponseJson(requireJson(credentialJson)))
                    .build());
            if (!result.isSuccess() || !accountId.toString().equals(result.getUsername())) {
                return false;
            }
            int consumed = db.sql("""
                    UPDATE auth_security_key_ceremony SET consumed_at = now()
                    WHERE id = :id AND consumed_at IS NULL""")
                    .param("id", ceremony.get().id()).update();
            if (consumed != 1) {
                return false;
            }
            db.sql("""
                    UPDATE auth_security_key SET signature_count = :count, last_used_at = now()
                    WHERE credential_id = :cid AND account_id = :a AND revoked_at IS NULL""")
                    .param("count", result.getSignatureCount())
                    .param("cid", result.getCredential().getCredentialId().getBytes())
                    .param("a", accountId).update();
            return true;
        } catch (AssertionFailedException | java.io.IOException | IllegalArgumentException e) {
            return false;
        }
    }

    /** Uses one recovery code instead of the key. Single use; returns false if it does not match. */
    @Transactional
    public boolean consumeRecoveryCode(UUID accountId, String rawCode) {
        String normalized = normalizeRecoveryCode(rawCode);
        if (normalized.length() < 12) return false;
        int used = db.sql("""
                UPDATE auth_recovery_code SET used_at = now()
                WHERE account_id = :a AND code_hash = :h AND used_at IS NULL AND revoked_at IS NULL""")
                .param("a", accountId).param("h", sha256Hex(normalized)).update();
        if (used == 1 && audit != null) {
            audit.record("auth_account:" + accountId, "auth.recovery_code_used", "auth_account:" + accountId,
                    Map.of("remaining", remainingRecoveryCodes(accountId)));
        }
        return used == 1;
    }

    public int remainingRecoveryCodes(UUID accountId) {
        Integer n = db.sql("""
                SELECT count(*) FROM auth_recovery_code
                WHERE account_id = :a AND used_at IS NULL AND revoked_at IS NULL""")
                .param("a", accountId).query(Integer.class).single();
        return n == null ? 0 : n;
    }

    // ---- helpers ---------------------------------------------------------------------------------------------

    /** The caller's native session: account id from the {@code uid} claim and the authentication methods. */
    public record NativeSession(UUID accountId, String subject, Set<String> amr) {
        boolean keyVerified() {
            return amr.contains(AMR_KEY) || amr.contains(AMR_RECOVERY);
        }
    }

    private record Account(UUID id, String email, String fullName) {}

    private void requireEnabled() {
        if (!enabled()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "security_key_unavailable",
                    "Security keys are not configured on this server (elepay.auth.security-key.rp-id / origins)");
        }
    }

    private Account requireEligibleAccount(NativeSession session) {
        Account account = requireAccount(session.accountId());
        if (!eligible(rolesOf(account.id()))) {
            throw ApiException.forbidden("Security keys are available to ops_admin and finance_ops accounts");
        }
        return account;
    }

    private void requireStrongSessionIfKeysExist(NativeSession session, UUID accountId) {
        if (activeKeyCount(accountId) > 0 && !session.keyVerified()) {
            throw ApiException.forbidden("Sign in again with your security key to manage keys");
        }
    }

    private Account requireAccount(UUID accountId) {
        return db.sql("SELECT id, email, full_name FROM auth_account WHERE id = :id")
                .param("id", accountId)
                .query((rs, i) -> new Account(rs.getObject("id", UUID.class), rs.getString("email"),
                        rs.getString("full_name")))
                .optional()
                .orElseThrow(() -> ApiException.notFound("Account not found"));
    }

    private List<String> rolesOf(UUID accountId) {
        String csv = db.sql("SELECT roles FROM auth_account WHERE id = :id").param("id", accountId)
                .query(String.class).optional().orElse("");
        return Arrays.stream(csv.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    private ByteArray ensureUserHandle(UUID accountId) {
        byte[] existing = db.sql("SELECT webauthn_user_handle FROM auth_account WHERE id = :id FOR UPDATE")
                .param("id", accountId).query(byte[].class).optional().orElse(null);
        if (existing != null) return new ByteArray(existing);
        byte[] handle = new byte[32];
        RANDOM.nextBytes(handle);
        db.sql("UPDATE auth_account SET webauthn_user_handle = :h WHERE id = :id")
                .param("h", handle).param("id", accountId).update();
        return new ByteArray(handle);
    }

    private String consumeCeremony(UUID ceremonyId, UUID accountId, String kind, UUID loginChallengeId) {
        if (ceremonyId == null) {
            throw ApiException.badRequest("ceremony_required", "Security key request ID is required");
        }
        return db.sql("""
                UPDATE auth_security_key_ceremony SET consumed_at = now()
                WHERE id = :id AND account_id = :a AND kind = :kind AND consumed_at IS NULL AND expires_at > now()
                RETURNING request_json""")
                .param("id", ceremonyId).param("a", accountId).param("kind", kind)
                .query(String.class).optional()
                .orElseThrow(() -> ApiException.badRequest("security_key_request_expired",
                        "This security key request has expired. Start again."));
    }

    List<String> issueRecoveryCodes(UUID accountId) {
        revokeRecoveryCodes(accountId);
        List<String> codes = new ArrayList<>(recoveryCodeCount);
        for (int i = 0; i < recoveryCodeCount; i++) {
            String code = newRecoveryCode();
            codes.add(code);
            db.sql("INSERT INTO auth_recovery_code (id, account_id, code_hash) VALUES (:id, :a, :h)")
                    .param("id", UUID.randomUUID()).param("a", accountId)
                    .param("h", sha256Hex(normalizeRecoveryCode(code))).update();
        }
        return codes;
    }

    private void revokeRecoveryCodes(UUID accountId) {
        db.sql("""
                UPDATE auth_recovery_code SET revoked_at = now()
                WHERE account_id = :a AND used_at IS NULL AND revoked_at IS NULL""")
                .param("a", accountId).update();
    }

    /** 15 characters from a 30-symbol alphabet (about 73 bits), shown as xxxxx-xxxxx-xxxxx. */
    static String newRecoveryCode() {
        StringBuilder sb = new StringBuilder(17);
        for (int i = 0; i < 15; i++) {
            if (i > 0 && i % 5 == 0) sb.append('-');
            sb.append(RECOVERY_ALPHABET[RANDOM.nextInt(RECOVERY_ALPHABET.length)]);
        }
        return sb.toString();
    }

    static String normalizeRecoveryCode(String raw) {
        if (raw == null) return "";
        return raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String requireJson(String json) {
        if (json == null || json.isBlank() || json.length() > 64_000) {
            throw ApiException.badRequest("security_key_response_required", "Security key response is required");
        }
        return json;
    }

    private static List<String> splitTransports(String csv) {
        if (csv == null || csv.isBlank()) return List.of();
        return Arrays.stream(csv.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    private void audit(String action, NativeSession session, UUID accountId, Map<String, ?> details) {
        if (audit != null) {
            audit.record(session.subject(), action, "auth_account:" + accountId, details);
        }
    }

    /** WebAuthn credential storage backed by auth_security_key; the WebAuthn "username" is the account id. */
    static final class Repository implements CredentialRepository {
        private final JdbcClient db;

        Repository(JdbcClient db) {
            this.db = db;
        }

        @Override
        public Set<PublicKeyCredentialDescriptor> getCredentialIdsForUsername(String username) {
            // Registration passes the user's email (UserIdentity.name) to build excludeCredentials;
            // sign-in passes the account id.
            UUID accountId = parse(username);
            if (accountId == null && username != null) {
                accountId = db.sql("SELECT id FROM auth_account WHERE email = :e")
                        .param("e", username).query(UUID.class).optional().orElse(null);
            }
            if (accountId == null) return Set.of();
            return db.sql("""
                    SELECT credential_id, transports FROM auth_security_key
                    WHERE account_id = :a AND revoked_at IS NULL""")
                    .param("a", accountId)
                    .query((rs, i) -> {
                        var builder = PublicKeyCredentialDescriptor.builder()
                                .id(new ByteArray(rs.getBytes("credential_id")));
                        List<String> transports = splitTransports(rs.getString("transports"));
                        if (!transports.isEmpty()) {
                            Set<AuthenticatorTransport> set = transports.stream().map(AuthenticatorTransport::of)
                                    .collect(Collectors.toCollection(java.util.TreeSet::new));
                            builder.transports(set);
                        }
                        return builder.build();
                    })
                    .set();
        }

        @Override
        public Optional<ByteArray> getUserHandleForUsername(String username) {
            UUID accountId = parse(username);
            if (accountId == null) return Optional.empty();
            return db.sql("SELECT webauthn_user_handle FROM auth_account WHERE id = :id AND webauthn_user_handle IS NOT NULL")
                    .param("id", accountId).query(byte[].class).optional().map(ByteArray::new);
        }

        @Override
        public Optional<String> getUsernameForUserHandle(ByteArray userHandle) {
            return db.sql("SELECT id FROM auth_account WHERE webauthn_user_handle = :h")
                    .param("h", userHandle.getBytes()).query(UUID.class).optional().map(UUID::toString);
        }

        @Override
        public Optional<RegisteredCredential> lookup(ByteArray credentialId, ByteArray userHandle) {
            return db.sql("""
                    SELECT k.credential_id, k.public_key_cose, k.signature_count, a.webauthn_user_handle
                    FROM auth_security_key k JOIN auth_account a ON a.id = k.account_id
                    WHERE k.credential_id = :cid AND a.webauthn_user_handle = :h AND k.revoked_at IS NULL""")
                    .param("cid", credentialId.getBytes()).param("h", userHandle.getBytes())
                    .query((rs, i) -> toCredential(rs)).optional();
        }

        @Override
        public Set<RegisteredCredential> lookupAll(ByteArray credentialId) {
            // Includes revoked keys so a revoked credential can never be registered again.
            return db.sql("""
                    SELECT k.credential_id, k.public_key_cose, k.signature_count, a.webauthn_user_handle
                    FROM auth_security_key k JOIN auth_account a ON a.id = k.account_id
                    WHERE k.credential_id = :cid""")
                    .param("cid", credentialId.getBytes())
                    .query((rs, i) -> toCredential(rs)).set();
        }

        private static RegisteredCredential toCredential(java.sql.ResultSet rs) throws java.sql.SQLException {
            byte[] handle = rs.getBytes("webauthn_user_handle");
            return RegisteredCredential.builder()
                    .credentialId(new ByteArray(rs.getBytes("credential_id")))
                    .userHandle(new ByteArray(handle == null ? new byte[0] : handle))
                    .publicKeyCose(new ByteArray(rs.getBytes("public_key_cose")))
                    .signatureCount(rs.getLong("signature_count"))
                    .build();
        }

        private static UUID parse(String username) {
            try {
                return UUID.fromString(username);
            } catch (IllegalArgumentException | NullPointerException e) {
                return null;
            }
        }
    }
}
