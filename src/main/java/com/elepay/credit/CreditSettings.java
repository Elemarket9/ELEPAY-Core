package com.elepay.credit;

import com.elepay.common.SettingDefinition;
import com.elepay.common.SettingDefinitions;
import java.util.List;
import org.springframework.stereotype.Component;

/** Merchant cash-advance underwriting and earned-wage-access rules, set by credit in the console. */
@Component
public class CreditSettings implements SettingDefinitions {
    private static final String UW = "Credit: underwriting";
    private static final String EWA = "Credit: earned wage access";

    public static final SettingDefinition MIN_OPERATING_DAYS = SettingDefinition.whole("credit.underwriting.min_operating_days",
            UW, "Minimum trading history", "Days a merchant must have traded before an advance is offered.", "days", 60, 0, 3650);
    public static final SettingDefinition MIN_MONTHLY_TURNOVER = SettingDefinition.amount(
            "credit.underwriting.min_monthly_turnover", UW, "Minimum monthly turnover",
            "Smallest average monthly sales for an advance.", 50_000, 0, 100_000_000_000L);
    public static final SettingDefinition MAX_REFUND_RATE = SettingDefinition.bps("credit.underwriting.max_refund_rate_bps",
            UW, "Highest refund rate", "Merchants refunding more than this share of sales get no advance.", 800, 10_000);
    public static final SettingDefinition CAPACITY_RATIO = SettingDefinition.ratio(
            "credit.underwriting.capacity_turnover_ratio", UW, "Advance size",
            "Largest advance as a share of monthly turnover (0.35 = 35%).", "0.35", "0.01", "5");
    public static final SettingDefinition FACTOR_RATE = SettingDefinition.decimal("credit.underwriting.base_factor_rate", UW,
            "Factor rate", "Total repayable per cedi advanced before risk pricing (1.1 = 10% cost).", "factor", "1.10", "1", "3");

    public static final SettingDefinition EWA_MIN_DAYS = SettingDefinition.whole("credit.ewa.min_days_worked", EWA,
            "Minimum days worked", "Days worked in the pay period before a worker can draw earned wages.", "days", 5, 0, 31);
    public static final SettingDefinition EWA_DEFAULT_RATIO = new SettingDefinition("credit.ewa.default_advance_ratio", EWA,
            "Usual advance share", "Share of earned wages normally available early (0.5 = 50%).", "ratio", "0.50",
            SettingDefinition.and(SettingDefinition.decimalBetween("0.01", "1"),
                    SettingDefinition.notAbove("credit.ewa.max_advance_ratio", "the maximum share")));
    public static final SettingDefinition EWA_MAX_RATIO = new SettingDefinition("credit.ewa.max_advance_ratio", EWA,
            "Maximum advance share", "Most of earned wages ever available early (0.8 = 80%).", "ratio", "0.80",
            SettingDefinition.and(SettingDefinition.decimalBetween("0.01", "1"),
                    SettingDefinition.notBelow("credit.ewa.default_advance_ratio", "the usual share")));
    public static final SettingDefinition EWA_MIN_ADVANCE = SettingDefinition.amount("credit.ewa.min_advance", EWA,
            "Smallest advance", "Smallest earned-wage advance a worker can take.", 5_000, 0, 100_000_000);
    public static final SettingDefinition LIMIT_COOLDOWN_HOURS = SettingDefinition.whole(
            "credit.dynamic_limit.expansion_cooldown_hours", UW, "Limit increase cooldown",
            "Hours between automatic credit-limit increases for the same merchant.", "hours", 24, 0, 8760);

    @Override
    public List<SettingDefinition> settings() {
        return List.of(MIN_OPERATING_DAYS, MIN_MONTHLY_TURNOVER, MAX_REFUND_RATE, CAPACITY_RATIO, FACTOR_RATE,
                EWA_MIN_DAYS, EWA_DEFAULT_RATIO, EWA_MAX_RATIO, EWA_MIN_ADVANCE, LIMIT_COOLDOWN_HOURS);
    }
}
