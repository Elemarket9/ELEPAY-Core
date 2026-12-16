package com.elepay.cards;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.Set;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import com.elepay.security.MasterKeyRing;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * PCI DSS 4.0.1 compliant cryptographic vault for issued-card PANs and CVV2.
 *
 * <p>Card numbers are AES-256-GCM encrypted under the {@code card-pan} HKDF subkey of the current
 * {@link MasterKeyRing} key ({@code ENC:v2:<keyId>:card-pan:A256GCM:...}), with the card id as authenticated context.
 * Pre-ring {@code v1:env:} values (a per-record DEK wrapped directly by a root key) still decrypt. CVV2 is derived from
 * the {@code card-cvk} subkey and never stored.
 */
@Component
public class CardPanVault {
    private static final int GCM_TAG_LENGTH = 128;
    private static final int GCM_IV_LENGTH = 12;
    /** Pre-ring envelope format; read-only. */
    public static final String VERSION_PREFIX = "v1:env:";

    public static final Set<String> PROHIBITED_TEST_BINS = Set.of(
            "411111", "539999", "400000", "555555"
    );

    private final MasterKeyRing ring;

    public CardPanVault(String masterKey) {
        this(MasterKeyRing.fromBase64(masterKey));
    }

    @Autowired
    public CardPanVault(MasterKeyRing ring) {
        this.ring = ring;
    }

    public static void assertProductionBin(String bin) {
        if (bin == null || bin.length() < 6) {
            throw new IllegalArgumentException("Invalid BIN length: " + bin);
        }
        String prefix6 = bin.substring(0, 6);
        if (PROHIBITED_TEST_BINS.contains(prefix6)) {
            throw new IllegalStateException("Test BIN prohibited in production: " + prefix6);
        }
    }

    public static boolean isValidLuhn(String pan) {
        if (pan == null || pan.length() < 13 || pan.length() > 19) {
            return false;
        }
        int sum = 0;
        boolean alternate = false;
        for (int i = pan.length() - 1; i >= 0; i--) {
            int n = pan.charAt(i) - '0';
            if (n < 0 || n > 9) return false;
            if (alternate) {
                n *= 2;
                if (n > 9) n -= 9;
            }
            sum += n;
            alternate = !alternate;
        }
        return (sum % 10 == 0);
    }

    public static int calculateLuhnCheckDigit(String numberWithoutCheck) {
        int sum = 0;
        boolean alternate = true;
        for (int i = numberWithoutCheck.length() - 1; i >= 0; i--) {
            int n = numberWithoutCheck.charAt(i) - '0';
            if (alternate) {
                n *= 2;
                if (n > 9) n -= 9;
            }
            sum += n;
            alternate = !alternate;
        }
        return (10 - (sum % 10)) % 10;
    }

    private static String context(UUID cardId) {
        return "card:" + cardId;
    }

    /** Encrypts a card number under the current master key, bound to {@code cardId}. */
    public String encryptPan(UUID cardId, String pan) {
        if (pan == null || pan.isBlank()) {
            throw new IllegalArgumentException("PAN cannot be blank");
        }
        if (cardId == null) {
            throw new IllegalArgumentException("Card id is required");
        }
        return ring.encrypt(MasterKeyRing.Purpose.CARD_PAN, pan, context(cardId));
    }

    /**
     * Decrypts a card number written for {@code cardId}: {@code ENC:v2} under whichever ring key its header names, or
     * a pre-ring {@code v1:env:} envelope under whichever root key wrapped it.
     */
    public String decryptPan(UUID cardId, String encryptedPan) {
        if (encryptedPan != null && MasterKeyRing.isV2(encryptedPan)) {
            try {
                return ring.decrypt(MasterKeyRing.Purpose.CARD_PAN, encryptedPan, context(cardId));
            } catch (IllegalStateException e) {
                throw new IllegalStateException("Envelope decryption failed or authentication tag mismatch", e);
            }
        }
        if (encryptedPan == null || !encryptedPan.startsWith(VERSION_PREFIX)) {
            throw new IllegalStateException("Invalid or unauthenticated envelope ciphertext");
        }
        return ring.firstLegacy(root -> decryptLegacyEnvelope(root.getEncoded(), cardId, encryptedPan))
                .orElseThrow(() -> new IllegalStateException("Envelope decryption failed or authentication tag mismatch"));
    }

