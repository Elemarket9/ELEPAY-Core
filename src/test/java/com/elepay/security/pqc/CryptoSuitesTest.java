package com.elepay.security.pqc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class CryptoSuitesTest {
    @Test
    void defaultsAreHybrid() {
        CryptoSuites s = CryptoSuites.defaults();
        assertThat(s.signatureSuite()).isEqualTo(SignatureSuite.HYBRID_MLDSA65_ED25519);
        assertThat(s.kemSuite()).isEqualTo(KemSuite.HYBRID_X25519_MLKEM768);
        assertThat(s.tlsNamedGroups()).containsExactly("X25519MLKEM768", "X25519");
        assertThat(new CryptoSuites("", " ", "", "").signatureSuite()).isEqualTo(SignatureSuite.HYBRID_MLDSA65_ED25519);
    }

    @Test
    void suitesAreSelectedByProperty() {
        CryptoSuites s = new CryptoSuites("MLDSA65", "MLKEM768", "SecP384r1MLKEM1024,X25519MLKEM768", "ED25519,X25519");
        assertThat(s.signatureSuite()).isEqualTo(SignatureSuite.MLDSA65);
        assertThat(s.kemSuite()).isEqualTo(KemSuite.MLKEM768);
        assertThat(s.tlsNamedGroups()).containsExactly("SecP384r1MLKEM1024", "X25519MLKEM768");
        assertThat(s.allowed("ED25519")).isFalse();
        assertThat(s.allowed("X25519")).isFalse();
        assertThat(s.allowed("HYBRID_MLDSA65_ED25519")).isTrue();
        assertThat(s.allowed("RSA2048")).isFalse();
        assertThat(s.allowed(null)).isFalse();
        assertThat(s.tlsContextFactory(true).namedGroups()).containsExactly("SecP384r1MLKEM1024", "X25519MLKEM768");
    }

    @Test
    void misconfigurationFailsAtStartup() {
        assertThatThrownBy(() -> new CryptoSuites("RSA", null, null, "")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new CryptoSuites(null, "KYBER", null, "")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new CryptoSuites(null, null, null, "NOT_A_SUITE")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new CryptoSuites("ED25519", null, null, "ED25519"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("denied");
        assertThatThrownBy(() -> new CryptoSuites(null, null, null, "HYBRID_X25519_MLKEM768"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("denied");
        assertThatThrownBy(() -> new CryptoSuites(null, null, "X25519,secp256r1", ""))
                .isInstanceOf(IllegalStateException.class);
    }
}
