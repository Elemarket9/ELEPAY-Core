package com.elepay.growth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class PersonalizedLimitConfigTest {

    private static final PersonalizedLimitService.TierBaseline FALLBACK =
            new PersonalizedLimitService.TierBaseline(30_000L, 100_000L, 10_000L);

    @Test
    void blankKeepsTheDefault() {
        assertThat(PersonalizedLimitService.baseline(1, " ", FALLBACK)).isEqualTo(FALLBACK);
    }

    @Test
    void configuredBaselineIsParsedAndCeilingCannotSitBelowBase() {
        assertThat(PersonalizedLimitService.baseline(2, "250000,600000,120000", FALLBACK))
                .isEqualTo(new PersonalizedLimitService.TierBaseline(250_000L, 600_000L, 120_000L));
        assertThatThrownBy(() -> PersonalizedLimitService.baseline(2, "250000,100000,120000", FALLBACK))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> PersonalizedLimitService.baseline(2, "abc", FALLBACK))
                .isInstanceOf(IllegalStateException.class);
    }
}
