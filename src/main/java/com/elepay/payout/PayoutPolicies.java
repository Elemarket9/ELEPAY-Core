package com.elepay.payout;

import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.elepay.common.OpsQueue;
import com.elepay.ledger.Ledger;
import com.elepay.merchant.MerchantAccess;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Payout policy: whether a merchant's settled balance is withdrawn on request or automatically.
 *
 * <p>A marketplace (platform) decides for the sellers and delivery partners in its network, with one default
 * and optional per-seller overrides. A merchant in no governed network decides for itself. If several
 * marketplaces govern one seller and disagree, the seller is on request (the safer choice: nothing leaves
 * without a request). Withdrawals on request stay available in both modes.
 */
@Service
public class PayoutPolicies {
    static final Set<String> MODES = Set.of("on_request", "automatic");
    static final String SYSTEM_ACTOR = "system:auto-withdrawal";

    private final JdbcClient db;
    private final Ledger ledger;
    private final Payouts payouts;
    private final MerchantAccess merchants;
    private final Audit audit;
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(PayoutPolicies.class);
    private final OpsQueue ops;
    private final TransactionTemplate tx;
    private final boolean autoEnabled;
    private com.elepay.common.ScheduledJobLock jobLock;
    private com.elepay.security.DualControl dualControl;
    private com.elepay.common.SettingValues liveSettings;

    /** Business values are console settings (maker-checker), not environment variables. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlatformSettings(com.elepay.common.PlatformSettings platformSettings) {
        this.liveSettings = platformSettings;
    }

    private com.elepay.common.SettingValues settingValues() {
        return liveSettings != null ? liveSettings : com.elepay.common.SettingValues.DEFAULTS;
    }


    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setJobLock(com.elepay.common.ScheduledJobLock jobLock) {
        this.jobLock = jobLock;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDualControl(com.elepay.security.DualControl dualControl) {
        this.dualControl = dualControl;
    }

    PayoutPolicies(JdbcClient db, Ledger ledger, Payouts payouts, MerchantAccess merchants, Audit audit, OpsQueue ops,
                   PlatformTransactionManager tm, @Value("${elepay.payouts.auto-enabled:true}") boolean autoEnabled) {
        this.db = db;
        this.ledger = ledger;
        this.payouts = payouts;
        this.merchants = merchants;
        this.audit = audit;
        this.ops = ops;
        this.tx = new TransactionTemplate(tm);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.autoEnabled = autoEnabled;
    }

    public record Rule(String mode, long minAmount) {}

    public record Governor(UUID marketplaceId, String mode, long minAmount, boolean sellerOverride) {}

    /**
     * The policy in force for a merchant. {@code source} is {@code platform} when marketplaces decide,
     * {@code merchant} when the merchant chose, or {@code default}.
     */
    public record Effective(UUID merchantId, String mode, long minAmount, String source, List<Governor> governedBy,
                            UUID destinationId) {}

    static void validate(String mode, long minAmount) {
        if (mode == null || !MODES.contains(mode)) {
            throw ApiException.badRequest("invalid_mode", "Choose on_request or automatic");
        }
        if (minAmount < 0) throw ApiException.badRequest("invalid_min_amount", "Minimum amount cannot be negative");
    }

    List<Governor> governors(UUID merchant) {
        List<Governor> out = new ArrayList<>();
        for (UUID marketplace : merchants.activeMarketplacesOf(merchant)) {
            var override = db.sql("""
                    SELECT mode, min_amount FROM platform_seller_payout_policy
                    WHERE marketplace_id = :m AND seller_id = :s""").param("m", marketplace).param("s", merchant)
                    .query((rs, i) -> new Rule(rs.getString(1), rs.getLong(2))).optional();
            var rule = override.or(() -> db.sql("SELECT mode, min_amount FROM platform_payout_policy WHERE marketplace_id = :m")
                    .param("m", marketplace).query((rs, i) -> new Rule(rs.getString(1), rs.getLong(2))).optional());
            rule.ifPresent(r -> out.add(new Governor(marketplace, r.mode(), r.minAmount(), override.isPresent())));
        }
        return out;
    }

