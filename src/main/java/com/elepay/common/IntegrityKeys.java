package com.elepay.common;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import com.elepay.security.pqc.CryptoSuites;
import com.elepay.security.pqc.PqcKeys;
import org.bouncycastle.jcajce.spec.MLDSAParameterSpec;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Keys and primitives for tamper evidence, chosen to stay secure against quantum computers.
 *
 * <ul>
 *   <li><b>Keyed integrity</b>: HMAC-SHA-512 under a 256-bit or longer secret. Symmetric MACs keep their
 *       security against quantum attack (Grover's algorithm only halves the effective key length), and a
 *       keyed MAC means an insider with database access cannot recompute a valid chain.</li>
 *   <li><b>Hybrid signatures</b>: every signature is made twice, with Ed25519 and with ML-DSA-65
 *       (FIPS 204, NIST security category 3). A signature verifies only if both do, so it holds unless both
 *       the classical and the post-quantum scheme are broken.</li>
 *   <li><b>Composite signatures (v2)</b>: new audit checkpoints use
 *       {@link com.elepay.security.pqc.HybridSignature}, the IETF LAMPS composite ML-DSA-65 + Ed25519
 *       construction with domain separation and a context string, stored in a self-describing encoding
 *       (suite id, key id, format version). The suite comes from {@code elepay.crypto.signature-suite};
 *       verification takes it from the stored signature.</li>
 *   <li><b>Crypto-agility</b>: every stored value names its algorithm and key id; previous MAC keys stay
 *       usable for verification and every signing key's public half is recorded, so keys can rotate.</li>
 *   <li><b>Parameter sets</b>: signing and verification keys must be exactly Ed25519 and ML-DSA-65; an ML-DSA-44/87
 *       or Ed448 key is refused when loaded.</li>
 * </ul>
 *
 * <p>In production the keys come from configuration backed by a secrets manager or HSM; development
 * profiles may let the application generate throwaway signing keys.
 */
@Component
public class IntegrityKeys {
    private static final Logger log = LoggerFactory.getLogger(IntegrityKeys.class);
    public static final String MAC_ALGORITHM = "HMAC-SHA-512";
    public static final String SIGNATURE_ALGORITHM = "Ed25519+ML-DSA-65";
    static final String BC = BouncyCastleProvider.PROVIDER_NAME;

    static {
        if (Security.getProvider(BC) == null) Security.addProvider(new BouncyCastleProvider());
    }

    private final String macKeyId;
    private final Map<String, byte[]> macKeys = new LinkedHashMap<>();
    private final KeyPair ed25519;
    private final KeyPair mldsa;
    private final String signingKeyId;
    private final com.elepay.security.pqc.HybridSignature.KeyPair hybrid;
    private final CryptoSuites suites;

    public IntegrityKeys(String macKey, String previousMacKeys, String ed25519Key, String mldsaKey,
                         boolean allowEphemeral) {
        this(macKey, previousMacKeys, ed25519Key, mldsaKey, allowEphemeral, CryptoSuites.defaults());
    }

    @Autowired
    public IntegrityKeys(@Value("${elepay.integrity.mac-key:}") String macKey,
                         @Value("${elepay.integrity.previous-mac-keys:}") String previousMacKeys,
                         @Value("${elepay.integrity.ed25519-private-key:}") String ed25519Key,
                         @Value("${elepay.integrity.mldsa65-private-key:}") String mldsaKey,
                         @Value("${elepay.integrity.allow-ephemeral-signing-keys:false}") boolean allowEphemeral,
                         CryptoSuites suites) {
        this.suites = suites == null ? CryptoSuites.defaults() : suites;
        byte[] current = macKey(macKey);
        this.macKeyId = keyId(current);
        macKeys.put(macKeyId, current);
        for (String previous : previousMacKeys.split(",")) {
            if (!previous.isBlank()) {
                byte[] k = macKey(previous.trim());
                macKeys.putIfAbsent(keyId(k), k);
            }
        }
        if (ed25519Key.isBlank() || mldsaKey.isBlank()) {
            if (!allowEphemeral) {
                throw new IllegalStateException("elepay.integrity.ed25519-private-key and mldsa65-private-key are required");
            }
            log.warn("Using throwaway integrity signing keys: signatures will not verify after a restart");
            this.ed25519 = generate("Ed25519", null);
            this.mldsa = generate("ML-DSA", MLDSAParameterSpec.ml_dsa_65);
        } else {
            this.ed25519 = load(PqcKeys.Component.ED25519, ed25519Key);
            this.mldsa = load(PqcKeys.Component.MLDSA65, mldsaKey);
        }
        this.signingKeyId = keyId(concat(ed25519.getPublic().getEncoded(), mldsa.getPublic().getEncoded()));
        this.hybrid = new com.elepay.security.pqc.HybridSignature.KeyPair(
                new com.elepay.security.pqc.HybridSignature.PublicKeys(ed25519.getPublic(), mldsa.getPublic()),
                ed25519.getPrivate(), mldsa.getPrivate());
    }

    // ---- keyed integrity (MAC) ---------------------------------------------------------------

    static byte[] macKey(String configured) {
        if (configured == null || configured.isBlank()) {
            throw new IllegalStateException("elepay.integrity.mac-key is required (base64 of at least 32 random bytes)");
        }
        byte[] key;
        try {
            key = Base64.getDecoder().decode(configured.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("elepay.integrity.mac-key must be base64", e);
        }
        if (key.length < 32) throw new IllegalStateException("elepay.integrity.mac-key must be at least 32 bytes");
        return key;
    }

    /** The id of the key new MACs use. */
    public String macKeyId() { return macKeyId; }

    /** HMAC-SHA-512 of {@code data} under the current key, as hex. */
    public String mac(String data) {
        return mac(macKeyId, data);
    }

    /** HMAC-SHA-512 under a specific key, for verifying older records. */
    public String mac(String keyId, String data) {
        byte[] key = macKeys.get(keyId);
        if (key == null) throw new IllegalStateException("Unknown integrity MAC key " + keyId);
        try {
            Mac m = Mac.getInstance("HmacSHA512");
            m.init(new SecretKeySpec(key, "HmacSHA512"));
            return HexFormat.of().formatHex(m.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Ids of every configured MAC key, the current one first. */
    public List<String> macKeyIds() {
        return List.copyOf(macKeys.keySet());
    }

    /**
     * A subkey of the MAC key with this id, derived with HKDF-SHA-256 (RFC 5869) under {@code info}, so other
     * components get their own keys without a new secret to configure and without the MAC key leaving this class.
     */
    public byte[] deriveKey(String keyId, String info, int length) {
        byte[] key = macKeys.get(keyId);
        if (key == null) throw new IllegalStateException("Unknown integrity MAC key " + keyId);
        if (info == null || info.isBlank()) throw new IllegalArgumentException("A derived key needs an info string");
        try {
            javax.crypto.KDF hkdf = javax.crypto.KDF.getInstance("HKDF-SHA256");
            return hkdf.deriveData(javax.crypto.spec.HKDFParameterSpec.ofExtract()
                    .addIKM(key)
                    .addSalt("elepay-integrity-subkey".getBytes(StandardCharsets.UTF_8))
                    .thenExpand(info.getBytes(StandardCharsets.UTF_8), length));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HKDF-SHA256 unavailable", e);
        }
    }

    /** Constant-time check of a stored MAC. False for an unknown key or invalid inputs. */
    public boolean verifyMac(String keyId, String data, String expected) {
        if (expected == null || data == null || keyId == null || !macKeys.containsKey(keyId)) return false;
        return MessageDigest.isEqual(mac(keyId, data).getBytes(StandardCharsets.UTF_8),
                expected.getBytes(StandardCharsets.UTF_8));
    }

    // ---- hybrid signatures -------------------------------------------------------------------

    public record HybridSignature(String keyId, String algorithm, String ed25519, String mldsa65) {}

    public record PublicKeys(String keyId, String algorithm, String ed25519, String mldsa65) {}

    public String signingKeyId() { return signingKeyId; }

    public PublicKeys publicKeys() {
        Base64.Encoder b64 = Base64.getEncoder();
        return new PublicKeys(signingKeyId, SIGNATURE_ALGORITHM, b64.encodeToString(ed25519.getPublic().getEncoded()),
                b64.encodeToString(mldsa.getPublic().getEncoded()));
    }

    public HybridSignature sign(byte[] data) {
        Base64.Encoder b64 = Base64.getEncoder();
        return new HybridSignature(signingKeyId, SIGNATURE_ALGORITHM,
                b64.encodeToString(signWith("Ed25519", ed25519.getPrivate(), data)),
                b64.encodeToString(signWith("ML-DSA", mldsa.getPrivate(), data)));
    }

    /**
     * Verifies both halves of a v1 signature against the given public keys. Both must hold, and the keys must be
     * exactly Ed25519 and ML-DSA-65.
     */
    public static boolean verify(PublicKeys keys, byte[] data, String ed25519Signature, String mldsaSignature) {
        if (keys == null || data == null || ed25519Signature == null || mldsaSignature == null
                || keys.ed25519() == null || keys.mldsa65() == null) {
            return false;
        }
        try {
            Base64.Decoder d = Base64.getDecoder();
            com.elepay.security.pqc.HybridSignature.PublicKeys pub = hybridPublicKeys(keys);
            return verifyWith("Ed25519", pub.ed25519(), data, d.decode(ed25519Signature))
                    && verifyWith("ML-DSA", pub.mldsa65(), data, d.decode(mldsaSignature));
        } catch (GeneralSecurityException | RuntimeException e) {
            return false;
        }
    }

    /** The suite policy new composite signatures follow. */
    public CryptoSuites suites() { return suites; }

    /**
     * A v2 composite signature (the configured {@code elepay.crypto.signature-suite}, by default
     * {@code HYBRID_MLDSA65_ED25519}) over {@code data} under {@code context}, in its self-describing text encoding.
     */
    public String signComposite(String context, byte[] data) {
        var pqc = com.elepay.security.pqc.HybridSignature.context(context);
        return com.elepay.security.pqc.HybridSignature.sign(suites.signatureSuite(), hybrid, pqc, data).encode();
    }

    /**
     * Verifies a v2 composite signature. The suite comes from the signature itself; a suite on
     * {@code elepay.crypto.denied-suites}, a key id other than these keys', or keys of the wrong parameter sets fail.
     */
    public static boolean verifyComposite(CryptoSuites policy, PublicKeys keys, String context, byte[] data,
                                          String encodedSignature) {
        try {
            return com.elepay.security.pqc.HybridSignature.verify(policy, hybridPublicKeys(keys), encodedSignature,
                    com.elepay.security.pqc.HybridSignature.context(context), data);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Parses recorded public keys, refusing anything but Ed25519 and ML-DSA-65. */
    public static com.elepay.security.pqc.HybridSignature.PublicKeys hybridPublicKeys(PublicKeys keys) {
        if (keys == null) throw new PqcKeys.InvalidKeyParameterException("No public keys");
        return com.elepay.security.pqc.HybridSignature.PublicKeys.parse(keys.ed25519(), keys.mldsa65());
    }

    /**
     * Full SHA-256 fingerprint of recorded public keys (Ed25519 then ML-DSA-65), the value operators pin in
     * {@code elepay.integrity.trusted-checkpoint-keys}. Its first 16 hex digits are the key id.
     */
    public static String fingerprint(PublicKeys keys) {
        return hybridPublicKeys(keys).fingerprint();
    }

    /** Records the current public keys so signatures stay verifiable after the keys rotate. */
    public void register(JdbcClient db) {
        PublicKeys k = publicKeys();
        db.sql("""
                INSERT INTO integrity_key (key_id, algorithm, ed25519_public, mldsa65_public)
                VALUES (:id, :alg, :ed, :ml) ON CONFLICT (key_id) DO NOTHING""")
                .param("id", k.keyId()).param("alg", k.algorithm()).param("ed", k.ed25519()).param("ml", k.mldsa65())
                .update();
    }

    private static byte[] signWith(String algorithm, PrivateKey key, byte[] data) {
        try {
            Signature s = Signature.getInstance(algorithm, BC);
            s.initSign(key);
            s.update(data);
            return s.sign();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(algorithm + " signing failed", e);
        }
    }

    private static boolean verifyWith(String algorithm, PublicKey key, byte[] data, byte[] signature)
            throws GeneralSecurityException {
        Signature s = Signature.getInstance(algorithm, BC);
        s.initVerify(key);
        s.update(data);
        return s.verify(signature);
    }

    // ---- key handling ------------------------------------------------------------------------

    /** Generates a key pair, printed as base64 PKCS#8 by {@link #main} for operators. */
    static KeyPair generate(String algorithm, java.security.spec.AlgorithmParameterSpec spec) {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance(algorithm, BC);
            if (spec != null) g.initialize(spec);
            return g.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Loads a base64 PKCS#8 private key, refusing any other parameter set (e.g. ML-DSA-44/87 or Ed448). */
    static KeyPair load(PqcKeys.Component component, String base64Pkcs8) {
        try {
            PrivateKey priv = PqcKeys.privateKey(component, base64Pkcs8);
            return new KeyPair(PqcKeys.derivePublic(component, priv), priv);
        } catch (RuntimeException e) {
            throw new IllegalStateException("Invalid " + component + " private key (expected base64 PKCS#8): "
                    + e.getMessage(), e);
        }
    }

    static String keyId(byte[] material) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(material), 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    /** Prints fresh production keys: {@code java -cp app.jar ... com.elepay.common.IntegrityKeys}. */
    public static void main(String[] args) {
        Base64.Encoder b64 = Base64.getEncoder();
        byte[] mac = new byte[64];
        new SecureRandom().nextBytes(mac);
        System.out.println("ELEPAY_INTEGRITY_MAC_KEY=" + b64.encodeToString(mac));
        com.elepay.security.pqc.HybridSignature.KeyPair kp = com.elepay.security.pqc.HybridSignature.KeyPair.generate();
        System.out.println("ELEPAY_INTEGRITY_ED25519_KEY=" + b64.encodeToString(kp.ed25519().getEncoded()));
        System.out.println("ELEPAY_INTEGRITY_MLDSA65_KEY=" + b64.encodeToString(kp.mldsa65().getEncoded()));
        // Public: pin this so checkpoint verification does not trust keys stored in the database.
        System.out.println("ELEPAY_INTEGRITY_TRUSTED_CHECKPOINT_KEYS=" + kp.publicKeys().fingerprint());
    }
}
