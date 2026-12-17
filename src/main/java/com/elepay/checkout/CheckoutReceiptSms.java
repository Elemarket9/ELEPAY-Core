package com.elepay.checkout;

import com.elepay.common.RuntimeMode;
import com.elepay.common.VerificationDelivery;
import jakarta.annotation.PreDestroy;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Transactional payer receipt queue; carrier latency never holds a checkout transaction open. */
@Service
class CheckoutReceiptSms {
    private static final Logger log = LoggerFactory.getLogger(CheckoutReceiptSms.class);
    private static final Pattern GHANA_PHONE = Pattern.compile("233[1-9][0-9]{8}");
    private final JdbcClient db;
    private final VerificationDelivery gateway;
    private final boolean production;
    private final boolean enabled;
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(
            Thread.ofVirtual().name("checkout-receipt-sms").factory());

    CheckoutReceiptSms(JdbcClient db, VerificationDelivery gateway, Environment env,
                       @Value("${elepay.checkout.receipt-sms.enabled:false}") boolean requested) {
        this.db = db;
        this.gateway = gateway;
        this.production = RuntimeMode.isProduction(env);
        this.enabled = requested && production;
        if (enabled) gateway.requireReceiptSmsGateway();
    }

    boolean enabled() {
        return enabled;
    }

    void queue(UUID event, UUID checkout, String normalizedPhone, long totalPesewas) {
        if (!enabled || normalizedPhone == null || !GHANA_PHONE.matcher(normalizedPhone).matches()) return;
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Payment receipt must be queued inside the payment transaction");
        }
        // No checkout URL, order token, merchant-controlled text, or other customer data in the SMS.
        String body = String.format(Locale.ROOT, "ELEPAY: Payment of GHS %d.%02d confirmed.",
                totalPesewas / 100, totalPesewas % 100);
        db.sql("""
                INSERT INTO checkout_payment_receipt_sms (checkout_id, event_id, recipient, body)
                VALUES (:checkout, :event, :recipient, :body)
                ON CONFLICT (checkout_id) DO NOTHING""")
                .param("checkout", checkout).param("event", event).param("recipient", normalizedPhone)
                .param("body", body).update();
    }

    @Scheduled(fixedDelayString = "${elepay.checkout.receipt-sms.poll-ms:2000}")
    void schedule() {
        // The common scheduler also drives rail recovery and merchant webhooks. Never block that
        // thread on SMS I/O, and never accumulate a backlog of scheduled executions.
        if (!production || !scheduled.compareAndSet(false, true)) return;
        try {
            worker.execute(() -> {
                try {
                    poll();
                } catch (RuntimeException e) {
                    log.warn("Payment receipt SMS worker could not complete its polling cycle ({})",
                            e.getClass().getSimpleName());
                } finally {
                    scheduled.set(false);
                }
            });
        } catch (RejectedExecutionException stopping) {
            scheduled.set(false);
        }
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }

    void poll() {
        if (!production) return;
        int expired = db.sql("""
                UPDATE checkout_payment_receipt_sms
                SET status = 'expired', recipient = NULL, body = NULL, lease_token = NULL
                WHERE status = 'pending' AND created_at <= now() - interval '24 hours'
                  AND (lease_token IS NULL OR next_attempt_at <= now())""").update();
        if (expired > 0) log.warn("{} payment receipt SMS messages expired without gateway acceptance", expired);
        if (!enabled) return;
        for (int i = 0; i < 10; i++) {
            var delivery = claim();
            if (delivery.isEmpty()) return;
            send(delivery.get());
        }
    }

    private record Delivery(UUID checkout, UUID event, UUID lease, String phone, String text, int attempts) {}

    private Optional<Delivery> claim() {
        UUID lease = UUID.randomUUID();
        // One autocommitted claim, even with several app replicas. An abandoned claim becomes eligible again.
        return db.sql("""
                WITH next AS (
                    SELECT checkout_id FROM checkout_payment_receipt_sms
                    WHERE status = 'pending' AND next_attempt_at <= now()
                      AND created_at > now() - interval '24 hours'
                    ORDER BY next_attempt_at, checkout_id LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE checkout_payment_receipt_sms sms
                SET lease_token = :lease, next_attempt_at = now() + interval '2 minutes', attempts = attempts + 1
                FROM next WHERE sms.checkout_id = next.checkout_id
                RETURNING sms.checkout_id, sms.event_id, sms.recipient, sms.body, sms.attempts""")
                .param("lease", lease)
                .query((rs, i) -> new Delivery(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        lease, rs.getString(3), rs.getString(4), rs.getInt(5))).optional();
    }

    private void send(Delivery delivery) {
        try {
            // Timeout + process recovery can repeat a request. The relay must dedupe by this stable ID.
            gateway.sendPaymentReceiptSms(delivery.phone(), delivery.text(), "checkout-receipt-" + delivery.event());
        } catch (RuntimeException e) {
            // Provider response/exception text can contain a phone or credentials; don't store or log it.
            log.warn("Payment receipt SMS relay attempt failed for event {} ({})", delivery.event(),
                    e.getClass().getSimpleName());
            int seconds = Math.min(3600, 15 * (1 << Math.min(8, delivery.attempts() - 1)));
            db.sql("""
                    UPDATE checkout_payment_receipt_sms
                    SET lease_token = NULL, next_attempt_at = now() + make_interval(secs => :delay)
                    WHERE checkout_id = :id AND lease_token = :lease AND status = 'pending'""")
                    .param("id", delivery.checkout()).param("lease", delivery.lease()).param("delay", seconds).update();
            return;
        }
        db.sql("""
                UPDATE checkout_payment_receipt_sms
                SET status = 'accepted', accepted_at = now(), recipient = NULL, body = NULL, lease_token = NULL
                WHERE checkout_id = :id AND lease_token = :lease AND status = 'pending'""")
                .param("id", delivery.checkout()).param("lease", delivery.lease()).update();
    }
}
