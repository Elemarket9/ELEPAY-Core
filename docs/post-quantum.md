# Post-quantum cryptography

ELEPAY protects long-lived integrity and secrecy against a future quantum computer with **hybrid** schemes. Each one pairs a classical algorithm with a NIST post-quantum one, so it holds unless both are broken. The code is in `com.elepay.security.pqc`. Every primitive comes from a vetted library; ELEPAY only composes them.

## What is protected now

| Asset | Protection | Status |
| --- | --- | --- |
| Audit chain entries | HMAC-SHA-512 under a 256-bit+ key. Symmetric, so already quantum-safe: Grover's algorithm only halves the effective key length. | In production |
| Audit checkpoints, **new (v2)** | Composite ML-DSA-65 + Ed25519 signature (`HYBRID_MLDSA65_ED25519`), with context `elepay-audit-checkpoint` | In production from V121 |
| Audit checkpoints, existing (v1) | Separate Ed25519 and ML-DSA-65 signatures; both must verify | Still verified, no longer written |
| Checkpoint key trust (audit finding M4) | Signing keys pinned by fingerprint in `elepay.integrity.trusted-checkpoint-keys`; keys stored in the database are not trusted on their own | Required in production |
| Balance snapshots, short codes, PINs | HMAC-SHA-512 / keyed HMAC subkeys (symmetric) | In production |
| Edge TLS (nginx) | `X25519MLKEM768` first, X25519 fallback | In production |
| App-originated TLS (rails, banks, internal mTLS) | `PostQuantumTlsContextFactory`: TLS 1.3 only, `X25519MLKEM768` then X25519 | Available. Not yet wired into a client; the transport-security interface will adapt it. |
| Long-lived secrets (key-encryption keys, exported checkpoints, backups) | `HybridKem` sealed envelopes: X25519 + ML-KEM-768, HKDF-SHA-384, AES-256-GCM | Available API. Not yet wired to a store. |
| Staff JWTs | RS256/ES256, with ML-DSA verification supported in `JwksService` | Classical until the identity provider issues ML-DSA tokens |
| TLS to PostgreSQL and Redis, outbound HTTP through SunJSSE | Classical (X25519 / P-256) | Not PQ: JDK 25's SunJSSE has no hybrid groups |

## Algorithm suites (crypto agility)

New data is protected with the configured suite. Stored data records its own suite, key id and format version, so verifying or opening it never depends on the current configuration.

| Property | Default | Values |
| --- | --- | --- |
| `elepay.crypto.signature-suite` | `HYBRID_MLDSA65_ED25519` | `HYBRID_MLDSA65_ED25519`, `MLDSA65`, `ED25519` |
| `elepay.crypto.kem-suite` | `HYBRID_X25519_MLKEM768` | `HYBRID_X25519_MLKEM768`, `MLKEM768`, `X25519` |
| `elepay.crypto.tls.named-groups` | `X25519MLKEM768,X25519` | Ordered list. It must contain a hybrid group (`X25519MLKEM768`, `SecP256r1MLKEM768`, `SecP384r1MLKEM1024`); drop `X25519` to make PQ key exchange mandatory. |
| `elepay.crypto.denied-suites` | empty | Suite ids that may no longer be used, not even to verify or open existing data. Denying `HYBRID_MLDSA65_ED25519` also disables verification of legacy dual-signature (v1) checkpoints. |
| `elepay.integrity.trusted-checkpoint-keys` | empty | Comma-separated 64-hex fingerprints (recommended) or 16-hex key ids |

To retire a suite:
1. Change the configured suite.
2. Re-protect the data that still uses the old one.
3. Add the old suite to `elepay.crypto.denied-suites`.

Startup fails if the configured suite is on the deny-list, or if any id is unknown.

Signature encoding: `elepay-sig:<format>:<suite>:<key id>:<base64>`. Envelope header: `EPQS`, format version, suite id, recipient key id. The header is authenticated and bound into the key derivation.

## Constructions

**Composite signature** (`HybridSignature`). This follows draft-ietf-lamps-pq-composite-sigs, `id-MLDSA65-Ed25519-SHA512`:
- The message representative is `M' = "CompositeAlgorithmSignatures2025" || "COMPSIG-MLDSA65-Ed25519-SHA512" || len(ctx) || ctx || SHA-512(M)`.
- ML-DSA-65 signs `M'` with context = label, and Ed25519 signs `M'`.
- The signature is `mldsaSig || edSig`, and both must verify.

A test checks that the output is byte-compatible in both directions with BouncyCastle 1.87's own `MLDSA65-Ed25519-SHA512`. A second test checks a stored known-answer vector, so a library upgrade that changes the format is caught.

