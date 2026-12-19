import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { api, ApiError } from "./api";
import { safeRedirectUrl } from "./Checkout";
import { kitchenClient } from "./kds/device";
import { formatPayrollPayoutError } from "./MerchantTools";
import { buildPosOrderPayload, ORDER_TYPES, parseHeldCartPayload } from "./pos/posHelpers";

const src = (rel: string) => readFileSync(resolve(import.meta.dirname, rel), "utf8");

describe("Stress-test remediation regressions (WEB-1..WEB-7)", () => {
  const originalFetch = globalThis.fetch;

  beforeEach(() => {
    const store = new Map<string, string>();
    vi.stubGlobal("sessionStorage", {
      getItem: (k: string) => store.get(k) ?? null,
      setItem: (k: string, v: string) => store.set(k, v),
      removeItem: (k: string) => store.delete(k),
      clear: () => store.clear(),
    });
  });

  afterEach(() => {
    vi.stubGlobal("fetch", originalFetch);
    vi.unstubAllGlobals();
  });

  it("WEB-1: preserveAuthOn401 keeps merchant session tokens intact on cashier PIN 401, while normal 401 clears them", async () => {
    const header = btoa(JSON.stringify({ alg: "HS256" }));
    const payload = btoa(JSON.stringify({ sub: "merchant-owner", exp: Math.floor(Date.now() / 1000) + 3600 }));
    const jwt = `${header}.${payload}.sig`;
    sessionStorage.setItem("elepay.nativeToken", jwt);
    sessionStorage.setItem("elepay.authUser", JSON.stringify({ id: "u1", fullName: "Owner" }));
    sessionStorage.setItem("elepay.devToken", "dev-tok");

    vi.stubGlobal(
      "fetch",
      vi.fn().mockImplementation(() => Promise.resolve(new Response("", { status: 401, statusText: "Unauthorized" }))),
    );

    await expect(
      api("/v1/pos/cashiers/auth", {
        preserveAuthOn401: true,
        body: { merchantId: "m1", badgeNumber: "B-001", pin: "0000" },
      }),
    ).rejects.toBeInstanceOf(ApiError);

    expect(sessionStorage.getItem("elepay.nativeToken")).toBe(jwt);
    expect(sessionStorage.getItem("elepay.authUser")).not.toBeNull();
    expect(sessionStorage.getItem("elepay.devToken")).toBe("dev-tok");

    // Standard authenticated call without preserveAuthOn401 still clears stale tokens on 401.
    await expect(api("/v1/merchants")).rejects.toBeInstanceOf(ApiError);
    expect(sessionStorage.getItem("elepay.nativeToken")).toBeNull();
    expect(sessionStorage.getItem("elepay.authUser")).toBeNull();
    expect(sessionStorage.getItem("elepay.devToken")).toBeNull();

    // Verify PosTerminalBar passes preserveAuthOn401: true
    expect(src("pos/PosTerminalBar.tsx")).toContain("preserveAuthOn401: true");
  });

  it("WEB-2: formatPayrollPayoutError never claims staff were not paid once a payout batch was submitted", () => {
    const postBatchErr = formatPayrollPayoutError("PB-20261212-001", "payout_batch_incomplete");
    expect(postBatchErr).toContain("PB-20261212-001");
    expect(postBatchErr).toContain("submitted to ELEPAY Payouts");
    expect(postBatchErr).not.toContain("Staff were not paid");

    const preBatchErr = formatPayrollPayoutError(null, "Insufficient balance");
    expect(preBatchErr).toBe("Staff were not paid: Insufficient balance");
  });

  it("WEB-3: POS counter orders default to STANDARD and legacy RETAIL held carts normalize to STANDARD", () => {
    expect(ORDER_TYPES[0].value).toBe("STANDARD");
    const payload = buildPosOrderPayload({
      merchantId: "m-1",
      terminalId: null,
      cashierId: null,
      orderType: "STANDARD",
      lines: [{ variantId: "v-1", label: "Water", unitPricePesewas: 500, qty: 1, seatNumber: null }],
      discountPesewas: 0,
      taxPesewas: 0,
    });
    expect(payload.orderType).toBe("STANDARD");

    const legacyHeld = parseHeldCartPayload(JSON.stringify({ items: [], orderType: "RETAIL" }));
    expect(legacyHeld?.orderType).toBe("STANDARD");
    const defaultHeld = parseHeldCartPayload(JSON.stringify({ items: [] }));
    expect(defaultHeld?.orderType).toBe("STANDARD");
  });

  it("WEB-4: MerchantDashboard keys PosRegister by merchant.id so switching merchants resets state cleanly", () => {
    expect(src("Merchant.tsx")).toContain("<PosRegister key={merchant.id} merchant={merchant} />");
  });

  it("WEB-5: CustomersAndLoyalty and InvoicesAndQuotes guard against double-submit with busy state and stable idempotency keys", () => {
    const tools = src("MerchantTools.tsx");
    expect(tools).toContain("paymentSending.current");
    expect(tools).toContain("readPendingInvoicePayment");
    expect(tools).toContain("idempotencyKey: attempt.key");
    expect(tools).toContain("actionKeyRef");
    // CustomersAndLoyalty should not mint a brand-new key inline on each purchase/redeem click
    expect(tools).not.toContain("/purchases`, { body: { amountPesewas: amount }, idempotencyKey: newKey() }");
    expect(tools).not.toContain("/redeem`, { body: { points }, idempotencyKey: newKey() }");
  });

  it("WEB-6: kitchenClient throws ApiError(401) on non-JSON 401 and ApiError(408) on timeout", async () => {
    const device = {
      apiKey: "ek_live_test",
      signingSecret: "secret",
      deviceId: "d1",
      merchantId: "m1",
      merchantName: "Test",
      stationId: null,
      stationName: null,
    };

    vi.stubGlobal(
      "fetch",
      vi.fn().mockResolvedValue(new Response("<html>401 Unauthorized</html>", { status: 401, statusText: "Unauthorized" })),
    );
    const client = kitchenClient(device);
    await expect(client("/v1/restaurant/kds/sync?merchantId=m1&since=0")).rejects.toMatchObject({
      status: 401,
    });

    // Timeout case: fetch rejects with AbortError when signal aborts
    vi.stubGlobal(
      "fetch",
      vi.fn().mockImplementation((_url: string, init?: RequestInit) =>
        new Promise((_resolve, reject) => {
          init?.signal?.addEventListener("abort", () => {
            reject(new DOMException("Aborted", "AbortError"));
          });
        }),
      ),
    );
    await expect(
      client("/v1/restaurant/kds/sync?merchantId=m1&since=0", { timeoutMs: 25 }),
    ).rejects.toMatchObject({
      status: 408,
      code: "request_timeout",
    });
  });

  it("WEB-7: payUrl in NFC tap and Collect link is sanitized via safeRedirectUrl", () => {
    expect(safeRedirectUrl("javascript:alert(document.domain)")).toBeNull();
    expect(safeRedirectUrl("https://pay.elepay.gh/pay/chk_123")).toBe("https://pay.elepay.gh/pay/chk_123");

    const tenderPanel = src("pos/PosTenderPanel.tsx");
    expect(tenderPanel).not.toContain("setCardPayUrl(normalized.payUrl)");
    expect(tenderPanel).toContain("setCardPayUrl(safeRedirectUrl(normalized.payUrl))");
    expect(src("Merchant.tsx")).toContain("const safe = safeRedirectUrl(r.payUrl)");
  });
});
