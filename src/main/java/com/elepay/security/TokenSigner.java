package com.elepay.security;

import java.security.PublicKey;
import java.util.Map;

/**
 * Signs the JWS signing input ({@code base64url(header) + "." + base64url(payload)}) of ELEPAY-native
 * sign-in tokens with one asymmetric key.
 *
 * <p>One signer is one key bound to exactly one JWS algorithm. Implementations are created by a
 * {@link TokenSignerFactory} looked up by algorithm name ({@code ES256} today; {@code ML-DSA-65} can be added
 * later as another factory bean without touching the key ring, the decoder or the JWKS endpoint).
 */
public interface TokenSigner {

    /** The JWS {@code alg} this key signs with, e.g. {@code ES256}. Never {@code none} or an HMAC algorithm. */
    String algorithm();

    /** The {@code kid} placed in token headers and in the published JWKS. */
    String keyId();

    /** The verification key; published in the JWKS. */
    PublicKey publicKey();

    /** Signature bytes exactly as they appear (base64url-decoded) in the third JWS segment. */
    byte[] sign(byte[] signingInput);

    /** Public JWK members (kty, crv, x, y, pub ...) without kid/alg/use, which the key ring adds. */
    Map<String, Object> publicJwk();
}
