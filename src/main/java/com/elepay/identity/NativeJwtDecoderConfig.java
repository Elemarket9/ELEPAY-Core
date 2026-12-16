package com.elepay.identity;

import com.elepay.common.RuntimeMode;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtDecoders;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.MappedJwtClaimSetConverter;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

/**
 * Configures {@link JwtDecoder} so Bearer tokens issued by {@link NativeAuthService} and/or an external OIDC
 * provider (RS256/ES256 via {@code issuer-uri}) both authenticate, while strictly enforcing {@code aud}, {@code iss},
 * {@code jti}, and session revocation.
 *
 * <p>Native tokens are signed asymmetrically (ES256 today) by the {@link NativeTokenKeys} key ring; the decoder selects the
 * key by {@code kid} and requires the header {@code alg} to equal the algorithm that key is bound to, so a public
 * key can never be used as an HMAC secret (no algorithm confusion). Legacy HS256 native tokens are accepted only
 * while the transition window ({@code elepay.auth.native-token.hs256-accept-until}) is open, which is off by
 * default in production. A token's header can never carry {@link #NATIVE_TOKEN_HEADER}: only this decoder adds it,
 * after verifying a native token, so downstream code can tell native accounts from OIDC identities.
 */
@Configuration
class NativeJwtDecoderConfig {
    static final String DEFAULT_NATIVE_ISSUER = "elepay-native";
    static final String DEFAULT_NATIVE_AUDIENCE = "elepay-api";
    /** Added to {@link Jwt#getHeaders()} by this decoder only, after a native token verified. */
    static final String NATIVE_TOKEN_HEADER = "x-elepay-native-verified";

    @Bean
    @ConditionalOnMissingBean(JwtDecoder.class)
    JwtDecoder jwtDecoder(
            Environment env,
            NativeTokenKeys keyRing,
            @Value("${elepay.auth.jwt-signing-secret:}") String authSecret,
            @Value("${spring.security.oauth2.resourceserver.jwt.issuer-uri:}") String issuerUri,
            @Value("${spring.security.oauth2.resourceserver.jwt.audiences:}") List<String> oidcAudiences,
            @Value("${elepay.auth.jwt-issuer:" + DEFAULT_NATIVE_ISSUER + "}") String nativeIssuer,
            @Value("${elepay.auth.jwt-audience:" + DEFAULT_NATIVE_AUDIENCE + "}") String nativeAudience,
            @Autowired(required = false) DistributedSessionService sessionService) {
        boolean isProd = isProdProfile(env);
        List<String> cleanAudiences = cleanList(oidcAudiences);

        JwtDecoder nativeDecoder = buildNativeDecoder(keyRing, nativeIssuer, nativeAudience, sessionService);
        // The legacy HS256 decoder exists only while the transition window is (or may become) open.
        JwtDecoder hs256Decoder = keyRing.hs256AcceptUntil().isPresent()
                ? buildHs256Decoder(env, authSecret, nativeIssuer, nativeAudience, sessionService)
                : null;
        JwtDecoder oidcDecoder = null;
        if (issuerUri != null && !issuerUri.isBlank()) {
            String trimmedIssuer = issuerUri.trim();
            JwtDecoder raw = JwtDecoders.fromIssuerLocation(trimmedIssuer);
            if (raw instanceof NimbusJwtDecoder nimbus) {
                attachOidcValidators(nimbus, trimmedIssuer, cleanAudiences, isProd, sessionService);
            } else if (isProd && cleanAudiences.isEmpty()) {
                throw new IllegalStateException(
                        "spring.security.oauth2.resourceserver.jwt.audiences must be configured in production");
            }
            oidcDecoder = raw;
        }
        return route(keyRing, nativeDecoder, hs256Decoder, () -> keyRing.hs256Accepted(Instant.now()), oidcDecoder);
    }

