package com.elepay.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Security;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.jcajce.spec.MLDSAParameterSpec;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class JwksPostQuantumTest {

    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

    @BeforeAll
    static void bc() {
        if (Security.getProvider("BC") == null) Security.addProvider(new BouncyCastleProvider());
    }

    private static KeyPair mldsa65() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("ML-DSA", "BC");
        g.initialize(MLDSAParameterSpec.ml_dsa_65);
        return g.generateKeyPair();
    }

    private static String rawMlDsaPub(KeyPair kp) {
        return B64.encodeToString(SubjectPublicKeyInfo.getInstance(kp.getPublic().getEncoded())
                .getPublicKeyData().getBytes());
    }

    private static String jwt(String alg, String kid, String sigAlg, String provider, KeyPair kp) throws Exception {
        long exp = Instant.now().plusSeconds(300).getEpochSecond();
        String h = B64.encodeToString(("{\"alg\":\"" + alg + "\",\"kid\":\"" + kid + "\"}").getBytes(StandardCharsets.UTF_8));
        String p = B64.encodeToString(("{\"iss\":\"https://id\",\"aud\":\"api\",\"exp\":" + exp + "}").getBytes(StandardCharsets.UTF_8));
        Signature s = provider == null ? Signature.getInstance(sigAlg) : Signature.getInstance(sigAlg, provider);
        s.initSign(kp.getPrivate());
        s.update((h + "." + p).getBytes(StandardCharsets.US_ASCII));
        return h + "." + p + "." + B64.encodeToString(s.sign());
    }

    @Test
    void verifiesMlDsa65TokenFromAkpJwks() throws Exception {
        KeyPair kp = mldsa65();
        JwksService jwks = new JwksService(new ObjectMapper());
        jwks.parseAndCacheJwks("{\"keys\":[{\"kty\":\"AKP\",\"alg\":\"ML-DSA-65\",\"kid\":\"pq1\",\"pub\":\""
                + rawMlDsaPub(kp) + "\"}]}");
        assertThat(jwks.getKey("pq1")).get().extracting(JwksService.JwkKey::kty).isEqualTo("AKP");

        String token = jwt("ML-DSA-65", "pq1", "ML-DSA", "BC", kp);
        assertThat(jwks.verifyJwtSignature(token, "https://id", "api")).isTrue();

        // tampered payload fails
        String[] parts = token.split("\\.");
        String tampered = parts[0] + "." + B64.encodeToString("{\"iss\":\"https://id\",\"aud\":\"api\",\"exp\":9999999999}"
                .getBytes(StandardCharsets.UTF_8)) + "." + parts[2];
        assertThat(jwks.verifyJwtSignature(tampered, "https://id", "api")).isFalse();
    }

    @Test
    void verifiesEs256TokenFromEcJwks() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp = g.generateKeyPair();
        ECPublicKey pub = (ECPublicKey) kp.getPublic();
        JwksService jwks = new JwksService(new ObjectMapper());
        jwks.parseAndCacheJwks("{\"keys\":[{\"kty\":\"EC\",\"crv\":\"P-256\",\"alg\":\"ES256\",\"kid\":\"ec1\",\"x\":\""
                + B64.encodeToString(fixed32(pub.getW().getAffineX().toByteArray())) + "\",\"y\":\""
                + B64.encodeToString(fixed32(pub.getW().getAffineY().toByteArray())) + "\"}]}");
        assertThat(jwks.verifyJwtSignature(jwt("ES256", "ec1", "SHA256withECDSAinP1363Format", null, kp),
                "https://id", "api")).isTrue();
    }

    @Test
    void tokenAlgMustMatchKeyAlg() throws Exception {
        KeyPair kp = mldsa65();
        JwksService jwks = new JwksService(new ObjectMapper());
        jwks.registerKey("pq1", "ML-DSA-65", "sig", kp.getPublic(), true);
        // same key, header claims a different (weaker) parameter set
        assertThat(jwks.verifyJwtSignature(jwt("ML-DSA-44", "pq1", "ML-DSA", "BC", kp), "https://id", "api")).isFalse();
        // alg "none" is never accepted
        String none = jwt("ML-DSA-65", "pq1", "ML-DSA", "BC", kp).replaceFirst("^[^.]+",
                B64.encodeToString("{\"alg\":\"none\",\"kid\":\"pq1\"}".getBytes(StandardCharsets.UTF_8)));
        assertThat(jwks.verifyJwtSignature(none, "https://id", "api")).isFalse();
    }

    @Test
    void rolloverFromRsaToMlDsa() throws Exception {
        KeyPairGenerator rsa = KeyPairGenerator.getInstance("RSA");
        rsa.initialize(2048);
        KeyPair old = rsa.generateKeyPair();
        KeyPair pq = mldsa65();
        JwksService jwks = new JwksService(new ObjectMapper());
        jwks.registerKey("rsa1", "RS256", "sig", old.getPublic(), true);
        jwks.rolloverKey("rsa1", "pq1", "ML-DSA-65", pq.getPublic());

        assertThat(jwks.verifyJwtSignature(jwt("RS256", "rsa1", "SHA256withRSA", null, old), "https://id", "api")).isTrue();
        assertThat(jwks.verifyJwtSignature(jwt("ML-DSA-65", "pq1", "ML-DSA", "BC", pq), "https://id", "api")).isTrue();
        assertThat(jwks.getKey("rsa1")).get().extracting(JwksService.JwkKey::activeForSigning).isEqualTo(false);
    }

    @Test
    void inconsistentKtyIsIgnored() throws Exception {
        KeyPair kp = mldsa65();
        JwksService jwks = new JwksService(new ObjectMapper());
        jwks.parseAndCacheJwks("{\"keys\":[{\"kty\":\"RSA\",\"alg\":\"ML-DSA-65\",\"kid\":\"bad\",\"pub\":\""
                + rawMlDsaPub(kp) + "\"}]}");
        assertThat(jwks.getKey("bad")).isEmpty();
    }

    private static byte[] fixed32(byte[] b) {
        if (b.length == 32) return b;
        if (b.length > 32) return Arrays.copyOfRange(b, b.length - 32, b.length);
        byte[] out = new byte[32];
        System.arraycopy(b, 0, out, 32 - b.length, b.length);
        return out;
    }
}
