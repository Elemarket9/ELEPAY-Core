# Staff roles

Each member of staff gets the role for their job. The rules live in one place, `identity/Duty.java`; the server enforces them, the console hides what a person cannot use, and **Staff** in the ops console lists them. Administrators give out roles there.

| Section | Role (`code`) | Does | Cannot |
| --- | --- | --- | --- |
| 1. Merchant Support and Partner Success | Merchant Support Officer (`onboarding_officer`) | Reviews merchants, enrols customers, checks settlement accounts, opens disputes | Move money |
| 2. Customer Service and Payer Support | Customer Service Agent (`support_agent`) | Finds a customer by full number, logs complaints, opens disputes, asks for a phone change or PIN reset | Approve anything; see company money |
| 2. Customer Service and Payer Support | Customer Service Supervisor (`support_supervisor`) | The same, approves phone changes and PIN resets asked for by others, decides complaints, edits help | Approve their own requests or other sections' |
| 3. Technical Support and Integration | Technical Support Engineer (`technical_ops`) | Sees merchants' keys and terminals, health, metrics, platform cells; asks for payment route changes | See merchants' balances, find customers, move money |
| 4. Payments, Settlement and Finance | Finance Officer (`finance_ops`) | Settlements, reconciliation, suspense, sweeps, trust account, disputes; asks for fee, payout, treasury, credit, FX, payroll and routing cost changes | Freeze accounts, change risk rules |
| 5. Risk, Fraud and Compliance | Risk and Compliance Officer (`risk_compliance`) | Freezes, compliance cases, KYC levels, audit log, complaints; customer and merchant support work; asks for risk, AML, KYC, wallet and agent changes | See company bank accounts, run settlements |
| 6. Complaints, Hardship and Disputes | Complaints and Disputes Officer (`disputes_officer`) | Works the complaints queue, hardship cases and disputes to a decision | Other finance work |
| 7. Self-Service | Help Centre Editor (`help_editor`) | Writes and publishes help answers | See merchants or customers |
| Internal Audit | Auditor (`auditor`) | Sees finance, risk, settings, approvals, complaints and the audit log | Change anything, even if given another role |
| Management | Operations Administrator (`ops_admin`) | Approves other sections' requests, gives out roles, remaining settings | Approve their own requests |
| Management | Main Administrator (`main_admin`) | One person. Adds and removes administrators, switches payment custody on | |

## Self-service (Tier 0)

`/help` is public: answers staff have published, a search box, and whether each payment service is working. Status comes from the live connections and off switches, so nobody has to update it; "having problems" means recent calls are failing. It never names a connection. The starting answers are drafts (V110): check each one and publish it under **Help Centre**. There is no chatbot: it needs a provider of your choice. Contact details come from `VITE_SUPPORT_EMAIL` and `VITE_SUPPORT_URL`.

Rules the server keeps:

- Whoever asks for a change can never approve it.
- Once a main administrator exists, only they can add or remove an operations administrator. Otherwise an administrator could create a second one and approve their own requests.
- An auditor holds no other role.
- The older `ops` role mixes every department. Accounts that have it keep it, but it can no longer be given out; move those people to a department role.
- Every customer lookup is recorded in the audit log.

With an external identity provider, put the same codes in the `roles` claim. The rules about who may hold which role are then the provider's to keep, except that an auditor is refused every change either way.
