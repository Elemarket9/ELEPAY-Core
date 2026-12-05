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

    public TransactionMonitor(JdbcClient db, AmlMonitoringService aml, StructuringDetectionService structuring,
                              OpsQueue ops, PlatformTransactionManager tm,
                              com.elepay.wallet.CustomerDirectory customers, com.elepay.payout.Payouts payouts,
                              com.elepay.checkout.CheckoutLookup checkouts) {
        this.customers = customers;
        this.payouts = payouts;
        this.checkouts = checkouts;
        this.db = db;
        this.aml = aml;
        this.structuring = structuring;
        this.ops = ops;
        this.tx = new TransactionTemplate(tm);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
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
        UUID id = UUID.randomUUID();
        int inserted = db.sql("""
                INSERT INTO aml_monitoring_event (id, subject_type, subject_id, direction, amount_pesewas, source, source_ref)
                VALUES (:id, :t, :s, :d, :a, :src, :ref)
                ON CONFLICT (source_ref) DO NOTHING""")
                .param("id", id).param("t", subjectType).param("s", subject).param("d", direction)
                .param("a", amount).param("src", source).param("ref", sourceRef).update();
        if (inserted == 0) return; // already monitored (duplicate event)

        record Movement(UUID id, String direction, long amount, Instant at) {}
        List<Movement> history = db.sql("""
                SELECT id, direction, amount_pesewas, occurred_at FROM aml_monitoring_event
                WHERE subject_type = :t AND subject_id = :s AND occurred_at > now() - interval '400 days'
                ORDER BY occurred_at DESC LIMIT 5000""")
                .param("t", subjectType).param("s", subject)
                .query((rs, i) -> new Movement(rs.getObject(1, UUID.class), rs.getString(2), rs.getLong(3),
                        rs.getObject(4, OffsetDateTime.class).toInstant()))
                .list();
        Instant now = history.stream().filter(m -> m.id().equals(id)).map(Movement::at).findFirst().orElse(Instant.now());
        List<Movement> prior = history.stream().filter(m -> !m.id().equals(id)).toList();

        Instant lastActivity = prior.isEmpty() ? null : prior.get(0).at();
        Instant baselineFrom = now.minusSeconds(30L * 86_400);
        long thirtyDayVolume = prior.stream().filter(m -> m.at().isAfter(baselineFrom)).mapToLong(Movement::amount).sum();
        // A daily average means something only with a month of history, and a spike only matters above a floor;
        // otherwise every second payment of a new or occasional user would be a "4x spike".
        boolean monthOfHistory = !prior.isEmpty() && !prior.get(prior.size() - 1).at().isAfter(baselineFrom);
        long baseline = monthOfHistory && amount >= VELOCITY_FLOOR_PESEWAS ? thirtyDayVolume / 30 : 0;

        List<AmlMonitoringService.AmlEvent> recent = prior.stream()
                .filter(m -> m.at().isAfter(now.minusSeconds(15 * 60)))
                .map(m -> new AmlMonitoringService.AmlEvent(m.id(), subject, m.direction(), m.amount(), "GHS",
                        null, null, 0, m.at()))
                .toList();
        var event = new AmlMonitoringService.AmlEvent(id, subject, direction, amount, "GHS", null, lastActivity,
                baseline, now);
        List<String> opened = new ArrayList<>();
        for (var c : aml.evaluateTransaction(event, recent, subjectType)) {
            if ("HIGH".equals(c.priority()) || "CRITICAL".equals(c.priority())) opened.add(c.caseNumber());
        }

        // Structuring is a customer pattern: a merchant receiving many small payments from many payers is normal.
        if ("INFLOW".equals(direction) && "customer".equals(subjectType)) {
            Instant dayAgo = now.minusSeconds(86_400);
            List<StructuringDetectionService.TransactionRecord> day = history.stream()
                    .filter(m -> "INFLOW".equals(m.direction()) && m.at().isAfter(dayAgo))
                    .map(m -> new StructuringDetectionService.TransactionRecord(m.id(), subject, m.amount(), "GHS", m.at()))
                    .toList();
            var alert = structuring.evaluateCustomerTransactions(subject, day, subjectType);
            if (alert != null) opened.add(alert.caseNumber());
        }

        for (String caseNumber : opened) {
            ops.raise("aml_case_opened", "high", "compliance_case:" + caseNumber, Map.of(
                    "subjectType", subjectType, "subjectId", subject.toString(), "source", source));
        }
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
