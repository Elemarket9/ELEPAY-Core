package com.elepay.security;

import java.security.PublicKey;

/**
 * Creates {@link TokenSigner}s for one JWS algorithm. Register an implementation as a Spring bean to make a new
 * algorithm available to {@code elepay.auth.native-token.algorithm}; the key ring selects the factory whose
 * {@link #algorithm()} equals the configured name.
 */
public interface TokenSignerFactory {

    /** The JWS algorithm name, e.g. {@code ES256} or {@code ML-DSA-65}. */
    String algorithm();

    /** A signer for a configured PKCS#8 (DER) private key. Must reject keys of another type or curve. */
    TokenSigner fromPkcs8(String keyId, byte[] pkcs8Der);

    /** A verification-only public key from an X.509 SubjectPublicKeyInfo (DER), for a previous key. */
    PublicKey publicKeyFromSpki(byte[] spkiDer);

    /** A throwaway key pair for development and tests, kid {@code keyIdPrefix-...}. Production refuses to use it. */
    TokenSigner generateEphemeral(String keyIdPrefix);
}
