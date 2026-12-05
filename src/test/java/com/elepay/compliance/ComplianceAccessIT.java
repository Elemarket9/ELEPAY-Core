package com.elepay.compliance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.PostgresTestBase;
import com.elepay.common.ApiException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/** Bug-hunt II: N1 (PEP re-decision), N5 (holds by reference), N6 (tipping-off via read endpoints). */
class ComplianceAccessIT extends PostgresTestBase {

    @Autowired JdbcClient db;
    @Autowired ComplianceOperations operations;

    private static void signInAs(String role) {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").subject(role + "-user")
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build();
        SecurityContextHolder.getContext().setAuthentication(
                new JwtAuthenticationToken(jwt, List.of(new SimpleGrantedAuthority("ROLE_" + role)), role + "-user"));
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void frontlineStaffCannotSeeAmlCasesPepReviewsOrLegalHolds() {
        for (String role : List.of("support_agent", "onboarding_officer")) {
            signInAs(role);
            assertThatThrownBy(() -> operations.cases(null, 10)).isInstanceOf(ApiException.class);
            assertThatThrownBy(operations::pendingPep).isInstanceOf(ApiException.class);
            assertThatThrownBy(() -> operations.holds(null)).isInstanceOf(ApiException.class);
        }
        signInAs("risk_compliance");
        assertThat(operations.cases(null, 10)).isNotNull();
    }

    @Test
    void aDecidedPepCaseCannotBeDecidedAgain() {
        UUID pepId = UUID.randomUUID();
        String name = "Esi Decided Pep " + pepId.toString().substring(0, 6);
        db.sql("""
                INSERT INTO pep_directory (id, full_name, position_title, jurisdiction, pep_tier, soundex_code, active)
                VALUES (:id, :n, 'Minister', 'GH', 'TIER_1', :sdx, true)""")
                .param("id", pepId).param("n", name).param("sdx", SanctionsScreeningService.computeSoundex(name)).update();
        var pep = new PepScreeningService(db);
        var opened = pep.screenCustomer(UUID.randomUUID(), name);

        pep.seniorSignOff(opened.caseId(), UUID.randomUUID(), PepScreeningService.PepCaseStatus.REJECTED,
                "Source of wealth could not be verified");
        // A second instance (no shared cache) must not flip the rejection.
        assertThatThrownBy(() -> new PepScreeningService(db).seniorSignOff(opened.caseId(), UUID.randomUUID(),
                PepScreeningService.PepCaseStatus.APPROVED_BY_SENIOR, "Approving after all, see notes"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("already decided");
        String status = db.sql("SELECT status FROM pep_screening_case WHERE id = :id")
                .param("id", opened.caseId()).query(String.class).single();
        assertThat(status).isEqualTo("REJECTED");
    }

    @Test
    void aHoldPlacedByReferenceBlocksTheCustomer() {
        UUID customer = UUID.randomUUID();
        var retention = new Retention(db);
        retention.applyLegalHold(null, customer.toString(), "Police request by reference", UUID.randomUUID());
        assertThat(new Retention(db).hasActiveLegalHold(customer)).isTrue();
    }
}
