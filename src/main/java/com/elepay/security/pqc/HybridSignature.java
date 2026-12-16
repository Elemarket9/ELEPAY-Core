package com.elepay.security.pqc;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.Arrays;
import java.util.Base64;
import org.bouncycastle.jcajce.spec.ContextParameterSpec;

/**
 * Composite ML-DSA-65 + Ed25519 signatures following the IETF LAMPS composite signatures draft
 * (draft-ietf-lamps-pq-composite-sigs, {@code id-MLDSA65-Ed25519-SHA512}).
 *
 * <ol>
 *   <li>Message representative: {@code M' = Prefix || Label || len(ctx) || ctx || SHA-512(M)}. The fixed prefix and
 *       the algorithm label give domain separation, the optional context string (at most 255 bytes) binds the use,
 *       and pre-hashing keeps the representative small whatever the message size.</li>
 *   <li>{@code mldsaSig = ML-DSA-65.Sign(sk, M', ctx = Label)} and {@code edSig = Ed25519.Sign(sk, M')}.</li>
 *   <li>The composite signature is {@code mldsaSig || edSig} (3309 + 64 bytes).</li>
 *   <li>Verification requires <em>both</em> component signatures to verify; there is no "either" mode.</li>
 * </ol>
 *
 * <p>The primitives are BouncyCastle's ML-DSA (FIPS 204, with context strings) and Ed25519 (RFC 8032). Stored
 * signatures are self-describing ({@link Signed}): format version, suite id and key id travel with the signature, so
 * {@link #verify} takes the suite from the data and only asks {@link CryptoSuites} whether that suite is retired.
 */
public final class HybridSignature {
    /** Version of the {@link Signed} text encoding. */
    public static final int FORMAT_VERSION = 1;
    private static final String ENCODING_TAG = "elepay-sig";
    private static final int MAX_CONTEXT = 255;

    private HybridSignature() {}

    /** The verification half of a signing identity: Ed25519 and ML-DSA-65 public keys of checked parameter sets. */
    public record PublicKeys(PublicKey ed25519, PublicKey mldsa65) {
        public PublicKeys {
            PqcKeys.requireParameterSet(PqcKeys.Component.ED25519, ed25519);
            PqcKeys.requireParameterSet(PqcKeys.Component.MLDSA65, mldsa65);
        }

        /** Parses base64 X.509 encodings, checking each parameter set. */
        public static PublicKeys parse(String ed25519X509, String mldsa65X509) {
            return new PublicKeys(PqcKeys.publicKey(PqcKeys.Component.ED25519, ed25519X509),
                    PqcKeys.publicKey(PqcKeys.Component.MLDSA65, mldsa65X509));
        }

        /** Short id over both public keys (Ed25519 first), the same id the v1 integrity keys use. */
        public String keyId() {
            return PqcKeys.keyId(ed25519.getEncoded(), mldsa65.getEncoded());
        }

        /** Full SHA-256 fingerprint over both public keys (Ed25519 first): the value to pin. */
        public String fingerprint() {
            return PqcKeys.fingerprint(ed25519.getEncoded(), mldsa65.getEncoded());
        }
    }

    /** A signing identity: both private keys and their public halves. */
    public record KeyPair(PublicKeys publicKeys, PrivateKey ed25519, PrivateKey mldsa65) {
        public KeyPair {
            if (publicKeys == null) throw new IllegalArgumentException("No public keys");
            PqcKeys.requireParameterSet(PqcKeys.Component.ED25519, ed25519);
            PqcKeys.requireParameterSet(PqcKeys.Component.MLDSA65, mldsa65);
        }

        /** From the two private keys, deriving and checking their public halves. */
        public static KeyPair of(PrivateKey ed25519, PrivateKey mldsa65) {
            return new KeyPair(new PublicKeys(PqcKeys.derivePublic(PqcKeys.Component.ED25519, ed25519),
                    PqcKeys.derivePublic(PqcKeys.Component.MLDSA65, mldsa65)), ed25519, mldsa65);
        }

        /** Parses base64 PKCS#8 private keys, checking each parameter set. */
        public static KeyPair parse(String ed25519Pkcs8, String mldsa65Pkcs8) {
            return of(PqcKeys.privateKey(PqcKeys.Component.ED25519, ed25519Pkcs8),
                    PqcKeys.privateKey(PqcKeys.Component.MLDSA65, mldsa65Pkcs8));
        }

        public static KeyPair generate() {
            java.security.KeyPair ed = PqcKeys.generate(PqcKeys.Component.ED25519);
            java.security.KeyPair ml = PqcKeys.generate(PqcKeys.Component.MLDSA65);
            return new KeyPair(new PublicKeys(ed.getPublic(), ml.getPublic()), ed.getPrivate(), ml.getPrivate());
        }

        public String keyId() { return publicKeys.keyId(); }
    }

    /**
     * A self-describing signature: {@code elepay-sig:<format>:<suite id>:<key id>:<base64 signature>}.
     */
    public record Signed(int version, SignatureSuite suite, String keyId, byte[] signature) {
        public Signed {
            if (suite == null || keyId == null || signature == null) throw new IllegalArgumentException("Incomplete signature");
            if (!keyId.matches("[0-9a-f]{16}")) throw new IllegalArgumentException("Malformed key id");
            signature = signature.clone();
        }

        @Override
        public byte[] signature() { return signature.clone(); }

        public String encode() {
            return ENCODING_TAG + ":" + version + ":" + suite.id() + ":" + keyId + ":"
                    + Base64.getEncoder().encodeToString(signature);
        }

