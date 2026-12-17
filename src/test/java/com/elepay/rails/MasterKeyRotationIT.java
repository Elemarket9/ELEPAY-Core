package com.elepay.rails;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.PostgresTestBase;
import com.elepay.security.KeyRotationMonitor;
import com.elepay.security.KeyRotationService;
import com.elepay.security.MasterKeyRing;
import java.security.SecureRandom;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Rotating the master key against a real database: data under the old key keeps working, the re-encryption job moves
 * every row to the new key in resumable batches, and running it again changes nothing.
 */
class MasterKeyRotationIT extends PostgresTestBase {
    @Autowired JdbcClient db;
    @Autowired PlatformTransactionManager tm;
    @Autowired CardBinLookupService binLookup;
    @Autowired MasterKeyRing contextRing;
    @Autowired KeyRotationMonitor monitor;

    private static final SecureRandom RNG = new SecureRandom();

    private static byte[] key() {
        byte[] k = new byte[32];
        RNG.nextBytes(k);
        return k;
    }

    /** The vault's own target, restricted to this test's rows so other tests' data is never touched. */
    private static KeyRotationService.ReEncryptionTarget only(KeyRotationService.ReEncryptionTarget t, String owner) {
        return new KeyRotationService.ReEncryptionTarget(t.name(), t.table(), t.valueColumn(), t.contextColumns(),
                "owner_subject = '" + owner + "'", t.alsoPendingWhen(), t.rewriter());
    }

