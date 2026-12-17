package com.elepay.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@DisplayName("Master key ring: versioned root keys, HKDF subkeys, self-describing ciphertext")
class MasterKeyRingTest {
    private static final SecureRandom RNG = new SecureRandom();

    static byte[] randomKey() {
        byte[] k = new byte[32];
        RNG.nextBytes(k);
        return k;
    }

    static String b64(byte[] k) {
        return Base64.getEncoder().encodeToString(k);
    }

    private static MasterKeyRing ring(String current, String currentId, String previous, boolean production) {
        return new MasterKeyRing(MasterKeyRing.Config.of(current, currentId, null, previous, null), production);
    }

    @Test
    void hkdfMatchesRfc5869TestCase1() {
        byte[] ikm = HexFormat.of().parseHex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b");
        byte[] salt = HexFormat.of().parseHex("000102030405060708090a0b0c");
        byte[] info = HexFormat.of().parseHex("f0f1f2f3f4f5f6f7f8f9");
        byte[] okm = MasterKeyRing.hkdfSha256(ikm, salt, info, 42);
        assertThat(HexFormat.of().formatHex(okm)).isEqualTo(
                "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865");
    }

    @ParameterizedTest
    @EnumSource(MasterKeyRing.Purpose.class)
    void everyPurposeRoundTripsWithASelfDescribingHeader(MasterKeyRing.Purpose purpose) {
        MasterKeyRing ring = MasterKeyRing.of("mk-7", randomKey());
        String ct = ring.encrypt(purpose, "4111111111111111", "ctx:1");
        assertThat(ct).startsWith("ENC:v2:mk-7:" + purpose.label() + ":A256GCM:").doesNotContain("4111111111111111");
        assertThat(ring.decrypt(purpose, ct, "ctx:1")).isEqualTo("4111111111111111");
        assertThat(ring.isCurrent(ct)).isTrue();
        assertThat(MasterKeyRing.keyIdOf(ct)).contains("mk-7");
        // Random nonces: the same plaintext never encrypts to the same value.
        assertThat(ring.encrypt(purpose, "4111111111111111", "ctx:1")).isNotEqualTo(ct);
    }

