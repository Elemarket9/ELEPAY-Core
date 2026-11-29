# ELEPAY POS + KDS: non-custodial launch

ELEPAY launches as restaurant software. Restaurants take cash or use their **own** MoMo merchant number,
card machine, other terminal or bank account. ELEPAY records each sale and its reference, and never
collects, holds, settles or pays out restaurant money. Everything custodial (ELEPAY rails, checkout,
wallets, ledger balances, settlement, payouts) stays in the codebase, switched off until ELEPAY holds a
Bank of Ghana PSP (Enhanced) licence.

## Run it

```bash
SPRING_PROFILES_ACTIVE=prod,pos-saas
```

`pos-saas` must come after `prod`. It switches on POS, waiter ordering, tables, KDS, receipts, inventory
and reporting. It also pins every custodial module off. No DUKPT card key (`ELEPAY_POS_DUKPT_BDK`) is
needed, because ELEPAY does not read cards itself in this mode.

## Custody mode

| Setting | Effect |
| --- | --- |
| `elepay.payments.custody-mode` / `ELEPAY_PAYMENT_CUSTODY_MODE` | `NON_CUSTODIAL` or `CUSTODIAL`. Production defaults to `NON_CUSTODIAL`. Development and tests default to `CUSTODIAL` so the licensed code paths stay tested. A missing value in code fails closed to `NON_CUSTODIAL`. |
| Per-merchant pin (`PUT /v1/ops/merchants/{id}/custody-mode`, ops admin) | In a custodial deployment, a merchant is custodial unless pinned `NON_CUSTODIAL`. A merchant can be pinned `CUSTODIAL` only when the deployment itself is custodial. A reason is required and every change is audited. |

When a merchant is non-custodial (or the whole deployment is):

- **Tenders.** POS accepts `CASH`, `BANK_TRANSFER`, `EXTERNAL_MOMO`, `EXTERNAL_CARD` and `EXTERNAL_POS`.
  Every non-cash tender needs the processor's reference (MoMo transaction ID, card slip number, bank
  reference), and a reference can't be reused for the same merchant. `MOMO`, `CARD`, `GHQR`, `WALLET`,
  digital checkout, tap-to-pay and DUKPT provisioning return `422 custodial_mode_required`.
  `GET /v1/pos/payment-options` tells the apps which tenders to show, and the web and mobile POS hide the
  rest.
- **Checkout.** No ELEPAY checkout can be created for, or allocate funds to, a non-custodial merchant.
- **Offline card sales** (store-and-forward) are refused. Sales stored earlier are held in the queue and
  never credited to a merchant ledger balance. They post only if the merchant later becomes custodial.
- **Kill switches** (non-custodial deployment): checkout, card and MTN switches, wallet, USSD, mandates, FX,
  lending, virtual cards, bill payments and agent banking all report off and can't be re-enabled.
  Collections and payouts are refused on every rail; refunds of past payments stay open.
- **Startup guards.** `NonCustodialSafetyCheck` refuses to start if wallet, FX, USSD, mandates or dormant
  modules are on. `ProductionSafetyCheck` requires the DUKPT key only in custodial mode.

## Traction and reconciliation

- `GET /v1/pos/reports/traction?merchantId=&branchId=&from=&to=` (merchant) and
  `GET /v1/ops/traction?from=&to=` (operations, platform-wide) report the following:
  - recorded GMV, payment and paid-order counts, average order value
  - the cash, own-rail and ELEPAY-collected split
  - the share of own-rail value carrying a reference
  - reconciled days and matched share
  - active merchants, branches and terminals
  - a monthly series and kitchen ticket timing

  Each report includes a disclosure that the figures are recorded GMV which ELEPAY did not hold.
- `POST /v1/pos/reconciliations` is the restaurant's end-of-day declaration: counted cash, MoMo statement,
  card batch and bank statement totals, per tender. ELEPAY stores the per-tender variance and marks the
  day `MATCHED` or `VARIANCE` (with an optional tolerance). Any recorded tender that isn't declared counts
  as zero. Resubmitting the same day creates a new revision. A day is reconciled either for the whole
  business or branch by branch, never both. `GET /v1/pos/reconciliations` lists them.

Present these figures as "GMV recorded through ELEPAY POS", not as funds processed by ELEPAY.

## Turning custody on (after the licence)

1. Set `ELEPAY_PAYMENT_CUSTODY_MODE=CUSTODIAL`, run without `pos-saas` (or override its pins), and provide
   the DUKPT key and rail credentials. The production safety checks will require them.
2. Before the flip, pin existing restaurants `NON_CUSTODIAL`. Then move them one at a time to `CUSTODIAL`
   as each signs an ELEPAY merchant agreement. Their funds must sit in segregated settlement accounts
   (BoG Notice BG/GOV/SEC/2026/43).
3. Recorded history and traction carry over unchanged.
