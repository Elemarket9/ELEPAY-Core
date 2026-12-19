package com.elepay.checkout;

import com.elepay.checkout.CheckoutService.Allocation;
import com.elepay.checkout.CheckoutService.Checkout;
import com.elepay.checkout.CheckoutService.ReserveRelease;
import com.elepay.checkout.CheckoutService.SettlementBatch;
import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.elepay.common.Idempotency;
import com.elepay.common.References;
import com.elepay.ledger.Ledger;
import com.elepay.ledger.Ledger.Leg;
import com.elepay.merchant.MerchantAccess;
import com.elepay.outbox.Outbox;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Delivery confirmation (escrow release trigger), due settlement batches with multi-currency
 * deferred revenue recognition, and conditional merchant reserve release.
 */
@Service
class CheckoutReserveService {
    private final JdbcClient db;
    private final Ledger ledger;
    private final MerchantAccess merchants;
    private final Outbox outbox;
    private final Audit audit;
    private final CheckoutConfigService config;
    private final CheckoutStore store;

    CheckoutReserveService(JdbcClient db, Ledger ledger, MerchantAccess merchants, Outbox outbox,
                           Audit audit, CheckoutConfigService config, CheckoutStore store) {
        this.db = db;
        this.ledger = ledger;
        this.merchants = merchants;
        this.outbox = outbox;
        this.audit = audit;
        this.config = config;
        this.store = store;
    }

    /**
     * The marketplace confirms that lines were delivered (all held lines when {@code lines} is empty). A
     * delivered line becomes due for settlement after the seller's settlement delay; with a delay of zero
     * the next settlement run releases it. Repeat confirmations are no-ops.
     */
    @Transactional
    Checkout confirmDelivery(UUID collector, String reference, List<Integer> lines, String actor) {
        Checkout c = store.load(reference, true);
        if (!c.collectorId().equals(collector)) throw ApiException.notFound("Checkout not found");
        if (!c.status().equals("paid")) throw ApiException.conflict("not_paid", "Only paid orders can be delivered");
        List<Allocation> targets;
        if (lines == null || lines.isEmpty()) {
            targets = c.allocations().stream().filter(Allocation::holdUntilDelivered).toList();
        } else {
            targets = lines.stream().distinct().map(l -> CheckoutStore.allocation(c, l)).toList();
        }
        List<Integer> confirmed = new ArrayList<>();
        for (Allocation a : targets) {
            if (!a.holdUntilDelivered()) {
                throw ApiException.badRequest("not_held", "Line " + a.line() + " is not held for delivery");
            }
            if (a.deliveredAt() != null || a.refunded() == a.amount()) continue;
            db.sql("""
                    UPDATE checkout_allocation SET delivered_at = now(), delivery_confirmed_by = :by
                    WHERE checkout_id = :c AND line = :l AND delivered_at IS NULL""")
                    .param("by", actor).param("c", c.id()).param("l", a.line()).update();
            confirmed.add(a.line());
        }
        if (!confirmed.isEmpty()) {
            audit.record(actor, "checkout.delivered", "checkout:" + reference, Map.of("lines", confirmed));
            outbox.publish("checkout", reference, "checkout.delivered",
                    Map.of("reference", reference, "lines", confirmed), CheckoutStore.recipients(c));
        }
        return store.load(c.id(), false);
    }

    @Transactional
    List<SettlementBatch> settleDue(boolean force, UUID onlyMerchant) {
        return settleDue(force, onlyMerchant, null);
    }

    /**
     * Settles due lines: each seller's net and each marketplace's share move from pending to available, one
     * batch per merchant, and ELEPAY's deferred fee for those lines is recognised as revenue. A line held for
     * delivery is due only once the marketplace has confirmed delivery and the seller's settlement delay has passed.
     * The order's delivery deadline is informational: a passed deadline is never treated as delivery and never
     * releases funds or fees. {@code force} skips the delay but never the delivery hold.
     */
    @Transactional
    List<SettlementBatch> settleDue(boolean force, UUID onlyMerchant, UUID onlyCheckout) {
        List<SettlementBatch> batches = new ArrayList<>(settleCheckouts(force, onlyMerchant, onlyCheckout));
        if (onlyCheckout == null) batches.addAll(settleMandates(force, onlyMerchant));
        return batches;
    }

