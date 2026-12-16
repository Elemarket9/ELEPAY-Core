package com.elepay.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.common.ApiException;
import java.util.Map;
import java.util.UUID;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

/** API-key signing secrets, webhook secrets, IPEKs and tap-tag keys under the master key ring. */
class KmsSecretProviderKeyRingTest {
    private final byte[] oldRoot = MasterKeyRingTest.randomKey();
    private final byte[] newRoot = MasterKeyRingTest.randomKey();

    private KmsSecretProvider provider(MasterKeyRing ring) {
        return new KmsSecretProvider(new KmsSecretProvider.EnvVarKeyManagementBackend(ring));
    }

    @Test
    void newSecretsAreWrittenUnderTheCurrentKeyAndOldOnesStillUnwrap() {
        KmsSecretProvider before = provider(MasterKeyRing.of("mk-1", oldRoot));
        String underOld = before.wrapSecret("whsec_old", "webhook_endpoint:1");
        // Pre-ring ENC:v1 envelope whose KEK was the root key itself.
        String preRing = EnvelopeEncryption.encrypt("sk_live_1", "api_credential:9", KmsSecretProvider.LEGACY_KEK_ID, 1,
                new SecretKeySpec(oldRoot, "AES")).serialize();

        KmsSecretProvider after = provider(MasterKeyRing.of("mk-2", newRoot, Map.of("mk-1", oldRoot)));
        String fresh = after.wrapSecret("whsec_new", "webhook_endpoint:2");
        assertThat(fresh).startsWith("ENC:v2:mk-2:kek-secrets:A256GCM:");
        assertThat(after.unwrapSecret(fresh, "webhook_endpoint:2")).isEqualTo("whsec_new");
        assertThat(after.unwrapSecret(underOld, "webhook_endpoint:1")).isEqualTo("whsec_old");
        assertThat(after.unwrapSecret(preRing, "api_credential:9")).isEqualTo("sk_live_1");
        assertThat(after.unwrapSecretStrict(preRing, "api_credential:9")).isEqualTo("sk_live_1");
        // Already-encrypted values are never double-wrapped.
        assertThat(after.wrapSecret(underOld, "webhook_endpoint:1")).isEqualTo(underOld);
        assertThatThrownBy(() -> after.unwrapSecret(fresh, "webhook_endpoint:3"))
                .isInstanceOf(ApiException.class).hasMessageContaining("AAD mismatch");
    }

    @Test
    void reEncryptionTargetsRewrapEveryOldValueAndCheckItsContext() {
        KmsSecretProvider before = provider(MasterKeyRing.of("mk-1", oldRoot));
        KmsSecretProvider after = provider(MasterKeyRing.of("mk-2", newRoot, Map.of("mk-1", oldRoot)));
        UUID id = UUID.randomUUID();
        var targets = after.reEncryptionTargets();
        assertThat(targets).extracting(KeyRotationService.ReEncryptionTarget::table)
                .containsExactly("api_credential", "webhook_endpoint", "pos_terminal_dukpt_key", "pos_tap_point");

        var webhook = targets.get(1);
        String old = before.wrapSecret("whsec_x", "webhook_endpoint:" + id);
        Map<String, Object> updates = webhook.rewriter().rewrite(new KeyRotationService.Row(id, old, Map.of()));
        String rewrapped = (String) updates.get("secret");
        assertThat(after.isCurrent(rewrapped)).isTrue();
        assertThat(after.unwrapSecret(rewrapped, "webhook_endpoint:" + id)).isEqualTo("whsec_x");

        var ipek = targets.get(2);
        String wrappedIpek = EnvelopeEncryption.encrypt("00112233", "dukpt:ipek:T-1", KmsSecretProvider.LEGACY_KEK_ID, 1,
                new SecretKeySpec(oldRoot, "AES")).serialize();
        String newIpek = (String) ipek.rewriter().rewrite(
                new KeyRotationService.Row(id, wrappedIpek, Map.of("terminal_id", "T-1"))).get("encrypted_ipek");
        assertThat(after.unwrapSecret(newIpek, "dukpt:ipek:T-1")).isEqualTo("00112233");
        // A row whose context does not match its ciphertext is refused, never rewritten under the wrong context.
        assertThatThrownBy(() -> ipek.rewriter().rewrite(
                new KeyRotationService.Row(id, wrappedIpek, Map.of("terminal_id", "T-2"))))
                .isInstanceOf(ApiException.class);
        // Plain text is left to its owning module.
        assertThat(webhook.onlyWhere()).isEqualTo("secret LIKE 'ENC:%'");
    }

    @Test
    void theBackendNeverHandsOutTheRootKey() {
        MasterKeyRing ring = MasterKeyRing.of("mk-1", oldRoot);
        SecretKey kek = new KmsSecretProvider.EnvVarKeyManagementBackend(ring).loadKek();
        assertThat(kek.getEncoded()).hasSize(32).isNotEqualTo(oldRoot);
        // A backend written before the ring (loadKek only) becomes a one-key ring around that key.
        KmsSecretProvider legacy = new KmsSecretProvider(new KmsSecretProvider.KeyManagementBackend() {
            @Override public SecretKey loadKek() { return new SecretKeySpec(oldRoot, "AES"); }
            @Override public String description() { return "test"; }
        });
        assertThat(legacy.ring().currentKeyId()).isEqualTo(KmsSecretProvider.LEGACY_KEK_ID);
        assertThat(legacy.wrapSecret("s", "c")).startsWith("ENC:v2:kms-master-kek:kek-secrets:");
    }

    @Test
    void theConfiguredBackendFailsClosedOnBadKeys() {
        assertThatThrownBy(() -> new KmsSecretProvider.EnvVarKeyManagementBackend("", false))
                .hasMessageContaining("required");
        assertThatThrownBy(() -> new KmsSecretProvider.EnvVarKeyManagementBackend("c2hvcnQ=", true))
                .hasMessageContaining("exactly 32");
        assertThat(new KmsSecretProvider.EnvVarKeyManagementBackend("", true).loadRing().ephemeral()).isTrue();
    }
}
