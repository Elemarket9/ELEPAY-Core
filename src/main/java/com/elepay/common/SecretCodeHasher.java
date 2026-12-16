package com.elepay.common;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * Keyed hashes for short secrets: one-time codes, PINs and pairing codes.
 *
 * <p>A six-digit code has only a million values, so a plain or constant-salt SHA-256 of it is reversed in
 * milliseconds by anyone who reads the database (a leaked backup, a read replica). Here every code is hashed with
 * HMAC-SHA-512 under a server-side pepper that never touches the database. The pepper is derived with HKDF-SHA-256
 * from the integrity MAC key ({@link IntegrityKeys}), so no new secret has to be configured, and each previous MAC
 * key keeps its own pepper so stored hashes survive a key rotation. Symmetric MACs keep their strength against
 * quantum computers (Grover only halves the effective key length of a 512-bit pepper).
 *
 * <p>The MAC input is domain separated: {@code "elepay:<purpose>:v1|" + len(binding) + ":" + binding + "|" + code}.
 * The purpose keeps one kind of code from being accepted as another, and the binding (a challenge id, a card, a
 * terminal) ties the code to the one thing it was issued for, so the same code on two records gives two hashes.
 *
 * <p>Stored form: {@code h2:<key id>:<base64url MAC>}. Values without the {@code h2:} prefix are legacy unkeyed
 * hashes; callers pass the legacy hash they used to compute so rows written before this change still verify, and
 * {@link Match#STALE} tells them to re-hash a long-lived value.
 */
@Component
public class SecretCodeHasher {
    public static final String PREFIX = "h2:";
    static final String PEPPER_INFO = "elepay/secret-code-pepper/v1";
    private static final Pattern PURPOSE = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");
    private static final int PEPPER_BYTES = 64;

    /** Outcome of checking a presented code against a stored hash. */
    public enum Match {
        /** The code is wrong, or the stored value is missing or unreadable. */
        NONE,
        /** The code matches a hash in the current format under the current key. */
        CURRENT,
        /** The code matches a legacy hash or one made under an older key: re-hash it if the value lives long. */
        STALE;

        public boolean matched() { return this != NONE; }
    }

    private final String currentKeyId;
    private final Map<String, SecretKeySpec> peppers = new LinkedHashMap<>();

    public SecretCodeHasher(IntegrityKeys keys) {
        List<String> ids = keys.macKeyIds();
        this.currentKeyId = keys.macKeyId();
        for (String id : ids) {
            peppers.put(id, new SecretKeySpec(keys.deriveKey(id, PEPPER_INFO, PEPPER_BYTES), "HmacSHA512"));
        }
    }

    /** The value to store for a new code. Always the current format and key. */
    public String hash(String purpose, String binding, String code) {
        return format(currentKeyId, purpose, binding, code);
    }

    /**
     * Checks {@code code} against {@code stored} in constant time.
     *
     * @param legacyHash what the code would have been stored as before keyed hashing, or null if no legacy rows
     *                   can exist. Compared only when {@code stored} is not in the current format.
     */
    public Match check(String stored, String purpose, String binding, String code, String legacyHash) {
        requirePurpose(purpose);
        if (stored == null || code == null) {
            // Same work as a real check, so a missing row does not answer faster than a wrong code.
            hash(purpose, binding, code == null ? "" : code);
            return Match.NONE;
        }
        if (stored.startsWith(PREFIX)) {
            int sep = stored.indexOf(':', PREFIX.length());
            String keyId = sep < 0 ? "" : stored.substring(PREFIX.length(), sep);
            boolean known = peppers.containsKey(keyId);
            String expected = format(known ? keyId : currentKeyId, purpose, binding, code);
            boolean equal = MessageDigest.isEqual(bytes(stored), bytes(expected));
            if (!known || !equal) return Match.NONE;
            return keyId.equals(currentKeyId) ? Match.CURRENT : Match.STALE;
        }
        hash(purpose, binding, code);
        return legacyHash != null && MessageDigest.isEqual(bytes(stored), bytes(legacyHash)) ? Match.STALE : Match.NONE;
    }

    /** Shorthand for {@code check(...).matched()}. */
    public boolean matches(String stored, String purpose, String binding, String code, String legacyHash) {
        return check(stored, purpose, binding, code, legacyHash).matched();
    }

    /**
     * Every stored value this code could have, for tables that find a row by its code hash rather than checking a
     * known row: the current key first, then older keys, then the legacy hash if given.
     */
    public List<String> lookupHashes(String purpose, String binding, String code, String legacyHash) {
        List<String> out = new ArrayList<>();
        for (String id : peppers.keySet()) out.add(format(id, purpose, binding, code));
        if (legacyHash != null) out.add(legacyHash);
        return out;
    }

    /** True when a stored value is in the current keyed format (under any configured key). */
    public static boolean isKeyedFormat(String stored) {
        return stored != null && stored.startsWith(PREFIX);
    }

    private String format(String keyId, String purpose, String binding, String code) {
        requirePurpose(purpose);
        if (code == null) throw new IllegalArgumentException("code is required");
        String b = binding == null ? "" : binding;
        String input = "elepay:" + purpose + ":v1|" + b.length() + ":" + b + "|" + code;
        try {
            Mac mac = Mac.getInstance("HmacSHA512");
            mac.init(peppers.get(keyId));
            byte[] tag = mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
            return PREFIX + keyId + ":" + Base64.getUrlEncoder().withoutPadding().encodeToString(tag);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA512 unavailable", e);
        }
    }

    private static void requirePurpose(String purpose) {
        if (purpose == null || !PURPOSE.matcher(purpose).matches()) {
            throw new IllegalArgumentException("Invalid secret code purpose: " + purpose);
        }
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
