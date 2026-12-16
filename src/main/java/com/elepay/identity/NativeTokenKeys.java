package com.elepay.identity;

import com.nimbusds.jwt.JWTClaimsSet;
import java.time.Instant;
import java.util.Optional;

/**
 * The signing keys of ELEPAY-native sign-in tokens, as the identity module sees them: mint with the current key and
 * verify by {@code kid} with the algorithm each key is bound to. Implemented outside this module (the security
 * module's key ring), so identity never depends on it; the implementation registers itself with
 * {@link NativeTokenKeyRegistry} for the context it belongs to.
 */
public interface NativeTokenKeys {

    /** Signs {@code claims} with the current key; the header carries {@code alg}, {@code kid} and {@code typ}. */
    String mint(JWTClaimsSet claims);

    /** Whether {@code kid} names one of the native keys (current or previous). */
    boolean isNativeKeyId(String kid);

    /** The one JWS algorithm the native key {@code kid} is bound to. */
    Optional<String> algorithmFor(String kid);

    /** Signature (kid-selected, algorithm-pinned), issuer, audience and expiry check of a compact JWS. */
    boolean verifySignature(String token, String expectedIssuer, String expectedAudience);

    /** The end of the legacy HS256 transition window; empty when the window is closed. */
    Optional<Instant> hs256AcceptUntil();

    /** Whether legacy HS256 native tokens are still accepted at {@code now}. */
    default boolean hs256Accepted(Instant now) {
        return hs256AcceptUntil().map(now::isBefore).orElse(false);
    }
}