    public Effective effective(UUID merchant) {
        List<Governor> governedBy = governors(merchant);
        record Own(String mode, long min, UUID destination) {}
        Own own = db.sql("SELECT mode, min_amount, destination_id FROM payout_policy WHERE merchant_id = :m")
                .param("m", merchant)
                .query((rs, i) -> new Own(rs.getString(1), rs.getLong(2), rs.getObject(3, UUID.class)))
                .optional().orElse(null);
        UUID destination = own == null ? null : own.destination();
        if (!governedBy.isEmpty()) {
            boolean allAutomatic = governedBy.stream().allMatch(g -> g.mode().equals("automatic"));
            long min = governedBy.stream().mapToLong(Governor::minAmount).max().orElse(0);
            return new Effective(merchant, allAutomatic ? "automatic" : "on_request", min, "platform", governedBy,
                    destination);
        }
        if (own != null) return new Effective(merchant, own.mode(), own.min(), "merchant", List.of(), destination);
        return new Effective(merchant, "on_request", 0, "default", List.of(), destination);
    }

    /**
     * A merchant's own choice. The mode and minimum apply only while no marketplace governs the merchant;
     * the destination is always the merchant's to choose.
     */
    public Effective saveOwn(UUID merchant, String mode, Long minAmount, UUID destinationId, String actor) {
        return tx.execute(s -> {
            boolean governed = !governors(merchant).isEmpty();
            if (mode != null && governed) {
                throw ApiException.conflict("governed_by_platform",
                        "Your marketplace decides how you are paid out; you can still choose the destination");
            }
            if (destinationId != null) requireVerifiedDestination(merchant, destinationId);
            var current = effective(merchant);
            String newMode = mode != null ? mode : (current.source().equals("merchant") ? current.mode() : "on_request");
            long newMin = minAmount != null ? minAmount : (current.source().equals("merchant") ? current.minAmount() : 0);
            validate(newMode, newMin);
            db.sql("""
                    INSERT INTO payout_policy (merchant_id, mode, min_amount, destination_id, updated_by)
                    VALUES (:m, :mode, :min, :d, :by) ON CONFLICT (merchant_id) DO UPDATE SET
                        mode = :mode, min_amount = :min, destination_id = coalesce(:d, payout_policy.destination_id),
                        updated_by = :by, updated_at = now()""")
                    .param("m", merchant).param("mode", newMode).param("min", newMin).param("d", destinationId)
                    .param("by", actor).update();
            audit.record(actor, "payout.policy_updated", "merchant:" + merchant,
                    Map.of("mode", newMode, "minAmount", newMin, "destination", String.valueOf(destinationId)));
            return effective(merchant);
        });
    }

    public record PlatformPolicy(UUID marketplaceId, Rule defaultRule, Map<UUID, Rule> sellerOverrides) {}

    public PlatformPolicy platform(UUID marketplace) {
        Rule def = db.sql("SELECT mode, min_amount FROM platform_payout_policy WHERE marketplace_id = :m")
                .param("m", marketplace).query((rs, i) -> new Rule(rs.getString(1), rs.getLong(2))).optional()
                .orElse(null);
        Map<UUID, Rule> overrides = new LinkedHashMap<>();
        db.sql("SELECT seller_id, mode, min_amount FROM platform_seller_payout_policy WHERE marketplace_id = :m ORDER BY seller_id")
                .param("m", marketplace).query((rs, i) -> Map.entry(rs.getObject(1, UUID.class),
                        new Rule(rs.getString(2), rs.getLong(3))))
                .list().forEach(e -> overrides.put(e.getKey(), e.getValue()));
        return new PlatformPolicy(marketplace, def, overrides);
    }

