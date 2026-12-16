package com.elepay.security;

import com.elepay.common.OpsQueue;
import com.elepay.common.ScheduledJobLock;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Master key lifecycle: rotation reminders, the re-encryption job and the per-key row counts ops watch.
 *
 * <ul>
 *   <li>Daily, under a cluster-wide advisory lock, raises a high-severity OpsQueue alert when the current master key
 *       is past its rotation window.</li>
 *   <li>Every {@code elepay.vault.reencryption.interval-ms}, on the leader only, rewrites rows still under a
 *       previous key or a pre-ring format to the current key in small transactional batches
 *       ({@link KeyRotationService#reEncrypt}). Safe alongside traffic, idempotent and resumable.</li>
 *   <li>After each run publishes {@code elepay.vault.rows{target,key}} (rows per key) and
 *       {@code elepay.vault.reencryption.remaining{target}} gauges and logs the counts; {@link #rowsByKey()} gives the
 *       same view on demand. A previous key may be removed from configuration once every target reports zero
 *       remaining rows and no rows on that key.</li>
 * </ul>
 */
@Component
public class KeyRotationMonitor {
    private static final Logger log = LoggerFactory.getLogger(KeyRotationMonitor.class);

    private final KeyRotationService keyRotationService;
    private final OpsQueue opsQueue;
    private final ScheduledJobLock jobLock;
    private final boolean enabled;

    private final MasterKeyRing ring;
    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final ObjectProvider<KeyRotationService.TargetSource> targetSources;
    private final MeterRegistry meters;
    private final boolean reEncryptionEnabled;
    private final int batchSize;
    private final int maxBatchesPerRun;
    private final Map<String, AtomicLong> gauges = new ConcurrentHashMap<>();

    /** Rotation reminders only (no re-encryption). */
    public KeyRotationMonitor(KeyRotationService keyRotationService, OpsQueue opsQueue, ScheduledJobLock jobLock,
                              boolean enabled) {
        this.keyRotationService = keyRotationService;
        this.opsQueue = opsQueue;
        this.jobLock = jobLock;
        this.enabled = enabled;
        this.ring = null;
        this.db = null;
        this.tx = null;
        this.targetSources = null;
        this.meters = null;
        this.reEncryptionEnabled = false;
        this.batchSize = 0;
        this.maxBatchesPerRun = 0;
    }

    @Autowired
    public KeyRotationMonitor(
            KmsSecretProvider kms,
            OpsQueue opsQueue,
            ScheduledJobLock jobLock,
            @Autowired(required = false) JdbcClient db,
            @Autowired(required = false) PlatformTransactionManager tm,
            ObjectProvider<KeyRotationService.TargetSource> targetSources,
            ObjectProvider<MeterRegistry> meters,
            @Value("${elepay.security.key-rotation-monitor.enabled:true}") boolean enabled,
            @Value("${elepay.vault.reencryption.enabled:true}") boolean reEncryptionEnabled,
            @Value("${elepay.vault.reencryption.batch-size:200}") int batchSize,
            @Value("${elepay.vault.reencryption.max-batches-per-run:50}") int maxBatchesPerRun) {
        this.keyRotationService = kms.keyRotationService();
        this.opsQueue = opsQueue;
        this.jobLock = jobLock;
        this.enabled = enabled;
        this.ring = kms.ring();
        this.db = db;
        this.tx = tm != null ? new TransactionTemplate(tm) : null;
        this.targetSources = targetSources;
        this.meters = meters.getIfAvailable();
        this.reEncryptionEnabled = reEncryptionEnabled;
        this.batchSize = batchSize;
        this.maxBatchesPerRun = maxBatchesPerRun;
    }

    @Scheduled(fixedDelayString = "${elepay.security.key-rotation-check-ms:86400000}", initialDelay = 60_000)
    public void checkRotationSchedule() {
        if (!enabled || keyRotationService == null) {
            return;
        }
        jobLock.runIfLeader("key-rotation-check", this::evaluateAndAlert);
    }

    public boolean evaluateAndAlert() {
        if (keyRotationService == null) {
            return false;
        }
        KeyRotationService.RotationCheck check = keyRotationService.rotateDue();
        if (check.dueForRotation()) {
            log.warn("Active KEK {} v{} is overdue for rotation (dueAt={})",
                    check.activeKeyId(), check.activeVersion(), check.rotationDueAt());
            opsQueue.raise("kek_rotation_overdue", "high", "security:kek:" + check.activeKeyId(), Map.of(
                    "keyId", String.valueOf(check.activeKeyId()),
                    "version", check.activeVersion(),
                    "dueAt", String.valueOf(check.rotationDueAt())
            ));
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ re-encryption

    @Scheduled(fixedDelayString = "${elepay.vault.reencryption.interval-ms:600000}",
            initialDelayString = "${elepay.vault.reencryption.initial-delay-ms:120000}")
    public void reEncryptScheduled() {
        if (!reEncryptionEnabled || db == null || ring == null) {
            return;
        }
        jobLock.runIfLeader("master-key-reencryption", this::reEncryptAll);
    }

    /** Every column under the master key ring, with how its rows are re-encrypted. */
    public List<KeyRotationService.ReEncryptionTarget> targets() {
        List<KeyRotationService.ReEncryptionTarget> out = new ArrayList<>();
        if (targetSources != null) {
            targetSources.orderedStream().forEach(source -> out.addAll(source.reEncryptionTargets()));
        }
        return out;
    }

    /**
     * Runs one bounded pass over every target. Callable by ops tooling; the scheduled job calls it on the leader.
     * Returns the outcome per target; a target whose table cannot be read is reported with {@code remaining = -1}.
     */
    public Map<String, KeyRotationService.ReEncryptionRun> reEncryptAll() {
        Map<String, KeyRotationService.ReEncryptionRun> runs = new LinkedHashMap<>();
        if (db == null || ring == null) return runs;
        int unreadable = 0;
        for (var target : targets()) {
            try {
                var run = KeyRotationService.reEncrypt(db, tx, target, ring.currentPrefix(), batchSize, maxBatchesPerRun);
                runs.put(target.name(), run);
                unreadable += run.failed();
            } catch (RuntimeException e) {
                log.warn("Re-encryption of {} failed: {}", target.name(), e.getClass().getSimpleName());
                runs.put(target.name(), new KeyRotationService.ReEncryptionRun(target.name(), 0, 0, 0, -1));
            }
        }
        publish();
        if (unreadable > 0 && opsQueue != null) {
            opsQueue.raise("master_key_reencryption_unreadable", "high", "security:master-key:" + ring.currentKeyId(),
                    Map.of("unreadableRows", unreadable, "currentKeyId", ring.currentKeyId()));
        }
        return runs;
    }

    /** Rows per key for every target (key id, {@code pre-ring-envelope} or {@code pre-ring}). */
    public Map<String, Map<String, Long>> rowsByKey() {
        Map<String, Map<String, Long>> out = new LinkedHashMap<>();
        if (db == null) return out;
        for (var target : targets()) {
            try {
                out.put(target.name(), KeyRotationService.countByKey(db, target));
            } catch (RuntimeException e) {
                log.warn("Could not count rows of {}: {}", target.name(), e.getClass().getSimpleName());
            }
        }
        return out;
    }

    /** Rows not yet under the current key, per target ({@code -1} when the table cannot be read). */
    public Map<String, Long> remaining() {
        Map<String, Long> out = new LinkedHashMap<>();
        if (db == null || ring == null) return out;
        for (var target : targets()) {
            try {
                out.put(target.name(), KeyRotationService.countPending(db, target, ring.currentPrefix()));
            } catch (RuntimeException e) {
                out.put(target.name(), -1L);
            }
        }
        return out;
    }

    private void publish() {
        Map<String, Long> remaining = remaining();
        Map<String, Map<String, Long>> byKey = rowsByKey();
        long total = remaining.values().stream().filter(v -> v > 0).mapToLong(Long::longValue).sum();
        log.info("Master key ring: current key {}, keys {}, rows still to re-encrypt {} {}, rows per key {}",
                ring.currentKeyId(), ring.keyIds(), total, remaining, byKey);
        if (meters == null) return;
        remaining.forEach((target, n) -> gauge("elepay.vault.reencryption.remaining", target, null).set(n));
        // Zero every known (target, key) first so a key whose rows are gone reads 0, not its last value.
        gauges.forEach((k, v) -> {
            if (k.startsWith("elepay.vault.rows|")) v.set(0);
        });
        byKey.forEach((target, keys) -> keys.forEach((key, n) -> gauge("elepay.vault.rows", target, key).set(n)));
    }

    private AtomicLong gauge(String name, String target, String key) {
        String id = name + "|" + target + "|" + (key == null ? "" : key);
        return gauges.computeIfAbsent(id, k -> {
            AtomicLong value = new AtomicLong();
            var builder = Gauge.builder(name, value, AtomicLong::get).tag("target", target);
            if (key != null) builder = builder.tag("key", key);
            builder.register(meters);
            return value;
        });
    }
}
