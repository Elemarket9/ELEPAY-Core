package com.elepay.security.pqc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.spec.NamedParameterSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class HybridKemTest {
    static final HybridKem.KeyPair RECIPIENT = HybridKem.KeyPair.generate();
    static final byte[] SECRET = "key-encryption key 0x5e3c... and a long-lived backup".getBytes(StandardCharsets.UTF_8);
    static final byte[] AAD = "backup 2026-12-16".getBytes(StandardCharsets.UTF_8);
    static final CryptoSuites POLICY = CryptoSuites.defaults();

    @ParameterizedTest
    @EnumSource(KemSuite.class)
    void roundTripsForEverySuite(KemSuite suite) throws Exception {
        byte[] sealed = HybridKem.seal(suite, RECIPIENT.publicKeys(), SECRET, AAD);
        assertThat(HybridKem.suiteOf(sealed)).isEqualTo(suite);
        assertThat(HybridKem.open(POLICY, RECIPIENT, sealed, AAD)).isEqualTo(SECRET);
        assertThat(HybridKem.open(POLICY, RECIPIENT, HybridKem.fromBase64(HybridKem.toBase64(sealed)), AAD))
                .isEqualTo(SECRET);
        assertThatThrownBy(() -> HybridKem.open(POLICY, RECIPIENT, sealed, "other".getBytes()))
                .isInstanceOf(GeneralSecurityException.class);
        assertThatThrownBy(() -> HybridKem.open(POLICY, RECIPIENT, sealed, null))
                .isInstanceOf(GeneralSecurityException.class);
    }

    @Test
    void sealingIsRandomised() {
        byte[] a = HybridKem.seal(KemSuite.HYBRID_X25519_MLKEM768, RECIPIENT.publicKeys(), SECRET, null);
        byte[] b = HybridKem.seal(KemSuite.HYBRID_X25519_MLKEM768, RECIPIENT.publicKeys(), SECRET, null);
        assertThat(a).isNotEqualTo(b);
    }

    /** Envelope layout: header | len ct_x | ct_x (32) | len ct_m | ct_m (1088) | nonce (12) | ciphertext+tag. */
    @Test
    void alteringAnyPartOfTheEnvelopeFails() throws Exception {
        byte[] sealed = HybridKem.seal(KemSuite.HYBRID_X25519_MLKEM768, RECIPIENT.publicKeys(), SECRET, AAD);
        int header = 4 + 1 + 1 + "HYBRID_X25519_MLKEM768".length() + 1 + 16;
        int ctX = header + 2;
        int ctM = ctX + 32 + 2;
        int nonce = ctM + 1088;
        int body = nonce + 12;
        assertThat(sealed.length).isEqualTo(body + SECRET.length + 16);

        int[][] regions = {
                {ctX, 32},            // X25519 encapsulation
                {ctM, 1088},          // ML-KEM-768 ciphertext
                {nonce, 12},          // GCM nonce
                {body, SECRET.length}, // ciphertext
                {sealed.length - 16, 16}, // tag
                {header - 16, 16},    // recipient key id in the header
        };
        for (int[] r : regions) {
            for (int offset : new int[] {r[0], r[0] + r[1] / 2, r[0] + r[1] - 1}) {
                byte[] tampered = sealed.clone();
                tampered[offset] ^= 0x01;
                assertThatThrownBy(() -> HybridKem.open(POLICY, RECIPIENT, tampered, AAD))
                        .as("byte %d", offset).isInstanceOf(GeneralSecurityException.class);
            }
        }
        assertThatThrownBy(() -> HybridKem.open(POLICY, RECIPIENT, java.util.Arrays.copyOf(sealed, 40), AAD))
                .isInstanceOf(GeneralSecurityException.class);
    }

    @Test
    void eachSharedSecretMatters() throws Exception {
        // Replacing one component's ciphertext with a valid one from another envelope to the same recipient still
        // fails: the key depends on both shared secrets and both ciphertexts.
        byte[] a = HybridKem.seal(KemSuite.HYBRID_X25519_MLKEM768, RECIPIENT.publicKeys(), SECRET, null);
        byte[] b = HybridKem.seal(KemSuite.HYBRID_X25519_MLKEM768, RECIPIENT.publicKeys(), SECRET, null);
        int header = 4 + 1 + 1 + "HYBRID_X25519_MLKEM768".length() + 1 + 16;
        byte[] mixedX = a.clone();
        System.arraycopy(b, header, mixedX, header, 2 + 32);
        byte[] mixedM = a.clone();
        System.arraycopy(b, header + 34, mixedM, header + 34, 2 + 1088);
        assertThatThrownBy(() -> HybridKem.open(POLICY, RECIPIENT, mixedX, null)).isInstanceOf(GeneralSecurityException.class);
        assertThatThrownBy(() -> HybridKem.open(POLICY, RECIPIENT, mixedM, null)).isInstanceOf(GeneralSecurityException.class);
    }

    @Test
    void theSuiteInTheHeaderCannotBeDowngraded() {
        byte[] sealed = HybridKem.seal(KemSuite.MLKEM768, RECIPIENT.publicKeys(), SECRET, null);
        // Rewrite "MLKEM768" in the header as "X25519\0\0" style is impossible without changing lengths, so instead
        // splice the body of an MLKEM768 envelope under a hybrid header: parsing or the AEAD must fail.
        byte[] hybrid = HybridKem.seal(KemSuite.HYBRID_X25519_MLKEM768, RECIPIENT.publicKeys(), SECRET, null);
        int hybridHeader = 4 + 1 + 1 + "HYBRID_X25519_MLKEM768".length() + 1 + 16;
        int mlHeader = 4 + 1 + 1 + "MLKEM768".length() + 1 + 16;
        byte[] spliced = new byte[mlHeader + (hybrid.length - hybridHeader)];
        System.arraycopy(sealed, 0, spliced, 0, mlHeader);
        System.arraycopy(hybrid, hybridHeader, spliced, mlHeader, hybrid.length - hybridHeader);
        assertThatThrownBy(() -> HybridKem.open(POLICY, RECIPIENT, spliced, null)).isInstanceOf(GeneralSecurityException.class);
    }

    @Test
    void anotherRecipientCannotOpen() {
        byte[] sealed = HybridKem.seal(KemSuite.HYBRID_X25519_MLKEM768, RECIPIENT.publicKeys(), SECRET, null);
        assertThatThrownBy(() -> HybridKem.open(POLICY, HybridKem.KeyPair.generate(), sealed, null))
                .isInstanceOf(GeneralSecurityException.class);
    }

    @Test
    void deniedSuitesCannotBeOpened() throws Exception {
        byte[] classical = HybridKem.seal(KemSuite.X25519, RECIPIENT.publicKeys(), SECRET, null);
        CryptoSuites retireX25519 = new CryptoSuites(null, null, null, "X25519");
        assertThatThrownBy(() -> HybridKem.open(retireX25519, RECIPIENT, classical, null))
                .isInstanceOf(GeneralSecurityException.class).hasMessageContaining("denied");
        byte[] hybrid = HybridKem.seal(KemSuite.HYBRID_X25519_MLKEM768, RECIPIENT.publicKeys(), SECRET, null);
        assertThat(HybridKem.open(retireX25519, RECIPIENT, hybrid, null)).isEqualTo(SECRET);
    }

    @Test
    void keysLoadFromOperatorEncodingsAndMismatchesAreRefused() throws Exception {
        String xPriv = PqcKeys.base64(RECIPIENT.x25519());
        String xPub = PqcKeys.base64(RECIPIENT.publicKeys().x25519());
        String mPriv = PqcKeys.base64(RECIPIENT.mlkem768());
        String mPub = PqcKeys.base64(RECIPIENT.publicKeys().mlkem768());
        HybridKem.KeyPair loaded = HybridKem.KeyPair.parse(xPriv, xPub, mPriv, mPub);
        assertThat(loaded.keyId()).isEqualTo(RECIPIENT.keyId());
        byte[] sealed = HybridKem.seal(KemSuite.HYBRID_X25519_MLKEM768, HybridKem.PublicKeys.parse(xPub, mPub), SECRET, null);
        assertThat(HybridKem.open(POLICY, loaded, sealed, null)).isEqualTo(SECRET);

        HybridKem.KeyPair other = HybridKem.KeyPair.generate();
        assertThatThrownBy(() -> HybridKem.KeyPair.parse(xPriv, xPub, PqcKeys.base64(other.mlkem768()), mPub))
                .isInstanceOf(PqcKeys.InvalidKeyParameterException.class);
        assertThatThrownBy(() -> HybridKem.KeyPair.parse(PqcKeys.base64(other.x25519()), xPub, mPriv, mPub))
                .isInstanceOf(PqcKeys.InvalidKeyParameterException.class);
    }

    @Test
    void wrongParameterSetsAreRefused() throws Exception {
        for (NamedParameterSpec spec : new NamedParameterSpec[] {NamedParameterSpec.ML_KEM_512, NamedParameterSpec.ML_KEM_1024}) {
            var g = KeyPairGenerator.getInstance("ML-KEM");
            g.initialize(spec);
            var wrong = g.generateKeyPair();
            assertThatThrownBy(() -> new HybridKem.PublicKeys(RECIPIENT.publicKeys().x25519(), wrong.getPublic()))
                    .as(spec.getName()).isInstanceOf(PqcKeys.InvalidKeyParameterException.class);
            assertThatThrownBy(() -> HybridKem.PublicKeys.parse(PqcKeys.base64(RECIPIENT.publicKeys().x25519()),
                    PqcKeys.base64(wrong.getPublic()))).isInstanceOf(PqcKeys.InvalidKeyParameterException.class);
        }
        var x448 = KeyPairGenerator.getInstance("X448").generateKeyPair();
        assertThatThrownBy(() -> new HybridKem.PublicKeys(x448.getPublic(), RECIPIENT.publicKeys().mlkem768()))
                .isInstanceOf(PqcKeys.InvalidKeyParameterException.class);
    }

    @Test
    void aRecipientWithoutTheSuitesKeyCannotBeSealedTo() {
        var mlOnly = new HybridKem.PublicKeys(null, RECIPIENT.publicKeys().mlkem768());
        assertThatThrownBy(() -> HybridKem.seal(KemSuite.HYBRID_X25519_MLKEM768, mlOnly, SECRET, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(HybridKem.seal(KemSuite.MLKEM768, mlOnly, SECRET, null)).isNotEmpty();
    }
}
