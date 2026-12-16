package com.elepay.security.pqc;

import java.security.*;
import java.security.spec.NamedParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.jcajce.spec.MLDSAParameterSpec;
import org.bouncycastle.jce.provider.BouncyCastleProvider;

/**
 * Loading, generating and checking the component keys of the post-quantum suites.
 *
 * <p>Every key is checked against the exact parameter set its role expects, by the algorithm OID in its X.509 or
 * PKCS#8 encoding: an ML-DSA-44 or ML-DSA-87 key (or a HashML-DSA key) where ML-DSA-65 is expected, an Ed448 key
 * where Ed25519 is expected, or an ML-KEM-512/1024 key where ML-KEM-768 is expected is refused. The OID check works
 * whichever provider produced the key.
 */
public final class PqcKeys {
    static final Provider BC = bouncyCastle();

    private PqcKeys() {}

    /** One component key type, with the provider that implements it. */
    public enum Component {
        /** Ed25519 (RFC 8032), via BouncyCastle like the existing integrity keys. */
        ED25519("1.3.101.112", "Ed25519", true),
        /** ML-DSA-65 (FIPS 204), via BouncyCastle: the JDK's ML-DSA has no API for a context string. */
        MLDSA65("2.16.840.1.101.3.4.3.18", "ML-DSA", true),
        /** X25519 (RFC 7748), via the JDK (SunEC), as the JDK's DHKEM requires. */
        X25519("1.3.101.110", "X25519", false),
        /** ML-KEM-768 (FIPS 203), via the JDK (SunJCE, JEP 496). */
        MLKEM768("2.16.840.1.101.3.4.4.2", "ML-KEM", false);

        private final String oid;
        private final String jcaName;
        private final boolean bouncyCastle;

        Component(String oid, String jcaName, boolean bouncyCastle) {
            this.oid = oid;
            this.jcaName = jcaName;
            this.bouncyCastle = bouncyCastle;
        }

        public String oid() { return oid; }

        String jcaName() { return jcaName; }

        KeyFactory keyFactory() throws GeneralSecurityException {
            return bouncyCastle ? KeyFactory.getInstance(jcaName, BC) : KeyFactory.getInstance(jcaName);
        }
    }

    /** Generates a key pair of exactly this component's parameter set. */
    public static KeyPair generate(Component c) {
        try {
            return switch (c) {
                case ED25519 -> KeyPairGenerator.getInstance("Ed25519", BC).generateKeyPair();
                case MLDSA65 -> {
                    KeyPairGenerator g = KeyPairGenerator.getInstance("ML-DSA", BC);
                    g.initialize(MLDSAParameterSpec.ml_dsa_65, new SecureRandom());
                    yield g.generateKeyPair();
                }
                case X25519 -> KeyPairGenerator.getInstance("X25519").generateKeyPair();
                case MLKEM768 -> {
                    KeyPairGenerator g = KeyPairGenerator.getInstance("ML-KEM");
                    g.initialize(NamedParameterSpec.ML_KEM_768);
                    yield g.generateKeyPair();
                }
            };
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot generate a " + c + " key pair", e);
        }
    }

    /** Parses a base64 X.509 SubjectPublicKeyInfo and checks its parameter set. */
    public static PublicKey publicKey(Component c, String base64X509) {
        return publicKey(c, decode(base64X509, c + " public key"));
    }

    public static PublicKey publicKey(Component c, byte[] x509) {
        requireOid(c, publicKeyOid(x509), "public");
        try {
            return c.keyFactory().generatePublic(new X509EncodedKeySpec(x509));
        } catch (GeneralSecurityException e) {
            throw new InvalidKeyParameterException("Invalid " + c + " public key", e);
        }
    }

    /** Parses a base64 PKCS#8 PrivateKeyInfo and checks its parameter set. */
    public static PrivateKey privateKey(Component c, String base64Pkcs8) {
        return privateKey(c, decode(base64Pkcs8, c + " private key"));
    }

