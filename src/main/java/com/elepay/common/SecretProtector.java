package com.elepay.common;

/**
 * Abstraction for encrypting and unwrapping sensitive credentials at rest.
 * Implemented by {@code KmsSecretProvider} in {@code com.elepay.security}: values are written as
 * {@code ENC:v2:<keyId>:kek-secrets:...} under the current master key and bound to the caller's {@code aad}; values
 * under a previous key or the pre-ring {@code ENC:v1:} envelope still unwrap. A value not starting with {@code ENC:}
 * is treated as plain text from before encryption was added and returned as is.
 */
public interface SecretProtector {
    String wrapSecret(String plaintext, String aad);

    String unwrapSecret(String configuredOrStoredValue, String expectedAad);
}