    private void requireMarketplace(UUID marketplace) {
        var m = merchants.find(marketplace).orElseThrow(() -> ApiException.notFound("Merchant not found"));
        if (!m.kind().equals("marketplace")) {
            throw ApiException.conflict("not_marketplace", "Only marketplaces set payout policy for sellers");
        }
    }

    /** The platform's default for every seller and delivery partner in its network. */
    public PlatformPolicy savePlatformDefault(UUID marketplace, String mode, long minAmount, String actor) {
        validate(mode, minAmount);
        return tx.execute(s -> {
            requireMarketplace(marketplace);
            db.sql("""
                    INSERT INTO platform_payout_policy (marketplace_id, mode, min_amount, updated_by)
                    VALUES (:m, :mode, :min, :by) ON CONFLICT (marketplace_id) DO UPDATE SET
                        mode = :mode, min_amount = :min, updated_by = :by, updated_at = now()""")
                    .param("m", marketplace).param("mode", mode).param("min", minAmount).param("by", actor).update();
            audit.record(actor, "payout.platform_policy_updated", "merchant:" + marketplace,
                    Map.of("mode", mode, "minAmount", minAmount));
            return platform(marketplace);
        });
    }

    /** A per-seller override; {@code mode == null} removes it so the platform default applies again. */
    public PlatformPolicy saveSellerOverride(UUID marketplace, UUID seller, String mode, long minAmount, String actor) {
        return tx.execute(s -> {
            requireMarketplace(marketplace);
            boolean related = merchants.relationship(marketplace, seller)
                    .filter(s2 -> s2.equals("invited") || s2.equals("active")).isPresent();
            if (!related) throw ApiException.notFound("Seller not found in this marketplace");
            if (mode == null) {
                db.sql("DELETE FROM platform_seller_payout_policy WHERE marketplace_id = :m AND seller_id = :s")
                        .param("m", marketplace).param("s", seller).update();
            } else {
                validate(mode, minAmount);
                db.sql("""
                        INSERT INTO platform_seller_payout_policy (marketplace_id, seller_id, mode, min_amount, updated_by)
                        VALUES (:m, :s, :mode, :min, :by) ON CONFLICT (marketplace_id, seller_id) DO UPDATE SET
                            mode = :mode, min_amount = :min, updated_by = :by, updated_at = now()""")
                        .param("m", marketplace).param("s", seller).param("mode", mode).param("min", minAmount)
                        .param("by", actor).update();
            }
            audit.record(actor, "payout.seller_policy_updated", "merchant:" + seller,
                    Map.of("marketplace", marketplace.toString(), "mode", String.valueOf(mode)));
            return platform(marketplace);
        });
    }

    // ---- automatic withdrawals ---------------------------------------------------------------

    record DestinationRow(UUID id, Payouts.Destination destination, String verifiedName) {
        static DestinationRow of(MerchantAccess.SettlementDestination d) {
            return new DestinationRow(d.id(), new Payouts.Destination(d.type(), d.network(), d.accountNumber(),
                    d.accountName()), d.verifiedName());
        }
    }

    private Optional<DestinationRow> verifiedDestination(UUID merchant, UUID id) {
        return merchants.activeDestination(merchant, id)
                .filter(MerchantAccess.SettlementDestination::verified)
                .filter(d -> !d.isCoolingOff(java.time.OffsetDateTime.now()))
                .map(DestinationRow::of);
    }

    private void requireVerifiedDestination(UUID merchant, UUID id) {
        var destOpt = merchants.activeDestination(merchant, id);
        if (destOpt.isEmpty() || !destOpt.get().verified()) {
            throw ApiException.conflict("destination_unverified",
                    "Automatic withdrawals go only to a verified destination owned by this merchant");
        }
        if (destOpt.get().isCoolingOff(java.time.OffsetDateTime.now())) {
            throw new ApiException(org.springframework.http.HttpStatus.FORBIDDEN,
                    "destination_cooling_off_active",
                    "Settlement destination is in 24-hour cooling-off lock until " + destOpt.get().coolingOffUntil());
        }
    }

