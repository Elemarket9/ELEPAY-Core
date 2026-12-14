package com.elepay.ingestion;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Bounded Java 25 virtual-thread worker pool that claims pending rows in
 * {@code ingestion_event} via {@code FOR UPDATE SKIP LOCKED}, dispatches them
 * to registered {@link IngestionHandler}s, applies jittered exponential backoff
 * on transient errors, transitions exhausted rows to {@code DEAD}, recovers
 * expired leases, and drains in-flight work cleanly on shutdown.
 */
@Service
public class IngestionWorkerPool implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(IngestionWorkerPool.class);

    /** Hard ceiling strictly below HikariCP max pool size (50) so workers cannot starve HTTP traffic. */
    static final int MAX_SAFE_CONCURRENCY = 40;
    private static final int MAX_ERROR_LENGTH = 2000;
    private static final int MAX_DRAIN_ITERATIONS = 1000;

    @FunctionalInterface
    public interface TenantCellResolver {
        String resolveCell(UUID tenantId);
    }

    private final JdbcClient db;
    private final TransactionTemplate claimTx;
    private final TransactionTemplate updateTx;
    private final Map<String, IngestionHandler> handlers = new ConcurrentHashMap<>();
    private final IngestionMetrics metrics;
    private volatile java.util.function.Function<UUID, String> tenantCellResolver;
    private org.springframework.beans.factory.ObjectProvider<TenantCellResolver> tenantCellResolverProvider;

    private final boolean enabled;
    private final int maxConcurrency;
    private final int claimBatchSize;
    private final long pollIntervalMs;
    private final int leaseSeconds;
    private final long staleRecoveryIntervalMs;
    private final long baseBackoffMs;
    private final long maxBackoffMs;
    private final long drainTimeoutMs;
    private final String workerId;

    private final Semaphore concurrencySemaphore;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicInteger inFlight = new AtomicInteger(0);

    private volatile ExecutorService virtualExecutor;
    private volatile Thread pollerThread;
    private volatile Thread reaperThread;

    /** Spring constructor: retry backoff comes from {@link IngestionProperties} (elepay.ingestion.retry-base-ms / retry-max-ms). */
    @Autowired
    public IngestionWorkerPool(
            JdbcClient db,
            PlatformTransactionManager transactionManager,
            List<IngestionHandler> handlers,
            IngestionMetrics metrics,
            IngestionProperties properties,
            @Value("${elepay.ingestion.workers.enabled:true}") boolean enabled,
            @Value("${elepay.ingestion.workers.max-concurrency:16}") int maxConcurrency,
            @Value("${elepay.ingestion.workers.claim-batch-size:32}") int claimBatchSize,
            @Value("${elepay.ingestion.workers.poll-ms:50}") long pollIntervalMs,
            @Value("${elepay.ingestion.workers.lease-seconds:60}") int leaseSeconds,
            @Value("${elepay.ingestion.workers.stale-recovery-ms:15000}") long staleRecoveryIntervalMs,
            @Value("${elepay.ingestion.workers.drain-timeout-ms:10000}") long drainTimeoutMs) {
        this(db, transactionManager, handlers, metrics, enabled, maxConcurrency, claimBatchSize, pollIntervalMs,
                leaseSeconds, staleRecoveryIntervalMs, properties.getRetryBaseMs(), properties.getRetryMaxMs(),
                drainTimeoutMs);
    }

    public IngestionWorkerPool(
            JdbcClient db,
            PlatformTransactionManager transactionManager,
            List<IngestionHandler> handlers,
            IngestionMetrics metrics,
            boolean enabled,
            int maxConcurrency,
            int claimBatchSize,
            long pollIntervalMs,
            int leaseSeconds,
            long staleRecoveryIntervalMs,
            long baseBackoffMs,
            long maxBackoffMs,
            long drainTimeoutMs) {
        this.db = db;
        this.claimTx = new TransactionTemplate(transactionManager);
        this.updateTx = new TransactionTemplate(transactionManager);
        this.updateTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        if (handlers != null) {
            for (IngestionHandler handler : handlers) {
                if (handler != null && handler.eventType() != null) {
                    this.handlers.put(handler.eventType(), handler);
                }
            }
        }
        this.metrics = metrics;
        this.enabled = enabled;
        this.maxConcurrency = clampConcurrency(maxConcurrency);
        this.claimBatchSize = Math.max(1, claimBatchSize);
        this.pollIntervalMs = Math.max(5L, pollIntervalMs);
        this.leaseSeconds = Math.max(5, leaseSeconds);
        this.staleRecoveryIntervalMs = Math.max(500L, staleRecoveryIntervalMs);
        this.baseBackoffMs = Math.max(10L, baseBackoffMs);
        this.maxBackoffMs = Math.max(this.baseBackoffMs, maxBackoffMs);
        this.drainTimeoutMs = Math.max(500L, drainTimeoutMs);
        this.workerId = "worker-" + UUID.randomUUID().toString().substring(0, 8);
        this.concurrencySemaphore = new Semaphore(this.maxConcurrency);
        this.virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();
    }

    public void setTenantCellResolver(java.util.function.Function<UUID, String> tenantCellResolver) {
        this.tenantCellResolver = tenantCellResolver;
    }

    @Autowired(required = false)
    public void setTenantCellResolverProvider(
            org.springframework.beans.factory.ObjectProvider<TenantCellResolver> tenantCellResolverProvider) {
        this.tenantCellResolverProvider = tenantCellResolverProvider;
    }

    static int clampConcurrency(int requested) {
        return Math.max(1, Math.min(requested, MAX_SAFE_CONCURRENCY));
    }

    /** Registers or replaces a handler dynamically (useful for tests). */
    public void registerHandler(IngestionHandler handler) {
        if (handler == null || handler.eventType() == null || handler.eventType().isBlank()) {
            throw new IllegalArgumentException("IngestionHandler and eventType must not be null or blank");
        }
        handlers.put(handler.eventType(), handler);
    }

    /** Removes a dynamically registered handler (useful for test cleanup). */
    public void unregisterHandler(String eventType) {
        if (eventType != null) {
            handlers.remove(eventType);
        }
    }

    public int maxConcurrency() {
        return maxConcurrency;
    }

    public int inFlightCount() {
        return inFlight.get();
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        if (virtualExecutor == null || virtualExecutor.isShutdown()) {
            virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();
        }
        if (!enabled) {
            log.info("IngestionWorkerPool started in passive mode (elepay.ingestion.workers.enabled=false)");
            return;
        }
        pollerThread = Thread.ofVirtual()
                .name("ingestion-poller-" + workerId)
                .start(this::pollLoop);
        reaperThread = Thread.ofVirtual()
                .name("ingestion-lease-reaper-" + workerId)
                .start(this::staleLeaseLoop);
        log.info("IngestionWorkerPool {} started (maxConcurrency={}, claimBatchSize={}, pollMs={})",
                workerId, maxConcurrency, claimBatchSize, pollIntervalMs);
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        log.info("Stopping IngestionWorkerPool {} (inFlight={})", workerId, inFlight.get());
        interruptAndJoin(pollerThread);
        interruptAndJoin(reaperThread);
        ExecutorService exec = virtualExecutor;
        if (exec != null) {
            exec.shutdown();
            try {
                if (!exec.awaitTermination(drainTimeoutMs, TimeUnit.MILLISECONDS)) {
                    log.warn("IngestionWorkerPool {} drain timed out after {}ms with {} tasks remaining",
                            workerId, drainTimeoutMs, inFlight.get());
                    exec.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                exec.shutdownNow();
            }
        }
        log.info("IngestionWorkerPool {} stopped", workerId);
    }

    @Override
    public void stop(Runnable callback) {
        stop();
        callback.run();
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 100;
    }

    @Override
    public boolean isAutoStartup() {
        return true;
    }

    private void pollLoop() {
        while (running.get()) {
            try {
                List<Future<?>> dispatched = pollAndDispatchOnce();
                if (dispatched.isEmpty()) {
                    Thread.sleep(pollIntervalMs);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (RuntimeException e) {
                log.warn("IngestionWorkerPool {} poll cycle failed: {}", workerId, e.toString());
                try {
                    Thread.sleep(Math.min(1000L, pollIntervalMs * 4));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    private void staleLeaseLoop() {
        while (running.get()) {
            try {
                Thread.sleep(staleRecoveryIntervalMs);
                if (!running.get()) {
                    break;
                }
                int recovered = recoverStaleLeases();
                if (recovered > 0) {
                    log.warn("IngestionWorkerPool {} recovered {} stale leases", workerId, recovered);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (RuntimeException e) {
                log.warn("IngestionWorkerPool {} stale-lease recovery failed: {}", workerId, e.toString());
            }
        }
    }

    /**
     * Deterministically claims and processes all currently due {@code PENDING} rows
     * and awaits completion of in-flight tasks. Intended for tests and manual drains.
     *
     * @return total number of claimed items processed during this drain
     */
    public int drainNow() {
        ensureExecutorReady();
        int totalProcessed = 0;
        for (int iter = 0; iter < MAX_DRAIN_ITERATIONS; iter++) {
            List<Future<?>> futures = pollAndDispatchOnce();
            if (futures.isEmpty()) {
                waitForInFlight();
                // Re-check once after in-flight tasks finish in case a background worker just finished.
                futures = pollAndDispatchOnce();
                if (futures.isEmpty()) {
                    break;
                }
            }
            for (Future<?> future : futures) {
                try {
                    future.get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return totalProcessed;
                } catch (ExecutionException e) {
                    log.warn("Unexpected error awaiting ingestion task: {}", e.getCause().toString());
                }
            }
            totalProcessed += futures.size();
        }
        waitForInFlight();
        return totalProcessed;
    }

    /**
     * Resets {@code PROCESSING} rows whose lease has expired back to {@code PENDING}
     * (or {@code DEAD} if attempts have reached {@code max_attempts}).
     */
    public int recoverStaleLeases() {
        Integer recovered = updateTx.execute(status -> {
            int requeued = db.sql("""
                    UPDATE ingestion_event
                    SET status = 'PENDING',
                        next_attempt_at = now(),
                        locked_by = NULL,
                        locked_at = NULL,
                        lease_expires_at = NULL,
                        last_error = COALESCE(last_error, 'worker_lease_expired'),
                        updated_at = now()
                    WHERE status = 'PROCESSING'
                      AND lease_expires_at < now()
                      AND attempts < max_attempts""")
                    .update();
            int dead = db.sql("""
                    UPDATE ingestion_event
                    SET status = 'DEAD',
                        locked_by = NULL,
                        locked_at = NULL,
                        lease_expires_at = NULL,
                        last_error = COALESCE(last_error, 'worker_lease_expired_max_attempts'),
                        updated_at = now()
                    WHERE status = 'PROCESSING'
                      AND lease_expires_at < now()
                      AND attempts >= max_attempts""")
                    .update();
            for (int i = 0; i < requeued; i++) {
                metrics.recordRetried();
            }
            for (int i = 0; i < dead; i++) {
                metrics.recordDead();
            }
            return requeued + dead;
        });
        return recovered == null ? 0 : recovered;
    }

    private List<Future<?>> pollAndDispatchOnce() {
        int permitsToClaim = acquireAvailablePermits(claimBatchSize);
        if (permitsToClaim == 0) {
            return List.of();
        }

        List<ClaimedItem> claimed;
        try {
            claimed = claimBatch(permitsToClaim);
        } catch (RuntimeException e) {
            concurrencySemaphore.release(permitsToClaim);
            throw e;
        }

        int unusedPermits = permitsToClaim - claimed.size();
        if (unusedPermits > 0) {
            concurrencySemaphore.release(unusedPermits);
        }
        if (claimed.isEmpty()) {
            return List.of();
        }

        ExecutorService exec = ensureExecutorReady();
        List<Future<?>> futures = new ArrayList<>(claimed.size());
        for (int i = 0; i < claimed.size(); i++) {
            ClaimedItem item = claimed.get(i);
            try {
                inFlight.incrementAndGet();
                futures.add(exec.submit(() -> {
                    try {
                        processItem(item);
                    } finally {
                        inFlight.decrementAndGet();
                        concurrencySemaphore.release();
                    }
                }));
            } catch (RejectedExecutionException rejected) {
                inFlight.decrementAndGet();
                concurrencySemaphore.release(claimed.size() - i);
                // These rows are already PROCESSING with attempts+1. Hand them straight back so they
                // don't sit until the lease expires and get charged an attempt for work that never ran.
                releaseUnstartedClaims(claimed.subList(i, claimed.size()));
                break;
            }
        }
        return futures;
    }

    /**
     * Returns claimed-but-never-started rows to {@code PENDING}, keeping them due and
     * refunding the attempt that the claim charged. Only touches rows this worker still holds.
     */
    private void releaseUnstartedClaims(List<ClaimedItem> unstarted) {
        if (unstarted.isEmpty()) {
            return;
        }
        List<UUID> ids = unstarted.stream().map(item -> item.record().id()).toList();
        try {
            Integer released = updateTx.execute(status -> db.sql("""
                    UPDATE ingestion_event
                    SET status = 'PENDING',
                        attempts = GREATEST(attempts - 1, 0),
                        locked_by = NULL,
                        locked_at = NULL,
                        lease_expires_at = NULL,
                        updated_at = now()
                    WHERE id IN (:ids)
                      AND status = 'PROCESSING'
                      AND locked_by = :workerId""")
                    .param("ids", ids)
                    .param("workerId", workerId)
                    .update());
            log.warn("IngestionWorkerPool {} executor rejected {} claimed rows; released {} back to PENDING",
                    workerId, ids.size(), released == null ? 0 : released);
        } catch (RuntimeException e) {
            // Lease recovery remains the fallback if this release itself fails.
            log.error("IngestionWorkerPool {} failed to release {} rejected claims {}: {}",
                    workerId, ids.size(), ids, e.toString());
        }
    }

    private int acquireAvailablePermits(int maxWanted) {
        int acquired = 0;
        while (acquired < maxWanted && concurrencySemaphore.tryAcquire()) {
            acquired++;
        }
        return acquired;
    }

    private List<ClaimedItem> claimBatch(int batchLimit) {
        java.util.Set<String> registeredTypes = handlers.keySet();
        if (registeredTypes.isEmpty()) {
            return List.of();
        }
        deadLetterUnroutableKeyHeads(registeredTypes, batchLimit);
        List<ClaimedItem> result = claimTx.execute(status -> {
            record CandidateRow(ClaimedItem item, String orderingKey) {}
            List<CandidateRow> candidates = db.sql("""
                    SELECT e.id, e.tenant_id, e.event_type, e.scope, e.idempotency_key,
                           e.payload::text AS payload_json, e.attempts, e.max_attempts, e.ordering_key
                    FROM ingestion_event e
                    WHERE e.status = 'PENDING'
                      AND e.next_attempt_at <= now()
                      AND e.event_type IN (:types)
                      AND (
                          e.ordering_key IS NULL
                          OR NOT EXISTS (
                              SELECT 1
                              FROM ingestion_event earlier
                              WHERE earlier.ordering_key = e.ordering_key
                                AND earlier.status IN ('PENDING', 'PROCESSING')
                                AND (
                                    earlier.created_at < e.created_at
                                    OR (earlier.created_at = e.created_at AND earlier.id::text < e.id::text)
                                )
                          )
                      )
                    ORDER BY e.next_attempt_at, e.created_at, e.id
                    FOR UPDATE OF e SKIP LOCKED
                    LIMIT :batch""")
                    .param("types", registeredTypes)
                    .param("batch", batchLimit)
                    .query((rs, rowNum) -> {
                        int nextAttempt = rs.getInt("attempts") + 1;
                        int maxAttempts = rs.getInt("max_attempts");
                        IngestionRecord rec = new IngestionRecord(
                                rs.getObject("id", UUID.class),
                                rs.getObject("tenant_id", UUID.class),
                                rs.getString("event_type"),
                                rs.getString("scope"),
                                rs.getString("idempotency_key"),
                                rs.getString("payload_json"),
                                nextAttempt);
                        return new CandidateRow(new ClaimedItem(rec, nextAttempt, maxAttempts), rs.getString("ordering_key"));
                    })
                    .list();

            List<ClaimedItem> claimedRows = new ArrayList<>(candidates.size());
            java.util.Set<String> seenOrderingKeys = new java.util.HashSet<>();
            for (CandidateRow candidate : candidates) {
                if (candidate.orderingKey() != null && !seenOrderingKeys.add(candidate.orderingKey())) {
                    // Only claim at most one row per ordering_key in the same batch so later rows stay PENDING
                    continue;
                }
                ClaimedItem item = candidate.item();
                int updated = db.sql("""
                        UPDATE ingestion_event
                        SET status = 'PROCESSING',
                            locked_by = :workerId,
                            locked_at = now(),
                            lease_expires_at = now() + make_interval(secs => :leaseSeconds),
                            attempts = attempts + 1,
                            updated_at = now()
                        WHERE id = :id
                          AND status = 'PENDING'""")
                        .param("workerId", workerId)
                        .param("leaseSeconds", leaseSeconds)
                        .param("id", item.record().id())
                        .update();
                if (updated == 1) {
                    claimedRows.add(item);
                }
            }
            return claimedRows;
        });
        return result == null ? List.of() : result;
    }

    /**
     * A due row whose event_type has no handler is never claimed, so it would block every later
     * event on its ordering_key forever. Dead-letter it, but only when it is the head of its key:
     * if any earlier row on the key is still PENDING or PROCESSING (due or not), that predecessor
     * still holds the line and nothing here is touched. Rows without an ordering_key block nothing
     * and are left alone.
     */
    private void deadLetterUnroutableKeyHeads(java.util.Set<String> registeredTypes, int batchLimit) {
        Integer dead = updateTx.execute(status -> db.sql("""
                UPDATE ingestion_event
                SET status = 'DEAD',
                    last_error = 'No IngestionHandler registered for event_type=' || event_type,
                    locked_by = NULL,
                    locked_at = NULL,
                    lease_expires_at = NULL,
                    updated_at = now()
                WHERE status = 'PENDING'
                  AND id IN (
                      SELECT e.id
                      FROM ingestion_event e
                      WHERE e.status = 'PENDING'
                        AND e.next_attempt_at <= now()
                        AND e.ordering_key IS NOT NULL
                        AND e.event_type NOT IN (:types)
                        AND NOT EXISTS (
                            SELECT 1
                            FROM ingestion_event earlier
                            WHERE earlier.ordering_key = e.ordering_key
                              AND earlier.status IN ('PENDING', 'PROCESSING')
                              AND (
                                  earlier.created_at < e.created_at
                                  OR (earlier.created_at = e.created_at AND earlier.id::text < e.id::text)
                              )
                        )
                      ORDER BY e.next_attempt_at, e.created_at, e.id
                      FOR UPDATE OF e SKIP LOCKED
                      LIMIT :batch
                  )""")
                .param("types", registeredTypes)
                .param("batch", batchLimit)
                .update());
        int count = dead == null ? 0 : dead;
        if (count > 0) {
            log.error("IngestionWorkerPool {} dead-lettered {} ordering-key head(s) with no registered handler",
                    workerId, count);
            for (int i = 0; i < count; i++) {
                metrics.recordDead();
            }
        }
    }

    private static boolean isPermanentClientError(Exception e) {
        if (e instanceof com.elepay.common.ApiException apiEx) {
            int code = apiEx.status().value();
            return code == 400 || code == 401 || code == 403 || code == 404 || code == 422;
        }
        return false;
    }

    private void processItem(ClaimedItem item) {
        IngestionRecord rec = item.record();
        IngestionHandler handler = handlers.get(rec.eventType());
        if (handler == null) {
            String message = "No IngestionHandler registered for event_type=" + rec.eventType();
            log.error("Marking ingestion {} DEAD: {}", rec.id(), message);
            if (markDead(rec.id(), message)) {
                metrics.recordDead();
            }
            return;
        }

        long startNanos = System.nanoTime();
        try {
            if (rec.tenantId() != null) {
                java.util.function.Function<UUID, String> resolver = this.tenantCellResolver;
                if (resolver == null && tenantCellResolverProvider != null) {
                    TenantCellResolver provided = tenantCellResolverProvider.getIfAvailable();
                    if (provided != null) {
                        resolver = provided::resolveCell;
                        this.tenantCellResolver = resolver;
                    }
                }
                if (resolver != null) {
                    com.elepay.common.datasource.DataSourceRouteContext.setCellId(resolver.apply(rec.tenantId()));
                }
            }
            String resultJson = handler.handle(rec);
            if (markCompleted(rec.id(), resultJson)) {
                metrics.recordCompleted(Duration.ofNanos(System.nanoTime() - startNanos));
            }
        } catch (Exception e) {
            String errorText = truncateError(e);
            if (!isPermanentClientError(e) && item.attempts() < item.maxAttempts()) {
                long delayMs = computeBackoffMs(item.attempts());
                double delaySeconds = Math.max(0.05d, delayMs / 1000.0d);
                log.warn("Ingestion {} (type={}, attempt={}/{}) failed, retrying in {}ms: {}",
                        rec.id(), rec.eventType(), item.attempts(), item.maxAttempts(), delayMs, errorText);
                if (scheduleRetry(rec.id(), delaySeconds, errorText)) {
                    metrics.recordRetried();
                }
            } else {
                log.error("Ingestion {} (type={}, attempt={}/{}) moving to DEAD: {}",
                        rec.id(), rec.eventType(), item.attempts(), item.maxAttempts(), errorText);
                if (markDead(rec.id(), errorText)) {
                    metrics.recordDead();
                }
            }
        } finally {
            com.elepay.common.datasource.DataSourceRouteContext.clear();
        }
    }

    private boolean markCompleted(UUID id, String resultJson) {
        Integer updated = updateTx.execute(status -> {
            if (resultJson == null) {
                return db.sql("""
                        UPDATE ingestion_event
                        SET status = 'COMPLETED',
                            result = NULL,
                            last_error = NULL,
                            completed_at = now(),
                            locked_by = NULL,
                            locked_at = NULL,
                            lease_expires_at = NULL,
                            updated_at = now()
                        WHERE id = :id
                          AND status = 'PROCESSING'
                          AND locked_by = :workerId""")
                        .param("id", id)
                        .param("workerId", workerId)
                        .update();
            } else {
                return db.sql("""
                        UPDATE ingestion_event
                        SET status = 'COMPLETED',
                            result = CAST(:res AS jsonb),
                            last_error = NULL,
                            completed_at = now(),
                            locked_by = NULL,
                            locked_at = NULL,
                            lease_expires_at = NULL,
                            updated_at = now()
                        WHERE id = :id
                          AND status = 'PROCESSING'
                          AND locked_by = :workerId""")
                        .param("res", resultJson)
                        .param("id", id)
                        .param("workerId", workerId)
                        .update();
            }
        });
        return updated != null && updated == 1;
    }

    private boolean scheduleRetry(UUID id, double delaySeconds, String errorText) {
        Integer updated = updateTx.execute(status ->
                db.sql("""
                        UPDATE ingestion_event
                        SET status = 'PENDING',
                            next_attempt_at = now() + make_interval(secs => :delaySecs),
                            last_error = :err,
                            locked_by = NULL,
                            locked_at = NULL,
                            lease_expires_at = NULL,
                            updated_at = now()
                        WHERE id = :id
                          AND status = 'PROCESSING'
                          AND locked_by = :workerId""")
                        .param("delaySecs", delaySeconds)
                        .param("err", errorText)
                        .param("id", id)
                        .param("workerId", workerId)
                        .update());
        return updated != null && updated == 1;
    }

    private boolean markDead(UUID id, String errorText) {
        Integer updated = updateTx.execute(status ->
                db.sql("""
                        UPDATE ingestion_event
                        SET status = 'DEAD',
                            last_error = :err,
                            locked_by = NULL,
                            locked_at = NULL,
                            lease_expires_at = NULL,
                            updated_at = now()
                        WHERE id = :id
                          AND status = 'PROCESSING'
                          AND locked_by = :workerId""")
                        .param("err", errorText)
                        .param("id", id)
                        .param("workerId", workerId)
                        .update());
        return updated != null && updated == 1;
    }

    /** Equal-jitter exponential backoff bounded by {@code [baseBackoffMs/2, maxBackoffMs]}. */
    long computeBackoffMs(int attempt) {
        int shift = Math.max(0, Math.min(attempt - 1, 20));
        long exponential;
        try {
            exponential = Math.multiplyExact(baseBackoffMs, 1L << shift);
        } catch (ArithmeticException overflow) {
            exponential = maxBackoffMs;
        }
        long capped = Math.min(maxBackoffMs, Math.max(baseBackoffMs, exponential));
        long half = Math.max(1L, capped / 2L);
        long jitter = ThreadLocalRandom.current().nextLong(half + 1L);
        return Math.min(maxBackoffMs, half + jitter);
    }

    static String truncateError(Throwable error) {
        if (error == null) {
            return "unknown_error";
        }
        String raw = error.getClass().getSimpleName()
                + (error.getMessage() != null ? ": " + error.getMessage() : "");
        return raw.length() <= MAX_ERROR_LENGTH ? raw : raw.substring(0, MAX_ERROR_LENGTH);
    }

    private ExecutorService ensureExecutorReady() {
        ExecutorService exec = virtualExecutor;
        if (exec == null || exec.isShutdown()) {
            synchronized (this) {
                exec = virtualExecutor;
                if (exec == null || exec.isShutdown()) {
                    exec = Executors.newVirtualThreadPerTaskExecutor();
                    virtualExecutor = exec;
                }
            }
        }
        return exec;
    }

    private void waitForInFlight() {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(drainTimeoutMs);
        while (inFlight.get() > 0 && System.nanoTime() < deadline) {
            try {
                Thread.sleep(5L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private static void interruptAndJoin(Thread thread) {
        if (thread == null) {
            return;
        }
        thread.interrupt();
        try {
            thread.join(1000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private record ClaimedItem(IngestionRecord record, int attempts, int maxAttempts) {}
}