    /** Moves collected mandate charges from pending to available once the merchant's settlement delay has passed. */
    private List<SettlementBatch> settleMandates(boolean force, UUID onlyMerchant) {
        record Charge(UUID id, long amount) {}
        record Key(UUID merchant, String currency) {}
        List<Key> owners = db.sql("""
                SELECT DISTINCT m.merchant_id, m.currency
                FROM mandate_charge c JOIN mandate m ON m.id = c.mandate_id
                WHERE c.status = 'succeeded' AND c.settlement_batch IS NULL
                  AND (CAST(:merchant AS uuid) IS NULL OR m.merchant_id = CAST(:merchant AS uuid))
                ORDER BY m.merchant_id, m.currency""")
                .param("merchant", onlyMerchant)
                .query((rs, i) -> new Key(rs.getObject(1, UUID.class), rs.getString(2).trim())).list();
        List<SettlementBatch> batches = new ArrayList<>();
        for (Key key : owners) {
            int hours = force ? 0 : merchants.find(key.merchant())
                    .map(MerchantAccess.Merchant::settlementDelayHours)
                    .orElseGet(config::defaultSettlementDelayHours);
            List<Charge> charges = db.sql("""
                    SELECT c.id, c.amount_pesewas
                    FROM mandate_charge c JOIN mandate m ON m.id = c.mandate_id
                    WHERE m.merchant_id = :m AND m.currency = :cur AND c.status = 'succeeded'
                      AND c.settlement_batch IS NULL
                      AND (:force OR c.paid_at + make_interval(hours => :hours) <= now())
                    ORDER BY c.paid_at, c.id LIMIT 500
                    FOR UPDATE OF c SKIP LOCKED""")
                    .param("m", key.merchant()).param("cur", key.currency()).param("force", force).param("hours", hours)
                    .query((rs, i) -> new Charge(rs.getObject(1, UUID.class), rs.getLong(2))).list();
            if (charges.isEmpty()) continue;
            long total = charges.stream().mapToLong(Charge::amount).reduce(0L, Math::addExact);
            SettlementBatch batch = postSettlement(key.merchant(), key.currency(), total, charges.size());
            db.sql("UPDATE mandate_charge SET settlement_batch = :b WHERE id IN (:ids)")
                    .param("b", batch.id()).param("ids", charges.stream().map(Charge::id).toList()).update();
            batches.add(batch);
        }
        return batches;
    }

    /** Posts one merchant's pending to available transfer and records its settlement batch. */
    private SettlementBatch postSettlement(UUID merchant, String currency, long total, int lines) {
        UUID id = UUID.randomUUID();
        String reference = References.next("ST");
        String pendingAcc = ledger.open("merchant", merchant, "pending", currency);
        String availableAcc = ledger.open("merchant", merchant, "available", currency);
        var posted = ledger.post(Ledger.Posting.of("settlement", id.toString(), "settlement", List.of(
                Leg.debit(pendingAcc, total),
                Leg.credit(availableAcc, total))).describedAs(reference));
        db.sql("""
                INSERT INTO settlement_batch (id, reference, merchant_id, amount, lines, journal_tx)
                VALUES (:id, :ref, :m, :amount, :lines, :tx)""")
                .param("id", id).param("ref", reference).param("m", merchant).param("amount", total)
                .param("lines", lines).param("tx", posted.transactionId()).update();
        outbox.publish("settlement", reference, "settlement.completed", Map.of("settlement", reference,
                "merchantId", merchant.toString(), "amount", total, "lines", lines,
                "currency", currency), Set.of(merchant));
        OffsetDateTime createdAt = db.sql("SELECT created_at FROM settlement_batch WHERE id = :id")
                .param("id", id).query(OffsetDateTime.class).single();
        return new SettlementBatch(id, reference, merchant, total, lines, posted.transactionId(), createdAt, currency);
    }