    public static PrivateKey privateKey(Component c, byte[] pkcs8) {
        requireOid(c, privateKeyOid(pkcs8), "private");
        try {
            return c.keyFactory().generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
        } catch (GeneralSecurityException e) {
            throw new InvalidKeyParameterException("Invalid " + c + " private key", e);
        }
    }

    /** Checks a loaded key (public or private) is of exactly this component's parameter set. */
    public static void requireParameterSet(Component c, Key key) {
        if (key == null) throw new InvalidKeyParameterException("No " + c + " key");
        byte[] encoded = key.getEncoded();
        if (encoded == null) throw new InvalidKeyParameterException("The " + c + " key has no standard encoding");
        String oid = key instanceof PublicKey ? publicKeyOid(encoded) : privateKeyOid(encoded);
        requireOid(c, oid, key instanceof PublicKey ? "public" : "private");
    }

    /**
     * The public half of an ML-DSA-65 or Ed25519 private key (BouncyCastle keys carry it). X25519 and ML-KEM keys
     * from the JDK do not, so those key pairs are configured with both halves and checked against each other.
     */
    public static PublicKey derivePublic(Component c, PrivateKey key) {
        requireParameterSet(c, key);
        PublicKey pub = switch (key) {
            case org.bouncycastle.jcajce.interfaces.MLDSAPrivateKey ml -> ml.getPublicKey();
            case org.bouncycastle.jcajce.interfaces.EdDSAPrivateKey ed -> ed.getPublicKey();
            default -> null;
        };
        if (pub == null) throw new InvalidKeyParameterException("Cannot derive the public half of a " + c + " key");
        requireParameterSet(c, pub);
        return pub;
    }

    /** First 8 bytes of SHA-256 over the concatenated encodings, as hex: the short key id stored with data. */
    public static String keyId(byte[]... encodings) {
        return HexFormat.of().formatHex(sha256(encodings), 0, 8);
    }

    /** Full SHA-256 over the concatenated encodings, as hex: the fingerprint to pin in configuration. */
    public static String fingerprint(byte[]... encodings) {
        return HexFormat.of().formatHex(sha256(encodings));
    }

    public static String base64(Key key) {
        return Base64.getEncoder().encodeToString(key.getEncoded());
    }

    private static byte[] sha256(byte[]... parts) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            for (byte[] p : parts) d.update(p);
            return d.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void requireOid(Component c, String actual, String kind) {
        if (!c.oid().equals(actual)) {
            throw new InvalidKeyParameterException("Expected a " + c + " " + kind + " key (OID " + c.oid()
                    + ") but got OID " + actual);
        }
    }

    private static String publicKeyOid(byte[] x509) {
        try {
            return SubjectPublicKeyInfo.getInstance(x509).getAlgorithm().getAlgorithm().getId();
        } catch (RuntimeException e) {
            throw new InvalidKeyParameterException("Not an X.509 SubjectPublicKeyInfo", e);
        }
    }

    private static String privateKeyOid(byte[] pkcs8) {
        try {
            return PrivateKeyInfo.getInstance(pkcs8).getPrivateKeyAlgorithm().getAlgorithm().getId();
        } catch (RuntimeException e) {
            throw new InvalidKeyParameterException("Not a PKCS#8 PrivateKeyInfo", e);
        }
    }

    private static byte[] decode(String base64, String what) {
        if (base64 == null || base64.isBlank()) throw new InvalidKeyParameterException("No " + what + " configured");
        try {
            return Base64.getDecoder().decode(base64.trim());
        } catch (IllegalArgumentException e) {
            throw new InvalidKeyParameterException("The " + what + " is not base64", e);
        }
    }

    private static Provider bouncyCastle() {
        Provider registered = Security.getProvider(BouncyCastleProvider.PROVIDER_NAME);
        return registered != null ? registered : new BouncyCastleProvider();
    }

    /** A key of the wrong algorithm or parameter set, or one that cannot be parsed. */
    public static final class InvalidKeyParameterException extends IllegalStateException {
        public InvalidKeyParameterException(String message) {
            super(message);
        }

        public InvalidKeyParameterException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
