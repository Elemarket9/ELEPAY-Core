package com.elepay.rails;

import com.elepay.common.ApiException;
import com.elepay.common.Idempotency;
import com.elepay.security.EnvelopeEncryption;
import com.elepay.security.KeyRotationService;
import com.elepay.security.MasterKeyRing;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Algorithm 019: Card tokenization boundary.
 * Isolates sensitive cardholder data within a dedicated security perimeter.
 *
 * <p><strong>Security Invariants:</strong>
 * <ul>
 *   <li>Raw Primary Account Numbers (PANs) are encrypted using AES-GCM-256 and never logged.</li>
 *   <li>Card Verification Values (CVV/CVC) are NEVER retained in memory or persisted.</li>
 *   <li>Only masked PANs and opaque tokens ({@code tok_card_...}) are exposed to application modules.</li>
 *   <li>Decryption is restricted to the card rail execution boundary.</li>
 * </ul>
 */
@Service
public class CardTokenVault implements KeyRotationService.TargetSource {
    private static final Logger log = LoggerFactory.getLogger(CardTokenVault.class);
    private static final int GCM_TAG_LENGTH = 128;
    private static final int GCM_IV_LENGTH = 12;

    /** Pre-ring ciphertext (root key used directly, constant AAD); read-only. */
    static final String V2 = "v2:";
    /** Pre-ring ciphertext (root key used directly, token-bound AAD); read-only. */
    private static final String V3 = "v3:";
    /** Fingerprints keyed with the HKDF card-fingerprint subkey of the current master key. */
    static final int FINGERPRINT_VERSION = 3;
    private static final byte[] LEGACY_FINGERPRINT_LABEL = "elepay:card-fingerprint:v2".getBytes(StandardCharsets.UTF_8);

    private final JdbcClient db;
    private final CardBinLookupService binLookup;
    private final MasterKeyRing ring;
    /** Key of unprefixed rows written by the earliest releases: exactly 32 bytes, supplied only for a migration. */
    private final byte[] legacyKey;
    private final org.springframework.transaction.support.TransactionTemplate tx;

    public CardTokenVault(JdbcClient db, CardBinLookupService binLookup, String masterKey) {
        this(db, binLookup, masterKey, "");
    }

