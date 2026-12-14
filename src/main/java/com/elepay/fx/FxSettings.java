package com.elepay.fx;

import com.elepay.common.SettingDefinition;
import com.elepay.common.SettingDefinitions;
import java.util.List;
import org.springframework.stereotype.Component;

/** FX exposure and rate tolerances, set by treasury in the console. */
@Component
public class FxSettings implements SettingDefinitions {
    private static final String AREA = "FX";

    public static final SettingDefinition BREACH_TARGET_PCT = SettingDefinition.whole("fx.exposure.breach_target_pct", AREA,
            "Hedge back to", "After a breach, hedge until the open position is this share of the limit.", "percent", 80, 1, 100);
    public static final SettingDefinition WARNING_HEDGE_PCT = SettingDefinition.whole("fx.exposure.warning_hedge_pct", AREA,
            "Hedge at warning", "Share of the open position to hedge when the warning level is reached.", "percent", 20, 1, 100);
    public static final SettingDefinition OUTLIER_THRESHOLD = SettingDefinition.ratio("fx.rate.outlier_threshold", AREA,
            "Rate outlier", "Quotes this far from the median are ignored (0.02 = 2%).", "0.0200", "0.0001", "0.5");
    public static final SettingDefinition MAX_AGE_MINUTES = SettingDefinition.whole("fx.rate.max_age_minutes", AREA,
            "Oldest quote used", "Quotes older than this are left out of the blended rate.", "minutes", 15, 1, 1440);
    public static final SettingDefinition TTL_MINUTES = SettingDefinition.whole("fx.rate.ttl_minutes", AREA,
            "Rate validity", "How long a published blended rate stays valid.", "minutes", 30, 1, 1440);

    @Override
    public List<SettingDefinition> settings() {
        return List.of(BREACH_TARGET_PCT, WARNING_HEDGE_PCT, OUTLIER_THRESHOLD, MAX_AGE_MINUTES, TTL_MINUTES);
    }
}