    /**
     * Routes a token by its protected header: HS256 to the transition decoder (only while {@code hs256Open}), a
     * {@code kid} of the native key ring to the native decoder, anything else to the external OIDC decoder.
     */
    static JwtDecoder route(
            NativeTokenKeys keyRing,
            JwtDecoder nativeDecoder,
            JwtDecoder hs256Decoder,
            BooleanSupplier hs256Open,
            JwtDecoder externalDecoder) {
        return token -> {
            JWSHeader header;
            try {
                header = SignedJWT.parse(token).getHeader();
            } catch (Exception e) {
                throw new BadJwtException("Malformed token");
            }
            if (header.getCustomParams().containsKey(NATIVE_TOKEN_HEADER)) {
                throw new BadJwtException("Malformed token header");
            }
            if (JWSAlgorithm.HS256.equals(header.getAlgorithm())) {
                if (hs256Decoder == null || !hs256Open.getAsBoolean()) {
                    throw new BadJwtException("HS256 sign-in tokens are no longer accepted; sign in again");
                }
                return markNative(hs256Decoder.decode(token));
            }
            if (keyRing.isNativeKeyId(header.getKeyID())) {
                return nativeDecoder.decode(token);
            }
            if (externalDecoder != null) {
                Jwt jwt = externalDecoder.decode(token);
                if (jwt.getHeaders().containsKey(NATIVE_TOKEN_HEADER)) {
                    throw new BadJwtException("Malformed token header");
                }
                return jwt;
            }
            throw new BadJwtException("Unknown token signing key");
        };
    }

    /**
     * Verifies a native token against the key ring's pinned keys: the {@code kid} selects exactly one key and the
     * header {@code alg} must equal that key's algorithm (the key ring's pinned JWKS verifier), then the
     * standard timestamp, issuer, audience, {@code jti} and revocation validators run.
     */
    static JwtDecoder buildNativeDecoder(
            NativeTokenKeys keyRing,
            String nativeIssuer,
            String nativeAudience,
            DistributedSessionService sessionService) {
        String expectedIssuer = (nativeIssuer == null || nativeIssuer.isBlank()) ? DEFAULT_NATIVE_ISSUER : nativeIssuer.trim();
        String expectedAudience = (nativeAudience == null || nativeAudience.isBlank()) ? DEFAULT_NATIVE_AUDIENCE : nativeAudience.trim();
        OAuth2TokenValidator<Jwt> validator = new DelegatingOAuth2TokenValidator<>(
                nativeValidators(expectedIssuer, expectedAudience, sessionService));
        MappedJwtClaimSetConverter claimConverter = MappedJwtClaimSetConverter.withDefaults(Map.of());
        return token -> {
            SignedJWT parsed;
            try {
                parsed = SignedJWT.parse(token);
            } catch (Exception e) {
                throw new BadJwtException("Malformed token");
            }
            String kid = parsed.getHeader().getKeyID();
            String alg = parsed.getHeader().getAlgorithm() == null ? null : parsed.getHeader().getAlgorithm().getName();
            if (alg == null || !keyRing.algorithmFor(kid).map(alg::equals).orElse(false)) {
                throw new BadJwtException("Token algorithm does not match its signing key");
            }
            if (!keyRing.verifySignature(token, expectedIssuer, expectedAudience)) {
                throw new BadJwtException("Invalid native token");
            }
            Map<String, Object> claims;
            try {
                claims = claimConverter.convert(parsed.getJWTClaimsSet().getClaims());
            } catch (Exception e) {
                throw new BadJwtException("Malformed token claims");
            }
            Map<String, Object> headers = new LinkedHashMap<>(parsed.getHeader().toJSONObject());
            headers.put(NATIVE_TOKEN_HEADER, Boolean.TRUE);
            Jwt jwt = Jwt.withTokenValue(token)
                    .headers(h -> h.putAll(headers))
                    .claims(c -> c.putAll(claims))
                    .build();
            OAuth2TokenValidatorResult result = validator.validate(jwt);
            if (result.hasErrors()) {
                throw new JwtValidationException("Native token failed validation", result.getErrors());
            }
            return jwt;
        };
    }

    /** True only for a token this application's own decoder verified as an ELEPAY-native sign-in token. */
    static boolean isNativeToken(Jwt jwt) {
        return jwt != null && Boolean.TRUE.equals(jwt.getHeaders().get(NATIVE_TOKEN_HEADER));
    }

