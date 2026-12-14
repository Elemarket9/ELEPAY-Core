package com.elepay.enterprise.accounts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class TierLimitConfigTest {

    @Test
    void blankKeepsTheBuiltInTierDefaults() {
        assertThat(EnterpriseManagedAccountService.tierLimits(3, ""))
                .containsExactly(5_000_000L, 2_000_000L, 20_000_000L, 2_000_000L);
    }

    @Test
    void configuredLimitsAreParsedAndValidated() {
        assertThat(EnterpriseManagedAccountService.tierLimits(1, "200000, 150000, 2000000, 50000"))
                .containsExactly(200_000L, 150_000L, 2_000_000L, 50_000L);
        assertThatThrownBy(() -> EnterpriseManagedAccountService.tierLimits(1, "1,2,3"))
                .isInstanceOf(IllegalStateException.class);
        // per-transaction above daily is refused
        assertThatThrownBy(() -> EnterpriseManagedAccountService.tierLimits(1, "100000,100000,1000000,200000"))
                .isInstanceOf(IllegalStateException.class);
    }
}
