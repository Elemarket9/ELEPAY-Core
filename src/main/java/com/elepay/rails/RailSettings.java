package com.elepay.rails;

import com.elepay.common.SettingDefinition;
import com.elepay.common.SettingDefinitions;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Partner fees and routing economics, set by finance in the console (Settings → Rail fees). The amounts are
 * what each partner charges ELEPAY under contract; the routing costs are what the router assumes when choosing
 * a rail before live cost data exists.
 */
@Component
public class RailSettings implements SettingDefinitions {
    private static final String FEES = "Rail fees";
    private static final String ROUTING = "Rail routing";
    private static final String TREASURY = "Treasury";

    public static final SettingDefinition MTN_FEE_BPS = SettingDefinition.bps("rails.mtn.fee_bps", FEES,
            "MTN MoMo fee", "Percentage fee MTN charges per transaction.", 100, 10_000);
    public static final SettingDefinition MTN_FEE_CAP = SettingDefinition.amount("rails.mtn.fee_cap", FEES,
            "MTN MoMo fee cap", "Most MTN charges per transaction; 0 means no cap.", 1000, 0, 100_000_000);
    public static final SettingDefinition TELECEL_FEE_BPS = SettingDefinition.bps("rails.telecel.fee_bps", FEES,
            "Telecel Cash fee", "Percentage fee Telecel charges per transaction.", 75, 10_000);
    public static final SettingDefinition TELECEL_FEE_CAP = SettingDefinition.amount("rails.telecel.fee_cap", FEES,
            "Telecel Cash fee cap", "Most Telecel charges per transaction; 0 means no cap.", 750, 0, 100_000_000);
    public static final SettingDefinition AIRTELTIGO_FEE_BPS = SettingDefinition.bps("rails.airteltigo.fee_bps", FEES,
            "AirtelTigo Money fee", "Percentage fee AirtelTigo charges per transaction.", 50, 10_000);
    public static final SettingDefinition AIRTELTIGO_FEE_CAP = SettingDefinition.amount("rails.airteltigo.fee_cap", FEES,
            "AirtelTigo Money fee cap", "Most AirtelTigo charges per transaction; 0 means no cap.", 500, 0, 100_000_000);
    public static final SettingDefinition GHIPSS_FLAT_FEE = SettingDefinition.amount("rails.ghipss.flat_fee", FEES,
            "GhIPSS instant pay fee", "Flat fee GhIPSS charges per transaction.", GhipssInstantPayRail.FLAT_FEE_PESEWAS,
            0, 100_000_000);

    public static final SettingDefinition ROUTE_COST_MTN = SettingDefinition.bps("rails.routing.cost_bps.mtn", ROUTING,
            "Assumed MTN cost", "Cost the router assumes for MTN when choosing a rail.", 100, 10_000);
    public static final SettingDefinition ROUTE_COST_TELECEL = SettingDefinition.bps("rails.routing.cost_bps.telecel",
            ROUTING, "Assumed Telecel cost", "Cost the router assumes for Telecel when choosing a rail.", 75, 10_000);
    public static final SettingDefinition ROUTE_COST_AIRTELTIGO = SettingDefinition.bps("rails.routing.cost_bps.airteltigo",
            ROUTING, "Assumed AirtelTigo cost", "Cost the router assumes for AirtelTigo when choosing a rail.", 50, 10_000);
    public static final SettingDefinition ROUTE_COST_CARD = SettingDefinition.bps("rails.routing.cost_bps.card", ROUTING,
            "Assumed card cost", "Cost the router assumes for cards when choosing a rail.", 150, 10_000);
    public static final SettingDefinition ROUTE_COST_GHIPSS = SettingDefinition.amount("rails.routing.cost_fixed.ghipss",
            ROUTING, "Assumed GhIPSS cost", "Flat cost the router assumes for GhIPSS when choosing a rail.", 50, 0,
            100_000_000);
    public static final SettingDefinition ROUTE_MAX_AMOUNT = SettingDefinition.amount("rails.routing.max_amount", ROUTING,
            "Largest routable amount", "Routing requests above this amount are refused.", 10_000_000_000_000L, 1,
            Long.MAX_VALUE / 2);

    public static final SettingDefinition SWEEP_CLAWBACK_BUFFER = SettingDefinition.amount(
            "treasury.revenue_sweep.clawback_buffer", TREASURY, "Revenue sweep clawback buffer",
            "Earned revenue held back from each sweep to the operating account to cover refunds and chargebacks.",
            500_000, 0, 100_000_000_000L);

    @Override
    public List<SettingDefinition> settings() {
        return List.of(MTN_FEE_BPS, MTN_FEE_CAP, TELECEL_FEE_BPS, TELECEL_FEE_CAP, AIRTELTIGO_FEE_BPS, AIRTELTIGO_FEE_CAP,
                GHIPSS_FLAT_FEE, ROUTE_COST_MTN, ROUTE_COST_TELECEL, ROUTE_COST_AIRTELTIGO, ROUTE_COST_CARD,
                ROUTE_COST_GHIPSS, ROUTE_MAX_AMOUNT, SWEEP_CLAWBACK_BUFFER);
    }
}