    private List<SettlementBatch> settleCheckouts(boolean force, UUID onlyMerchant, UUID onlyCheckout) {
        record Due(UUID checkout, int line, UUID merchant, UUID collector, long pending, long platform, long fee, String currency) {}
        record Candidate(UUID merchant, UUID checkout, int line) {}
        final int batchSize = 500;
        List<Due> due = new ArrayList<>(batchSize);
        Map<UUID, Integer> delays = new HashMap<>();
        Candidate cursor = null;
        // Advance past future rows without locking them. Checkout owns allocation reads;
        // the merchant module supplies seller delay policy through its public API.
        while (due.size() < batchSize) {
            List<Candidate> candidates = db.sql("""
                    SELECT a.merchant_id, a.checkout_id, a.line
                    FROM checkout_allocation a JOIN checkout c ON c.id = a.checkout_id
                    WHERE c.status = 'paid' AND (a.pending_amount > 0 OR a.platform_pending > 0 OR a.fee_deferred > 0)
                      AND (NOT a.hold_until_delivered OR a.delivered_at IS NOT NULL)
                      AND (CAST(:merchant AS uuid) IS NULL OR a.merchant_id = CAST(:merchant AS uuid))
                      AND (CAST(:checkout AS uuid) IS NULL OR a.checkout_id = CAST(:checkout AS uuid))
                      AND (CAST(:afterMerchant AS uuid) IS NULL
                           OR (a.merchant_id, a.checkout_id, a.line) >
                              (CAST(:afterMerchant AS uuid), CAST(:afterCheckout AS uuid), :afterLine))
                    ORDER BY a.merchant_id, a.checkout_id, a.line
                    LIMIT :pageSize""")
                    .param("merchant", onlyMerchant).param("checkout", onlyCheckout)
                    .param("afterMerchant", cursor == null ? null : cursor.merchant())
                    .param("afterCheckout", cursor == null ? null : cursor.checkout())
                    .param("afterLine", cursor == null ? 0 : cursor.line())
                    .param("pageSize", batchSize)
                    .query((rs, i) -> new Candidate(rs.getObject(1, UUID.class),
                            rs.getObject(2, UUID.class), rs.getInt(3))).list();
            if (candidates.isEmpty()) break;

            UUID[] checkouts = new UUID[candidates.size()];
            Integer[] lines = new Integer[candidates.size()];
            Integer[] hours = new Integer[candidates.size()];
            for (int i = 0; i < candidates.size(); i++) {
                Candidate x = candidates.get(i);
                checkouts[i] = x.checkout();
                lines[i] = x.line();
                hours[i] = force ? 0 : delays.computeIfAbsent(x.merchant(), id -> merchants.find(id)
                        .map(MerchantAccess.Merchant::settlementDelayHours)
                        .orElseGet(config::defaultSettlementDelayHours));
            }
            // Recheck eligibility when locking. A concurrent refund or settlement can
            // change an allocation between the cursor read and this statement.
            due.addAll(db.sql("""
                    SELECT a.checkout_id, a.line, a.merchant_id, c.collector_id, a.pending_amount,
                           a.platform_pending, a.fee_deferred, c.currency
                    FROM unnest(CAST(:checkouts AS uuid[]), CAST(:lines AS integer[]), CAST(:hours AS integer[]))
                           AS candidate(checkout_id, line, delay_hours)
                    JOIN checkout_allocation a ON a.checkout_id = candidate.checkout_id AND a.line = candidate.line
                    JOIN checkout c ON c.id = a.checkout_id
                    WHERE c.status = 'paid' AND (a.pending_amount > 0 OR a.platform_pending > 0 OR a.fee_deferred > 0)
                      AND (NOT a.hold_until_delivered OR a.delivered_at IS NOT NULL)
                      AND (:force OR (CASE WHEN a.hold_until_delivered THEN a.delivered_at ELSE c.paid_at END)
                                     + make_interval(hours => candidate.delay_hours) <= now())
                    ORDER BY a.merchant_id, a.checkout_id, a.line
                    LIMIT :remaining
                    FOR UPDATE OF a SKIP LOCKED""")
                    .param("checkouts", checkouts).param("lines", lines).param("hours", hours)
                    .param("force", force).param("remaining", batchSize - due.size())
                    .query((rs, i) -> new Due(rs.getObject(1, UUID.class), rs.getInt(2), rs.getObject(3, UUID.class),
                            rs.getObject(4, UUID.class), rs.getLong(5), rs.getLong(6), rs.getLong(7),
                            rs.getString(8) != null ? rs.getString(8).trim() : Ledger.GHS))
                    .list());
            if (candidates.size() < batchSize) break;
            cursor = candidates.getLast();
        }
        if (due.isEmpty()) return List.of();
        // Seller nets go to the seller's batch, marketplace shares to the marketplace's batch, grouped by currency.
        record BatchKey(UUID merchant, String currency) {}
        Map<BatchKey, Long> totals = new LinkedHashMap<>();
        Map<BatchKey, Integer> parts = new LinkedHashMap<>();
        for (Due d : due) {
            if (d.pending() > 0) {
                totals.merge(new BatchKey(d.merchant(), d.currency()), d.pending(), Math::addExact);
                parts.merge(new BatchKey(d.merchant(), d.currency()), 1, Integer::sum);
            }
            if (d.platform() > 0) {
                totals.merge(new BatchKey(d.collector(), d.currency()), d.platform(), Math::addExact);
                parts.merge(new BatchKey(d.collector(), d.currency()), 1, Integer::sum);
            }
        }
        Map<BatchKey, SettlementBatch> byBatch = new LinkedHashMap<>();
        for (var entry : totals.entrySet()) {
            byBatch.put(entry.getKey(), postSettlement(entry.getKey().merchant(), entry.getKey().currency(),
                    entry.getValue(), parts.get(entry.getKey())));
        }
        record FeeStripeKey(String currency, int stripe) {}
        Map<FeeStripeKey, Long> feesByKey = new LinkedHashMap<>();
        Map<FeeStripeKey, UUID> sampleCheckoutByKey = new LinkedHashMap<>();
        for (Due d : due) {
            if (d.fee() > 0) {
                FeeStripeKey key = new FeeStripeKey(d.currency(), ledger.stripeIndex(d.checkout()));
                feesByKey.merge(key, d.fee(), Math::addExact);
                sampleCheckoutByKey.putIfAbsent(key, d.checkout());
            }
        }
        Map<FeeStripeKey, UUID> feeTxByKey = new LinkedHashMap<>();
        for (var entry : feesByKey.entrySet()) {
            FeeStripeKey key = entry.getKey();
            String cur = key.currency();
            long curFees = entry.getValue();
            UUID sampleCheckout = sampleCheckoutByKey.get(key);
            UUID run = UUID.randomUUID();
            String deferredAcc = ledger.openStripedSystem("system:deferred_revenue:" + cur, "deferred_revenue", cur, true, sampleCheckout);
            String revenueAcc = ledger.openStripedSystem("system:revenue:" + cur, "revenue", cur, false, sampleCheckout);
            UUID txId = ledger.post(Ledger.Posting.of("fee-recognition", run.toString(), "fee_recognition", List.of(
                    Leg.debit(deferredAcc, curFees), Leg.credit(revenueAcc, curFees)))
                    .describedAs("Fees earned on settled lines (" + cur + ")")).transactionId();
            feeTxByKey.put(key, txId);
        }
        for (Due d : due) {
            SettlementBatch batch = byBatch.get(new BatchKey(d.pending() > 0 ? d.merchant() : d.collector(), d.currency()));
            FeeStripeKey feeKey = new FeeStripeKey(d.currency(), ledger.stripeIndex(d.checkout()));
            db.sql("""
                    UPDATE checkout_allocation SET settled_amount = settled_amount + pending_amount, pending_amount = 0,
                           platform_settled = platform_settled + platform_pending, platform_pending = 0,
                           fee_recognized = fee_recognized + fee_deferred, fee_deferred = 0,
                           settled_at = now(), settlement_tx = :tx, settlement_batch = :batch
                    WHERE checkout_id = :c AND line = :l""")
                    .param("tx", batch != null ? batch.journalTx() : feeTxByKey.get(feeKey))
                    .param("batch", batch != null ? batch.id() : null)
                    .param("c", d.checkout()).param("l", d.line()).update();
        }
        return new ArrayList<>(byBatch.values());
    }

