package com.elepay.security.pqc;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.KDF;
import javax.crypto.KEM;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.HKDFParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Sealed envelopes for data that must stay secret for years (key-encryption keys, exported audit checkpoints,
 * backups): hybrid X25519 + ML-KEM-768 key encapsulation, a KDF that binds both shared secrets to both ciphertexts
 * and both public keys, then AES-256-GCM.
 *
 * <p>Construction ({@code HYBRID_X25519_MLKEM768}):
 * <ol>
 *   <li>{@code (ss_x, ct_x) = DHKEM(X25519, HKDF-SHA256).Encaps(pk_x)} (RFC 9180, JDK {@code KEM "DHKEM"});
 *       {@code (ss_m, ct_m) = ML-KEM-768.Encaps(pk_m)} (FIPS 203, JDK {@code KEM "ML-KEM"}).</li>
 *   <li>{@code k = HKDF-SHA384(salt = "ELEPAY-HYBRID-KEM-v1",
 *       IKM = lp(ss_m) || lp(ss_x) || lp(ct_x) || lp(pk_x) || lp(ct_m) || lp(pk_m), info = header, L = 32)},
 *       where {@code lp} is a 2-byte length prefix. Binding the X25519 ciphertext and public key follows X-Wing's
 *       analysis; the ML-KEM ciphertext and key are bound as well, so altering any part changes the key.</li>
 *   <li>{@code AES-256-GCM(k, random 96-bit nonce, AAD = header || caller AAD)}.</li>
 * </ol>
 * The header ({@code magic, format version, suite id, recipient key id}) is authenticated, so the suite and key id
 * cannot be swapped. The single-algorithm suites use the same layout with one component.
 *
 * <p>Envelope: {@code header || lp(ct_x) || lp(ct_m) || nonce(12) || ciphertext||tag(16)}, with
 * {@code header = "EPQS" || version(1) || len(1) suite || len(1) key id}.
 */
