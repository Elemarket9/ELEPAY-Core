# ELEPAY configuration

| Variable | Purpose |
| --- | --- |
| `SPRING_PROFILES_ACTIVE` | `prod` in production. The packaged application refuses `sandbox`, `dev` and `test`: simulated networks and development tokens exist only on the test classpath (see [sandbox](sandbox.md)). |
| `ELEPAY_DB_URL`, `ELEPAY_DB_USER`, `ELEPAY_DB_PASSWORD` | PostgreSQL 18. Flyway migrates on start (`ELEPAY_FLYWAY_MODE=migrate`). In production the app connects as the least-privilege `elepay_app` role and only validates; migrations run in the one-shot `elepay-migrate` service as `elepay_migrator` (`ELEPAY_FLYWAY_PASSWORD`). See `deploy/postgres/README.md`. |
| `ELEPAY_OIDC_ISSUER` | OIDC issuer for user tokens (prod). Tokens carry `sub` and a `roles` claim (see [staff roles](staff-roles.md)); Keycloak `realm_access.roles` is also read. |
| `ELEPAY_BIND_ADDRESS` | Listen address (prod profile listens on 0.0.0.0 behind a TLS ingress). |
| `ELEPAY_MANAGEMENT_PORT` | Internal port for `/actuator/health` and `/actuator/prometheus` (prod, default 9090). Do not expose it publicly. |
| `ELEPAY_PUBLIC_BASE_URL` | Required, with no default. The public https address, used in payment links, receipts, QR codes, tap to pay tags and developer samples. |
| `ELEPAY_OUTBOX_ENABLED` | Outbox dispatcher and webhook sender (default true). |
| `ELEPAY_USSD_SECRET` | Shared secret of the connected USSD gateway (generic protocol). USSD stays disabled when unset. |
| `ELEPAY_FIRST_ADMIN_EMAIL` | First install only. Once an account with this email has signed up and verified it, the account gets `ops_admin` and `main_admin`, recorded as a `bootstrap` grant by `deployment:first-admin-email`. The setting is ignored for good as soon as any administrator exists, so it cannot add a second one; you can remove it after the first start. |
| `ELEPAY_STAFF_ROLE_COOLING_HOURS` | Hours before a newly granted staff role can make or check approvals (default 72). Production refuses to start below 24. Local and sandbox runs, which move no real money, use 0 under the `dev` profile. |
| `elepay.recipient-lookup.{ttl-seconds,per-minute,per-day,misses-per-hour}` | Name confirmation lifetime and lookup limits (300, 10, 100, 10). |
| `elepay.rails.recovery-ms`, `elepay.checkout.job-ms` | Rail status recovery and settlement/expiry job intervals. |
| `VITE_OIDC_ISSUER`, `VITE_OIDC_CLIENT_ID` | Docker build arguments for the web app's OIDC sign-in (authorization code with PKCE). |

## Partner addresses

ELEPAY has no built-in address for any partner or for itself. An enabled connection does not start without its address,
and each address must be https and its host must also be listed in `ELEPAY_PARTNER_EGRESS_HOSTS`. Two settings have to
agree, so one wrong or tampered address cannot redirect money or customer data.

| Variable | Needed when |
| --- | --- |
| `ELEPAY_PARTNER_EGRESS_HOSTS` | Any address below is set. Comma-separated host names, without `https://` |
| `ELEPAY_MOMO_NETWORKS` | Comma-separated network codes. Empty by default. Only installed adapters can process payments. |
| `ELEPAY_CUSTODIAN_H2H_BASE_URL` | The custodian bank connection is enabled |
| `ELEPAY_SMS_API_URL`, `ELEPAY_EMAIL_API_URL` | Full endpoint for each verification channel set to `webhook`. |
| `ELEPAY_CUSTODIAN_TRUST_RAILS` | Additional verified rail codes to include in trust accounting. Sandbox balances are excluded in production. |

These stay in the deployment's settings, not the ops console, so a console account cannot redirect payments.

### Checkout payment receipt SMS

