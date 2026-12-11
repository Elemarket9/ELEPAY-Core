# Ghana Card claims in ELEPAY Core

The first slice stores immutable, **unfunded** domestic GHS intents keyed by merchant and
client reference. Exact retries return the same claim; a changed amount, expiry,
key version, or recipient tag is rejected. New intents require an active merchant.
The merchant module’s eligibility check holds a shared lock until commit,
so admission and suspension are ordered. An exact replay can return a previously
recorded intent after expiry or suspension; it cannot create a new intent or move
funds. No public or partner route is exposed.
An intent does not reserve or move money and cannot be shown as ready to claim.

The next internal slice is opt-in using `elepay.claims.holds-enabled=true` in a
sandbox or test profile only. It reserves exact pesewas in a dedicated merchant
claim bucket, separate from ordinary payout and checkout reservations. The
existing Core ledger posts the hold and its exact reversal on expiry; hold and
release records are append-only. There is no automated expiry worker yet, and
the service cannot send a payout. Reconcile the open holds against the claim
bucket before enabling any caller. Before any production use, extend merchant
statement and custody reporting to include the dedicated claim bucket.


| Core component | Role in the eventual flow |
| --- | --- |
| Merchant API and scoped credentials | Authenticate the sending merchant. Add claim-specific scopes rather than allowing public searches. |
| `GhanaCardVerificationService` | Existing customer KYC, not a claim verifier. It requires a customer UUID and stores raw identity data. Keep it out of the new claim path. |
| `Ledger` and `Payouts` | Core remains the only ledger. Reuse the reservation and rail pipeline, transferring the existing hold into the authorized payout atomically rather than reserving twice. |
| `MerchantPayouts` | Existing authorization and destination policies are not a substitute for claim authorization. Never map a caller-supplied name to the existing confirmed-name shortcut. |
| `PaymentRail` and `RailTransactions` | Recover the original payout after an ambiguous result. An accepted request, generic submission, or missing status is not proof of credit. |

Before wiring endpoints: bind identity and destination-account ownership evidence to
the same authorized partner, exact claim and destination. Derive versioned keyed
recipient tags in a trusted identity boundary, never store or log the raw ID in
Core's claim records, and define retention/key rotation before production. Set bounded claim lifetimes from configuration before enabling
intake, and authenticate merchant and partner access independently of any claim
reference or tag. Under
one transaction lock, consume the one-time authorization and bind one Core payout
to the original claim. Dispatch only after commit. Confirm **Paid** only with
authenticated, correlated recipient-credit evidence; keep uncertain attempts
pending reconciliation and handle expiry and confirmed returns through the same
ledger. The recipient claims with a partner, not through a public Core account.

Cutover evidence: successful credit, wrong identity, wrong destination, concurrent
or retried redemption, expiry, an ambiguous rail response followed by recovery,
and exact ledger reconciliation. Run the replacement with synthetic identities
and funds first. Keep the IPN demo live until the replacement is verified.
