# ELEPAY Security, CI/CD, and Human Operations Handover

This handbook is written for a human engineering team. The product is a strict fintech modular monolith; no AI dependency, deploy-vendor dependency, named marketplace, or hardcoded business configuration is required.

## Fintech boundary

Retain ledger, wallets, domestic collections/payouts, multi-merchant financial allocation, escrow, settlement, reconciliation, FX conversion into domestic Ghana merchant settlement, lending, virtual cards, bill-payment integration boundaries, POS financial evidence, fraud, KYC/AML, security, developer APIs and merchant financial dashboards.
Do not reintroduce obsolete E-Levy charging, fake agency submissions, or foreign-beneficiary remittances. Merchant tools were restored Nov 23 2026; gift cards and store credit must not hold live customer value until BoG confirms the e-money position.
International card acceptance and FX conversion are within scope; **international payouts / remittance remain excluded**.

## Reproducible verification

Required: Java 25 LTS, Maven 3.9+, PostgreSQL 18, Flyway, Redis 7+, Node.js 22, npm, Docker.

```bash
python3 scripts/verify_fintech_scope.py
mvn -B clean verify
(cd web && npm ci --no-audit --no-fund && npm run typecheck && npm test && npm run build)
(cd web && npm audit --audit-level=high)
# Load NVD_API_KEY securely before running the OWASP check:
mvn -B -Psecurity-scan -DskipTests verify -DnvdApiKey="$NVD_API_KEY"
docker build -t elepay-core:verification .
```

Use an isolated PostgreSQL test database or Testcontainers. Never test against live payment rails or production customer data. Source lint is supplemental, not proof of deployment correctness. Persist exact commit SHA, test logs, migration results, security scan output and SBOM as CI evidence.

## Secrets and legacy card tokens

Production uses externally supplied secrets only. Required examples include ELEPAY_VAULT_MASTER_KEY (32 random bytes, encoded as documented), ELEPAY_INTEGRITY_MAC_KEY, OIDC signing material and explicitly contracted provider credentials. Rotate secrets according to policy and after suspected exposure. Use TLS, least-privilege database roles, scoped partner/API credentials and authenticated administrative endpoints.

The former legacy PAN decryption fallback was committed to Git history in earlier releases and therefore should be treated as publicly exposed. Current source **does not** silently fall back to that key. The optional ELEPAY_VAULT_LEGACY_MASTER_KEY must be loaded only from a restricted secret manager for a controlled, audited historical-card migration.

Before migration, take an encrypted database backup and verify restoration. Enumerate legacy ciphertext, execute the existing v2 authenticated-encryption migration in a restricted environment, verify counts and card ownership, then remove the legacy secret. Coordinate with the card processor about revoking/reissuing or re-tokenizing affected historic cards. Deleting the key from current source does not remove exposure from Git history. Never log PANs, CVVs or the legacy key.

## No fabricated financial or government evidence

Browser-only fake recharge, bill payment, savings movement, card issuance, card freeze, fabricated receipt hash, agent-float transfer and hardcoded healthy rails are prohibited. Displays must show authoritative server state or a clear unavailable status; never claim a transaction, compliance filing or operational health check was successful without evidence.

Official NIA, GRA, live bank, MoMo and card-network integrations are NOT YET VERIFIED/CONNECTED. Test fixtures in src/test are not live partners. GRA integration NOT IMPLEMENTED: manual submission required. E-Levy repealed April 2025: historical audit data only.

## Staff access

Production refuses to start unless administrators must use security keys (`ELEPAY_ADMIN_SECURITY_KEY_REQUIRED=true`, the default) and `ELEPAY_SECURITY_KEY_RP_ID` and `ELEPAY_SECURITY_KEY_ORIGINS` are set; it also refuses a relaxed step-up check or a staff-role cooling period under 24 hours. Staff tokens are checked against the stored account on every request, sensitive staff actions need a security-key sign-in from the last 5 minutes (403 `fresh_security_key_required`), and privileged role grants and admin key resets need a second administrator. The cache of stored roles is per server (at most 30 seconds), so on several servers a removed role can still work for up to that long; suspend the account as well when it matters. Details: `docs/staff-roles.md`.

## CI/CD operations and escalation

The sole workflow is .github/workflows/sandbox.yml. Third-party GitHub Actions are pinned to inspected commit SHAs; update pins deliberately with a signed/reviewed dependency-change record. The backend runs clean Maven verification with PostgreSQL 18; frontend runs TypeScript, Vitest and Vite build; security runs OWASP Dependency-Check, npm audit and TruffleHog; container runs non-root and packages the verified code.

GitHub Actions NVD_API_KEY must be provided as an Actions secret where required for the vulnerability feed. Do not weaken scanners or skip finance tests to manufacture a passing status.

On 2026-11-23, the GitHub Actions workflows failed in seconds **before any runner was assigned**: runner_name was empty, the jobs had zero steps, and GitHub returned no usable logs. This is not a Java compiler diagnosis. The account owner must inspect the run annotation and account/org Actions billing, spending limits, runner availability, GitHub-hosted runner policies, and workflow permissions. Repository commits cannot force GitHub to supply runners.