Set `ELEPAY_CHECKOUT_RECEIPT_SMS_ENABLED=true` only after configuring the production authenticated
HTTPS SMS webhook (`ELEPAY_SMS_PROVIDER=webhook`, `ELEPAY_SMS_API_URL`, `ELEPAY_SMS_API_KEY`, and an
approved `ELEPAY_SMS_SENDER_ID`). The relay must treat the `Idempotency-Key` header as a durable
deduplication key for at least 24 hours, including requests whose response was lost. A 2xx means
the relay accepted the message, not that the customer handset has received it. ELEPAY retries
relay failures for up to 24 hours and erases the queued recipient and message after acceptance or expiry.

A receipt is queued only with a committed, successful checkout. It uses the successful MoMo attempt's
number, the wallet customer's registered number, or a card checkout's merchant-bound phone if the
successful attempt supplied the same number. No receipt is sent if a trusted number is unavailable.
Pending, declined, unmatched and synthetic sandbox payments do not send a success SMS. This setting
defaults to off and does not enable any live payment rail.

## Business settings (ops console, not the environment)

Tax bands, KYC limits, loyalty rates, risk thresholds and batch limits are business decisions, so they are **not** environment variables. Departments manage them in the console under **Settings**:

1. The department that owns the setting, or an `ops_admin`, proposes a new value with a reason (see [staff roles](staff-roles.md)). It is checked at once (format, ranges and rules that span settings, such as loyalty thresholds rising from Silver to Platinum), so a bad value never reaches the approver.
2. A **different** `ops_admin` approves it, under Settings or in the Maker-Checker queue. Only then does it take effect. If the setting changed in the meantime, the approval is refused and the change must be proposed again.
3. Every change is versioned and kept in an append-only history (old value, new value, maker, checker, reason) and in the audit log. All replicas use the new value within `elepay.platform-settings.refresh-ms` (default 10 seconds).

The code holds each default; nothing is stored until someone changes it. Amounts are in pesewas. The console lists every setting with its description, allowed range and history; about 170 are managed this way:

| Area in the console | What it covers |
| --- | --- |
| Customer fees, Checkout | Customer fees per payment method; allocations per checkout, largest checkout, link and till payment windows, seller reserve cap, delivery auto-confirm and settlement delay |
| Routing and treasury | Routing limits and revenue sweep buffer |
| Payroll (Ghana) | GRA PAYE bands, SSNIT rates, Tier 3 tax-exempt cap |
| KYC limits (customers / enterprise accounts / enterprise withdrawals), Wallets, Agents | Tier baselines and regulatory ceilings, enterprise starting and withdrawal limits, platform wallet caps and top-up limit, agent per-transaction and daily limits |
| Payouts | Batch size, platform payout ceilings and auto-freeze, large-payout approval threshold, settlement overdue days |
| AML monitoring, AML structuring, Name screening, Record retention, Compliance alerts | Dormancy, velocity spike, rapid pass-through, monitoring floor; structuring threshold, window and band; PEP and sanctions match scores; retention months; alert exposure and score levels |
| Risk (merchants, account takeover, SIM swap, mule accounts, transaction rules, velocity) | Refund and dispute rates and tier scores, volume surge, takeover scores, SIM-swap windows and amounts, drain and funnel thresholds, rule points, velocity scores and per-window limits |
| Credit, Lending | Underwriting minimums, advance size and factor rate, earned-wage access; scorecard bands, approval shares, grace and default days |
| FX | Hedging targets, rate outlier tolerance, quote age and rate validity |
| Loyalty, POS and kitchen | Earn and redeem rates, tiers; cash-up tolerance and back-dating, receipt footers |

Values tied to each other are checked together when proposed: critical levels must stay above high ones, Gold above Silver, the grace period below the default point, and so on.

API: `GET /v1/ops/settings` lists every setting with its current value, default, version and any pending change; `POST /v1/ops/settings/{key}/changes` `{value, reason}` proposes; `GET /v1/ops/settings/{key}/history`. Approval uses `/v1/ops/maker-checker/proposals/{id}/approve`.

