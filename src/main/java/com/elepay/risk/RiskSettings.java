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

    private static final String ATO = "Risk: account takeover";
    private static final String MERCHANT = "Risk: merchants";
    private static final String MULE = "Risk: mule accounts";
    private static final String RULES = "Risk: transaction rules";
    private static final String SIM = "Risk: SIM swap";
    private static final String VELOCITY = "Risk: velocity";

    public static final SettingDefinition ATO_REJECT = score("risk.ato.reject_score", ATO, "Takeover: block",
            "Account-takeover score at which the action is blocked.", 75, null, "risk.ato.step_up_score");
    public static final SettingDefinition ATO_STEP_UP = score("risk.ato.step_up_score", ATO, "Takeover: step-up",
            "Account-takeover score at which extra verification is required.", 50, "risk.ato.reject_score",
            "risk.ato.review_score");
    public static final SettingDefinition ATO_REVIEW = score("risk.ato.review_score", ATO, "Takeover: review",
            "Account-takeover score at which the action is queued for review.", 25, "risk.ato.step_up_score", null);
    public static final SettingDefinition GEO_MAX_ACCURACY = SettingDefinition.whole("risk.geo.max_accuracy_radius_meters",
            ATO, "Location accuracy limit", "Device locations less precise than this are ignored for impossible-travel checks.",
            "metres", 50_000, 1, 1_000_000);

    public static final SettingDefinition MERCHANT_CRITICAL_REFUND = new SettingDefinition(
            "risk.merchant.critical_refund_ratio", MERCHANT, "Critical refund rate",
            "Share of sales refunded that scores as critical (0.15 = 15%).", "ratio", "0.15",
            SettingDefinition.and(SettingDefinition.decimalBetween("0", "1"),
                    SettingDefinition.above("risk.merchant.elevated_refund_ratio", "the elevated refund rate")));
    public static final SettingDefinition MERCHANT_ELEVATED_REFUND = new SettingDefinition(
            "risk.merchant.elevated_refund_ratio", MERCHANT, "Elevated refund rate",
            "Share of sales refunded that scores as elevated (0.08 = 8%).", "ratio", "0.08",
            SettingDefinition.and(SettingDefinition.decimalBetween("0", "1"),
                    SettingDefinition.below("risk.merchant.critical_refund_ratio", "the critical refund rate")));
    public static final SettingDefinition MERCHANT_CRITICAL_DISPUTE = new SettingDefinition(
            "risk.merchant.critical_dispute_ratio", MERCHANT, "Critical dispute rate",
            "Share of sales disputed that scores as critical (0.02 = 2%).", "ratio", "0.02",
            SettingDefinition.and(SettingDefinition.decimalBetween("0", "1"),
                    SettingDefinition.above("risk.merchant.elevated_dispute_ratio", "the elevated dispute rate")));
    public static final SettingDefinition MERCHANT_ELEVATED_DISPUTE = new SettingDefinition(
            "risk.merchant.elevated_dispute_ratio", MERCHANT, "Elevated dispute rate",
            "Share of sales disputed that scores as elevated (0.01 = 1%).", "ratio", "0.01",
            SettingDefinition.and(SettingDefinition.decimalBetween("0", "1"),
                    SettingDefinition.below("risk.merchant.critical_dispute_ratio", "the critical dispute rate")));
    public static final SettingDefinition MERCHANT_SUSPENDED = score("risk.merchant.suspended_score", MERCHANT,
            "Merchant: suspend", "Merchant risk score at which the merchant is suspended pending investigation.", 90,
            null, "risk.merchant.probation_score");
    public static final SettingDefinition MERCHANT_PROBATION = score("risk.merchant.probation_score", MERCHANT,
            "Merchant: probation", "Merchant risk score at which the merchant goes on probation.", 76,
            "risk.merchant.suspended_score", "risk.merchant.high_score");
    public static final SettingDefinition MERCHANT_HIGH = score("risk.merchant.high_score", MERCHANT,
            "Merchant: high risk", "Merchant risk score from which the merchant is high risk.", 51,
            "risk.merchant.probation_score", "risk.merchant.medium_score");
    public static final SettingDefinition MERCHANT_MEDIUM = score("risk.merchant.medium_score", MERCHANT,
            "Merchant: medium risk", "Merchant risk score from which the merchant is medium risk.", 26,
            "risk.merchant.high_score", null);

    public static final SettingDefinition MULE_MIN_INFLOW = SettingDefinition.amount("risk.mule.min_inflow", MULE,
            "Mule check: minimum inflow", "Inflow below which drain-ratio checks are skipped.", 100_000, 0,
            100_000_000_000L);
    public static final SettingDefinition MULE_EXTREME_DRAIN = new SettingDefinition("risk.mule.extreme_drain_ratio",
            MULE, "Extreme drain", "Share of inflow sent straight on that scores as extreme (0.95 = 95%).", "ratio", "0.95",
            SettingDefinition.and(SettingDefinition.decimalBetween("0", "1"),
                    SettingDefinition.above("risk.mule.high_drain_ratio", "the high drain level")));
    public static final SettingDefinition MULE_HIGH_DRAIN = new SettingDefinition("risk.mule.high_drain_ratio", MULE,
            "High drain", "Share of inflow sent straight on that scores as high (0.85 = 85%).", "ratio", "0.85",
            SettingDefinition.and(SettingDefinition.decimalBetween("0", "1"),
                    SettingDefinition.below("risk.mule.extreme_drain_ratio", "the extreme drain level")));
    public static final SettingDefinition MULE_SUSPECT_SCORE = SettingDefinition.whole("risk.mule.suspect_score", MULE,
            "Mule suspect score", "Score at which an account is flagged as a suspected mule.", "score", 50, 1, 100);

    public static final SettingDefinition RULE_GEO_VPN = points("risk.rules.geo_vpn_score", "VPN or proxy", 25);
    public static final SettingDefinition RULE_SIM_AGING = points("risk.rules.sim_aging_score", "Recent SIM change", 20);
    public static final SettingDefinition RULE_SIM_UNAVAILABLE = points("risk.rules.sim_unavailable_score",
            "SIM check unavailable", 15);
    public static final SettingDefinition RULE_DEVICE_COMPROMISE = points("risk.rules.device_compromise_score",
            "Rooted or emulated device", 50);
    public static final SettingDefinition RULE_HIGH_VALUE = SettingDefinition.amount("risk.rules.high_value_amount",
            RULES, "High-value transaction", "Transactions at or above this amount get extra rule scrutiny.", 200_000, 1,
            100_000_000_000L);

    public static final SettingDefinition SIM_RECENT_WINDOW = new SettingDefinition("risk.sim_swap.recent_window_hours",
            SIM, "Recent SIM swap window", "A SIM swapped within this many hours counts as recent.", "hours", "48",
            SettingDefinition.and(SettingDefinition.longBetween(1, 8760),
                    SettingDefinition.below("risk.sim_swap.aging_window_hours", "the ageing window")));
    public static final SettingDefinition SIM_AGING_WINDOW = new SettingDefinition("risk.sim_swap.aging_window_hours",
            SIM, "Ageing SIM swap window", "A SIM swapped within this many hours (but not recently) is still watched.",
            "hours", "168", SettingDefinition.and(SettingDefinition.longBetween(1, 8760),
                    SettingDefinition.above("risk.sim_swap.recent_window_hours", "the recent window")));
    public static final SettingDefinition SIM_RECENT_REJECT = SettingDefinition.amount("risk.sim_swap.recent_reject_amount",
            SIM, "Recent swap: block above", "After a recent SIM swap, transfers above this amount are blocked.", 50_000,
            0, 100_000_000_000L);
    public static final SettingDefinition SIM_AGING_STEP_UP = SettingDefinition.amount(
            "risk.sim_swap.aging_step_up_amount", SIM, "Ageing swap: verify above",
            "During the ageing window, transfers above this amount need extra verification.", 200_000, 0,
            100_000_000_000L);

    public static final SettingDefinition VELOCITY_REJECT = new SettingDefinition("risk.velocity.reject_score", VELOCITY,
            "Velocity: block", "Velocity score at which a transaction is blocked.", "score", "100.0",
            SettingDefinition.and(SettingDefinition.decimalBetween("1", "1000"),
                    SettingDefinition.above("risk.velocity.review_score", "the review score")));
    public static final SettingDefinition VELOCITY_REVIEW = new SettingDefinition("risk.velocity.review_score", VELOCITY,
            "Velocity: review", "Velocity score at which a transaction is queued for review.", "score", "60.0",
            SettingDefinition.and(SettingDefinition.decimalBetween("1", "1000"),
                    SettingDefinition.below("risk.velocity.reject_score", "the block score")));

    /** Per-window velocity limits: transaction count and amount for one customer or device. */
    public static final java.util.Map<MultiWindowVelocityEngine.WindowInterval, SettingDefinition> WINDOW_COUNT;
    public static final java.util.Map<MultiWindowVelocityEngine.WindowInterval, SettingDefinition> WINDOW_AMOUNT;

    static {
        var counts = new java.util.EnumMap<MultiWindowVelocityEngine.WindowInterval, SettingDefinition>(
                MultiWindowVelocityEngine.WindowInterval.class);
        var amounts = new java.util.EnumMap<MultiWindowVelocityEngine.WindowInterval, SettingDefinition>(
                MultiWindowVelocityEngine.WindowInterval.class);
        for (var w : MultiWindowVelocityEngine.WindowInterval.values()) {
            String code = w.getCode().toLowerCase(java.util.Locale.ROOT);
            counts.put(w, SettingDefinition.whole("risk.velocity.window_" + code + ".max_count", VELOCITY,
                    "Velocity " + w.getCode() + ": transactions", "Transactions in " + w.getCode()
                            + " before the velocity score rises.", "count", w.getCountThreshold(), 1, 1_000_000));
            amounts.put(w, SettingDefinition.amount("risk.velocity.window_" + code + ".max_amount", VELOCITY,
                    "Velocity " + w.getCode() + ": amount", "Amount in " + w.getCode()
                            + " before the velocity score rises.", w.getAmountThresholdPesewas(), 1, 100_000_000_000_000L));
        }
        WINDOW_COUNT = java.util.Collections.unmodifiableMap(counts);
        WINDOW_AMOUNT = java.util.Collections.unmodifiableMap(amounts);
    }

    private static final String LIMITS = "Risk: payment limits";

    /** Hour, day and week: payments then amount. Going over one refuses the payment. */
    static final List<SettingDefinition> WALLET_LIMITS = limitSet("wallet", "Wallet",
            "one customer can send from their wallet", 10, 500_000, 30, 2_000_000, 100, 10_000_000);
    static final List<SettingDefinition> PAYOUT_LIMITS = limitSet("merchant_payout", "Merchant payouts",
            "one merchant can pay out without a second person's approval (a batch counts as one payout)",
            30, 5_000_000, 100, 20_000_000, 500, 100_000_000);
    static final List<SettingDefinition> CHECKOUT_LIMITS = limitSet("checkout", "Checkout",
            "one payer can pay one merchant by mobile money, card or GhQR", 25, 2_000_000, 100, 10_000_000, 500, 50_000_000);

    public static final SettingDefinition EXTRA_CHECK = SettingDefinition.flag("risk.extra_check.enabled", RULES,
            "Ask for a code on risky payments", "Send the payer a code when a payment needs extra verification, for example at or "
                    + "above the high-value amount (true/false).", true);

    private static List<SettingDefinition> limitSet(String key, String who, String what, long... dflt) {
        String[] codes = {"1h", "24h", "7d"}, names = {"an hour", "a day", "a week"};
        List<SettingDefinition> out = new java.util.ArrayList<>();
        for (int i = 0; i < 3; i++) {
            for (int amount = 0; amount < 2; amount++) {
                String kind = amount == 1 ? "max_amount" : "max_count", base = "risk.limits." + key + ".";
                SettingDefinition.Validator v = SettingDefinition.longBetween(1, amount == 1 ? 100_000_000_000_000L : 1_000_000L);
                if (i > 0) v = SettingDefinition.and(v, atLeast(base + codes[i - 1] + "." + kind, "the limit for " + names[i - 1]));
                if (i < 2) v = SettingDefinition.and(v, atMost(base + codes[i + 1] + "." + kind, "the limit for " + names[i + 1]));
                out.add(new SettingDefinition(base + codes[i] + "." + kind, LIMITS,
                        who + ": " + (amount == 1 ? "amount" : "payments") + " in " + names[i],
                        "Most " + what + " in " + names[i] + ".",
                        amount == 1 ? "pesewas" : "count", Long.toString(dflt[i * 2 + amount]), v));
            }
        }
        return List.copyOf(out);
    }

    static VelocityService.VelocityLimit limits(com.elepay.common.SettingValues values, List<SettingDefinition> set) {
        return new VelocityService.VelocityLimit((int) values.getLong(set.get(0)), values.getLong(set.get(1)),
                (int) values.getLong(set.get(2)), values.getLong(set.get(3)), (int) values.getLong(set.get(4)), values.getLong(set.get(5)));
    }

    private static SettingDefinition score(String key, String area, String label, String description, long dflt,
                                           String aboveKey, String belowKey) {
        SettingDefinition.Validator v = SettingDefinition.longBetween(1, 100);
        if (aboveKey != null) v = SettingDefinition.and(v, SettingDefinition.below(aboveKey, "the next level up"));
        if (belowKey != null) v = SettingDefinition.and(v, SettingDefinition.above(belowKey, "the next level down"));
        return new SettingDefinition(key, area, label, description, "score", Long.toString(dflt), v);
    }

    private static SettingDefinition points(String key, String what, long dflt) {
        return SettingDefinition.whole(key, RULES, "Rule points: " + what,
                "Risk points added when this signal is present.", "score", dflt, 0, 100);
    }

    @Override
    public List<SettingDefinition> settings() {
        List<SettingDefinition> all = new java.util.ArrayList<>(List.of(SURGE_CRITICAL_FACTOR, SURGE_CRITICAL_MIN_VOLUME,
                SURGE_MODERATE_FACTOR, SURGE_MODERATE_MIN_VOLUME, FUNNEL_MIN_IN_DEGREE, FUNNEL_MAX_OUT_DEGREE,
                FUNNEL_MIN_OUTFLOW, ATO_REJECT, ATO_STEP_UP, ATO_REVIEW, GEO_MAX_ACCURACY, MERCHANT_CRITICAL_REFUND,
                MERCHANT_ELEVATED_REFUND, MERCHANT_CRITICAL_DISPUTE, MERCHANT_ELEVATED_DISPUTE, MERCHANT_SUSPENDED,
                MERCHANT_PROBATION, MERCHANT_HIGH, MERCHANT_MEDIUM, MULE_MIN_INFLOW, MULE_EXTREME_DRAIN, MULE_HIGH_DRAIN,
                MULE_SUSPECT_SCORE, RULE_GEO_VPN, RULE_SIM_AGING, RULE_SIM_UNAVAILABLE, RULE_DEVICE_COMPROMISE,
                RULE_HIGH_VALUE, SIM_RECENT_WINDOW, SIM_AGING_WINDOW, SIM_RECENT_REJECT, SIM_AGING_STEP_UP,
                VELOCITY_REJECT, VELOCITY_REVIEW));
        all.add(EXTRA_CHECK);
        all.addAll(WALLET_LIMITS);
        all.addAll(PAYOUT_LIMITS);
        all.addAll(CHECKOUT_LIMITS);
        all.addAll(WINDOW_COUNT.values());
        all.addAll(WINDOW_AMOUNT.values());
        return List.copyOf(all);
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
