package com.elepay.agents;

import com.elepay.common.SettingDefinition;
import com.elepay.common.SettingDefinitions;
import java.util.List;
import org.springframework.stereotype.Component;

/** Agent transaction limits per agent tier, set in the console. */
@Component
public class AgentSettings implements SettingDefinitions {
    private static final String AREA = "Agents";

    public static final SettingDefinition TIER1_SINGLE = single(1, 100_000);
    public static final SettingDefinition TIER1_DAILY = daily(1, 1_000_000);
    public static final SettingDefinition TIER2_SINGLE = single(2, 500_000);
    public static final SettingDefinition TIER2_DAILY = daily(2, 5_000_000);
    public static final SettingDefinition TIER3_SINGLE = single(3, 2_000_000);
    public static final SettingDefinition TIER3_DAILY = daily(3, 20_000_000);

    @Override
    public List<SettingDefinition> settings() {
        return List.of(TIER1_SINGLE, TIER1_DAILY, TIER2_SINGLE, TIER2_DAILY, TIER3_SINGLE, TIER3_DAILY);
    }

    private static SettingDefinition single(int tier, long dflt) {
        return new SettingDefinition("agents.tier" + tier + ".max_single", AREA, "Tier " + tier + " agent: per transaction",
                "Largest single cash-in or cash-out a tier " + tier + " agent may handle.", "pesewas", Long.toString(dflt),
                SettingDefinition.and(SettingDefinition.longBetween(1, 100_000_000_000L),
                        SettingDefinition.notAbove("agents.tier" + tier + ".daily_limit", "the daily limit")));
    }

    private static SettingDefinition daily(int tier, long dflt) {
        return new SettingDefinition("agents.tier" + tier + ".daily_limit", AREA, "Tier " + tier + " agent: per day",
                "Most a tier " + tier + " agent may handle in a day.", "pesewas", Long.toString(dflt),
                SettingDefinition.and(SettingDefinition.longBetween(1, 1_000_000_000_000L),
                        SettingDefinition.notBelow("agents.tier" + tier + ".max_single", "the per-transaction limit")));
    }
}
