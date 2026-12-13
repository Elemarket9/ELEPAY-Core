# Payment risk admission

Core wallet transfers, checkout payments and payout creation call the same admission policy before they post, reserve, or submit a payment. Only a rules decision of `ALLOW` admits an operation. An experimental model prediction is recorded with its model version and does not change the rules decision.

| Decision | HTTP payment result | Funds |
| --- | --- | --- |
| `ALLOW` | Continue with ordinary payment controls | Ordinary accounting applies |
| `REVIEW` | `409 risk_review_required` | Payment not started |
| `STEP_UP` | `409 risk_step_up_required` | Payment not started |
| `REJECT` | `risk_blocked` (403 for wallet transfers; 409 for checkout/payout) | Payment not started |

For HTTP denials the operations queue records a `payment_risk_denial` summary after payment rollback. Repeated decisions for the same actor and action are coalesced. Do not interpret that item as a debit, a reservation, an approval token, or a resumable payment. Closing the operations note and ordinary payout maker-checker approval do not override fraud admission. A payment-specific human approval and verified step-up continuation are not connected to these entry points; until then a non-allow decision stops payment rather than starting it without the control.

Unverified SIM evidence still results in review. The test artifact has explicit simulated evidence for the sandbox guide's two MTN MoMo fixtures; no production image contains this test provider. Real MoMo needs an independently trusted signal or a wired review workflow before release.

Before rollout, check that ordinary wallet, external checkout and payout scenarios still work. Verify that reviewed or verification-required payments create no new payment attempt or ledger entry. Run the experimental model in shadow mode until its precision, recall and false declines are measured on suitable labeled data.
