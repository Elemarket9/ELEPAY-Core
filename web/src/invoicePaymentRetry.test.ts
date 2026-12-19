import { describe, expect, it } from "vitest";
import { ApiError } from "./api";
import {
  clearPendingInvoicePayment, invoicePaymentNotRecorded, invoicePaymentStorageKey, readPendingInvoicePayment,
  type PendingInvoicePayment,
} from "./invoicePaymentRetry";

const operation: PendingInvoicePayment = {
  invoiceId: "00000000-0000-4000-8000-000000000001",
  key: "00000000-0000-4000-8000-000000000002",
  amountPesewas: 3000,
  method: "CASH",
};
const merchant = "merchant-a";
const caller = "caller-a";
const scope = invoicePaymentStorageKey(merchant, caller);
const storageFixture = (raw: string) => {
  const entries = new Map([[scope, raw]]);
  return { getItem: (key: string) => entries.get(key) ?? null, removeItem: (key: string) => { entries.delete(key); } };
};

describe("invoice payment recovery records", () => {
  it("resumes the exact request without exposing it across merchants or callers", () => {
    const storage = storageFixture(JSON.stringify({ ...operation, customerName: "not restored" }));
    expect(readPendingInvoicePayment(storage, scope)).toStrictEqual(operation);
    expect(readPendingInvoicePayment(storage, invoicePaymentStorageKey("merchant-b", caller))).toBeNull();
    expect(readPendingInvoicePayment(storage, invoicePaymentStorageKey(merchant, "caller-b"))).toBeNull();
  });

  it("only clears the exact completed request, even for two equal payments", () => {
    const storage = storageFixture(JSON.stringify(operation));
    clearPendingInvoicePayment(storage, scope, "00000000-0000-4000-8000-000000000003");
    expect(readPendingInvoicePayment(storage, scope)).toStrictEqual(operation);
    clearPendingInvoicePayment(storage, scope, operation.key);
    expect(readPendingInvoicePayment(storage, scope)).toBeNull();
  });

  it.each([
    "broken", "null", JSON.stringify({ ...operation, invoiceId: "../other" }),
    JSON.stringify({ ...operation, key: "" }), JSON.stringify({ ...operation, amountPesewas: -2 }),
    JSON.stringify({ ...operation, amountPesewas: 0.5 }), JSON.stringify({ ...operation, method: "OTHER" }),
  ])("does not silently treat a corrupted record as absent: %s", (raw) => {
    expect(() => readPendingInvoicePayment(storageFixture(raw), scope)).toThrow();
  });

  it("releases the frozen request only for a known not-recorded response", () => {
    expect(invoicePaymentNotRecorded(new ApiError(409, "invoice_overpayment", ""))).toBe(true);
    expect(invoicePaymentNotRecorded(new ApiError(400, "method_required", ""))).toBe(true);
    for (const error of [
      new Error("network"), new ApiError(503, "error", ""), new ApiError(409, "idempotency_in_progress", ""),
      new ApiError(409, "idempotency_conflict", ""), new ApiError(401, "unauthorized", ""),
      new ApiError(409, "invalid_response", ""), new ApiError(500, "invoice_overpayment", ""),
    ]) expect(invoicePaymentNotRecorded(error)).toBe(false);
  });
});
