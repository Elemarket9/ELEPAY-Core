package com.elepay.merchanttools.crm;

import com.elepay.common.ApiException;
import com.elepay.common.PlatformSettings;
import com.elepay.common.SettingDefinition;
import com.elepay.common.SettingDefinitions;
import java.util.List;
import java.math.BigInteger;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Domain 7: Points-Based and Tiered Customer Loyalty Program.
 * Supports tier progression (Bronze, Silver, Gold, Platinum), tier multiplier bonuses,
 * point earning on transactions, point redemption for monetary discounts, and full audit ledger.
 */
@Service
public class LoyaltyProgramService {

    /** Defaults: 1 base point per GHS 10.00 spent; 1 point redeems for GHS 0.10. */
    public static final long EARN_RATE_PESEWAS_PER_POINT = 1000L;
    public static final long PESEWAS_PER_REDEEMED_POINT = 10L;

    private static final String AREA = "Loyalty";
    private static final List<String> TIER_ORDER = List.of("silver", "gold", "platinum");

    public static final SettingDefinition EARN_RATE = new SettingDefinition("loyalty.earn_pesewas_per_point", AREA,
            "Spend per base point", "How much a customer spends to earn one base point (1000 = GHS 10).",
            "pesewas", "1000", SettingDefinition.longBetween(1, 100_000_000));
    public static final SettingDefinition REDEEM_VALUE = new SettingDefinition("loyalty.pesewas_per_redeemed_point",
            AREA, "Value of a redeemed point", "Discount one point buys at redemption (10 = GHS 0.10).",
            "pesewas", "10", SettingDefinition.longBetween(0, 100_000));
    public static final SettingDefinition SILVER_MIN = tierMin("silver", "500");
    public static final SettingDefinition GOLD_MIN = tierMin("gold", "2000");
    public static final SettingDefinition PLATINUM_MIN = tierMin("platinum", "5000");
    public static final SettingDefinition SILVER_PCT = tierPct("silver", "125");
    public static final SettingDefinition GOLD_PCT = tierPct("gold", "150");
    public static final SettingDefinition PLATINUM_PCT = tierPct("platinum", "200");

    private static SettingDefinition tierMin(String tier, String dflt) {
        String key = "loyalty." + tier + ".min_lifetime_points";
        return new SettingDefinition(key, AREA, capitalise(tier) + " tier threshold",
                "Lifetime points needed to reach " + capitalise(tier) + ". Must rise from Silver to Platinum.",
                "count", dflt, SettingDefinition.and(SettingDefinition.longBetween(1, 1_000_000_000),
                        ordered(tier, ".min_lifetime_points", true)));
    }

    private static SettingDefinition tierPct(String tier, String dflt) {
        String key = "loyalty." + tier + ".multiplier_pct";
        return new SettingDefinition(key, AREA, capitalise(tier) + " points multiplier",
                "Points earned at " + capitalise(tier) + ", in percent of base points (Bronze is 100). "
                        + "Must not fall from Silver to Platinum.",
                "percent", dflt, SettingDefinition.and(SettingDefinition.longBetween(100, 1000),
                        ordered(tier, ".multiplier_pct", false)));
    }

    /** Keeps a tier's value between its neighbours': strictly for thresholds, non-decreasing for multipliers. */
    private static SettingDefinition.Validator ordered(String tier, String suffix, boolean strict) {
        return (value, current) -> {
            long v = Long.parseLong(value);
            int i = TIER_ORDER.indexOf(tier);
            String below = i > 0 ? current.apply("loyalty." + TIER_ORDER.get(i - 1) + suffix) : null;
            String above = i < TIER_ORDER.size() - 1 ? current.apply("loyalty." + TIER_ORDER.get(i + 1) + suffix) : null;
            if (below != null && (strict ? v <= Long.parseLong(below) : v < Long.parseLong(below))) {
                throw new IllegalArgumentException("Must be " + (strict ? "above " : "at least ") + below
                        + " (the " + TIER_ORDER.get(i - 1) + " value)");
            }
            if (above != null && (strict ? v >= Long.parseLong(above) : v > Long.parseLong(above))) {
                throw new IllegalArgumentException("Must be " + (strict ? "below " : "at most ") + above
                        + " (the " + TIER_ORDER.get(i + 1) + " value)");
            }
            return value;
        };
    }