The single-algorithm suites use the same construction with ELEPAY-specific labels, so a component stripped from a composite signature does not verify as a single-algorithm signature.

Loaded keys must be exactly ML-DSA-65 and Ed25519. The check uses the algorithm OID: ML-DSA-44/87, HashML-DSA and Ed448 are refused. This addresses the audit LOW finding.

**Hybrid KEM** (`HybridKem`):
1. Encapsulate with DHKEM(X25519) (RFC 9180) and with ML-KEM-768 (FIPS 203).
2. Derive `k = HKDF-SHA-384(salt = "ELEPAY-HYBRID-KEM-v1", IKM = ss_mlkem || ss_x25519 || ct_x25519 || pk_x25519 || ct_mlkem || pk_mlkem, info = header)`. Each part carries a length prefix.
3. Encrypt with AES-256-GCM, using AAD = header || caller AAD.

Binding the X25519 ciphertext and public key follows the X-Wing analysis. Tests flip bytes in every part of the envelope, and swap in a valid component ciphertext from another envelope. Each change makes opening fail.

**TLS** (`PostQuantumTlsContextFactory`):
- It uses BouncyCastle JSSE with BouncyCastle as its crypto provider, per context. It is not installed globally, so the rest of the app keeps SunJSSE.
- Connections are TLS 1.3 only and require an explicit trust store. A client key store is optional, for mTLS.
- Client sockets verify the host name. Engines (used by HttpClient) get protocols and groups, and the caller sets host-name verification.
- BCJSSE 1.87 does not expose the negotiated group. So the handshake test uses a server that accepts only `X25519MLKEM768`, and checks that a classical-only client fails against it but succeeds once the X25519 fallback is allowed.

## Operators

- `IntegrityKeys.main` prints integrity keys and `ELEPAY_INTEGRITY_TRUSTED_CHECKPOINT_KEYS` (the fingerprint to pin).
- `com.elepay.security.pqc.PqcKeyGenerator` prints a hybrid signing identity and an X25519 + ML-KEM-768 recipient key pair (private keys as base64 PKCS#8, public keys as base64 X.509), with key ids and fingerprints. Run it with `java -Dloader.main=com.elepay.security.pqc.PqcKeyGenerator -cp app.jar org.springframework.boot.loader.launch.PropertiesLauncher`.
- Put private keys only in the secrets manager. Publish fingerprints out of band (runbook, auditor letter) as well as at `/v1/public/integrity/keys`.
- **In production, set `ELEPAY_INTEGRITY_TRUSTED_CHECKPOINT_KEYS` before go-live.** Production Compose requires this value. The checkpoint writer refuses unpinned keys or a non-hybrid signing suite in production; the verifier continues to support historical suites subject to policy. When you rotate the signing key, add the new fingerprint next to the old one. Keep the old one while old checkpoints must verify.

## Libraries and maturity

| Component | Library | Maturity |
| --- | --- | --- |
| ML-KEM-768, X25519 DHKEM, HKDF, AES-GCM | JDK 25 (SunJCE/SunEC; JEP 452, 496, 510) | Final JDK APIs |
| ML-DSA-65 with context strings, Ed25519 | BouncyCastle `bcprov-jdk18on` 1.87 | ML-DSA implements final FIPS 204. The JDK's own ML-DSA (JEP 497) has no context-string API, so it is not used here. |
| Composite signature format | IETF draft, not yet an RFC | **Not final.** The prefix and labels may change before publication. In that case a new suite id would be added; the existing one stays verifiable. BouncyCastle's composite classes track the draft and change between releases, so ELEPAY composes the primitives itself and pins the format with a stored vector. |
| Hybrid KEM combiner | ELEPAY composition of JDK primitives | Not a standardised combiner (X-Wing and the composite-KEM draft are still drafts). **Get an external cryptographic review before using it for regulated data.** |
| X25519MLKEM768 in TLS | `bctls-jdk18on` 1.87 (BCJSSE) | The group is widely deployed (draft-ietf-tls-ecdhe-mlkem). BCJSSE has far less field use than SunJSSE or OpenSSL, so keep the X25519 fallback until each peer is tested. |

## FIPS status

ML-KEM (FIPS 203), ML-DSA (FIPS 204), Ed25519 (FIPS 186-5), AES-GCM, SHA-2 and HKDF are FIPS-approved *algorithms*. But **no implementation used here is FIPS 140-3 validated**: OpenJDK's providers and the regular BouncyCastle jars have no CMVP certificate. X25519 is not an approved key-establishment scheme on its own. In the hybrid KEM, ML-KEM-768 supplies the approved component.

If FIPS validation becomes a requirement (for example a bank partner's condition), move to the separately certified `bc-fips` / `bctls-fips` line. Check that its current certificate covers ML-KEM and ML-DSA first.
