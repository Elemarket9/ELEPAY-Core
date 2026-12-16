package com.elepay.rails;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.elepay.security.EnvelopeEncryption;
import com.elepay.security.KeyRotationService;
import com.elepay.security.MasterKeyRing;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Card numbers in card_token: every historic format still reads, and the job moves each to the current key. */
class CardTokenVaultKeyRingTest {
    private static final SecureRandom RNG = new SecureRandom();
    private static final String PAN = "5123456789012346";

    private static byte[] key() {
        byte[] k = new byte[32];
        RNG.nextBytes(k);
        return k;
    }

    private static String gcm(byte[] key, String plain, byte[] aad) throws Exception {
        byte[] iv = new byte[12];
        RNG.nextBytes(iv);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        if (aad != null) c.updateAAD(aad);
        byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        byte[] out = new byte[12 + ct.length];
        System.arraycopy(iv, 0, out, 0, 12);
        System.arraycopy(ct, 0, out, 12, ct.length);
        return Base64.getEncoder().encodeToString(out);
    }

    private final byte[] oldRoot = key();
    private final byte[] newRoot = key();
    private final byte[] legacyKey = key();
    private final MasterKeyRing rotated = MasterKeyRing.of("mk-2", newRoot, Map.of("mk-1", oldRoot));
    private final CardTokenVault vault = new CardTokenVault(mock(JdbcClient.class), mock(CardBinLookupService.class),
            rotated, Base64.getEncoder().encodeToString(legacyKey), null);

    private Map<String, Object> rewrite(String stored, String token) {
        return vault.reEncryptionTarget().rewriter().rewrite(
                new KeyRotationService.Row(UUID.randomUUID(), stored, Map.of("token", token)));
    }

    private void assertMovedToCurrentKey(Map<String, Object> updates, String token) {
        String enc = (String) updates.get("encrypted_pan");
        assertThat(enc).startsWith("ENC:v2:mk-2:card-token:A256GCM:");
        assertThat(rotated.decrypt(MasterKeyRing.Purpose.CARD_TOKEN, enc, "card_token:" + token)).isEqualTo(PAN);
        assertThat(updates.get("fingerprint")).isEqualTo(vault.fingerprint(PAN));
        assertThat(updates.get("fingerprint_version")).isEqualTo(3);
    }

    @Test
    void everyHistoricFormatIsReadAndMovedToTheCurrentKey() throws Exception {
        String token = "tok_card_" + UUID.randomUUID().toString().replace("-", "");
        // v3: root key used directly, token-bound AAD (written under what is now the previous key).
        assertMovedToCurrentKey(rewrite("v3:" + gcm(oldRoot, PAN,
                ("elepay:card_token:pan:v3:" + token).getBytes(StandardCharsets.UTF_8)), token), token);
        // v2: root key used directly, constant AAD.
        assertMovedToCurrentKey(rewrite("v2:" + gcm(oldRoot, PAN,
                "elepay:card_token:pan:v2".getBytes(StandardCharsets.UTF_8)), token), token);
        // Unprefixed rows from the earliest releases, under the externally supplied legacy key.
        assertMovedToCurrentKey(rewrite(gcm(legacyKey, PAN, null), token), token);
        // ENC:v1 envelopes written by the cards module (KEK = root key).
        String v1 = EnvelopeEncryption.encrypt(PAN, "card:x:pan", "elepay-kms-card-vault", 1,
                new SecretKeySpec(oldRoot, "AES")).serialize();
        assertMovedToCurrentKey(rewrite(v1, token), token);
        // ENC:v2 under the previous ring key.
        MasterKeyRing before = MasterKeyRing.of("mk-1", oldRoot);
        assertMovedToCurrentKey(rewrite(before.encrypt(MasterKeyRing.Purpose.CARD_TOKEN, PAN, "card_token:" + token),
                token), token);
    }

    @Test
    void aCiphertextMovedToAnotherTokenOrUnderAnUnknownKeyIsNotRead() throws Exception {
        String token = "tok_card_a";
        String enc = rotated.encrypt(MasterKeyRing.Purpose.CARD_TOKEN, PAN, "card_token:" + token);
        assertThatThrownBy(() -> rewrite(enc, "tok_card_b")).isInstanceOf(IllegalStateException.class);
        String foreign = MasterKeyRing.of("mk-9", key()).encrypt(MasterKeyRing.Purpose.CARD_TOKEN, PAN, "card_token:" + token);
        assertThatThrownBy(() -> rewrite(foreign, token)).hasMessageContaining("mk-9");
        assertThatThrownBy(() -> rewrite("v2:" + gcm(key(), PAN, null), token)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void fingerprintsMatchAcrossARotation() {
        CardTokenVault before = new CardTokenVault(mock(JdbcClient.class), mock(CardBinLookupService.class),
                MasterKeyRing.of("mk-1", oldRoot), null, null);
        assertThat(vault.fingerprint(PAN)).isNotEqualTo(before.fingerprint(PAN));
        // Lookups during a rotation also try the fingerprint under the previous key and the pre-ring derivation.
        assertThat(vault.fingerprintCandidates(PAN)).contains(vault.fingerprint(PAN), before.fingerprint(PAN)).hasSize(4);
    }

    @Test
    void theLegacyKeyMustBeExactly32BytesWithNoPadding() {
        assertThatThrownBy(() -> new CardTokenVault(mock(JdbcClient.class), mock(CardBinLookupService.class),
                rotated, "test-fixture-card-migration-key-32bytes-only", null))
                .hasMessageContaining("elepay.vault.legacy-master-key");
        assertThatThrownBy(() -> new CardTokenVault(mock(JdbcClient.class), mock(CardBinLookupService.class),
                rotated, Base64.getEncoder().encodeToString(new byte[20]), null))
                .hasMessageContaining("exactly 32");
        assertThatThrownBy(() -> new CardTokenVault(mock(JdbcClient.class), mock(CardBinLookupService.class),
                "0123456789abcdef0123456789abcdef"))
                .hasMessageContaining("32 random bytes");
    }
}