    private static String capitalise(String s) {
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    /** Registers the loyalty settings with the console. */
    @org.springframework.stereotype.Component
    static class Settings implements SettingDefinitions {
        @Override
        public List<SettingDefinition> settings() {
            return List.of(EARN_RATE, REDEEM_VALUE, SILVER_MIN, GOLD_MIN, PLATINUM_MIN, SILVER_PCT, GOLD_PCT, PLATINUM_PCT);
        }
    }

    private final JdbcClient db;
    private final PlatformSettings settings;

    public LoyaltyProgramService(JdbcClient db) {
        this(db, null);
    }

    /** Earn/redeem rates and tier rules are set by operations in the console (Settings → Loyalty). */
    @org.springframework.beans.factory.annotation.Autowired
    public LoyaltyProgramService(JdbcClient db,
                                 @org.springframework.beans.factory.annotation.Autowired(required = false) PlatformSettings settings) {
        this.db = db;
        this.settings = settings;
    }

    private long setting(SettingDefinition d) {
        return Long.parseLong(PlatformSettings.valueOf(settings, d));
    }

    private long earnPesewasPerPoint() {
        return setting(EARN_RATE);
    }

    private long pesewasPerRedeemedPoint() {
        return setting(REDEEM_VALUE);
    }

    /** Points multiplier for a tier, in percent (100 = 1.0x). */
    public int multiplierPct(LoyaltyTier tier) {
        return switch (tier) {
            case BRONZE -> 100;
            case SILVER -> (int) setting(SILVER_PCT);
            case GOLD -> (int) setting(GOLD_PCT);
            case PLATINUM -> (int) setting(PLATINUM_PCT);
        };
    }

    private long minLifetimePoints(LoyaltyTier tier) {
        return switch (tier) {
            case BRONZE -> 0L;
            case SILVER -> setting(SILVER_MIN);
            case GOLD -> setting(GOLD_MIN);
            case PLATINUM -> setting(PLATINUM_MIN);
        };
    }

    /** Highest tier whose configured lifetime-points threshold is met. */
    public LoyaltyTier tierFor(long lifetimePoints) {
        LoyaltyTier best = LoyaltyTier.BRONZE;
        for (LoyaltyTier t : LoyaltyTier.values()) {
            if (lifetimePoints >= minLifetimePoints(t)) best = t;
        }
        return best;
    }

    /** Tier names; their multipliers and thresholds are configuration (see the constructor). */
    public enum LoyaltyTier { BRONZE, SILVER, GOLD, PLATINUM }

    public record LoyaltyAccountSummary(
            UUID id,
            UUID merchantId,
            UUID customerId,
            long pointsBalance,
            long lifetimePointsEarned,
            long lifetimePointsRedeemed,
            LoyaltyTier currentTier
    ) {}

    public record PointTransactionResult(
            UUID transactionId,
            long pointsDelta,
            long newPointsBalance,
            LoyaltyTier currentTier,
            long monetaryEquivalentPesewas
    ) {}

    private record StoredIdempotentEntry(
            UUID id,
            long points,
            String payloadHash,
            long balanceAfter,
            String tierAfter,
            long monetaryEquivalentPesewas
    ) {}

    /**
     * Initializes or retrieves the loyalty account for a merchant customer (concurrency-safe).
     */
    @Transactional
    public LoyaltyAccountSummary getOrCreateAccount(UUID merchantId, UUID customerId) {
        UUID newId = UUID.randomUUID();
        db.sql("""
            INSERT INTO crm_loyalty_account
            (id, merchant_id, customer_id, points_balance, lifetime_points_earned, lifetime_points_redeemed, current_tier)
            VALUES (?, ?, ?, 0, 0, 0, 'BRONZE')
            ON CONFLICT (merchant_id, customer_id) DO NOTHING
        """).params(newId, merchantId, customerId).update();

        return db.sql("""
            SELECT id, merchant_id, customer_id, points_balance, lifetime_points_earned,
                   lifetime_points_redeemed, current_tier
            FROM crm_loyalty_account WHERE merchant_id = ? AND customer_id = ?
        """).params(merchantId, customerId)
        .query((rs, rowNum) -> new LoyaltyAccountSummary(
                rs.getObject("id", UUID.class),
                rs.getObject("merchant_id", UUID.class),
                rs.getObject("customer_id", UUID.class),
                rs.getLong("points_balance"),
                rs.getLong("lifetime_points_earned"),
                rs.getLong("lifetime_points_redeemed"),
                LoyaltyTier.valueOf(rs.getString("current_tier"))
        )).single();
    }

    /**
     * Acquires a row lock on the customer's loyalty account and checks whether an idempotency key
     * has already been processed. Returns the original result on identical replay, throws 409 on
     * payload mismatch, or returns empty if the key has not been used yet.
     */
    @Transactional
    public Optional<PointTransactionResult> lockAccountAndFindIdempotentResult(
            UUID merchantId, UUID customerId, String idempotencyKey, String payloadHash) {
        LoyaltyAccountSummary account = getOrCreateAccount(merchantId, customerId);
        db.sql("SELECT id FROM crm_loyalty_account WHERE id = ? FOR UPDATE")
                .param(account.id()).query(UUID.class).single();
        return findExistingIdempotentEntry(merchantId, customerId, idempotencyKey, payloadHash);
    }

    private Optional<PointTransactionResult> findExistingIdempotentEntry(
            UUID merchantId, UUID customerId, String idempotencyKey, String payloadHash) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return Optional.empty();
        }
        Optional<StoredIdempotentEntry> existing = db.sql("""
            SELECT id, points, payload_hash, balance_after, tier_after, monetary_equivalent_pesewas
            FROM crm_loyalty_ledger
            WHERE merchant_id = ? AND customer_id = ? AND idempotency_key = ?
        """).params(merchantId, customerId, idempotencyKey)
        .query((rs, rowNum) -> new StoredIdempotentEntry(
                rs.getObject("id", UUID.class),
                rs.getLong("points"),
                rs.getString("payload_hash"),
                rs.getLong("balance_after"),
                rs.getString("tier_after"),
                rs.getLong("monetary_equivalent_pesewas")
        )).optional();

