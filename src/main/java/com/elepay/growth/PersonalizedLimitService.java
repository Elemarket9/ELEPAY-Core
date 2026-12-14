package com.elepay.growth;

import com.elepay.common.PlatformSettings;
import com.elepay.common.SettingDefinition;
import com.elepay.common.SettingDefinitions;

import com.elepay.wallet.TransferLimits;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Algorithm 100: Personalized limits.
 * Calculates risk-based personalized transaction and daily velocity limits under strict regulatory policy ceilings.
 * Explains limit assignment and prevents unauthorized manual limit inflation.
 */
@Service
public class PersonalizedLimitService implements TransferLimits.PersonalizedLimitProvider {

    private final JdbcClient db;

    private static final String AREA = "KYC limits (customers)";
    public static final SettingDefinition TIER1 = tierSetting(1, "30000,100000,10000");
    public static final SettingDefinition TIER2 = tierSetting(2, "200000,500000,100000");
    public static final SettingDefinition TIER3 = tierSetting(3, "1000000,2000000,500000");

    private static SettingDefinition tierSetting(int tier, String dflt) {
        return new SettingDefinition("limits.personalized.tier" + tier, AREA, "Tier " + tier + " customer limits",
                "baseDaily,ceilingDaily,basePerTxn in pesewas. The ceiling is the regulatory cap that no risk "
                        + "score can lift a tier " + tier + " customer above.",
                "text", dflt, (value, current) -> {
                    try {
                        TierBaseline b = baseline(tier, value, null);
                        return b.baseDaily() + "," + b.ceilingDaily() + "," + b.basePerTxn();
                    } catch (IllegalStateException e) {
                        throw new IllegalArgumentException(e.getMessage(), e);
                    }
                });
    }

    /** Registers the customer limit settings with the console. */
    @org.springframework.stereotype.Component
    static class Settings implements SettingDefinitions {
        @Override
        public List<SettingDefinition> settings() {
            return List.of(TIER1, TIER2, TIER3);
        }
    }

    private final PlatformSettings settings;

    public PersonalizedLimitService(JdbcClient db) {
        this(db, null);
    }

    /** Per-tier baselines and regulatory ceilings are set by operations in the console (Settings → KYC limits). */
    @org.springframework.beans.factory.annotation.Autowired
    public PersonalizedLimitService(JdbcClient db,
                                    @org.springframework.beans.factory.annotation.Autowired(required = false) PlatformSettings settings) {
        this.db = db;
        this.settings = settings;
    }

    static TierBaseline baseline(int tier, String spec, TierBaseline fallback) {
        if (spec == null || spec.isBlank()) {
            if (fallback == null) throw new IllegalStateException("Tier " + tier + " limits are required");
            return fallback;
        }
        String[] p = spec.split(",");
        try {
            if (p.length != 3) throw new NumberFormatException(spec);
            var b = new TierBaseline(Long.parseLong(p[0].trim()), Long.parseLong(p[1].trim()), Long.parseLong(p[2].trim()));
            if (b.baseDaily() <= 0 || b.ceilingDaily() < b.baseDaily() || b.basePerTxn() <= 0 || b.basePerTxn() > b.baseDaily()) {
                throw new IllegalStateException("Tier " + tier
                        + " limits must satisfy 0 < basePerTxn <= baseDaily <= ceilingDaily");
            }
            return b;
        } catch (NumberFormatException e) {
            throw new IllegalStateException("Tier " + tier
                    + " limits must be baseDaily,ceilingDaily,basePerTxn in pesewas", e);
        }
    }

    public record LimitProfile(
            UUID id,
            UUID customerId,
            int baseTier,
            int multiplierBps,
            double tierMultiplier,
            long maxDailyPesewas,
            long maxTransactionPesewas,
            long policyCeilingDailyPesewas,
            int riskScore,
            String reason,
            String status
    ) {
        public LimitProfile(UUID id, UUID customerId, int baseTier, int multiplierBps,
                            long maxDailyPesewas, long maxTransactionPesewas,
                            long policyCeilingDailyPesewas, int riskScore, String reason, String status) {
            this(id, customerId, baseTier, multiplierBps, multiplierBps / 10000.0,
                    maxDailyPesewas, maxTransactionPesewas, policyCeilingDailyPesewas, riskScore, reason, status);
        }
    }

    public record ActiveLimit(
            long maxDailyPesewas,
            long maxTransactionPesewas,
            long policyCeilingDailyPesewas
    ) {}

    // Default daily limits and absolute ceilings per KYC tier (in pesewas), aligned with Bank of Ghana;
    // operations change them in the console (Settings → KYC limits (customers)).
    // Tier 1: Base 30,000 (300 GHS), Ceiling 100,000 (1,000 GHS)
    // Tier 2: Base 200,000 (2,000 GHS), Ceiling 500,000 (5,000 GHS)
    // Tier 3: Base 1,000,000 (10,000 GHS), Ceiling 2,000,000 (20,000 GHS)
    public record TierBaseline(long baseDaily, long ceilingDaily, long basePerTxn) {}

