package com.elepay.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.common.SecretCodeHasher.Match;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SecretCodeHasherTest {
    static IntegrityKeys keys(String macKey, String previous) {
        return new IntegrityKeys(macKey, previous, "", "", true);
    }

    final String macKey = IntegrityKeysTest.randomKey(64);
    final SecretCodeHasher hasher = new SecretCodeHasher(keys(macKey, ""));
    final String challenge = UUID.randomUUID().toString();

    @Test
    void sameInputsGiveTheSameVersionedKeyedHash() {
        String h = hasher.hash("auth-email-code", challenge, "123456");
        assertThat(h).isEqualTo(hasher.hash("auth-email-code", challenge, "123456"));
        assertThat(h).startsWith("h2:" + keys(macKey, "").macKeyId() + ":");
        // A plain SHA-256 of the code (or of the old constant-salt form) never appears.
        assertThat(h).doesNotContain(Idempotency.sha256("123456"));
        // A second instance on the same key (another node, a restart) computes the same value.
        assertThat(new SecretCodeHasher(keys(macKey, "")).hash("auth-email-code", challenge, "123456")).isEqualTo(h);
        assertThat(hasher.check(h, "auth-email-code", challenge, "123456", null)).isEqualTo(Match.CURRENT);
        assertThat(hasher.check(h, "auth-email-code", challenge, "123457", null)).isEqualTo(Match.NONE);
    }

    @Test
    void theServerPepperIsWhatMakesTheHash() {
        String h = hasher.hash("auth-sms-code", challenge, "000001");
        SecretCodeHasher otherServer = new SecretCodeHasher(keys(IntegrityKeysTest.randomKey(64), ""));
        assertThat(otherServer.hash("auth-sms-code", challenge, "000001")).isNotEqualTo(h);
        assertThat(otherServer.matches(h, "auth-sms-code", challenge, "000001", null)).isFalse();
    }

    @Test
    void purposesAndBindingsAreSeparated() {
        String h = hasher.hash("auth-email-code", challenge, "123456");
        assertThat(hasher.hash("auth-sms-code", challenge, "123456")).isNotEqualTo(h);
        assertThat(hasher.matches(h, "auth-sms-code", challenge, "123456", null)).isFalse();
        assertThat(hasher.matches(h, "auth-email-code", UUID.randomUUID().toString(), "123456", null)).isFalse();
        // Length-prefixed binding: moving characters between the binding and the code changes the hash.
        assertThat(hasher.hash("gift-card-pin", "card|1", "234")).isNotEqualTo(hasher.hash("gift-card-pin", "card", "1|234"));
        assertThat(hasher.hash("gift-card-pin", "", "1234")).isEqualTo(hasher.hash("gift-card-pin", null, "1234"));
        assertThatThrownBy(() -> hasher.hash("Bad Purpose", challenge, "1"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hasher.hash("pin:v2|x", challenge, "1"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void comparisonRejectsNearMissesTruncationAndMissingValuesWithoutThrowing() {
        String h = hasher.hash("pos-pairing-code", challenge, "424242");
        char last = h.charAt(h.length() - 1);
        String nearMiss = h.substring(0, h.length() - 1) + (last == 'A' ? 'B' : 'A');
        assertThat(hasher.check(nearMiss, "pos-pairing-code", challenge, "424242", null)).isEqualTo(Match.NONE);
        assertThat(hasher.check(h.substring(0, h.length() - 4), "pos-pairing-code", challenge, "424242", null))
                .isEqualTo(Match.NONE);
        assertThat(hasher.check(h + "A", "pos-pairing-code", challenge, "424242", null)).isEqualTo(Match.NONE);
        assertThat(hasher.check(null, "pos-pairing-code", challenge, "424242", null)).isEqualTo(Match.NONE);
        assertThat(hasher.check(h, "pos-pairing-code", challenge, null, null)).isEqualTo(Match.NONE);
        assertThat(hasher.check("h2:", "pos-pairing-code", challenge, "424242", null)).isEqualTo(Match.NONE);
        assertThat(hasher.check("h2:0123456789abcdef:" + h.substring(h.lastIndexOf(':') + 1),
                "pos-pairing-code", challenge, "424242", null)).isEqualTo(Match.NONE);
    }

    @Test
    void legacyHashesAreAcceptedOnlyForLegacyRowsAndAskForARehash() {
        String legacy = Idempotency.sha256("123456");
        assertThat(hasher.check(legacy, "auth-email-code", challenge, "123456", legacy)).isEqualTo(Match.STALE);
        assertThat(hasher.check(legacy, "auth-email-code", challenge, "123457", Idempotency.sha256("123457")))
                .isEqualTo(Match.NONE);
        // Without a legacy hash from the caller, an unprefixed value never matches.
        assertThat(hasher.check(legacy, "auth-email-code", challenge, "123456", null)).isEqualTo(Match.NONE);
        // A keyed row is never compared against the legacy form, even if the caller passes one.
        String keyed = hasher.hash("auth-email-code", challenge, "123456");
        assertThat(hasher.check(keyed, "auth-email-code", challenge, "999999", keyed)).isEqualTo(Match.NONE);
        assertThat(SecretCodeHasher.isKeyedFormat(keyed)).isTrue();
        assertThat(SecretCodeHasher.isKeyedFormat(legacy)).isFalse();
    }

    @Test
    void hashesUnderAPreviousMacKeyStillVerifyAfterRotationAndAreStale() {
        String newKey = IntegrityKeysTest.randomKey(64);
        String old = hasher.hash("gift-card-pin", "m:card", "4829");
        SecretCodeHasher rotated = new SecretCodeHasher(keys(newKey, macKey));
        assertThat(rotated.check(old, "gift-card-pin", "m:card", "4829", null)).isEqualTo(Match.STALE);
        assertThat(rotated.check(rotated.hash("gift-card-pin", "m:card", "4829"), "gift-card-pin", "m:card", "4829", null))
                .isEqualTo(Match.CURRENT);
        assertThat(rotated.lookupHashes("gift-card-pin", "m:card", "4829", "legacy"))
                .containsExactly(rotated.hash("gift-card-pin", "m:card", "4829"), old, "legacy");
        // Dropping the old key entirely retires its hashes.
        assertThat(new SecretCodeHasher(keys(newKey, "")).matches(old, "gift-card-pin", "m:card", "4829", null)).isFalse();
    }

    @Test
    void thePepperIsAnHkdfSubkeyAndNotTheMacKeyItself() {
        IntegrityKeys k = keys(macKey, "");
        byte[] pepper = k.deriveKey(k.macKeyId(), SecretCodeHasher.PEPPER_INFO, 64);
        assertThat(pepper).hasSize(64).isEqualTo(k.deriveKey(k.macKeyId(), SecretCodeHasher.PEPPER_INFO, 64));
        assertThat(pepper).isNotEqualTo(java.util.Base64.getDecoder().decode(macKey));
        assertThat(k.deriveKey(k.macKeyId(), "elepay/other/v1", 64)).isNotEqualTo(pepper);
        assertThatThrownBy(() -> k.deriveKey("unknown", SecretCodeHasher.PEPPER_INFO, 64))
                .isInstanceOf(IllegalStateException.class);
    }
}