    static Jwt markNative(Jwt jwt) {
        return Jwt.withTokenValue(jwt.getTokenValue())
                .headers(h -> {
                    h.putAll(jwt.getHeaders());
                    h.put(NATIVE_TOKEN_HEADER, Boolean.TRUE);
                })
                .claims(c -> c.putAll(jwt.getClaims()))
                .build();
    }

    private static List<OAuth2TokenValidator<Jwt>> nativeValidators(
            String expectedIssuer, String expectedAudience, DistributedSessionService sessionService) {
        List<OAuth2TokenValidator<Jwt>> validators = new ArrayList<>();
        validators.add(JwtValidators.createDefault());
        validators.add(new JwtClaimValidator<String>(JwtClaimNames.ISS, expectedIssuer::equals));
        validators.add(audienceValidator(List.of(expectedAudience)));
        validators.add(new JwtClaimValidator<String>(JwtClaimNames.JTI, jti -> jti != null && !jti.isBlank()));
        if (sessionService != null) {
            validators.add(revocationValidator(sessionService));
        }
        return validators;
    }

    static void attachOidcValidators(
            NimbusJwtDecoder decoder,
            String issuerUri,
            List<String> audiences,
            boolean isProd,
            DistributedSessionService sessionService) {
        List<String> cleanAudiences = cleanList(audiences);
        if (isProd && cleanAudiences.isEmpty()) {
            throw new IllegalStateException(
                    "spring.security.oauth2.resourceserver.jwt.audiences must be configured in production");
        }
        List<OAuth2TokenValidator<Jwt>> validators = new ArrayList<>();
        validators.add(JwtValidators.createDefaultWithIssuer(issuerUri));
        if (!cleanAudiences.isEmpty()) {
            validators.add(audienceValidator(cleanAudiences));
        }
        if (sessionService != null) {
            validators.add(revocationValidator(sessionService));
        }
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(validators));
    }

    static JwtDecoder buildHs256Decoder(
            Environment env,
            String authSecret,
            String nativeIssuer,
            String nativeAudience,
            DistributedSessionService sessionService) {
        String effective = (authSecret != null && !authSecret.isBlank()) ? authSecret.trim() : "";
        boolean isProd = isProdProfile(env);
        if (effective.isEmpty() && !isProd && env != null) {
            effective = env.getProperty("elepay.security.dev-jwt-secret", "").trim();
        }
        if (effective.isEmpty()) {
            return null;
        }
        byte[] keyBytes = effective.getBytes(StandardCharsets.UTF_8);
        if (keyBytes.length < 32) {
            throw new IllegalStateException("elepay.auth.jwt-signing-secret must be at least 32 bytes");
        }
        String expectedIssuer = (nativeIssuer == null || nativeIssuer.isBlank()) ? DEFAULT_NATIVE_ISSUER : nativeIssuer.trim();
        String expectedAudience = (nativeAudience == null || nativeAudience.isBlank()) ? DEFAULT_NATIVE_AUDIENCE : nativeAudience.trim();

        NimbusJwtDecoder decoder = NimbusJwtDecoder
                .withSecretKey(new SecretKeySpec(keyBytes, "HmacSHA256"))
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                nativeValidators(expectedIssuer, expectedAudience, sessionService)));
        return decoder;
    }

    static OAuth2TokenValidator<Jwt> audienceValidator(List<String> allowedAudiences) {
        return new JwtClaimValidator<List<String>>(
                JwtClaimNames.AUD,
                aud -> aud != null && aud.stream().anyMatch(allowedAudiences::contains));
    }

    static OAuth2TokenValidator<Jwt> revocationValidator(DistributedSessionService sessionService) {
        OAuth2Error revokedError = new OAuth2Error("invalid_token", "The token has been revoked", null);
        return jwt -> {
            if (sessionService.isTokenRevoked(jwt.getId(), jwt.getClaimAsString("uid"), jwt.getSubject(), jwt.getIssuedAt())) {
                return OAuth2TokenValidatorResult.failure(revokedError);
            }
            return OAuth2TokenValidatorResult.success();
        };
    }

    private static boolean isProdProfile(Environment env) {
        return RuntimeMode.isProduction(env);
    }

    private static List<String> cleanList(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        return raw.stream()
                .filter(s -> s != null && !s.isBlank())
                .map(String::trim)
                .toList();
    }
}
