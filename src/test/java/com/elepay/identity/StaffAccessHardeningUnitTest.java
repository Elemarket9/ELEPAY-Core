package com.elepay.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/** Fresh security-key step-up, which roles need dual control, and the token-to-account binding without a database. */
class StaffAccessHardeningUnitTest {

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private static Jwt jwt(String iss, List<String> roles, List<String> amr, Instant iat, Map<String, Object> extra) {
        var b = Jwt.withTokenValue("t").header("alg", "HS256").subject("a@elepay.test")
                .issuedAt(iat).expiresAt(Instant.now().plusSeconds(3600)).claim("roles", roles);
        if (iss != null) b.claim("iss", iss);
        // Only the native decoder marks a token as native; it never verifies another issuer's token.
        if ("elepay-native".equals(iss)) b.header(NativeJwtDecoderConfig.NATIVE_TOKEN_HEADER, Boolean.TRUE);
        if (amr != null) b.claim("amr", amr);
        extra.forEach(b::claim);
        return b.build();
    }

    private static MockEnvironment testProfile() {
        var env = new MockEnvironment();
        env.setActiveProfiles("test");
        return env;
    }

    @Test
    void stepUpNeedsASecurityKeySignInWithinFiveMinutes() {
        Duration max = Duration.ofMinutes(5);
        Instant now = Instant.now();
        assertThat(FreshStrongAuth.check(jwt("elepay-native", List.of(), List.of("pwd", "hwk"), now, Map.of()), now, max))
                .isNull();
        assertThat(FreshStrongAuth.check(jwt("elepay-native", List.of(), List.of("pwd", "email_otp"), now, Map.of()), now, max))
                .isEqualTo("security_key_not_used");
        assertThat(FreshStrongAuth.check(jwt("elepay-native", List.of(), List.of("recovery_code"), now, Map.of()), now, max))
                .as("a recovery code is not a security key").isEqualTo("security_key_not_used");
        assertThat(FreshStrongAuth.check(jwt("elepay-native", List.of(), null, now, Map.of()), now, max))
                .isEqualTo("security_key_not_used");
        assertThat(FreshStrongAuth.check(jwt("elepay-native", List.of(), List.of("hwk"), now.minusSeconds(301), Map.of()),
                now, max)).isEqualTo("sign_in_too_old");
        // auth_time (from an identity provider) wins over iat.
        assertThat(FreshStrongAuth.check(jwt("https://id.example", List.of(), List.of("hwk"), now,
                Map.of("auth_time", now.minusSeconds(900).getEpochSecond())), now, max)).isEqualTo("sign_in_too_old");
        assertThat(FreshStrongAuth.check(jwt("https://id.example", List.of(), List.of("hwk"), now.minusSeconds(3000),
                Map.of("auth_time", now.minusSeconds(60).getEpochSecond())), now, max)).isNull();
        // A provider's refreshed token keeps the old amr with a new iat: without auth_time it is not proof of a
        // fresh security-key sign-in.
        assertThat(FreshStrongAuth.check(jwt("https://id.example", List.of(), List.of("hwk"), now, Map.of()), now, max))
                .isEqualTo("sign_in_too_old");
    }

    @Test
    void stepUpRefusalCarriesAProblemCodeTheConsoleCanActOn() {
        var guard = new FreshStrongAuth(testProfile(), true, 300, null);
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(
                jwt("elepay-native", List.of("ops_admin"), List.of("pwd"), Instant.now(), Map.of())));
        assertThatThrownBy(() -> guard.require("switch payment custody off"))
                .isInstanceOfSatisfying(FreshStrongAuth.Required.class, e -> {
                    assertThat(e.status().value()).isEqualTo(403);
                    assertThat(e.code()).isEqualTo(FreshStrongAuth.PROBLEM_CODE);
                    assertThat(e.details()).containsEntry("reason", "security_key_not_used")
                            .containsEntry("maxAgeSeconds", 300L);
                });
        SecurityContextHolder.clearContext();
        assertThatThrownBy(() -> guard.require("x")).isInstanceOfSatisfying(FreshStrongAuth.Required.class,
                e -> assertThat(e.details()).containsEntry("reason", "not_signed_in"));
    }

    @Test
    void stepUpCannotBeSwitchedOffInProduction() {
        assertThat(new FreshStrongAuth(new MockEnvironment(), false, 300, null).enforced()).isTrue();
        assertThat(new FreshStrongAuth(testProfile(), false, 300, null).enforced()).isFalse();
        assertThat(new FreshStrongAuth(testProfile(), true, 5, null).maxAge()).isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    void everyRoleThatMakesOrChecksApprovalsIsGrantedUnderDualControl() {
        assertThat(StaffRoleGrants.DUAL_CONTROL_ROLES).contains("ops_admin", "main_admin", "finance_ops",
                "risk_compliance", "support_supervisor", "support_agent", "disputes_officer", "onboarding_officer",
                "technical_ops");
        assertThat(StaffRoleGrants.DUAL_CONTROL_ROLES).doesNotContain("help_editor", "auditor", "user");
    }

    @Test
    void merchantAndCustomerRolesPassThroughUntouched() {
        var binding = new StaffAccountBinding(null, new MockEnvironment(), "elepay-native", "", "", false, 15);
        var token = jwt("https://elsewhere.example", List.of("user", "merchant_owner"), null, Instant.now(), Map.of());
        assertThat(binding.effectiveRoles(token, List.of("user", "merchant_owner")))
                .containsExactly("user", "merchant_owner");
    }

    @Test
    void staffRolesFromAnotherIssuerOrAnUnissuedTokenAreDropped() {
        var prod = new StaffAccountBinding(null, new MockEnvironment(), "elepay-native", "https://id.elepay.example",
                "", true, 15);
        assertThat(prod.staffIssuers()).containsExactlyInAnyOrder("elepay-native", "https://id.elepay.example");
        var foreign = jwt("https://evil.example", List.of("ops_admin", "user"), null, Instant.now(), Map.of());
        assertThat(prod.effectiveRoles(foreign, List.of("ops_admin", "user"))).containsExactly("user");
        // Even with dev tokens "trusted", production never trusts a token without an issuer.
        var unissued = jwt(null, List.of("ops_admin"), null, Instant.now(), Map.of());
        assertThat(prod.isTrustedDevToken(unissued)).isFalse();
        assertThat(prod.effectiveRoles(unissued, List.of("ops_admin"))).isEmpty();

        var testRun = new StaffAccountBinding(null, testProfile(), "elepay-native", "", "elepay-native", true, 15);
        assertThat(testRun.effectiveRoles(unissued, List.of("ops_admin"))).containsExactly("ops_admin");
        // A native token whose uid is missing names no account: no staff role.
        var noUid = jwt("elepay-native", List.of("finance_ops"), null, Instant.now(), Map.of());
        assertThat(testRun.effectiveRoles(noUid, List.of("finance_ops", "user"))).containsExactly("user");
    }

    @Test
    void withoutTheBindingTheConverterKeepsNoStaffRole() {
        var auth = new SecurityConfig.RolesConverter().convert(jwt("elepay-native",
                List.of("ops_admin", "user"), null, Instant.now(), Map.of("uid", UUID.randomUUID().toString())));
        assertThat(auth.getAuthorities()).extracting(Object::toString).containsExactly("ROLE_user");
        assertThat(Set.copyOf(List.of(StaffAccountBinding.isBlocked("suspended"), StaffAccountBinding.isBlocked("closed"))))
                .containsExactly(true);
        assertThat(StaffAccountBinding.isBlocked("active")).isFalse();
    }
}
