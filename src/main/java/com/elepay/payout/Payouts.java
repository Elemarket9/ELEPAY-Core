package com.elepay.payout;

import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.elepay.common.OpsQueue;
import com.elepay.common.References;
import com.elepay.ledger.Ledger;
import com.elepay.ledger.Ledger.Leg;
import com.elepay.operations.EmtechCapture;
import com.elepay.outbox.Outbox;
import com.elepay.rails.NameVerifications;
import com.elepay.rails.PayoutMerchantResolver;
import com.elepay.rails.RailEvents;
import com.elepay.rails.RailTransactions;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * Payouts from merchant or customer balances to MoMo or bank destinations.
 *
 * <p>Each item reserves its amount (available to reserved) before anything is
 * sent and carries its own rail reference, so items in a batch succeed, fail
 * or come back independently. Completion moves reserved funds to the rail;
 * failure releases them; a return credits them back to available. A retry is
 * a new item linked to one definitively failed or returned item and can only
 * be created once, so a recipient is never paid twice for the same item.
 */
@Service
public class Payouts implements PayoutMerchantResolver, com.elepay.common.MoneyControlsReport {
    private static final Set<String> MOMO = Set.of("mtn", "telecel", "airteltigo");
    public static final int MAX_BATCH = 500;

    private final JdbcClient db;
    private final Ledger ledger;
    private final RailTransactions rails;
    private final NameVerifications verifications;
    private final Outbox outbox;
    private final Audit audit;
    private final OpsQueue ops;
    private final ObjectMapper json;
    private final com.elepay.identity.KillSwitchService killSwitchService;
    private final PayoutVelocityService velocityService;
    private com.elepay.common.SanctionsScreener sanctionsScreening;
    private com.elepay.risk.RiskEngineService riskEngine;
    private com.elepay.merchant.MerchantAccess merchantAccess;

