package com.elepay.security;

import com.elepay.common.ApiException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.SecretKey;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Key rotation engine (Algorithm 076).
 * Supports re-encryption workflows that allow active master key rollover
 * while preserving decryption access to historical data.
 *
 * <p>Key <b>metadata</b> (id, version, status, activation/rotation timestamps) is persisted to the
 * {@code key_rotation_metadata} table (migration {@code V55__key_rotation_persistence.sql}) when a
 * {@link JdbcClient} is supplied, so rotation history and "rotation due" decisions survive restarts.
 * Secret key <b>material</b> is NEVER written to the database: it is supplied at startup from the
 * {@link KmsSecretProvider.KeyManagementBackend} (KMS/HSM/env) and held only in memory.
 *
 * <p>Scheduling: {@link #rotateDue()} is a pure, side-effect-light check a scheduler should invoke
 * (e.g. a {@code @Scheduled} bean in a config class this module cannot edit). It reports whether the
 * active KEK is past its rotation interval; minting the new KEK remains a KMS/operator action that
 * calls {@link #rotateKey(String, int, SecretKey)}.
 */
public class KeyRotationService {
    private static final Logger log = LoggerFactory.getLogger(KeyRotationService.class);

    /** Default rotation interval for the active KEK when none is persisted. */
    public static final Duration DEFAULT_ROTATION_INTERVAL = Duration.ofDays(90);

    public record KeyMetadata(
            String keyId,
            int version,
            SecretKey secretKey,
            KeyStatus status
    ) {}

    public enum KeyStatus {
        ACTIVE,
        RETIRED,
        REVOKED
    }

    /** Result of a {@link #rotateDue()} check for a scheduler to act on. */
    public record RotationCheck(
            boolean dueForRotation,
            String activeKeyId,
            int activeVersion,
            Instant activatedAt,
            Instant rotationDueAt
    ) {}

    private final Map<String, KeyMetadata> keyStore = new ConcurrentHashMap<>();
    private volatile KeyMetadata activeKey;
    private volatile Instant activeActivatedAt;
    private final JdbcClient db;
    private final Duration rotationInterval;

    public KeyRotationService() {
        this(null, DEFAULT_ROTATION_INTERVAL);
    }

    /** Persists rotation metadata via {@code db} (may be null for a pure in-memory instance). */
    public KeyRotationService(JdbcClient db) {
        this(db, DEFAULT_ROTATION_INTERVAL);
    }

    public KeyRotationService(JdbcClient db, Duration rotationInterval) {
        this.db = db;
        this.rotationInterval = rotationInterval != null ? rotationInterval : DEFAULT_ROTATION_INTERVAL;
    }

    public synchronized void registerKey(String keyId, int version, SecretKey key, boolean makeActive) {
        KeyMetadata meta = new KeyMetadata(keyId, version, key, makeActive ? KeyStatus.ACTIVE : KeyStatus.RETIRED);
        keyStore.put(keyId, meta);
        keyStore.put(keyId + ":v" + version, meta);
        if (makeActive) {
            if (activeKey != null) {
                // Retire current active key
                keyStore.put(activeKey.keyId(), new KeyMetadata(activeKey.keyId(), activeKey.version(), activeKey.secretKey(), KeyStatus.RETIRED));
                keyStore.put(activeKey.keyId() + ":v" + activeKey.version(), new KeyMetadata(activeKey.keyId(), activeKey.version(), activeKey.secretKey(), KeyStatus.RETIRED));
                persistStatus(activeKey.keyId(), activeKey.version(), KeyStatus.RETIRED);
            }
            activeKey = meta;
            activeActivatedAt = Instant.now();
        }
        persistMetadata(meta, makeActive);
    }

    /**
     * Persists key metadata (never the key material). Failures are swallowed so an unavailable metadata
     * store never blocks a security-critical key registration/rotation held in memory.
     */
    private void persistMetadata(KeyMetadata meta, boolean makeActive) {
        if (db == null) return;
        try {
            Instant now = Instant.now();
            Instant dueAt = makeActive ? now.plus(rotationInterval) : null;
            db.sql("""
                    INSERT INTO key_rotation_metadata
                        (key_id, key_version, status, created_at, activated_at, retired_at, rotation_due_at)
                    VALUES (?, ?, ?, now(), ?, ?, ?)
                    ON CONFLICT (key_id, key_version) DO UPDATE SET
                        status = EXCLUDED.status,
                        -- Re-registering the same key at every boot must not restart its rotation clock.
                        activated_at = COALESCE(key_rotation_metadata.activated_at, EXCLUDED.activated_at),
                        retired_at = CASE WHEN EXCLUDED.status = 'ACTIVE' THEN NULL
                                          ELSE COALESCE(key_rotation_metadata.retired_at, EXCLUDED.retired_at) END,
                        rotation_due_at = COALESCE(key_rotation_metadata.rotation_due_at, EXCLUDED.rotation_due_at)
                    """)
                    .param(meta.keyId())
                    .param(meta.version())
                    .param(meta.status().name())
                    .param(makeActive ? java.sql.Timestamp.from(now) : null)
                    .param(makeActive ? null : java.sql.Timestamp.from(now))
                    .param(dueAt != null ? java.sql.Timestamp.from(dueAt) : null)
                    .update();
        } catch (Exception e) {
            // Metadata persistence is best-effort; the authoritative key state is the in-memory + KMS source.
        }
    }

    private void persistStatus(String keyId, int version, KeyStatus status) {
        if (db == null) return;
        try {
            db.sql("UPDATE key_rotation_metadata SET status = ?, retired_at = now() WHERE key_id = ? AND key_version = ?")
                    .param(status.name()).param(keyId).param(version).update();
        } catch (Exception e) {
            // best-effort
        }
    }

    /**
     * Reports whether the active KEK is past its rotation interval. A {@code @Scheduled} trigger should
     * call this periodically; when {@link RotationCheck#dueForRotation()} is true, operations/KMS must
     * mint a new KEK and call {@link #rotateKey(String, int, SecretKey)}. Prefers persisted timestamps
     * (surviving restarts) and falls back to the in-memory activation time.
     */
    public RotationCheck rotateDue() {
        KeyMetadata current = activeKey;
        if (current == null) {
            return new RotationCheck(false, null, 0, null, null);
        }
        Instant activatedAt = activeActivatedAt;
        Instant dueAt = null;
        if (db != null) {
            try {
                var row = db.sql("SELECT activated_at, rotation_due_at FROM key_rotation_metadata WHERE key_id = ? AND key_version = ?")
                        .param(current.keyId()).param(current.version())
                        .query((rs, n) -> new Instant[]{
                                rs.getTimestamp("activated_at") != null ? rs.getTimestamp("activated_at").toInstant() : null,
                                rs.getTimestamp("rotation_due_at") != null ? rs.getTimestamp("rotation_due_at").toInstant() : null
                        })
                        .optional();
                if (row.isPresent()) {
                    if (row.get()[0] != null) activatedAt = row.get()[0];
                    dueAt = row.get()[1];
                }
            } catch (Exception e) {
                // fall back to in-memory timestamps
            }
        }
        if (dueAt == null && activatedAt != null) {
            dueAt = activatedAt.plus(rotationInterval);
        }
        boolean due = dueAt != null && !Instant.now().isBefore(dueAt);
        return new RotationCheck(due, current.keyId(), current.version(), activatedAt, dueAt);
    }

    public KeyMetadata getActiveKey() {
        if (activeKey == null) {
            throw ApiException.badRequest("no_active_key", "No active KMS key configured");
        }
        return activeKey;
    }

    public KeyMetadata getKey(String keyId, int version) {
        KeyMetadata meta = keyStore.get(keyId + ":v" + version);
        if (meta == null) {
            meta = keyStore.get(keyId);
        }
        if (meta == null) {
            throw ApiException.notFound("KMS key not found: " + keyId + " version " + version);
        }
        if (meta.status() == KeyStatus.REVOKED) {
            throw ApiException.forbidden("KMS key has been revoked: " + keyId);
        }
        return meta;
    }

    public synchronized void rotateKey(String newKeyId, int newVersion, SecretKey newKey) {
        registerKey(newKeyId, newVersion, newKey, true);
    }

    public EnvelopeEncryption.EncryptedField reEncrypt(EnvelopeEncryption.EncryptedField oldField) {
        if (oldField == null) {
            return null;
        }
        KeyMetadata oldKeyMeta = getKey(oldField.keyId(), oldField.keyVersion());
        // Decrypt using historical key
        String plaintext = EnvelopeEncryption.decrypt(oldField, oldKeyMeta.secretKey());

        // Re-encrypt under active key
        KeyMetadata currentActive = getActiveKey();
        return EnvelopeEncryption.encrypt(
                plaintext,
                oldField.aad(),
                currentActive.keyId(),
                currentActive.version(),
                currentActive.secretKey()
        );
    }

    public BatchReEncryptionResult batchReEncrypt(java.util.List<EnvelopeEncryption.EncryptedField> fields) {
        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger failureCount = new AtomicInteger(0);
        java.util.List<EnvelopeEncryption.EncryptedField> updated = new java.util.ArrayList<>();

        for (EnvelopeEncryption.EncryptedField field : fields) {
            try {
                updated.add(reEncrypt(field));
                successCount.incrementAndGet();
            } catch (Exception e) {
                failureCount.incrementAndGet();
                updated.add(field); // Keep old if failed
            }
        }
        return new BatchReEncryptionResult(successCount.get(), failureCount.get(), updated);
    }

    public record BatchReEncryptionResult(
            int migratedCount,
            int failedCount,
            java.util.List<EnvelopeEncryption.EncryptedField> results
    ) {}

    // ------------------------------------------------------------------ master key ring

    /**
     * Records every key of the ring in {@code key_rotation_metadata} (current ACTIVE, previous RETIRED) with its key
     * check value, so the rotation clock survives restarts and a key id can never silently change its material.
     * A key id whose stored check value differs from the configured key is refused in production (the data written
     * under that id would become unreadable); outside production it is logged and the record updated.
     */
    public synchronized void registerRing(MasterKeyRing ring, boolean production) {
        List<String> ids = ring.keyIds();
        if (ids.size() == 1 && !ids.contains(KmsSecretProvider.LEGACY_KEK_ID)) continueLegacyClock(ring.currentKeyId());
        for (int i = ids.size() - 1; i >= 0; i--) {
            String id = ids.get(i);
            boolean current = id.equals(ring.currentKeyId());
            verifyCheckValue(id, ring.checkValue(id), production);
            registerKey(id, RING_KEY_VERSION, ring.subkey(id, MasterKeyRing.Purpose.KEK_SECRETS), current);
            recordCheckValue(id, ring.checkValue(id));
        }
    }

    /**
     * Before the ring, the one root key was recorded as {@value KmsSecretProvider#LEGACY_KEK_ID}. On the first start
     * after the upgrade that key is configured under a ring id (by default {@code mk-1}), so it would get a new row
     * and a fresh 90-day rotation clock while the old row stayed ACTIVE for ever. When the current id has no row
     * yet and a pre-ring row is still active, the current id takes over that row's activation time and due date
     * and the pre-ring row is retired. Only a one-key ring does this: a ring that already lists previous keys has
     * been rotated since.
     */
    private void continueLegacyClock(String currentKeyId) {
        if (db == null) return;
        try {
            int adopted = db.sql("""
                    INSERT INTO key_rotation_metadata
                        (key_id, key_version, status, created_at, activated_at, retired_at, rotation_due_at)
                    SELECT ?, ?, 'ACTIVE', now(), legacy.activated_at, NULL, legacy.rotation_due_at
                    FROM key_rotation_metadata legacy
                    WHERE legacy.key_id = ? AND legacy.key_version = 1 AND legacy.status = 'ACTIVE'
                      AND legacy.check_value IS NULL
                    ON CONFLICT (key_id, key_version) DO NOTHING
                    """)
                    .param(currentKeyId).param(RING_KEY_VERSION).param(KmsSecretProvider.LEGACY_KEK_ID)
                    .update();
            if (adopted > 0) {
                persistStatus(KmsSecretProvider.LEGACY_KEK_ID, 1, KeyStatus.RETIRED);
                log.info("Master key '{}' continues the rotation clock of the pre-ring key '{}'", currentKeyId,
                        KmsSecretProvider.LEGACY_KEK_ID);
            }
        } catch (Exception e) {
            log.warn("Could not carry over the pre-ring key rotation clock: {}", e.getClass().getSimpleName());
        }
    }

    /** Ring keys are identified by id alone; their metadata rows use this version. */
    public static final int RING_KEY_VERSION = 1;

    private void verifyCheckValue(String keyId, String checkValue, boolean production) {
        if (db == null) return;
        Optional<String> stored;
        try {
            stored = db.sql("SELECT check_value FROM key_rotation_metadata WHERE key_id = ? AND key_version = ?")
                    .param(keyId).param(RING_KEY_VERSION)
                    .query((rs, n) -> Optional.ofNullable(rs.getString(1))).optional().flatMap(o -> o);
        } catch (Exception e) {
            log.warn("Could not read the key check value for master key {}: {}", keyId, e.getClass().getSimpleName());
            return;
        }
        if (stored.isPresent() && !java.security.MessageDigest.isEqual(
                stored.get().getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                checkValue.getBytes(java.nio.charset.StandardCharsets.US_ASCII))) {
            String message = "Master key id '" + keyId + "' was registered earlier with different key material. "
                    + "Data written under that id would be unreadable. A rotation needs a NEW key id; restore the "
                    + "original key for '" + keyId + "'.";
            if (production) throw new IllegalStateException(message);
            log.warn("{} (non-production: continuing and recording the new check value)", message);
        }
    }

    private void recordCheckValue(String keyId, String checkValue) {
        if (db == null) return;
        try {
            db.sql("UPDATE key_rotation_metadata SET check_value = ? WHERE key_id = ? AND key_version = ?")
                    .param(checkValue).param(keyId).param(RING_KEY_VERSION).update();
        } catch (Exception e) {
            log.warn("Could not record the key check value for master key {}: {}", keyId, e.getClass().getSimpleName());
        }
    }

    // ------------------------------------------------------------------ re-encryption job

    /**
     * Implemented by every bean that stores data under the master key ring (the card vault, {@link KmsSecretProvider});
     * {@link KeyRotationMonitor} collects them so the re-encryption job covers every column.
     */
    public interface TargetSource {
        List<ReEncryptionTarget> reEncryptionTargets();
    }

    /** One stored row handed to a {@link RowRewriter}: its id, the stored value and the context columns. */
    public record Row(UUID id, String value, Map<String, Object> columns) {}

    /** Decrypts a row with whatever key and format it was written in and returns the columns to write back. */
    @FunctionalInterface
    public interface RowRewriter {
        /** Returns column -> new value; must include the target's value column. Throws if the row cannot be read. */
        Map<String, Object> rewrite(Row row);
    }

    /**
     * A column holding ciphertext that must end up under the current master key.
     *
     * @param name            short name for logs and metrics
     * @param table           table with a uuid {@code id} primary key
     * @param valueColumn     the ciphertext column
     * @param contextColumns  extra columns the rewriter needs (for example the AAD context)
     * @param onlyWhere       optional SQL filter restricting which rows the job owns (null for all)
     * @param alsoPendingWhen optional SQL condition that also makes a row pending (null for none)
     * @param rewriter        decrypt-and-re-encrypt function
     */
    public record ReEncryptionTarget(String name, String table, String valueColumn, List<String> contextColumns,
                                     String onlyWhere, String alsoPendingWhen, RowRewriter rewriter) {
        public ReEncryptionTarget {
            for (String ident : concat(List.of(table, valueColumn), contextColumns)) {
                if (!ident.matches("[a-z_][a-z0-9_]*")) throw new IllegalArgumentException("Bad identifier " + ident);
            }
        }

        String pendingSql() {
            String notCurrent = "(" + valueColumn + " IS NOT NULL AND left(" + valueColumn + ", :plen) IS DISTINCT FROM :prefix"
                    + (alsoPendingWhen == null ? "" : " OR " + alsoPendingWhen) + ")";
            return onlyWhere == null ? notCurrent : "(" + onlyWhere + ") AND " + notCurrent;
        }

        private static List<String> concat(List<String> a, List<String> b) {
            List<String> out = new ArrayList<>(a);
            if (b != null) out.addAll(b);
            return out;
        }
    }

    /** Outcome of one job run over one target. {@code remaining} counts rows still pending after the run. */
    public record ReEncryptionRun(String target, int rewritten, int failed, int batches, long remaining) {}

    /**
     * Rewrites up to {@code maxBatches} batches of pending rows under the current key. Each batch is its own
     * transaction and locks only its rows ({@code FOR UPDATE SKIP LOCKED}), so the job runs alongside live traffic;
     * every update also checks the stored value has not changed. Rows that cannot be decrypted are skipped and counted.
     * Rows already under the current key are never selected, so the job is idempotent and resumes where it stopped.
     */
    public static ReEncryptionRun reEncrypt(JdbcClient db, TransactionTemplate tx, ReEncryptionTarget target,
                                            String currentPrefix, int batchSize, int maxBatches) {
        int size = Math.max(1, batchSize);
        int rewritten = 0;
        int failed = 0;
        int batches = 0;
        UUID after = null;
        String cols = String.join(", ", target.contextColumns());
        String select = "SELECT id, " + target.valueColumn() + (cols.isEmpty() ? "" : ", " + cols)
                + " FROM " + target.table() + " WHERE " + target.pendingSql()
                + " AND (CAST(:after AS uuid) IS NULL OR id > CAST(:after AS uuid))"
                + " ORDER BY id LIMIT :n FOR UPDATE SKIP LOCKED";
        while (batches < Math.max(1, maxBatches)) {
            final UUID cursor = after;
            BatchOutcome outcome = inTransaction(tx, () -> {
                List<Row> rows = db.sql(select)
                        .param("plen", currentPrefix.length()).param("prefix", currentPrefix)
                        .param("after", cursor, java.sql.Types.OTHER).param("n", size)
                        .query((rs, i) -> {
                            Map<String, Object> ctx = new LinkedHashMap<>();
                            for (String c : target.contextColumns()) ctx.put(c, rs.getObject(c));
                            return new Row(rs.getObject(1, UUID.class), rs.getString(2), ctx);
                        }).list();
                int ok = 0;
                int bad = 0;
                for (Row row : rows) {
                    Map<String, Object> updates;
                    try {
                        updates = target.rewriter().rewrite(row);
                    } catch (RuntimeException e) {
                        bad++;
                        log.warn("Re-encryption: {} row {} could not be read under any configured key ({})",
                                target.name(), row.id(), e.getClass().getSimpleName());
                        continue;
                    }
                    StringBuilder sql = new StringBuilder("UPDATE ").append(target.table()).append(" SET ");
                    int k = 0;
                    for (String col : updates.keySet()) {
                        if (!col.matches("[a-z_][a-z0-9_]*")) throw new IllegalArgumentException("Bad column " + col);
                        if (k++ > 0) sql.append(", ");
                        sql.append(col).append(" = :c_").append(col);
                    }
                    sql.append(" WHERE id = :id AND ").append(target.valueColumn()).append(" = :old");
                    var stmt = db.sql(sql.toString()).param("id", row.id()).param("old", row.value());
                    for (var e : updates.entrySet()) stmt = stmt.param("c_" + e.getKey(), e.getValue());
                    ok += stmt.update();
                }
                UUID last = rows.isEmpty() ? null : rows.getLast().id();
                return new BatchOutcome(ok, bad, rows.size(), last);
            });
            batches++;
            rewritten += outcome.rewritten();
            failed += outcome.failed();
            if (outcome.last() == null || outcome.selected() < size) break;
            after = outcome.last();
        }
        long remaining = countPending(db, target, currentPrefix);
        if (rewritten > 0 || failed > 0) {
            log.info("Re-encryption: {} rewrote {} rows under {} ({} unreadable, {} still pending)",
                    target.name(), rewritten, currentPrefix, failed, remaining);
        }
        return new ReEncryptionRun(target.name(), rewritten, failed, batches, remaining);
    }

    private record BatchOutcome(int rewritten, int failed, int selected, UUID last) {}

    private static BatchOutcome inTransaction(TransactionTemplate tx, java.util.function.Supplier<BatchOutcome> work) {
        return tx == null ? work.get() : tx.execute(status -> work.get());
    }

    /** Rows of {@code target} not yet under the current key (or otherwise pending). */
    public static long countPending(JdbcClient db, ReEncryptionTarget target, String currentPrefix) {
        Long n = db.sql("SELECT count(*) FROM " + target.table() + " WHERE " + target.pendingSql())
                .param("plen", currentPrefix.length()).param("prefix", currentPrefix)
                .query(Long.class).single();
        return n == null ? 0 : n;
    }

    /**
     * Rows of {@code target} per key: the v2 key id, {@code pre-ring-envelope} for ENC:v1 envelopes, or
     * {@code pre-ring} for anything else (older vault formats or values never encrypted).
     */
    public static Map<String, Long> countByKey(JdbcClient db, ReEncryptionTarget target) {
        String v = target.valueColumn();
        String sql = "SELECT CASE WHEN " + v + " LIKE 'ENC:v2:%' THEN split_part(" + v + ", ':', 3)"
                + " WHEN " + v + " LIKE 'ENC:v1:%' THEN 'pre-ring-envelope' ELSE 'pre-ring' END AS bucket, count(*)"
                + " FROM " + target.table() + " WHERE " + v + " IS NOT NULL"
                + (target.onlyWhere() == null ? "" : " AND (" + target.onlyWhere() + ")")
                + " GROUP BY 1 ORDER BY 1";
        Map<String, Long> out = new LinkedHashMap<>();
        db.sql(sql).query((rs, i) -> out.put(rs.getString(1), rs.getLong(2))).list();
        return out;
    }
}