    /** True when {@code encryptedPan} is already under the current master key. */
    public boolean isCurrent(String encryptedPan) {
        return ring.isCurrent(encryptedPan);
    }

    private static String decryptLegacyEnvelope(byte[] kek, UUID cardId, String encryptedPan) throws Exception {
        byte[] payload = Base64.getDecoder().decode(encryptedPan.substring(VERSION_PREFIX.length()));
        int offset = 0;
        byte[] ivDek = Arrays.copyOfRange(payload, offset, offset + GCM_IV_LENGTH);
        offset += GCM_IV_LENGTH;
        int wrappedDekLen = ((payload[offset++] & 0xff) << 8) | (payload[offset++] & 0xff);
        byte[] wrappedDek = Arrays.copyOfRange(payload, offset, offset + wrappedDekLen);
        offset += wrappedDekLen;
        byte[] ivPan = Arrays.copyOfRange(payload, offset, offset + GCM_IV_LENGTH);
        offset += GCM_IV_LENGTH;
        byte[] panCiphertext = Arrays.copyOfRange(payload, offset, payload.length);

        Cipher dekCipher = Cipher.getInstance("AES/GCM/NoPadding");
        dekCipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(kek, "AES"), new GCMParameterSpec(GCM_TAG_LENGTH, ivDek));
        dekCipher.updateAAD(("elepay:card:dek:v1:" + cardId).getBytes(StandardCharsets.UTF_8));
        byte[] dek = dekCipher.doFinal(wrappedDek);
        try {
            Cipher panCipher = Cipher.getInstance("AES/GCM/NoPadding");
            panCipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(dek, "AES"), new GCMParameterSpec(GCM_TAG_LENGTH, ivPan));
            panCipher.updateAAD(("elepay:card:pan:v1:" + cardId).getBytes(StandardCharsets.UTF_8));
            return new String(panCipher.doFinal(panCiphertext), StandardCharsets.UTF_8);
        } finally {
            Arrays.fill(dek, (byte) 0);
        }
    }

    /**
     * Generates a 3-digit CVV2 cryptographically from PAN and Expiry using the current card verification subkey.
     * Never stored in any database.
     */
    public String computeCvv2(String pan, int expiryMonth, int expiryYear) {
        return cvv2(ring.hmac(MasterKeyRing.Purpose.CARD_CVK, cvvInput(pan, expiryMonth, expiryYear)));
    }

    private static byte[] cvvInput(String pan, int expiryMonth, int expiryYear) {
        return (pan + String.format("%02d%02d", expiryMonth, expiryYear % 100) + "000").getBytes(StandardCharsets.UTF_8);
    }

    private static String cvv2(byte[] hash) {
        int code = (((hash[0] & 0x7f) << 24) | ((hash[1] & 0xff) << 16) | ((hash[2] & 0xff) << 8) | (hash[3] & 0xff)) & 0x7fffffff;
        return String.format("%03d", code % 1000);
    }

    /**
     * Verifies CVV2 in constant time without retaining SAD.
     */
    public boolean verifyCvv2(String pan, int expiryMonth, int expiryYear, String presentedCvv2) {
        if (presentedCvv2 == null || presentedCvv2.isBlank() || presentedCvv2.length() != 3) {
            return false;
        }
        // Cards issued under a previous master key keep verifying while that key is in the ring.
        boolean match = false;
        byte[] presented = presentedCvv2.getBytes(StandardCharsets.UTF_8);
        for (byte[] hash : ring.hmacAll(MasterKeyRing.Purpose.CARD_CVK, cvvInput(pan, expiryMonth, expiryYear))) {
            match |= MessageDigest.isEqual(cvv2(hash).getBytes(StandardCharsets.UTF_8), presented);
        }
        return match;
    }
}
