package com.elepay.merchanttools.crm;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import com.elepay.common.SecretCodeHasher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Domain 7: Gift Card Issuance and Redemption Engine with Cryptographic PIN Protection.
 *
 * <p>PINs are stored as keyed, card-bound hashes ({@link SecretCodeHasher}), so a copy of the database does not
 * reveal them. {@value #MAX_PIN_FAILURES} wrong PINs in a row lock the card for {@value #PIN_LOCK_MINUTES} minutes;
 * the count is kept on the card, so it holds across restarts and application nodes.
 */
@Service
public class GiftCardService {
    static final String PIN_PURPOSE = "gift-card-pin";
    static final int MAX_PIN_FAILURES = 5;
    static final int PIN_LOCK_MINUTES = 15;

    /** A wrong PIN. Its own type so the failed attempt it records is committed, not rolled back. */
    public static class InvalidPinException extends IllegalArgumentException {
        InvalidPinException(String message) { super(message); }
    }

    /** Too many wrong PINs; the card refuses every PIN until the lock ends. */
    public static class PinLockedException extends IllegalStateException {
        private final OffsetDateTime lockedUntil;
        PinLockedException(OffsetDateTime lockedUntil) {
            super("Gift card is locked after too many wrong PINs; try again later");
            this.lockedUntil = lockedUntil;
        }
        public OffsetDateTime lockedUntil() { return lockedUntil; }
    }

    private final JdbcClient db;
    private final SecretCodeHasher codeHasher;

    public GiftCardService(JdbcClient db, SecretCodeHasher codeHasher) {
        this.db = db;
        this.codeHasher = java.util.Objects.requireNonNull(codeHasher, "codeHasher");
    }

    public record GiftCardSummary(
            UUID id,
            UUID merchantId,
            String cardCode,
            long initialBalancePesewas,
            long currentBalancePesewas,
            String currency,
            String recipientName,
            String recipientPhone,
            String status,
            OffsetDateTime expiresAt
    ) {}

    public record RedemptionResult(
            UUID cardId,
            String cardCode,
            long amountDeductedPesewas,
            long remainingBalancePesewas,
            String status
    ) {}

    /**
     * Issues a new merchant gift card secured with a hashed PIN.
     */
    @Transactional
    public GiftCardSummary issueGiftCard(UUID merchantId, String cardCode, String rawPin,
                                         long initialBalancePesewas, String currency,
                                         String recipientName, String recipientPhone,
                                         OffsetDateTime expiresAt) {
        if (rawPin == null || rawPin.length() < 4) {
            throw new IllegalArgumentException("PIN must be at least 4 digits");
        }
        if (initialBalancePesewas <= 0) {
            throw new IllegalArgumentException("Initial balance must be greater than zero");
        }

        UUID id = UUID.randomUUID();
        String pinHash = codeHasher.hash(PIN_PURPOSE, binding(merchantId, cardCode), rawPin);
        String curr = currency != null ? currency : "GHS";

        db.sql("""
            INSERT INTO crm_gift_card
            (id, merchant_id, card_code, pin_hash, initial_balance_pesewas, current_balance_pesewas,
             currency, recipient_name, recipient_phone, status, expires_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?)
        """).params(id, merchantId, cardCode, pinHash, initialBalancePesewas, initialBalancePesewas,
                curr, recipientName, recipientPhone, expiresAt)
        .update();

        return new GiftCardSummary(id, merchantId, cardCode, initialBalancePesewas, initialBalancePesewas,
                curr, recipientName, recipientPhone, "ACTIVE", expiresAt);
    }

    /**
     * Redeems a gift card balance towards an order, verifying PIN and expiry. A wrong PIN is counted even though the
     * call fails, and the fifth in a row locks the card.
     */
    @Transactional(noRollbackFor = {InvalidPinException.class, PinLockedException.class})
    public RedemptionResult redeemGiftCard(UUID merchantId, String cardCode, String rawPin,
                                          long amountToRedeemPesewas) {
        var card = db.sql("""
            SELECT id, pin_hash, current_balance_pesewas, status, expires_at, pin_failed_attempts, pin_locked_until
            FROM crm_gift_card
            WHERE merchant_id = ? AND card_code = ? FOR UPDATE
        """).params(merchantId, cardCode)
        .query((rs, rowNum) -> new Object[] {
                rs.getObject("id", UUID.class),
                rs.getString("pin_hash"),
                rs.getLong("current_balance_pesewas"),
                rs.getString("status"),
                rs.getObject("expires_at", OffsetDateTime.class),
                rs.getInt("pin_failed_attempts"),
                rs.getObject("pin_locked_until", OffsetDateTime.class)
        }).single();

        UUID cardId = (UUID) card[0];
        String expectedHash = (String) card[1];
        long currentBalance = (Long) card[2];
        String status = (String) card[3];
        OffsetDateTime expiresAt = (OffsetDateTime) card[4];
        int failedAttempts = (Integer) card[5];
        OffsetDateTime lockedUntil = (OffsetDateTime) card[6];
        OffsetDateTime now = OffsetDateTime.now();

        if (!"ACTIVE".equals(status)) {
            throw new IllegalStateException("Gift card is not active (status: " + status + ")");
        }
        if (expiresAt.isBefore(now)) {
            db.sql("UPDATE crm_gift_card SET status = 'EXPIRED' WHERE id = ?").param(cardId).update();
            throw new IllegalStateException("Gift card has expired on " + expiresAt);
        }

        if (lockedUntil != null && lockedUntil.isAfter(now)) {
            // Locked: the PIN is not even checked, so guesses during the lock reveal nothing.
            throw new PinLockedException(lockedUntil);
        }

        String binding = binding(merchantId, cardCode);
        String legacy = rawPin == null || SecretCodeHasher.isKeyedFormat(expectedHash) ? null : legacyHash(cardCode, rawPin);
        SecretCodeHasher.Match match = codeHasher.check(expectedHash, PIN_PURPOSE, binding, rawPin, legacy);
        if (!match.matched()) {
            int failures = failedAttempts + 1;
            if (failures >= MAX_PIN_FAILURES) {
                OffsetDateTime until = now.plusMinutes(PIN_LOCK_MINUTES);
                db.sql("UPDATE crm_gift_card SET pin_failed_attempts = 0, pin_locked_until = ? WHERE id = ?")
                        .params(until, cardId).update();
                throw new PinLockedException(until);
            }
            db.sql("UPDATE crm_gift_card SET pin_failed_attempts = ? WHERE id = ?").params(failures, cardId).update();
            throw new InvalidPinException("Invalid gift card PIN");
        }
        if (failedAttempts != 0 || lockedUntil != null) {
            db.sql("UPDATE crm_gift_card SET pin_failed_attempts = 0, pin_locked_until = NULL WHERE id = ?")
                    .param(cardId).update();
        }
        if (match == SecretCodeHasher.Match.STALE) {
            // Gift card PINs live for months: move a legacy or old-key hash to the current keyed form now.
            db.sql("UPDATE crm_gift_card SET pin_hash = ? WHERE id = ?")
                    .params(codeHasher.hash(PIN_PURPOSE, binding, rawPin), cardId).update();
        }

        long actualDeduction = Math.min(amountToRedeemPesewas, currentBalance);
        if (actualDeduction <= 0) {
            throw new IllegalStateException("Gift card has zero remaining balance");
        }

        long newBalance = currentBalance - actualDeduction;
        String newStatus = newBalance == 0 ? "REDEEMED" : "ACTIVE";

        db.sql("UPDATE crm_gift_card SET current_balance_pesewas = ?, status = ? WHERE id = ?")
                .params(newBalance, newStatus, cardId).update();

        return new RedemptionResult(cardId, cardCode, actualDeduction, newBalance, newStatus);
    }

    public Optional<GiftCardSummary> getGiftCard(UUID merchantId, String cardCode) {
        return db.sql("""
            SELECT id, merchant_id, card_code, initial_balance_pesewas, current_balance_pesewas,
                   currency, recipient_name, recipient_phone, status, expires_at
            FROM crm_gift_card
            WHERE merchant_id = ? AND card_code = ?
        """).params(merchantId, cardCode)
        .query((rs, rowNum) -> new GiftCardSummary(
                rs.getObject("id", UUID.class),
                rs.getObject("merchant_id", UUID.class),
                rs.getString("card_code"),
                rs.getLong("initial_balance_pesewas"),
                rs.getLong("current_balance_pesewas"),
                rs.getString("currency"),
                rs.getString("recipient_name"),
                rs.getString("recipient_phone"),
                rs.getString("status"),
                rs.getObject("expires_at", OffsetDateTime.class)
        )).optional();
    }

    private static String binding(UUID merchantId, String cardCode) {
        return merchantId + ":" + cardCode;
    }

    /** The constant-salt SHA-256 used before keyed hashing; only compared against cards issued before it. */
    private static String legacyHash(String cardCode, String pin) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            String salted = cardCode + ":" + pin + ":elepay_gift_salt";
            byte[] hash = md.digest(salted.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 unavailable", e);
        }
    }
}
