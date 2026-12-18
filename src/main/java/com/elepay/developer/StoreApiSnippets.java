package com.elepay.developer;

import java.util.Locale;

/** Copyable examples for the current merchant API. Credentials are read on the store server only. */
final class StoreApiSnippets {
    private StoreApiSnippets() {}

    static DeveloperService.SdkSnippet generate(String action, String language) {
        String requested = action == null ? "" : action.toLowerCase(Locale.ROOT);
        String operation = switch (requested) {
            case "verify_payment", "create_refund", "register_webhook" -> requested;
            default -> "create_checkout";
        };
        String lang = "python".equalsIgnoreCase(language) ? "python" : "nodejs";
        String code = "register_webhook".equals(operation)
                ? """
                  # Sign in as an authorized merchant user and open Developer → Webhooks.
                  # Register your store's HTTPS receiver for checkout.paid and keep its signing secret server-side.
                  # Verify Elepay-Signature over the exact received body. Deduplicate by Elepay-Event-Id.
                  # Confirm the associated order and expected subtotal through the merchant API before fulfillment.
                  # Webhook setup is not authorized by a checkout API key.
                  """
                : "python".equals(lang) ? python(operation) : node(operation);
        return new DeveloperService.SdkSnippet("register_webhook".equals(operation) ? "text" : lang, operation, code);
    }

    private static String node(String operation) {
        String request = switch (operation) {
            case "verify_payment" -> """
                    const path = merchantPath + '/orders/' + segment('ELEPAY_ORDER_REFERENCE');
                    const result = await request('GET', path);
                    console.log(JSON.stringify(result, null, 2));
                    // Fulfill each order once, only after 'paid' and the subtotal matches local records.
                    """;
            case "create_refund" -> """
                    const path = merchantPath + '/checkouts/' + segment('ELEPAY_CHECKOUT_REFERENCE')
                      + '/allocations/' + segment('ELEPAY_ALLOCATION_LINE') + '/refunds';
                    const result = await request('POST', path, {
                      amount: amount(), reason: 'Customer returned goods'
                    }, env('ELEPAY_IDEMPOTENCY_KEY'));
                    console.log(JSON.stringify(result, null, 2));
                    // Check the returned state; a requested refund is not always complete.
                    """;
            default -> """
                    const result = await request('POST', merchantPath + '/checkouts', {
                      amount: amount(), orderReference: env('ELEPAY_ORDER_REFERENCE')
                    }, env('ELEPAY_IDEMPOTENCY_KEY'));
                    console.log(JSON.stringify({ reference: result.reference, payUrl: result.payUrl }, null, 2));
                    // Store the reference. Send the customer to payUrl, never to an unverified callback URL.
                    """;
        };
        return """
                // Node.js 20+. Run on your store server, never in the customer's browser.
                import { createHmac, randomUUID } from 'node:crypto';

                function env(name) {
                  const value = process.env[name];
                  if (!value) throw new Error(`Missing ${name}`);
                  return value;
                }
                const base = new URL(env('ELEPAY_BASE_URL'));
                if (base.protocol !== 'https:' || base.username || base.password || base.pathname !== '/' || base.search || base.hash)
                  throw new Error('ELEPAY_BASE_URL must be your HTTPS API origin.');
                const segment = name => encodeURIComponent(env(name));
                const merchantPath = '/v1/merchants/' + segment('ELEPAY_MERCHANT_ID');
                function amount() {
                  const value = Number(env('ELEPAY_AMOUNT_PESEWAS'));
                  if (!Number.isSafeInteger(value) || value <= 0) throw new Error('Use positive pesewas.');
                  return value;
                }
                async function request(method, path, payload, key) {
                  const headers = { 'Accept': 'application/json', 'X-Elepay-Api-Key': env('ELEPAY_API_KEY') };
                  let body;
                  if (method === 'POST') {
                    // Persist a separate key per order/refund and reuse it when retrying that operation.
                    body = JSON.stringify(payload);
                    const t = String(Math.floor(Date.now() / 1000));
                    const nonce = randomUUID();
                    const fields = [t, method, path, '', nonce, key, body];
                    const canonical = 'elepay-request:v2' + fields.map(v => ':' + Buffer.byteLength(v, 'utf8') + ':' + v).join('');
                    Object.assign(headers, {
                      'Content-Type': 'application/json', 'Idempotency-Key': key,
                      'X-Elepay-Timestamp': t, 'X-Elepay-Nonce': nonce, 'X-Elepay-Signature-Version': '2',
                      'X-Elepay-Signature': createHmac('sha256', env('ELEPAY_SIGNING_SECRET')).update(canonical).digest('hex')
                    });
                  }
                  const res = await fetch(new URL(path, base), {
                    method, headers, body, redirect: 'error', signal: AbortSignal.timeout(15000)
                  });
                  if (!res.ok) throw new Error(`ELEPAY returned HTTP ${res.status}`);
                  return res.json();
                }

                """ + request;
    }

