import { describe, expect, it } from "vitest";
import { ApiError } from "./api";
import {
  clearPendingInvoicePayment, isUncertainWriteError, PENDING_PAYMENT_MAX_AGE_MS,
  readPendingInvoicePayment, savePendingInvoicePayment,
} from "./pendingInvoicePayment";

function memoryStore() {
  const items = new Map<string, string>();
  return {
    items,
    getItem: (k: string) => items.get(k) ?? null,
    setItem: (k: string, v: string) => { items.set(k, v); },
    removeItem: (k: string) => { items.delete(k); },
  };
}

describe("unconfirmed invoice payments", () => {
  const pending = { invoiceId: "inv-1", amountPesewas: 3000, method: "CASH" as const, key: "key-1", savedAt: 1_000 };

  it("keeps the original key after the form closes or the page reloads", () => {
    const store = memoryStore();
    savePendingInvoicePayment(store, "merchant-a", pending);
    expect(readPendingInvoicePayment(store, "merchant-a", "inv-1", 2_000)).toEqual(pending);
    expect(readPendingInvoicePayment(store, "merchant-b", "inv-1", 2_000)).toBeNull();
    expect(readPendingInvoicePayment(store, "merchant-a", "inv-2", 2_000)).toBeNull();
    clearPendingInvoicePayment(store, "merchant-a", "inv-1");
    expect(readPendingInvoicePayment(store, "merchant-a", "inv-1", 2_000)).toBeNull();
  });

  it("drops expired or unreadable entries", () => {
    const store = memoryStore();
    savePendingInvoicePayment(store, "m", pending);
    expect(readPendingInvoicePayment(store, "m", "inv-1", pending.savedAt + PENDING_PAYMENT_MAX_AGE_MS + 1)).toBeNull();
    expect(store.items.size).toBe(0);
    store.setItem("elepay.pendingInvoicePayment:m:inv-1", "{not json");
    expect(readPendingInvoicePayment(store, "m", "inv-1", 2_000)).toBeNull();
    savePendingInvoicePayment(store, "m", { ...pending, amountPesewas: 0 });
    expect(readPendingInvoicePayment(store, "m", "inv-1", 2_000)).toBeNull();
    expect(readPendingInvoicePayment(null, "m", "inv-1")).toBeNull();
  });

  it("treats lost responses and server errors as uncertain, and refusals as final", () => {
    expect(isUncertainWriteError(new TypeError("Failed to fetch"))).toBe(true);
    expect(isUncertainWriteError(new ApiError(502, "bad_gateway", "Bad gateway"))).toBe(true);
    expect(isUncertainWriteError(new ApiError(408, "timeout", "Timeout"))).toBe(true);
    expect(isUncertainWriteError(new ApiError(409, "idempotency_in_progress", "In progress"))).toBe(true);
    expect(isUncertainWriteError(new ApiError(409, "invoice_overpayment", "Too much"))).toBe(false);
    expect(isUncertainWriteError(new ApiError(400, "amount_invalid", "Bad amount"))).toBe(false);
  });
});
