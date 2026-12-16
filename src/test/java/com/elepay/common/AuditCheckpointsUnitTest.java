package com.elepay.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.UUID;
import org.bouncycastle.jcajce.spec.MLDSAParameterSpec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class AuditCheckpointsUnitTest {

    static String randomKey(int bytes) {
        byte[] k = new byte[bytes];
        new SecureRandom().nextBytes(k);
        return Base64.getEncoder().encodeToString(k);
    }

    static String pkcs8(String algorithm, java.security.spec.AlgorithmParameterSpec spec) {
        return Base64.getEncoder().encodeToString(IntegrityKeys.generate(algorithm, spec).getPrivate().getEncoded());
    }

    private final IntegrityKeys keys = new IntegrityKeys(
            randomKey(64),
            "",
            pkcs8("Ed25519", null),
            pkcs8("ML-DSA", MLDSAParameterSpec.ml_dsa_65),
            false
    );

    @Test
    void productionRejectsInvalidWriterConfigurationAtWiringTime() {
        var checkpoint = new AuditCheckpoints(null, keys, null, true);
        var prod = new org.springframework.mock.env.MockEnvironment()
                .withProperty("elepay.environment", "production");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> checkpoint.configureTrust("", prod, keys.suites()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(AuditCheckpoints.PINS_PROPERTY);
    }

    @Test
    @DisplayName("Audit checkpoint hybrid Ed25519 + ML-DSA-65 signature validates correctly and detects tampering")
    void testAuditCheckpointHybridVerification() {
        long lastEntryId = 1500L;
        String lastEntryHash = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
        long entriesCount = 1500L;
        OffsetDateTime createdAt = OffsetDateTime.ofInstant(Instant.now().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);

        byte[] canonicalMsg = AuditCheckpoints.message(lastEntryId, lastEntryHash, entriesCount, createdAt);
        var sig = keys.sign(canonicalMsg);

        AuditCheckpoints.Checkpoint checkpoint = new AuditCheckpoints.Checkpoint(
                UUID.randomUUID(),
                lastEntryId,
                lastEntryHash,
                entriesCount,
                createdAt,
                sig.keyId(),
                sig.algorithm(),
                sig.ed25519(),
                sig.mldsa65()
        );

        // 1. Valid checkpoint signature verification
        assertThat(AuditCheckpoints.verifyCheckpoint(keys.publicKeys(), checkpoint)).isTrue();

        var retiredHybrid = new com.elepay.security.pqc.CryptoSuites("MLDSA65", null, null,
                "HYBRID_MLDSA65_ED25519");
        assertThat(AuditCheckpoints.verifyCheckpoint(retiredHybrid, keys.publicKeys(), checkpoint)).isFalse();

        // 2. Tampered last entry hash
        AuditCheckpoints.Checkpoint tamperedHash = new AuditCheckpoints.Checkpoint(
                checkpoint.id(),
                checkpoint.lastEntryId(),
                "f" + lastEntryHash.substring(1),
                checkpoint.entries(),
                checkpoint.createdAt(),
                checkpoint.keyId(),
                checkpoint.algorithm(),
                checkpoint.ed25519Signature(),
                checkpoint.mldsa65Signature()
        );
        assertThat(AuditCheckpoints.verifyCheckpoint(keys.publicKeys(), tamperedHash)).isFalse();

        // 3. Tampered entry count
        AuditCheckpoints.Checkpoint tamperedCount = new AuditCheckpoints.Checkpoint(
                checkpoint.id(),
                checkpoint.lastEntryId(),
                checkpoint.lastEntryHash(),
                checkpoint.entries() + 1,
                checkpoint.createdAt(),
                checkpoint.keyId(),
                checkpoint.algorithm(),
                checkpoint.ed25519Signature(),
                checkpoint.mldsa65Signature()
        );
        assertThat(AuditCheckpoints.verifyCheckpoint(keys.publicKeys(), tamperedCount)).isFalse();

        // 4. Tampered classical Ed25519 signature
        AuditCheckpoints.Checkpoint tamperedEd25519 = new AuditCheckpoints.Checkpoint(
                checkpoint.id(),
                checkpoint.lastEntryId(),
                checkpoint.lastEntryHash(),
                checkpoint.entries(),
                checkpoint.createdAt(),
                checkpoint.keyId(),
                checkpoint.algorithm(),
                checkpoint.ed25519Signature().substring(0, 10) + "AAAA" + checkpoint.ed25519Signature().substring(14),
                checkpoint.mldsa65Signature()
        );
        assertThat(AuditCheckpoints.verifyCheckpoint(keys.publicKeys(), tamperedEd25519)).isFalse();

        // 5. Tampered post-quantum ML-DSA-65 signature
        AuditCheckpoints.Checkpoint tamperedMldsa = new AuditCheckpoints.Checkpoint(
                checkpoint.id(),
                checkpoint.lastEntryId(),
                checkpoint.lastEntryHash(),
                checkpoint.entries(),
                checkpoint.createdAt(),
                checkpoint.keyId(),
                checkpoint.algorithm(),
                checkpoint.ed25519Signature(),
                checkpoint.mldsa65Signature().substring(0, 10) + "BBBB" + checkpoint.mldsa65Signature().substring(14)
        );
        assertThat(AuditCheckpoints.verifyCheckpoint(keys.publicKeys(), tamperedMldsa)).isFalse();
    }

    private AuditCheckpoints.Checkpoint v2Checkpoint(IntegrityKeys signer, long lastEntryId, String hash, long entries,
                                                     OffsetDateTime at) {
        String sig = signer.signComposite(AuditCheckpoints.CHECKPOINT_CONTEXT,
                AuditCheckpoints.messageV2(lastEntryId, hash, entries, at));
        return new AuditCheckpoints.Checkpoint(UUID.randomUUID(), lastEntryId, hash, entries, at, signer.signingKeyId(),
                "HYBRID_MLDSA65_ED25519", null, null, AuditCheckpoints.SIGNATURE_V2, sig);
    }

    @Test
    @DisplayName("v2 checkpoints carry one composite signature that binds every field and the checkpoint context")
    void v2CompositeCheckpointVerification() {
        OffsetDateTime at = OffsetDateTime.ofInstant(Instant.now().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        String hash = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
        var cp = v2Checkpoint(keys, 1500L, hash, 1500L, at);
        assertThat(AuditCheckpoints.verifyCheckpoint(keys.publicKeys(), cp)).isTrue();

        assertThat(AuditCheckpoints.verifyCheckpoint(keys.publicKeys(), new AuditCheckpoints.Checkpoint(cp.id(), 1501L,
                hash, 1500L, at, cp.keyId(), cp.algorithm(), null, null, 2, cp.signature()))).isFalse();
        assertThat(AuditCheckpoints.verifyCheckpoint(keys.publicKeys(), new AuditCheckpoints.Checkpoint(cp.id(), 1500L,
                hash, 1499L, at, cp.keyId(), cp.algorithm(), null, null, 2, cp.signature()))).isFalse();
        assertThat(AuditCheckpoints.verifyCheckpoint(keys.publicKeys(), new AuditCheckpoints.Checkpoint(cp.id(), 1500L,
                hash, 1500L, at.plusNanos(1000), cp.keyId(), cp.algorithm(), null, null, 2, cp.signature()))).isFalse();
        // A v2 signature presented as v1, or a v1 message signed in the composite format, does not verify.
        assertThat(AuditCheckpoints.verifyCheckpoint(keys.publicKeys(), new AuditCheckpoints.Checkpoint(cp.id(), 1500L,
                hash, 1500L, at, cp.keyId(), cp.algorithm(), null, null, 1, cp.signature()))).isFalse();
        String overV1Message = keys.signComposite(AuditCheckpoints.CHECKPOINT_CONTEXT,
                AuditCheckpoints.message(1500L, hash, 1500L, at));
        assertThat(AuditCheckpoints.verifyCheckpoint(keys.publicKeys(), new AuditCheckpoints.Checkpoint(cp.id(), 1500L,
                hash, 1500L, at, cp.keyId(), cp.algorithm(), null, null, 2, overV1Message))).isFalse();
        // The database's algorithm field must agree with the signature envelope.
        assertThat(AuditCheckpoints.verifyCheckpoint(keys.publicKeys(), new AuditCheckpoints.Checkpoint(cp.id(), 1500L,
                hash, 1500L, at, cp.keyId(), "ED25519", null, null, 2, cp.signature()))).isFalse();
        // Signed by another key: fails against ours.
        var other = new IntegrityKeys(randomKey(64), "", pkcs8("Ed25519", null),
                pkcs8("ML-DSA", MLDSAParameterSpec.ml_dsa_65), false);
        assertThat(AuditCheckpoints.verifyCheckpoint(keys.publicKeys(), v2Checkpoint(other, 1500L, hash, 1500L, at)))
                .isFalse();
        // A denied suite no longer verifies.
        var retired = new com.elepay.security.pqc.CryptoSuites("MLDSA65", null, null, "HYBRID_MLDSA65_ED25519");
        assertThat(AuditCheckpoints.verifyCheckpoint(retired, keys.publicKeys(), cp)).isFalse();
    }

    @Test
    void productionCheckpointWriterRejectsAnUnpinnedSignerBeforeDatabaseAccess() {
        var checkpoints = new AuditCheckpoints(null, keys, null, false);
        for (var pins : java.util.List.of(java.util.Set.<String>of(), java.util.Set.of("0123456789abcdef"))) {
            checkpoints.configureTrust(pins, true, null);
            org.assertj.core.api.Assertions.assertThatThrownBy(checkpoints::create)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(AuditCheckpoints.PINS_PROPERTY);
        }
    }

    @Test
    void productionCheckpointWriterRejectsClassicalOnlySigningEvenWithAPinnedKey() {
        var classical = new com.elepay.security.pqc.CryptoSuites("ED25519", null, null, "");
        var signer = new IntegrityKeys(randomKey(64), "", pkcs8("Ed25519", null),
                pkcs8("ML-DSA", MLDSAParameterSpec.ml_dsa_65), false, classical);
        var checkpoints = new AuditCheckpoints(null, signer, null, false);
        checkpoints.configureTrust(java.util.Set.of(IntegrityKeys.fingerprint(signer.publicKeys())), true, classical);
        org.assertj.core.api.Assertions.assertThatThrownBy(checkpoints::create)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("requires the hybrid signature suite");
    }

    @Test
    @DisplayName("Checkpoint keys are trusted only when pinned; in production an empty pin set trusts nothing (M4)")
    void checkpointKeyPinning() {
        var cps = new AuditCheckpoints(null, keys, null, null, false);
        var pub = keys.publicKeys();
        String fingerprint = IntegrityKeys.fingerprint(pub);

        cps.configureTrust(java.util.Set.of(), false, null);
        assertThat(cps.trusted(pub)).as("development, nothing pinned").isTrue();
        cps.configureTrust(java.util.Set.of(), true, null);
        assertThat(cps.trusted(pub)).as("production, nothing pinned").isFalse();
        cps.configureTrust(AuditCheckpoints.parsePins(fingerprint.toUpperCase()), true, null);
        assertThat(cps.trusted(pub)).as("pinned by fingerprint").isTrue();
        cps.configureTrust(AuditCheckpoints.parsePins(" " + keys.signingKeyId() + " ,"), true, null);
        assertThat(cps.trusted(pub)).as("pinned by key id").isTrue();
        cps.configureTrust(AuditCheckpoints.parsePins("0000000000000000"), false, null);
        assertThat(cps.trusted(pub)).as("another key pinned").isFalse();

        // An insider inserts their own keys under the pinned key id: the material no longer hashes to the id.
        var insider = new IntegrityKeys(randomKey(64), "", pkcs8("Ed25519", null),
                pkcs8("ML-DSA", MLDSAParameterSpec.ml_dsa_65), false).publicKeys();
        var forged = new IntegrityKeys.PublicKeys(pub.keyId(), pub.algorithm(), insider.ed25519(), insider.mldsa65());
        cps.configureTrust(AuditCheckpoints.parsePins(keys.signingKeyId()), true, null);
        assertThat(cps.trusted(forged)).isFalse();
        cps.configureTrust(java.util.Set.of(), false, null);
        assertThat(cps.trusted(forged)).as("even unpinned, a row whose id does not match its keys").isFalse();
        assertThat(cps.trusted(null)).isFalse();

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> AuditCheckpoints.parsePins("abc"))
                .isInstanceOf(IllegalStateException.class);
    }
}
