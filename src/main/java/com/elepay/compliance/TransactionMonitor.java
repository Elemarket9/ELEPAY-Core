package com.elepay.compliance;

import com.elepay.checkout.CheckoutPaidEvent;
import com.elepay.common.OpsQueue;
import com.elepay.rails.RailEvents;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Feeds completed money movements into AML transaction monitoring and structuring detection (bug-hunt I1).
 *
 * <ul>
 *   <li>Wallet top-ups (customer inflow), checkout payments (merchant inflow) and payouts (owner outflow).</li>
 *   <li>Runs after the payment has committed, in its own transaction: monitoring can never delay or roll back
 *       a payment. A monitoring failure is logged and raised to operations, never swallowed.</li>
 *   <li>Each movement is recorded once in {@code aml_monitoring_event} (idempotent on its source), which is the
 *       history the rules evaluate: dormancy, 30-day baseline, 15-minute rapid movement, 24-hour structuring.</li>
 *   <li>Velocity spikes need a month of history and at least GHS 5,000; structuring applies to customers.</li>
 *   <li>High and critical cases raise an operations item for the compliance team.</li>
 * </ul>
 */
@Service
public class TransactionMonitor {
    private static final Logger log = LoggerFactory.getLogger(TransactionMonitor.class);

    /** GHS 5,000: below this a velocity spike is not worth a case. */
    static final long VELOCITY_FLOOR_PESEWAS = 500_000L;

    private final JdbcClient db;
    private final AmlMonitoringService aml;
    private final StructuringDetectionService structuring;
    private final OpsQueue ops;
    private final TransactionTemplate tx;
    private final com.elepay.wallet.CustomerDirectory customers;
    private final com.elepay.payout.Payouts payouts;
    private final com.elepay.checkout.CheckoutLookup checkouts;
    private final long velocityFloorPesewas;

    private com.elepay.common.SettingValues liveSettings;

