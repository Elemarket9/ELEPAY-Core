package com.elepay.rails;

import com.elepay.common.SettingDefinition;
import com.elepay.common.SettingDefinitions;
import java.util.List;
import org.springframework.stereotype.Component;

/** Generic routing limits and treasury settings. */
@Component
public class RailSettings implements SettingDefinitions {
    private static final String ROUTING = "Rail routing";
    private static final String TREASURY = "Treasury";

    public static final SettingDefinition ROUTE_COST_CARD = SettingDefinition.bps("rails.routing.cost_bps.card", ROUTING,
            "Assumed card cost", "Cost the router assumes for cards when choosing a rail.", 150, 10_000);
    public static final SettingDefinition ROUTE_MAX_AMOUNT = SettingDefinition.amount("rails.routing.max_amount", ROUTING,
            "Largest routable amount", "Routing requests above this amount are refused.", 10_000_000_000_000L, 1,
            Long.MAX_VALUE / 2);

    public static final SettingDefinition SWEEP_CLAWBACK_BUFFER = SettingDefinition.amount(
            "treasury.revenue_sweep.clawback_buffer", TREASURY, "Revenue sweep clawback buffer",
            "Earned revenue held back from each sweep to the operating account to cover refunds and chargebacks.",
            500_000, 0, 100_000_000_000L);

    @Override
    public List<SettingDefinition> settings() {
        return List.of(ROUTE_COST_CARD, ROUTE_MAX_AMOUNT, SWEEP_CLAWBACK_BUFFER);
    }
}
