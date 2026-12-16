package com.elepay.security.pqc;

/**
 * Named, versioned key-encapsulation suites for {@link HybridKem} sealed envelopes. The id is written into each
 * envelope's authenticated header, so opening one picks the suite from the data, never from current configuration.
 */
public enum KemSuite {
    /** Classical only: X25519 (RFC 9180 DHKEM). Not quantum-safe; kept for agility and tests. */
    X25519(true, false),
    /** Post-quantum only: ML-KEM-768 (FIPS 203, NIST category 3). */
    MLKEM768(false, true),
    /** Both, combined so the key stays secret unless both X25519 and ML-KEM-768 are broken. */
    HYBRID_X25519_MLKEM768(true, true);

    private final boolean usesX25519;
    private final boolean usesMlKem;

    KemSuite(boolean usesX25519, boolean usesMlKem) {
        this.usesX25519 = usesX25519;
        this.usesMlKem = usesMlKem;
    }

    public String id() { return name(); }

    public boolean usesX25519() { return usesX25519; }

    public boolean usesMlKem() { return usesMlKem; }

    public static KemSuite fromId(String id) {
        if (id == null) throw new IllegalArgumentException("No KEM suite id");
        return valueOf(id.trim());
    }
}
