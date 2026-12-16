# Security keys for admin accounts

`ops_admin` and `finance_ops` staff can add a FIDO2 security key (for example a YubiKey) or a passkey on their phone or laptop. A key only works on the real ELEPAY domain, so a look-alike phishing page cannot use it, even if it captures the password and both codes.

## How it works

- **Optional by default.** Staff without a key sign in as before: password, email code, SMS code.
- **Required once added.** An account with at least one active key must also tap the key on every sign-in, after the codes. There is no skip; otherwise a phisher would simply skip it.
- **Mandatory mode.** With `ELEPAY_ADMIN_SECURITY_KEY_REQUIRED=true`, `ops_admin` and `finance_ops` rights are only placed in sessions that used a key or a recovery code. Staff without a key can still sign in and add one, but get no admin rights until they sign in again with it.
- **Recovery.**
  - Add a second (backup) key.
  - The first key comes with 10 one-time recovery codes. Each works once instead of the key, and they can be regenerated.
  - Another `ops_admin` can reset a colleague's keys from **Ops → Security**. You cannot reset your own keys.
- Adding the first key signs the account out everywhere, so every new session is key-protected.
- Key changes, recovery-code use and admin resets are written to the audit log.

## Staff: adding a key

1. Sign in, open **Ops → Security**, name the key and click **Add security key**, then touch the key.
2. Save the 10 recovery codes offline (print them or put them in a password manager), then sign in again.
3. Add a second key as a backup and keep it somewhere safe.

## Operators: configuration

| Variable | Example | Meaning |
| --- | --- | --- |
| `ELEPAY_SECURITY_KEY_RP_ID` | the console domain | Domain the keys are bound to: the console host or a parent domain. Empty keeps the feature off. Changing it later invalidates every registered key. |
| `ELEPAY_SECURITY_KEY_ORIGINS` | `https://` + the console domain | Exact https origin(s) of the ELEPAY console, comma-separated |
| `ELEPAY_SECURITY_KEY_RP_NAME` | `ELEPAY` | Name shown by the browser |
| `ELEPAY_ADMIN_SECURITY_KEY_REQUIRED` | `false` | `true` = keys mandatory for `ops_admin` / `finance_ops` |

In production, `ProductionSafetyCheck` refuses to start in these cases:
- the RP ID is `localhost`;
- an origin is not https, not on the RP domain, or has a path;
- mandatory mode is on without the feature configured.

Staff who sign in through the company identity provider (OIDC) manage MFA there instead.

## API

| Method | Path | Who |
| --- | --- | --- |
| POST | `/v1/auth/verify-security-key` | sign-in step after `/v1/auth/verify` returns `securityKeyRequired` |
| GET | `/v1/auth/security-keys` | signed-in user: status and keys |
| POST | `/v1/auth/security-keys/registration/options`, then `/v1/auth/security-keys/registration` | eligible user: add a key |
| DELETE | `/v1/auth/security-keys/{id}` | owner, from a key-verified session |
| POST | `/v1/auth/security-keys/recovery-codes` | owner, from a key-verified session |
| POST | `/v1/auth/admin/accounts/{id}/security-keys/reset` | another `ops_admin` |

## Integrity signing keys (audit checkpoints)

Not to be confused with staff security keys: audit checkpoints are signed by the application with a hybrid ML-DSA-65 + Ed25519 key. See [post-quantum.md](post-quantum.md) for details.

| Variable | Meaning |
| --- | --- |
| `ELEPAY_INTEGRITY_ED25519_KEY`, `ELEPAY_INTEGRITY_MLDSA65_KEY` | Private signing keys, base64 PKCS#8. Must be exactly Ed25519 and ML-DSA-65; other parameter sets are refused at startup. |
| `ELEPAY_INTEGRITY_TRUSTED_CHECKPOINT_KEYS` | Pinned public-key fingerprints (64 hex, comma-separated). **Required in production**: checkpoint verification does not trust keys stored in the database on their own (audit finding M4). |
| `ELEPAY_CRYPTO_DENIED_SUITES` | Retired algorithm suites that may no longer be used, not even to verify. |

`IntegrityKeys.main` prints a new key pair and its fingerprint. On rotation, pin the new fingerprint next to the old one.
## Master key ring and rotation

Everything ELEPAY encrypts at rest derives from a small set of versioned **root keys** (the master key ring,
`com.elepay.security.MasterKeyRing`). No feature uses a root key directly.

### How it works

- **Root keys.** Each is exactly 32 random bytes, configured as base64. Passphrases, short or padded keys, constant
  byte patterns and, in production, any value published in this repository are refused at start-up.
- **Per-purpose subkeys.** Each use gets its own key, `HKDF-SHA-256(root, info = "elepay/<purpose>/v1")`:
  `card-token` (card numbers in `card_token`), `card-fingerprint`, `card-pan` (issued cards), `card-cvk`,
  `network-token`, `kek-secrets` (API-key signing secrets, webhook secrets, DUKPT IPEKs, tap-tag keys) and
  `key-check`. A ciphertext for one purpose cannot be decrypted as another, and each purpose has its own AES-GCM
  nonce budget.