    /**
     * The destination for an automatic withdrawal: the one the merchant chose, else its only verified
     * destination. With none (or several and no choice) the funds stay put and operations are told.
     */
    Optional<DestinationRow> autoDestination(UUID merchant, UUID chosen) {
        if (chosen != null) return verifiedDestination(merchant, chosen);
        var now = java.time.OffsetDateTime.now();
        var all = merchants.verifiedDestinations(merchant).stream()
                .filter(d -> !d.isCoolingOff(now))
                .toList();
        return all.size() == 1 ? Optional.of(DestinationRow.of(all.get(0))) : Optional.empty();
    }

    /** Error codes that just mean "nothing to pay this merchant right now"; no ops item. */
    private static final java.util.Set<String> AUTO_WITHDRAWAL_SKIP_CODES = java.util.Set.of(
            "insufficient_funds", "merchant_not_active", "GLOBAL_KILL_SWITCH_ACTIVE",
            "MERCHANT_KILL_SWITCH_ACTIVE", "payout_velocity_ceiling_exceeded", "pending_approval");

    /**
     * Pays out the available balance of every merchant on automatic withdrawal. Returns the batches created.
     * Each merchant is isolated: a refusal or error for one (risk block, sanctions match, rail outage) is
     * recorded for operations and the run carries on, so it can never hold up every merchant after it.
     */
    public List<Payouts.Batch> runAutomatic() {
        List<UUID> candidates = ledger.ownersWithBalance("merchant", "available", Ledger.GHS);
        List<Payouts.Batch> created = new ArrayList<>();
        for (UUID merchant : candidates) {
            try {
                Payouts.Batch batch = runAutomaticFor(merchant);
                if (batch != null) created.add(batch);
            } catch (ApiException e) {
                if (AUTO_WITHDRAWAL_SKIP_CODES.contains(e.code())) continue;
                autoWithdrawalFailed(merchant, e.code(), e.getMessage());
            } catch (RuntimeException e) {
                autoWithdrawalFailed(merchant, e.getClass().getSimpleName(), e.getMessage());
            }
        }
        return created;
    }

    Payouts.Batch runAutomaticFor(UUID merchant) {
        Effective policy = effective(merchant);
        if (!policy.mode().equals("automatic")) return null;
        var destination = autoDestination(merchant, policy.destinationId());
        if (destination.isEmpty()) {
            ops.raise("auto_withdrawal_no_destination", "medium", "merchant:" + merchant, Map.of(
                    "note", "Automatic withdrawal is on but the merchant has no single verified destination"));
            return null;
        }
        Payouts.Batch batch = tx.execute(s -> {
            String availCode = Ledger.code("merchant", merchant, "available", Ledger.GHS);
            long available = ledger.lockBalance(availCode);
            if (available <= 0 || available < policy.minAmount()) return null;
            if (dualControl != null && dualControl.enforced() && available >= settingValues().getLong(PayoutSettings.LARGE_PAYOUT)) {
                long existingPending = db.sql("""
                        SELECT count(*) FROM maker_checker_proposal
                        WHERE action_type = 'LARGE_PAYOUT'
                          AND resource_type = 'withdrawal'
                          AND merchant_id = :m
                          AND status = 'PENDING'
                          AND expires_at > now()""")
                        .param("m", merchant).query(Long.class).single();
                if (existingPending > 0) {
                    return null;
                }
                dualControl.hold("LARGE_PAYOUT", "withdrawal", merchant.toString(), merchant,
                        Map.of("merchantId", merchant.toString(),
                                "amount", available,
                                "destinationId", destination.get().id().toString(),
                                "idempotencyKey", "auto-withdrawal-" + UUID.randomUUID()),
                        "large automatic withdrawal",
                        new com.elepay.identity.Actor(SYSTEM_ACTOR, Set.of(), null, null));
            }
            return payouts.create("merchant", merchant, List.of(new Payouts.Item(
                    "auto-withdrawal-" + UUID.randomUUID(), available, destination.get().destination(), null,
                    destination.get().verifiedName())), null, SYSTEM_ACTOR);
        });
        if (batch == null) return null;
        try {
            payouts.submit(batch.id());
        } catch (RuntimeException e) {
            // The batch and its debit are committed; rail recovery resubmits created rail transactions.
            autoWithdrawalFailed(merchant, "submit_failed", e.getMessage());
        }
        return payouts.batch(batch.id());
    }

