# Return the buyer to their store order

In **Developer → Checkout Return**, a merchant administrator enters the exact
HTTPS hostname (for example, `shop.example.com`) and a path such as
`/order/{orderReference}`. Add the displayed DNS TXT record and select **Verify
domain**. One exact hostname is active per merchant. Changing the hostname or
disabling the setting removes the return from existing links; changes to the
path apply only to newly created checkouts.

Create a checkout with the store's existing order reference:
`POST /v1/merchants/{merchantId}/checkouts`, body
`{"amount":12000,"orderReference":"1042"}` (amounts are in minor units).
Save the returned checkout reference with the order, and send the buyer to
the returned ELEPAY `payUrl`. The store's own order access controls still
apply. A failed or pending attempt can return to that same order; a confirmed
payment shows the ELEPAY receipt and then returns automatically when online. If no
verified return was configured at checkout creation, the customer stays on
ELEPAY. The return URL never includes a payment status or an API credential.

## Show fresh status on the store page

Your **store backend**, not the browser, calls
`GET /v1/merchants/{merchantId}/orders/{orderReference}` with a scoped API key.
The page can offer Refresh or poll your own backend with bounded backoff while
processing. Do not cache a pending response or ship an order because a buyer
landed on the page. Only mark paid from the authenticated API, or the signature-
verified `checkout.paid` webhook. Match the checkout reference against the order
and deduplicate webhook IDs. If the webhook is late, read the order API or
catch up through the merchant events cursor; don't start a second charge on
a pending order.

A phone can go offline after initiating payment. An authenticated provider
callback or ELEPAY's independent provider status query can confirm the charge
without any browser return. If the provider cannot confirm, the order is still
pending; do not assume a debit succeeded. Connected rails and real merchant
credentials are needed before a live payment can be confirmed.

## Payment confirmation SMS

When enabled in production, ELEPAY queues a transactional receipt only after
payment and its ledger entry commit. Mobile money uses the successful
attempt's phone; wallet uses the customer's enrolled number; card receipts
require a checkout-bound payer phone. ELEPAY cannot send a buyer SMS without
an eligible number. The SMS relay must support stable idempotency keys for
retries. A relay acceptance is not a handset delivery confirmation: if the
phone is powered off or has no signal, the carrier may deliver after it
reconnects. See [configuration](configuration.md) for the SMS settings.
