package com.elepay.security;

import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.bouncycastle.jce.ECNamedCurveTable;
import org.bouncycastle.jce.spec.ECNamedCurveParameterSpec;
import org.springframework.stereotype.Component;

/** ECDSA P-256 / SHA-256 ({@code ES256}, RFC 7518 section 3.4) signers for native sign-in tokens. */
@Component
public class Es256TokenSignerFactory implements TokenSignerFactory {

    public static final String ALGORITHM = "ES256";
    private static final BigInteger P256_ORDER = new BigInteger(
            "FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16);

    @Override
    public String algorithm() {
        return ALGORITHM;
    }

    @Override
    public TokenSigner fromPkcs8(String keyId, byte[] pkcs8Der) {
        try {
            PrivateKey key = KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(pkcs8Der));
            if (!(key instanceof ECPrivateKey ec) || !isP256(ec.getParams())) {
                throw new IllegalStateException("ES256 requires an EC P-256 (secp256r1) private key");
            }
            return new Es256Signer(keyId, ec, derivePublic(ec));
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("ES256 signing key is not a valid PKCS#8 EC private key", e);
        }
    }

    @Override
    public PublicKey publicKeyFromSpki(byte[] spkiDer) {
        try {
            PublicKey key = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(spkiDer));
            if (!(key instanceof ECPublicKey ec) || !isP256(ec.getParams())) {
                throw new IllegalStateException("ES256 requires an EC P-256 (secp256r1) public key");
            }
            return key;
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("ES256 verification key is not a valid X.509 EC public key", e);
        }
    }

    @Override
    public TokenSigner generateEphemeral(String keyIdPrefix) {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair kp = g.generateKeyPair();
            String kid = keyIdPrefix + "-" + NativeTokenKeyRing.deriveKeyId(ALGORITHM, kp.getPublic());
            return new Es256Signer(kid, (ECPrivateKey) kp.getPrivate(), (ECPublicKey) kp.getPublic());
        } catch (Exception e) {
            throw new IllegalStateException("Could not generate an ES256 key pair", e);
        }
    }

    static boolean isP256(ECParameterSpec params) {
        return params != null
                && params.getCurve().getField().getFieldSize() == 256
                && P256_ORDER.equals(params.getOrder());
    }

    /** Q = d * G on P-256; PKCS#8 need not carry the public point. */
    private static ECPublicKey derivePublic(ECPrivateKey priv) throws Exception {
        ECNamedCurveParameterSpec bc = ECNamedCurveTable.getParameterSpec("secp256r1");
        org.bouncycastle.math.ec.ECPoint q = bc.getG().multiply(priv.getS()).normalize();
        ECPoint w = new ECPoint(q.getAffineXCoord().toBigInteger(), q.getAffineYCoord().toBigInteger());
        return (ECPublicKey) KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(w, priv.getParams()));
    }

    /** Unsigned big-endian coordinate padded to 32 bytes, base64url without padding (RFC 7518 section 6.2.1). */
    static String coordinate(BigInteger v) {
        byte[] raw = v.toByteArray();
        byte[] out = new byte[32];
        if (raw.length > 32) {
            raw = Arrays.copyOfRange(raw, raw.length - 32, raw.length);
        }
        System.arraycopy(raw, 0, out, 32 - raw.length, raw.length);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(out);
    }

    static Map<String, Object> ecJwk(ECPublicKey key) {
        Map<String, Object> jwk = new LinkedHashMap<>();
        jwk.put("kty", "EC");
        jwk.put("crv", "P-256");
        jwk.put("x", coordinate(key.getW().getAffineX()));
        jwk.put("y", coordinate(key.getW().getAffineY()));
        return jwk;
    }

    private record Es256Signer(String keyId, ECPrivateKey privateKey, ECPublicKey publicKey) implements TokenSigner {
        Es256Signer {
            Objects.requireNonNull(keyId, "keyId");
        }

        @Override
        public String algorithm() {
            return ALGORITHM;
        }

        @Override
        public byte[] sign(byte[] signingInput) {
            try {
                // JWS carries the raw R||S form, not DER.
                Signature s = Signature.getInstance("SHA256withECDSAinP1363Format");
                s.initSign(privateKey);
                s.update(signingInput);
                return s.sign();
            } catch (Exception e) {
                throw new IllegalStateException("ES256 signing failed", e);
            }
        }

        @Override
        public Map<String, Object> publicJwk() {
            return ecJwk(publicKey);
        }

        @Override
        public String toString() {
            return "Es256Signer[kid=" + keyId + ", redacted]";
        }
    }
}
