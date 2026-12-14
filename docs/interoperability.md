# Interoperability

How ELEPAY connects to Ghana's shared payment infrastructure and to partner systems.
Gap review: "ELEPAY Interoperability Gap Review" (December 2026).

## GhIPSS Instant Pay (GIP)

| Setting | Env var | Default | Purpose |
| --- | --- | --- | --- |
| `elepay.rails.ghipss.enabled` | `ELEPAY_GHIPSS_ENABLED` | `false` | Turns the GhIPSS rail on |
| `elepay.rails.ghipss.wallet-institutions` | `ELEPAY_GHIPSS_WALLET_INSTITUTIONS` | empty | GhIPSS institution code per wallet network, `mtn=CODE,telecel=CODE,airteltigo=CODE` |
| `elepay.rails.ghipss.mobile-money-fallback` | `ELEPAY_GHIPSS_MOMO_FALLBACK` | `false` | Pay wallets through GhIPSS mobile money interoperability when the network's own adapter is not connected |
| `elepay.rails.ghipss.name-enquiry` | `ELEPAY_GHIPSS_NAME_ENQUIRY` | `true` | Check the registered account name before a payout |

- Bank payouts must name the receiving bank (its GhIPSS code) in `network`; payouts without one are refused.
- Every transfer carries `destinationInstitutionCode` and `destinationType` (`BANK` or `MOBILE_MONEY`).
- Refunds over GIP are credit transfers back to the paying account and institution.
- Name enquiry: response `00` = verified name, `14` / `25` = account not found, anything else = unavailable.

GhIPSS issues its message specifications to participants. Confirm endpoint paths and field names
(`/gip/v1/transfer`, `/gip/v1/name-enquiry`, `destinationInstitutionCode`, ...) during certification.

## GhQR

| Setting | Env var | Default |
| --- | --- | --- |
| `elepay.ghqr.scheme-id` | `ELEPAY_GHQR_SCHEME_ID` | `com.elepay` (only ELEPAY apps can pay) |
| `elepay.ghqr.merchant-city` | `ELEPAY_GHQR_MERCHANT_CITY` | `Accra` |
| `elepay.ghqr.mcc` | `ELEPAY_GHQR_MCC` | `5411` |

Set `scheme-id` to the identifier GhIPSS assigns so other banks' and wallets' apps can route ELEPAY GhQR
codes. Codes show the merchant's name, the payment reference (tag 62-05) and the terminal (tag 62-07).
At the POS, the code displayed is the one the rail generated; it is marked paid when the checkout settles.

## Partner formats (ISO 20022)

- `GET /v1/merchants/{merchantId}/statements/camt053?from=YYYY-MM-DD&to=YYYY-MM-DD`:
  camt.053.001.08 statement of the settled (available) balance, up to 93 days. Needs finance view access.
- `POST /v1/merchants/{merchantId}/payout-batches/pain001` (`Content-Type: application/xml`, `Idempotency-Key`):
  a pain.001 file becomes a payout batch with the same controls as JSON batches.
  - Bank: `CdtrAcct/Id/Othr/Id`, bank code in `CdtrAgt/FinInstnId/ClrSysMmbId/MmbId`.
  - Wallet: `CdtrAcct/Id/Othr/SchmeNm/Prtry` = `MSISDN`, phone in `Othr/Id`, network in `MmbId`.
  - `EndToEndId` is the payout reference; GHS only; `NbOfTxs` / `CtrlSum` must match; max 2 MB.

## Not yet built

ISO 20022 status and return messages (pacs.002, pacs.004), paying other providers' GhQR codes from the
ELEPAY wallet, and an open banking consent model (the BoG directive is still a draft).
