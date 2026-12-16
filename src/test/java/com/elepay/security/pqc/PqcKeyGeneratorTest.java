package com.elepay.security.pqc;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import org.junit.jupiter.api.Test;

class PqcKeyGeneratorTest {
    @Test
    void printedKeysLoadBackAndWorkTogether() throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PqcKeyGenerator.print(new PrintStream(buf, true, StandardCharsets.UTF_8));
        Properties p = new Properties();
        p.load(new StringReader(buf.toString(StandardCharsets.UTF_8)));

        var sig = HybridSignature.KeyPair.parse(p.getProperty("ELEPAY_INTEGRITY_ED25519_KEY"),
                p.getProperty("ELEPAY_INTEGRITY_MLDSA65_KEY"));
        var pub = HybridSignature.PublicKeys.parse(p.getProperty("ED25519_PUBLIC"), p.getProperty("MLDSA65_PUBLIC"));
        assertThat(sig.keyId()).isEqualTo(p.getProperty("SIGNATURE_KEY_ID")).isEqualTo(pub.keyId());
        assertThat(pub.fingerprint()).isEqualTo(p.getProperty("SIGNATURE_KEY_FINGERPRINT")).startsWith(pub.keyId());
        String signed = HybridSignature.sign(SignatureSuite.HYBRID_MLDSA65_ED25519, sig, null, new byte[] {1}).encode();
        assertThat(HybridSignature.verify(CryptoSuites.defaults(), pub, signed, null, new byte[] {1})).isTrue();

        var kem = HybridKem.KeyPair.parse(p.getProperty("KEM_X25519_PRIVATE"), p.getProperty("KEM_X25519_PUBLIC"),
                p.getProperty("KEM_MLKEM768_PRIVATE"), p.getProperty("KEM_MLKEM768_PUBLIC"));
        assertThat(kem.keyId()).isEqualTo(p.getProperty("KEM_KEY_ID"));
        byte[] sealed = HybridKem.seal(KemSuite.HYBRID_X25519_MLKEM768, kem.publicKeys(), new byte[] {7}, null);
        assertThat(HybridKem.open(CryptoSuites.defaults(), kem, sealed, null)).containsExactly(7);
    }
}
