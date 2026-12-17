package com.elepay.security;

import com.elepay.common.RuntimeMode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * The versioned set of root ("master") keys that every at-rest encryption in ELEPAY derives from.
 *
 * <p><b>Rules this class enforces.</b>
 * <ul>
 *   <li>Every root key is exactly 32 random bytes supplied as base64. Passphrases, short keys and zero padding are
 *       refused. In production the values this repository has published are refused too
 *       ({@link ProductionSafetyCheck#KNOWN_SECRETS}).</li>
 *   <li>No purpose ever uses a root key directly. Each purpose gets its own subkey,
 *       {@code HKDF-SHA-256(root, salt, info = "elepay/<purpose>/v1")}, so a ciphertext for one purpose never
 *       decrypts as another and each purpose has its own AES-GCM random-nonce budget.</li>
 *   <li>Ciphertext names its key and purpose: {@code ENC:v2:<keyId>:<purpose>:A256GCM:<base64(iv | ct+tag)>}. The
 *       whole header, and a caller-supplied context such as a row id, are authenticated as AAD. Decryption picks the
 *       key by id, so data written under a previous key keeps working after rotation.</li>
 *   <li>New writes always go under the current key. Previous keys are decrypt-only.</li>
 * </ul>
 *
 * <p><b>Configuration.</b> {@code elepay.vault.master-key} (base64) with {@code elepay.vault.master-key-id} is the
 * current key; {@code elepay.vault.previous-master-keys} lists decrypt-only keys as {@code id:base64,id:base64}. Either
 * value can instead come from a mounted secret file ({@code elepay.vault.master-key-file},
 * {@code elepay.vault.previous-master-keys-file}), which is preferred over environment variables. A real KMS/HSM plugs
 * in through {@link KmsSecretProvider.KeyManagementBackend#loadRing()} by unwrapping the root keys at boot.
 *
 * <p><b>Pre-ring data.</b> Formats written before the ring existed used a root key directly. They stay readable
 * through {@link #firstLegacy(LegacyOp)}, which tries each root key; the re-encryption job in
 * {@link KeyRotationMonitor} rewrites them to the v2 format and they should then be gone.
 */
@Component
public final class MasterKeyRing {
    private static final Logger log = LoggerFactory.getLogger(MasterKeyRing.class);

    public static final String V2_PREFIX = "ENC:v2:";
    public static final String ALGORITHM = "A256GCM";
    /** Key id used when {@code elepay.vault.master-key-id} is not set: the key that existed before the ring. */
    public static final String DEFAULT_KEY_ID = "mk-1";

    private static final int KEY_BYTES = 32;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final byte[] HKDF_SALT = "elepay/master-key-ring/hkdf-salt/v1".getBytes(StandardCharsets.UTF_8);
    private static final Pattern KEY_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    private static final SecureRandom RNG = new SecureRandom();

    /** What a subkey is for. The label is part of the HKDF info and of every v2 header. */
    public enum Purpose {
        /** Card numbers in {@code card_token.encrypted_pan}. */
        CARD_TOKEN("card-token"),
        /** Keyed card fingerprints (blind index) in {@code card_token.fingerprint}. */
        CARD_FINGERPRINT("card-fingerprint"),
        /** Issued-card numbers (cards.CardPanVault). */
        CARD_PAN("card-pan"),
        /** Card verification key for issued-card CVV2. */
        CARD_CVK("card-cvk"),
        /** Network (EMVCo) token numbers and the fallback cryptogram key. */
        NETWORK_TOKEN("network-token"),
        /** API-key signing secrets, webhook secrets, DUKPT IPEKs, tap-tag keys ({@link KmsSecretProvider}). */
        KEK_SECRETS("kek-secrets"),
        /** Key check values stored so a key id can never silently change its material. */
        KEY_CHECK("key-check");

        private final String label;

        Purpose(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }

        static Optional<Purpose> fromLabel(String label) {
            for (Purpose p : values()) {
                if (p.label.equals(label)) return Optional.of(p);
            }
            return Optional.empty();
        }
    }

    /** An operation on a root key, used only to read formats written before the ring existed. */
    @FunctionalInterface
    public interface LegacyOp<T> {
        T apply(SecretKey rootKey) throws Exception;
    }

    /** Parsed v2 header. */
    public record Header(String keyId, String purpose, String algorithm, String payload) {}

    private final String currentKeyId;
    /** Ordered: current key first, then previous keys in the order configured. */
    private final Map<String, byte[]> roots;
    private final Map<String, byte[]> subkeys = new ConcurrentHashMap<>();
    private final boolean ephemeral;

    @Autowired
    public MasterKeyRing(@Value("${elepay.vault.master-key:}") String currentKey,
                         @Value("${elepay.vault.master-key-id:" + DEFAULT_KEY_ID + "}") String currentKeyId,
                         @Value("${elepay.vault.master-key-file:}") String currentKeyFile,
                         @Value("${elepay.vault.previous-master-keys:}") String previousKeys,
                         @Value("${elepay.vault.previous-master-keys-file:}") String previousKeysFile,
                         Environment env) {
        this(Config.of(currentKey, currentKeyId, currentKeyFile, previousKeys, previousKeysFile),
                RuntimeMode.isProduction(env));
    }

    /** Configuration as read from properties; files win over inline values only when the inline value is blank. */
    public record Config(String currentKey, String currentKeyId, String currentKeyFile,
                         String previousKeys, String previousKeysFile) {
        public static Config of(String currentKey, String currentKeyId, String currentKeyFile,
                                String previousKeys, String previousKeysFile) {
            return new Config(currentKey, currentKeyId, currentKeyFile, previousKeys, previousKeysFile);
        }
    }

    /**
     * Builds the ring. {@code production} turns on the fail-closed checks: a key is required (no ephemeral key),
     * published values are refused and key files must not be readable by other users.
     */
    public MasterKeyRing(Config config, boolean production) {
        String current = blankToNull(config.currentKey());
        String file = blankToNull(config.currentKeyFile());
        if (file != null) {
            String fromFile = readSecretFile("elepay.vault.master-key-file", file, production);
            if (current != null && !current.trim().equals(fromFile)) {
                throw new IllegalStateException("elepay.vault.master-key and elepay.vault.master-key-file are both set "
                        + "and differ; set only one");
            }
            current = fromFile;
        }
        String previous = blankToNull(config.previousKeys());
        String previousFile = blankToNull(config.previousKeysFile());
        if (previousFile != null) {
            String fromFile = readSecretFile("elepay.vault.previous-master-keys-file", previousFile, production);
            previous = previous == null ? fromFile : previous + "," + fromFile;
        }
        String id = blankToNull(config.currentKeyId()) == null ? DEFAULT_KEY_ID : config.currentKeyId().trim();
        LinkedHashMap<String, byte[]> keys = new LinkedHashMap<>();
        boolean eph = false;
        if (current == null) {
            if (production) {
                throw new IllegalStateException("elepay.vault.master-key (or elepay.vault.master-key-file) is required: "
                        + "base64 of 32 random bytes (openssl rand -base64 32). Refusing to start without it.");
            }
            byte[] random = new byte[KEY_BYTES];
            RNG.nextBytes(random);
            keys.put(requireKeyId(id), random);
            eph = true;
            log.warn("elepay.vault.master-key is not set: using a random per-process master key (non-production only). "
                    + "Data encrypted now will be unreadable after a restart.");
        } else {
            keys.put(requireKeyId(id), parseKey("elepay.vault.master-key", current, production));
        }
        if (previous != null) {
            for (String entry : previous.split("[,\\s]+")) {
                if (entry.isBlank()) continue;
                int colon = entry.indexOf(':');
                if (colon <= 0) {
                    throw new IllegalStateException("elepay.vault.previous-master-keys entries must be id:base64 "
                            + "(got an entry without an id)");
                }
                String prevId = requireKeyId(entry.substring(0, colon).trim());
                byte[] material = parseKey("elepay.vault.previous-master-keys[" + prevId + "]",
                        entry.substring(colon + 1), production);
                if (keys.containsKey(prevId)) {
                    throw new IllegalStateException("Master key id '" + prevId + "' appears more than once in the key "
                            + "ring; every key needs its own id");
                }
                keys.put(prevId, material);
            }
        }
        rejectReusedMaterial(keys);
        this.currentKeyId = id;
        this.roots = Collections.unmodifiableMap(keys);
        this.ephemeral = eph;
    }

    private MasterKeyRing(String currentKeyId, LinkedHashMap<String, byte[]> keys) {
        this.currentKeyId = currentKeyId;
        this.roots = Collections.unmodifiableMap(keys);
        this.ephemeral = false;
        rejectReusedMaterial(keys);
    }

    /**
     * A single-key ring from base64 text, for code that is handed one key (tests, custom backends). Strict about
     * length; does not apply the production deny-list.
     */
    public static MasterKeyRing fromBase64(String base64Key) {
        return fromBase64(DEFAULT_KEY_ID, base64Key);
    }

    public static MasterKeyRing fromBase64(String keyId, String base64Key) {
        if (base64Key == null || base64Key.isBlank()) {
            throw new IllegalStateException("elepay.vault.master-key is required: base64 of 32 random bytes "
                    + "(openssl rand -base64 32)");
        }
        LinkedHashMap<String, byte[]> keys = new LinkedHashMap<>();
        keys.put(requireKeyId(keyId), parseKey("elepay.vault.master-key", base64Key, false));
        return new MasterKeyRing(keyId, keys);
    }

    /** A ring from raw keys: {@code current} first, then {@code previous} in iteration order. */
    public static MasterKeyRing of(String currentKeyId, byte[] current, Map<String, byte[]> previous) {
        LinkedHashMap<String, byte[]> keys = new LinkedHashMap<>();
        keys.put(requireKeyId(currentKeyId), requireLength("current master key", current).clone());
        if (previous != null) {
            previous.forEach((k, v) -> {
                if (keys.putIfAbsent(requireKeyId(k), requireLength("previous master key " + k, v).clone()) != null) {
                    throw new IllegalStateException("Master key id '" + k + "' appears more than once in the key ring");
                }
            });
        }
        return new MasterKeyRing(currentKeyId, keys);
    }

    public static MasterKeyRing of(String currentKeyId, byte[] current) {
        return of(currentKeyId, current, Map.of());
    }

    // ---------------------------------------------------------------- key parsing

    /**
     * Decodes a base64 root key and checks it: exactly 32 bytes, not trivially weak and, in production, not a
     * value published in this repository.
     */
    public static byte[] parseKey(String name, String base64, boolean production) {
        if (base64 == null || base64.isBlank()) {
            throw new IllegalStateException(name + " is required: base64 of 32 random bytes (openssl rand -base64 32)");
        }
        String trimmed = base64.trim();
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(trimmed);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(name + " is not valid base64; it must be base64 of 32 random bytes "
                    + "(openssl rand -base64 32)");
        }
        requireLength(name, decoded);
        if (production && isPublished(trimmed, decoded)) {
            throw new IllegalStateException(name + " is a value published in the ELEPAY repository and is therefore "
                    + "not secret; generate a new key (openssl rand -base64 32)");
        }
        return decoded;
    }

    private static byte[] requireLength(String name, byte[] key) {
        if (key == null || key.length != KEY_BYTES) {
            throw new IllegalStateException(name + " must be exactly 32 random bytes (base64 of 32 random bytes); got "
                    + (key == null ? 0 : key.length) + " bytes");
        }
        boolean allSame = true;
        for (byte b : key) {
            if (b != key[0]) {
                allSame = false;
                break;
            }
        }
        if (allSame) {
            throw new IllegalStateException(name + " is a constant byte pattern, not random key material");
        }
        return key;
    }

    /** True for the published test/dev values that {@link ProductionSafetyCheck} also refuses. */
    static boolean isPublished(String text, byte[] decoded) {
        Set<String> known = ProductionSafetyCheck.KNOWN_SECRETS;
        if (known.contains(text)) return true;
        for (String k : known) {
            try {
                if (MessageDigest.isEqual(Base64.getDecoder().decode(k), decoded)) return true;
            } catch (IllegalArgumentException notBase64) {
                if (MessageDigest.isEqual(k.getBytes(StandardCharsets.UTF_8), decoded)) return true;
            }
        }
        return false;
    }

    private static String requireKeyId(String id) {
        if (id == null || !KEY_ID.matcher(id).matches()) {
            throw new IllegalStateException("Master key id '" + id + "' is invalid: use 1-64 letters, digits, '.', '_' "
                    + "or '-', starting with a letter or digit (for example mk-2026-12)");
        }
        return id;
    }

    private static void rejectReusedMaterial(Map<String, byte[]> keys) {
        List<Map.Entry<String, byte[]>> list = new ArrayList<>(keys.entrySet());
        for (int i = 0; i < list.size(); i++) {
            for (int j = i + 1; j < list.size(); j++) {
                if (MessageDigest.isEqual(list.get(i).getValue(), list.get(j).getValue())) {
                    throw new IllegalStateException("Master keys '" + list.get(i).getKey() + "' and '"
                            + list.get(j).getKey() + "' have the same material; a rotation needs a new random key");
                }
            }
        }
    }

    private static String readSecretFile(String property, String path, boolean production) {
        Path p = Path.of(path);
        try {
            if (production) {
                try {
                    // Check the file that is actually read. Secret volumes (Kubernetes, Docker) expose each key as a
                    // symlink, and a symlink's own mode is always 0777.
                    Set<PosixFilePermission> perms = Files.getPosixFilePermissions(p.toRealPath());
                    if (perms.contains(PosixFilePermission.OTHERS_READ) || perms.contains(PosixFilePermission.OTHERS_WRITE)
                            || perms.contains(PosixFilePermission.GROUP_WRITE)) {
                        throw new IllegalStateException(property + " (" + path + ") is readable or writable by other "
                                + "users; mount it 0400 or 0440");
                    }
                } catch (UnsupportedOperationException noPosix) {
                    // Non-POSIX file system: nothing to check.
                }
            }
            String content = Files.readString(p, StandardCharsets.UTF_8).trim();
            if (content.isEmpty()) {
                throw new IllegalStateException(property + " (" + path + ") is empty");
            }
            return content;
        } catch (IOException e) {
            throw new IllegalStateException(property + " (" + path + ") cannot be read: " + e.getClass().getSimpleName());
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    // ---------------------------------------------------------------- key access

    public String currentKeyId() {
        return currentKeyId;
    }

    /** Every key id in the ring, current first. */
    public List<String> keyIds() {
        return List.copyOf(roots.keySet());
    }

    public boolean contains(String keyId) {
        return roots.containsKey(keyId);
    }

    /** True when no key was configured and a per-process random key is in use (non-production only). */
    public boolean ephemeral() {
        return ephemeral;
    }

    /** The prefix every value written now starts with: {@code ENC:v2:<currentKeyId>:}. */
    public String currentPrefix() {
        return V2_PREFIX + currentKeyId + ":";
    }

    /** True when {@code stored} is v2 ciphertext under the current key. */
    public boolean isCurrent(String stored) {
        return stored != null && stored.startsWith(currentPrefix());
    }

    public static boolean isV2(String stored) {
        return stored != null && stored.startsWith(V2_PREFIX);
    }

    /** A per-purpose subkey (HKDF-SHA-256), as a {@link SecretKey}. Never the root key. */
    SecretKey subkey(String keyId, Purpose purpose) {
        return new SecretKeySpec(subkeyBytes(keyId, purpose), "AES");
    }

    private byte[] subkeyBytes(String keyId, Purpose purpose) {
        byte[] root = roots.get(keyId);
        if (root == null) {
            throw new IllegalStateException("Master key '" + keyId + "' is not in the key ring; add it to "
                    + "elepay.vault.previous-master-keys until the re-encryption job has moved its data");
        }
        return subkeys.computeIfAbsent(keyId + "/" + purpose.label(),
                k -> hkdfSha256(root, HKDF_SALT, ("elepay/" + purpose.label() + "/v1").getBytes(StandardCharsets.UTF_8),
                        KEY_BYTES));
    }

    /** HMAC-SHA-256 of {@code data} under the current key's subkey for {@code purpose}. */
    public byte[] hmac(Purpose purpose, byte[] data) {
        return hmacSha256(subkeyBytes(currentKeyId, purpose), data);
    }

    /** HMAC-SHA-256 under every key in the ring (current first): for lookups and verification across a rotation. */
    public List<byte[]> hmacAll(Purpose purpose, byte[] data) {
        List<byte[]> out = new ArrayList<>(roots.size());
        for (String id : roots.keySet()) out.add(hmacSha256(subkeyBytes(id, purpose), data));
        return out;
    }

    /** A value safe to store that identifies a key's material, so a key id can never silently change its key. */
    public String checkValue(String keyId) {
        byte[] mac = hmacSha256(subkeyBytes(keyId, Purpose.KEY_CHECK),
                "elepay/key-check-value".getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(Arrays.copyOf(mac, 16));
    }

    // ---------------------------------------------------------------- v2 ciphertext

    public String encrypt(Purpose purpose, String plaintext, String context) {
        if (plaintext == null) return null;
        return encrypt(purpose, plaintext.getBytes(StandardCharsets.UTF_8), context);
    }

    public String encrypt(Purpose purpose, byte[] plaintext, String context) {
        String header = V2_PREFIX + currentKeyId + ":" + purpose.label() + ":" + ALGORITHM + ":";
        try {
            byte[] iv = new byte[IV_BYTES];
            RNG.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, subkey(currentKeyId, purpose), new GCMParameterSpec(TAG_BITS, iv));
            c.updateAAD(aad(header, context));
            byte[] ct = c.doFinal(plaintext);
            byte[] out = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(ct, 0, out, iv.length, ct.length);
            return header + Base64.getEncoder().encodeToString(out);
        } catch (Exception e) {
            throw new IllegalStateException("Master key ring encryption failed", e);
        }
    }

    public String decrypt(Purpose purpose, String stored, String context) {
        return new String(decryptBytes(purpose, stored, context), StandardCharsets.UTF_8);
    }

    /**
     * Decrypts v2 ciphertext written for {@code purpose} with the same {@code context}. Throws
     * {@link IllegalStateException} for another purpose, an unknown key, another context or tampering.
     */
    public byte[] decryptBytes(Purpose purpose, String stored, String context) {
        Header h = parseHeader(stored).orElseThrow(
                () -> new IllegalStateException("Not master-key-ring ciphertext (expected " + V2_PREFIX + ")"));
        if (!purpose.label().equals(h.purpose())) {
            throw new IllegalStateException("Ciphertext was written for purpose '" + h.purpose() + "', not '"
                    + purpose.label() + "'");
        }
        if (!ALGORITHM.equals(h.algorithm())) {
            throw new IllegalStateException("Unsupported ciphertext algorithm '" + h.algorithm() + "'");
        }
        if (!roots.containsKey(h.keyId())) {
            throw new IllegalStateException("Ciphertext was written under master key '" + h.keyId() + "', which is not "
                    + "in the key ring; add it to elepay.vault.previous-master-keys");
        }
        String header = stored.substring(0, stored.length() - h.payload().length());
        try {
            byte[] raw = Base64.getDecoder().decode(h.payload());
            if (raw.length < IV_BYTES + TAG_BITS / 8) throw new IllegalArgumentException("short ciphertext");
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, subkey(h.keyId(), purpose), new GCMParameterSpec(TAG_BITS, raw, 0, IV_BYTES));
            c.updateAAD(aad(header, context));
            return c.doFinal(raw, IV_BYTES, raw.length - IV_BYTES);
        } catch (Exception e) {
            throw new IllegalStateException("Master key ring decryption failed (wrong context, key or tampered data)");
        }
    }

    /** Parses {@code ENC:v2:<keyId>:<purpose>:<alg>:<payload>}; empty for anything else. */
    public static Optional<Header> parseHeader(String stored) {
        if (!isV2(stored)) return Optional.empty();
        String[] parts = stored.substring(V2_PREFIX.length()).split(":", 4);
        if (parts.length != 4 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) return Optional.empty();
        return Optional.of(new Header(parts[0], parts[1], parts[2], parts[3]));
    }

    /** The key id a stored value is under: the v2 key id, or empty for pre-ring formats and plain text. */
    public static Optional<String> keyIdOf(String stored) {
        return parseHeader(stored).map(Header::keyId);
    }

    private static byte[] aad(String header, String context) {
        byte[] h = header.getBytes(StandardCharsets.UTF_8);
        byte[] c = (context == null ? "" : context).getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[h.length + 1 + c.length];
        System.arraycopy(h, 0, out, 0, h.length);
        out[h.length] = 0;
        System.arraycopy(c, 0, out, h.length + 1, c.length);
        return out;
    }

    // ---------------------------------------------------------------- pre-ring formats

    /**
     * Runs {@code op} with each root key, current first, and returns the first result that does not throw. Only for
     * reading data written before the ring existed, when a root key was used directly; never for new writes.
     */
    public <T> Optional<T> firstLegacy(LegacyOp<T> op) {
        for (byte[] root : roots.values()) {
            try {
                T result = op.apply(new SecretKeySpec(root, "AES"));
                if (result != null) return Optional.of(result);
            } catch (Exception wrongKey) {
                // try the next key
            }
        }
        return Optional.empty();
    }

    /** Runs {@code op} with every root key, current first, skipping keys for which it throws. */
    public <T> List<T> mapLegacy(LegacyOp<T> op) {
        List<T> out = new ArrayList<>();
        for (byte[] root : roots.values()) {
            try {
                T result = op.apply(new SecretKeySpec(root, "AES"));
                if (result != null) out.add(result);
            } catch (Exception ignored) {
                // skip
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- primitives

    /** RFC 5869 HKDF with HMAC-SHA-256. */
    static byte[] hkdfSha256(byte[] ikm, byte[] salt, byte[] info, int length) {
        if (length > 255 * 32) throw new IllegalArgumentException("HKDF output too long");
        byte[] prk = hmacSha256(salt == null || salt.length == 0 ? new byte[32] : salt, ikm);
        byte[] out = new byte[length];
        byte[] t = new byte[0];
        int pos = 0;
        for (int i = 1; pos < length; i++) {
            byte[] input = new byte[t.length + info.length + 1];
            System.arraycopy(t, 0, input, 0, t.length);
            System.arraycopy(info, 0, input, t.length, info.length);
            input[input.length - 1] = (byte) i;
            t = hmacSha256(prk, input);
            int n = Math.min(t.length, length - pos);
            System.arraycopy(t, 0, out, pos, n);
            pos += n;
        }
        Arrays.fill(prk, (byte) 0);
        return out;
    }

    static byte[] hmacSha256(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }

    @Override
    public String toString() {
        return "MasterKeyRing[current=" + currentKeyId + ", keys=" + roots.keySet() + "]";
    }
}
