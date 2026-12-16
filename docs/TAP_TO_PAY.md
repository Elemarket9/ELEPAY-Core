# Tap to pay by phone

The customer taps their **own phone** on an NFC tag at the till. The bill the cashier is showing opens in ELEPAY
checkout and they approve it with MoMo, GhQR, card or ELEPAY wallet. They need no card, no app and no account
(a wallet payment needs a wallet sign-in). This is separate from `/nfc-tap`, where a card terminal reads a contactless bank card.

## Set up a till

1. Pair the terminal, then choose **Tap tag → Set up tap to pay** on the web till (managers only).
2. On an Android phone in Chrome, choose **Write to NFC tag** and hold a blank NDEF tag (for example NTAG213) to the phone.
   Keep **Lock the tag** ticked. On another device, copy the address into an NFC writer app and lock the tag there.
3. Stick the tag on the till and tap it once. **Last tapped** updates when it works. Use an on-metal tag on a metal surface.

**Replace tag** issues a new address and the old tag stops working at once. **Switch off** stops the tag without a replacement.

## Take a payment

1. Ring up the order and choose **Tap phone → Ready to tap**.
2. The customer unlocks their phone and taps. The till changes to "Phone connected".
3. The customer approves, and the till shows the order paid.

A customer who taps before the bill is ready sees the shop's name and a waiting screen, and the bill appears by itself.
A phone without NFC can scan the code on the till, which opens the same checkout.

## API

| Call | Who | What |
|---|---|---|
| `GET /v1/pos/terminals/{id}/tap-point` | till staff | The till's tag address and when it was last tapped |
| `POST /v1/pos/terminals/{id}/tap-point` | manager | Issues a tag address and revokes the earlier one |
| `DELETE /v1/pos/terminals/{id}/tap-point` | manager | Switches the tag off |
| `POST /v1/pos/orders/{id}/tap` `{terminalId, splitKey?}` | till staff | Shows the bill on the tag. Safe to repeat |
| `GET /v1/pos/orders/{id}/tap` | till staff | `{waiting, tapped, expiresAt}` |
| `POST /v1/public/tap/{token}` | customer's phone | `READY` with a checkout reference, `WAITING`, or `UNAVAILABLE` |

## Controls

- **Ops → Settings → POS and kitchen → Tap to pay window**: how long a bill stays on the tag (180 seconds by default).
- It follows the existing `pos`, `pos-elepay-tenders` and `checkout` switches and the custody mode. It adds no new switch.

## Security

- The tag holds only a random public address: no amount, card, key or customer data. A tap moves no money.
- Orders are marked paid only from the ledger-backed checkout. Taps, scans and retries share one checkout.
- **The address can be copied.** Someone who copies it can open whatever bill that till is showing, and so see its
  contents or pay it. They cannot change it, redirect it or take money. Replace the tag if this matters, or move to
  signed tags (below).
- **An unlocked tag can be rewritten, and a sticker can be placed over it,** to send customers to a fake page. Lock
  every tag and check tills for stickers, as with printed QR codes.

## Not included

- Signed tags (NTAG 424 DNA), where each tap carries a one-time code, so a copied address is useless.
- Opening the bill in a native ELEPAY app. The bill opens in the phone's browser.
