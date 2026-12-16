package com.elepay.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.PostgresTestBase;
import com.elepay.security.pqc.CryptoSuites;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/** V117: existing v1 checkpoints keep verifying next to new composite v2 ones, and pinning decides trust. */
class AuditCheckpointsV2IT extends PostgresTestBase {
    @Autowired Audit audit;
    @Autowired AuditCheckpoints checkpoints;
    @Autowired IntegrityKeys keys;
    @Autowired CryptoSuites suites;
    @Autowired JdbcClient db;

    private UUID insertV1Checkpoint() {
        keys.register(db);
        audit.record("it", "pqc.v1_checkpoint", "test", Map.of("n", 1));
        record Head(long id, String hash, long count) {}
        Head head = db.sql("""
                SELECT id, entry_hash, (SELECT count(*) FROM audit_log WHERE id <= a.id) FROM audit_log a
                WHERE entry_hash IS NOT NULL ORDER BY id DESC LIMIT 1""")
                .query((rs, i) -> new Head(rs.getLong(1), rs.getString(2), rs.getLong(3))).single();
        OffsetDateTime at = OffsetDateTime.ofInstant(Instant.now().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        var sig = keys.sign(AuditCheckpoints.message(head.id(), head.hash(), head.count(), at));
        UUID id = UUID.randomUUID();
        db.sql("""
                INSERT INTO audit_checkpoint (id, last_entry_id, last_entry_hash, entries, created_at, key_id, algorithm,
                    ed25519_signature, mldsa65_signature)
                VALUES (:id, :last, :hash, :n, :at, :key, :alg, :ed, :ml)""")
                .param("id", id).param("last", head.id()).param("hash", head.hash()).param("n", head.count())
                .param("at", at).param("key", sig.keyId()).param("alg", sig.algorithm()).param("ed", sig.ed25519())
                .param("ml", sig.mldsa65()).update();
        return id;
    }

    private AuditCheckpoints.CheckpointCheck check(AuditCheckpoints.Report report, UUID id) {
        return report.checkpoints().stream().filter(c -> c.id().equals(id)).findFirst().orElseThrow();
    }

    @Test
    void v1AndV2CheckpointsVerifyAndOnlyPinnedKeysAreTrusted() {
        UUID v1 = insertV1Checkpoint();
        audit.record("it", "pqc.v2_checkpoint", "test", Map.of("n", 2));
        AuditCheckpoints.Checkpoint created = checkpoints.create().orElseThrow();
        assertThat(created.signatureVersion()).isEqualTo(2);
        assertThat(created.signature()).startsWith("elepay-sig:1:HYBRID_MLDSA65_ED25519:" + keys.signingKeyId() + ":");
        assertThat(created.ed25519Signature()).isNull();
        UUID v2 = created.id();

        try {
            var report = checkpoints.verify();
            assertThat(check(report, v1)).extracting(AuditCheckpoints.CheckpointCheck::signatureVersion,
                    AuditCheckpoints.CheckpointCheck::signatureValid, AuditCheckpoints.CheckpointCheck::chainMatches)
                    .containsExactly(1, true, true);
            assertThat(check(report, v2)).extracting(AuditCheckpoints.CheckpointCheck::signatureVersion,
                    AuditCheckpoints.CheckpointCheck::signatureValid, AuditCheckpoints.CheckpointCheck::chainMatches)
                    .containsExactly(2, true, true);

            String fingerprint = IntegrityKeys.fingerprint(keys.publicKeys());
            checkpoints.configureTrust(AuditCheckpoints.parsePins(fingerprint), true, suites);
            report = checkpoints.verify();
            assertThat(check(report, v1).signatureValid()).isTrue();
            assertThat(check(report, v2).signatureValid()).isTrue();

            checkpoints.configureTrust(AuditCheckpoints.parsePins("0123456789abcdef"), true, suites);
            report = checkpoints.verify();
            assertThat(report.valid()).isFalse();
            assertThat(check(report, v2).keyTrusted()).isFalse();
            assertThat(check(report, v2).signatureValid()).isFalse();

            checkpoints.configureTrust(Set.of(), true, suites);
            report = checkpoints.verify();
            assertThat(report.valid()).isFalse();
            assertThat(report.failure()).contains("elepay.integrity.trusted-checkpoint-keys");
        } finally {
            checkpoints.configureTrust(Set.of(), false, suites);
        }
    }

    @Test
    void theSchemaRequiresTheRightSignatureColumnsPerVersion() {
        keys.register(db);
        String insert = """
                INSERT INTO audit_checkpoint (id, last_entry_id, last_entry_hash, entries, created_at, key_id, algorithm,
                    ed25519_signature, mldsa65_signature, signature_version, signature)
                VALUES (:id, 1, 'h', 1, now(), :key, 'x', :ed, :ml, :v, :sig)""";
        // v2 without a composite signature
        assertThatThrownBy(() -> db.sql(insert).param("id", UUID.randomUUID()).param("key", keys.signingKeyId())
                .param("ed", null).param("ml", null).param("v", 2).param("sig", null).update())
                .hasMessageContaining("audit_checkpoint_signature_by_version");
        // v1 without its component signatures
        assertThatThrownBy(() -> db.sql(insert).param("id", UUID.randomUUID()).param("key", keys.signingKeyId())
                .param("ed", null).param("ml", null).param("v", 1).param("sig", "elepay-sig:1:x").update())
                .hasMessageContaining("audit_checkpoint_signature_by_version");
    }
}
