# ELEPAY Native Mobile & Tablet Apps (React Native / Expo)

Four dedicated, live-API-backed Android & iOS apps sharing `@elepay/mobile-core`:

1. **`apps/restaurant-pos` (`gh.elepay.pos`)** — Restaurant POS Register & Floor Plan (tablet split-pane & phone): menu catalog, category filters, dine-in/takeaway/delivery orders, table assignment, Send to Kitchen (KDS), hold/recall carts, terminal/cashier PIN/shift management, Cash (with change calculation), MoMo Push, dynamic EMVCo GhQR, Card Checkout, and receipt preview.
2. **`apps/kitchen-kds` (`gh.elepay.kitchen`)** — Kitchen Display System (KDS) for landscape kitchen tablets: 6-digit merchant/pairing code onboarding, HMAC-SHA256 v2 signed device requests, station selection, offline-first ticket sync & action queue (`AsyncStorage`), live elapsed timers, urgency borders, keep-awake, and large touch bump controls.
3. **`apps/merchant-app` (`gh.elepay.merchant`)** — ELEPAY Merchant Owner App: live Available / Pending / Reserved balances, live sales feed with receipt & refund modal, instant MoMo/GhQR payment links with native share sheet + static Shop QR, and withdrawals to verified settlement destinations with payout history.

4. **`apps/waiter-app` (`gh.elepay.waiter`)** — branch-scoped waiter ordering, kitchen status, served confirmation and bill requests. Managers assign tables via `PUT /v1/restaurant/waiter/{merchant}/tables/{table}/branch` and provision the `waiter` merchant role with a branch. Use a valid identity-provider access token over HTTPS. Waiters do not receive payment collection permissions.

## Quick Start

```bash
cd apps
npm install
npm run typecheck
npm test
```

Start any app with Expo Go or an Android/iOS simulator:

```bash
npm run start:waiter    # Waiter
npm run start:pos       # Restaurant POS
npm run start:kds       # Kitchen Display (KDS)
npm run start:merchant  # ELEPAY Merchant App
```

The apps connect directly to live ELEPAY backend APIs (no client-side mock data).

### Production builds

Set the API address at build time; a fresh install starts with it and staff never have to type it:

```bash
EXPO_PUBLIC_ELEPAY_API_URL=https://<your-production-api-host> eas build --profile production
```

Release builds accept only `https://` server URLs (no embedded credentials, query string or fragment), so tokens,
cashier PINs and kitchen signing secrets never travel in clear text. Development builds (`__DEV__`) default to the
local emulator address and also allow plain `http://` to `localhost`, `127.0.0.1` or `10.0.2.2`.
If `EXPO_PUBLIC_ELEPAY_API_URL` is not set, release builds start with an empty server field. Point the Server URL on the sign-in/pairing screen to your local (`http://10.0.2.2:8080` on Android emulator, `http://localhost:8080` on iOS simulator) or staging/production ELEPAY API server.

### Payment methods at the till (admin switches)

The POS shows only the payment buttons the server allows (`GET /v1/pos/tenders/available`). Cash is always available.
Admins control the rest from the Ops dashboard, under **Payment switches**:

| Switch | Buttons | Production default |
|---|---|---|
| `pos-recorded-tenders`: Non-cash records at the till | Own MoMo, Ext POS, Ext Card, Bank (recorded only; ELEPAY never touches the money) | on |
| `pos-elepay-tenders`: ELEPAY payments at the till | Tap phone (see [docs/TAP_TO_PAY.md](../docs/TAP_TO_PAY.md)), ELEPAY MoMo, ELEPAY GhQR, ELEPAY Card / tap-to-pay (needs a payments licence) | off |

The server refuses a switched-off payment method (403 `tender_disabled`) even from an old app build, so the switches
are the real control. Turning a switch back on needs an ops admin other than the one who switched it off. Payments
already in flight can still be confirmed after a switch is turned off. If the till can't load the list, it offers cash only.