To add a setting, declare a `SettingDefinition` in the owning module and register it through a `SettingDefinitions` bean; it then appears in the console automatically.

Network permissions, credentials, endpoint settings and timeouts are deployment-specific.

Production deployment: build with `docker build --build-arg VITE_OIDC_ISSUER=… --build-arg VITE_OIDC_CLIENT_ID=… -t elepay .`. Run at least two replicas behind TLS against one PostgreSQL primary. The outbox dispatcher, webhook sender, rail recovery and settlement jobs are safe to run on every replica because they claim rows with `SKIP LOCKED` and post idempotently.

## Payment limits and extra checks (ops console)

Risk and Compliance proposes these under **Settings > Risk: payment limits**, and an administrator approves. Going over a limit refuses the payment and tells the payer which limit it was.

| Who | Hour | Day | Week |
| --- | --- | --- | --- |
| One wallet customer | 10 payments, GHS 5,000 | 30, GHS 20,000 | 100, GHS 100,000 |
| One merchant paying out (a batch counts as one) | 30, GHS 50,000 | 100, GHS 200,000 | 500, GHS 1,000,000 |
| One payer at one merchant's checkout | 25, GHS 20,000 | 100, GHS 100,000 | 500, GHS 500,000 |

These are the defaults. Payouts a second person has approved are not held to the merchant limits.

**Extra check.** When the rules ask for more verification, for example at or above `risk.rules.high_value_amount` (GHS 2,000), the payer gets an SMS code naming the amount. The API answers `403 verification_required` with `check` and a masked `phone`. The client posts the code to `POST /v1/payment-checks/{check}/confirm` and repeats the same request, same `Idempotency-Key`, with the header `X-Elepay-Check: {check}`. A check works once, for exactly that payment, for 10 minutes: three tries, five codes an hour. The web app and merchant app do this already.

No code is asked for when the payer is already checked another way: mobile money, card and GhQR checkouts (approved with their network or bank), USSD (PIN), API keys, automatic payouts, approved payouts, and staff who sign in through a company identity provider. `risk.extra_check.enabled` turns it off. It needs working SMS delivery.

Every stopped payment and extra check is recorded with its reason. Support sees them under **Customer Support** and **Merchant Controls** (`GET /v1/ops/payment-stops`).

## Payment routes (ops console)

**Payment Routes** in the ops console decides which installed connection carries each mobile money network, and cards, bank transfers and GhQR. `technical_ops` (or an administrator) proposes a route, a different person who is an `ops_admin` approves it, and every version is kept.

- A new payment uses the main connection. It uses the backup when the main one is down, not installed, or cannot do that operation (for example payouts).
- "Down" is measured per replica from recent calls (`elepay.rails.health.*`). If both are down, the main one is tried.
- The choice is made once, before anything is sent. A payment already sent stays on its connection and is confirmed there, because sending it again could charge or pay twice. Refunds go back over the original connection.
- With no route, or with the route switched off, a payment uses the connection named after its network. To stop a kind of payment, use Kill Switches instead.
- The off switches follow the kind of payment, whatever the connection is called.
- The expected cost is used for fee estimates only; it does not charge anyone.
- Connections included in trust accounting still have to be listed in `ELEPAY_CUSTODIAN_TRUST_RAILS`.

API: `GET /v1/ops/payment-routes`, `POST /v1/ops/payment-routes/changes`, `GET /v1/ops/payment-routes/{channel}/{network}/history`. The old `rail_route_config` table is no longer read.

## Provider setup

ELEPAY does not depend on, prefer or ship any mobile money network or payment company. The mobile money network list starts empty. Each enabled code must identify a registered payment adapter that supports the requested operation. Checkout and POS query availability before showing networks. The test profile supplies isolated fixtures.

The two mobile money switches in the Ops console (payments in, payouts) apply to every connected network, whatever it is called. The startup check reads every `elepay.rails.<name>.*` address and test-mode setting the same way, so a new network needs no change to either.

### Online cards