    private final org.springframework.context.ApplicationEventPublisher events;
    private final EmtechCapture regulatory;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSanctionsScreening(com.elepay.common.SanctionsScreener sanctionsScreening) {
        this.sanctionsScreening = sanctionsScreening;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRiskEngine(com.elepay.risk.RiskEngineService riskEngine) {
        this.riskEngine = riskEngine;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMerchantAccess(com.elepay.merchant.MerchantAccess merchantAccess) {
        this.merchantAccess = merchantAccess;
    }

    public static final com.elepay.common.SettingDefinition MAX_BATCH_SIZE = new com.elepay.common.SettingDefinition(
            "payouts.max_batch_size", "Payouts", "Payouts per batch",
            "Largest number of payouts in one batch, for JSON batches and pain.001 files alike.", "count",
            Integer.toString(MAX_BATCH), com.elepay.common.SettingDefinition.longBetween(1, 10_000));

    /** Registers the payout settings with the console. */
    @org.springframework.stereotype.Component
    static class Settings implements com.elepay.common.SettingDefinitions {
        @Override
        public List<com.elepay.common.SettingDefinition> settings() {
            return List.of(MAX_BATCH_SIZE);
        }
    }

    private com.elepay.common.PlatformSettings settings;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlatformSettings(com.elepay.common.PlatformSettings settings) {
        this.settings = settings;
    }

    /** Payout batch ceiling, set by operations in the console (Settings → Payouts). */
    public int maxBatch() {
        return Integer.parseInt(com.elepay.common.PlatformSettings.valueOf(settings, MAX_BATCH_SIZE));
    }
    private Set<String> momoNetworks = MOMO;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPayoutLimits(
            @org.springframework.beans.factory.annotation.Value("${elepay.payouts.momo-networks:mtn,telecel,airteltigo}") String momoNetworksCsv
    ) {
        if (momoNetworksCsv != null && !momoNetworksCsv.isBlank()) {
            Set<String> parsed = java.util.Arrays.stream(momoNetworksCsv.split(","))
                    .map(s -> s.trim().toLowerCase(java.util.Locale.ROOT))
                    .filter(s -> !s.isEmpty())
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            if (!parsed.isEmpty()) this.momoNetworks = parsed;
        }
    }

    Payouts(JdbcClient db, Ledger ledger, RailTransactions rails, NameVerifications verifications, Outbox outbox,
            Audit audit, OpsQueue ops, ObjectMapper json, org.springframework.context.ApplicationEventPublisher events,
            EmtechCapture regulatory,
            @org.springframework.beans.factory.annotation.Autowired(required = false) com.elepay.identity.KillSwitchService killSwitchService,
            @org.springframework.beans.factory.annotation.Autowired(required = false) PayoutVelocityService velocityService) {
        this.events = events;
        this.regulatory = regulatory;
        this.db = db;
        this.ledger = ledger;
        this.rails = rails;
        this.verifications = verifications;
        this.outbox = outbox;
        this.audit = audit;
        this.ops = ops;
        this.json = json;
        this.killSwitchService = killSwitchService;
        this.velocityService = velocityService;
    }

    /**
     * Names of the money-movement controls this bean was built without. Empty in a correctly wired application;
     * the production boot check refuses to start otherwise, because payouts
     * skip a control whose bean is absent.
     */
    @Override
    public String moneyComponentName() {
        return "Payouts";
    }

    @Override
    public java.util.List<String> missingMoneyControls() {
        java.util.List<String> missing = new java.util.ArrayList<>();
        if (killSwitchService == null) missing.add("KillSwitchService");
        if (riskEngine == null) missing.add("RiskEngineService");
        if (sanctionsScreening == null) missing.add("SanctionsScreener");
        return missing;
    }

    public record Destination(String type, String network, String accountNumber, String accountName) {}

    public record Item(String clientReference, long amount, Destination destination, String platform,
                       String confirmedName) {}

    public record Payout(UUID id, String reference, String clientReference, String ownerType, UUID ownerId,
                         long amount, String status, String verification, String verifiedName, String failureReason,
                         Destination destination, String platform, UUID retryOf, UUID batchId,
                         OffsetDateTime createdAt, OffsetDateTime completedAt) {}

    public record Batch(UUID id, String reference, int itemCount, long total, Map<String, Long> statusCounts,
                        List<Payout> items) {}

    static String bucket(String ownerType, UUID owner, String bucket) {
        return Ledger.code(ownerType, owner, bucket, Ledger.GHS);
    }

    Destination normalize(Destination d) {
        if (d == null || d.type() == null) throw ApiException.badRequest("invalid_destination", "A destination is required");
        if (d.accountName() == null || d.accountName().isBlank()) throw ApiException.badRequest("invalid_destination", "Account name is required");
        return switch (d.type()) {
            case "momo" -> {
                if (d.network() == null || !momoNetworks.contains(d.network())) throw ApiException.badRequest("invalid_network", "Choose mtn, telecel or airteltigo");
                yield new Destination("momo", d.network(), References.msisdn(d.accountNumber()), d.accountName());
            }
            case "bank" -> {
                if (d.network() == null || !d.network().matches("[A-Z0-9]{2,20}") || d.accountNumber() == null
                        || !d.accountNumber().matches("[0-9]{6,34}")) {
                    throw ApiException.badRequest("invalid_bank_account", "Select a bank and enter the full account number");
                }
                yield d;
            }
            default -> throw ApiException.badRequest("invalid_destination", "Use momo or bank");
        };
    }

    /**
     * Creates a batch (or a single payout when {@code items} has one entry and
     * {@code batchDescription} is null). Must run inside the caller's
     * idempotent transaction; returns rail transactions to submit after commit.
     */
    @Transactional
    public Batch create(String ownerType, UUID owner, List<Item> items, String batchDescription, String actor) {
        return create(ownerType, owner, items, batchDescription, actor, false);
    }

    @Transactional
    Batch create(String ownerType, UUID owner, List<Item> items, String batchDescription, String actor,
                 boolean makerCheckerApproved) {
        int maxBatch = maxBatch();
        if (items == null || items.isEmpty() || items.size() > maxBatch) {
            throw ApiException.badRequest("invalid_batch", "A batch needs 1 to " + maxBatch + " items");
        }
        Set<String> refs = new HashSet<>();
        long total = 0;
        for (Item item : items) {
            if (item.amount() <= 0) throw ApiException.badRequest("invalid_amount", "Payout amounts must be positive");
            if (item.clientReference() == null || item.clientReference().isBlank() || !refs.add(item.clientReference())) {
                throw ApiException.badRequest("invalid_reference", "Each item needs a unique reference");
            }
            try {
                total = Math.addExact(total, item.amount());
            } catch (ArithmeticException e) {
                throw ApiException.badRequest("amount_overflow", "Batch total amount exceeds maximum supported value");
            }
        }
        requireActiveMerchant(ownerType, owner);
        if (killSwitchService != null) {
            killSwitchService.requirePayoutsAllowed("merchant".equalsIgnoreCase(ownerType) ? owner : null);
        }
        UUID batchId = UUID.randomUUID();
        if (riskEngine != null) {
            String riskActor = "merchant".equalsIgnoreCase(ownerType)
                    ? "merchant:" + owner
                    : (actor != null ? actor : ownerType + ":" + owner);
            var assessment = riskEngine.assessTransaction(new com.elepay.risk.RiskEngineService.AssessmentRequest(
                    riskActor, batchId.toString(), "PAYOUT", total, Ledger.GHS,
                    owner.toString(), null, null, null, null, null, false, false, false, false, false, null));
            if (!makerCheckerApproved && assessment.decision() == com.elepay.risk.RiskDecision.REJECT) {
                throw ApiException.conflict("risk_blocked", "Payout blocked by risk engine: " + assessment.explanation());
            }
        }
        db.sql("""
                INSERT INTO payout_batch (id, reference, owner_type, owner_id, item_count, total, description, created_by)
                VALUES (:id, :ref, :ot, :o, :n, :t, :d, :by)""")
                .param("id", batchId).param("ref", References.next("PB")).param("ot", ownerType).param("o", owner)
                .param("n", items.size()).param("t", total).param("d", batchDescription).param("by", actor).update();
        long acceptedTotal = 0L;
        int acceptedCount = 0;
        for (Item item : items) {
            if (createItem(ownerType, owner, batchId, item, null, actor) != null) {
                acceptedTotal = Math.addExact(acceptedTotal, item.amount());
                acceptedCount++;
            }
        }
        if (velocityService != null && acceptedCount > 0) {
            velocityService.checkAndRecordOutflow(ownerType, owner, acceptedTotal, acceptedCount, actor);
        }
        audit.record(actor, "payout.batch_created", ownerType + ":" + owner, Map.of("batch", batchId.toString(),
                "items", items.size(), "total", total));
        return batch(batchId);
    }

    private UUID createItem(String ownerType, UUID owner, UUID batchId, Item item, UUID retryOf, String actor) {
        Destination d = normalize(item.destination());
        if (sanctionsScreening != null && sanctionsScreening.isSanctionedName(d.accountName())) {
            throw ApiException.conflict("sanctions_match",
                    "Payout destination failed sanctions screening: " + d.accountName());
        }
        String verification;
        String verifiedName = null;
        if (item.confirmedName() != null && !item.confirmedName().isBlank()) {
            verification = "confirmed";
            verifiedName = item.confirmedName().trim();
        } else {
            var v = verifications.verify(d.type(), d.network(), d.accountNumber());
            verification = switch (v.outcome()) {
                case VERIFIED -> "verified";
                case NOT_FOUND -> "not_found";
                case UNAVAILABLE -> "unverified";
            };
            verifiedName = v.name();
        }
        if (sanctionsScreening != null && verifiedName != null && !verifiedName.isBlank()
                && sanctionsScreening.isSanctionedName(verifiedName)) {
            throw ApiException.conflict("sanctions_match",
                    "Verified payout beneficiary failed sanctions screening: " + verifiedName);
        }
        UUID id = UUID.randomUUID();
        String reference = References.next("PO");
        String rail = rails.defaultRail();
        String destination = json.writeValueAsString(d);
        if (verification.equals("not_found")) {
            db.sql("""
                    INSERT INTO payout (id, reference, owner_type, owner_id, destination, amount, rail, status, requested_by,
                        batch_id, client_reference, platform, verification, failure_reason, retry_of)
                    VALUES (:id, :ref, :ot, :o, CAST(:dest AS jsonb), :amount, :rail, 'rejected', :by, :batch, :cref,
                        :platform, 'not_found', :reason, :retry)""")
                    .param("id", id).param("ref", reference).param("ot", ownerType).param("o", owner).param("dest", destination)
                    .param("amount", item.amount()).param("rail", rail).param("by", actor).param("batch", batchId)
                    .param("cref", item.clientReference()).param("platform", item.platform())
                    .param("reason", "The receiving network did not find this account").param("retry", retryOf).update();
            return null;
        }
        var reserved = ledger.post(Ledger.Posting.of("payout-reserve", id.toString(), "payout_reservation", List.of(
                Leg.debit(bucket(ownerType, owner, "available"), item.amount()),
                Leg.credit(bucket(ownerType, owner, "reserved"), item.amount()))).describedAs(reference));
        var railTx = rails.create(rail, "payout", "payout", id, item.amount(), new RailTransactions.Request(
                d.type(), d.type().equals("momo") ? d.accountNumber() : null, d.network(), null, null,
                "ELEPAY payout " + reference, null, d.accountName(), d.accountNumber(), d.type(), null, null));
        db.sql("""
                INSERT INTO payout (id, reference, owner_type, owner_id, destination, amount, rail, status, reservation_tx,
                    rail_tx, requested_by, batch_id, client_reference, platform, verification, verified_name, retry_of)
                VALUES (:id, :ref, :ot, :o, CAST(:dest AS jsonb), :amount, :rail, 'reserved', :rtx, :railtx, :by, :batch,
                    :cref, :platform, :verification, :vname, :retry)""")
                .param("id", id).param("ref", reference).param("ot", ownerType).param("o", owner).param("dest", destination)
                .param("amount", item.amount()).param("rail", railTx.rail()).param("rtx", reserved.transactionId())
                .param("railtx", railTx.id()).param("by", actor).param("batch", batchId).param("cref", item.clientReference())
                .param("platform", item.platform()).param("verification", verification).param("vname", verifiedName)
                .param("retry", retryOf).update();
        return id;
    }

    /** Submits every reserved item of a batch. Call after the creating transaction commits. */
    public void submit(UUID batchId) {
        if (killSwitchService != null) {
            var ownerRow = db.sql("SELECT owner_type, owner_id FROM payout_batch WHERE id = :b")
                    .param("b", batchId)
                    .query((rs, i) -> Map.entry(rs.getString(1), rs.getObject(2, UUID.class)))
                    .optional();
            UUID merchantId = ownerRow.filter(e -> "merchant".equalsIgnoreCase(e.getKey())).map(Map.Entry::getValue).orElse(null);
            killSwitchService.requirePayoutsAllowed(merchantId);
        }
        List<UUID> railTxs = db.sql("SELECT rail_tx FROM payout WHERE batch_id = :b AND rail_tx IS NOT NULL")
                .param("b", batchId).query(UUID.class).list();
        for (UUID railTx : railTxs) {
            if (rails.find(railTx).map(t -> t.status().equals("created")).orElse(false)) rails.submit(railTx);
        }
        for (UUID railTx : railTxs) {
            boolean sent = rails.find(railTx).map(t -> !t.status().equals("created")).orElse(false);
            if (sent) {
                db.sql("UPDATE payout SET status = 'submitted' WHERE batch_id = :b AND status = 'reserved' AND rail_tx = :t")
                        .param("b", batchId).param("t", railTx).update();
            }
        }
    }

    /** Status and client reference of an owner's payouts, for modules that show them (wallet history). */
    public record PayoutState(UUID id, String status, String clientReference) {}

    public Map<UUID, PayoutState> states(String ownerType, UUID owner, Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) return Map.of();
        Map<UUID, PayoutState> out = new HashMap<>();
        db.sql("""
                SELECT id, status, client_reference FROM payout
                WHERE owner_type = :t AND owner_id = :o AND id IN (:ids)""")
                .param("t", ownerType).param("o", owner).param("ids", ids)
                .query((rs, i) -> new PayoutState(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)))
                .list().forEach(p -> out.put(p.id(), p));
        return out;
    }

