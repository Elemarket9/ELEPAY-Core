package com.elepay.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.security.NativeTokenKeyRing;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.env.Environment;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

/** FIX 8 end to end: native ES256 tokens authenticate, the JWKS is public, and confused tokens are refused. */
class NativeTokenSigningIT extends PostgresTestBase {

    @LocalServerPort int port;
    @Autowired NativeTokenKeyRing keyRing;
    @Autowired JwtDecoder jwtDecoder;
    @Autowired Environment env;

    private JWTClaimsSet claims() {
        return new JWTClaimsSet.Builder()
                .issuer(NativeJwtDecoderConfig.DEFAULT_NATIVE_ISSUER)
                .audience(NativeJwtDecoderConfig.DEFAULT_NATIVE_AUDIENCE)
                .jwtID(UUID.randomUUID().toString())
                .subject("native-it-" + UUID.randomUUID() + "@example.test")
                .claim("uid", UUID.randomUUID().toString())
                .claim("roles", List.of("merchant"))
                .issueTime(new Date())
                .expirationTime(Date.from(Instant.now().plusSeconds(300)))
                .build();
    }

    @Test
    void jwksIsPublicAndNativeEs256TokensAuthenticate() throws Exception {
        var http = RestClient.create("http://127.0.0.1:" + port);
        assertThat(NativeTokenKeyRegistry.forEnvironment(env)).containsSame(keyRing);

        for (String path : List.of("/.well-known/jwks.json", "/v1/public/auth/jwks.json")) {
            JsonNode jwks = http.get().uri(path).retrieve().body(JsonNode.class);
            JsonNode key = jwks.get("keys").get(0);
            assertThat(key.get("kid").asString()).isEqualTo(keyRing.currentSigner().keyId());
            assertThat(key.get("alg").asString()).isEqualTo("ES256");
            assertThat(key.get("kty").asString()).isEqualTo("EC");
            assertThat(key.has("d")).isFalse();
        }

        String token = keyRing.mint(claims());
        assertThat(SignedJWT.parse(token).getHeader().getAlgorithm()).isEqualTo(JWSAlgorithm.ES256);
        assertThat(NativeJwtDecoderConfig.isNativeToken(jwtDecoder.decode(token))).isTrue();
        int ok = http.get().uri("/v1/merchants").headers(h -> h.setBearerAuth(token))
                .exchange((req, res) -> res.getStatusCode().value());
        assertThat(ok).isEqualTo(200);

        // HS256 "signed" with the ES256 public key under the native kid: refused.
        var confused = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256)
                .keyID(keyRing.currentSigner().keyId()).build(), claims());
        confused.sign(new MACSigner(keyRing.currentSigner().publicKey().getEncoded()));
        int refused = http.get().uri("/v1/merchants").headers(h -> h.setBearerAuth(confused.serialize()))
                .exchange((req, res) -> res.getStatusCode().value());
        assertThat(refused).isEqualTo(401);

        // A tampered native token is refused too.
        String[] parts = token.split("\\.");
        String tampered = parts[0] + "." + parts[1] + "." + new StringBuilder(parts[2]).reverse();
        int tamperedStatus = http.get().uri("/v1/merchants").headers(h -> h.setBearerAuth(tampered))
                .exchange((req, res) -> res.getStatusCode().value());
        assertThat(tamperedStatus).isEqualTo(401);
    }
}
