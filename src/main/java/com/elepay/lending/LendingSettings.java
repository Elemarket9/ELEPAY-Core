package com.elepay.lending;

import com.elepay.common.SettingDefinition;
import com.elepay.common.SettingDefinitions;
import java.util.List;
import org.springframework.stereotype.Component;

/** Loan scorecard bands and delinquency stages, set by credit in the console. */
@Component
public class LendingSettings implements SettingDefinitions {
    private static final String AREA = "Lending";

    public static final SettingDefinition LOW_RISK_MIN = band("low", 700, null, "medium");
    public static final SettingDefinition MEDIUM_RISK_MIN = band("medium", 600, "low", "high");
    public static final SettingDefinition HIGH_RISK_MIN = band("high", 500, "medium", null);
    public static final SettingDefinition MEDIUM_APPROVAL_PCT = SettingDefinition.whole(
            "lending.scorecard.medium_risk_approval_pct", AREA, "Medium-risk amount approved",
            "Share of the requested amount offered to medium-risk applicants.", "percent", 85, 1, 100);
    public static final SettingDefinition HIGH_APPROVAL_PCT = SettingDefinition.whole(
            "lending.scorecard.high_risk_approval_pct", AREA, "High-risk amount approved",
            "Share of the requested amount offered to high-risk applicants.", "percent", 60, 1, 100);
    public static final SettingDefinition GRACE_DAYS = new SettingDefinition("lending.delinquency.grace_days", AREA,
            "Grace period", "Days past due before a loan counts as delinquent.", "days", "7",
            SettingDefinition.and(SettingDefinition.longBetween(0, 365),
                    SettingDefinition.below("lending.delinquency.default_days", "the default point")));
    public static final SettingDefinition DEFAULT_DAYS = new SettingDefinition("lending.delinquency.default_days", AREA,
            "Default point", "Days past due at which a loan is in default.", "days", "90",
            SettingDefinition.and(SettingDefinition.longBetween(1, 3650),
                    SettingDefinition.above("lending.delinquency.grace_days", "the grace period")));

    @Override
    public List<SettingDefinition> settings() {
        return List.of(LOW_RISK_MIN, MEDIUM_RISK_MIN, HIGH_RISK_MIN, MEDIUM_APPROVAL_PCT, HIGH_APPROVAL_PCT, GRACE_DAYS,
                DEFAULT_DAYS);
    }

    private static SettingDefinition band(String level, long dflt, String above, String below) {
        SettingDefinition.Validator v = SettingDefinition.longBetween(1, 1000);
        if (above != null) v = SettingDefinition.and(v, SettingDefinition.below(
                "lending.scorecard." + above + "_risk_min_score", "the " + above + "-risk band"));
        if (below != null) v = SettingDefinition.and(v, SettingDefinition.above(
                "lending.scorecard." + below + "_risk_min_score", "the " + below + "-risk band"));
        return new SettingDefinition("lending.scorecard." + level + "_risk_min_score", AREA,
                Character.toUpperCase(level.charAt(0)) + level.substring(1) + "-risk minimum score",
                "Lowest credit score in the " + level + "-risk band.", "score", Long.toString(dflt), v);
    }
}
