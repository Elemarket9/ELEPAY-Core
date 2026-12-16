package com.elepay.common;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.*;
import com.elepay.security.pqc.CryptoSuites;
import com.elepay.security.pqc.HybridSignature;
import com.elepay.security.pqc.SignatureSuite;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Signed checkpoints over the audit chain head, using hybrid Ed25519 + ML-DSA-65 signatures. A checkpoint
 * commits to the last entry id, its hash and the number of entries; anyone holding the published public
 * keys can verify it, and the chain up to it can no longer be rewritten without breaking the signature.
 * Export checkpoints to write-once storage (object lock / WORM) to keep them out of an attacker's reach.
 *
 * <p>Signature versions:
 * <ul>
 *   <li><b>v1</b> (existing rows): separate Ed25519 and ML-DSA-65 signatures over the v1 message. Still verified.</li>
 *   <li><b>v2</b> (all new checkpoints): one IETF-composite signature ({@code HybridSignature}) over the v2 message
 *       with the context string {@value #CHECKPOINT_CONTEXT}, stored self-describing in {@code signature}.</li>
 * </ul>
 *
 * <p>Trust (audit finding M4): the public keys in {@code integrity_key} sit in the same database an insider could
 * write to, so they are not trusted on their own. {@code elepay.integrity.trusted-checkpoint-keys} pins the signing
 * keys by fingerprint (64 hex digits, recommended) or key id (16 hex digits); a checkpoint verifies only if its key
 * is pinned and the stored public keys hash to the pinned value. In production an empty pin set fails verification.
 */
@Component
public class AuditCheckpoints {
    private static final Logger log = LoggerFactory.getLogger(AuditCheckpoints.class);
    /** Context string bound into every v2 checkpoint signature. */
    public static final String CHECKPOINT_CONTEXT = "elepay-audit-checkpoint";
    public static final int SIGNATURE_V1 = 1;
    public static final int SIGNATURE_V2 = 2;
    static final String PINS_PROPERTY = "elepay.integrity.trusted-checkpoint-keys";

    private final JdbcClient db;
    private final IntegrityKeys keys;
    private final Audit audit;
    private final OpsQueue ops;
    private final boolean scheduled;
    private ScheduledJobLock jobLock;
    private org.springframework.transaction.support.TransactionTemplate scheduledTransaction;
    private Set<String> pinnedKeys = Set.of();
    private boolean requirePinnedKeys;
    private Duration maxUnsignedAge = Duration.ofHours(2);
    private CryptoSuites suites = CryptoSuites.defaults();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setJobLock(ScheduledJobLock jobLock) {
        this.jobLock = jobLock;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void setTransactionManager(org.springframework.transaction.PlatformTransactionManager transactionManager) {
        this.scheduledTransaction = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
    }

    public AuditCheckpoints(JdbcClient db, IntegrityKeys keys, Audit audit,
                            @Value("${elepay.integrity.checkpoints-enabled:true}") boolean scheduled) {
        this(db, keys, audit, null, scheduled);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AuditCheckpoints(JdbcClient db, IntegrityKeys keys, Audit audit,
                            @org.springframework.beans.factory.annotation.Autowired(required = false) OpsQueue ops,
                            @Value("${elepay.integrity.checkpoints-enabled:true}") boolean scheduled) {
        this.db = db;
        this.keys = keys;
        this.audit = audit;
        this.ops = ops;
        this.scheduled = scheduled;
    }

    /**
     * Pins the checkpoint signing keys and decides whether pins are mandatory (always in production). Called by
     * Spring; code that builds this class directly trusts the recorded keys, as before.
     */
    @org.springframework.beans.factory.annotation.Autowired
    void configureTrust(@Value("${" + PINS_PROPERTY + ":}") String trustedKeys, Environment env, CryptoSuites suites) {
        configureTrust(parsePins(trustedKeys), RuntimeMode.isProduction(env), suites);
        if (requirePinnedKeys) {
            requireTrustedWriter();
            long intervalMs = env.getProperty("elepay.integrity.checkpoint-ms", Long.class, 3600000L);
            long maxAgeMs = env.getProperty("elepay.integrity.checkpoint-max-unsigned-ms", Long.class, 7200000L);
            if (!scheduled || intervalMs <= 0 || maxAgeMs <= intervalMs || maxAgeMs > Duration.ofDays(1).toMillis()) {
                throw new IllegalStateException("Production requires scheduled audit checkpoints with a bounded signing interval");
            }
            maxUnsignedAge = Duration.ofMillis(maxAgeMs);
        }
    }

    void configureTrust(Set<String> pins, boolean requirePins, CryptoSuites suites) {
        this.pinnedKeys = Set.copyOf(pins);
        this.requirePinnedKeys = requirePins;
        if (suites != null) this.suites = suites;
    }

    /** Pins are lower-case hex: a 64-digit fingerprint or a 16-digit key id. Anything else is a configuration error. */
    static Set<String> parsePins(String configured) {
        Set<String> out = new LinkedHashSet<>();
        if (configured == null) return out;
        for (String raw : configured.split(",")) {
            String pin = raw.trim().toLowerCase(Locale.ROOT);
            if (pin.isEmpty()) continue;
            if (!pin.matches("[0-9a-f]{16}|[0-9a-f]{64}")) {
                throw new IllegalStateException(PINS_PROPERTY + " entries must be a 64-hex fingerprint or a 16-hex "
                        + "key id (see IntegrityKeys.main): " + raw.trim());
            }
            out.add(pin);
        }
        return out;
    }

    public record Checkpoint(UUID id, long lastEntryId, String lastEntryHash, long entries, OffsetDateTime createdAt,
                             String keyId, String algorithm, String ed25519Signature, String mldsa65Signature,
                             int signatureVersion, String signature) {
        /** A v1 checkpoint (separate Ed25519 and ML-DSA-65 signatures). */
        public Checkpoint(UUID id, long lastEntryId, String lastEntryHash, long entries, OffsetDateTime createdAt,
                          String keyId, String algorithm, String ed25519Signature, String mldsa65Signature) {
            this(id, lastEntryId, lastEntryHash, entries, createdAt, keyId, algorithm, ed25519Signature,
                    mldsa65Signature, SIGNATURE_V1, null);
        }
    }

    /**
     * {@code keyTrusted}: the signing key is pinned (or, outside production with no pins, recorded) and its stored
     * public keys hash to its id. {@code signatureValid} implies {@code keyTrusted}.
     */
    public record CheckpointCheck(UUID id, long lastEntryId, int signatureVersion, boolean keyTrusted,
                                  boolean signatureValid, boolean chainMatches) {}

    public record Report(boolean valid, long entriesVerified, String chainHead, String failure,
                         List<CheckpointCheck> checkpoints) {}

    @EventListener(ApplicationReadyEvent.class)
    void registerKeys() {
        keys.register(db);
    }

    public static byte[] message(long lastEntryId, String lastEntryHash, long entries, OffsetDateTime createdAt) {
        return message("v1", lastEntryId, lastEntryHash, entries, createdAt);
    }

    /** The message a v2 checkpoint signature covers (signed with context {@value #CHECKPOINT_CONTEXT}). */
    public static byte[] messageV2(long lastEntryId, String lastEntryHash, long entries, OffsetDateTime createdAt) {
        return message("v2", lastEntryId, lastEntryHash, entries, createdAt);
    }

    private static byte[] message(String version, long lastEntryId, String lastEntryHash, long entries,
                                  OffsetDateTime createdAt) {
        return ("elepay-audit-checkpoint:" + version + "\n" + lastEntryId + "\n" + lastEntryHash + "\n" + entries
                + "\n" + createdAt.toInstant()).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Verifies a checkpoint's signature (v1 or v2) against provided public keys without requiring database access.
     * The caller is responsible for having obtained the keys from a trusted source.
     */
    public static boolean verifyCheckpoint(IntegrityKeys.PublicKeys keys, Checkpoint checkpoint) {
        return verifyCheckpoint(CryptoSuites.defaults(), keys, checkpoint);
    }

    /** As {@link #verifyCheckpoint(IntegrityKeys.PublicKeys, Checkpoint)} under a suite policy (deny-list). */
    public static boolean verifyCheckpoint(CryptoSuites policy, IntegrityKeys.PublicKeys keys, Checkpoint checkpoint) {
        if (keys == null || checkpoint == null || checkpoint.createdAt() == null || checkpoint.lastEntryHash() == null) {
            return false;
        }
        return switch (checkpoint.signatureVersion()) {
            case SIGNATURE_V1 -> policy.allowed(SignatureSuite.HYBRID_MLDSA65_ED25519.id())
                    && IntegrityKeys.verify(keys,
                    message(checkpoint.lastEntryId(), checkpoint.lastEntryHash(), checkpoint.entries(),
                            checkpoint.createdAt()),
                    checkpoint.ed25519Signature(), checkpoint.mldsa65Signature());
            case SIGNATURE_V2 -> matchesSignatureMetadata(checkpoint)
                    && IntegrityKeys.verifyComposite(policy, keys, CHECKPOINT_CONTEXT,
                            messageV2(checkpoint.lastEntryId(), checkpoint.lastEntryHash(), checkpoint.entries(),
                                    checkpoint.createdAt()),
                            checkpoint.signature());
            default -> false;
        };
    }

    private static boolean matchesSignatureMetadata(Checkpoint checkpoint) {
        try {
            var signature = HybridSignature.Signed.decode(checkpoint.signature());
            return signature.keyId().equals(checkpoint.keyId())
                    && signature.suite().id().equals(checkpoint.algorithm());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** Whether recorded public keys are trusted: their stored id matches their material, and they are pinned. */
    boolean trusted(IntegrityKeys.PublicKeys k) {
        if (k == null) return false;
        String fingerprint;
        try {
            fingerprint = IntegrityKeys.fingerprint(k);
        } catch (RuntimeException e) {
            return false; // wrong parameter sets or unparseable keys
        }
        if (!fingerprint.startsWith(k.keyId())) return false; // a row whose id does not belong to its keys
        if (pinnedKeys.isEmpty()) return !requirePinnedKeys;
        return isPinned(k.keyId(), fingerprint);
    }

    private boolean isPinned(String keyId, String fingerprint) {
        return pinnedKeys.contains(fingerprint) || pinnedKeys.contains(keyId);
    }

    private void requireTrustedWriter() {
        if (!requirePinnedKeys) return;
        if (keys.suites().signatureSuite() != SignatureSuite.HYBRID_MLDSA65_ED25519) {
            throw new IllegalStateException("Production audit checkpoint signing requires the hybrid signature suite");
        }
        if (!isPinned(keys.signingKeyId(), IntegrityKeys.fingerprint(keys.publicKeys()))) {
            throw new IllegalStateException("Production audit checkpoint signing key must be pinned in " + PINS_PROPERTY);
        }
    }

    /** Signs the current chain head. Returns empty when nothing new has been logged since the last checkpoint. */
    @Transactional
    public Optional<Checkpoint> create() {
        requireTrustedWriter();
        keys.register(db);
        record Head(long id, String hash, long count) {}
        var head = db.sql("""
                SELECT id, entry_hash, (SELECT count(*) FROM audit_log) FROM audit_log
                WHERE entry_hash IS NOT NULL ORDER BY id DESC LIMIT 1""")
                .query((rs, i) -> new Head(rs.getLong(1), rs.getString(2), rs.getLong(3))).optional();
        if (head.isEmpty()) return Optional.empty();
        long last = db.sql("SELECT coalesce(max(last_entry_id), 0) FROM audit_checkpoint").query(Long.class).single();
        if (last >= head.get().id()) return Optional.empty();
        OffsetDateTime now = OffsetDateTime.ofInstant(Instant.now().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        String signature = keys.signComposite(CHECKPOINT_CONTEXT,
                messageV2(head.get().id(), head.get().hash(), head.get().count(), now));
        var cp = new Checkpoint(UUID.randomUUID(), head.get().id(), head.get().hash(), head.get().count(), now,
                keys.signingKeyId(), keys.suites().signatureSuite().id(), null, null, SIGNATURE_V2, signature);
        db.sql("""
                INSERT INTO audit_checkpoint (id, last_entry_id, last_entry_hash, entries, created_at, key_id, algorithm,
                    ed25519_signature, mldsa65_signature, signature_version, signature)
                VALUES (:id, :last, :hash, :n, :at, :key, :alg, NULL, NULL, :version, :sig)""")
                .param("id", cp.id()).param("last", cp.lastEntryId()).param("hash", cp.lastEntryHash())
                .param("n", cp.entries()).param("at", cp.createdAt()).param("key", cp.keyId())
                .param("alg", cp.algorithm()).param("version", cp.signatureVersion()).param("sig", cp.signature())
                .update();
        return Optional.of(cp);
    }

    @Scheduled(fixedDelayString = "${elepay.integrity.checkpoint-ms:3600000}",
            initialDelayString = "${elepay.integrity.checkpoint-initial-delay-ms:${elepay.integrity.checkpoint-ms:3600000}}")
    void scheduledCheckpoint() {
        if (!scheduled) return;
        Runnable run = () -> {
            try {
                if (scheduledTransaction == null) create();
                else scheduledTransaction.execute(status -> create());
            } catch (Exception e) {
                log.error("Audit checkpoint creation failed", e);
                if (ops != null) {
                    try {
                        ops.raise("audit_checkpoint_failed", "critical", "audit:checkpoint",
                                Map.of("error", String.valueOf(e.getMessage())));
                    } catch (Exception ignored) {
                        // Best-effort alerting if DB itself is unreachable
                    }
                }
            }
        };
        if (jobLock != null) {
            jobLock.runIfLeader("audit-checkpoint", run);
        } else {
            run.run();
        }
    }

    /**
     * Every signing key's public half, oldest first, for auditors, with the SHA-256 fingerprint to pin (null if the
     * recorded keys cannot be parsed as Ed25519 + ML-DSA-65).
     */
    public List<Map<String, Object>> publicKeyRecords() {
        List<Map<String, Object>> rows = db.sql("""
                SELECT key_id, algorithm, ed25519_public, mldsa65_public, created_at FROM integrity_key
                ORDER BY created_at""").query().listOfRows();
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Map<String, Object> withFingerprint = new LinkedHashMap<>(row);
            String fingerprint;
            try {
                fingerprint = IntegrityKeys.fingerprint(new IntegrityKeys.PublicKeys(String.valueOf(row.get("key_id")),
                        String.valueOf(row.get("algorithm")), (String) row.get("ed25519_public"),
                        (String) row.get("mldsa65_public")));
            } catch (RuntimeException e) {
                fingerprint = null;
            }
            withFingerprint.put("fingerprint", fingerprint);
            out.add(withFingerprint);
        }
        return out;
    }

    /** Supplies one signed anchor to an independently operated write-once checkpoint collector. */
    public Optional<Checkpoint> latest() {
        return db.sql("""
                SELECT id, last_entry_id, last_entry_hash, entries, created_at, key_id, algorithm,
                       ed25519_signature, mldsa65_signature, signature_version, signature
                FROM audit_checkpoint ORDER BY last_entry_id DESC LIMIT 1""")
                .query((rs, i) -> new Checkpoint(rs.getObject(1, UUID.class), rs.getLong(2), rs.getString(3),
                        rs.getLong(4), rs.getObject(5, OffsetDateTime.class), rs.getString(6), rs.getString(7),
                        rs.getString(8), rs.getString(9), rs.getInt(10), rs.getString(11))).optional();
    }

    /** Bounded readiness check; the full chain is verified separately through the operations API. */
    public boolean productionReady() {
        if (!requirePinnedKeys) return true;
        var latest = latest();
        if (latest.isEmpty()) {
            return !db.sql("SELECT EXISTS (SELECT 1 FROM audit_log)").query(Boolean.class).single();
        }
        var cp = latest.get();
        var key = db.sql("SELECT key_id, algorithm, ed25519_public, mldsa65_public FROM integrity_key WHERE key_id = :key")
                .param("key", cp.keyId()).query((rs, i) -> new IntegrityKeys.PublicKeys(rs.getString(1),
                        rs.getString(2), rs.getString(3), rs.getString(4))).optional().orElse(null);
        return trusted(key) && verifyCheckpoint(suites, key, cp)
                && db.sql("SELECT EXISTS (SELECT 1 FROM audit_log WHERE id = :id AND entry_hash = :hash)")
                        .param("id", cp.lastEntryId()).param("hash", cp.lastEntryHash()).query(Boolean.class).single()
                && !hasOverdueUnsignedEntries(cp.lastEntryId());
    }

    private boolean hasOverdueUnsignedEntries(long lastEntry) {
        return db.sql("""
                SELECT created_at FROM audit_log WHERE id > :id ORDER BY id LIMIT 1""")
                .param("id", lastEntry).query(OffsetDateTime.class).optional()
                .map(first -> first.toInstant().isBefore(Instant.now().minus(maxUnsignedAge)))
                .orElse(false);
    }

    /**
     * Verifies the whole chain and every checkpoint's hybrid signature against the recorded public keys, trusting
     * only pinned keys (see the class comment). Not wrapped in one transaction: a detected tampering must produce a
     * report, not roll back the request.
     */
    public Report verify() {
        Audit.VerificationResult chain;
        try {
            chain = audit.verifyChain();
        } catch (Audit.AuditTamperedException e) {
            return new Report(false, 0, null, e.getMessage(), List.of());
        }
        Map<String, IntegrityKeys.PublicKeys> publicKeys = new HashMap<>();
        db.sql("SELECT key_id, algorithm, ed25519_public, mldsa65_public FROM integrity_key")
                .query((rs, i) -> new IntegrityKeys.PublicKeys(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getString(4))).list().forEach(k -> publicKeys.put(k.keyId(), k));
        List<Checkpoint> all = db.sql("""
                SELECT id, last_entry_id, last_entry_hash, entries, created_at, key_id, algorithm, ed25519_signature,
                       mldsa65_signature, signature_version, signature FROM audit_checkpoint ORDER BY last_entry_id""")
                .query((rs, i) -> new Checkpoint(rs.getObject(1, UUID.class), rs.getLong(2), rs.getString(3),
                        rs.getLong(4), rs.getObject(5, OffsetDateTime.class), rs.getString(6), rs.getString(7),
                        rs.getString(8), rs.getString(9), rs.getInt(10), rs.getString(11))).list();
        if (requirePinnedKeys && pinnedKeys.isEmpty()) {
            List<CheckpointCheck> untrusted = all.stream()
                    .map(cp -> new CheckpointCheck(cp.id(), cp.lastEntryId(), cp.signatureVersion(), false, false, false))
                    .toList();
            return new Report(false, chain.entriesVerified(), chain.latestHash(), "No trusted checkpoint keys are "
                    + "pinned (" + PINS_PROPERTY + "); keys stored in the database are not trusted on their own",
                    untrusted);
        }
        if (requirePinnedKeys && all.isEmpty() && chain.entriesVerified() > 0) {
            return new Report(false, chain.entriesVerified(), chain.latestHash(),
                    "No signed audit checkpoint exists", List.of());
        }
        List<CheckpointCheck> checks = new ArrayList<>();
        boolean ok = true;
        for (Checkpoint cp : all) {
            var k = publicKeys.get(cp.keyId());
            boolean trusted = trusted(k);
            boolean sig = trusted && verifyCheckpoint(suites, k, cp);
            String stored = db.sql("SELECT entry_hash FROM audit_log WHERE id = :id").param("id", cp.lastEntryId())
                    .query(String.class).optional().orElse(null);
            long count = db.sql("SELECT count(*) FROM audit_log WHERE id <= :id").param("id", cp.lastEntryId())
                    .query(Long.class).single();
            boolean matches = cp.lastEntryHash().equals(stored) && count == cp.entries();
            checks.add(new CheckpointCheck(cp.id(), cp.lastEntryId(), cp.signatureVersion(), trusted, sig, matches));
            ok &= sig && matches;
        }
        if (ok && requirePinnedKeys && !all.isEmpty() && hasOverdueUnsignedEntries(all.getLast().lastEntryId())) {
            return new Report(false, chain.entriesVerified(), chain.latestHash(),
                    "Audit entries remain unsigned beyond the allowed checkpoint interval", checks);
        }
        return new Report(ok, chain.entriesVerified(), chain.latestHash(), ok ? null : "A checkpoint does not verify",
                checks);
    }
}
