package com.elepay.merchanttools.pos;

import com.elepay.common.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Security;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Locale;
import org.bouncycastle.jcajce.interfaces.MLDSAPublicKey;
import org.bouncycastle.jcajce.spec.MLDSAParameterSpec;
import org.bouncycastle.jce.provider.BouncyCastleProvider;

/**
 * Verifies the signature a POS terminal makes over its pairing challenge with its hardware attestation key.
 *
 * <p>Supported formats (stored in {@code pos_terminal.attestation_format}):
 * <ul>
 *   <li>{@code ECDSA_P256}: classical, the default when no format is sent (existing terminals).</li>
 *   <li>{@code ML_DSA_44}, {@code ML_DSA_65}, {@code ML_DSA_87}: post-quantum ML-DSA (FIPS 204), pure mode,
 *       empty context. The key's parameter set must match the declared format, so a terminal cannot declare
 *       a stronger set than the key it actually holds.</li>
 * </ul>
 * Keys are X.509 SubjectPublicKeyInfo, base64 or PEM; signatures are base64.
 */
public final class TerminalAttestation {

    public enum Format {
        ECDSA_P256, ML_DSA_44, ML_DSA_65, ML_DSA_87;

        boolean postQuantum() {
            return this != ECDSA_P256;
        }
    }

    private static final String BC = BouncyCastleProvider.PROVIDER_NAME;

    static {
        if (Security.getProvider(BC) == null) Security.addProvider(new BouncyCastleProvider());
    }

    private TerminalAttestation() {}

    /** Resolves the declared format; blank means the legacy default {@code ECDSA_P256}. Unknown values are rejected. */
    public static Format parseFormat(String declared) {
        if (declared == null || declared.isBlank()) return Format.ECDSA_P256;
        String norm = declared.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        try {
            return Format.valueOf(norm);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("unsupported_attestation_format",
                    "Attestation format must be one of ECDSA_P256, ML_DSA_44, ML_DSA_65, ML_DSA_87");
        }
    }

    /** Verifies the attestation and returns the format that was actually verified (store this, not the raw input). */
    public static Format verify(String declaredFormat, String publicKeyPemOrBase64, String signatureBase64,
                                String canonicalPayload) {
        Format format = parseFormat(declaredFormat);
        if (publicKeyPemOrBase64 == null || publicKeyPemOrBase64.isBlank()
                || signatureBase64 == null || signatureBase64.isBlank()) {
            throw ApiException.badRequest("attestation_required",
                    "Terminal attestation public key and signature are required");
        }
        try {
            byte[] der = Base64.getDecoder().decode(publicKeyPemOrBase64
                    .replace("-----BEGIN PUBLIC KEY-----", "")
                    .replace("-----END PUBLIC KEY-----", "")
                    .replaceAll("\\s+", ""));
            byte[] sigBytes = Base64.getDecoder().decode(signatureBase64.trim());
            Signature sig = format.postQuantum() ? mldsaVerifier(format, der) : ecdsaVerifier(der);
            sig.update(canonicalPayload.getBytes(StandardCharsets.UTF_8));
            if (!sig.verify(sigBytes)) {
                throw ApiException.badRequest("attestation_verification_failed",
                        "Terminal attestation signature is invalid");
            }
            return format;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw ApiException.badRequest("invalid_attestation",
                    "Failed to verify " + format + " terminal attestation");
        }
    }

    private static Signature ecdsaVerifier(byte[] der) throws Exception {
        PublicKey pk = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(der));
        if (!(pk instanceof ECPublicKey ec) || ec.getParams().getCurve().getField().getFieldSize() != 256) {
            throw ApiException.badRequest("invalid_attestation_key",
                    "Attestation key must be ECDSA P-256 (secp256r1)");
        }
        Signature sig = Signature.getInstance("SHA256withECDSA");
        sig.initVerify(ec);
        return sig;
    }

    private static Signature mldsaVerifier(Format format, byte[] der) throws Exception {
        PublicKey pk = KeyFactory.getInstance("ML-DSA", BC).generatePublic(new X509EncodedKeySpec(der));
        MLDSAParameterSpec expected = switch (format) {
            case ML_DSA_44 -> MLDSAParameterSpec.ml_dsa_44;
            case ML_DSA_65 -> MLDSAParameterSpec.ml_dsa_65;
            case ML_DSA_87 -> MLDSAParameterSpec.ml_dsa_87;
            default -> throw new IllegalStateException();
        };
        if (!(pk instanceof MLDSAPublicKey ml) || !expected.getName().equals(ml.getParameterSpec().getName())) {
            throw ApiException.badRequest("invalid_attestation_key",
                    "Attestation key does not match declared format " + format);
        }
        Signature sig = Signature.getInstance("ML-DSA", BC);
        sig.initVerify(ml);
        return sig;
    }
}
