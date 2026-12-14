# Payment risk admission

Wallet-funded and rail-funded checkouts call the checkout admission policy before creating a payment attempt, posting funds, or submitting to a rail. This change does not alter wallet transfers or payout maker-checker rules. Only a rules decision of `ALLOW` admits an operation. An experimental model prediction is recorded with its model version and does not change the rules decision.

| Decision | HTTP payment result | Funds |
| --- | --- | --- |
| `ALLOW` | Continue with ordinary payment controls | Ordinary accounting applies |
| `REVIEW` | `409 risk_review_required` | Payment not started |
| `STEP_UP` | `409 risk_step_up_required` | Payment not started |
| `REJECT` | `409 risk_blocked` | Payment not started |

For HTTP denials the operations queue records a `payment_risk_denial` summary after payment rollback. Repeated decisions for the same actor and action are coalesced. Do not interpret that item as a debit, a reservation, an approval token, or a resumable payment. Closing the operations note and ordinary payout maker-checker approval do not override fraud admission. A payment-specific human approval and verified step-up continuation are not connected to these entry points; until then a non-allow decision stops payment rather than starting it without the control.

Unverified SIM evidence still results in review. The test artifact supplies simulated evidence only for enumerated test numbers; the main application contains no test provider. Real MoMo remains blocked when there is no trusted SIM evidence. Wire the trusted signal or a verified review continuation before enabling live MoMo checkout.

Before rollout, check that ordinary wallet, external checkout and payout scenarios still work. Verify that reviewed or verification-required payments create no new payment attempt or ledger entry. Run the experimental model in shadow mode until its precision, recall and false declines are measured on suitable labeled data.
