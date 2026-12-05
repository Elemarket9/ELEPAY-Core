package com.elepay.enterprise.payout;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.compliance.SanctionsScreeningService;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Bug-hunt M3: a reservation is released against the day it was made, not the day of the release. */
class WithdrawalLimitReleaseTest {

    @Test
    void releaseFreesTheReservationDayOnly() {
        var compliance = new EnterpriseWithdrawalComplianceService(new SanctionsScreeningService(null), null);
        UUID enterprise = UUID.randomUUID();
        LocalDate today = LocalDate.now();
        LocalDate yesterday = today.minusDays(1);

        compliance.reserveWithdrawal(enterprise, "cust-1", "Ama Mensah", 2, 50_000);
        assertThat(compliance.getDailyTotal(enterprise, "cust-1", today)).isEqualTo(50_000);

        // A release dated to another day leaves today's usage untouched.
        compliance.releaseReservation(enterprise, "cust-1", 50_000, yesterday);
        assertThat(compliance.getDailyTotal(enterprise, "cust-1", today)).isEqualTo(50_000);

        // The release for the day it was reserved frees it.
        compliance.releaseReservation(enterprise, "cust-1", 50_000, today);
        assertThat(compliance.getDailyTotal(enterprise, "cust-1", today)).isZero();
    }
}