    /** The ledger transaction that reserved a payout's funds. */
    public Optional<UUID> reservationTx(UUID payoutId) {
        return db.sql("SELECT reservation_tx FROM payout WHERE id = :id").param("id", payoutId).query(UUID.class).optional();
    }

    /**
     * Retries a definitively failed or returned item as a new item with a new
     * rail reference. Rejected while the original is pending, unknown or paid.
     */
    @Transactional
    public Batch retry(String ownerType, UUID owner, String reference, String actor) {
        var original = db.sql("""
                SELECT id, status, amount, destination::text, client_reference, platform, batch_id, owner_type, owner_id
                FROM payout WHERE reference = :r FOR UPDATE""").param("r", reference)
                .query((rs, i) -> new Object[]{rs.getObject(1, UUID.class), rs.getString(2), rs.getLong(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), rs.getObject(7, UUID.class), rs.getString(8),
                        rs.getObject(9, UUID.class)})
                .optional().orElseThrow(() -> ApiException.notFound("Payout not found"));
        if (!original[7].equals(ownerType) || !original[8].equals(owner)) throw ApiException.notFound("Payout not found");
        String status = (String) original[1];
        if (!Set.of("failed", "returned").contains(status)) {
            throw ApiException.conflict("payout_not_retryable", status.equals("succeeded")
                    ? "This payout was already paid" : "This payout is " + status + "; wait for its final result");
        }
        long already = db.sql("SELECT count(*) FROM payout WHERE retry_of = :id").param("id", original[0])
                .query(Long.class).single();
        if (already > 0) throw ApiException.conflict("already_retried", "This payout was already retried");
        requireActiveMerchant(ownerType, owner);
        if (killSwitchService != null) {
            killSwitchService.requirePayoutsAllowed("merchant".equalsIgnoreCase(ownerType) ? owner : null);
        }
        Destination d = json.readValue((String) original[3], Destination.class);
        UUID batchId = UUID.randomUUID();
        db.sql("""
                INSERT INTO payout_batch (id, reference, owner_type, owner_id, item_count, total, description, created_by)
                VALUES (:id, :ref, :ot, :o, 1, :t, :d, :by)""")
                .param("id", batchId).param("ref", References.next("PB")).param("ot", ownerType).param("o", owner)
                .param("t", original[2]).param("d", "Retry of " + reference).param("by", actor).update();
        UUID createdId = createItem(ownerType, owner, batchId, new Item((String) original[4], (long) original[2], d,
                (String) original[5], null), (UUID) original[0], actor);
        if (velocityService != null && createdId != null) {
            velocityService.checkAndRecordOutflow(ownerType, owner, (long) original[2], 1, actor);
        }
        audit.record(actor, "payout.retried", ownerType + ":" + owner, Map.of("original", reference));
        return batch(batchId);
    }

