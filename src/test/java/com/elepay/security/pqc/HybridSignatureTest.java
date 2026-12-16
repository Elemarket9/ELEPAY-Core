package com.elepay.security.pqc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Properties;
import org.bouncycastle.jcajce.CompositePrivateKey;
import org.bouncycastle.jcajce.CompositePublicKey;
import org.bouncycastle.jcajce.spec.ContextParameterSpec;
import org.bouncycastle.jcajce.spec.MLDSAParameterSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class HybridSignatureTest {
    static final HybridSignature.KeyPair KEYS = HybridSignature.KeyPair.generate();
    static final byte[] MESSAGE = "checkpoint 42: chain head 9f86d081".getBytes(StandardCharsets.UTF_8);
    static final byte[] CTX = HybridSignature.context("elepay-audit-checkpoint");
    static final CryptoSuites POLICY = CryptoSuites.defaults();

    @ParameterizedTest
    @EnumSource(SignatureSuite.class)
    void roundTripsForEverySuite(SignatureSuite suite) {
        HybridSignature.Signed s = HybridSignature.sign(suite, KEYS, CTX, MESSAGE);
        assertThat(s.signature()).hasSize(suite.signatureLength());
        assertThat(HybridSignature.verify(POLICY, KEYS.publicKeys(), s.encode(), CTX, MESSAGE)).isTrue();
        assertThat(HybridSignature.verify(POLICY, KEYS.publicKeys(), s.encode(), CTX, "other".getBytes())).isFalse();
        assertThat(HybridSignature.verify(POLICY, KEYS.publicKeys(), s.encode(), HybridSignature.context("x"), MESSAGE))
                .isFalse();
        assertThat(HybridSignature.verify(POLICY, KEYS.publicKeys(), s.encode(), null, MESSAGE)).isFalse();
    }

    @Test
    void theEncodingIsSelfDescribing() {
        String encoded = HybridSignature.sign(SignatureSuite.HYBRID_MLDSA65_ED25519, KEYS, CTX, MESSAGE).encode();
        assertThat(encoded).startsWith("elepay-sig:1:HYBRID_MLDSA65_ED25519:" + KEYS.keyId() + ":");
        HybridSignature.Signed decoded = HybridSignature.Signed.decode(encoded);
        assertThat(decoded.suite()).isEqualTo(SignatureSuite.HYBRID_MLDSA65_ED25519);
        assertThat(decoded.keyId()).isEqualTo(KEYS.keyId());
        assertThatThrownBy(() -> HybridSignature.Signed.decode("elepay-sig:9:" + encoded.substring(13)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void verificationUsesTheSuiteInTheDataNotTheConfiguredOne() {
        String mlOnly = HybridSignature.sign(SignatureSuite.MLDSA65, KEYS, CTX, MESSAGE).encode();
        CryptoSuites edConfigured = new CryptoSuites("ED25519", "HYBRID_X25519_MLKEM768", "X25519MLKEM768", "");
        assertThat(HybridSignature.verify(edConfigured, KEYS.publicKeys(), mlOnly, CTX, MESSAGE)).isTrue();
    }

    @Test
    void messageRepresentativeMatchesTheCompositeDraftLayout() {
        // Prefix "CompositeAlgorithmSignatures2025" || Label "COMPSIG-MLDSA65-Ed25519-SHA512" || len(ctx)=3 || "abc"
        // || SHA-512("abc") (FIPS 180-4 example).
        String expected = "436f6d706f73697465416c676f726974686d5369676e61747572657332303235"
                + "434f4d505349472d4d4c44534136352d456432353531392d534841353132"
                + "03" + "616263"
                + "ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a"
                + "2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f";
        assertThat(HexFormat.of().formatHex(HybridSignature.messageRepresentative(
                SignatureSuite.HYBRID_MLDSA65_ED25519, "abc".getBytes(), "abc".getBytes()))).isEqualTo(expected);
        assertThatThrownBy(() -> HybridSignature.messageRepresentative(SignatureSuite.HYBRID_MLDSA65_ED25519,
                new byte[256], MESSAGE)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void knownAnswerVectorStillVerifies() throws Exception {
        Properties kat = new Properties();
        try (var in = getClass().getResourceAsStream("composite-signature-kat.properties")) {
            kat.load(in);
        }
        var pub = HybridSignature.PublicKeys.parse(kat.getProperty("ed25519.public"), kat.getProperty("mldsa65.public"));
        assertThat(pub.keyId()).isEqualTo(kat.getProperty("key.id"));
        byte[] message = kat.getProperty("message").getBytes(StandardCharsets.UTF_8);
        byte[] ctx = HybridSignature.context(kat.getProperty("context"));
        assertThat(HybridSignature.verify(POLICY, pub, kat.getProperty("signature"), ctx, message)).isTrue();
        assertThat(HybridSignature.verify(POLICY, pub, kat.getProperty("signature"), ctx, MESSAGE)).isFalse();
    }

    @Test
    void interoperatesWithBouncyCastlesCompositeImplementation() throws Exception {
        // BouncyCastle's composite classes look their component algorithms up by provider name.
        if (java.security.Security.getProvider("BC") == null) {
            java.security.Security.addProvider(new org.bouncycastle.jce.provider.BouncyCastleProvider());
        }
        var kpg = KeyPairGenerator.getInstance("MLDSA65-Ed25519-SHA512", "BC");
        var composite = kpg.generateKeyPair();
        var pubs = ((CompositePublicKey) composite.getPublic()).getPublicKeys();
        var privs = ((CompositePrivateKey) composite.getPrivate()).getPrivateKeys();
        var ours = new HybridSignature.KeyPair(new HybridSignature.PublicKeys(pubs.get(1), pubs.get(0)), privs.get(1),
                privs.get(0));

        for (byte[] ctx : new byte[][] {new byte[0], CTX}) {
            // Ours -> BouncyCastle's composite verifier.
            byte[] sig = HybridSignature.signRaw(SignatureSuite.HYBRID_MLDSA65_ED25519, ours.ed25519(), ours.mldsa65(),
                    ctx, MESSAGE);
            Signature bcVerify = Signature.getInstance("MLDSA65-Ed25519-SHA512", "BC");
            bcVerify.initVerify(composite.getPublic());
            bcVerify.setParameter(new ContextParameterSpec(ctx));
            bcVerify.update(MESSAGE);
            assertThat(bcVerify.verify(sig)).isTrue();

            // BouncyCastle's composite signer -> ours.
            Signature bcSign = Signature.getInstance("MLDSA65-Ed25519-SHA512", "BC");
            bcSign.initSign(composite.getPrivate());
            bcSign.setParameter(new ContextParameterSpec(ctx));
            bcSign.update(MESSAGE);
            assertThat(HybridSignature.verifyRaw(SignatureSuite.HYBRID_MLDSA65_ED25519, ours.publicKeys(), ctx, MESSAGE,
                    bcSign.sign())).isTrue();
        }
    }

    @Test
    void eachComponentAloneIsNotEnough() {
        byte[] good = HybridSignature.signRaw(SignatureSuite.HYBRID_MLDSA65_ED25519, KEYS.ed25519(), KEYS.mldsa65(), CTX,
                MESSAGE);
        byte[] other = HybridSignature.signRaw(SignatureSuite.HYBRID_MLDSA65_ED25519, KEYS.ed25519(), KEYS.mldsa65(),
                CTX, "a different message".getBytes());
        int split = SignatureSuite.MLDSA65_SIGNATURE_LENGTH;

        byte[] mldsaTampered = good.clone();
        mldsaTampered[100] ^= 1;
        byte[] edTampered = good.clone();
        edTampered[split + 10] ^= 1;
        // A valid ML-DSA half with an Ed25519 half from another message, and the other way round.
        byte[] edSwapped = good.clone();
        System.arraycopy(other, split, edSwapped, split, SignatureSuite.ED25519_SIGNATURE_LENGTH);
        byte[] mlSwapped = good.clone();
        System.arraycopy(other, 0, mlSwapped, 0, split);

        var pub = KEYS.publicKeys();
        var suite = SignatureSuite.HYBRID_MLDSA65_ED25519;
        assertThat(HybridSignature.verifyRaw(suite, pub, CTX, MESSAGE, good)).isTrue();
        assertThat(HybridSignature.verifyRaw(suite, pub, CTX, MESSAGE, mldsaTampered)).isFalse();
        assertThat(HybridSignature.verifyRaw(suite, pub, CTX, MESSAGE, edTampered)).isFalse();
        assertThat(HybridSignature.verifyRaw(suite, pub, CTX, MESSAGE, edSwapped)).isFalse();
        assertThat(HybridSignature.verifyRaw(suite, pub, CTX, MESSAGE, mlSwapped)).isFalse();
        assertThat(HybridSignature.verifyRaw(suite, pub, CTX, MESSAGE, Arrays.copyOf(good, good.length - 1))).isFalse();
    }

    @Test
    void aComponentStrippedFromACompositeDoesNotPassAsASingleAlgorithmSignature() {
        byte[] composite = HybridSignature.signRaw(SignatureSuite.HYBRID_MLDSA65_ED25519, KEYS.ed25519(),
                KEYS.mldsa65(), CTX, MESSAGE);
        byte[] mlPart = Arrays.copyOf(composite, SignatureSuite.MLDSA65_SIGNATURE_LENGTH);
        byte[] edPart = Arrays.copyOfRange(composite, SignatureSuite.MLDSA65_SIGNATURE_LENGTH, composite.length);
        assertThat(HybridSignature.verifyRaw(SignatureSuite.MLDSA65, KEYS.publicKeys(), CTX, MESSAGE, mlPart)).isFalse();
        assertThat(HybridSignature.verifyRaw(SignatureSuite.ED25519, KEYS.publicKeys(), CTX, MESSAGE, edPart)).isFalse();
        // Relabelling the stored suite id is caught the same way.
        String relabelled = new HybridSignature.Signed(1, SignatureSuite.MLDSA65, KEYS.keyId(), mlPart).encode();
        assertThat(HybridSignature.verify(POLICY, KEYS.publicKeys(), relabelled, CTX, MESSAGE)).isFalse();
    }

    @Test
    void aSignatureFromAnotherKeyOrUnderAnotherKeyIdFails() {
        var other = HybridSignature.KeyPair.generate();
        String signed = HybridSignature.sign(SignatureSuite.HYBRID_MLDSA65_ED25519, other, CTX, MESSAGE).encode();
        assertThat(HybridSignature.verify(POLICY, KEYS.publicKeys(), signed, CTX, MESSAGE)).isFalse();
        // Claiming our key id does not help: the signature still has to verify under our keys.
        String claimed = signed.replace(other.keyId(), KEYS.keyId());
        assertThat(HybridSignature.verify(POLICY, KEYS.publicKeys(), claimed, CTX, MESSAGE)).isFalse();
        assertThat(HybridSignature.verify(POLICY, KEYS.publicKeys(), "not a signature", CTX, MESSAGE)).isFalse();
    }

    @Test
    void deniedSuitesNoLongerVerify() {
        String hybrid = HybridSignature.sign(SignatureSuite.HYBRID_MLDSA65_ED25519, KEYS, CTX, MESSAGE).encode();
        String edOnly = HybridSignature.sign(SignatureSuite.ED25519, KEYS, CTX, MESSAGE).encode();
        CryptoSuites retireEd = new CryptoSuites(null, null, null, "ED25519");
        assertThat(HybridSignature.verify(retireEd, KEYS.publicKeys(), edOnly, CTX, MESSAGE)).isFalse();
        assertThat(HybridSignature.verify(retireEd, KEYS.publicKeys(), hybrid, CTX, MESSAGE)).isTrue();
        assertThat(HybridSignature.verify(POLICY, KEYS.publicKeys(), edOnly, CTX, MESSAGE)).isTrue();
    }

    @Test
    void keysOfTheWrongParameterSetAreRefused() throws Exception {
        for (var spec : new MLDSAParameterSpec[] {MLDSAParameterSpec.ml_dsa_44, MLDSAParameterSpec.ml_dsa_87,
                MLDSAParameterSpec.ml_dsa_65_with_sha512}) {
            boolean preHash = spec == MLDSAParameterSpec.ml_dsa_65_with_sha512;
            var g = KeyPairGenerator.getInstance(preHash ? "HASH-ML-DSA" : "ML-DSA", PqcKeys.BC);
            g.initialize(spec);
            var wrong = g.generateKeyPair();
            String pub = Base64.getEncoder().encodeToString(wrong.getPublic().getEncoded());
            String priv = Base64.getEncoder().encodeToString(wrong.getPrivate().getEncoded());
            String edPub = PqcKeys.base64(KEYS.publicKeys().ed25519());
            String edPriv = PqcKeys.base64(KEYS.ed25519());
            assertThatThrownBy(() -> HybridSignature.PublicKeys.parse(edPub, pub))
                    .as(spec.getName()).isInstanceOf(PqcKeys.InvalidKeyParameterException.class);
            assertThatThrownBy(() -> HybridSignature.KeyPair.parse(edPriv, priv))
                    .as(spec.getName()).isInstanceOf(PqcKeys.InvalidKeyParameterException.class);
            assertThatThrownBy(() -> new HybridSignature.PublicKeys(KEYS.publicKeys().ed25519(), wrong.getPublic()))
                    .isInstanceOf(PqcKeys.InvalidKeyParameterException.class);
        }
        var ed448 = KeyPairGenerator.getInstance("Ed448", PqcKeys.BC).generateKeyPair();
        String mlPub = PqcKeys.base64(KEYS.publicKeys().mldsa65());
        assertThatThrownBy(() -> HybridSignature.PublicKeys.parse(
                Base64.getEncoder().encodeToString(ed448.getPublic().getEncoded()), mlPub))
                .isInstanceOf(PqcKeys.InvalidKeyParameterException.class).hasMessageContaining("1.3.101.113");
        assertThatThrownBy(() -> new HybridSignature.PublicKeys(ed448.getPublic(), KEYS.publicKeys().mldsa65()))
                .isInstanceOf(PqcKeys.InvalidKeyParameterException.class);
        // Swapped roles.
        assertThatThrownBy(() -> HybridSignature.PublicKeys.parse(mlPub, PqcKeys.base64(KEYS.publicKeys().ed25519())))
                .isInstanceOf(PqcKeys.InvalidKeyParameterException.class);
    }
}
