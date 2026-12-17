# One-order bank transfers (GHS)

Temporary bank transfer is an optional hosted-checkout method. One provider-issued account is tied to one checkout attempt and its exact GHS total. The buyer uses their own bank to send a transfer; ELEPAY does not create a bank account or ask for online banking credentials. This is not a reusable customer virtual account or manually recorded external POS tender.

## Hosted checkout API

- The public checkout view lists `bank` when the channel is available for that checkout.
- To begin, hosted checkout sends `{"method":"bank"}` to
  `POST /v1/public/checkouts/{reference}/pay` with the usual idempotency key.
- Continue to read `GET /v1/public/checkouts/{reference}/status` after a reload or a lost connection.
  When present, `bankInstructions` provides `bankName`, `accountName`, `accountNumber` and
  `expiresAt`. Use the response's `total` in minor units; show bank instructions as pending,
  not as a receipt. Never create a new account just to refresh status.
- Continue to treat the buyer return as navigation only; check the signed merchant webhook
  or the authenticated order API before fulfillment.

## Confirming an order

The checkout page displays authenticated provider-issued account instructions while the transfer is pending. A screenshot, transfer receipt, expiry timer, browser return or customer pressing “Check payment status” is not proof of payment. A trusted provider callback or a provider status query must confirm the matching receiving account/issued instruction, unique credit reference, amount and currency. The paid checkout, ledger and merchant event commit together. The merchant still verifies the order API or signed payment webhook before fulfillment. Buyer internet is not needed once their bank has accepted the transfer.

If an account instruction expires, the buyer should not send a new transfer to it. A transfer with a wrong amount/currency, an unexpected or late credit, or an ambiguous status must not mark the order paid. Use the partner's settlement/return process and reconcile against its statement. Do not move any merchant funds on a browser assertion. If a credit needs review, the old account
instructions are hidden and later deposits to that account are held for
reconciliation rather than triggering fulfillment.

## Production rollout

The method is hidden without an explicitly configured eligible collection partner. An outbound-only bank payout adapter is not a collection partner. Do not hardcode a provider, credentials or bank account numbers. Agree how the provider allocates and retires one-time accounts, how verified credits and late/incorrect funds are handled, and what settlement evidence is available. Verify callback signatures, idempotent provisioning/notification replay, status recovery and statement reconciliation in that partner's test environment before enabling for a pilot. Test fixtures do not issue real bank accounts or process live payments.
The default is `ELEPAY_TEMP_BANK_ACCOUNTS_ENABLED=false`. A partner must implement the temporary-account collection contract and be registered under the explicitly configured `ELEPAY_TEMP_BANK_ACCOUNTS_RAIL` before turning it on. Leave both settings at their defaults until the partner is ready.


The bank collection channel does not supply a verified ELEPAY payer phone. A
phone-bound checkout does not offer this method, and ELEPAY does not infer a
receipt SMS recipient from bank data. The merchant still receives the usual
confirmed checkout event.

The partner adapter implements `TemporaryBankAccountRail`. It must reuse the
ELEPAY charge reference for provisioning retries, lookups and notifications.
A bank account assignment is not a bank credit. Do not display a recycled
account number from the same adapter, and do not consider an unknown payment
unpaid just because the checkout or account window expired.

The receiving-account contract does not send payouts or return transfers.
Arrange bank transfer returns in the approved partner and operations workflow;
do not present a return as complete without partner evidence.
