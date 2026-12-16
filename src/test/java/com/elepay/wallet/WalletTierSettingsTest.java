package com.elepay.wallet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.common.SettingValues;
import java.util.Map;
import org.junit.jupiter.api.Test;

class WalletTierSettingsTest {
    @Test
    void consoleAndEnforcementUseTheSameLimits() {
        var daily = new WalletSettings().settings().stream()
                .filter(setting -> setting.key().equals("wallet.kyc.2.daily")).findFirst().orElseThrow();
        var values = SettingValues.fixed(Map.of(daily, 42_000));
        var tier = WalletSettings.tier(2, values);
        assertThat(tier.dailyLimit()).isEqualTo(42_000L);
        assertThat(WalletSettings.tiers(values)).containsExactly(
                TransferLimits.TierLimit.TIER_1, tier, TransferLimits.TierLimit.TIER_3);
        assertThat(WalletSettings.tier(2, SettingValues.DEFAULTS)).isEqualTo(TransferLimits.TierLimit.TIER_2);
    }

    @Test
    void operatorsCannotDisableOrRaiseTierCeilings() {
        var caps = new WalletSettings().settings().stream()
                .filter(setting -> setting.key().startsWith("wallet.kyc.")).toList();
        assertThat(caps).hasSize(9);
        for (var cap : caps) {
            long ceiling = Long.parseLong(cap.defaultValue());
            assertThatThrownBy(() -> SettingValues.fixed(Map.of(cap, ceiling + 1)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> SettingValues.fixed(Map.of(cap, 0)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