    public CardTokenVault(
            JdbcClient db,
            CardBinLookupService binLookup,
            String masterKey,
            String legacyMasterKey
    ) {
        this(db, binLookup, MasterKeyRing.fromBase64(masterKey), legacyMasterKey, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public CardTokenVault(
            JdbcClient db,
            CardBinLookupService binLookup,
            MasterKeyRing ring,
            @Value("${elepay.vault.legacy-master-key:}") String legacyMasterKey,
            @org.springframework.beans.factory.annotation.Autowired(required = false)
            org.springframework.transaction.PlatformTransactionManager tm
    ) {
        this.db = db;
        this.binLookup = binLookup;
        this.ring = ring;
        // Legacy token migration is opt-in, with the old key supplied externally as base64 of its 32 bytes.
        // There is no padding or truncation: a key of any other length is refused.
        this.legacyKey = legacyMasterKey == null || legacyMasterKey.isBlank()
                ? null : MasterKeyRing.parseKey("elepay.vault.legacy-master-key", legacyMasterKey, false);
        this.tx = tm != null ? new org.springframework.transaction.support.TransactionTemplate(tm) : null;
    }

    static byte[] hmac(byte[] key, byte[] data) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Keyed fingerprint (PCI DSS 3.5.1.1): HMAC-SHA256 under the card-fingerprint subkey of the current master key. */
    String fingerprint(String pan) {
        return HexFormat.of().formatHex(ring.hmac(MasterKeyRing.Purpose.CARD_FINGERPRINT, bytes(pan)));
    }

    /**
     * Every fingerprint this card may be stored under: one per key in the ring, plus the pre-ring derivation, so
     * de-duplication keeps working while the re-encryption job rewrites fingerprints after a rotation.
     */
    List<String> fingerprintCandidates(String pan) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        HexFormat hex = HexFormat.of();
        for (byte[] fp : ring.hmacAll(MasterKeyRing.Purpose.CARD_FINGERPRINT, bytes(pan))) out.add(hex.formatHex(fp));
        for (String fp : ring.mapLegacy(root -> hex.formatHex(hmac(hmac(root.getEncoded(), LEGACY_FINGERPRINT_LABEL), bytes(pan))))) {
            out.add(fp);
        }
        return List.copyOf(out);
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    public record CardInput(
            String pan,
            int expiryMonth,
            int expiryYear,
            String cardholderName,
            String cvv,
            UUID customerId,
            String ownerSubject
    ) {
        public CardInput(String pan, int expiryMonth, int expiryYear, String cardholderName, String cvv, UUID customerId) {
            this(pan, expiryMonth, expiryYear, cardholderName, cvv, customerId, null);
        }
    }

    public record TokenizedCard(
            UUID id,
            String token,
            UUID customerId,
            String maskedPan,
            String scheme,
            String cardType,
            String issuerBank,
            int expiryMonth,
            int expiryYear,
            String cardholderName,
            String status,
            OffsetDateTime createdAt
    ) {}

    /**
     * Tokenizes a payment card after validating Luhn checksum and expiry.
     * Note: The CVV is strictly discarded and never retained.
     */
    @Transactional
    public TokenizedCard tokenize(CardInput input) {
        String cleanPan = input.pan() == null ? "" : input.pan().replaceAll("[^0-9]", "");
        if (cleanPan.length() < 13 || cleanPan.length() > 19) {
            throw ApiException.badRequest("invalid_pan_length", "Card number length must be between 13 and 19 digits");
        }
        if (!passesLuhn(cleanPan)) {
            throw ApiException.badRequest("invalid_luhn_checksum", "Card number failed Luhn validation check");
        }

        // Validate expiry
        if (input.expiryMonth() < 1 || input.expiryMonth() > 12) {
            throw ApiException.badRequest("invalid_expiry_month", "Card expiry month must be between 1 and 12");
        }
        if (input.expiryYear() < 2000 || input.expiryYear() > 2100) {
            throw ApiException.badRequest("invalid_expiry_year", "Card expiry year must be between 2000 and 2100");
        }
        YearMonth expiry = YearMonth.of(input.expiryYear(), input.expiryMonth());
        if (expiry.isBefore(YearMonth.now())) {
            throw ApiException.badRequest("card_expired", "Card is already expired");
        }

        // Validate CVV format if present, but DO NOT store it
        if (input.cvv() != null && !input.cvv().isBlank()) {
            String cleanCvv = input.cvv().trim();
            if (!cleanCvv.matches("^\\d{3,4}$")) {
                throw ApiException.badRequest("invalid_cvv", "Card security code must be 3 or 4 digits");
            }
        }

        // Resolve BIN metadata
        var binOpt = binLookup.lookup(cleanPan);
        String scheme = binOpt.map(CardBinLookupService.CardBin::scheme).orElseGet(() -> detectScheme(cleanPan));
        String cardType = binOpt.map(CardBinLookupService.CardBin::cardType).orElse("debit");
        String issuerBank = binOpt.map(CardBinLookupService.CardBin::issuerBank).orElse("Unknown Bank");

        // Compute masked PAN: keep first 6 and last 4, mask middle
        String maskedPan = maskPan(cleanPan);
        String fingerprint = fingerprint(cleanPan);
        List<String> fingerprints = fingerprintCandidates(cleanPan);

        // Serialize concurrent tokenization for the same owner + card fingerprint within this transaction
        String dedupeOwner = input.customerId() != null
                ? "cust:" + input.customerId()
                : (input.ownerSubject() != null && !input.ownerSubject().isBlank() ? "owner:" + input.ownerSubject() : null);
        if (dedupeOwner != null) {
            db.sql("SELECT pg_advisory_xact_lock(hashtext(:lockKey))")
                    .param("lockKey", "card_token:" + dedupeOwner + ":" + fingerprint)
                    .query(Object.class)
                    .list();
            Optional<TokenizedCard> existing = input.customerId() != null
                    ? findByAnyFingerprint("customer_id", input.customerId(), fingerprints)
                    : findByAnyFingerprint("owner_subject", input.ownerSubject(), fingerprints);
            if (existing.isPresent() && "active".equals(existing.get().status())) {
                return existing.get();
            }
        }

        UUID id = UUID.randomUUID();
        String token = "tok_card_" + UUID.randomUUID().toString().replace("-", "");
        String encryptedPan = encrypt(cleanPan, token);

        db.sql("""
                INSERT INTO card_token (id, token, customer_id, masked_pan, fingerprint, scheme, card_type,
                                        issuer_bank, expiry_month, expiry_year, cardholder_name,
                                        encrypted_pan, status, owner_subject, fingerprint_version)
                VALUES (:id, :tok, :cust, :masked, :fp, :scheme, :ctype, :bank, :month, :year,
                        :name, :enc, 'active', :owner, :fpv)""")
                .param("fpv", FINGERPRINT_VERSION)
                .param("owner", input.ownerSubject())
                .param("id", id)
                .param("tok", token)
                .param("cust", input.customerId())
                .param("masked", maskedPan)
                .param("fp", fingerprint)
                .param("scheme", scheme)
                .param("ctype", cardType)
                .param("bank", issuerBank)
                .param("month", input.expiryMonth())
                .param("year", input.expiryYear())
                .param("name", input.cardholderName())
                .param("enc", encryptedPan)
                .update();

        return findByToken(token).orElseThrow();
    }

    public Optional<TokenizedCard> findByToken(String token) {
        return db.sql("SELECT * FROM card_token WHERE token = :t")
                .param("t", token)
                .query(this::mapRecord)
                .optional();
    }

    public Optional<TokenizedCard> findByFingerprint(UUID customerId, String fingerprint) {
        return db.sql("SELECT * FROM card_token WHERE customer_id = :c AND fingerprint = :fp AND status = 'active' ORDER BY created_at ASC LIMIT 1")
                .param("c", customerId)
                .param("fp", fingerprint)
                .query(this::mapRecord)
                .optional();
    }

    public Optional<TokenizedCard> findByOwnerFingerprint(String ownerSubject, String fingerprint) {
        return db.sql("SELECT * FROM card_token WHERE owner_subject = :owner AND fingerprint = :fp AND status = 'active' ORDER BY created_at ASC LIMIT 1")
                .param("owner", ownerSubject)
                .param("fp", fingerprint)
                .query(this::mapRecord)
                .optional();
    }

    private Optional<TokenizedCard> findByAnyFingerprint(String ownerColumn, Object owner, List<String> fingerprints) {
        return db.sql("SELECT * FROM card_token WHERE " + ownerColumn + " = :owner AND fingerprint IN (:fps)"
                        + " AND status = 'active' ORDER BY created_at ASC LIMIT 1")
                .param("owner", owner)
                .param("fps", fingerprints)
                .query(this::mapRecord)
                .optional();
    }

    public List<TokenizedCard> listForCustomer(UUID customerId) {
        return db.sql("SELECT * FROM card_token WHERE customer_id = :c AND status = 'active' ORDER BY created_at DESC")
                .param("c", customerId)
                .query(this::mapRecord)
                .list();
    }

    @Transactional
    public void revoke(String token) {
        int updated = db.sql("""
                UPDATE card_token SET status = 'revoked', updated_at = now(), revoked_at = now()
                WHERE token = :t AND status = 'active'""")
                .param("t", token)
                .update();
        if (updated == 0) {
            throw ApiException.notFound("token_not_found", "Active card token not found");
        }
        log.info("Card token {} revoked successfully", token);
    }

    /**
     * Decrypts PAN strictly for the card rail adapter.
     */
    public String decryptPanForRail(String token) {
        var card = findByToken(token).orElseThrow(() -> ApiException.notFound("token_not_found", "Card token not found"));
        if (!"active".equals(card.status())) {
            throw ApiException.unprocessable("token_inactive", "Card token is " + card.status());
        }
        if (YearMonth.of(card.expiryYear(), card.expiryMonth()).isBefore(YearMonth.now())) {
            throw ApiException.unprocessable("card_expired", "Card token is expired");
        }
        String encrypted = db.sql("SELECT encrypted_pan FROM card_token WHERE token = :t")
                .param("t", token)
                .query(String.class)
                .single();
        return decrypt(encrypted, token);
    }

    /** The subject that tokenized the card ("merchant:<id>" for API keys), if recorded. */
    public Optional<String> ownerOf(String token) {
        return db.sql("SELECT owner_subject FROM card_token WHERE token = :t").param("t", token)
                .query((rs, i) -> Optional.ofNullable(rs.getString(1))).optional().flatMap(o -> o);
    }

    /**
     * Moves every row not yet under the current master key (older vault formats, a previous key, or a pre-ring
     * fingerprint) to {@code ENC:v2} under the current key with a current keyed fingerprint. Batched, transactional
     * per batch, safe alongside traffic and to run repeatedly; the scheduled job in KeyRotationMonitor does the same.
     */
    public int upgradeLegacyRows() {
        int total = 0;
        while (true) {
            var run = KeyRotationService.reEncrypt(db, tx, reEncryptionTarget(), ring.currentPrefix(), 500, 20);
            total += run.rewritten();
            if (run.rewritten() == 0 || run.remaining() == 0) break;
        }
        if (total > 0) log.info("Upgraded {} card tokens to master key {}", total, ring.currentKeyId());
        return total;
    }

    /**
     * One bounded pass at start-up (at most 10,000 rows) so rows from older releases move promptly; the scheduled
     * job in KeyRotationMonitor finishes anything left without holding up start-up.
     */
    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    void upgradeOnStartup() {
        try {
            KeyRotationService.reEncrypt(db, tx, reEncryptionTarget(), ring.currentPrefix(), 500, 20);
        } catch (RuntimeException e) {
            log.warn("Start-up card token upgrade did not complete ({}); the scheduled job will retry",
                    e.getClass().getSimpleName());
        }
    }

    /** {@code card_token.encrypted_pan} for the re-encryption job, with the fingerprint rewritten alongside. */
    public KeyRotationService.ReEncryptionTarget reEncryptionTarget() {
        return new KeyRotationService.ReEncryptionTarget("card-token", "card_token", "encrypted_pan", List.of("token"),
                null, "fingerprint_version < " + FINGERPRINT_VERSION, row -> {
                    String token = (String) row.columns().get("token");
                    String pan = decrypt(row.value(), token);
                    String enc = encrypt(pan, token);
                    if (!pan.equals(decrypt(enc, token))) throw new IllegalStateException("re-encrypted PAN did not read back");
                    Map<String, Object> updates = new LinkedHashMap<>();
                    updates.put("encrypted_pan", enc);
                    updates.put("fingerprint", fingerprint(pan));
                    updates.put("fingerprint_version", FINGERPRINT_VERSION);
                    updates.put("updated_at", OffsetDateTime.now());
                    return updates;
                });
    }

    @Override
    public List<KeyRotationService.ReEncryptionTarget> reEncryptionTargets() {
        return List.of(reEncryptionTarget());
    }

    public static boolean passesLuhn(String pan) {
        int sum = 0;
        boolean alternate = false;
        for (int i = pan.length() - 1; i >= 0; i--) {
            int n = pan.charAt(i) - '0';
            if (alternate) {
                n *= 2;
                if (n > 9) n -= 9;
            }
            sum += n;
            alternate = !alternate;
        }
        return (sum % 10 == 0);
    }

    private static String maskPan(String pan) {
        if (pan.length() <= 10) return "******";
        String first6 = pan.substring(0, 6);
        String last4 = pan.substring(pan.length() - 4);
        int maskedLength = pan.length() - 10;
        return first6 + "*".repeat(maskedLength) + last4;
    }

    private static String detectScheme(String pan) {
        if (pan.startsWith("4")) return "visa";
        if (pan.matches("^(5[1-5]|2[2-7]).*")) return "mastercard";
        if (pan.startsWith("9001")) return "gh-link";
        if (pan.matches("^(506|6500).*")) return "verve";
        if (pan.matches("^3[47].*")) return "amex";
        return "card";
    }

    private static final byte[] LEGACY_V2_AAD = "elepay:card_token:pan:v2".getBytes(StandardCharsets.UTF_8);

    private static byte[] legacyV3Aad(String token) {
        return ("elepay:card_token:pan:v3:" + token).getBytes(StandardCharsets.UTF_8);
    }

    /** Ring context for a card number: bound to its token, shared with the cards module's vault. */
    static String context(String token) {
        return "card_token:" + token;
    }

    private String encrypt(String plainText, String token) {
        if (token == null || token.isBlank()) throw new IllegalStateException("Token binding required to encrypt a card");
        return ring.encrypt(MasterKeyRing.Purpose.CARD_TOKEN, plainText, context(token));
    }

    /**
     * Reads any format this table has held: {@code ENC:v2} (current), pre-ring {@code v3:} / {@code v2:} (root key
     * used directly), pre-ring {@code ENC:v1} envelopes from the cards module, and unprefixed rows from the earliest
     * releases (only with {@code elepay.vault.legacy-master-key}).
     */
    private String decrypt(String stored, String token) {
        if (stored == null) throw new IllegalStateException("Vault decryption failure");
        if (MasterKeyRing.isV2(stored)) {
            if (token == null || token.isBlank()) throw new IllegalStateException("Token binding required to decrypt");
            return ring.decrypt(MasterKeyRing.Purpose.CARD_TOKEN, stored, context(token));
        }
        if (stored.startsWith("ENC:v1:")) {
            EnvelopeEncryption.EncryptedField field = EnvelopeEncryption.EncryptedField.deserialize(stored);
            return ring.firstLegacy(root -> EnvelopeEncryption.decrypt(field, root))
                    .orElseThrow(() -> new IllegalStateException("Vault decryption failure"));
        }
        if (stored.startsWith(V3)) {
            if (token == null || token.isBlank()) {
                throw new IllegalStateException("Token binding required to decrypt v3 ciphertext");
            }
            byte[] combined = decode(stored.substring(V3.length()));
            return ring.firstLegacy(root -> gcmDecrypt(root.getEncoded(), combined, legacyV3Aad(token)))
                    .orElseThrow(() -> new IllegalStateException("Vault decryption failure"));
        }
        if (stored.startsWith(V2)) {
            byte[] combined = decode(stored.substring(V2.length()));
            return ring.firstLegacy(root -> gcmDecrypt(root.getEncoded(), combined, LEGACY_V2_AAD))
                    .orElseThrow(() -> new IllegalStateException("Vault decryption failure"));
        }
        if (legacyKey == null) {
            throw new IllegalStateException(
                    "Legacy card tokens require an externally supplied migration key; refusing fallback decryption");
        }
        try {
            return gcmDecrypt(legacyKey, decode(stored), null);
        } catch (Exception e) {
            throw new IllegalStateException("Vault decryption failure", e);
        }
    }

    private static byte[] decode(String b64) {
        try {
            return Base64.getDecoder().decode(b64);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Vault decryption failure");
        }
    }

    private static String gcmDecrypt(byte[] key, byte[] combined, byte[] aad) throws Exception {
        if (combined.length < GCM_IV_LENGTH + GCM_TAG_LENGTH / 8) throw new IllegalArgumentException("Invalid ciphertext");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(GCM_TAG_LENGTH, combined, 0, GCM_IV_LENGTH));
        if (aad != null) cipher.updateAAD(aad);
        return new String(cipher.doFinal(combined, GCM_IV_LENGTH, combined.length - GCM_IV_LENGTH), StandardCharsets.UTF_8);
    }

    private TokenizedCard mapRecord(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new TokenizedCard(
                rs.getObject("id", UUID.class),
                rs.getString("token"),
                rs.getObject("customer_id", UUID.class),
                rs.getString("masked_pan"),
                rs.getString("scheme"),
                rs.getString("card_type"),
                rs.getString("issuer_bank"),
                rs.getInt("expiry_month"),
                rs.getInt("expiry_year"),
                rs.getString("cardholder_name"),
                rs.getString("status"),
                rs.getObject("created_at", OffsetDateTime.class)
        );
    }
}
