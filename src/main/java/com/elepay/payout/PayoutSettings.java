package com.elepay.payout;

import com.elepay.common.SettingDefinition;
import com.elepay.common.SettingDefinitions;
import java.util.List;
import org.springframework.stereotype.Component;

/** Payout risk appetite and settlement timing, set by finance and risk in the console. */
@Component
public class PayoutSettings implements SettingDefinitions {
    private static final String AREA = "Payouts";

    public static final SettingDefinition VELOCITY_HOURLY = SettingDefinition.amount("payouts.velocity.default_hourly_ceiling",
            AREA, "Platform payouts per hour", "Most the platform pays out in an hour before payouts freeze, unless a "
                    + "merchant has its own ceiling.", 50_000_000_000L, 1, 100_000_000_000_000L);
    public static final SettingDefinition VELOCITY_DAILY = SettingDefinition.amount("payouts.velocity.default_daily_ceiling",
            AREA, "Platform payouts per day", "Most the platform pays out in a day before payouts freeze, unless a "
                    + "merchant has its own ceiling.", 200_000_000_000L, 1, 100_000_000_000_000L);
    public static final SettingDefinition VELOCITY_MAX_SINGLE = SettingDefinition.amount(
            "payouts.velocity.default_max_single", AREA, "Largest single payout",
            "Largest one payout may be without its own ceiling.", 10_000_000_000L, 1, 100_000_000_000_000L);
    public static final SettingDefinition VELOCITY_AUTO_FREEZE = SettingDefinition.flag("payouts.velocity.default_auto_freeze",
            AREA, "Freeze payouts on breach", "Freeze payouts automatically when a ceiling is breached (true/false).", true);
    public static final SettingDefinition LARGE_PAYOUT = SettingDefinition.amount("payouts.large_payout_threshold", AREA,
            "Large payout approval", "Payouts at or above this amount need a second administrator's approval.", 5_000_000,
            1, 100_000_000_000_000L);
    public static final SettingDefinition MAX_HOLD_DAYS = SettingDefinition.whole("settlement.max_hold_days", AREA,
            "Settlement overdue after", "Days settled merchant money may wait before an overdue alert; match the merchant SLA.",
            "days", 3, 1, 365);

    @Override
    public List<SettingDefinition> settings() {
        return List.of(VELOCITY_HOURLY, VELOCITY_DAILY, VELOCITY_MAX_SINGLE, VELOCITY_AUTO_FREEZE, LARGE_PAYOUT, MAX_HOLD_DAYS);
    }
}