- **Self-describing ciphertext.** New values look like `ENC:v2:<keyId>:<purpose>:A256GCM:<base64>`. The header and a
  context such as the row's token or id are authenticated, so values cannot be swapped between rows, purposes or keys.
  Decryption picks the key named in the header.
- **Older data keeps working.** Values written before the ring existed (`v2:`/`v3:` card tokens, `ENC:v1:` envelopes,
  `v1:env:` issued-card numbers) are still read with whichever ring key they were written under. Unprefixed card rows
  from the earliest releases need `ELEPAY_VAULT_LEGACY_MASTER_KEY`, which must now be base64 of exactly 32 bytes (the
  old zero-padding of a text key is gone). For an old text key, supply base64 of its first 32 bytes, padded with zero
  bytes if it was shorter.
- **Key check values.** Each key id is recorded in `key_rotation_metadata` with a check value (an HMAC under the
  `key-check` subkey, never the key). In production, starting with a key id whose material differs from what was
  recorded is refused, because data under that id would become unreadable.

### Configuration

| Variable | Meaning |
| --- | --- |
| `ELEPAY_VAULT_MASTER_KEY` | Current root key, base64 of 32 random bytes (`openssl rand -base64 32`) |
| `ELEPAY_VAULT_MASTER_KEY_ID` | Its id, written into every new ciphertext. Default `mk-1` (the key from before the ring) |
| `ELEPAY_VAULT_PREVIOUS_MASTER_KEYS` | Decrypt-only keys, `id:base64,id:base64` |
| `ELEPAY_VAULT_MASTER_KEY_FILE`, `ELEPAY_VAULT_PREVIOUS_MASTER_KEYS_FILE` | Paths to mounted secret files with the same values |
| `ELEPAY_VAULT_REENCRYPTION_*` | Re-encryption job: `ENABLED`, `INTERVAL_MS`, `INITIAL_DELAY_MS`, `BATCH_SIZE`, `MAX_BATCHES` |

Environment variables leak through process listings, crash dumps and orchestration metadata. Prefer secret files
mounted read-only with mode `0400`; in production a key file readable by other users is refused. Spring's
`spring.config.import=configtree:/run/secrets/` also works: a file `elepay/vault/master-key` in that directory becomes
the property `elepay.vault.master-key`. Until `ProductionSafetyCheck` accepts `elepay.vault.master-key-file`, use
the configtree form in production, because that check still requires `elepay.vault.master-key` to be set.

A cloud KMS or HSM can hold the root keys later: implement `KmsSecretProvider.KeyManagementBackend.loadRing()` to
unwrap them at start-up and return a `MasterKeyRing`. Nothing else changes.

### Rotating the master key

1. Generate a new key: `openssl rand -base64 32`. Pick a new id, for example `mk-2026-12`. Never reuse an id.
2. **Stage the new key (decrypt-only).** Add it to the previous list and roll out:
   `ELEPAY_VAULT_PREVIOUS_MASTER_KEYS=mk-2026-12:<new>`. Every pod can now read data under the new key, but nothing
   is written with it yet. This step makes a rolling deployment safe.
3. **Switch.** Make the new key current and move the old key into the previous list, then roll out:
   `ELEPAY_VAULT_MASTER_KEY_ID=mk-2026-12`, `ELEPAY_VAULT_MASTER_KEY=<new>`,
   `ELEPAY_VAULT_PREVIOUS_MASTER_KEYS=mk-1:<old>`. New writes use the new key; old data stays readable.
4. The re-encryption job runs on one pod every 10 minutes by default. It rewrites rows still under an old key or format
   in batches of 200, one transaction per batch, locking only those rows. It is safe alongside traffic, and it is
   idempotent and resumable: a stopped run continues where it left off.
5. Watch progress. The gauges `elepay.vault.reencryption.remaining{target}` and `elepay.vault.rows{target,key}` and
   the log line `Master key ring: ... rows still to re-encrypt` show what is left. Rows that cannot be read under any
   configured key raise the `master_key_reencryption_unreadable` OpsQueue alert and are left untouched.
6. When every target reports zero remaining and no rows under the old id, remove the old key from
   `ELEPAY_VAULT_PREVIOUS_MASTER_KEYS` and redeploy. Then destroy every copy of it.

Card fingerprints are rewritten together with the card numbers. During the rotation, duplicate checks also try the
fingerprint under previous keys. Issued-card CVV2 values derive from the current key's `card-cvk` subkey. Values
issued under a previous key verify only while that key is still in the ring. Give the CVK its own HSM key before
issuing real cards.

`KeyRotationMonitor` also raises `kek_rotation_overdue` when the current key is more than 90 days old.