    /** Business thresholds are console settings (maker-checker), not environment variables. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlatformSettings(com.elepay.common.PlatformSettings platformSettings) {
        this.liveSettings = platformSettings;
    }

    private long velocityFloorPesewas() {
        return liveSettings != null ? liveSettings.getLong(ComplianceSettings.VELOCITY_FLOOR) : velocityFloorPesewas;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public TransactionMonitor(JdbcClient db, AmlMonitoringService aml, StructuringDetectionService structuring,
                              OpsQueue ops, PlatformTransactionManager tm,
                              com.elepay.wallet.CustomerDirectory customers, com.elepay.payout.Payouts payouts,
                              com.elepay.checkout.CheckoutLookup checkouts) {
        this(db, aml, structuring, ops, tm, customers, payouts, checkouts, VELOCITY_FLOOR_PESEWAS);
    }

    public TransactionMonitor(JdbcClient db, AmlMonitoringService aml, StructuringDetectionService structuring,
                              OpsQueue ops, PlatformTransactionManager tm,
                              com.elepay.wallet.CustomerDirectory customers, com.elepay.payout.Payouts payouts,
                              com.elepay.checkout.CheckoutLookup checkouts,
                              long velocityFloorPesewas) {
        this.customers = customers;
        this.payouts = payouts;
        this.checkouts = checkouts;
        this.db = db;
        this.aml = aml;
        this.structuring = structuring;
        this.ops = ops;
        this.tx = new TransactionTemplate(tm);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.velocityFloorPesewas = velocityFloorPesewas >= 0 ? velocityFloorPesewas : VELOCITY_FLOOR_PESEWAS;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onRailSucceeded(RailEvents.Succeeded event) {
        if (event.purposeId() == null) return;
        guarded("rail:" + event.railTxId(), () -> {
            if ("charge".equals(event.direction()) && "wallet_topup".equals(event.purpose())) {
                customers.customerOfOperation(event.purposeId())
                        .ifPresent(customer -> record("customer", customer, "INFLOW", event.amount(),
                                "wallet_topup", "rail:" + event.railTxId()));
            } else if ("payout".equals(event.direction()) && "payout".equals(event.purpose())) {
                payouts.findOwner(event.purposeId())
                        .ifPresent(o -> record(o.type(), o.id(), "OUTFLOW", event.amount(),
                                "payout", "rail:" + event.railTxId()));
            }
        });
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onCheckoutPaid(CheckoutPaidEvent event) {
        if (event.checkoutId() == null || event.amountPesewas() <= 0) return;
        guarded("checkout:" + event.checkoutId(), () ->
                checkouts.collectorOf(event.checkoutId())
                        .ifPresent(merchant -> record("merchant", merchant, "INFLOW", event.amountPesewas(),
                                "checkout", "checkout:" + event.checkoutId())));
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onPosPaid(com.elepay.checkout.PosCheckoutGateway.CheckoutPaidEvent event) {
        if (event.merchantId() == null || event.reference() == null || event.amount() <= 0) return;
        guarded("pos:" + event.reference(), () -> record("merchant", event.merchantId(), "INFLOW", event.amount(),
                "pos_checkout", "pos:" + event.reference()));
    }

    /** Records one movement and evaluates the rules for its subject. Visible for tests. */
    void record(String subjectType, UUID subject, String direction, long amount, String source, String sourceRef) {
        // One subject at a time: the open-case checks below are check-then-insert, so two payments for the same
        // subject evaluated concurrently could otherwise both open a case.
        db.sql("SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtext(:k))) l")
                .param("k", "aml:" + subjectType + ":" + subject).query(Integer.class).single();
        UUID id = UUID.randomUUID();
        Optional<OffsetDateTime> recordedAt = db.sql("""
                INSERT INTO aml_monitoring_event (id, subject_type, subject_id, direction, amount_pesewas, source, source_ref)
                VALUES (:id, :t, :s, :d, :a, :src, :ref)
                ON CONFLICT (source_ref) DO NOTHING
                RETURNING occurred_at""")
                .param("id", id).param("t", subjectType).param("s", subject).param("d", direction)
                .param("a", amount).param("src", source).param("ref", sourceRef)
                .query(OffsetDateTime.class).optional();
        if (recordedAt.isEmpty()) return; // already monitored (duplicate event)
        Instant now = recordedAt.get().toInstant();
        Instant baselineFrom = now.minusSeconds(30L * 86_400);

        // History is aggregated in SQL so busy merchants are measured on all of it, not a truncated sample.
        record Stats(Instant firstSeen, Instant lastActivity, long thirtyDayVolume) {}
        Stats stats = db.sql("""
                SELECT min(occurred_at), max(occurred_at),
                       coalesce(sum(amount_pesewas) FILTER (WHERE occurred_at > :from), 0)
                FROM aml_monitoring_event
                WHERE subject_type = :t AND subject_id = :s AND id <> :id""")
                .param("t", subjectType).param("s", subject).param("id", id)
                .param("from", OffsetDateTime.ofInstant(baselineFrom, java.time.ZoneOffset.UTC))
                .query((rs, i) -> new Stats(instant(rs.getObject(1, OffsetDateTime.class)),
                        instant(rs.getObject(2, OffsetDateTime.class)), rs.getLong(3)))
                .single();

        // A daily average means something only with a month of history, and a spike only matters above a floor;
        // otherwise every second payment of a new or occasional user would be a "4x spike".
        boolean monthOfHistory = stats.firstSeen() != null && !stats.firstSeen().isAfter(baselineFrom);
        long baseline = monthOfHistory && amount >= velocityFloorPesewas() ? stats.thirtyDayVolume() / 30 : 0;

        // Rapid movement compares an outflow with the inflows of the last 15 minutes.
        List<AmlMonitoringService.AmlEvent> recent = !"OUTFLOW".equals(direction) ? List.of() : db.sql("""
                SELECT id, amount_pesewas, occurred_at FROM aml_monitoring_event
                WHERE subject_type = :t AND subject_id = :s AND id <> :id AND direction = 'INFLOW'
                  AND occurred_at > :from
                ORDER BY occurred_at DESC LIMIT 500""")
                .param("t", subjectType).param("s", subject).param("id", id)
                .param("from", OffsetDateTime.ofInstant(now.minusSeconds(15 * 60), java.time.ZoneOffset.UTC))
                .query((rs, i) -> new AmlMonitoringService.AmlEvent(rs.getObject(1, UUID.class), subject, "INFLOW",
                        rs.getLong(2), "GHS", null, null, 0, rs.getObject(3, OffsetDateTime.class).toInstant()))
                .list();
        var event = new AmlMonitoringService.AmlEvent(id, subject, direction, amount, "GHS", null,
                stats.lastActivity(), baseline, now);
        List<String> opened = new ArrayList<>();
        for (var c : aml.evaluateTransaction(event, recent, subjectType)) {
            if ("HIGH".equals(c.priority()) || "CRITICAL".equals(c.priority())) opened.add(c.caseNumber());
        }

        // Structuring is a customer pattern: a merchant receiving many small payments from many payers is normal.
        if ("INFLOW".equals(direction) && "customer".equals(subjectType)) {
            List<StructuringDetectionService.TransactionRecord> day = db.sql("""
                    SELECT id, amount_pesewas, occurred_at FROM aml_monitoring_event
                    WHERE subject_type = :t AND subject_id = :s AND direction = 'INFLOW' AND occurred_at > :from
                    ORDER BY occurred_at DESC LIMIT 1000""")
                    .param("t", subjectType).param("s", subject)
                    .param("from", OffsetDateTime.ofInstant(now.minusSeconds(86_400), java.time.ZoneOffset.UTC))
                    .query((rs, i) -> new StructuringDetectionService.TransactionRecord(rs.getObject(1, UUID.class),
                            subject, rs.getLong(2), "GHS", rs.getObject(3, OffsetDateTime.class).toInstant()))
                    .list();
            var alert = structuring.evaluateCustomerTransactions(subject, day, subjectType);
            if (alert != null) opened.add(alert.caseNumber());
        }

        for (String caseNumber : opened) {
            ops.raise("aml_case_opened", "high", "compliance_case:" + caseNumber, Map.of(
                    "subjectType", subjectType, "subjectId", subject.toString(), "source", source));
        }
    }

    private static Instant instant(OffsetDateTime t) {
        return t == null ? null : t.toInstant();
    }

    private void guarded(String ref, Runnable work) {
        try {
            tx.executeWithoutResult(s -> work.run());
        } catch (RuntimeException e) {
            // The monitoring transaction rolled back; record the failure in a fresh one so it is never silent.
            log.error("Transaction monitoring failed for {}: {}", ref, e.getMessage(), e);
            try {
                ops.raise("aml_monitoring_failed", "high", "monitoring:" + ref, Map.of(
                        "error", e.getClass().getSimpleName(),
                        "message", Optional.ofNullable(e.getMessage()).orElse("")));
            } catch (RuntimeException alert) {
                log.error("Could not raise aml_monitoring_failed for {}: {}", ref, alert.getMessage());
            }
        }
    }
}
