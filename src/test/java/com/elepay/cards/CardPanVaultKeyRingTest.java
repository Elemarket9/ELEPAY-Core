package com.elepay.cards;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

class CardPanVaultKeyRingTest {
    private static final SecureRandom RNG = new SecureRandom();

    private static byte[] key() {
        byte[] k = new byte[32];
        RNG.nextBytes(k);
        return k;
    }

    /** The pre-ring v1:env: format: per-record DEK wrapped directly by the root key. */
    private static String legacyEnvelope(byte[] kek, UUID cardId, String pan) throws Exception {
        byte[] dek = key();
        byte[] ivPan = new byte[12];
        RNG.nextBytes(ivPan);
        Cipher p = Cipher.getInstance("AES/GCM/NoPadding");
        p.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(dek, "AES"), new GCMParameterSpec(128, ivPan));
        p.updateAAD(("elepay:card:pan:v1:" + cardId).getBytes(StandardCharsets.UTF_8));
        byte[] panCt = p.doFinal(pan.getBytes(StandardCharsets.UTF_8));
        byte[] ivDek = new byte[12];
        RNG.nextBytes(ivDek);
        Cipher d = Cipher.getInstance("AES/GCM/NoPadding");
        d.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(kek, "AES"), new GCMParameterSpec(128, ivDek));
        d.updateAAD(("elepay:card:dek:v1:" + cardId).getBytes(StandardCharsets.UTF_8));
        byte[] wrapped = d.doFinal(dek);
        byte[] out = new byte[12 + 2 + wrapped.length + 12 + panCt.length];
        int o = 0;
        System.arraycopy(ivDek, 0, out, o, 12);
        o += 12;
        out[o++] = (byte) (wrapped.length >> 8);
        out[o++] = (byte) wrapped.length;
        System.arraycopy(wrapped, 0, out, o, wrapped.length);
        o += wrapped.length;
        System.arraycopy(ivPan, 0, out, o, 12);
        o += 12;
        System.arraycopy(panCt, 0, out, o, panCt.length);
        return "v1:env:" + Base64.getEncoder().encodeToString(out);
    }

    @Test
    void preRingEnvelopesAndPreviousKeysStillDecryptAfterRotation() throws Exception {
        byte[] oldRoot = key();
        UUID cardId = UUID.randomUUID();
        String legacy = legacyEnvelope(oldRoot, cardId, "4022340123456789");
        String underOld = new CardPanVault(MasterKeyRing.of("mk-1", oldRoot)).encryptPan(cardId, "4022340123456789");

        CardPanVault rotated = new CardPanVault(MasterKeyRing.of("mk-2", key(), Map.of("mk-1", oldRoot)));
        assertThat(rotated.decryptPan(cardId, legacy)).isEqualTo("4022340123456789");
        assertThat(rotated.decryptPan(cardId, underOld)).isEqualTo("4022340123456789");
        assertThat(rotated.isCurrent(underOld)).isFalse();
        String fresh = rotated.encryptPan(cardId, "4022340123456789");
        assertThat(fresh).startsWith("ENC:v2:mk-2:card-pan:A256GCM:");
        assertThat(rotated.isCurrent(fresh)).isTrue();
        assertThatThrownBy(() -> rotated.decryptPan(UUID.randomUUID(), fresh)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> rotated.decryptPan(UUID.randomUUID(), legacy)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void cardTokenCiphertextIsNotACardPanCiphertext() {
        MasterKeyRing ring = MasterKeyRing.of("mk-1", key());
        UUID cardId = UUID.randomUUID();
        String asToken = ring.encrypt(MasterKeyRing.Purpose.CARD_TOKEN, "4022340123456789", "card:" + cardId);
        assertThatThrownBy(() -> new CardPanVault(ring).decryptPan(cardId, asToken))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void cvv2IssuedUnderAPreviousKeyStillVerifies() {
        byte[] oldRoot = key();
        CardPanVault before = new CardPanVault(MasterKeyRing.of("mk-1", oldRoot));
        String cvv = before.computeCvv2("4022340123456789", 12, 2030);
        CardPanVault rotated = new CardPanVault(MasterKeyRing.of("mk-2", key(), Map.of("mk-1", oldRoot)));
        assertThat(rotated.verifyCvv2("4022340123456789", 12, 2030, cvv)).isTrue();
        assertThat(rotated.verifyCvv2("4022340123456789", 12, 2030, rotated.computeCvv2("4022340123456789", 12, 2030)))
                .isTrue();
        CardPanVault dropped = new CardPanVault(MasterKeyRing.of("mk-2", key()));
        String other = dropped.computeCvv2("4022340123456789", 12, 2030);
        assertThat(dropped.verifyCvv2("4022340123456789", 12, 2030, other)).isTrue();
    }
}