    private void autoWithdrawalFailed(UUID merchant, String code, String message) {
        log.warn("Automatic withdrawal for merchant {} failed ({}): {}", merchant, code, message);
        try {
            // One open item per merchant (OpsQueue de-duplicates on kind + subject); medium so a failure that
            // repeats every run does not page on-call every minute.
            ops.raise("auto_withdrawal_failed", "medium", "merchant:" + merchant, Map.of(
                    "code", code == null ? "unknown" : code,
                    "message", message == null ? "" : message.length() > 300 ? message.substring(0, 300) : message));
        } catch (RuntimeException alertFailure) {
            log.error("Could not record auto_withdrawal_failed for merchant {}: {}", merchant, alertFailure.getMessage());
        }
    }

    /**
     * Longest a merchant's settled (available) money may stay with ELEPAY before an alert. BoG Notice
     * BG/GOV/SEC/2026/43 requires merchant funds to be settled to the merchant's bank account within the
     * settlement period agreed in the merchant SLA; set this to that period.
     */
    /** Days settled money may wait before an overdue alert (Settings → Payouts). */
    private int maxHoldDays() {
        return settingValues().getInt(PayoutSettings.MAX_HOLD_DAYS);
    }

    /**
     * Raises a {@code merchant_settlement_overdue} alert for every merchant whose oldest unpaid settled money
     * is older than {@link #maxHoldDays()}. Money is matched first-in, first-out: the available balance is made
     * of the most recent credits, so the oldest credit still needed to cover it dates the oldest unpaid money.
     * Typical causes: merchant on "on request" never withdraws, no single verified destination, kill switch
     * or velocity ceiling skipping automatic withdrawals.
     */
    public List<UUID> flagOverdueSettlements() {
        java.time.OffsetDateTime cutoff = java.time.OffsetDateTime.now().minusDays(maxHoldDays());
        List<UUID> overdue = new ArrayList<>();
        for (UUID merchant : ledger.ownersWithBalance("merchant", "available", Ledger.GHS)) {
            String account = Ledger.code("merchant", merchant, "available", Ledger.GHS);
            long balance = ledger.balance(account);
            if (balance <= 0) continue;
            Optional<java.time.OffsetDateTime> oldest = ledger.oldestUnspentCreditAt(account);
            if (oldest.isPresent() && oldest.get().isBefore(cutoff)) {
                overdue.add(merchant);
                ops.raise("merchant_settlement_overdue", "high", "merchant:" + merchant, Map.of(
                        "availableAmount", balance,
                        "oldestUnpaidSince", oldest.get().toString(),
                        "maxHoldDays", maxHoldDays(),
                        "payoutMode", effective(merchant).mode()));
            }
        }
        return overdue;
    }

    @Scheduled(fixedDelayString = "${elepay.settlement.overdue-check-ms:3600000}",
            initialDelayString = "${elepay.settlement.overdue-check-ms:3600000}")
    void scheduledOverdueCheck() {
        if (jobLock != null) {
            jobLock.runIfLeader("merchant-settlement-overdue", this::flagOverdueSettlements);
        } else {
            flagOverdueSettlements();
        }
    }

    @Scheduled(fixedDelayString = "${elepay.payouts.auto-ms:60000}", initialDelayString = "${elepay.payouts.auto-ms:60000}")
    void scheduledRun() {
        if (!autoEnabled) return;
        if (jobLock != null) {
            jobLock.runIfLeader("payout-auto-run", this::runAutomatic);
        } else {
            runAutomatic();
        }
    }
}