    private void requireActiveMerchant(String ownerType, UUID owner) {
        if ("merchant".equalsIgnoreCase(ownerType) && merchantAccess != null) {
            var merchantOpt = merchantAccess.find(owner);
            if (merchantOpt.isPresent() && !"active".equalsIgnoreCase(merchantOpt.get().status())) {
                throw ApiException.conflict("merchant_not_active",
                        "The merchant account is " + merchantOpt.get().status());
            }
        }
    }

    // ---- rail outcomes ----------------------------------------------------------------------

    private record Locked(UUID id, String reference, String ownerType, UUID owner, long amount, String status,
                          UUID batch, OffsetDateTime createdAt) {}

    private Optional<Locked> lock(UUID id) {
        return db.sql("SELECT id, reference, owner_type, owner_id, amount, status, batch_id, created_at FROM payout WHERE id = :id FOR UPDATE")
                .param("id", id).query((rs, i) -> new Locked(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        rs.getObject(4, UUID.class), rs.getLong(5), rs.getString(6), rs.getObject(7, UUID.class),
                        rs.getObject(8, OffsetDateTime.class))).optional();
    }

    @EventListener
    @Transactional
    void onSucceeded(RailEvents.Succeeded event) {
        if (!event.purpose().equals("payout")) return;
        var p = lock(event.purposeId()).orElseThrow();
        if (!Set.of("reserved", "submitted").contains(p.status())) return;
        String clearing = ledger.openStripedSystem(Ledger.clearing(event.rail()), "clearing", Ledger.GHS, true, p.id());
        var posted = ledger.post(Ledger.Posting.of("payout-complete", p.id().toString(), "payout_completion", List.of(
                Leg.debit(bucket(p.ownerType(), p.owner(), "reserved"), p.amount()),
                Leg.credit(clearing, p.amount()))).describedAs(p.reference()));
        db.sql("UPDATE payout SET status = 'succeeded', completion_tx = :tx, completed_at = now() WHERE id = :id")
                .param("tx", posted.transactionId()).param("id", p.id()).update();
        publish(p, "payout.succeeded", null);
        regulatory.payout(p.id());
    }

