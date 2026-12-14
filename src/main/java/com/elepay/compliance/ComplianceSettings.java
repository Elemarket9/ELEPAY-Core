package com.elepay.compliance;

import com.elepay.common.SettingDefinition;
import com.elepay.common.SettingDefinitions;
import java.math.BigDecimal;
import java.util.List;
import org.springframework.stereotype.Component;

/** AML, screening, retention and alert-priority rules, set by compliance in the console (maker-checker). */
@Component
public class ComplianceSettings implements SettingDefinitions {
    private static final String AML = "AML monitoring";
    private static final String STRUCTURING = "AML structuring";
    private static final String SCREENING = "Name screening";
    private static final String RETENTION = "Record retention";
    private static final String ALERTS = "Compliance alerts";

    public static final SettingDefinition DORMANCY_DAYS = SettingDefinition.whole("compliance.aml.dormancy_days", AML,
            "Dormancy period", "Days without activity after which an account counts as dormant.", "days", 180, 1, 3650);
    public static final SettingDefinition DORMANCY_MIN_AMOUNT = SettingDefinition.amount(
            "compliance.aml.dormancy_min_amount", AML, "Dormant reactivation alert",
            "Smallest movement on a reactivated dormant account that raises an AML case.", 1_000_000, 0, 100_000_000_000L);
    public static final SettingDefinition VELOCITY_SPIKE_MULTIPLIER = SettingDefinition.whole(
            "compliance.aml.velocity_spike_multiplier", AML, "Velocity spike",
            "Activity this many times the customer's normal level raises an AML case.", "factor", 4, 1, 100);
    public static final SettingDefinition RAPID_MOVEMENT_WINDOW = SettingDefinition.whole(
            "compliance.aml.rapid_movement_window_minutes", AML, "Rapid pass-through window",
            "Money received and sent on within this many minutes counts as rapid movement.", "minutes", 15, 1, 1440);
    public static final SettingDefinition RAPID_MOVEMENT_RATIO = SettingDefinition.ratio(
            "compliance.aml.rapid_movement_ratio", AML, "Rapid pass-through share",
            "Share of received money sent on within the window that raises an AML case (0.8 = 80%).", "0.80", "0.01", "1");
    public static final SettingDefinition VELOCITY_FLOOR = SettingDefinition.amount(
            "compliance.monitor.velocity_floor", AML, "Monitoring floor",
            "Transactions below this amount are not run through velocity monitoring.", 500_000, 0, 100_000_000_000L);

    public static final SettingDefinition STRUCTURING_THRESHOLD = SettingDefinition.amount(
            "compliance.structuring.reporting_threshold", STRUCTURING, "Reporting threshold",
            "The amount structuring tries to stay under (the cash-transaction reporting threshold).", 2_000_000, 1,
            100_000_000_000L);
    public static final SettingDefinition STRUCTURING_WINDOW_HOURS = SettingDefinition.whole(
            "compliance.structuring.rolling_window_hours", STRUCTURING, "Structuring window",
            "Hours over which split transactions are added up.", "hours", 24, 1, 720);
    public static final SettingDefinition SMURF_RATIO_MIN = new SettingDefinition(
            "compliance.structuring.smurf_ratio_min", STRUCTURING, "Just-below band: lower edge",
            "Transactions from this share of the threshold upwards count as just below it (0.7 = 70%).", "ratio", "0.70",
            SettingDefinition.and(SettingDefinition.decimalBetween("0.01", "1"),
                    notAbove("compliance.structuring.smurf_ratio_max", "the upper edge")));
    public static final SettingDefinition SMURF_RATIO_MAX = new SettingDefinition(
            "compliance.structuring.smurf_ratio_max", STRUCTURING, "Just-below band: upper edge",
            "Transactions up to this share of the threshold count as just below it (0.99 = 99%).", "ratio", "0.99",
            SettingDefinition.and(SettingDefinition.decimalBetween("0.01", "1"),
                    notBelow("compliance.structuring.smurf_ratio_min", "the lower edge")));
    public static final SettingDefinition STRUCTURING_MIN_COUNT = SettingDefinition.whole(
            "compliance.structuring.min_txn_count", STRUCTURING, "Structuring minimum count",
            "Fewest just-below transactions in the window that raise a structuring case.", "count", 3, 2, 1000);

    public static final SettingDefinition PEP_MATCH = SettingDefinition.ratio("compliance.pep.match_threshold", SCREENING,
            "PEP match score", "Name similarity (0 to 1) at which a customer is treated as a likely PEP match.",
            "0.85", "0.5", "1");
    public static final SettingDefinition PEP_SECONDARY = SettingDefinition.ratio("compliance.pep.secondary_threshold",
            SCREENING, "PEP sound-alike score",
            "Lower similarity accepted when the names also sound alike (Soundex).", "0.70", "0.3", "1");
    public static final SettingDefinition SANCTIONS_MATCH = SettingDefinition.ratio(
            "compliance.sanctions.match_threshold", SCREENING, "Sanctions match score",
            "Name similarity (0 to 1) at which a name is treated as a likely sanctions-list match.", "0.85", "0.5", "1");
    public static final SettingDefinition SANCTIONS_SECONDARY = SettingDefinition.ratio(
            "compliance.sanctions.secondary_threshold", SCREENING, "Sanctions sound-alike score",
            "Lower similarity accepted when the names also sound alike (Soundex).", "0.70", "0.3", "1");

