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

## Business settings (ops console, not the environment)

Tax bands, KYC limits, loyalty rates, risk thresholds and batch limits are business decisions, so they are **not** environment variables. Operations administrators manage them in the console under **Settings**:

1. An `ops_admin` proposes a new value with a reason. It is checked at once (format, ranges and rules that span settings, such as loyalty thresholds rising from Silver to Platinum), so a bad value never reaches the approver.
2. A **different** `ops_admin` approves it, under Settings or in the Maker-Checker queue. Only then does it take effect. If the setting changed in the meantime, the approval is refused and the change must be proposed again.
3. Every change is versioned and kept in an append-only history (old value, new value, maker, checker, reason) and in the audit log. All replicas use the new value within `elepay.platform-settings.refresh-ms` (default 10 seconds).

The code holds each default; nothing is stored until someone changes it. Amounts are in pesewas.

| Area | Setting | Default |
| --- | --- | --- |
| Payroll (Ghana) | `payroll.gh.paye_bands`: GRA monthly bands as `width:rateBps`, last band `*` | `49000:0,11000:500,13000:1000,316667:1750,1600000:2500,3052000:3000,*:3500` |
| Payroll (Ghana) | `payroll.gh.ssnit_tier1_employer_bps`, `payroll.gh.ssnit_tier2_employee_bps`, `payroll.gh.tier3_tax_exempt_max_bps` | `1350`, `550`, `1650` |
| KYC limits (enterprise accounts) | `enterprise.tier_limits.tier{1,2,3}`: `maxBalance,daily,monthly,perTransaction` for new enterprises | `100000,100000,1000000,100000` · `1000000,500000,5000000,500000` · `5000000,2000000,20000000,2000000` |
| KYC limits (enterprise withdrawals) | `enterprise.payout.tier{1,2,3}_daily_limit` | `100000`, `500000`, `1000000` |
| KYC limits (customers) | `limits.personalized.tier{1,2,3}`: `baseDaily,ceilingDaily,basePerTxn` (the ceiling is the regulatory cap) | `30000,100000,10000` · `200000,500000,100000` · `1000000,2000000,500000` |
| Loyalty | `loyalty.earn_pesewas_per_point`, `loyalty.pesewas_per_redeemed_point` | `1000`, `10` |
| Loyalty | `loyalty.{silver,gold,platinum}.min_lifetime_points` (strictly rising) | `500`, `2000`, `5000` |
| Loyalty | `loyalty.{silver,gold,platinum}.multiplier_pct` (Bronze is 100; not falling) | `125`, `150`, `200` |
| Risk | `risk.merchant.surge.{critical,moderate}_factor`, `…_min_volume` | `5.0`, `3.0`; `100000`, `50000` |
| Risk | `risk.mule.funnel.{min_in_degree,max_out_degree,min_outflow}` | `4`, `2`, `50000` |
| Payouts | `payouts.max_batch_size` (JSON batches and pain.001 files) | `500` |

API: `GET /v1/ops/settings` lists every setting with its current value, default, version and any pending change; `POST /v1/ops/settings/{key}/changes` `{value, reason}` proposes; `GET /v1/ops/settings/{key}/history`. Approval uses `/v1/ops/maker-checker/proposals/{id}/approve`.

To add a setting, declare a `SettingDefinition` in the owning module and register it through a `SettingDefinitions` bean; it then appears in the console automatically.

What stays in the environment: credentials, partner endpoints, timeouts, pools and other infrastructure. The allowlisted hosts for each payment rail (MTN, Telecel, AirtelTigo, GhIPSS) and signature clock-skew windows stay in code on purpose: they are security controls, so neither a configuration change nor a console change may move them.

Production deployment: build with `docker build --build-arg VITE_OIDC_ISSUER=… --build-arg VITE_OIDC_CLIENT_ID=… -t elepay .`. Run at least two replicas behind TLS against one PostgreSQL primary. The outbox dispatcher, webhook sender, rail recovery and settlement jobs are safe to run on every replica because they claim rows with `SKIP LOCKED` and post idempotently.
