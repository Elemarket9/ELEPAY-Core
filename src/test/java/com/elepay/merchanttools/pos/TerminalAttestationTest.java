package com.elepay.merchanttools.pos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.common.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Security;
import java.security.Signature;
import java.security.spec.AlgorithmParameterSpec;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import org.bouncycastle.jcajce.spec.MLDSAParameterSpec;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class TerminalAttestationTest {

    private static final String CHALLENGE = "pos-pair:123456:SN-1:654321";

    @BeforeAll
    static void bc() {
        if (Security.getProvider("BC") == null) Security.addProvider(new BouncyCastleProvider());
    }

    private static KeyPair mldsa(MLDSAParameterSpec spec) throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("ML-DSA", "BC");
        g.initialize(spec);
        return g.generateKeyPair();
    }

    private static KeyPair ec() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize((AlgorithmParameterSpec) new ECGenParameterSpec("secp256r1"));
        return g.generateKeyPair();
    }

    private static String sign(String alg, String provider, KeyPair kp, String payload) throws Exception {
        Signature s = provider == null ? Signature.getInstance(alg) : Signature.getInstance(alg, provider);
        s.initSign(kp.getPrivate());
        s.update(payload.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(s.sign());
    }

    private static String pub(KeyPair kp) {
        return Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());
    }

    @Test
    void ecdsaRemainsTheDefault() throws Exception {
        KeyPair kp = ec();
        String sig = sign("SHA256withECDSA", null, kp, CHALLENGE);
        assertThat(TerminalAttestation.verify(null, pub(kp), sig, CHALLENGE))
                .isEqualTo(TerminalAttestation.Format.ECDSA_P256);
    }

    @ParameterizedTest
    @CsvSource({"ML_DSA_44", "ML_DSA_65", "ML_DSA_87", "ml-dsa-65"})
    void mldsaAttestationVerifies(String declared) throws Exception {
        TerminalAttestation.Format f = TerminalAttestation.parseFormat(declared);
        MLDSAParameterSpec spec = switch (f) {
            case ML_DSA_44 -> MLDSAParameterSpec.ml_dsa_44;
            case ML_DSA_65 -> MLDSAParameterSpec.ml_dsa_65;
            default -> MLDSAParameterSpec.ml_dsa_87;
        };
        KeyPair kp = mldsa(spec);
        String pem = "-----BEGIN PUBLIC KEY-----\n" + pub(kp) + "\n-----END PUBLIC KEY-----";
        assertThat(TerminalAttestation.verify(declared, pem, sign("ML-DSA", "BC", kp, CHALLENGE), CHALLENGE))
                .isEqualTo(f);
    }

    @Test
    void mldsaSignatureOverDifferentChallengeIsRejected() throws Exception {
        KeyPair kp = mldsa(MLDSAParameterSpec.ml_dsa_65);
        String sig = sign("ML-DSA", "BC", kp, CHALLENGE + "x");
        assertThatThrownBy(() -> TerminalAttestation.verify("ML_DSA_65", pub(kp), sig, CHALLENGE))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("invalid");
    }

    @Test
    void declaredParameterSetMustMatchKey() throws Exception {
        KeyPair kp = mldsa(MLDSAParameterSpec.ml_dsa_44);
        String sig = sign("ML-DSA", "BC", kp, CHALLENGE);
        assertThatThrownBy(() -> TerminalAttestation.verify("ML_DSA_87", pub(kp), sig, CHALLENGE))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("does not match");
    }

    @Test
    void ecKeyCannotBeDeclaredPostQuantum() throws Exception {
        KeyPair kp = ec();
        String sig = sign("SHA256withECDSA", null, kp, CHALLENGE);
        assertThatThrownBy(() -> TerminalAttestation.verify("ML_DSA_65", pub(kp), sig, CHALLENGE))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void unknownFormatIsRejected() {
        assertThatThrownBy(() -> TerminalAttestation.parseFormat("RSA_2048"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("ML_DSA_65");
    }
}
