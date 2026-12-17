package com.elepay.credit;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class InterestAccrualRoundingTest {
    private final InterestAccrualService service = new InterestAccrualService(null);
    private final LocalDate start = LocalDate.of(2026, 1, 1);

    @Test
    void actual365RoundsExactHalfMinorUnitUp() {
        // 1,825 * 1,000 * 3 / (10,000 * 365) = 1.5 minor units.
        assertThat(service.calculateAccrual(1825, 1000, start, start.plusDays(3),
                DayCountConvention.ACT_365)).isEqualTo(2L);
    }

    @Test
    void actual360RoundsExactHalfMinorUnitUp() {
        // 1,125 * 1,000 * 104 / (10,000 * 360) = 32.5 minor units.
        assertThat(service.calculateAccrual(1125, 1000, start, start.plusDays(104),
                DayCountConvention.ACT_360)).isEqualTo(33L);
    }

    @Test
    void thirty360UsesExistingConventionAndRoundsExactHalfUp() {
        // January 1 through April 15 is 104 days under the existing 30/360 convention.
        assertThat(service.calculateAccrual(1125, 1000, start, LocalDate.of(2026, 4, 15),
                DayCountConvention.THIRTY_360)).isEqualTo(33L);
    }

    @Test
    void preservesZeroAndWholeUnitCalculations() {
        assertThat(service.calculateAccrual(0, 1000, start, start.plusDays(3),
                DayCountConvention.ACT_365)).isZero();
        assertThat(service.calculateAccrual(36500, 1000, start, start.plusDays(365),
                DayCountConvention.ACT_365)).isEqualTo(3650L);
        assertThat(service.calculateAccrual(36500, 1000, start, start,
                DayCountConvention.ACT_365)).isZero();
    }
}
