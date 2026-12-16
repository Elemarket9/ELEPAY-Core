package com.elepay.risk;

import com.elepay.common.SecretCodeHasher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

/**
 * Algorithm 029: Adaptive step-up authentication.
 * Dynamically issues single-use challenges cryptographically bound to the intended action payload.
 * Prevents payload tampering, replay attacks, and enforces rate-limited attempt verification.
 */
@Service
public class StepUpAuthService {

    /** Codes from {@link #issueChallenge}, checked by {@link #verifyChallenge}. */
    static final String CHALLENGE_CODE = "step-up-challenge-code";
    /** Codes from {@link #prepare}, checked by {@link #confirm}. Kept apart so neither flow accepts the other's rows. */
    static final String PAYMENT_CODE = "step-up-payment-code";

    private final JdbcClient db;
    private final SecretCodeHasher codeHasher;
    private final SecureRandom secureRandom = new SecureRandom();

    public StepUpAuthService(JdbcClient db, SecretCodeHasher codeHasher) {
        this.db = db;
        this.codeHasher = java.util.Objects.requireNonNull(codeHasher, "codeHasher");
    }

    public enum ChallengeType {
        SMS_OTP,
        EMAIL_OTP,
        TOTP,
        BIOMETRIC
    }

    public enum ChallengeStatus {
        PENDING,
        VERIFIED,
        EXPIRED,
        FAILED
    }

    public record ActionPayload(
            String actorId,
            String actionType,
            String targetRecipient,
            long amountMinorUnits,
            String currency,
            String nonce
    ) {
        public String computeHash() {
            try {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                String raw = String.join("|",
                        actorId != null ? actorId : "",
                        actionType != null ? actionType : "",
                        targetRecipient != null ? targetRecipient : "",
                        String.valueOf(amountMinorUnits),
                        currency != null ? currency : "",
                        nonce != null ? nonce : ""
                );
                byte[] hash = digest.digest(raw.getBytes(StandardCharsets.UTF_8));
                return HexFormat.of().formatHex(hash);
            } catch (NoSuchAlgorithmException e) {
                throw new RuntimeException("SHA-256 unavailable", e);
            }
        }
    }

    public record StepUpChallenge(
            String challengeToken,
            String actorId,
            ChallengeType challengeType,
            String boundAction,
            String boundPayloadHash,
            OffsetDateTime expiresAt,
            String nonce
    ) {
        public StepUpChallenge(
                String challengeToken,
                String actorId,
                ChallengeType challengeType,
                String boundAction,
                String boundPayloadHash,
                OffsetDateTime expiresAt
        ) {
            this(challengeToken, actorId, challengeType, boundAction, boundPayloadHash, expiresAt, null);
        }
    }

    public record VerificationResult(
            boolean verified,
            String reason
    ) {}

    @Transactional
    public StepUpChallenge issueChallenge(ActionPayload payload, ChallengeType challengeType, String testSecretCode) {
        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime expiresAt = now.plusMinutes(5);

        String challengeToken = "ch_" + UUID.randomUUID().toString().replace("-", "");
        String payloadHash = payload.computeHash();

        String secretCode;
        if (testSecretCode != null && !testSecretCode.isBlank()) {
            secretCode = testSecretCode;
        } else {
            // Generate 6-digit numeric OTP
            int codeInt = 100_000 + secureRandom.nextInt(900_000);
            secretCode = String.valueOf(codeInt);
        }

        String codeHash = codeHasher.hash(CHALLENGE_CODE, challengeToken, secretCode);

        db.sql("""
            INSERT INTO risk_step_up_challenges (
                id, challenge_token, actor_id, bound_action, bound_payload_hash,
                challenge_type, secret_code_hash, status, attempts, max_attempts,
                expires_at, created_at
            ) VALUES (
                :id, :token, :actorId, :action, :payloadHash,
                :type, :codeHash, 'PENDING', 0, 3,
                :expiresAt, :now
            )
        """)
                .param("id", UUID.randomUUID())
                .param("token", challengeToken)
                .param("actorId", payload.actorId())
                .param("action", payload.actionType())
                .param("payloadHash", payloadHash)
                .param("type", challengeType.name())
                .param("codeHash", codeHash)
                .param("expiresAt", expiresAt)
                .param("now", now)
                .update();

        return new StepUpChallenge(
                challengeToken,
                payload.actorId(),
                challengeType,
                payload.actionType(),
                payloadHash,
                expiresAt,
                payload.nonce()
        );
    }

