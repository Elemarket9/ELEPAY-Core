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