    @EventListener
    @Transactional
    void onFailed(RailEvents.Failed event) {
        if (!event.purpose().equals("payout")) return;
        var p = lock(event.purposeId()).orElseThrow();
        if (!Set.of("reserved", "submitted").contains(p.status())) return;
        var posted = ledger.post(Ledger.Posting.of("payout-release", p.id().toString(), "payout_release", List.of(
                Leg.debit(bucket(p.ownerType(), p.owner(), "reserved"), p.amount()),
                Leg.credit(bucket(p.ownerType(), p.owner(), "available"), p.amount()))).describedAs(p.reference()));
        db.sql("UPDATE payout SET status = 'failed', completion_tx = :tx, completed_at = now(), failure_reason = :r WHERE id = :id")
                .param("tx", posted.transactionId()).param("r", event.reason()).param("id", p.id()).update();
        if (velocityService != null) {
            velocityService.releaseOutflow(p.amount(), p.createdAt());
        }
        publish(p, "payout.failed", event.reason());
        regulatory.payout(p.id());
    }

    @EventListener
    @Transactional
    void onReturned(RailEvents.Returned event) {
        if (!event.purpose().equals("payout")) return;
        var p = lock(event.purposeId()).orElseThrow();
        if (!p.status().equals("succeeded")) {
            ops.raise("payout_return_unexpected", "high", "payout:" + p.reference(), Map.of("status", p.status()));
            return;
        }
        String clearing = ledger.openStripedSystem(Ledger.clearing(event.rail()), "clearing", Ledger.GHS, true, p.id());
        var posted = ledger.post(Ledger.Posting.of("payout-return", p.id().toString(), "payout_return", List.of(
                Leg.debit(clearing, p.amount()),
                Leg.credit(bucket(p.ownerType(), p.owner(), "available"), p.amount()))).describedAs(p.reference()));
        db.sql("UPDATE payout SET status = 'returned', return_tx = :tx, failure_reason = :r WHERE id = :id")
                .param("tx", posted.transactionId()).param("r", event.reason()).param("id", p.id()).update();
        if (velocityService != null) {
            velocityService.releaseOutflow(p.amount(), p.createdAt());
        }
        ops.raise("payout_returned", "medium", "payout:" + p.reference(), Map.of("amount", p.amount(),
                "reason", String.valueOf(event.reason()), "note", "Funds are back in the owner's available balance"));
        publish(p, "payout.returned", event.reason());
        regulatory.payout(p.id());
    }