Online card acceptance is off by default. Leave `ELEPAY_CARD_ENABLED=false` until ELEPAY has a contracted acquirer and the authorized deployment has passed that acquirer's end-to-end checks. The production Compose file passes these optional settings to the Core service:

| Variable | Purpose |
| --- | --- |
| `ELEPAY_CARD_ENABLED` | Explicit opt-in; defaults to `false`. |
| `ELEPAY_CARD_MODE` | Use `live` in production. Simulated authorization belongs to the local test harness only. |
| `ELEPAY_CARD_ACQUIRER_URL`, `ELEPAY_CARD_ACQUIRER_ID` | The selected acquirer's HTTPS API base URL and issued merchant/acquirer account identifier. |
| `ELEPAY_CARD_ACQUIRER_SECRET`, `ELEPAY_CARD_WEBHOOK_SECRET` | The selected acquirer's API credential and callback signing secret. Inject these from your deployment secret manager; never commit them. |

Card routing, the card payment kill switch, and custody controls are unchanged by configuring the adapter.

Verification supports SMS and email webhooks. Logging is restricted to non-production profiles. For push notifications, supply one Spring bean implementing `PushService.Transport`. Without a transport, no message is marked as delivered.

Migration V108 disables example routes, products, institutions and student records by their original IDs. Review any deployments that reused those IDs before upgrading. It also freezes the original unreconciled sample trust account. Configure and reconcile a real account before authorizing payouts. Existing payment and ledger records remain unchanged.

## Internal TLS and token signing keys

Production refuses to start without these (see [security operations](security-operations.md#zero-trust-internal-links-and-token-signing-fix-7-fix-8)).
Development and tests keep `prefer`, plain Redis and a throwaway token key.

| Variable | Purpose |
| --- | --- |
| `ELEPAY_DB_SSL_MODE`, `ELEPAY_DB_SSL_ROOT_CERT` | PostgreSQL TLS. Production default and requirement: `verify-full`, with the internal CA as root certificate. |
| `ELEPAY_REDIS_SSL_ENABLED` | Redis over TLS (production default `true`). Trust and client certificates come from a Spring SSL bundle (`SPRING_DATA_REDIS_SSL_BUNDLE`, `SPRING_SSL_BUNDLE_PEM_<NAME>_*`). |
| `ELEPAY_TLS_DIR` | Host directory with the internal CA and service certificates, mounted read-only by `deploy/docker-compose.prod.yml`. |
| `ELEPAY_CUSTODIAN_H2H_TLS_KEY_STORE`, `..._KEY_STORE_PASSWORD`, `..._TRUST_STORE`, `..._TRUST_STORE_PASSWORD` | Mutual TLS 1.3 to the custodian bank (PKCS12; `..._TYPE` to change). Required when the connection is enabled in production. |
| `ELEPAY_CUSTODIAN_H2H_TLS_SPKI_PINS` | Optional comma-separated base64 SHA-256 SPKI pins for the bank's certificate chain. |
| `ELEPAY_CUSTODIAN_H2H_RESPONSE_SIGNING_SECRET`, `..._RESPONSE_MAX_SKEW_SECONDS` | Secret the bank signs responses with (32+ characters) and the accepted clock skew (300 s). |
| `ELEPAY_AUTH_TOKEN_SIGNING_KEY` or `ELEPAY_AUTH_TOKEN_SIGNING_KEY_PATH` | ES256 private key (base64 PKCS#8 DER or PEM) for native sign-in tokens. `ELEPAY_AUTH_TOKEN_KEY_ID` overrides the derived `kid`. |
| `ELEPAY_AUTH_TOKEN_PREVIOUS_KEY` (`_PATH`, `_KEY_ID`, `_ALGORITHM`) | The previous key, still accepted during a rotation. |
| `ELEPAY_AUTH_TOKEN_ALGORITHM` | `ES256` (default). Another value needs a matching `TokenSignerFactory`. |
| `ELEPAY_AUTH_HS256_ACCEPT_UNTIL` | Legacy HS256 transition window: an ISO-8601 instant (at most 7 days ahead in production) or `off` (production default). |
