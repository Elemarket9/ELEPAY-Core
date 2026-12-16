package com.elepay.identity;

import java.nio.charset.StandardCharsets;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

@Configuration
@Profile({"test", "sandbox", "dev"})
class TestJwtConfig {
    /**
     * Local development and tests: HS256 development tokens ({@link DevTokens}) signed with a shared secret, plus
     * the real native decoder for ES256 tokens minted by {@link NativeAuthService} through the key ring.
     */
    @Bean
    @ConditionalOnProperty("elepay.security.dev-jwt-secret")
    JwtDecoder devJwtDecoder(
            org.springframework.core.env.Environment env,
            NativeTokenKeys keyRing,
            @Value("${elepay.auth.jwt-issuer:" + NativeJwtDecoderConfig.DEFAULT_NATIVE_ISSUER + "}") String nativeIssuer,
            @Value("${elepay.auth.jwt-audience:" + NativeJwtDecoderConfig.DEFAULT_NATIVE_AUDIENCE + "}") String nativeAudience,
            @Autowired(required = false) DistributedSessionService sessionService) {
        byte[] secret = env.getRequiredProperty("elepay.security.dev-jwt-secret").getBytes(StandardCharsets.UTF_8);
        JwtDecoder devHs256 = NimbusJwtDecoder.withSecretKey(new SecretKeySpec(secret, "HmacSHA256"))
                .macAlgorithm(MacAlgorithm.HS256).build();
        JwtDecoder nativeDecoder = NativeJwtDecoderConfig.buildNativeDecoder(
                keyRing, nativeIssuer, nativeAudience, sessionService);
        return NativeJwtDecoderConfig.route(keyRing, nativeDecoder, devHs256, () -> true, null);
    }

}