    public static final SettingDefinition RETAIN_TRANSACTIONS = retention("transaction", "Transaction records",
            "Anti-Money Laundering Act, 2020 (Act 1044) and BoG directives", 60);
    public static final SettingDefinition RETAIN_KYC = retention("kyc", "KYC identification",
            "Payment Systems and Services Act (Act 987)", 60);
    public static final SettingDefinition RETAIN_TAX = retention("tax", "Tax invoices",
            "Revenue Administration Act, 2016 (Act 915)", 72);
    public static final SettingDefinition RETAIN_OPERATIONAL = retention("operational_log", "Operational logs",
            "Data Protection Act, 2012 (Act 843)", 12);

    public static final SettingDefinition ALERT_CRITICAL_EXPOSURE = exposure("critical", 10_000_000, null, "high");
    public static final SettingDefinition ALERT_HIGH_EXPOSURE = exposure("high", 2_000_000, "critical", "medium");
    public static final SettingDefinition ALERT_MEDIUM_EXPOSURE = exposure("medium", 500_000, "high", null);
    public static final SettingDefinition ALERT_CRITICAL_SCORE = score("critical", "75", null, "high");
    public static final SettingDefinition ALERT_HIGH_SCORE = score("high", "55", "critical", "medium");
    public static final SettingDefinition ALERT_MEDIUM_SCORE = score("medium", "35", "high", null);

    @Override
    public List<SettingDefinition> settings() {
        return List.of(DORMANCY_DAYS, DORMANCY_MIN_AMOUNT, VELOCITY_SPIKE_MULTIPLIER, RAPID_MOVEMENT_WINDOW,
                RAPID_MOVEMENT_RATIO, VELOCITY_FLOOR, STRUCTURING_THRESHOLD, STRUCTURING_WINDOW_HOURS, SMURF_RATIO_MIN,
                SMURF_RATIO_MAX, STRUCTURING_MIN_COUNT, PEP_MATCH, PEP_SECONDARY, SANCTIONS_MATCH, SANCTIONS_SECONDARY,
                RETAIN_TRANSACTIONS, RETAIN_KYC, RETAIN_TAX, RETAIN_OPERATIONAL, ALERT_CRITICAL_EXPOSURE,
                ALERT_HIGH_EXPOSURE, ALERT_MEDIUM_EXPOSURE, ALERT_CRITICAL_SCORE, ALERT_HIGH_SCORE, ALERT_MEDIUM_SCORE);
    }

    private static SettingDefinition retention(String key, String what, String law, long months) {
        return SettingDefinition.whole("compliance.retention." + key + "_months", RETENTION, what + " retention",
                "Months " + what.toLowerCase() + " are kept before personal data may be redacted (" + law + ").",
                "months", months, 1, 1200);
    }

    private static SettingDefinition exposure(String level, long dflt, String above, String below) {
        String key = "compliance.alerts." + level + "_exposure";
        return new SettingDefinition(key, ALERTS, cap(level) + " alert exposure",
                "Amount at risk from which an alert is ranked " + level + ".", "pesewas", Long.toString(dflt),
                SettingDefinition.and(SettingDefinition.longBetween(0, 100_000_000_000L),
                        between(above == null ? null : "compliance.alerts." + above + "_exposure",
                                below == null ? null : "compliance.alerts." + below + "_exposure")));
    }

    private static SettingDefinition score(String level, String dflt, String above, String below) {
        String key = "compliance.alerts." + level + "_score";
        return new SettingDefinition(key, ALERTS, cap(level) + " alert score",
                "Risk score (0 to 100) from which an alert is ranked " + level + ".", "score", dflt,
                SettingDefinition.and(SettingDefinition.decimalBetween("0", "100"),
                        between(above == null ? null : "compliance.alerts." + above + "_score",
                                below == null ? null : "compliance.alerts." + below + "_score")));
    }

    /** Keeps critical > high > medium. */
    private static SettingDefinition.Validator between(String aboveKey, String belowKey) {
        return (value, current) -> {
            BigDecimal v = new BigDecimal(value);
            String above = aboveKey == null ? null : current.apply(aboveKey);
            String below = belowKey == null ? null : current.apply(belowKey);
            if (above != null && v.compareTo(new BigDecimal(above)) >= 0) {
                throw new IllegalArgumentException("Must be below " + above + " (the next level up)");
            }
            if (below != null && v.compareTo(new BigDecimal(below)) <= 0) {
                throw new IllegalArgumentException("Must be above " + below + " (the next level down)");
            }
            return value;
        };
    }

    private static SettingDefinition.Validator notAbove(String otherKey, String name) {
        return (value, current) -> {
            String other = current.apply(otherKey);
            if (other != null && new BigDecimal(value).compareTo(new BigDecimal(other)) > 0) {
                throw new IllegalArgumentException("Must not be above " + other + " (" + name + ")");
            }
            return value;
        };
    }

    private static SettingDefinition.Validator notBelow(String otherKey, String name) {
        return (value, current) -> {
            String other = current.apply(otherKey);
            if (other != null && new BigDecimal(value).compareTo(new BigDecimal(other)) < 0) {
                throw new IllegalArgumentException("Must not be below " + other + " (" + name + ")");
            }
            return value;
        };
    }

    private static String cap(String s) {
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