    private void publish(Locked p, String type, String reason) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("payout", p.reference());
        data.put("amount", p.amount());
        if (reason != null) data.put("reason", reason);
        outbox.publish("payout", p.reference(), type, data,
                p.ownerType().equals("merchant") ? Set.of(p.owner()) : Set.of());
        events.publishEvent(new PayoutEvents.StatusChanged(p.id(), p.ownerType(), p.owner(),
                type.substring(type.indexOf('.') + 1)));
    }

    // ---- reads ------------------------------------------------------------------------------

    public Batch batch(UUID id) {
        var head = db.sql("SELECT id, reference, item_count, total FROM payout_batch WHERE id = :id").param("id", id)
                .query((rs, i) -> new Object[]{rs.getObject(1, UUID.class), rs.getString(2), rs.getInt(3), rs.getLong(4)})
                .single();
        List<Payout> items = list("batch_id = :x", id, 1000);
        Map<String, Long> counts = new TreeMap<>();
        items.forEach(p -> counts.merge(p.status(), 1L, Long::sum));
        return new Batch((UUID) head[0], (String) head[1], (int) head[2], (long) head[3], counts, items);
    }

    public Optional<UUID> batchId(String ownerType, UUID owner, String reference) {
        return db.sql("SELECT id FROM payout_batch WHERE reference = :r AND owner_type = :t AND owner_id = :o")
                .param("r", reference).param("t", ownerType).param("o", owner).query(UUID.class).optional();
    }

    public List<Payout> forOwner(String ownerType, UUID owner, int limit) {
        return db.sql(SELECT + " WHERE owner_type = :t AND owner_id = :o ORDER BY created_at DESC LIMIT :l")
                .param("t", ownerType).param("o", owner).param("l", Math.max(1, Math.min(limit, 500))).query(this::map).list();
    }

    public Optional<Payout> forOwnerByReference(String ownerType, UUID owner, String reference) {
        return db.sql(SELECT + " WHERE owner_type = :t AND owner_id = :o AND reference = :r")
                .param("t", ownerType).param("o", owner).param("r", reference).query(this::map).optional();
    }

    public List<Payout> withdrawalsForOwner(String ownerType, UUID owner) {
        return db.sql(SELECT + " " + """
                 WHERE owner_type = :t AND owner_id = :o
                   AND (starts_with(client_reference, 'withdrawal-') OR starts_with(client_reference, 'auto-withdrawal-'))
                 ORDER BY created_at DESC, reference DESC LIMIT 500""")
                .param("t", ownerType).param("o", owner).query(this::map).list();
    }

    private List<Payout> list(String where, Object value, int limit) {
        return db.sql(SELECT + " WHERE " + where + " ORDER BY created_at, reference LIMIT :l")
                .param("x", value).param("l", limit).query(this::map).list();
    }

    private static final String SELECT = """
            SELECT id, reference, client_reference, owner_type, owner_id, amount, status, verification, verified_name,
                   failure_reason, destination::text, platform, retry_of, batch_id, created_at, completed_at FROM payout""";

    private Payout map(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Payout(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getObject(5, UUID.class), rs.getLong(6), rs.getString(7), rs.getString(8), rs.getString(9),
                rs.getString(10), json.readValue(rs.getString(11), Destination.class), rs.getString(12),
                rs.getObject(13, UUID.class), rs.getObject(14, UUID.class), rs.getObject(15, OffsetDateTime.class),
                rs.getObject(16, OffsetDateTime.class));
    }

    public Optional<Payout> payout(String reference) {
        return db.sql(SELECT + " WHERE reference = :r").param("r", reference).query(this::map).optional();
    }

    public Optional<String> findPayoutReference(UUID payoutId) {
        if (payoutId == null) return Optional.empty();
        return db.sql("SELECT reference FROM payout WHERE id = :id")
                .param("id", payoutId).query(String.class).optional();
    }

    /** Who a payout pays out for: {@code merchant} or {@code customer}, and the owner's id. */
    public record Owner(String type, UUID id) {}

    public Optional<Owner> findOwner(UUID payoutId) {
        if (payoutId == null) return Optional.empty();
        return db.sql("SELECT owner_type, owner_id FROM payout WHERE id = :id").param("id", payoutId)
                .query((rs, i) -> new Owner(rs.getString(1), rs.getObject(2, UUID.class))).optional();
    }

    @Override
    public Optional<UUID> findMerchantOwner(UUID payoutId) {
        if (payoutId == null) return Optional.empty();
        return db.sql("SELECT owner_id FROM payout WHERE id = :id AND owner_type = 'merchant'")
                .param("id", payoutId).query(UUID.class).optional();
    }

    public boolean isRetryEligible(String reference) {
        var p = payout(reference);
        if (p.isEmpty()) return false;
        String status = p.get().status();
        if (!Set.of("failed", "returned").contains(status)) return false;
        long retried = db.sql("SELECT count(*) FROM payout WHERE retry_of = :id")
                .param("id", p.get().id()).query(Long.class).single();
        return retried == 0;
    }
}
