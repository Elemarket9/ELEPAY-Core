# Tap to pay by phone

The customer taps their **own phone** on an NFC tag at the till. The bill the cashier is showing opens in ELEPAY
checkout and they approve it with MoMo, GhQR, card or ELEPAY wallet. They need no card, no app and no account
(a wallet payment needs a wallet sign-in). This does not read a bank card. Direct contactless card acceptance needs a provider-managed reader and is not enabled for live payments. See [Managed card terminals](MANAGED_CARD_TERMINALS.md).

## Set up a till

1. Pair the terminal, then choose **Tap tag → Set up tap to pay** on the web till (managers only).
2. Use a signed tag. Copy the address and the signing key. The key is shown once and stored encrypted.
3. Fit the programmed tag and tap it once. **Last tapped** updates after a fresh valid tap.

**Replace tag** revokes the earlier tag. **Switch off** stops the tag without a replacement. In production
plain NFC tags cannot open a checkout or be newly issued. Standalone checkout QR remains available; use it while
replacing a plain tag. Plain tags are supported only by test or sandbox builds.

### Program the signed tag

The tag must be an **NXP NTAG 424 DNA**. A phone browser cannot program one: ask the tag supplier to do it, or use a
desktop NFC writer with NXP's tools. Send the key by a private channel and give these settings:

| Setting | Value |
|---|---|
| NDEF address | The address as shown, with its zeros |
| Secure Dynamic Messaging | On, ASCII |
| UID mirror | Plain, at the zeros after `u=` |
| Read counter mirror | Plain, at the zeros after `c=` |
| SDMMAC and SDMMACInput offset | Both at the zeros after `m=` (the same position) |
| SDMFileRead key | Key 1, set to the signing key |
| Key 0 (master) | Changed from the factory zeros to a random key the supplier keeps |
| File write access | Key 0 only |
| Read access | Free |

Leaving key 0 at its factory value lets anyone reprogram the tag. Tap once after fitting to check it.

## Take a payment

1. Ring up the order and choose **Tap phone → Ready to tap**.
2. The customer unlocks their phone and taps. The till changes to "Phone connected".
3. The customer approves, and the till shows the order paid.

A customer who taps before the bill is ready sees the shop's name and a waiting screen, and the bill appears by itself.
A phone without NFC can scan the code on the till, which opens the same checkout. On the web or Android POS, choose **Show checkout QR without NFC** to show a checkout without arming a tag. This works for the selected bill or sub-bill and does not initiate a charge.

## API

| Call | Who | What |
|---|---|---|
| `GET /v1/pos/terminals/{id}/tap-point` | till staff | The till's tag address and when it was last tapped |
| `POST /v1/pos/terminals/{id}/tap-point` | manager | Issues a tag address and revokes the earlier one. Send `{"signed": true}` in production. The key is returned once. |
| `DELETE /v1/pos/terminals/{id}/tap-point` | manager | Switches the tag off |
| `POST /v1/pos/orders/{id}/tap` `{terminalId, splitKey?}` | till staff | Shows the bill on the tag. Safe to repeat |
| `GET /v1/pos/orders/{id}/tap` | till staff | `{waiting, tapped, expiresAt}` |
| `POST /v1/public/tap/{token}` | customer's phone | `READY` with a checkout reference, `WAITING`, or `UNAVAILABLE`. A signed tag needs `{uid, counter, mac}`, or the `pass` from that tap; otherwise `409 tap_again` |

## Controls

- **Ops → Settings → POS and kitchen → Tap to pay window**: how long a bill stays on the tag (180 seconds by default).
- It follows the existing `pos`, `pos-elepay-tenders` and `checkout` switches and the custody mode. It adds no new switch.

## Security

- The tag holds only a random public address: no amount, card, key or customer data. A tap moves no money.
- Orders are marked paid only from the ledger-backed checkout. Taps, scans and retries share one checkout.
- **A plain tag's address can be copied.** Someone who copies it can open whatever bill that till is showing, and so see its
  contents or pay it. They cannot change it, redirect it or take money. Use a signed tag where
  this matters: each tap is accepted once and opens one bill only.
- **An unlocked tag can be rewritten, and a sticker can be placed over it,** to send customers to a fake page. Lock
  every tag and check tills for stickers, as with printed QR codes. Signing does not stop a sticker placed over the tag.

## Not included

- Programming signed tags from the ELEPAY screens.
- Opening the bill in a native ELEPAY app. The bill opens in the phone's browser.

## Deployment logging

The reference nginx config logs tap requests without the tag token or signed proof. Configure the CDN and any
other proxy used in deployment to redact query strings and tag paths too. The phone removes proof fields from the
address after reading them; the server marks checkout lookup and issuance responses as non-cacheable. Signed
tags prove the tag was read, not that the sticker is physically attached to the correct till: inspect the physical till.