Only call the exact commit GREEN once all backend, frontend, security and container jobs actually execute and pass. If a job has no steps, escalate runner/account execution first. If tests run and fail, record the command, failing test, environment and reproducible evidence before any merge.

## Flyway and financial state safety

Past migrations stay immutable. Future schema cleanup uses new versions and must be rehearsed against a restored PostgreSQL 18 database. Existing merchant accounting, posted financial transactions, refunds, reversals and audit references must remain intact. Retained retail legacy tables are archived evidence, not active application capabilities.

Financial guarantees—double-entry accounting, immutable journal postings, idempotency, authorization, reconciled provider callbacks, validated domestic recipients, reversals and audit integrity—are implementation invariants, not free-form editable settings. Keep business limits validated, versioned and human-readable. Production releases require independent human review of financial and security changes.

## Zero trust internal links and token signing (FIX 7, FIX 8)

No hop trusts the network it runs on. `ZeroTrustTransportCheck` runs with the production profile, like
`ProductionSafetyCheck`, and refuses to start when any of these is missing:

- **PostgreSQL**: `ELEPAY_DB_SSL_MODE=verify-full` (the prod default), no weaker `sslmode`, `ssl=false` or
  `sslfactory` in `ELEPAY_DB_URL` / the replica URL (the URL overrides the driver property), and the live session
  must show `pg_stat_ssl.ssl = true`. Point `ELEPAY_DB_SSL_ROOT_CERT` (or `sslrootcert=` in the URL) at the internal CA.
  `deploy/postgres/pg_hba.conf` accepts TCP clients over `hostssl` only and the server allows TLS 1.3 only.
- **Redis**: `ELEPAY_REDIS_SSL_ENABLED=true` and no `redis://` URL. The compose file runs Redis TLS-only with client
  certificates and gives the app a PEM SSL bundle (`elepayredis`) holding the CA and the app's client certificate.
- **Custodian Bank host-to-host** (when enabled): mutual TLS 1.3 from `ELEPAY_CUSTODIAN_H2H_TLS_KEY_STORE` /
  `_TRUST_STORE` (PKCS12; the trust store holds only the bank's CA), optional SPKI pins
  (`ELEPAY_CUSTODIAN_H2H_TLS_SPKI_PINS`, base64 SHA-256 of a leaf or intermediate key; keep a backup pin), and
  `ELEPAY_CUSTODIAN_H2H_RESPONSE_SIGNING_SECRET`. Every bank response must carry `X-Custodian-Timestamp` and
  `X-Custodian-Signature` = hex HMAC-SHA256 over `timestamp.status.method.path.idempotencyKey.rawBody`, within
  `ELEPAY_CUSTODIAN_H2H_RESPONSE_MAX_SKEW_SECONDS` (300). An unsigned, wrong or stale response turns a disbursement
  into `UNKNOWN` (reconcile before any retry) and fails a balance sync; a SETTLED body alone is never trusted.
  Agree this response scheme with the bank before go-live.
- **Native sign-in tokens**: ES256 (P-256) with a `kid`, from `ELEPAY_AUTH_TOKEN_SIGNING_KEY` (base64 PKCS#8 DER,
  injected by the secrets manager) or `ELEPAY_AUTH_TOKEN_SIGNING_KEY_PATH` (a secrets mount such as `/run/secrets/...`,
  never a key file on disk). Production never signs with a throwaway key. Public keys are published at
  `/.well-known/jwks.json` (also `/v1/public/auth/jwks.json`).

Generate a token key: `openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 | openssl pkcs8 -topk8 -nocrypt -outform DER | base64 -w0`.

**Rotating the token key**: set the old key (private PKCS#8, or its public key PEM) as `ELEPAY_AUTH_TOKEN_PREVIOUS_KEY`,
the new key as `ELEPAY_AUTH_TOKEN_SIGNING_KEY`, roll out, wait at least one token lifetime
(`ELEPAY_AUTH_JWT_TTL_SECONDS`, 1 hour), then remove the previous key. The decoder picks the key by `kid` and accepts only
the algorithm that key is bound to.

**Leaving HS256**: legacy tokens signed with `ELEPAY_AUTH_JWT_SECRET` are refused in production unless
`ELEPAY_AUTH_HS256_ACCEPT_UNTIL` names an ISO-8601 instant at most 7 days ahead. For the cut-over, set it to about one
token lifetime after the deploy, then back to `off`, and retire the shared secret.

**Post-quantum hooks**: outbound TLS contexts come from `TransportSecurityContextFactory` (one bean replaces the JDK
TLS 1.3 default, e.g. with an X25519MLKEM768 hybrid provider), and token signers from `TokenSignerFactory` beans keyed
by JWS algorithm name, so `ML-DSA-65` can be added and selected with `ELEPAY_AUTH_TOKEN_ALGORITHM`.