    private TierBaseline getTierBaseline(int tier) {
        // Unknown tiers get the most restrictive (tier 1) policy.
        SettingDefinition d = tier == 2 ? TIER2 : tier == 3 ? TIER3 : TIER1;
        return baseline(tier == 2 || tier == 3 ? tier : 1, PlatformSettings.valueOf(settings, d), null);
    }

    public java.util.Optional<ActiveLimit> getActiveLimit(UUID customerId) {
        return db.sql("""
            SELECT max_daily_pesewas, max_transaction_pesewas, policy_ceiling_daily_pesewas
            FROM personalized_limit_profile
            WHERE customer_id = ? AND status = 'ACTIVE'
        """).param(customerId)
        .query((rs, i) -> {
            long ceiling = rs.getLong("policy_ceiling_daily_pesewas");
            long clampedDaily = ceiling > 0
                    ? Math.min(rs.getLong("max_daily_pesewas"), ceiling)
                    : rs.getLong("max_daily_pesewas");
            long clampedTxn = Math.min(rs.getLong("max_transaction_pesewas"), clampedDaily);
            return new ActiveLimit(clampedDaily, clampedTxn, ceiling);
        }).optional();
    }

    @Override
    public java.util.Optional<TransferLimits.PersonalizedLimitProvider.Limit> findPersonalizedLimit(UUID customerId) {
        return getActiveLimit(customerId)
                .map(a -> new TransferLimits.PersonalizedLimitProvider.Limit(
                        a.maxDailyPesewas(), a.maxTransactionPesewas(), a.policyCeilingDailyPesewas()
                ));
    }

    @Transactional
    public LimitProfile computePersonalizedLimit(UUID customerId, int kycTier, int riskScore, int tenureDays, int disputesCount) {
        TierBaseline baseline = getTierBaseline(kycTier);

        int multiplierBps;
        String reason;

        if (disputesCount > 0) {
            multiplierBps = 5_000; // Curtail to 50% due to chargebacks/disputes
            reason = "Reduced limit by 50% due to recent dispute history (" + disputesCount + ")";
        } else if (riskScore > 70) {
            multiplierBps = 6_000; // Contract to 60% due to elevated fraud risk
            reason = "Contracted limit by 40% due to elevated fraud risk score (" + riskScore + ")";
        } else if (tenureDays >= 90 && riskScore < 20) {
            multiplierBps = 14_000; // Elevate to 140% for trusted long-standing customer
            reason = "Elevated limit by 40% due to clean 90+ day track record and low risk score (" + riskScore + ")";
        } else if (tenureDays >= 30 && riskScore < 35) {
            multiplierBps = 11_500; // Elevate to 115% for reliable initial history
            reason = "Elevated limit by 15% due to reliable initial history";
        } else {
            multiplierBps = 10_000; // Baseline 100%
            reason = "Standard baseline KYC tier limit applied";
        }

        // Checked integer arithmetic in basis points (10,000 bps = 1.0000)
        long rawDaily = Math.multiplyExact(baseline.baseDaily(), (long) multiplierBps) / 10_000L;
        long dailyLimit = Math.min(baseline.ceilingDaily(), rawDaily);

        long rawTxn = Math.multiplyExact(baseline.basePerTxn(), (long) multiplierBps) / 10_000L;
        long txnLimit = Math.min(dailyLimit, rawTxn);

        BigDecimal multiplierDecimal = BigDecimal.valueOf(multiplierBps).divide(BigDecimal.valueOf(10_000), 2, RoundingMode.HALF_UP);

        UUID id = UUID.randomUUID();
        db.sql("""
            INSERT INTO personalized_limit_profile
            (id, customer_id, base_tier, tier_multiplier, max_daily_pesewas, max_transaction_pesewas,
             policy_ceiling_daily_pesewas, risk_score, reason, status, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', now())
            ON CONFLICT (customer_id) DO UPDATE SET
                base_tier = EXCLUDED.base_tier,
                tier_multiplier = EXCLUDED.tier_multiplier,
                max_daily_pesewas = EXCLUDED.max_daily_pesewas,
                max_transaction_pesewas = EXCLUDED.max_transaction_pesewas,
                policy_ceiling_daily_pesewas = EXCLUDED.policy_ceiling_daily_pesewas,
                risk_score = EXCLUDED.risk_score,
                reason = EXCLUDED.reason,
                status = 'ACTIVE',
                updated_at = now()
        """).params(id, customerId, kycTier,
                multiplierDecimal,
                dailyLimit, txnLimit, baseline.ceilingDaily(), riskScore, reason)
        .update();

        return new LimitProfile(id, customerId, kycTier, multiplierBps, dailyLimit, txnLimit, baseline.ceilingDaily(), riskScore, reason, "ACTIVE");
    }
}
