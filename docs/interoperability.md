# Payment interoperability

No payment network is preselected. Install an adapter implementing PaymentRail, configure its network codes and verify end-to-end behavior before enabling a payment method. A phone prefix alone is insufficient for routing.

## GhQR

| Setting | Env var | Default |
| --- | --- | --- |
| `elepay.ghqr.scheme-id` | `ELEPAY_GHQR_SCHEME_ID` | `com.elepay` (only ELEPAY apps can pay) |
| `elepay.ghqr.merchant-city` | `ELEPAY_GHQR_MERCHANT_CITY` | `Accra` |
| `elepay.ghqr.mcc` | `ELEPAY_GHQR_MCC` | `5411` |

Set `scheme-id` to the identifier assigned by the scheme so other banks' and wallets' apps can route ELEPAY GhQR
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
