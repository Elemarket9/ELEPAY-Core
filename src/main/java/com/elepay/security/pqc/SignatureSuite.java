package com.elepay.security.pqc;

import java.nio.charset.StandardCharsets;

/**
 * Named, versioned signature suites. The id is stored with every signature, so a verifier picks the suite from the
 * data and never from current configuration.
 *
 * <p>The hybrid suite is the IETF LAMPS composite signature {@code id-MLDSA65-Ed25519-SHA512}
 * (draft-ietf-lamps-pq-composite-sigs): message representative
 * {@code M' = Prefix || Label || len(ctx) || ctx || SHA-512(M)}, ML-DSA-65 signs {@code M'} with context
 * {@code Label}, Ed25519 signs {@code M'}, and the signature is {@code mldsaSig || ed25519Sig}. It is byte-for-byte
 * compatible with BouncyCastle 1.87's {@code MLDSA65-Ed25519-SHA512} (checked by a test). The single-algorithm suites
 * use the same construction with ELEPAY's own prefix and labels, so a component cannot be stripped from a composite
 * signature and passed off as a single-algorithm one.
 */
public enum SignatureSuite {
    ED25519("ElepaySingleAlgorithmSignatures1", "ELEPAY-SIG-Ed25519-SHA512", false, true),
    MLDSA65("ElepaySingleAlgorithmSignatures1", "ELEPAY-SIG-MLDSA65-SHA512", true, false),
    HYBRID_MLDSA65_ED25519("CompositeAlgorithmSignatures2025", "COMPSIG-MLDSA65-Ed25519-SHA512", true, true);

    /** ML-DSA-65 signature length (FIPS 204, Table 2). */
    public static final int MLDSA65_SIGNATURE_LENGTH = 3309;
    /** Ed25519 signature length (RFC 8032). */
    public static final int ED25519_SIGNATURE_LENGTH = 64;

    private final byte[] prefix;
    private final byte[] label;
    private final boolean usesMlDsa;
    private final boolean usesEd25519;

    SignatureSuite(String prefix, String label, boolean usesMlDsa, boolean usesEd25519) {
        this.prefix = prefix.getBytes(StandardCharsets.US_ASCII);
        this.label = label.getBytes(StandardCharsets.US_ASCII);
        this.usesMlDsa = usesMlDsa;
        this.usesEd25519 = usesEd25519;
    }

    /** The stable id written into stored signatures. */
    public String id() { return name(); }

    public boolean usesMlDsa() { return usesMlDsa; }

    public boolean usesEd25519() { return usesEd25519; }

    byte[] prefix() { return prefix.clone(); }

    byte[] label() { return label.clone(); }

    /** The algorithm label bound into every signature (the composite draft's Label for the hybrid suite). */
    public String labelText() { return new String(label, StandardCharsets.US_ASCII); }

    public int signatureLength() {
        return (usesMlDsa ? MLDSA65_SIGNATURE_LENGTH : 0) + (usesEd25519 ? ED25519_SIGNATURE_LENGTH : 0);
    }

    /** The suite with this id; throws {@link IllegalArgumentException} for an unknown id. */
    public static SignatureSuite fromId(String id) {
        if (id == null) throw new IllegalArgumentException("No signature suite id");
        return valueOf(id.trim());
    }
}
