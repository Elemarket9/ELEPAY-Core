package com.elepay.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.security.Es256TokenSignerFactory;
import com.elepay.security.NativeTokenKeyRing;
import com.elepay.security.TokenSignerFactory;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.util.Base64URL;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;

/** FIX 8: native sign-in tokens are ES256 with key ids, rotate by kid, and resist algorithm confusion. */
class NativeTokenSigningTest {

    static final String ISS = NativeJwtDecoderConfig.DEFAULT_NATIVE_ISSUER;
    static final String AUD = NativeJwtDecoderConfig.DEFAULT_NATIVE_AUDIENCE;
    static final String HS_SECRET = "legacy-shared-hs256-secret-at-least-32-bytes!";
    static final List<TokenSignerFactory> FACTORIES = List.of(new Es256TokenSignerFactory());

    static KeyPair p256() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        return g.generateKeyPair();
    }

    static String b64(byte[] der) {
        return Base64.getEncoder().encodeToString(der);
    }

    static NativeTokenKeyRing.Settings settings(String key, String previous, String hs256Until) {
        return new NativeTokenKeyRing.Settings("ES256", key, "", "", "", previous, "", "", hs256Until);
    }

    static JWTClaimsSet claims(String aud, Instant exp) {
        return new JWTClaimsSet.Builder().issuer(ISS).audience(aud).jwtID(UUID.randomUUID().toString())
                .subject("cashier@example.test").claim("uid", UUID.randomUUID().toString())
                .claim("roles", List.of("merchant")).issueTime(Date.from(Instant.now()))
                .expirationTime(Date.from(exp)).build();
    }

    static JWTClaimsSet claims() {
        return claims(AUD, Instant.now().plusSeconds(600));
    }

    static JwtDecoder decoder(NativeTokenKeyRing ring) {
        return decoder(ring, null);
    }

    static JwtDecoder decoder(NativeTokenKeyRing ring, JwtDecoder external) {
        JwtDecoder hs256 = NativeJwtDecoderConfig.buildHs256Decoder(null, HS_SECRET, ISS, AUD, null);
        return NativeJwtDecoderConfig.route(ring, NativeJwtDecoderConfig.buildNativeDecoder(ring, ISS, AUD, null),
                hs256, () -> ring.hs256Accepted(Instant.now()), external);
    }

    static String hs256(JWTClaimsSet claims, String kid, byte[] secret) throws Exception {
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).keyID(kid).build(), claims);
        jwt.sign(new MACSigner(secret));
        return jwt.serialize();
    }

    @Test
    void es256TokensAreIssuedWithAKidAndVerified() throws Exception {
        KeyPair kp = p256();
        var ring = new NativeTokenKeyRing(settings(b64(kp.getPrivate().getEncoded()), "", "off"), true, FACTORIES);
        assertThat(ring.ephemeral()).isFalse();

        String token = ring.mint(claims());
        JWSHeader header = SignedJWT.parse(token).getHeader();
        assertThat(header.getAlgorithm()).isEqualTo(JWSAlgorithm.ES256);
        assertThat(header.getKeyID()).isEqualTo(NativeTokenKeyRing.deriveKeyId("ES256", kp.getPublic())).startsWith("es256-");

        Jwt jwt = decoder(ring).decode(token);
        assertThat(jwt.getSubject()).isEqualTo("cashier@example.test");
        assertThat(NativeJwtDecoderConfig.isNativeToken(jwt)).isTrue();

        // An independent JOSE library verifies it with the published public key.
        assertThat(SignedJWT.parse(token).verify(new com.nimbusds.jose.crypto.ECDSAVerifier(
                (java.security.interfaces.ECPublicKey) kp.getPublic()))).isTrue();

        Map<String, Object> jwks = ring.publicJwks();
        @SuppressWarnings("unchecked")
        var keys = (List<Map<String, Object>>) jwks.get("keys");
        assertThat(keys).singleElement().satisfies(k -> {
            assertThat(k).containsEntry("kid", header.getKeyID()).containsEntry("alg", "ES256")
                    .containsEntry("kty", "EC").containsEntry("crv", "P-256").containsEntry("use", "sig")
                    .doesNotContainKey("d");
        });
    }

    @Test
    void rotationKeepsThePreviousKidVerifiableAndDropsItAfterwards(@TempDir Path dir) throws Exception {
        KeyPair oldKey = p256();
        KeyPair newKey = p256();
        var before = new NativeTokenKeyRing(settings(b64(oldKey.getPrivate().getEncoded()), "", "off"), true, FACTORIES);
        String oldToken = before.mint(claims());

        // Previous key given as an SPKI public-key PEM file; current key as a PKCS#8 PEM file.
        Path current = dir.resolve("current");
        Files.writeString(current, "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(newKey.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n");
        Path previous = dir.resolve("previous");
        Files.writeString(previous, "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(oldKey.getPublic().getEncoded()) + "\n-----END PUBLIC KEY-----\n");
        var during = new NativeTokenKeyRing(new NativeTokenKeyRing.Settings(
                "ES256", "", current.toString(), "", "", "", previous.toString(), "", "off"), true, FACTORIES);
        String newToken = during.mint(claims());

        assertThat(SignedJWT.parse(newToken).getHeader().getKeyID())
                .isNotEqualTo(SignedJWT.parse(oldToken).getHeader().getKeyID());
        assertThat(decoder(during).decode(oldToken).getSubject()).isEqualTo("cashier@example.test");
        assertThat(decoder(during).decode(newToken).getSubject()).isEqualTo("cashier@example.test");
        @SuppressWarnings("unchecked")
        var keys = (List<Map<String, Object>>) during.publicJwks().get("keys");
        assertThat(keys).hasSize(2);
        assertThat(keys.getFirst()).containsEntry("kid", during.currentSigner().keyId());

        var after = new NativeTokenKeyRing(settings(b64(newKey.getPrivate().getEncoded()), "", "off"), true, FACTORIES);
        assertThatThrownBy(() -> decoder(after).decode(oldToken)).isInstanceOf(JwtException.class);
        assertThat(decoder(after).decode(newToken)).isNotNull();
    }

    @Test
    void hs256IsRejectedWhenTheTransitionWindowIsOffAndAcceptedOnlyWhileOpen() throws Exception {
        String key = b64(p256().getPrivate().getEncoded());
        String legacy = hs256(claims(), null, HS_SECRET.getBytes(StandardCharsets.UTF_8));

        var closed = new NativeTokenKeyRing(settings(key, "", "off"), true, FACTORIES);
        assertThatThrownBy(() -> decoder(closed).decode(legacy))
                .isInstanceOf(JwtException.class).hasMessageContaining("HS256");

        var prodDefault = new NativeTokenKeyRing(settings(key, "", ""), true, FACTORIES);
        assertThat(prodDefault.hs256AcceptUntil()).isEmpty();
        assertThatThrownBy(() -> decoder(prodDefault).decode(legacy)).isInstanceOf(JwtException.class);

        var expired = new NativeTokenKeyRing(settings(key, "", Instant.now().minusSeconds(5).toString()), true, FACTORIES);
        assertThatThrownBy(() -> decoder(expired).decode(legacy)).isInstanceOf(JwtException.class);

        var open = new NativeTokenKeyRing(settings(key, "", Instant.now().plus(Duration.ofDays(1)).toString()), true, FACTORIES);
        Jwt accepted = decoder(open).decode(legacy);
        assertThat(NativeJwtDecoderConfig.isNativeToken(accepted)).isTrue();
        // Even while open, HS256 tokens still need the right secret and the native claims.
        assertThatThrownBy(() -> decoder(open).decode(hs256(claims(), null,
                "some-other-secret-that-is-long-enough-32b".getBytes(StandardCharsets.UTF_8))))
                .isInstanceOf(JwtException.class);
        assertThatThrownBy(() -> decoder(open).decode(hs256(claims("other-api", Instant.now().plusSeconds(60)), null,
                HS_SECRET.getBytes(StandardCharsets.UTF_8)))).isInstanceOf(JwtException.class);

        // Development keeps the legacy window open by default.
        var dev = new NativeTokenKeyRing(settings("", "", ""), false, FACTORIES);
        assertThat(dev.ephemeral()).isTrue();
        assertThat(dev.hs256Accepted(Instant.now())).isTrue();
    }

    @Test
    void algorithmConfusionAndForgedHeadersAreRejected() throws Exception {
        KeyPair kp = p256();
        var ring = new NativeTokenKeyRing(settings(b64(kp.getPrivate().getEncoded()),
                "", Instant.now().plus(Duration.ofDays(1)).toString()), true, FACTORIES);
        String kid = ring.currentSigner().keyId();
        JwtDecoder decoder = decoder(ring);

        // 1. HS256 "signed" with the public key bytes under the ES256 kid.
        byte[] pub = kp.getPublic().getEncoded();
        assertThatThrownBy(() -> decoder.decode(hs256(claims(), kid, pub))).isInstanceOf(JwtException.class);
        // The same attack straight at the native verifier (no HS256 routing) fails the alg pin.
        JwtDecoder nativeOnly = NativeJwtDecoderConfig.buildNativeDecoder(ring, ISS, AUD, null);
        assertThatThrownBy(() -> nativeOnly.decode(hs256(claims(), kid, pub)))
                .isInstanceOf(JwtException.class).hasMessageContaining("algorithm");

        // 2. Another asymmetric alg under the ES256 kid.
        var es384 = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES384).keyID(kid).build(), claims());
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp384r1"));
        es384.sign(new ECDSASigner((ECPrivateKey) g.generateKeyPair().getPrivate()));
        assertThatThrownBy(() -> decoder.decode(es384.serialize())).isInstanceOf(JwtException.class);

        // 3. alg "none" and an unsigned token.
        String none = Base64URL.encode("{\"alg\":\"none\",\"kid\":\"" + kid + "\"}") + "."
                + Base64URL.encode(claims().toString()) + ".";
        assertThatThrownBy(() -> decoder.decode(none)).isInstanceOf(JwtException.class);

        // 4. A valid ES256 signature from a key that is not in the ring, reusing the ring's kid.
        var impostor = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(kid).build(), claims());
        impostor.sign(new ECDSASigner((ECPrivateKey) p256().getPrivate()));
        assertThatThrownBy(() -> decoder.decode(impostor.serialize())).isInstanceOf(JwtException.class);

        // 5. Tampered payload, expired token, wrong audience.
        String good = ring.mint(claims());
        String[] parts = good.split("\\.");
        String tampered = parts[0] + "." + Base64URL.encode(claims().toString()) + "." + parts[2];
        assertThatThrownBy(() -> decoder.decode(tampered)).isInstanceOf(JwtException.class);
        assertThatThrownBy(() -> decoder.decode(ring.mint(claims(AUD, Instant.now().minusSeconds(120)))))
                .isInstanceOf(JwtException.class);
        assertThatThrownBy(() -> decoder.decode(ring.mint(claims("other-api", Instant.now().plusSeconds(60)))))
                .isInstanceOf(JwtException.class);

        // 6. A token may not claim the decoder's own "verified native" marker, nor may an external decoder.
        var forged = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(kid)
                .customParam(NativeJwtDecoderConfig.NATIVE_TOKEN_HEADER, true).build(), claims());
        forged.sign(new ECDSASigner((ECPrivateKey) kp.getPrivate()));
        assertThatThrownBy(() -> decoder.decode(forged.serialize())).isInstanceOf(JwtException.class);

        KeyPair other = p256();
        var external = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).keyID("idp-key").build(), claims());
        external.sign(new ECDSASigner((ECPrivateKey) other.getPrivate()));
        JwtDecoder lyingExternal = t -> Jwt.withTokenValue(t).header("alg", "ES256")
                .header(NativeJwtDecoderConfig.NATIVE_TOKEN_HEADER, true).claim("sub", "x").build();
        assertThatThrownBy(() -> decoder(ring, lyingExternal).decode(external.serialize())).isInstanceOf(JwtException.class);
        JwtDecoder honestExternal = t -> {
            try {
                SignedJWT parsed = SignedJWT.parse(t);
                if (!parsed.verify(new com.nimbusds.jose.crypto.ECDSAVerifier(
                        (java.security.interfaces.ECPublicKey) other.getPublic()))) {
                    throw new org.springframework.security.oauth2.jwt.BadJwtException("bad signature");
                }
                return Jwt.withTokenValue(t).headers(h -> h.putAll(parsed.getHeader().toJSONObject()))
                        .claim("sub", parsed.getJWTClaimsSet().getSubject()).build();
            } catch (java.text.ParseException | com.nimbusds.jose.JOSEException e) {
                throw new org.springframework.security.oauth2.jwt.BadJwtException("bad token");
            }
        };
        Jwt oidc = decoder(ring, honestExternal).decode(external.serialize());
        assertThat(NativeJwtDecoderConfig.isNativeToken(oidc)).isFalse();

        // 7. Unknown kid and no external decoder.
        assertThatThrownBy(() -> decoder.decode(external.serialize())).isInstanceOf(JwtException.class);
    }

    @Test
    void productionRefusesThrowawayKeysAndBadKeyMaterial() throws Exception {
        assertThatThrownBy(() -> new NativeTokenKeyRing(settings("", "", ""), true, FACTORIES))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("throwaway");

        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp384r1"));
        String p384 = b64(g.generateKeyPair().getPrivate().getEncoded());
        assertThatThrownBy(() -> new NativeTokenKeyRing(settings(p384, "", "off"), true, FACTORIES))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("P-256");

        assertThatThrownBy(() -> new NativeTokenKeyRing(settings(
                "-----BEGIN EC PRIVATE KEY-----\nAAAA\n-----END EC PRIVATE KEY-----", "", "off"), true, FACTORIES))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("PKCS#8");

        String key = b64(p256().getPrivate().getEncoded());
        assertThatThrownBy(() -> new NativeTokenKeyRing(new NativeTokenKeyRing.Settings(
                "ML-DSA-65", key, "", "", "", "", "", "", "off"), true, FACTORIES))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("no asymmetric signer");
        assertThatThrownBy(() -> new NativeTokenKeyRing(settings(key, "", "next-week"), true, FACTORIES))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("ISO-8601");
        assertThatThrownBy(() -> new NativeTokenKeyRing(settings(key, key, "off"), true, FACTORIES))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("same kid");
    }
}
