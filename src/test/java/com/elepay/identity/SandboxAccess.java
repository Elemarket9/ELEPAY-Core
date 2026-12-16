package com.elepay.identity;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

/** Opens the simulator's own endpoints, which exist only on the test classpath, as this rule does. */
@Configuration
@Profile({"dev", "test", "sandbox"})
class SandboxAccess {
    @Bean
    @Order(0)
    SecurityFilterChain sandboxEndpoints(HttpSecurity http) throws Exception {
        return http.securityMatcher("/sandbox/**")
                .csrf(csrf -> csrf.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .build();
    }
}
