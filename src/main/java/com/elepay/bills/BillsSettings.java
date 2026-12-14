package com.elepay.bills;

import com.elepay.common.SettingDefinition;
import com.elepay.common.SettingDefinitions;
import java.util.List;
import org.springframework.stereotype.Component;

/** ECG prepaid tariffs and levies. PURC changes them, so operations update them in the console. */
@Component
public class BillsSettings implements SettingDefinitions {
    private static final String AREA = "Bills: ECG prepaid";

    public static final SettingDefinition MIN_RECHARGE = SettingDefinition.amount("bills.ecg.min_recharge", AREA,
            "Smallest recharge", "Smallest ECG prepaid purchase.", 1000, 1, 100_000_000);
    public static final SettingDefinition STREET_LIGHT_LEVY = SettingDefinition.whole("bills.ecg.street_light_levy_pct", AREA,
            "Street-light levy", "Levy added to each purchase.", "percent", 3, 0, 100);
    public static final SettingDefinition ELECTRIFICATION_LEVY = SettingDefinition.whole(
            "bills.ecg.electrification_levy_pct", AREA, "National electrification levy", "Levy added to each purchase.",
            "percent", 2, 0, 100);
    public static final SettingDefinition RATE_LIFELINE = SettingDefinition.amount("bills.ecg.rate.residential_lifeline", AREA,
            "Residential lifeline rate", "Price per kWh for lifeline residential customers.", 65, 1, 1_000_000);
    public static final SettingDefinition RATE_STANDARD = SettingDefinition.amount("bills.ecg.rate.residential_standard", AREA,
            "Residential rate", "Price per kWh for standard residential customers.", 125, 1, 1_000_000);
    public static final SettingDefinition RATE_COMMERCIAL = SettingDefinition.amount("bills.ecg.rate.commercial", AREA,
            "Commercial rate", "Price per kWh for commercial customers.", 180, 1, 1_000_000);

    @Override
    public List<SettingDefinition> settings() {
        return List.of(MIN_RECHARGE, STREET_LIGHT_LEVY, ELECTRIFICATION_LEVY, RATE_LIFELINE, RATE_STANDARD, RATE_COMMERCIAL);
    }
}