    private static String python(String operation) {
        String request = switch (operation) {
            case "verify_payment" -> """
                    result = request("GET", merchant_path + "/orders/" + segment("ELEPAY_ORDER_REFERENCE"))
                    print(json.dumps(result, indent=2))
                    # Fulfill each order once, only after "paid" and the subtotal matches local records.
                    """;
            case "create_refund" -> """
                    path = merchant_path + "/checkouts/" + segment("ELEPAY_CHECKOUT_REFERENCE") + "/allocations/" + segment("ELEPAY_ALLOCATION_LINE") + "/refunds"
                    result = request("POST", path, {"amount": amount(), "reason": "Customer returned goods"}, env("ELEPAY_IDEMPOTENCY_KEY"))
                    print(json.dumps(result, indent=2))
                    # Check the returned state; a requested refund is not always complete.
                    """;
            default -> """
                    result = request("POST", merchant_path + "/checkouts",
                                     {"amount": amount(), "orderReference": env("ELEPAY_ORDER_REFERENCE")},
                                     env("ELEPAY_IDEMPOTENCY_KEY"))
                    print(json.dumps({"reference": result["reference"], "payUrl": result["payUrl"]}, indent=2))
                    # Store the reference, and send the customer to payUrl.
                    """;
        };
        return """
                # Python 3, standard library only. Run on your store server.
                import hashlib
                import hmac
                import json
                import os
                import time
                import uuid
                from urllib.error import HTTPError
                from urllib.parse import quote, urlsplit
                from urllib.request import HTTPRedirectHandler, Request, build_opener

                def env(name):
                    return os.environ[name]

                class NoRedirect(HTTPRedirectHandler):
                    def redirect_request(self, req, fp, code, msg, headers, newurl):
                        raise HTTPError(req.full_url, code, "ELEPAY redirect rejected", headers, fp)

                base = urlsplit(env("ELEPAY_BASE_URL"))
                if base.scheme != "https" or not base.hostname or base.username or base.password or base.path not in ("", "/") or base.query or base.fragment:
                    raise ValueError("ELEPAY_BASE_URL must be your HTTPS API origin.")
                origin = f"{base.scheme}://{base.netloc}"
                def segment(name):
                    return quote(env(name), safe="")

                merchant_path = "/v1/merchants/" + segment("ELEPAY_MERCHANT_ID")
                def amount():
                    value = int(env("ELEPAY_AMOUNT_PESEWAS"))
                    if value <= 0 or value > (2**53 - 1):
                        raise ValueError("Use positive pesewas.")
                    return value

                def request(method, path, payload=None, key=None):
                    headers = {"Accept": "application/json", "X-Elepay-Api-Key": env("ELEPAY_API_KEY")}
                    body = None
                    if method == "POST":
                        # Persist a key for the order/refund and reuse it across network retries.
                        body = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
                        t, nonce = str(int(time.time())), str(uuid.uuid4())
                        fields = [v.encode("utf-8") for v in (t, method, path, "", nonce, key)] + [body]
                        canonical = b"elepay-request:v2" + b"".join(b":" + str(len(v)).encode() + b":" + v for v in fields)
                        signature = hmac.new(env("ELEPAY_SIGNING_SECRET").encode("utf-8"), canonical, hashlib.sha256).hexdigest()
                        headers.update({"Content-Type": "application/json", "Idempotency-Key": key,
                                        "X-Elepay-Timestamp": t, "X-Elepay-Nonce": nonce,
                                        "X-Elepay-Signature-Version": "2", "X-Elepay-Signature": signature})
                    with build_opener(NoRedirect()).open(Request(origin + path, data=body, headers=headers, method=method), timeout=15) as response:
                        return json.load(response)

                """ + request;
    }
}
