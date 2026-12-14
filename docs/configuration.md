# ELEPAY configuration

| Variable | Purpose |
| --- | --- |
| `SPRING_PROFILES_ACTIVE` | `prod` in production. `sandbox,dev` enables simulated rails, the simulated FX partner and development tokens, and must never run with real money. |
| `ELEPAY_DB_URL`, `ELEPAY_DB_USER`, `ELEPAY_DB_PASSWORD` | PostgreSQL 18. Flyway migrates on start (`ELEPAY_FLYWAY_MODE=migrate`). In production the app connects as the least-privilege `elepay_app` role and only validates; migrations run in the one-shot `elepay-migrate` service as `elepay_migrator` (`ELEPAY_FLYWAY_PASSWORD`). See `deploy/postgres/README.md`. |
| `ELEPAY_OIDC_ISSUER` | OIDC issuer for user tokens (prod). Tokens carry `sub` and a `roles` claim (`ops`, `ops_admin`); Keycloak `realm_access.roles` is also read. |
| `ELEPAY_BIND_ADDRESS` | Listen address (prod profile listens on 0.0.0.0 behind a TLS ingress). |
| `ELEPAY_MANAGEMENT_PORT` | Internal port for `/actuator/health` and `/actuator/prometheus` (prod, default 9090). Do not expose it publicly. |
| `ELEPAY_PUBLIC_BASE_URL` | Base URL used in payment links and QR payloads. |
| `ELEPAY_OUTBOX_ENABLED` | Outbox dispatcher and webhook sender (default true). |
| `ELEPAY_USSD_SECRET` | Shared secret of the connected USSD gateway (generic protocol). USSD stays disabled when unset. |
| `elepay.fees.customer.{wallet,momo,card}-{bps,fixed}` | Customer fees per payment method (default 0). Merchant fees are agreed per merchant at review. |
| `elepay.recipient-lookup.{ttl-seconds,per-minute,per-day,misses-per-hour}` | Name confirmation lifetime and lookup limits (300, 10, 100, 10). |
| `elepay.rails.recovery-ms`, `elepay.checkout.job-ms` | Rail status recovery and settlement/expiry job intervals. |
| `VITE_OIDC_ISSUER`, `VITE_OIDC_CLIENT_ID` | Docker build arguments for the web app's OIDC sign-in (authorization code with PKCE). |

## Business and regulatory settings

Defaults are the values in force when the code was written. Change them in configuration when a regulator or the business changes them; no release is needed. Malformed values stop the app at startup instead of computing wrong amounts. Amounts are in pesewas.

| Property | Default | Purpose |
| --- | --- | --- |
| `elepay.payroll.gh.paye-bands` | `49000:0,11000:500,13000:1000,316667:1750,1600000:2500,3052000:3000,*:3500` | GRA monthly PAYE bands as `width:rateBps`, lowest first; the last band must be `*` (no upper bound). |
| `elepay.payroll.gh.ssnit-tier1-employer-bps`, `…ssnit-tier2-employee-bps` | `1350`, `550` | SSNIT Tier 1 (employer) and Tier 2 (employee) rates on basic salary. |
| `elepay.payroll.gh.tier3-tax-exempt-max-bps` | `1650` | Tax-exempt cap on voluntary Tier 3 contributions. |
| `elepay.enterprise.tier-limits.tier{1,2,3}` | `100000,100000,1000000,100000` · `1000000,500000,5000000,500000` · `5000000,2000000,20000000,2000000` | Starting limits for new enterprise-managed accounts: `maxBalance,daily,monthly,perTransaction`. |
| `elepay.limits.personalized.tier{1,2,3}` | `30000,100000,10000` · `200000,500000,100000` · `1000000,2000000,500000` | Personalized customer limits: `baseDaily,ceilingDaily,basePerTxn`. The ceiling is the regulatory cap no risk score can exceed. |
| `elepay.enterprise.payout.tier{1,2,3}-daily-limit-pesewas` | `100000`, `500000`, `1000000` | Enterprise withdrawal compliance daily limits (existing setting). |
| `elepay.loyalty.earn-pesewas-per-point`, `elepay.loyalty.pesewas-per-redeemed-point` | `1000`, `10` | Spend per base point (GHS 10) and value of a redeemed point (GHS 0.10). |
| `elepay.loyalty.{silver,gold,platinum}.min-lifetime-points` | `500`, `2000`, `5000` | Lifetime points needed for each tier (strictly increasing). |
| `elepay.loyalty.{silver,gold,platinum}.multiplier-pct` | `125`, `150`, `200` | Points multiplier per tier in percent (Bronze is 100). |
| `elepay.payouts.max-batch-size` | `500` | Payouts per batch, for JSON batches and pain.001 files alike. |
| `elepay.checkout.max-allocations` | `50` | Allocations per checkout. |
| `elepay.risk.merchant.surge.{critical,moderate}-factor` | `5.0`, `3.0` | 24h volume against the 30-day daily average that scores as a critical or moderate surge. |
| `elepay.risk.merchant.surge.{critical,moderate}-min-volume` | `100000`, `50000` | Minimum 24h volume before a surge counts. |
| `elepay.risk.mule.funnel.{min-in-degree,max-out-degree,min-outflow-minor-units}` | `4`, `2`, `50000` | Funnel pattern: many senders consolidating into few recipients. |

Values deliberately kept in code: the allowlisted hosts for each payment rail (MTN, Telecel, AirtelTigo, GhIPSS). They stop a configuration change from redirecting payment traffic to another host; the base URL itself is configurable within that allowlist. Signature clock-skew windows and similar security tolerances also stay in code.

Production deployment: build with `docker build --build-arg VITE_OIDC_ISSUER=… --build-arg VITE_OIDC_CLIENT_ID=… -t elepay .`. Run at least two replicas behind TLS against one PostgreSQL primary. The outbox dispatcher, webhook sender, rail recovery and settlement jobs are safe to run on every replica because they claim rows with `SKIP LOCKED` and post idempotently.
