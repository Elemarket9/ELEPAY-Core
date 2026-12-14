package com.elepay.risk;

import com.elepay.common.SettingDefinition;
import com.elepay.common.SettingDefinitions;
import java.math.BigDecimal;
import java.util.List;
import org.springframework.stereotype.Component;

/** Risk thresholds the fraud and compliance team tunes in the console (Settings → Risk). */
@Component
public class RiskSettings implements SettingDefinitions {
    private static final String AREA = "Risk";

    public static final SettingDefinition SURGE_CRITICAL_FACTOR = new SettingDefinition(
            "risk.merchant.surge.critical_factor", AREA, "Critical volume surge",
            "24-hour volume as a multiple of the merchant's 30-day daily average that scores as a critical surge. "
                    + "Must be at least the moderate surge.",
            "factor", "5.0", SettingDefinition.and(SettingDefinition.decimalBetween("1", "1000"),
                    atLeast("risk.merchant.surge.moderate_factor", "the moderate surge")));
    public static final SettingDefinition SURGE_CRITICAL_MIN_VOLUME = new SettingDefinition(
            "risk.merchant.surge.critical_min_volume", AREA, "Critical surge minimum volume",
            "24-hour volume below which a critical surge is ignored.", "pesewas", "100000",
            SettingDefinition.longBetween(0, 100_000_000_000L));
    public static final SettingDefinition SURGE_MODERATE_FACTOR = new SettingDefinition(
            "risk.merchant.surge.moderate_factor", AREA, "Moderate volume surge",
            "24-hour volume as a multiple of the 30-day daily average that scores as a moderate surge. "
                    + "Must not exceed the critical surge.",
            "factor", "3.0", SettingDefinition.and(SettingDefinition.decimalBetween("1", "1000"),
                    atMost("risk.merchant.surge.critical_factor", "the critical surge")));
    public static final SettingDefinition SURGE_MODERATE_MIN_VOLUME = new SettingDefinition(
            "risk.merchant.surge.moderate_min_volume", AREA, "Moderate surge minimum volume",
            "24-hour volume below which a moderate surge is ignored.", "pesewas", "50000",
            SettingDefinition.longBetween(0, 100_000_000_000L));
    public static final SettingDefinition FUNNEL_MIN_IN_DEGREE = new SettingDefinition(
            "risk.mule.funnel.min_in_degree", AREA, "Mule funnel: minimum senders",
            "Distinct senders into one account before the funnel pattern is considered.", "count", "4",
            SettingDefinition.longBetween(2, 10_000));
    public static final SettingDefinition FUNNEL_MAX_OUT_DEGREE = new SettingDefinition(
            "risk.mule.funnel.max_out_degree", AREA, "Mule funnel: maximum recipients",
            "At most this many distinct recipients for the funnel pattern to match.", "count", "2",
            SettingDefinition.longBetween(1, 10_000));
    public static final SettingDefinition FUNNEL_MIN_OUTFLOW = new SettingDefinition(
            "risk.mule.funnel.min_outflow", AREA, "Mule funnel: minimum outflow",
            "Outflow below which the funnel pattern is ignored.", "pesewas", "50000",
            SettingDefinition.longBetween(0, 100_000_000_000L));

    @Override
    public List<SettingDefinition> settings() {
        return List.of(SURGE_CRITICAL_FACTOR, SURGE_CRITICAL_MIN_VOLUME, SURGE_MODERATE_FACTOR,
                SURGE_MODERATE_MIN_VOLUME, FUNNEL_MIN_IN_DEGREE, FUNNEL_MAX_OUT_DEGREE, FUNNEL_MIN_OUTFLOW);
    }

    private static SettingDefinition.Validator atLeast(String otherKey, String name) {
        return (value, current) -> {
            String other = current.apply(otherKey);
            if (other != null && new BigDecimal(value).compareTo(new BigDecimal(other)) < 0) {
                throw new IllegalArgumentException("Must be at least " + other + " (" + name + ")");
            }
            return value;
        };
    }

    private static SettingDefinition.Validator atMost(String otherKey, String name) {
        return (value, current) -> {
            String other = current.apply(otherKey);
            if (other != null && new BigDecimal(value).compareTo(new BigDecimal(other)) > 0) {
                throw new IllegalArgumentException("Must be at most " + other + " (" + name + ")");
            }
            return value;
        };
    }
}