        if (existing.isEmpty()) {
            return Optional.empty();
        }
        StoredIdempotentEntry entry = existing.get();
        if (payloadHash == null || !payloadHash.equals(entry.payloadHash())) {
            throw ApiException.idempotencyConflict();
        }
        LoyaltyTier tier = entry.tierAfter() != null ? LoyaltyTier.valueOf(entry.tierAfter()) : LoyaltyTier.BRONZE;
        return Optional.of(new PointTransactionResult(
                entry.id(), entry.points(), entry.balanceAfter(), tier, entry.monetaryEquivalentPesewas()));
    }

    /**
     * Earns points for a purchase amount, factoring in tier multipliers and upgrading tiers when qualified.
     */
    @Transactional
    public PointTransactionResult earnPointsForPurchase(UUID merchantId, UUID customerId,
                                                        long spendAmountPesewas, String referenceType, UUID referenceId) {
        return earnPointsForPurchase(merchantId, customerId, spendAmountPesewas, referenceType, referenceId, null, null);
    }

    /**
     * Earns points for a purchase amount with idempotency protection.
     * Uses integer floor division (amountPesewas / 1000) so micro-purchases cannot farm points.
     */
    @Transactional
    public PointTransactionResult earnPointsForPurchase(UUID merchantId, UUID customerId,
                                                        long spendAmountPesewas, String referenceType, UUID referenceId,
                                                        String idempotencyKey, String payloadHash) {
        if (spendAmountPesewas <= 0) {
            throw new IllegalArgumentException("Spend amount must be positive");
        }

        LoyaltyAccountSummary account = getOrCreateAccount(merchantId, customerId);

        // Lock account
        var current = db.sql("""
            SELECT id, points_balance, lifetime_points_earned, lifetime_points_redeemed, current_tier
            FROM crm_loyalty_account WHERE id = ? FOR UPDATE
        """).param(account.id())
        .query((rs, rowNum) -> new LoyaltyAccountSummary(
                rs.getObject("id", UUID.class),
                merchantId,
                customerId,
                rs.getLong("points_balance"),
                rs.getLong("lifetime_points_earned"),
                rs.getLong("lifetime_points_redeemed"),
                LoyaltyTier.valueOf(rs.getString("current_tier"))
        )).single();

        Optional<PointTransactionResult> replay = findExistingIdempotentEntry(
                merchantId, customerId, idempotencyKey, payloadHash);
        if (replay.isPresent()) {
            return replay.get();
        }

        long basePoints = spendAmountPesewas / earnPesewasPerPoint();
        long earnedPoints;
        long newBalance;
        long newLifetimeEarned;
        long monetaryEquivalent;
        try {
            earnedPoints = BigInteger.valueOf(basePoints)
                    .multiply(BigInteger.valueOf(multiplierPct(current.currentTier())))
                    .divide(BigInteger.valueOf(100L))
                    .longValueExact();
            newBalance = Math.addExact(current.pointsBalance(), earnedPoints);
            newLifetimeEarned = Math.addExact(current.lifetimePointsEarned(), earnedPoints);
            monetaryEquivalent = Math.multiplyExact(earnedPoints, pesewasPerRedeemedPoint());
        } catch (ArithmeticException e) {
            throw ApiException.badRequest("amount_overflow", "Loyalty points calculation exceeds supported bounds");
        }

        LoyaltyTier newTier = tierFor(newLifetimeEarned);

        if (earnedPoints > 0 || newTier != current.currentTier()) {
            db.sql("""
                UPDATE crm_loyalty_account
                SET points_balance = ?,
                    lifetime_points_earned = ?,
                    current_tier = ?,
                    updated_at = now()
                WHERE id = ?
            """).params(newBalance, newLifetimeEarned, newTier.name(), account.id()).update();

            // Update customer record loyalty tier
            db.sql("UPDATE crm_customer SET loyalty_tier = ? WHERE id = ?")
                    .params(newTier.name(), customerId).update();
        }

        UUID ledgerId = UUID.randomUUID();
        db.sql("""
            INSERT INTO crm_loyalty_ledger
            (id, loyalty_account_id, points, transaction_type, reference_type, reference_id, description,
             merchant_id, customer_id, idempotency_key, payload_hash, balance_after, tier_after, monetary_equivalent_pesewas)
            VALUES (?, ?, ?, 'EARNED', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """).params(ledgerId, account.id(), earnedPoints, referenceType, referenceId,
                "Earned " + earnedPoints + " points (Tier: " + newTier + ")",
                merchantId, customerId, idempotencyKey, payloadHash, newBalance, newTier.name(), monetaryEquivalent)
        .update();

        return new PointTransactionResult(ledgerId, earnedPoints, newBalance, newTier, monetaryEquivalent);
    }

    /**
     * Redeems points for an order discount.
     */
    @Transactional
    public PointTransactionResult redeemPoints(UUID merchantId, UUID customerId, long pointsToRedeem,
                                               String referenceType, UUID referenceId) {
        return redeemPoints(merchantId, customerId, pointsToRedeem, referenceType, referenceId, null, null);
    }

    /**
     * Redeems points for an order discount with idempotency protection.
     */
    @Transactional
    public PointTransactionResult redeemPoints(UUID merchantId, UUID customerId, long pointsToRedeem,
                                               String referenceType, UUID referenceId,
                                               String idempotencyKey, String payloadHash) {
        if (pointsToRedeem <= 0) {
            throw new IllegalArgumentException("Points to redeem must be greater than zero");
        }

        LoyaltyAccountSummary account = getOrCreateAccount(merchantId, customerId);

        var current = db.sql("""
            SELECT id, points_balance, lifetime_points_earned, lifetime_points_redeemed, current_tier
            FROM crm_loyalty_account WHERE id = ? FOR UPDATE
        """).param(account.id())
        .query((rs, rowNum) -> new LoyaltyAccountSummary(
                rs.getObject("id", UUID.class),
                merchantId,
                customerId,
                rs.getLong("points_balance"),
                rs.getLong("lifetime_points_earned"),
                rs.getLong("lifetime_points_redeemed"),
                LoyaltyTier.valueOf(rs.getString("current_tier"))
        )).single();

        Optional<PointTransactionResult> replay = findExistingIdempotentEntry(
                merchantId, customerId, idempotencyKey, payloadHash);
        if (replay.isPresent()) {
            return replay.get();
        }

        if (current.pointsBalance() < pointsToRedeem) {
            throw new IllegalStateException("Insufficient points balance: requested " + pointsToRedeem +
                    ", available " + current.pointsBalance());
        }

        long newBalance = current.pointsBalance() - pointsToRedeem;
        long newLifetimeRedeemed;
        long discountPesewas;
        try {
            newLifetimeRedeemed = Math.addExact(current.lifetimePointsRedeemed(), pointsToRedeem);
            discountPesewas = Math.multiplyExact(pointsToRedeem, pesewasPerRedeemedPoint());
        } catch (ArithmeticException e) {
            throw ApiException.badRequest("amount_overflow", "Redemption calculation exceeds supported bounds");
        }

        db.sql("""
            UPDATE crm_loyalty_account
            SET points_balance = ?,
                lifetime_points_redeemed = ?,
                updated_at = now()
            WHERE id = ?
        """).params(newBalance, newLifetimeRedeemed, account.id()).update();

        UUID ledgerId = UUID.randomUUID();
        db.sql("""
            INSERT INTO crm_loyalty_ledger
            (id, loyalty_account_id, points, transaction_type, reference_type, reference_id, description,
             merchant_id, customer_id, idempotency_key, payload_hash, balance_after, tier_after, monetary_equivalent_pesewas)
            VALUES (?, ?, ?, 'REDEEMED', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """).params(ledgerId, account.id(), -pointsToRedeem, referenceType, referenceId,
                "Redeemed " + pointsToRedeem + " points for discount",
                merchantId, customerId, idempotencyKey, payloadHash, newBalance, current.currentTier().name(), discountPesewas)
        .update();

        return new PointTransactionResult(ledgerId, -pointsToRedeem, newBalance, current.currentTier(), discountPesewas);
    }
}
