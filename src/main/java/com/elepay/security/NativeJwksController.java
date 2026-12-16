package com.elepay.security;

import java.time.Duration;
import java.util.Map;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Publishes the public keys that verify ELEPAY-native sign-in tokens (current and previous key) as a JWK Set, at
 * the conventional {@code /.well-known/jwks.json} and under {@code /v1/public/}. Public keys only; no secret ever
 * appears here.
 */
@RestController
public class NativeJwksController {

    public static final String WELL_KNOWN_PATH = "/.well-known/jwks.json";
    public static final String PUBLIC_API_PATH = "/v1/public/auth/jwks.json";

    private final NativeTokenKeyRing keyRing;

    public NativeJwksController(NativeTokenKeyRing keyRing) {
        this.keyRing = keyRing;
    }

    @GetMapping(value = {WELL_KNOWN_PATH, PUBLIC_API_PATH}, produces = {"application/jwk-set+json", MediaType.APPLICATION_JSON_VALUE})
    public ResponseEntity<Map<String, Object>> jwks() {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(Duration.ofMinutes(5)).cachePublic())
                .body(keyRing.publicJwks());
    }

    /**
     * A narrow, stateless chain for the well-known document only (the API chain requires authentication for
     * paths outside {@code /v1/public/**}). It matches nothing but {@code GET /.well-known/jwks.json}.
     */
    @Configuration
    static class WellKnownJwksSecurity {
        @Bean
        @Order(Ordered.HIGHEST_PRECEDENCE + 50)
        SecurityFilterChain nativeJwksWellKnownChain(HttpSecurity http) throws Exception {
            RequestMatcher wellKnown = request -> HttpMethod.GET.matches(request.getMethod())
                    && WELL_KNOWN_PATH.equals(request.getRequestURI().substring(request.getContextPath().length()));
            http.securityMatcher(wellKnown)
                    .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                    .csrf(csrf -> csrf.disable())
                    .requestCache(rc -> rc.disable())
                    .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS));
            return http.build();
        }
    }
}
