package com.elepay.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.security.ProductionSafetyCheck;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class SecurityKeyServiceUnitTest {

    @Test
    void recoveryCodesAreHighEntropyAndNormaliseForEntry() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 200; i++) {
            String code = SecurityKeyService.newRecoveryCode();
            assertThat(code).matches("[a-z2-9]{5}-[a-z2-9]{5}-[a-z2-9]{5}");
            assertThat(code).doesNotContain("0", "1", "l", "o", "i");
            seen.add(code);
        }
        assertThat(seen).hasSize(200);
        assertThat(SecurityKeyService.normalizeRecoveryCode(" ABCDE-fghjk mnpqr "))
                .isEqualTo("abcdefghjkmnpqr");
        assertThat(SecurityKeyService.sha256Hex("abc")).hasSize(64);
    }

    @Test
    void onlyOpsAdminAndFinanceAreEligible() {
        assertThat(SecurityKeyService.eligible(List.of("ops_admin"))).isTrue();
        assertThat(SecurityKeyService.eligible(List.of("user", "finance_ops"))).isTrue();
        assertThat(SecurityKeyService.eligible(List.of("ops", "support_agent", "user"))).isFalse();
        assertThat(SecurityKeyService.eligible(null)).isFalse();
    }

    @Test
    void disabledWithoutRelyingPartyIdOrOrigins() {
        assertThat(SecurityKeyService.buildRelyingParty(null, "", "ELEPAY", "https://console.elepay.com.gh")).isNull();
        assertThat(SecurityKeyService.buildRelyingParty(null, "elepay.com.gh", "ELEPAY", " ")).isNull();
        var rp = SecurityKeyService.buildRelyingParty(null, "elepay.com.gh", "ELEPAY",
                "https://console.elepay.com.gh, https://ops.elepay.com.gh");
        assertThat(rp).isNotNull();
        assertThat(rp.getIdentity().getId()).isEqualTo("elepay.com.gh");
        assertThat(rp.getOrigins()).containsExactly("https://console.elepay.com.gh", "https://ops.elepay.com.gh");
    }

    // ---- ProductionSafetyCheck: security key settings ------------------------------------------------------

    @Test
    void productionRefusesToStartWithoutMandatorySecurityKeys() {
        assertThat(ProductionSafetyCheck.securityKeyProblems(new MockEnvironment()))
                .anySatisfy(p -> assertThat(p).contains("elepay.auth.security-key.required must be true"))
                .anySatisfy(p -> assertThat(p).contains("ELEPAY_SECURITY_KEY_RP_ID"))
                .anySatisfy(p -> assertThat(p).contains("ELEPAY_SECURITY_KEY_ORIGINS"));
    }

    @Test
    void mandatoryModeNeedsTheFeatureConfigured() {
        var env = new MockEnvironment().withProperty("elepay.auth.security-key.required", "true");
        assertThat(ProductionSafetyCheck.securityKeyProblems(env))
                .hasSize(2)
                .anySatisfy(p -> assertThat(p).contains("ELEPAY_SECURITY_KEY_RP_ID"))
                .anySatisfy(p -> assertThat(p).contains("ELEPAY_SECURITY_KEY_ORIGINS"));
    }

    @Test
    void productionRefusesRelaxedStaffAccessSettings() {
        var base = new MockEnvironment()
                .withProperty("elepay.auth.security-key.rp-id", "elepay.com.gh")
                .withProperty("elepay.auth.security-key.origins", "https://console.elepay.com.gh")
                .withProperty("elepay.auth.security-key.required", "true");
        assertThat(ProductionSafetyCheck.securityKeyProblems(base)).isEmpty();
        assertThat(ProductionSafetyCheck.securityKeyProblems(base.withProperty("elepay.auth.step-up.enforced", "false")))
                .singleElement().asString().contains("step-up");
        base.setProperty("elepay.auth.step-up.enforced", "true");
        assertThat(ProductionSafetyCheck.securityKeyProblems(base.withProperty("elepay.auth.dev-tokens.trusted", "true")))
                .singleElement().asString().contains("dev-tokens");
        base.setProperty("elepay.auth.dev-tokens.trusted", "false");
        assertThat(ProductionSafetyCheck.securityKeyProblems(
                base.withProperty("elepay.security.staff-role-grant.cooling-period-hours", "1")))
                .singleElement().asString().contains("cooling-period-hours");
    }

    @Test
    void productionOriginsMustBeHttpsOnTheRelyingPartyDomain() {
        var good = new MockEnvironment()
                .withProperty("elepay.auth.security-key.rp-id", "elepay.com.gh")
                .withProperty("elepay.auth.security-key.origins", "https://console.elepay.com.gh,https://elepay.com.gh")
                .withProperty("elepay.auth.security-key.required", "true");
        assertThat(ProductionSafetyCheck.securityKeyProblems(good)).isEmpty();

        var bad = new MockEnvironment()
                .withProperty("elepay.auth.security-key.rp-id", "localhost")
                .withProperty("elepay.auth.security-key.origins",
                        "http://console.elepay.com.gh,https://elepay-login.example,https://console.elepay.com.gh/login");
        assertThat(ProductionSafetyCheck.securityKeyProblems(bad))
                .anySatisfy(p -> assertThat(p).contains("not localhost"))
                .anySatisfy(p -> assertThat(p).contains("must use https"))
                .anySatisfy(p -> assertThat(p).contains("not on the relying-party domain"))
                .anySatisfy(p -> assertThat(p).contains("must not contain a path"));
    }

    @Test
    void selfResetEmailMatchCoversSubjectAndJwtEmailClaims() {
        assertThat(SecurityKeyService.isSameOperatorEmail("admin@elepay.gh", "ADMIN@elepay.gh")).isTrue();
        assertThat(SecurityKeyService.isSameOperatorEmail("admin@elepay.gh", "other@elepay.gh")).isFalse();

        try {
            var oidcJwt = org.springframework.security.oauth2.jwt.Jwt.withTokenValue("tok")
                    .header("alg", "RS256")
                    .subject("oidc-sub-uuid-1234")
                    .claim("email", "Admin@Elepay.GH")
                    .build();
            org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                    new org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken(oidcJwt, List.of()));
            assertThat(SecurityKeyService.isSameOperatorEmail("admin@elepay.gh", "oidc-sub-uuid-1234")).isTrue();
            assertThat(SecurityKeyService.isSameOperatorEmail("someone-else@elepay.gh", "oidc-sub-uuid-1234")).isFalse();
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }
}
