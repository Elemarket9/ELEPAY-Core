# Provider-neutral managed card terminal
The integration boundary contains no provider dependency or merchant credentials. Direct card-terminal processing is unavailable in the packaged application until the release requirements below are met. Existing phone-to-tag checkout, online Card Checkout, and recording an external terminal payment remain separate.

## What is wired
- A bound, active till can prompt a server-side reader adapter for the outstanding GHS amount on a whole POS bill.
- The server creates and persists the attempt before contacting the adapter. The same request key reuses the original attempt, and the adapter must deduplicate prompts by that attempt ID. The amount comes from the order, not from the browser.
- On "Check reader payment", the server queries the adapter for provider-backed outcome. Pending and declines do not book revenue. Final capture evidence must match the stored sale ID, merchant, till, amount and currency. Capture records one externally settled tender against the bill; ELEPAY does not take custody or book a settlement to its own payment ledger.
- Where the bill changed before a confirmed capture could be recorded, stop and reconcile the provider payment; never charge again on a pending or ambiguous result.
- The web flow removes manual reader payload entry from its Card panel. Phone-on-sticker Tap to Pay and online Card Checkout are separate. The legacy manual NFC authorization and key-provisioning endpoints remain for sandbox testing only. Android/SoftPOS is not implemented.
- Without a configured adapter the reader button is unavailable. The runtime rejects managed reader operation in production, even if an adapter is supplied. The simulated reader exists only inside the test suite.

## Verify
From a local checkout, use Java 25, Maven, Node and a disposable PostgreSQL 18 database. Start local test services per the main README; point `ELEPAY_TEST_DB_URL`, `ELEPAY_TEST_DB_USER` and `ELEPAY_TEST_DB_PASSWORD` to that disposable database. Never use a merchant database.

```sh
mvn -B -Dtest=ManagedCardTerminalIT test
cd web && npm ci && npm run typecheck && npm test && npm run build
```

The HTTP integration test substitutes a reader inside the test process; it does not connect a terminal, public sandbox or network acquirer.

## What still gates a live pilot
1. Choose an acquiring provider with a supported, certified reader or SoftPOS setup for the merchant. Obtain its test terminal and the official in-person payment/status API. Implement a concrete adapter against those docs. Use the provider's terminal-bound opaque references; avoid collecting card or PIN data in ELEPAY.
2. Before enabling anywhere live, make the POS reserve the amount across competing tender, order-change and cancel paths; add an operator recovery workflow for pending, mismatched, disputed, voided and refunded attempts. Verify capture, provider settlement, and merchant statement reconciliation on authorized test hardware. Agree who owns payment/settlement responsibility before relying on the externally settled tender design.
3. Test physical approval and decline, reader disconnect and ambiguous outcome, merchant/till binding, duplicate taps, recovery, refunds and the actual Ghana merchant settlement route. Complete provider acceptance and applicable compliance review.