    @Transactional
    public VerificationResult verifyChallenge(String challengeToken, String secretCode, ActionPayload submittedPayload) {
        return verifyChallenge(challengeToken, secretCode, submittedPayload, null);
    }

    @Transactional
    public VerificationResult verifyChallenge(String challengeToken, String secretCode, ActionPayload submittedPayload,
                                              String callerSubject) {
        if (challengeToken == null || challengeToken.isBlank()) {
            return new VerificationResult(false, "Challenge token is required");
        }
        if (secretCode == null || secretCode.isBlank()) {
            return new VerificationResult(false, "Secret code is required");
        }
        if (submittedPayload == null) {
            return new VerificationResult(false, "Submitted action payload is required");
        }

        OffsetDateTime now = OffsetDateTime.now();

        var recordOpt = db.sql("""
            SELECT id, actor_id, bound_action, bound_payload_hash, secret_code_hash, status, attempts, max_attempts, expires_at
            FROM risk_step_up_challenges
            WHERE challenge_token = :token
            FOR UPDATE
        """)
                .param("token", challengeToken)
                .query((rs, rowNum) -> new Object() {
                    UUID id = rs.getObject("id", UUID.class);
                    String actorId = rs.getString("actor_id");
                    String boundPayloadHash = rs.getString("bound_payload_hash");
                    String secretCodeHash = rs.getString("secret_code_hash");
                    String status = rs.getString("status");
                    int attempts = rs.getInt("attempts");
                    int maxAttempts = rs.getInt("max_attempts");
                    OffsetDateTime expiresAt = rs.getObject("expires_at", OffsetDateTime.class);
                })
                .optional();

        if (recordOpt.isEmpty()) {
            return new VerificationResult(false, "Challenge token not found");
        }

        var rec = recordOpt.get();

        if (callerSubject != null && !callerSubject.equals(rec.actorId)) {
            return new VerificationResult(false, "Challenge is not bound to this caller");
        }

        if (!"PENDING".equals(rec.status)) {
            return new VerificationResult(false, "Challenge token is already " + rec.status + "; replay rejected");
        }

        if (now.isAfter(rec.expiresAt)) {
            db.sql("UPDATE risk_step_up_challenges SET status = 'EXPIRED' WHERE id = :id")
                    .param("id", rec.id).update();
            return new VerificationResult(false, "Challenge token expired");
        }

        if (rec.attempts >= rec.maxAttempts) {
            db.sql("UPDATE risk_step_up_challenges SET status = 'FAILED' WHERE id = :id")
                    .param("id", rec.id).update();
            return new VerificationResult(false, "Maximum verification attempts exceeded");
        }

        // Cryptographically verify payload binding: prevent tampering
        String submittedHash = submittedPayload.computeHash();
        if (!rec.boundPayloadHash.equals(submittedHash)) {
            return new VerificationResult(false, "Cryptographic payload mismatch: challenge was not issued for this action or recipient");
        }

        // Verify the secret code: keyed, bound to this challenge, constant time
        String legacy = SecretCodeHasher.isKeyedFormat(rec.secretCodeHash) ? null : legacyHash(secretCode);
        if (!codeHasher.matches(rec.secretCodeHash, CHALLENGE_CODE, challengeToken, secretCode, legacy)) {
            int newAttempts = rec.attempts + 1;
            String newStatus = newAttempts >= rec.maxAttempts ? "FAILED" : "PENDING";
            db.sql("UPDATE risk_step_up_challenges SET attempts = :attempts, status = :status WHERE id = :id")
                    .param("attempts", newAttempts)
                    .param("status", newStatus)
                    .param("id", rec.id)
                    .update();
            return new VerificationResult(false, "Invalid secret code. Attempts remaining: " + (rec.maxAttempts - newAttempts));
        }

        // Successfully verified: single-use transition
        db.sql("UPDATE risk_step_up_challenges SET status = 'VERIFIED', verified_at = :now WHERE id = :id")
                .param("now", now)
                .param("id", rec.id)
                .update();

        return new VerificationResult(true, "Successfully verified");
    }