public final class HybridKem {
    public static final int FORMAT_VERSION = 1;
    private static final byte[] MAGIC = "EPQS".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] KDF_LABEL = "ELEPAY-HYBRID-KEM-v1".getBytes(StandardCharsets.US_ASCII);
    private static final int NONCE_LENGTH = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private HybridKem() {}

    /** A recipient's public keys. A component the suite does not use may be null. */
    public record PublicKeys(PublicKey x25519, PublicKey mlkem768) {
        public PublicKeys {
            if (x25519 == null && mlkem768 == null) throw new IllegalArgumentException("No KEM public key");
            if (x25519 != null) PqcKeys.requireParameterSet(PqcKeys.Component.X25519, x25519);
            if (mlkem768 != null) PqcKeys.requireParameterSet(PqcKeys.Component.MLKEM768, mlkem768);
        }

        /** Parses base64 X.509 encodings; a blank value leaves that component out. */
        public static PublicKeys parse(String x25519X509, String mlkem768X509) {
            return new PublicKeys(
                    blank(x25519X509) ? null : PqcKeys.publicKey(PqcKeys.Component.X25519, x25519X509),
                    blank(mlkem768X509) ? null : PqcKeys.publicKey(PqcKeys.Component.MLKEM768, mlkem768X509));
        }

        /** Short id over the present public keys (X25519 first). */
        public String keyId() {
            return PqcKeys.keyId(encoded(x25519), encoded(mlkem768));
        }

        public String fingerprint() {
            return PqcKeys.fingerprint(encoded(x25519), encoded(mlkem768));
        }

        boolean supports(KemSuite suite) {
            return (!suite.usesX25519() || x25519 != null) && (!suite.usesMlKem() || mlkem768 != null);
        }
    }

    /** A recipient key pair. JDK X25519 and ML-KEM private keys do not carry their public half, so both are given. */
    public record KeyPair(PublicKeys publicKeys, PrivateKey x25519, PrivateKey mlkem768) {
        public KeyPair {
            if (publicKeys == null) throw new IllegalArgumentException("No public keys");
            if ((x25519 == null) != (publicKeys.x25519() == null) || (mlkem768 == null) != (publicKeys.mlkem768() == null)) {
                throw new IllegalArgumentException("Every KEM private key needs its public key and vice versa");
            }
            if (x25519 != null) PqcKeys.requireParameterSet(PqcKeys.Component.X25519, x25519);
            if (mlkem768 != null) PqcKeys.requireParameterSet(PqcKeys.Component.MLKEM768, mlkem768);
        }

        /** A fresh X25519 + ML-KEM-768 key pair. */
        public static KeyPair generate() {
            java.security.KeyPair x = PqcKeys.generate(PqcKeys.Component.X25519);
            java.security.KeyPair m = PqcKeys.generate(PqcKeys.Component.MLKEM768);
            return new KeyPair(new PublicKeys(x.getPublic(), m.getPublic()), x.getPrivate(), m.getPrivate());
        }

        /**
         * Parses base64 PKCS#8 private and X.509 public keys and checks that each pair belongs together by sealing and
         * opening a test message, so a mismatched configuration fails at startup and not when data is needed.
         */
        public static KeyPair parse(String x25519Pkcs8, String x25519X509, String mlkem768Pkcs8, String mlkem768X509) {
            KeyPair kp = new KeyPair(PublicKeys.parse(x25519X509, mlkem768X509),
                    blank(x25519Pkcs8) ? null : PqcKeys.privateKey(PqcKeys.Component.X25519, x25519Pkcs8),
                    blank(mlkem768Pkcs8) ? null : PqcKeys.privateKey(PqcKeys.Component.MLKEM768, mlkem768Pkcs8));
            kp.checkPairwiseConsistency();
            return kp;
        }

        public String keyId() { return publicKeys.keyId(); }

        void checkPairwiseConsistency() {
            byte[] probe = "pairwise-consistency".getBytes(StandardCharsets.US_ASCII);
            for (KemSuite s : KemSuite.values()) {
                if (!publicKeys.supports(s) || (s != KemSuite.MLKEM768 && s != KemSuite.X25519)) continue;
                try {
                    byte[] opened = open(CryptoSuites.defaults(), this, seal(s, publicKeys, probe, null), null);
                    if (!Arrays.equals(probe, opened)) throw new IllegalStateException("mismatch");
                } catch (GeneralSecurityException | RuntimeException e) {
                    throw new PqcKeys.InvalidKeyParameterException("The " + s + " private and public keys do not match", e);
                }
            }
        }
    }

    /** Seals {@code plaintext} to the recipient with the given suite. {@code aad} (optional) is authenticated too. */
    public static byte[] seal(KemSuite suite, PublicKeys recipient, byte[] plaintext, byte[] aad) {
        if (!recipient.supports(suite)) throw new IllegalArgumentException("The recipient has no key for " + suite);
        try {
            byte[] header = header(suite, recipient.keyId());
            byte[] ssX = new byte[0], ctX = new byte[0], ssM = new byte[0], ctM = new byte[0];
            if (suite.usesX25519()) {
                KEM.Encapsulated e = KEM.getInstance("DHKEM").newEncapsulator(recipient.x25519()).encapsulate();
                ssX = secret(e.key());
                ctX = e.encapsulation();
            }
            if (suite.usesMlKem()) {
                KEM.Encapsulated e = KEM.getInstance("ML-KEM").newEncapsulator(recipient.mlkem768()).encapsulate();
                ssM = secret(e.key());
                ctM = e.encapsulation();
            }
            byte[] key = combine(header, ssM, ssX, ctX, encoded(recipient.x25519()), ctM, encoded(recipient.mlkem768()));
            byte[] nonce = new byte[NONCE_LENGTH];
            RANDOM.nextBytes(nonce);
            byte[] sealed = aesGcm(Cipher.ENCRYPT_MODE, key, nonce, aad(header, aad), plaintext);
            Arrays.fill(key, (byte) 0);
            Arrays.fill(ssX, (byte) 0);
            Arrays.fill(ssM, (byte) 0);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.writeBytes(header);
            writeLengthPrefixed(out, ctX);
            writeLengthPrefixed(out, ctM);
            out.writeBytes(nonce);
            out.writeBytes(sealed);
            return out.toByteArray();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(suite + " sealing failed", e);
        }
    }

    /**
     * Opens an envelope with the recipient's key pair. The suite comes from the envelope's header; a denied suite, a
     * different recipient key id, or any altered byte fails with {@link GeneralSecurityException}.
     */
    public static byte[] open(CryptoSuites policy, KeyPair recipient, byte[] envelope, byte[] aad)
            throws GeneralSecurityException {
        Parsed p = parse(envelope);
        if (!policy.allowed(p.suite().id())) throw new GeneralSecurityException("KEM suite " + p.suite() + " is denied");
        if (!recipient.keyId().equals(p.keyId())) throw new GeneralSecurityException("Sealed to another key");
        if (!recipient.publicKeys().supports(p.suite())) throw new GeneralSecurityException("No key for " + p.suite());
        byte[] ssX = new byte[0], ssM = new byte[0];
        try {
            if (p.suite().usesX25519()) {
                ssX = secret(KEM.getInstance("DHKEM").newDecapsulator(recipient.x25519()).decapsulate(p.ctX()));
            } else if (p.ctX().length != 0) {
                throw new GeneralSecurityException("Unexpected X25519 ciphertext");
            }
            if (p.suite().usesMlKem()) {
                ssM = secret(KEM.getInstance("ML-KEM").newDecapsulator(recipient.mlkem768()).decapsulate(p.ctM()));
            } else if (p.ctM().length != 0) {
                throw new GeneralSecurityException("Unexpected ML-KEM ciphertext");
            }
        } catch (javax.crypto.DecapsulateException | IllegalArgumentException e) {
            throw new GeneralSecurityException("Malformed key encapsulation", e);
        }
        byte[] key = combine(p.header(), ssM, ssX, p.ctX(), encoded(recipient.publicKeys().x25519()), p.ctM(),
                encoded(recipient.publicKeys().mlkem768()));
        try {
            return aesGcm(Cipher.DECRYPT_MODE, key, p.nonce(), aad(p.header(), aad), p.ciphertext());
        } finally {
            Arrays.fill(key, (byte) 0);
            Arrays.fill(ssX, (byte) 0);
            Arrays.fill(ssM, (byte) 0);
        }
    }

    /** The suite id written in an envelope's header, without opening it. */
    public static KemSuite suiteOf(byte[] envelope) throws GeneralSecurityException {
        return parse(envelope).suite();
    }

    public static String toBase64(byte[] envelope) { return Base64.getEncoder().encodeToString(envelope); }

    public static byte[] fromBase64(String envelope) { return Base64.getDecoder().decode(envelope); }

    // ---- internals ---------------------------------------------------------------------------------

    private record Parsed(byte[] header, KemSuite suite, String keyId, byte[] ctX, byte[] ctM, byte[] nonce,
                          byte[] ciphertext) {}

    private static Parsed parse(byte[] envelope) throws GeneralSecurityException {
        if (envelope == null) throw new GeneralSecurityException("No envelope");
        try {
            ByteBuffer b = ByteBuffer.wrap(envelope);
            byte[] magic = new byte[MAGIC.length];
            b.get(magic);
            if (!Arrays.equals(MAGIC, magic)) throw new GeneralSecurityException("Not a sealed envelope");
            int version = b.get() & 0xff;
            if (version != FORMAT_VERSION) throw new GeneralSecurityException("Unsupported envelope format " + version);
            String suiteId = ascii(b, b.get() & 0xff);
            String keyId = ascii(b, b.get() & 0xff);
            byte[] header = Arrays.copyOf(envelope, b.position());
            KemSuite suite;
            try {
                suite = KemSuite.fromId(suiteId);
            } catch (IllegalArgumentException e) {
                throw new GeneralSecurityException("Unknown KEM suite " + suiteId, e);
            }
            byte[] ctX = readLengthPrefixed(b);
            byte[] ctM = readLengthPrefixed(b);
            byte[] nonce = new byte[NONCE_LENGTH];
            b.get(nonce);
            if (b.remaining() < TAG_BITS / 8) throw new GeneralSecurityException("Truncated envelope");
            byte[] ciphertext = new byte[b.remaining()];
            b.get(ciphertext);
            return new Parsed(header, suite, keyId, ctX, ctM, nonce, ciphertext);
        } catch (java.nio.BufferUnderflowException | IllegalArgumentException e) {
            throw new GeneralSecurityException("Truncated or malformed envelope", e);
        }
    }

    private static byte[] header(KemSuite suite, String keyId) {
        ByteArrayOutputStream h = new ByteArrayOutputStream();
        h.writeBytes(MAGIC);
        h.write(FORMAT_VERSION);
        byte[] s = suite.id().getBytes(StandardCharsets.US_ASCII);
        byte[] k = keyId.getBytes(StandardCharsets.US_ASCII);
        h.write(s.length);
        h.writeBytes(s);
        h.write(k.length);
        h.writeBytes(k);
        return h.toByteArray();
    }

    private static byte[] combine(byte[] header, byte[] ssM, byte[] ssX, byte[] ctX, byte[] pkX, byte[] ctM, byte[] pkM)
            throws GeneralSecurityException {
        ByteArrayOutputStream ikm = new ByteArrayOutputStream();
        for (byte[] part : new byte[][] {ssM, ssX, ctX, pkX, ctM, pkM}) writeLengthPrefixed(ikm, part);
        byte[] material = ikm.toByteArray();
        try {
            return KDF.getInstance("HKDF-SHA384").deriveData(HKDFParameterSpec.ofExtract()
                    .addIKM(material).addSalt(KDF_LABEL).thenExpand(header, 32));
        } finally {
            Arrays.fill(material, (byte) 0);
        }
    }

    private static byte[] aesGcm(int mode, byte[] key, byte[] nonce, byte[] aad, byte[] input)
            throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
        c.updateAAD(aad);
        return c.doFinal(input);
    }

    private static byte[] aad(byte[] header, byte[] callerAad) {
        if (callerAad == null || callerAad.length == 0) return header;
        ByteArrayOutputStream a = new ByteArrayOutputStream();
        a.writeBytes(header);
        a.writeBytes(callerAad);
        return a.toByteArray();
    }

    private static byte[] secret(SecretKey key) throws GeneralSecurityException {
        byte[] s = key.getEncoded();
        if (s == null || s.length == 0) throw new GeneralSecurityException("The KEM shared secret is not extractable");
        return s;
    }

    private static void writeLengthPrefixed(ByteArrayOutputStream out, byte[] data) {
        if (data.length > 0xffff) throw new IllegalArgumentException("Component too long");
        out.write(data.length >>> 8);
        out.write(data.length & 0xff);
        out.writeBytes(data);
    }

    private static byte[] readLengthPrefixed(ByteBuffer b) {
        int len = b.getShort() & 0xffff;
        byte[] out = new byte[len];
        b.get(out);
        return out;
    }

    private static String ascii(ByteBuffer b, int len) {
        byte[] out = new byte[len];
        b.get(out);
        return new String(out, StandardCharsets.US_ASCII);
    }

    private static byte[] encoded(Key key) {
        return key == null ? new byte[0] : key.getEncoded();
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
