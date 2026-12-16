/**
 * Crypto-agile post-quantum building blocks: named, versioned algorithm suites ({@link CryptoSuites}), composite
 * ML-DSA-65 + Ed25519 signatures ({@link HybridSignature}), X25519 + ML-KEM-768 sealed envelopes
 * ({@link HybridKem}) and TLS 1.3 contexts with the hybrid X25519MLKEM768 group ({@link PostQuantumTlsContextFactory}).
 *
 * <p>Every primitive comes from a vetted provider: the JDK (ML-KEM, X25519 DHKEM, HKDF, AES-GCM; JEP 496 and JEP 510)
 * or BouncyCastle (ML-DSA with a context string, Ed25519, BCJSSE). Nothing here implements a primitive itself.
 *
 * <p>An open nested application module: it depends on no other ELEPAY module, so {@code common} (integrity keys,
 * audit checkpoints) and {@code security} can both use it without a module cycle.
 */
@org.springframework.modulith.ApplicationModule(
        displayName = "Post-quantum cryptography",
        type = org.springframework.modulith.ApplicationModule.Type.OPEN)
package com.elepay.security.pqc;