    @Test
    void aCiphertextForOnePurposeNeverDecryptsAsAnother() {
        MasterKeyRing ring = MasterKeyRing.of("mk-1", randomKey());
        String ct = ring.encrypt(MasterKeyRing.Purpose.CARD_TOKEN, "4111111111111111", "card_token:tok");
        assertThatThrownBy(() -> ring.decrypt(MasterKeyRing.Purpose.CARD_PAN, ct, "card_token:tok"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("purpose");
        // Relabelling the header does not help: the subkey and the authenticated header both differ.
        String relabelled = ct.replace(":card-token:", ":card-pan:");
        assertThatThrownBy(() -> ring.decrypt(MasterKeyRing.Purpose.CARD_PAN, relabelled, "card_token:tok"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> ring.decrypt(MasterKeyRing.Purpose.KEK_SECRETS,
                ct.replace(":card-token:", ":kek-secrets:"), "card_token:tok"))
                .isInstanceOf(IllegalStateException.class);
        // Subkeys differ per purpose, and none equals the root key.
        byte[] root = randomKey();
        MasterKeyRing r = MasterKeyRing.of("mk-1", root);
        byte[] a = r.subkey("mk-1", MasterKeyRing.Purpose.CARD_TOKEN).getEncoded();
        byte[] b = r.subkey("mk-1", MasterKeyRing.Purpose.CARD_PAN).getEncoded();
        assertThat(a).isNotEqualTo(b).isNotEqualTo(root);
        assertThat(b).isNotEqualTo(root);
    }

    @Test
    void contextAndTamperingAreDetected() {
        MasterKeyRing ring = MasterKeyRing.of("mk-1", randomKey());
        String ct = ring.encrypt(MasterKeyRing.Purpose.KEK_SECRETS, "whsec_1", "webhook_endpoint:a");
        assertThatThrownBy(() -> ring.decrypt(MasterKeyRing.Purpose.KEK_SECRETS, ct, "webhook_endpoint:b"))
                .isInstanceOf(IllegalStateException.class);
        char last = ct.charAt(ct.length() - 5);
        String flipped = ct.substring(0, ct.length() - 5) + (last == 'A' ? 'B' : 'A') + ct.substring(ct.length() - 4);
        assertThatThrownBy(() -> ring.decrypt(MasterKeyRing.Purpose.KEK_SECRETS, flipped, "webhook_endpoint:a"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> ring.decrypt(MasterKeyRing.Purpose.KEK_SECRETS,
                ct.replace(":A256GCM:", ":A128GCM:"), "webhook_endpoint:a"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("algorithm");
    }

    @Test
    void rotationWritesUnderTheNewKeyAndStillReadsTheOld() {
        byte[] oldKey = randomKey();
        byte[] newKey = randomKey();
        MasterKeyRing before = ring(b64(oldKey), "mk-1", null, true);
        String oldCt = before.encrypt(MasterKeyRing.Purpose.CARD_TOKEN, "5123456789012346", "card_token:t1");

        MasterKeyRing after = ring(b64(newKey), "mk-2", "mk-1:" + b64(oldKey), true);
        assertThat(after.currentKeyId()).isEqualTo("mk-2");
        assertThat(after.keyIds()).containsExactly("mk-2", "mk-1");
        assertThat(after.isCurrent(oldCt)).isFalse();
        assertThat(after.decrypt(MasterKeyRing.Purpose.CARD_TOKEN, oldCt, "card_token:t1")).isEqualTo("5123456789012346");
        String newCt = after.encrypt(MasterKeyRing.Purpose.CARD_TOKEN, "5123456789012346", "card_token:t1");
        assertThat(newCt).startsWith("ENC:v2:mk-2:");
        // Once the old key leaves the ring its data is unreadable, with a message that says what to do.
        MasterKeyRing dropped = ring(b64(newKey), "mk-2", null, true);
        assertThatThrownBy(() -> dropped.decrypt(MasterKeyRing.Purpose.CARD_TOKEN, oldCt, "card_token:t1"))
                .hasMessageContaining("previous-master-keys");
        // The HMAC view covers every key, current first.
        assertThat(after.hmacAll(MasterKeyRing.Purpose.CARD_FINGERPRINT, "x".getBytes(StandardCharsets.UTF_8)))
                .hasSize(2).first().isEqualTo(after.hmac(MasterKeyRing.Purpose.CARD_FINGERPRINT, "x".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void wrongLengthMalformedAndPatternedKeysAreRejected() {
        assertThatThrownBy(() -> ring(b64(new byte[16]), "mk-1", null, false)).hasMessageContaining("exactly 32");
        assertThatThrownBy(() -> ring(b64(new byte[33]), "mk-1", null, false)).hasMessageContaining("exactly 32");
        assertThatThrownBy(() -> ring("0123456789abcdef0123456789abcdef", "mk-1", null, false))
                .hasMessageContaining("32 random bytes");
        assertThatThrownBy(() -> ring("not base64 at all!", "mk-1", null, false)).hasMessageContaining("base64");
        assertThatThrownBy(() -> ring(b64(new byte[32]), "mk-1", null, false)).hasMessageContaining("constant byte");
        assertThatThrownBy(() -> ring(b64(randomKey()), "mk-1", "mk-0:" + b64(new byte[20]), false))
                .hasMessageContaining("exactly 32");
        assertThatThrownBy(() -> MasterKeyRing.fromBase64("")).hasMessageContaining("elepay.vault.master-key");
    }

    @Test
    void publishedKeysAreRefusedInProductionOnly() {
        String published = "dGVzdC1vbmx5LWNhcmQtdmF1bHQta2V5LTMyLWJ5dGU=";
        assertThat(ProductionSafetyCheck.KNOWN_SECRETS).contains(published);
        assertThatThrownBy(() -> ring(published, "mk-1", null, true)).hasMessageContaining("published");
        assertThatThrownBy(() -> ring(" " + published + " ", "mk-1", null, true)).hasMessageContaining("published");
        assertThatThrownBy(() -> ring(b64(randomKey()), "mk-2", "mk-1:" + published, true))
                .hasMessageContaining("published");
        assertThat(ring(published, "mk-1", null, false).currentKeyId()).isEqualTo("mk-1");
    }

    @Test
    void ringConfigurationMistakesAreRefused() {
        byte[] k = randomKey();
        assertThatThrownBy(() -> ring(b64(k), "mk-1", "mk-1:" + b64(randomKey()), false))
                .hasMessageContaining("more than once");
        assertThatThrownBy(() -> ring(b64(k), "mk-2", "mk-1:" + b64(k), false))
                .hasMessageContaining("same material");
        assertThatThrownBy(() -> ring(b64(k), "mk:2", null, false)).hasMessageContaining("invalid");
        assertThatThrownBy(() -> ring(b64(k), "mk-2", b64(randomKey()), false)).hasMessageContaining("id:base64");
        Map<String, byte[]> prev = new LinkedHashMap<>();
        prev.put("mk-1", randomKey());
        prev.put("mk-0", randomKey());
        assertThat(MasterKeyRing.of("mk-2", randomKey(), prev).keyIds()).containsExactly("mk-2", "mk-1", "mk-0");
    }

    @Test
    void aMissingKeyFailsClosedInProductionAndIsEphemeralElsewhere() {
        assertThatThrownBy(() -> ring("", "mk-1", null, true)).hasMessageContaining("required");
        MasterKeyRing a = ring("", "mk-1", null, false);
        MasterKeyRing b = ring("", "mk-1", null, false);
        assertThat(a.ephemeral()).isTrue();
        assertThat(a.checkValue("mk-1")).isNotEqualTo(b.checkValue("mk-1"));
    }

    @Test
    void keysCanComeFromMountedSecretFiles(@TempDir Path dir) throws Exception {
        byte[] current = randomKey();
        byte[] old = randomKey();
        Path keyFile = Files.writeString(dir.resolve("master-key"), b64(current) + "\n");
        Path prevFile = Files.writeString(dir.resolve("previous"), "mk-1:" + b64(old) + "\n");
        Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("r--------"));
        Files.setPosixFilePermissions(prevFile, PosixFilePermissions.fromString("r--------"));
        MasterKeyRing ring = new MasterKeyRing(
                MasterKeyRing.Config.of("", "mk-2", keyFile.toString(), "", prevFile.toString()), true);
        assertThat(ring.keyIds()).containsExactly("mk-2", "mk-1");
        assertThat(ring.checkValue("mk-2")).isEqualTo(MasterKeyRing.of("mk-2", current).checkValue("mk-2"));

        // Inline and file values that disagree are refused rather than guessed between.
        assertThatThrownBy(() -> new MasterKeyRing(
                MasterKeyRing.Config.of(b64(randomKey()), "mk-2", keyFile.toString(), "", ""), false))
                .hasMessageContaining("differ");
        // In production a key file other users can read is refused.
        Path open = Files.writeString(dir.resolve("open-key"), b64(randomKey()));
        Files.setPosixFilePermissions(open, PosixFilePermissions.fromString("rw-r--r--"));
        assertThatThrownBy(() -> new MasterKeyRing(MasterKeyRing.Config.of("", "mk-1", open.toString(), "", ""), true))
                .hasMessageContaining("other users");
        assertThatThrownBy(() -> new MasterKeyRing(
                MasterKeyRing.Config.of("", "mk-1", dir.resolve("missing").toString(), "", ""), false))
                .hasMessageContaining("cannot be read");
    }

    @Test
    void mountedSecretsReachedThroughSymlinksAreAccepted(@TempDir Path dir) throws Exception {
        // Kubernetes and Docker secret volumes expose each key as a symlink into a hidden data directory.
        Path data = Files.createDirectory(dir.resolve("..data"));
        Path keyFile = Files.writeString(data.resolve("master-key"), b64(randomKey()));
        Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("r--------"));
        Path link = Files.createSymbolicLink(dir.resolve("master-key"), keyFile);
        assertThat(new MasterKeyRing(MasterKeyRing.Config.of("", "mk-1", link.toString(), "", ""), true).keyIds())
                .containsExactly("mk-1");

        // The target's own permissions still count.
        Path open = Files.writeString(data.resolve("open-key"), b64(randomKey()));
        Files.setPosixFilePermissions(open, PosixFilePermissions.fromString("rw-r--r--"));
        Path openLink = Files.createSymbolicLink(dir.resolve("open-key"), open);
        assertThatThrownBy(() -> new MasterKeyRing(MasterKeyRing.Config.of("", "mk-1", openLink.toString(), "", ""), true))
                .hasMessageContaining("other users");
    }

    @Test
    void checkValuesIdentifyKeyMaterialWithoutRevealingIt() {
        byte[] k = randomKey();
        MasterKeyRing a = MasterKeyRing.of("mk-1", k);
        MasterKeyRing b = MasterKeyRing.of("mk-1", k.clone());
        MasterKeyRing c = MasterKeyRing.of("mk-1", randomKey());
        assertThat(a.checkValue("mk-1")).hasSize(32).isEqualTo(b.checkValue("mk-1")).isNotEqualTo(c.checkValue("mk-1"));
        assertThat(a.checkValue("mk-1")).doesNotContain(HexFormat.of().formatHex(k).substring(0, 16));
        assertThat(a.toString()).doesNotContain(b64(k));
    }

    @Test
    void legacyOperationsTryEveryRootKeyCurrentFirst() {
        byte[] oldKey = randomKey();
        MasterKeyRing ring = MasterKeyRing.of("mk-2", randomKey(), Map.of("mk-1", oldKey));
        assertThat(ring.firstLegacy(root -> {
            if (!java.util.Arrays.equals(root.getEncoded(), oldKey)) throw new IllegalStateException("wrong key");
            return "found";
        })).contains("found");
        assertThat(ring.firstLegacy(root -> {
            throw new IllegalStateException("never");
        })).isEmpty();
        assertThat(ring.mapLegacy(root -> root.getEncoded().length)).containsExactly(32, 32);
    }
}