    List<SettlementBatch> merchantSettlements(UUID merchantId) {
        List<SettlementBatch> batches = db.sql("""
                SELECT id, reference, merchant_id, amount, lines, journal_tx, created_at
                FROM settlement_batch WHERE merchant_id = :merchant
                ORDER BY created_at DESC, id DESC LIMIT 200""")
                .param("merchant", merchantId)
                .query((rs, i) -> new SettlementBatch(rs.getObject(1, UUID.class), rs.getString(2),
                        rs.getObject(3, UUID.class), rs.getLong(4), rs.getInt(5), rs.getObject(6, UUID.class),
                        rs.getObject(7, OffsetDateTime.class), null)).list();
        var currencies = ledger.singleCurrencies(batches.stream().map(SettlementBatch::journalTx).toList());
        return batches.stream().map(b -> new SettlementBatch(b.id(), b.reference(), b.merchantId(), b.amount(),
                b.lines(), b.journalTx(), b.createdAt(), currencies.get(b.journalTx()))).toList();
    }

    @Transactional
    ReserveRelease releaseReserve(UUID merchantId, String reference, int line, long amount, String reason, String actor) {
        return releaseReserve(merchantId, reference, line, amount, reason, actor, null);
    }

    @Transactional
    ReserveRelease releaseReserve(UUID merchantId, String reference, int line, long amount, String reason, String actor, String idempotencyKey) {
        Checkout c = store.load(reference, true);
        Allocation a = CheckoutStore.allocation(c, line);
        if (!c.collectorId().equals(merchantId)) {
            throw ApiException.notFound("Allocation not found");
        }
        if (!c.status().equals("paid")) {
            throw ApiException.conflict("not_paid", "Only paid checkouts have retained reserves");
        }
        if (amount <= 0) {
            throw ApiException.badRequest("invalid_amount", "Release amount must be positive");
        }
        long availableReserve = a.reserveAmount() - a.reserveReleased();
        if (amount > availableReserve) {
            throw ApiException.conflict("reserve_exceeded", "Release amount exceeds remaining reserve of " + availableReserve);
        }

        boolean settled = a.settledAt() != null && !a.awaitingDelivery();
        String reserved = Ledger.code("merchant", a.merchantId(), "reserved", Ledger.GHS);
        String target = ledger.open("merchant", a.merchantId(), settled ? "available" : "pending", Ledger.GHS);

        UUID releaseId = UUID.randomUUID();
        String ledgerKey = (idempotencyKey != null && !idempotencyKey.isBlank())
                ? Idempotency.sha256(merchantId + ":" + reference + ":" + line + ":" + idempotencyKey)
                : releaseId.toString();
        List<Leg> legs = List.of(
                Leg.debit(reserved, amount),
                Leg.credit(target, amount)
        );

        var posted = ledger.post(Ledger.Posting.of("reserve-release", ledgerKey, "reserve_release", legs)
                .describedAs("Reserve release for checkout " + reference + " line " + line)
                .withMetadata(Map.of("checkout", reference, "line", String.valueOf(line), "merchant", a.merchantId().toString())));

        if (posted.replay()) {
            return db.sql("""
                    SELECT id, checkout_id, line, merchant_id, amount, journal_tx
                    FROM settlement_reserve_release
                    WHERE journal_tx = :tx
                    LIMIT 1""")
                    .param("tx", posted.transactionId())
                    .query((rs, i) -> new ReserveRelease(
                            rs.getObject(1, UUID.class),
                            rs.getObject(2, UUID.class),
                            rs.getInt(3),
                            rs.getObject(4, UUID.class),
                            rs.getLong(5),
                            rs.getObject(6, UUID.class),
                            a.releaseStatus()))
                    .optional()
                    .orElse(new ReserveRelease(releaseId, c.id(), line, a.merchantId(), amount, posted.transactionId(), a.releaseStatus()));
        }

        String releaseStatus = (a.reserveReleased() + amount >= a.reserveAmount()) ? "RELEASED" : "PARTIALLY_RELEASED";
        db.sql("""
                UPDATE checkout_allocation
                SET reserve_released = reserve_released + :amt,
                    pending_amount = pending_amount + :pendingInc,
                    settled_amount = settled_amount + :settledInc,
                    release_status = :rstat
                WHERE checkout_id = :c AND line = :l""")
                .param("amt", amount)
                .param("pendingInc", settled ? 0L : amount)
                .param("settledInc", settled ? amount : 0L)
                .param("rstat", releaseStatus)
                .param("c", c.id()).param("l", line).update();

        db.sql("""
                INSERT INTO settlement_reserve_release (id, checkout_id, line, merchant_id, amount, journal_tx, reason, released_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """).params(releaseId, c.id(), line, a.merchantId(), amount, posted.transactionId(), reason, actor)
                .update();

        audit.record(actor, "checkout.reserve.released", "checkout:" + reference,
                Map.of("line", line, "amount", amount, "reason", String.valueOf(reason)));
        outbox.publish("checkout", reference, "checkout.reserve.released",
                Map.of("reference", reference, "line", line, "amount", amount), CheckoutStore.setOf(a.merchantId(), c.collectorId()));

        return new ReserveRelease(releaseId, c.id(), line, a.merchantId(), amount, posted.transactionId(), releaseStatus);
    }
}