    @Test
    void rotationKeepsOldDataReadableAndTheJobMovesEveryRowToTheNewKey() {
        byte[] oldRoot = key();
        byte[] newRoot = key();
        MasterKeyRing before = MasterKeyRing.of("rot-old", oldRoot);
        MasterKeyRing after = MasterKeyRing.of("rot-new", newRoot, Map.of("rot-old", oldRoot));
        CardTokenVault oldVault = new CardTokenVault(db, binLookup, before, null, tm);
        CardTokenVault newVault = new CardTokenVault(db, binLookup, after, null, tm);
        String owner = "rotation-it-" + UUID.randomUUID();
        String[] pans = {"4111111111111111", "5123456789012346", "4012888888881881", "5555555555554444", "4222222222222"};
        List<String> tokens = new java.util.ArrayList<>();
        for (String pan : pans) {
            tokens.add(oldVault.tokenize(new CardTokenVault.CardInput(pan, 12, 2030, "Ama", null, null, owner)).token());
        }
        TransactionTemplate tx = new TransactionTemplate(tm);
        var target = only(newVault.reEncryptionTarget(), owner);

        // Before the job: every row is under the old key, and the rotated vault still reads all of them.
        assertThat(KeyRotationService.countByKey(db, target)).isEqualTo(Map.of("rot-old", 5L));
        for (int i = 0; i < pans.length; i++) assertThat(newVault.decryptPanForRail(tokens.get(i))).isEqualTo(pans[i]);
        // De-duplication still finds the card under its old fingerprint.
        assertThat(newVault.tokenize(new CardTokenVault.CardInput(pans[0], 12, 2030, "Ama", null, null, owner)).token())
                .isEqualTo(tokens.get(0));

        // Resumable: one batch of two, then stop; the next run picks up where this one stopped.
        var first = KeyRotationService.reEncrypt(db, tx, target, after.currentPrefix(), 2, 1);
        assertThat(first.rewritten()).isEqualTo(2);
        assertThat(first.remaining()).isEqualTo(3);
        assertThat(KeyRotationService.countByKey(db, target)).isEqualTo(Map.of("rot-new", 2L, "rot-old", 3L));
        var rest = KeyRotationService.reEncrypt(db, tx, target, after.currentPrefix(), 2, 10);
        assertThat(rest.rewritten()).isEqualTo(3);
        assertThat(rest.remaining()).isZero();
        assertThat(KeyRotationService.countByKey(db, target)).isEqualTo(Map.of("rot-new", 5L));

        // Idempotent: nothing is pending, nothing is rewritten.
        var again = KeyRotationService.reEncrypt(db, tx, target, after.currentPrefix(), 2, 10);
        assertThat(again.rewritten()).isZero();
        assertThat(again.failed()).isZero();

        // Everything reads with the new key alone; the old key can now leave the ring.
        CardTokenVault newOnly = new CardTokenVault(db, binLookup, MasterKeyRing.of("rot-new", newRoot), null, tm);
        for (int i = 0; i < pans.length; i++) assertThat(newOnly.decryptPanForRail(tokens.get(i))).isEqualTo(pans[i]);
        List<Integer> versions = db.sql("SELECT fingerprint_version FROM card_token WHERE owner_subject = :o")
                .param("o", owner).query(Integer.class).list();
        assertThat(versions).hasSize(5).containsOnly(3);
        // ...and the old vault, which never had the new key, can no longer read them.
        assertThatThrownBy(() -> oldVault.decryptPanForRail(tokens.get(0))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void theFirstStartAfterTheRingKeepsThePreRingRotationClock() {
        String legacy = com.elepay.security.KmsSecretProvider.LEGACY_KEK_ID;
        String upgraded = "upgrade-" + UUID.randomUUID().toString().substring(0, 8);
        var activated = java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC).minusDays(80)
                .truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        var due = activated.plusDays(90);
        db.sql("DELETE FROM key_rotation_metadata WHERE key_id = :k").param("k", legacy).update();
        // As a deployment from before the ring left it: one ACTIVE row for the single root key, no check value.
        db.sql("""
                INSERT INTO key_rotation_metadata (key_id, key_version, status, activated_at, rotation_due_at)
                VALUES (:k, 1, 'ACTIVE', :a, :d)""").param("k", legacy).param("a", activated).param("d", due).update();
        try {
            byte[] root = key();
            var rotation = new KeyRotationService(db);
            rotation.registerRing(MasterKeyRing.of(upgraded, root), false);

            var check = rotation.rotateDue();
            assertThat(check.activeKeyId()).isEqualTo(upgraded);
            assertThat(check.activatedAt()).isEqualTo(activated.toInstant());
            assertThat(check.rotationDueAt()).isEqualTo(due.toInstant());
            assertThat(db.sql("SELECT status FROM key_rotation_metadata WHERE key_id = :k AND key_version = 1")
                    .param("k", legacy).query(String.class).single()).isEqualTo("RETIRED");

            // Later starts keep the same clock.
            var restarted = new KeyRotationService(db);
            restarted.registerRing(MasterKeyRing.of(upgraded, root), false);
            assertThat(restarted.rotateDue().rotationDueAt()).isEqualTo(due.toInstant());
        } finally {
            db.sql("DELETE FROM key_rotation_metadata WHERE key_id IN (:k, :u)")
                    .param("k", legacy).param("u", upgraded).update();
        }
    }

    @Test
    void rowsUnreadableUnderEveryKeyAreSkippedAndReported() {
        MasterKeyRing ring = MasterKeyRing.of("rot-x", key());
        CardTokenVault vault = new CardTokenVault(db, binLookup, ring, null, tm);
        String owner = "rotation-it-" + UUID.randomUUID();
        String good = vault.tokenize(new CardTokenVault.CardInput("4111111111111111", 12, 2030, "Kofi", null, null, owner))
                .token();
        // A row under a key nobody configured.
        String foreign = MasterKeyRing.of("rot-lost", key()).encrypt(MasterKeyRing.Purpose.CARD_TOKEN, "5123456789012346",
                "card_token:tok_card_lost");
        db.sql("""
                INSERT INTO card_token (id, token, masked_pan, fingerprint, scheme, card_type, issuer_bank, expiry_month,
                    expiry_year, cardholder_name, encrypted_pan, status, owner_subject, fingerprint_version)
                VALUES (:id, :t, '512345******2346', 'x', 'mastercard', 'debit', 'Bank', 12, 2030, 'Kofi', :enc,
                    'active', :o, 3)""")
                .param("id", UUID.randomUUID()).param("t", "tok_card_lost" + UUID.randomUUID().toString().substring(0, 8))
                .param("enc", foreign).param("o", owner).update();
        var target = only(vault.reEncryptionTarget(), owner);
        var run = KeyRotationService.reEncrypt(db, new TransactionTemplate(tm), target, ring.currentPrefix(), 10, 10);
        assertThat(run.rewritten()).isZero();
        assertThat(run.failed()).isEqualTo(1);
        assertThat(run.remaining()).isEqualTo(1);
        assertThat(KeyRotationService.countByKey(db, target)).isEqualTo(Map.of("rot-lost", 1L, "rot-x", 1L));
        assertThat(vault.decryptPanForRail(good)).isEqualTo("4111111111111111");
    }

    @Test
    void aKeyIdCannotSilentlyChangeItsMaterialInProduction() {
        String id = "kcv-it-" + UUID.randomUUID().toString().substring(0, 8);
        KeyRotationService first = new KeyRotationService(db);
        first.registerRing(MasterKeyRing.of(id, key()), true);
        assertThat(db.sql("SELECT check_value FROM key_rotation_metadata WHERE key_id = :k").param("k", id)
                .query(String.class).single()).hasSize(32);
        MasterKeyRing changed = MasterKeyRing.of(id, key());
        assertThatThrownBy(() -> new KeyRotationService(db).registerRing(changed, true))
                .hasMessageContaining("different key material");
        // Outside production it is reported, and the record follows the configuration.
        new KeyRotationService(db).registerRing(changed, false);
        assertThat(db.sql("SELECT check_value FROM key_rotation_metadata WHERE key_id = :k").param("k", id)
                .query(String.class).single()).isEqualTo(changed.checkValue(id));
    }

    @Test
    void opsCanSeeRowsPerKeyForEveryTarget() {
        Map<String, Map<String, Long>> byKey = monitor.rowsByKey();
        assertThat(byKey).containsKeys("card-token", "api-credential-signing-secret", "webhook-endpoint-secret",
                "pos-dukpt-ipek", "pos-tap-point-key");
        assertThat(monitor.remaining()).doesNotContainValue(-1L);
        assertThat(contextRing.currentKeyId()).isEqualTo(MasterKeyRing.DEFAULT_KEY_ID);
    }
}
