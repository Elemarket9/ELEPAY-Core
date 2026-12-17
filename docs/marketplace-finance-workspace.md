# Marketplace Finance workspace

This workspace is selected by the account's existing `marketplace` type. Ordinary merchants and restaurant staff retain their existing workspaces. It does not introduce a new merchant or user role, change payment permissions, or move money.

| Screen | Existing data used | Boundary |
| --- | --- | --- |
| Overview | Marketplace balances | Totals are for the platform account, not its sellers. |
| Subaccounts | Marketplace-linked seller list; directory lookup by known external seller ID | The list shows relationship status. Lookup can report destination readiness; it never displays bank details or implies payout approval. |
| Split transactions | Up to 50 collector checkouts and checkout detail by reference | Shows allocation descriptions and amounts scoped to the checkout. Existing response does not identify the recipient merchant, so do not infer or group by seller. |
| Settlements | Marketplace-owned settlement batches | Not a report of individual sellers' settlements. |
| Payouts | Recent payouts issued by the marketplace account | Not seller withdrawal histories; no new payout or approval control. |
| Refunds | Refunds associated with marketplace activity | Read-only; no refund creation. |
| Reconciliation | Original allocation amounts compared with the checkout subtotal | Not a bank or acquirer statement match; those remain part of the Ops workflow. |

Existing marketplace payment actions remain in a separate **Payment tools** area, with the same custody and server authorization checks. The workspace does not use Ops APIs, act as a linked seller, or display recipient account details.

A marketplace can place a seller-facing **My Earnings** view in its own seller portal. That requires seller-scoped reports or explicitly approved integration access, not just a linked seller record. A future finance drill-down should use a dedicated, scoped recipient identity projection instead of guessing a seller from allocation text.