    /** A payment's code before it is saved. The code itself is only ever sent to the payer. */
    record PreparedCheck(String token, String code, ActionPayload payload) {}

    PreparedCheck prepare(ActionPayload payload) {
        return new PreparedCheck("ch_" + UUID.randomUUID().toString().replace("-", ""),
                String.valueOf(100_000 + secureRandom.nextInt(900_000)), payload);
    }

    @Transactional
    void save(PreparedCheck check) {
        db.sql("""
                INSERT INTO risk_step_up_challenges (id, challenge_token, actor_id, bound_action, bound_payload_hash,
                    challenge_type, secret_code_hash, status, attempts, max_attempts, expires_at)
                VALUES (:id, :token, :actor, :action, :payload, 'SMS_OTP', :code, 'PENDING', 0, 3, now() + interval '10 minutes')""")
                .param("id", UUID.randomUUID()).param("token", check.token()).param("actor", check.payload().actorId())
                .param("action", check.payload().actionType()).param("payload", check.payload().computeHash())
                .param("code", codeHasher.hash(PAYMENT_CODE, check.token(), check.code())).update();
    }

    long recentlyIssued(String payer) {
        return db.sql("SELECT count(*) FROM risk_step_up_challenges WHERE actor_id = :a AND created_at > now() - interval '1 hour'")
                .param("a", payer).query(Long.class).single();
    }

    /** Checks the code on its own, outside any payment, so a wrong guess still counts when nothing else is saved. */
    @Transactional
    VerificationResult confirm(String token, String code, String payer) {
        record Row(UUID id, String hash, int attempts, int max) {}
        var row = db.sql("""
                SELECT id, secret_code_hash, attempts, max_attempts FROM risk_step_up_challenges
                WHERE challenge_token = :t AND actor_id = :a AND status = 'PENDING' AND expires_at > now() FOR UPDATE""")
                .param("t", token).param("a", payer)
                .query((rs, i) -> new Row(rs.getObject(1, UUID.class), rs.getString(2), rs.getInt(3), rs.getInt(4)))
                .optional().orElse(null);
        if (row == null) return new VerificationResult(false, "This code is no longer valid. Start the payment again.");
        String legacy = SecretCodeHasher.isKeyedFormat(row.hash()) || code == null ? null : legacyHash(token + ":" + code);
        boolean right = codeHasher.matches(row.hash(), PAYMENT_CODE, token, code, legacy);
        int left = row.max() - row.attempts() - 1;
        db.sql("""
                UPDATE risk_step_up_challenges SET status = :s, attempts = attempts + 1,
                       verified_at = CASE WHEN :s = 'VERIFIED' THEN now() END WHERE id = :id""")
                .param("s", right ? "VERIFIED" : left > 0 ? "PENDING" : "FAILED").param("id", row.id()).update();
        return right ? new VerificationResult(true, "Confirmed") : new VerificationResult(false, left > 0
                ? "That code is not right. Tries left: " + left : "Too many wrong codes. Start the payment again.");
    }

    /**
     * Spends a confirmed check on exactly the payment it was made for, once. Part of the payment's transaction, so if the
     * payment fails for another reason the check can still be used.
     */
    boolean use(String token, ActionPayload payload) {
        return db.sql("""
                UPDATE risk_step_up_challenges SET status = 'USED'
                WHERE challenge_token = :t AND actor_id = :a AND bound_payload_hash = :p AND status = 'VERIFIED'
                  AND expires_at > now()""")
                .param("t", token).param("a", payload.actorId()).param("p", payload.computeHash()).update() == 1;
    }

    /**
     * The constant-salt SHA-256 used before keyed hashing. Only compared against rows already stored, which expire
     * within ten minutes; never written.
     */
    private static String legacyHash(String code) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(("elepay_step_up_salt:" + code).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }
}