        /** Parses {@link #encode()}'s output; throws {@link IllegalArgumentException} if malformed. */
        public static Signed decode(String encoded) {
            if (encoded == null) throw new IllegalArgumentException("No signature");
            String[] parts = encoded.split(":", -1);
            if (parts.length != 5 || !ENCODING_TAG.equals(parts[0])) {
                throw new IllegalArgumentException("Not an ELEPAY signature");
            }
            int version;
            try {
                version = Integer.parseInt(parts[1]);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Malformed signature version", e);
            }
            if (version != FORMAT_VERSION) throw new IllegalArgumentException("Unsupported signature format " + version);
            return new Signed(version, SignatureSuite.fromId(parts[2]), parts[3], Base64.getDecoder().decode(parts[4]));
        }
    }

    /** Signs with the given suite and returns a self-describing signature. */
    public static Signed sign(SignatureSuite suite, KeyPair keys, byte[] context, byte[] message) {
        return new Signed(FORMAT_VERSION, suite, keys.keyId(),
                signRaw(suite, keys.ed25519(), keys.mldsa65(), context, message));
    }

    /**
     * Verifies a self-describing signature. False if its suite is denied or unknown, its key id is not these keys',
     * or any component signature fails.
     */
    public static boolean verify(CryptoSuites policy, PublicKeys keys, Signed signed, byte[] context, byte[] message) {
        if (policy == null || keys == null || signed == null || message == null) return false;
        if (signed.version() != FORMAT_VERSION || !policy.allowed(signed.suite().id())) return false;
        if (!keys.keyId().equals(signed.keyId())) return false;
        return verifyRaw(signed.suite(), keys, context, message, signed.signature());
    }

    /** As {@link #verify(CryptoSuites, PublicKeys, Signed, byte[], byte[])} for the text encoding. */
    public static boolean verify(CryptoSuites policy, PublicKeys keys, String encoded, byte[] context, byte[] message) {
        try {
            return verify(policy, keys, Signed.decode(encoded), context, message);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** The raw suite signature: {@code mldsaSig || edSig} for the hybrid suite. */
    public static byte[] signRaw(SignatureSuite suite, PrivateKey ed25519, PrivateKey mldsa65, byte[] context,
                                 byte[] message) {
        byte[] representative = messageRepresentative(suite, context, message);
        ByteArrayOutputStream out = new ByteArrayOutputStream(suite.signatureLength());
        try {
            if (suite.usesMlDsa()) {
                PqcKeys.requireParameterSet(PqcKeys.Component.MLDSA65, mldsa65);
                Signature s = Signature.getInstance("ML-DSA-65", PqcKeys.BC);
                s.initSign(mldsa65, new SecureRandom());
                s.setParameter(new ContextParameterSpec(suite.label()));
                s.update(representative);
                out.writeBytes(s.sign());
            }
            if (suite.usesEd25519()) {
                PqcKeys.requireParameterSet(PqcKeys.Component.ED25519, ed25519);
                Signature s = Signature.getInstance("Ed25519", PqcKeys.BC);
                s.initSign(ed25519);
                s.update(representative);
                out.writeBytes(s.sign());
            }
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(suite + " signing failed", e);
        }
        byte[] signature = out.toByteArray();
        if (signature.length != suite.signatureLength()) {
            throw new IllegalStateException(suite + " produced a signature of unexpected length " + signature.length);
        }
        return signature;
    }

    /** Verifies a raw suite signature. Every component the suite uses must verify. */
    public static boolean verifyRaw(SignatureSuite suite, PublicKeys keys, byte[] context, byte[] message,
                                    byte[] signature) {
        if (suite == null || keys == null || message == null || signature == null
                || signature.length != suite.signatureLength()) {
            return false;
        }
        try {
            byte[] representative = messageRepresentative(suite, context, message);
            int offset = 0;
            boolean ok = true;
            if (suite.usesMlDsa()) {
                Signature s = Signature.getInstance("ML-DSA-65", PqcKeys.BC);
                s.initVerify(keys.mldsa65());
                s.setParameter(new ContextParameterSpec(suite.label()));
                s.update(representative);
                ok &= s.verify(Arrays.copyOfRange(signature, 0, SignatureSuite.MLDSA65_SIGNATURE_LENGTH));
                offset = SignatureSuite.MLDSA65_SIGNATURE_LENGTH;
            }
            if (suite.usesEd25519()) {
                Signature s = Signature.getInstance("Ed25519", PqcKeys.BC);
                s.initVerify(keys.ed25519());
                s.update(representative);
                ok &= s.verify(Arrays.copyOfRange(signature, offset, offset + SignatureSuite.ED25519_SIGNATURE_LENGTH));
            }
            return ok;
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    /** {@code Prefix || Label || len(ctx) || ctx || SHA-512(message)}. */
    public static byte[] messageRepresentative(SignatureSuite suite, byte[] context, byte[] message) {
        byte[] ctx = context == null ? new byte[0] : context;
        if (ctx.length > MAX_CONTEXT) throw new IllegalArgumentException("Context string longer than 255 bytes");
        ByteArrayOutputStream m = new ByteArrayOutputStream();
        m.writeBytes(suite.prefix());
        m.writeBytes(suite.label());
        m.write(ctx.length);
        m.writeBytes(ctx);
        try {
            m.writeBytes(MessageDigest.getInstance("SHA-512").digest(message));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        return m.toByteArray();
    }

    /** UTF-8 bytes of a context string. */
    public static byte[] context(String context) {
        return context == null ? new byte[0] : context.getBytes(StandardCharsets.UTF_8);
    }
}
