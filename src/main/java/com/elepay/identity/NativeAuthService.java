package com.elepay.identity;

import com.elepay.common.RuntimeMode;
import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.elepay.common.Idempotency;
import com.elepay.common.References;
import com.elepay.common.SecretCodeHasher;
import com.elepay.common.VerificationDelivery;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Native ELEPAY authentication with mandatory dual-channel (Email + SMS) verification
 * for account registration, sign-in (2FA), and password reset.
 */
@Service
@org.springframework.core.annotation.Order(2)
public class NativeAuthService implements com.elepay.common.VerifiedPhone {
    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]{2,}$");
    private static final Pattern E164_PATTERN = Pattern.compile("^\\+[1-9]\\d{7,14}$");
    private static final int MAX_LOGIN_FAILURES = 5;
    private static final int LOCKOUT_MINUTES = 15;
    private static final int CHALLENGE_TTL_MINUTES = 10;
    private static final int MAX_CHALLENGE_ATTEMPTS = 5;
    private static final int MAX_RESENDS = 3;
    static final String EMAIL_CODE = "auth-email-code";
    static final String SMS_CODE = "auth-sms-code";

    public record ChallengeResponse(
            UUID challengeId,
            String purpose,
            List<String> channels,
            String maskedEmail,
            String maskedPhone,
            int expiresInSeconds,
            boolean emailVerified,
            boolean smsVerified
    ) {}

    public record AuthUserView(
            UUID id,
            String fullName,
            String email,
            String phone,
            List<String> roles,
            boolean emailVerified,
            boolean phoneVerified,
            String status
    ) {}

    public record VerifyResponse(
            boolean verified,
            boolean emailVerified,
            boolean smsVerified,
            String accessToken,
            String tokenType,
            long expiresInSeconds,
            AuthUserView user,
            /* Both codes are correct; finish with POST /v1/auth/verify-security-key (key or recovery code). */
            boolean securityKeyRequired,
            /* navigator.credentials.get() options as JSON, or null if only a recovery code can be used. */
            String securityKeyOptions,
            /* Keys are mandatory for this account's privileged roles but this sign-in did not use one: the
               token omits those roles until the user registers a key and signs in again with it. */
            boolean securityKeySetupRequired
    ) {
        public VerifyResponse(boolean verified, boolean emailVerified, boolean smsVerified, String accessToken,
                              String tokenType, long expiresInSeconds, AuthUserView user) {
            this(verified, emailVerified, smsVerified, accessToken, tokenType, expiresInSeconds, user,
                    false, null, false);
        }
    }

    private static final int MAX_SECURITY_KEY_ATTEMPTS = 5;

    private final JdbcClient db;
    private final SecurityKeyService securityKeys;
    private final VerificationDelivery verificationDelivery;
    private final Environment env;
    private final Audit audit;
    private final DistributedSessionService sessionService;
    private final BCryptPasswordEncoder passwordEncoder = new BCryptPasswordEncoder();
    private final SecretCodeHasher codeHasher;
    private final String jwtSigningSecret;
    private final long jwtTtlSeconds;
    private final long resendCooldownSeconds;
    private final String jwtIssuer;
    private final String jwtAudience;
    private final int maxLoginFailures;
    private final int lockoutMinutes;
    private final int challengeTtlMinutes;
    private final int maxChallengeAttempts;
    private final int maxResends;
    private final int maxSecurityKeyAttempts;

    public NativeAuthService(
            JdbcClient db,
            VerificationDelivery verificationDelivery,
            Environment env,
            Audit audit,
            DistributedSessionService sessionService,
            SecurityKeyService securityKeys,
            SecretCodeHasher codeHasher,
            String jwtSigningSecret,
            long jwtTtlSeconds,
            long resendCooldownSeconds,
            String jwtIssuer,
            String jwtAudience) {
        this(db, verificationDelivery, env, audit, sessionService, securityKeys, codeHasher,
                jwtSigningSecret, jwtTtlSeconds, resendCooldownSeconds, jwtIssuer, jwtAudience,
                MAX_LOGIN_FAILURES, LOCKOUT_MINUTES, CHALLENGE_TTL_MINUTES,
                MAX_CHALLENGE_ATTEMPTS, MAX_RESENDS, MAX_SECURITY_KEY_ATTEMPTS);
    }

    @Autowired
    public NativeAuthService(
            JdbcClient db,
            VerificationDelivery verificationDelivery,
            Environment env,
            @Autowired(required = false) Audit audit,
            @Autowired(required = false) DistributedSessionService sessionService,
            @Autowired(required = false) SecurityKeyService securityKeys,
            SecretCodeHasher codeHasher,
            @Value("${elepay.auth.jwt-signing-secret:}") String jwtSigningSecret,
            @Value("${elepay.auth.jwt-ttl-seconds:3600}") long jwtTtlSeconds,
            @Value("${elepay.auth.resend-cooldown-seconds:30}") long resendCooldownSeconds,
            @Value("${elepay.auth.jwt-issuer:" + NativeJwtDecoderConfig.DEFAULT_NATIVE_ISSUER + "}") String jwtIssuer,
            @Value("${elepay.auth.jwt-audience:" + NativeJwtDecoderConfig.DEFAULT_NATIVE_AUDIENCE + "}") String jwtAudience,
            @Value("${elepay.auth.max-login-failures:5}") int maxLoginFailures,
            @Value("${elepay.auth.lockout-minutes:15}") int lockoutMinutes,
            @Value("${elepay.auth.challenge-ttl-minutes:10}") int challengeTtlMinutes,
            @Value("${elepay.auth.max-challenge-attempts:5}") int maxChallengeAttempts,
            @Value("${elepay.auth.max-resends:3}") int maxResends,
            @Value("${elepay.auth.max-security-key-attempts:5}") int maxSecurityKeyAttempts) {
        this.db = db;
        this.verificationDelivery = verificationDelivery;
        this.env = env;
        this.audit = audit;
        this.sessionService = sessionService;
        this.securityKeys = securityKeys;
        this.codeHasher = java.util.Objects.requireNonNull(codeHasher, "codeHasher");
        this.jwtSigningSecret = jwtSigningSecret == null ? "" : jwtSigningSecret.trim();
        this.jwtTtlSeconds = Math.max(300, jwtTtlSeconds);
        this.resendCooldownSeconds = Math.max(0, resendCooldownSeconds);
        this.jwtIssuer = (jwtIssuer == null || jwtIssuer.isBlank()) ? NativeJwtDecoderConfig.DEFAULT_NATIVE_ISSUER : jwtIssuer.trim();
        this.jwtAudience = (jwtAudience == null || jwtAudience.isBlank()) ? NativeJwtDecoderConfig.DEFAULT_NATIVE_AUDIENCE : jwtAudience.trim();
        this.maxLoginFailures = Math.max(1, maxLoginFailures);
        this.lockoutMinutes = Math.max(1, lockoutMinutes);
        this.challengeTtlMinutes = Math.max(1, challengeTtlMinutes);
        this.maxChallengeAttempts = Math.max(1, maxChallengeAttempts);
        this.maxResends = Math.max(1, maxResends);
        this.maxSecurityKeyAttempts = Math.max(1, maxSecurityKeyAttempts);
    }

    @Transactional
    public ChallengeResponse register(String fullName, String rawEmail, String rawPhone, String password) {
        String name = fullName == null ? "" : fullName.trim();
        if (name.length() < 2 || name.length() > 120) {
            throw ApiException.badRequest("invalid_name", "Enter your full name (at least 2 characters)");
        }
        String email = normalizeEmail(rawEmail);
        String phone = normalizePhone(rawPhone);
        validatePassword(password);

        // A sign-up that was never verified must not hold an email or phone number forever: anyone who controls
        // only one of the two could otherwise register it with their own other contact and lock the real owner
        // out (they could neither register nor reset). Unverified sign-ups older than the code lifetime release
        // both identifiers and are suspended, so the row stays for audit and can never sign in.
        db.sql("""
                UPDATE auth_account
                SET email = 'released:' || id::text, phone = 'released:' || id::text,
                    status = 'suspended', updated_at = now()
                WHERE (email = :email OR phone = :phone)
                  AND status = 'pending_verification'
                  AND email_verified_at IS NULL AND phone_verified_at IS NULL
                  AND created_at < now() - make_interval(mins => :ttl)""")
                .param("email", email).param("phone", phone).param("ttl", challengeTtlMinutes)
                .update();

        Integer existing = db.sql("SELECT COUNT(*) FROM auth_account WHERE email = :email OR phone = :phone")
                .param("email", email).param("phone", phone)
                .query(Integer.class).single();
        if (existing != null && existing > 0) {
            throw ApiException.conflict("account_exists", "An account with this email or phone number already exists");
        }

        UUID accountId = UUID.randomUUID();
        String hash = passwordEncoder.encode(password);
        db.sql("""
                INSERT INTO auth_account (id, email, phone, full_name, password_hash, roles, status, created_at, updated_at)
                VALUES (:id, :email, :phone, :name, :hash, 'user', 'pending_verification', now(), now())""")
                .param("id", accountId)
                .param("email", email)
                .param("phone", phone)
                .param("name", name)
                .param("hash", hash)
                .update();

        return createAndDispatchChallenge(accountId, email, phone, "register",
                "Verify your ELEPAY account", "account registration");
    }

    @Transactional(noRollbackFor = ApiException.class)
    public ChallengeResponse login(String rawIdentifier, String password) {
        if (rawIdentifier == null || rawIdentifier.isBlank() || password == null || password.isBlank()) {
            throw ApiException.badRequest("credentials_required", "Enter your email or phone number and password");
        }
        AccountRow account = findByIdentifier(rawIdentifier)
                .orElseThrow(() -> ApiException.unauthorized("Invalid email/phone or password"));

        if (isAccountBlocked(account.status())) {
            throw ApiException.forbidden("This account is suspended. Contact ELEPAY support.");
        }
        OffsetDateTime now = OffsetDateTime.now();
        if (account.lockedUntil() != null && account.lockedUntil().isAfter(now)) {
            throw ApiException.forbidden("Too many failed sign-in attempts. Try again later.");
        }
        if (!passwordEncoder.matches(password, account.passwordHash())) {
            int nextAttempts = account.failedAttempts() + 1;
            OffsetDateTime lockUntil = nextAttempts >= maxLoginFailures ? now.plusMinutes(lockoutMinutes) : null;
            db.sql("""
                    UPDATE auth_account
                    SET failed_login_attempts = :attempts, locked_until = :lockUntil, updated_at = now()
                    WHERE id = :id""")
                    .param("attempts", nextAttempts)
                    .param("lockUntil", lockUntil)
                    .param("id", account.id())
                    .update();
            throw ApiException.unauthorized("Invalid email/phone or password");
        }

        if (account.failedAttempts() > 0 || account.lockedUntil() != null) {
            db.sql("UPDATE auth_account SET failed_login_attempts = 0, locked_until = NULL, updated_at = now() WHERE id = :id")
                    .param("id", account.id()).update();
        }

        return createAndDispatchChallenge(account.id(), account.email(), account.phone(), "login",
                "ELEPAY Sign-in Verification Code", "sign-in");
    }

    @Transactional(noRollbackFor = ApiException.class)
    public VerifyResponse verify(UUID challengeId, String emailCode, String smsCode) {
        if (challengeId == null) {
            throw ApiException.badRequest("challenge_required", "Verification challenge ID is required");
        }
        ChallengeRow ch = loadChallengeForUpdate(challengeId);
        if (!"register".equals(ch.purpose()) && !"login".equals(ch.purpose())) {
            throw ApiException.forbidden("This verification challenge cannot be used to sign in");
        }
        OffsetDateTime now = OffsetDateTime.now();
        if (ch.consumedAt() != null) {
            throw ApiException.forbidden("This verification challenge has already been used");
        }
        if (ch.expiresAt().isBefore(now)) {
            throw ApiException.forbidden("Verification codes have expired. Request new codes.");
        }
        if (ch.attempts() >= ch.maxAttempts()) {
            throw ApiException.forbidden("Too many invalid verification attempts. Start again.");
        }

        boolean emailAlreadyVerified = ch.emailVerifiedAt() != null;
        boolean smsAlreadyVerified = ch.smsVerifiedAt() != null;
        boolean emailProvided = emailCode != null && !emailCode.isBlank();
        boolean smsProvided = smsCode != null && !smsCode.isBlank();

        if (!emailProvided && !smsProvided) {
            throw ApiException.badRequest("codes_required", "Enter both the email code and the SMS code");
        }

        boolean emailMatch = emailAlreadyVerified || (emailProvided && codeMatches(EMAIL_CODE, ch.id(), ch.emailCodeHash(), emailCode.trim()));
        boolean smsMatch = smsAlreadyVerified || (smsProvided && codeMatches(SMS_CODE, ch.id(), ch.smsCodeHash(), smsCode.trim()));

        boolean wrongAttempt = (emailProvided && !emailMatch) || (smsProvided && !smsMatch);
        if (wrongAttempt) {
            db.sql("UPDATE auth_verification_challenge SET attempts = attempts + 1 WHERE id = :id")
                    .param("id", challengeId).update();
            if (emailProvided && !emailMatch && smsProvided && !smsMatch) {
                throw ApiException.forbidden("Both the email code and SMS code are invalid");
            }
            if (emailProvided && !emailMatch) {
                throw ApiException.forbidden("Invalid email verification code");
            }
            throw ApiException.forbidden("Invalid SMS verification code");
        }

        OffsetDateTime nextEmailVerifiedAt = emailMatch ? (ch.emailVerifiedAt() != null ? ch.emailVerifiedAt() : now) : null;
        OffsetDateTime nextSmsVerifiedAt = smsMatch ? (ch.smsVerifiedAt() != null ? ch.smsVerifiedAt() : now) : null;
        boolean bothVerified = nextEmailVerifiedAt != null && nextSmsVerifiedAt != null;
        // An account with an active security key needs the key (or a recovery code) as well: the challenge
        // stays open until POST /v1/auth/verify-security-key succeeds.
        boolean keyStep = bothVerified && "login".equals(ch.purpose())
                && securityKeys != null && securityKeys.keyRequiredAtSignIn(ch.accountId());

        db.sql("""
                UPDATE auth_verification_challenge
                SET email_verified_at = :ev,
                    sms_verified_at = :sv,
                    consumed_at = :consumed
                WHERE id = :id""")
                .param("ev", nextEmailVerifiedAt)
                .param("sv", nextSmsVerifiedAt)
                .param("consumed", bothVerified && !keyStep ? now : null)
                .param("id", challengeId)
                .update();

        if (!bothVerified) {
            return new VerifyResponse(false, nextEmailVerifiedAt != null, nextSmsVerifiedAt != null,
                    null, null, 0, null);
        }
        if (keyStep) {
            var options = securityKeys.startLogin(ch.accountId(), challengeId);
            return new VerifyResponse(false, true, true, null, null, 0, null,
                    true, options == null ? null : options.publicKeyOptionsJson(), false);
        }
        return completeSignIn(ch.accountId(), now, List.of());
    }

    /**
     * Second step for accounts with a security key: verifies a WebAuthn assertion, or one recovery code,
     * for a sign-in challenge whose email and SMS codes are already verified, then issues the token.
     */
    @Transactional(noRollbackFor = ApiException.class)
    public VerifyResponse verifySecurityKey(UUID challengeId, String credentialJson, String recoveryCode) {
        if (challengeId == null) {
            throw ApiException.badRequest("challenge_required", "Verification challenge ID is required");
        }
        if (securityKeys == null) {
            throw ApiException.badRequest("security_key_unavailable", "Security keys are not available");
        }
        ChallengeRow ch = loadChallengeForUpdate(challengeId);
        OffsetDateTime now = OffsetDateTime.now();
        if (!"login".equals(ch.purpose()) || ch.emailVerifiedAt() == null || ch.smsVerifiedAt() == null) {
            throw ApiException.forbidden("Enter the email and SMS codes first");
        }
        if (ch.consumedAt() != null) {
            throw ApiException.forbidden("This verification challenge has already been used");
        }
        if (ch.expiresAt().isBefore(now)) {
            throw ApiException.forbidden("This sign-in has expired. Start again.");
        }
        Integer keyAttempts = db.sql("SELECT security_key_attempts FROM auth_verification_challenge WHERE id = :id")
                .param("id", challengeId).query(Integer.class).single();
        if (keyAttempts != null && keyAttempts >= maxSecurityKeyAttempts) {
            throw ApiException.forbidden("Too many failed security key attempts. Start again.");
        }
        if (!securityKeys.keyRequiredAtSignIn(ch.accountId())) {
            throw ApiException.badRequest("no_security_key", "This account has no security key");
        }

        boolean useRecovery = recoveryCode != null && !recoveryCode.isBlank();
        boolean ok = useRecovery
                ? securityKeys.consumeRecoveryCode(ch.accountId(), recoveryCode)
                : securityKeys.finishLogin(ch.accountId(), challengeId, credentialJson);
        if (!ok) {
            db.sql("UPDATE auth_verification_challenge SET security_key_attempts = security_key_attempts + 1 WHERE id = :id")
                    .param("id", challengeId).update();
            throw ApiException.forbidden(useRecovery ? "Invalid or already used recovery code"
                    : "Security key verification failed");
        }
        db.sql("UPDATE auth_verification_challenge SET security_key_verified_at = :now, consumed_at = :now WHERE id = :id")
                .param("now", now).param("id", challengeId).update();
        return completeSignIn(ch.accountId(), now,
                List.of(useRecovery ? SecurityKeyService.AMR_RECOVERY : SecurityKeyService.AMR_KEY));
    }

    private VerifyResponse completeSignIn(UUID accountId, OffsetDateTime now, List<String> extraAmr) {
        AccountRow account = findByIdForUpdate(accountId);
        if (isAccountBlocked(account.status())) {
            throw ApiException.forbidden("This account is suspended. Contact ELEPAY support.");
        }
        int updated = db.sql("""
                UPDATE auth_account
                SET email_verified_at = COALESCE(email_verified_at, :now),
                    phone_verified_at = COALESCE(phone_verified_at, :now),
                    status = 'active',
                    updated_at = now()
                WHERE id = :id AND status NOT IN ('suspended', 'disabled', 'closed')""")
                .param("now", now)
                .param("id", account.id())
                .update();
        if (updated != 1) {
            throw ApiException.forbidden("This account is suspended. Contact ELEPAY support.");
        }

        List<String> roles = parseRoles(account.roles());
        List<String> amr = new ArrayList<>(List.of("pwd", "email_otp", "sms_otp"));
        amr.addAll(extraAmr);
        boolean keyUsed = !extraAmr.isEmpty();
        boolean setupRequired = false;
        if (securityKeys != null && securityKeys.required() && !keyUsed && SecurityKeyService.eligible(roles)) {
            // Mandatory mode: privileged roles only travel in key-verified tokens.
            roles = roles.stream().filter(r -> !SecurityKeyService.ELIGIBLE_ROLES.contains(r)).toList();
            if (roles.isEmpty()) roles = List.of("user");
            setupRequired = true;
        }
        String token = mintJwt(account, roles, amr);
        return new VerifyResponse(
                true,
                true,
                true,
                token,
                "Bearer",
                jwtTtlSeconds,
                new AuthUserView(account.id(), account.fullName(), account.email(), account.phone(), roles, true, true,
                        account.status()),
                false,
                null,
                setupRequired
        );
    }

    @Transactional
    public ChallengeResponse resend(UUID challengeId) {
        if (challengeId == null) {
            throw ApiException.badRequest("challenge_required", "Verification challenge ID is required");
        }
        ChallengeRow ch = loadChallengeForUpdate(challengeId);
        if (ch.consumedAt() != null) {
            throw ApiException.forbidden("This verification challenge has already been completed");
        }
        if (ch.attempts() >= ch.maxAttempts()) {
            throw ApiException.forbidden("Verification challenge is locked due to too many failed attempts");
        }
        if (ch.resendCount() >= maxResends) {
            throw ApiException.forbidden("Maximum code resends reached. Please start sign-in again.");
        }
        OffsetDateTime now = OffsetDateTime.now();
        if (resendCooldownSeconds > 0 && ch.lastSentAt() != null
                && ch.lastSentAt().plusSeconds(resendCooldownSeconds).isAfter(now)) {
            throw ApiException.badRequest("resend_cooldown",
                    "Please wait " + resendCooldownSeconds + " seconds before requesting new codes");
        }

        AccountRow account = findById(ch.accountId());
        if (isAccountBlocked(account.status())) {
            throw ApiException.forbidden("This account is suspended. Contact ELEPAY support.");
        }
        String emailCode = References.digits(6);
        String smsCode = References.digits(6);
        OffsetDateTime expiresAt = now.plusMinutes(challengeTtlMinutes);

        String purposeLabel = switch (ch.purpose()) {
            case "register" -> "account registration";
            case "reset_password" -> "password reset";
            default -> "sign-in";
        };
        var receipt = verificationDelivery.sendBoth(
                account.email(), emailCode,
                account.phone(), smsCode,
                "ELEPAY Verification Codes", purposeLabel);

        db.sql("""
                UPDATE auth_verification_challenge
                SET email_code_hash = :eh,
                    sms_code_hash = :sh,
                    email_verified_at = NULL,
                    sms_verified_at = NULL,
                    resend_count = resend_count + 1,
                    last_sent_at = :now,
                    expires_at = :exp
                WHERE id = :id""")
                .param("eh", codeHasher.hash(EMAIL_CODE, challengeId.toString(), emailCode))
                .param("sh", codeHasher.hash(SMS_CODE, challengeId.toString(), smsCode))
                .param("now", now)
                .param("exp", expiresAt)
                .param("id", challengeId)
                .update();

        return new ChallengeResponse(
                challengeId, ch.purpose(), List.of("email", "sms"),
                receipt.maskedEmail(), receipt.maskedPhone(),
                challengeTtlMinutes * 60, false, false);
    }

    @Transactional
    public ChallengeResponse requestPasswordReset(String rawIdentifier) {
        if (rawIdentifier == null || rawIdentifier.isBlank()) {
            throw ApiException.badRequest("identifier_required", "Enter your email address or phone number");
        }
        var opt = findByIdentifier(rawIdentifier);
        if (opt.isEmpty()) {
            // Return a synthetic non-enumerating response shape when account is unknown.
            return new ChallengeResponse(
                    UUID.randomUUID(), "reset_password", List.of("email", "sms"),
                    "***", "****", challengeTtlMinutes * 60, false, false);
        }
        AccountRow account = opt.get();
        if (isAccountBlocked(account.status())) {
            return new ChallengeResponse(
                    UUID.randomUUID(), "reset_password", List.of("email", "sms"),
                    "***", "****", challengeTtlMinutes * 60, false, false);
        }
        return createAndDispatchChallenge(account.id(), account.email(), account.phone(), "reset_password",
                "ELEPAY Password Reset Codes", "password reset");
    }

    @Transactional(noRollbackFor = ApiException.class)
    public void resetPassword(UUID challengeId, String emailCode, String smsCode, String newPassword) {
        validatePassword(newPassword);
        ChallengeRow ch = loadChallengeForUpdate(challengeId);
        if (!"reset_password".equals(ch.purpose())) {
            throw ApiException.badRequest("invalid_challenge", "Invalid password reset challenge");
        }
        AccountRow account = findById(ch.accountId());
        if (isAccountBlocked(account.status())) {
            throw ApiException.forbidden("This account is suspended. Contact ELEPAY support.");
        }
        OffsetDateTime now = OffsetDateTime.now();
        if (ch.consumedAt() != null || ch.expiresAt().isBefore(now) || ch.attempts() >= ch.maxAttempts()) {
            throw ApiException.forbidden("Password reset challenge is invalid or expired");
        }
        boolean emailOk = emailCode != null && !emailCode.isBlank() && codeMatches(EMAIL_CODE, ch.id(), ch.emailCodeHash(), emailCode.trim());
        boolean smsOk = smsCode != null && !smsCode.isBlank() && codeMatches(SMS_CODE, ch.id(), ch.smsCodeHash(), smsCode.trim());
        if (!emailOk || !smsOk) {
            db.sql("UPDATE auth_verification_challenge SET attempts = attempts + 1 WHERE id = :id")
                    .param("id", challengeId).update();
            throw ApiException.forbidden("Both the email code and SMS code must be valid");
        }
        String newHash = passwordEncoder.encode(newPassword);
        db.sql("""
                UPDATE auth_account
                SET password_hash = :hash, failed_login_attempts = 0, locked_until = NULL, updated_at = now()
                WHERE id = :id""")
                .param("hash", newHash).param("id", ch.accountId()).update();
        db.sql("""
                UPDATE auth_verification_challenge
                SET email_verified_at = :now, sms_verified_at = :now, consumed_at = :now
                WHERE id = :id""")
                .param("now", now).param("id", challengeId).update();
        if (sessionService != null) {
            sessionService.revokeAllForUser(account.id().toString(), account.email());
        }
    }

    /** Revokes a specific JWT session on explicit logout. */
    @Transactional
    public void logout(String jti) {
        if (sessionService != null && jti != null && !jti.isBlank()) {
            sessionService.revokeToken(jti, Duration.ofSeconds(jwtTtlSeconds));
        }
    }

    public static final java.util.Set<String> ALLOWED_ROLES = java.util.stream.Stream.concat(
            java.util.stream.Stream.of("user"), StaffRole.codes().stream())
            .collect(java.util.stream.Collectors.toUnmodifiableSet());

    public record CallerProfile(
            String subject,
            List<String> roles,
            String primaryRole,
            boolean isOps,
            boolean isOpsAdmin,
            String fullName,
            String email,
            String phone
    ) {}

    @Override
    public java.util.Optional<String> verifiedPhone(String subject, boolean walletPayment) {
        return db.sql("SELECT phone FROM auth_account WHERE lower(email) = lower(:s) AND phone_verified_at IS NOT NULL")
                .param("s", subject).query(String.class).optional();
    }

    public CallerProfile currentProfile(Actor actor) {
        actor.requireUser();
        var accountOpt = findByIdentifier(actor.subject());
        List<String> roles = actor.roles().stream().sorted().toList();
        return new CallerProfile(
                actor.subject(),
                roles,
                actor.primaryRole(),
                actor.isOps(),
                actor.isOpsAdmin(),
                accountOpt.map(AccountRow::fullName).orElse(null),
                accountOpt.map(AccountRow::email).orElse(null),
                accountOpt.map(AccountRow::phone).orElse(null)
        );
    }

    /**
     * Lets an ops admin take the main_admin role when no account holds it (for example a fresh install
     * created after the migration that assigns it). Afterwards only a transfer by the holder moves it.
     */
    @Transactional
    public CallerProfile claimMainAdmin(Actor actor) {
        actor.requireUser();
        actor.requireOpsAdmin();
        if (freshAuth != null) freshAuth.require("claim the main administrator role");
        db.sql("SELECT pg_advisory_xact_lock(hashtext('elepay:main-admin'))").query((rs, i) -> true).single();
        boolean taken = db.sql("""
                SELECT EXISTS (SELECT 1 FROM auth_account
                WHERE 'main_admin' = ANY (regexp_split_to_array(trim(roles), '\\s*,\\s*')))""")
                .query(Boolean.class).single();
        if (taken) throw ApiException.conflict("main_admin_exists", "A main administrator already exists");
        List<UUID> claimed = db.sql("""
                UPDATE auth_account SET roles = roles || ',main_admin', updated_at = now()
                WHERE lower(email) = lower(:s) AND status = 'active'
                  AND 'ops_admin' = ANY (regexp_split_to_array(trim(roles), '\\s*,\\s*'))
                RETURNING id""")
                .param("s", actor.subject()).query(UUID.class).list();
        if (claimed.size() != 1) throw ApiException.forbidden("Only an active administrator account can claim main_admin");
        if (grants != null) {
            grants.record(claimed.get(0), Actor.MAIN_ADMIN, "GRANT", "claim", actor.subject(), claimed.get(0),
                    null, null, null);
        }
        if (binding != null) binding.evictAll();
        if (audit != null) {
            audit.record(actor.subject(), "auth.main_admin_claimed", "auth_account:" + actor.subject(), Map.of());
        }
        if (sessionService != null) sessionService.revokeAllForUser(null, actor.subject());
        return currentProfile(actor);
    }

    /** Staff first, then the newest accounts; or the accounts matching a name, email or phone. */
    public List<AuthUserView> listAccounts(Actor actor, String query) {
        actor.requireOpsAdmin();
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        return db.sql("""
                SELECT id, full_name, email, phone, roles, email_verified_at, phone_verified_at, status
                FROM auth_account
                WHERE :q = '' OR position(:q in lower(full_name)) > 0 OR position(:q in lower(email)) > 0
                      OR position(:q in phone) > 0
                ORDER BY (trim(roles) IN ('', 'user')), created_at DESC
                LIMIT 200""")
                .param("q", q)
                .query((rs, i) -> new AuthUserView(
                        rs.getObject("id", UUID.class),
                        rs.getString("full_name"),
                        rs.getString("email"),
                        rs.getString("phone"),
                        parseRoles(rs.getString("roles")),
                        rs.getObject("email_verified_at", OffsetDateTime.class) != null,
                        rs.getObject("phone_verified_at", OffsetDateTime.class) != null,
                        rs.getString("status")
                ))
                .list();
    }

    @Transactional
    public AuthUserView updateAccountRolesAndStatus(Actor actor, UUID accountId, List<String> requestedRoles, String status) {
        actor.requireOpsAdmin();
        if (freshAuth != null) freshAuth.require("change staff roles or account status");
        if (requestedRoles != null && requestedRoles.stream()
                .anyMatch(r -> r != null && Actor.MAIN_ADMIN.equals(r.trim().toLowerCase(Locale.ROOT)))) {
            // Hand-overs of main_admin (and claims) run one at a time, so two at once cannot leave two holders.
            db.sql("SELECT pg_advisory_xact_lock(hashtext('elepay:main-admin'))").query((rs, i) -> true).single();
        }
        AccountRow target = db.sql("""
                SELECT id, email, phone, full_name, password_hash, roles, failed_login_attempts, locked_until, status
                FROM auth_account WHERE id = :id FOR UPDATE""")
                .param("id", accountId)
                .query(this::mapAccount)
                .optional()
                .orElseThrow(() -> ApiException.notFound("Auth account not found"));

        List<String> cleanRoles = requestedRoles == null || requestedRoles.isEmpty()
                ? parseRoles(target.roles())
                : requestedRoles.stream()
                        .map(r -> r == null ? "" : r.trim().toLowerCase(Locale.ROOT))
                        .filter(r -> !r.isEmpty())
                        .distinct()
                        .toList();
        if (cleanRoles.isEmpty() || !ALLOWED_ROLES.containsAll(cleanRoles)) {
            throw ApiException.badRequest("invalid_roles", "Roles must be from: " + ALLOWED_ROLES);
        }
        requireSensibleRoles(actor, parseRoles(target.roles()), cleanRoles);
        boolean wasMain = parseRoles(target.roles()).contains(Actor.MAIN_ADMIN);
        if (wasMain && !actor.isMainAdmin()) {
            throw ApiException.forbidden("Only the main administrator can change the main administrator's account");
        }
        boolean willBeMain = cleanRoles.contains(Actor.MAIN_ADMIN);
        boolean transferMain = false;
        if (wasMain != willBeMain) {
            // Main admin is one account. Only the main admin can hand it on, and handing it on is a transfer.
            if (!actor.isMainAdmin()) {
                throw ApiException.forbidden("Only the main administrator can grant or remove the main_admin role");
            }
            if (!willBeMain) {
                throw ApiException.forbidden("Transfer main_admin by granting it to another administrator");
            }
            transferMain = true;
        }
        if (transferMain) {
            // The caller's main_admin comes from its sign-in. Under the lock above, check the account still holds
            // it: an earlier hand-over may have moved it after this request was signed in.
            boolean stillMain = db.sql("""
                    SELECT EXISTS (SELECT 1 FROM auth_account
                    WHERE lower(email) = lower(:s) AND status = 'active'
                      AND 'main_admin' = ANY (regexp_split_to_array(trim(roles), '\\s*,\\s*')))""")
                    .param("s", actor.subject()).query(Boolean.class).single();
            if (!stillMain) {
                throw ApiException.conflict("main_admin_moved",
                        "The main administrator role has already been handed on; sign in again");
            }
        }
        if (transferMain && !parseRoles(target.roles()).contains(Actor.OPS_ADMIN)) {
            // ops_admin is granted under dual control first; the hand-over itself is the holder's alone.
            throw ApiException.badRequest("main_admin_needs_admin",
                    "Hand main_admin only to an existing operations administrator");
        }
        if (willBeMain && !cleanRoles.contains(Actor.OPS_ADMIN)) {
            cleanRoles = java.util.stream.Stream.concat(cleanRoles.stream(), java.util.stream.Stream.of(Actor.OPS_ADMIN))
                    .distinct().toList();
        }

        String nextStatus = (status == null || status.isBlank()) ? target.status() : status.trim().toLowerCase(Locale.ROOT);
        if (!java.util.Set.of("pending_verification", "active", "suspended").contains(nextStatus)) {
            throw ApiException.badRequest("invalid_status", "Status must be pending_verification, active, or suspended");
        }
        if (transferMain && !"active".equals(nextStatus)) {
            throw ApiException.badRequest("main_admin_inactive", "main_admin can only be handed to an active account");
        }

        if (target.email().equalsIgnoreCase(actor.subject())) {
            if (!cleanRoles.contains(Actor.OPS_ADMIN)) {
                throw ApiException.forbidden("You cannot remove your own ops_admin role");
            }
            if (actor.isMainAdmin() && !cleanRoles.contains(Actor.MAIN_ADMIN)) {
                throw ApiException.forbidden("Transfer main_admin by granting it to another administrator");
            }
            if ("suspended".equals(nextStatus)) {
                throw ApiException.forbidden("You cannot suspend your own account");
            }
        }

        List<String> beforeRoles = parseRoles(target.roles());
        String beforeStatus = target.status();
        final List<String> afterRoles = cleanRoles;
        // Granting a role that can make or check approvals needs a second person (the hand-over of main_admin
        // to an existing administrator is the holder's own act and is recorded as a transfer).
        List<String> needsApproval = afterRoles.stream()
                .filter(r -> !beforeRoles.contains(r) && StaffRoleGrants.needsDualControl(r)
                        && !Actor.MAIN_ADMIN.equals(r))
                .toList();
        UUID actorAccount = grants == null ? null : grants.currentCallerAccount(actor.subject()).orElse(null);
        String grantKind = "direct";
        DualControlGate gate = dualControl == null ? null : dualControl.getIfAvailable();
        if (!needsApproval.isEmpty() && gate != null && gate.enforced()) {
            if (bootstrapGrantAllowed(actor, actorAccount, accountId)) {
                grantKind = "bootstrap";
            } else {
                Map<String, Object> payload = new java.util.LinkedHashMap<>();
                payload.put("accountId", accountId.toString());
                payload.put("email", target.email());
                payload.put("beforeRoles", beforeRoles);
                payload.put("beforeStatus", beforeStatus);
                payload.put("roles", afterRoles);
                payload.put("status", nextStatus);
                payload.put("grantedRoles", needsApproval);
                if (actorAccount != null) payload.put("makerAccountId", actorAccount.toString());
                gate.hold(DualControlGate.STAFF_ROLE_GRANT, "auth_account", accountId.toString(), payload,
                        "Grant " + String.join(", ", needsApproval) + " to " + target.email(), actor);
            }
        }

        if (transferMain) {
            // Hand-over: the current holder loses main_admin in the same transaction (keeps ops_admin).
            List<UUID> previous = db.sql("""
                    UPDATE auth_account
                    SET roles = array_to_string(array_remove(regexp_split_to_array(trim(roles), '\\s*,\\s*'), 'main_admin'), ','),
                        updated_at = now()
                    WHERE id <> :id AND 'main_admin' = ANY (regexp_split_to_array(trim(roles), '\\s*,\\s*'))
                    RETURNING id""")
                    .param("id", accountId).query(UUID.class).list();
            if (grants != null) {
                for (UUID old : previous) {
                    grants.record(old, Actor.MAIN_ADMIN, "REVOKE", "transfer", actor.subject(), actorAccount,
                            null, null, null);
                }
            }
            if (sessionService != null) sessionService.revokeAllForUser(null, actor.subject());
        }

        db.sql("""
                UPDATE auth_account
                SET roles = :roles, status = :status, updated_at = now()
                WHERE id = :id""")
                .param("roles", String.join(",", afterRoles))
                .param("status", nextStatus)
                .param("id", accountId)
                .update();
        if (grants != null) {
            if (transferMain) {
                grants.record(accountId, Actor.MAIN_ADMIN, "GRANT", "transfer", actor.subject(), actorAccount,
                        null, null, null);
            }
            final boolean handedOver = transferMain;
            grants.recordChanges(accountId,
                    beforeRoles.stream().filter(r -> !Actor.MAIN_ADMIN.equals(r) || !handedOver).toList(),
                    afterRoles.stream().filter(r -> !Actor.MAIN_ADMIN.equals(r) || !handedOver).toList(),
                    grantKind, actor.subject(), actorAccount, null, null, null);
        }
        if (binding != null) binding.evictAll();
        if ("bootstrap".equals(grantKind) && audit != null) {
            audit.record(actor.subject(), "auth.staff_role_bootstrap_grant", "auth_account:" + accountId,
                    Map.of("email", target.email(), "roles", needsApproval));
        }

        return finishRoleChange(actor.subject(), target, beforeRoles, afterRoles, beforeStatus, nextStatus);
    }

    /**
     * Applies a staff role change after a different person approved it in the maker-checker queue. The account
     * must still be exactly as it was when the change was asked for, and the rules are checked again.
     */
    @Transactional
    public AuthUserView applyApprovedRoleChange(UUID proposalId, Map<String, Object> payload, String makerSubject,
                                                String checkerSubject, UUID checkerAccount) {
        UUID accountId = UUID.fromString(String.valueOf(payload.get("accountId")));
        AccountRow target = findByIdForUpdate(accountId);
        List<String> expectedRoles = stringList(payload.get("beforeRoles"));
        String expectedStatus = String.valueOf(payload.get("beforeStatus"));
        List<String> beforeRoles = parseRoles(target.roles());
        if (!new java.util.HashSet<>(beforeRoles).equals(new java.util.HashSet<>(expectedRoles))
                || !target.status().equalsIgnoreCase(expectedStatus)) {
            throw ApiException.conflict("staff_role_change_stale",
                    "This account's roles or status changed after the request was made; ask again");
        }
        List<String> afterRoles = stringList(payload.get("roles"));
        String nextStatus = String.valueOf(payload.get("status"));
        if (afterRoles.isEmpty() || !ALLOWED_ROLES.containsAll(afterRoles)
                || !java.util.Set.of("pending_verification", "active", "suspended").contains(nextStatus)) {
            throw ApiException.badRequest("invalid_proposal_payload", "The requested roles or status are not valid");
        }
        requireCompatibleRoles(beforeRoles, afterRoles);
        if (beforeRoles.contains(Actor.MAIN_ADMIN) != afterRoles.contains(Actor.MAIN_ADMIN)) {
            throw ApiException.forbidden("main_admin is handed on by its holder, not through approval");
        }
        if (checkerAccount != null && checkerAccount.equals(accountId)) {
            throw new ApiException(org.springframework.http.HttpStatus.FORBIDDEN, "maker_checker_self_approval",
                    "You cannot approve a change to your own roles");
        }
        UUID makerAccount = parseUuid(payload.get("makerAccountId"));
        if (beforeRoles.contains(Actor.OPS_ADMIN) != afterRoles.contains(Actor.OPS_ADMIN) && mainAdminExists()
                && (makerAccount == null || !makerAccount.equals(mainAdminAccount()))) {
            // Re-checked at approval: the maker must still be the main administrator.
            throw ApiException.forbidden("Only the main administrator can add or remove an operations administrator");
        }
        db.sql("UPDATE auth_account SET roles = :roles, status = :status, updated_at = now() WHERE id = :id")
                .param("roles", String.join(",", afterRoles)).param("status", nextStatus).param("id", accountId)
                .update();
        if (grants != null) {
            grants.recordChanges(accountId, beforeRoles, afterRoles, "dual_control", makerSubject, makerAccount,
                    checkerSubject, checkerAccount, proposalId);
        }
        if (binding != null) binding.evictAll();
        return finishRoleChange(makerSubject + " (approved by " + checkerSubject + ")", target, beforeRoles,
                afterRoles, target.status(), nextStatus);
    }

    private AuthUserView finishRoleChange(String actorLabel, AccountRow target, List<String> beforeRoles,
                                          List<String> afterRoles, String beforeStatus, String nextStatus) {
        if (audit != null) {
            audit.record(actorLabel, "auth.account_roles_status_updated", "auth_account:" + target.id(),
                    Map.of("email", target.email(),
                            "beforeRoles", beforeRoles,
                            "afterRoles", afterRoles,
                            "beforeStatus", beforeStatus,
                            "afterStatus", nextStatus));
        }

        boolean statusChanged = !beforeStatus.equalsIgnoreCase(nextStatus);
        boolean rolesChanged = !beforeRoles.equals(afterRoles);
        if (sessionService != null && ("suspended".equalsIgnoreCase(nextStatus) || statusChanged || rolesChanged)) {
            sessionService.revokeAllForUser(target.id().toString(), target.email());
        }

        return db.sql("""
                SELECT id, full_name, email, phone, roles, email_verified_at, phone_verified_at, status
                FROM auth_account WHERE id = :id""")
                .param("id", target.id())
                .query((rs, i) -> new AuthUserView(
                        rs.getObject("id", UUID.class),
                        rs.getString("full_name"),
                        rs.getString("email"),
                        rs.getString("phone"),
                        parseRoles(rs.getString("roles")),
                        rs.getObject("email_verified_at", OffsetDateTime.class) != null,
                        rs.getObject("phone_verified_at", OffsetDateTime.class) != null,
                        rs.getString("status")
                ))
                .single();
    }

    /**
     * Before anyone else could check a grant, the first administrators are set up directly: when no main
     * administrator exists yet, or when the main administrator is the only administrator. Every such grant
     * is recorded as {@code bootstrap}, audited and still subject to the cooling period.
     *
     * <p>Suspended and unverified administrators count: a status change needs no second person, so otherwise one
     * administrator could suspend the others, grant ops_admin to a second account of their own, and reactivate
     * them. An administrator who is only suspended can be reactivated to check the grant.
     */
    private boolean bootstrapGrantAllowed(Actor actor, UUID actorAccount, UUID targetAccount) {
        boolean mainExists = mainAdminExists();
        if (mainExists && !actor.isMainAdmin()) return false;
        List<UUID> excluded = actorAccount == null ? List.of(targetAccount) : List.of(targetAccount, actorAccount);
        Integer otherAdmins = db.sql("""
                SELECT count(*) FROM auth_account
                WHERE id NOT IN (:excluded)
                  AND 'ops_admin' = ANY (regexp_split_to_array(trim(roles), '\\s*,\\s*'))""")
                .param("excluded", excluded)
                .query(Integer.class).single();
        if (otherAdmins != null && otherAdmins > 0) return false;
        // Nobody else could approve: the actor must at least be an active administrator account themselves.
        return actorAccount != null || !mainExists;
    }

    private boolean mainAdminExists() {
        return db.sql("""
                SELECT EXISTS (SELECT 1 FROM auth_account
                WHERE 'main_admin' = ANY (regexp_split_to_array(trim(roles), '\\s*,\\s*')))""")
                .query(Boolean.class).single();
    }

    private UUID mainAdminAccount() {
        List<UUID> holders = db.sql("""
                SELECT id FROM auth_account
                WHERE 'main_admin' = ANY (regexp_split_to_array(trim(roles), '\\s*,\\s*')) LIMIT 2""")
                .query(UUID.class).list();
        return holders.size() == 1 ? holders.get(0) : null;
    }

    private static List<String> stringList(Object raw) {
        if (raw instanceof java.util.Collection<?> c) {
            return c.stream().map(String::valueOf).map(String::trim).filter(s -> !s.isEmpty()).distinct().toList();
        }
        return List.of();
    }

    private static UUID parseUuid(Object raw) {
        if (raw == null) return null;
        try {
            return UUID.fromString(String.valueOf(raw));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Keeps duties apart: who may hold what together, and who may create another administrator. */
    private void requireSensibleRoles(Actor actor, List<String> before, List<String> after) {
        requireCompatibleRoles(before, after);
        // An administrator who could create another one could approve their own requests through it.
        if (before.contains(Actor.OPS_ADMIN) != after.contains(Actor.OPS_ADMIN) && !actor.isMainAdmin()
                && mainAdminExists()) {
            throw ApiException.forbidden("Only the main administrator can add or remove an operations administrator");
        }
    }

    private static void requireCompatibleRoles(List<String> before, List<String> after) {
        if (after.contains(Actor.OPS) && !before.contains(Actor.OPS)) {
            throw ApiException.badRequest("invalid_roles",
                    "General Operations mixes every department and is no longer given out; choose a department role");
        }
        if (after.contains(Actor.AUDITOR) && after.stream().anyMatch(r -> !r.equals(Actor.AUDITOR) && !r.equals("user"))) {
            throw ApiException.badRequest("invalid_roles", "An auditor cannot also hold a role whose work they check");
        }
    }

    // ---- staff governance collaborators (setter-injected to keep the constructor stable) -------------------

    private StaffRoleGrants grants;
    private StaffAccountBinding binding;
    private FreshStrongAuth freshAuth;
    private org.springframework.beans.factory.ObjectProvider<DualControlGate> dualControl;

    @Autowired(required = false)
    void setStaffGovernance(StaffRoleGrants grants, StaffAccountBinding binding, FreshStrongAuth freshAuth,
                            org.springframework.beans.factory.ObjectProvider<DualControlGate> dualControl) {
        this.grants = grants;
        this.binding = binding;
        this.freshAuth = freshAuth;
        this.dualControl = dualControl;
    }

    private ChallengeResponse createAndDispatchChallenge(
            UUID accountId, String email, String phone, String purpose,
            String emailSubject, String purposeLabel) {
        UUID challengeId = UUID.randomUUID();
        String emailCode = References.digits(6);
        String smsCode = References.digits(6);
        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime expiresAt = now.plusMinutes(challengeTtlMinutes);

        var receipt = verificationDelivery.sendBoth(
                email, emailCode,
                phone, smsCode,
                emailSubject, purposeLabel);

        db.sql("""
                INSERT INTO auth_verification_challenge
                    (id, account_id, purpose, email_code_hash, sms_code_hash, attempts, max_attempts,
                     resend_count, last_sent_at, expires_at, created_at)
                VALUES (:id, :accountId, :purpose, :eh, :sh, 0, :maxAttempts, 0, :now, :exp, :now)""")
                .param("id", challengeId)
                .param("accountId", accountId)
                .param("purpose", purpose)
                .param("eh", codeHasher.hash(EMAIL_CODE, challengeId.toString(), emailCode))
                .param("sh", codeHasher.hash(SMS_CODE, challengeId.toString(), smsCode))
                .param("maxAttempts", maxChallengeAttempts)
                .param("now", now)
                .param("exp", expiresAt)
                .update();

        return new ChallengeResponse(
                challengeId, purpose, List.of("email", "sms"),
                receipt.maskedEmail(), receipt.maskedPhone(),
                challengeTtlMinutes * 60, false, false);
    }

    private String mintJwt(AccountRow account, List<String> roles, List<String> amr) {
        // FIX 8: native tokens are signed asymmetrically (ES256, kid-tagged) by the context's NativeTokenKeyRing.
        var keyRing = NativeTokenKeyRegistry.forEnvironment(env);
        if (keyRing.isEmpty() && RuntimeMode.isProduction(env)) {
            throw new IllegalStateException("Native sign-in token signing keys are not configured");
        }
        try {
            Instant now = Instant.now();
            String jti;
            if (sessionService != null) {
                var session = sessionService.createSession(
                        account.id().toString(),
                        Map.of("email", account.email()),
                        Duration.ofSeconds(jwtTtlSeconds));
                jti = session.sessionId();
            } else {
                jti = UUID.randomUUID().toString();
            }
            var claims = new JWTClaimsSet.Builder()
                    .issuer(jwtIssuer)
                    .audience(jwtAudience)
                    .jwtID(jti)
                    .subject(account.email())
                    .claim("uid", account.id().toString())
                    .claim("name", account.fullName())
                    .claim("email", account.email())
                    .claim("phone_number", account.phone())
                    .claim("email_verified", true)
                    .claim("phone_number_verified", true)
                    .claim("roles", roles)
                    .claim("amr", amr)
                    .issueTime(Date.from(now))
                    .expirationTime(Date.from(now.plusSeconds(jwtTtlSeconds)))
                    .build();
            if (keyRing.isPresent()) {
                return keyRing.get().mint(claims);
            }
            // Outside a Spring context (unit tests constructing this service directly, never production):
            // legacy HS256 under the development secret.
            var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
            jwt.sign(new MACSigner(resolveSigningSecret()));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to sign authentication token", e);
        }
    }

    private static boolean isAccountBlocked(String status) {
        return "suspended".equalsIgnoreCase(status)
                || "disabled".equalsIgnoreCase(status)
                || "closed".equalsIgnoreCase(status);
    }

    private byte[] resolveSigningSecret() {
        if (!jwtSigningSecret.isBlank()) {
            byte[] bytes = jwtSigningSecret.getBytes(StandardCharsets.UTF_8);
            if (bytes.length < 32) {
                throw new IllegalStateException("elepay.auth.jwt-signing-secret must be at least 32 bytes");
            }
            return bytes;
        }
        boolean isProd = RuntimeMode.isProduction(env);
        if (!isProd && env != null) {
            String devSecret = env.getProperty("elepay.security.dev-jwt-secret", "");
            if (!devSecret.isBlank()) {
                return devSecret.getBytes(StandardCharsets.UTF_8);
            }
        }
        throw new IllegalStateException("Native auth JWT signing secret is not configured (set elepay.auth.jwt-signing-secret)");
    }

    private java.util.Optional<AccountRow> findByIdentifier(String rawIdentifier) {
        String trimmed = rawIdentifier.trim();
        if (trimmed.contains("@")) {
            String email = trimmed.toLowerCase(Locale.ROOT);
            return db.sql("""
                    SELECT id, email, phone, full_name, password_hash, roles, failed_login_attempts, locked_until, status
                    FROM auth_account WHERE email = :email""")
                    .param("email", email).query(this::mapAccount).optional();
        }
        String phone = normalizePhoneOrRaw(trimmed);
        return db.sql("""
                SELECT id, email, phone, full_name, password_hash, roles, failed_login_attempts, locked_until, status
                FROM auth_account WHERE phone = :phone""")
                .param("phone", phone).query(this::mapAccount).optional();
    }

    private AccountRow findById(UUID id) {
        return db.sql("""
                SELECT id, email, phone, full_name, password_hash, roles, failed_login_attempts, locked_until, status
                FROM auth_account WHERE id = :id""")
                .param("id", id).query(this::mapAccount).single();
    }

    private AccountRow findByIdForUpdate(UUID id) {
        return db.sql("""
                SELECT id, email, phone, full_name, password_hash, roles, failed_login_attempts, locked_until, status
                FROM auth_account WHERE id = :id FOR UPDATE""")
                .param("id", id).query(this::mapAccount).single();
    }

    private ChallengeRow loadChallengeForUpdate(UUID id) {
        return db.sql("""
                SELECT id, account_id, purpose, email_code_hash, sms_code_hash,
                       email_verified_at, sms_verified_at, attempts, max_attempts,
                       resend_count, last_sent_at, expires_at, consumed_at
                FROM auth_verification_challenge
                WHERE id = :id FOR UPDATE""")
                .param("id", id)
                .query((rs, i) -> new ChallengeRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("account_id", UUID.class),
                        rs.getString("purpose"),
                        rs.getString("email_code_hash"),
                        rs.getString("sms_code_hash"),
                        rs.getObject("email_verified_at", OffsetDateTime.class),
                        rs.getObject("sms_verified_at", OffsetDateTime.class),
                        rs.getInt("attempts"),
                        rs.getInt("max_attempts"),
                        rs.getInt("resend_count"),
                        rs.getObject("last_sent_at", OffsetDateTime.class),
                        rs.getObject("expires_at", OffsetDateTime.class),
                        rs.getObject("consumed_at", OffsetDateTime.class)
                ))
                .optional()
                .orElseThrow(() -> ApiException.notFound("Verification challenge not found"));
    }

    private AccountRow mapAccount(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new AccountRow(
                rs.getObject("id", UUID.class),
                rs.getString("email"),
                rs.getString("phone"),
                rs.getString("full_name"),
                rs.getString("password_hash"),
                rs.getString("roles"),
                rs.getInt("failed_login_attempts"),
                rs.getObject("locked_until", OffsetDateTime.class),
                rs.getString("status")
        );
    }

    static String normalizeEmail(String raw) {
        String email = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (!EMAIL_PATTERN.matcher(email).matches() || email.length() > 254) {
            throw ApiException.badRequest("invalid_email", "Enter a valid email address");
        }
        return email;
    }

    static String normalizePhone(String raw) {
        String normalized = normalizePhoneOrRaw(raw);
        if (!E164_PATTERN.matcher(normalized).matches()) {
            throw ApiException.badRequest("invalid_phone", "Enter a valid phone number (e.g. +233241234567 or 0241234567)");
        }
        return normalized;
    }

    private static String normalizePhoneOrRaw(String raw) {
        if (raw == null) return "";
        String cleaned = raw.trim().replaceAll("[\\s\\-()]", "");
        if (cleaned.startsWith("0") && cleaned.length() == 10 && cleaned.chars().allMatch(Character::isDigit)) {
            return "+233" + cleaned.substring(1);
        }
        if (cleaned.startsWith("233") && cleaned.length() == 12 && cleaned.chars().allMatch(Character::isDigit)) {
            return "+" + cleaned;
        }
        return cleaned;
    }

    private static void validatePassword(String password) {
        if (password == null || password.length() < 8 || password.length() > 128) {
            throw ApiException.badRequest("weak_password", "Password must be at least 8 characters long");
        }
    }

    /**
     * Keyed, challenge-bound check of a verification code. Legacy unkeyed SHA-256 hashes are still accepted for
     * challenges written before keyed hashing; those expire within {@code challenge-ttl-minutes}.
     */
    private boolean codeMatches(String purpose, UUID challengeId, String stored, String rawCode) {
        if (rawCode == null) return false;
        String legacy = SecretCodeHasher.isKeyedFormat(stored) ? null : Idempotency.sha256(rawCode);
        return codeHasher.matches(stored, purpose, challengeId.toString(), rawCode, legacy);
    }

    private static List<String> parseRoles(String csv) {
        if (csv == null || csv.isBlank()) return List.of("user");
        return Arrays.stream(csv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    private record AccountRow(
            UUID id, String email, String phone, String fullName, String passwordHash,
            String roles, int failedAttempts, OffsetDateTime lockedUntil, String status) {}

    private record ChallengeRow(
            UUID id, UUID accountId, String purpose, String emailCodeHash, String smsCodeHash,
            OffsetDateTime emailVerifiedAt, OffsetDateTime smsVerifiedAt,
            int attempts, int maxAttempts, int resendCount,
            OffsetDateTime lastSentAt, OffsetDateTime expiresAt, OffsetDateTime consumedAt) {}
}
