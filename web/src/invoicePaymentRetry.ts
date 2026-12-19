import { ApiError } from "./api";

export type InvoicePaymentMethod = "CASH" | "BANK" | "MOMO";

export interface PendingInvoicePayment {
  invoiceId: string;
  key: string;
  amountPesewas: number;
  method: InvoicePaymentMethod;
}

const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/** Same tab only. The merchant and the signed-in caller must both match. */
export function invoicePaymentStorageKey(merchantId: string, subject: string): string {
  return "elepay.invoice-payment.v1:" + JSON.stringify([merchantId, subject]);
}

export function readPendingInvoicePayment(storage: Pick<Storage, "getItem">, scope: string): PendingInvoicePayment | null {
  const raw = storage.getItem(scope);
  if (raw === null) return null;
  const data = JSON.parse(raw) as Partial<PendingInvoicePayment> | null;
  if (!data || typeof data.invoiceId !== "string" || !uuid.test(data.invoiceId)
    || typeof data.key !== "string" || !uuid.test(data.key)
    || typeof data.amountPesewas !== "number" || !Number.isSafeInteger(data.amountPesewas) || data.amountPesewas <= 0
    || (data.method !== "CASH" && data.method !== "BANK" && data.method !== "MOMO")) {
    throw new Error("Stored invoice payment could not be read.");
  }
  return { invoiceId: data.invoiceId, key: data.key, amountPesewas: data.amountPesewas, method: data.method };
}

/** Clear only the completed operation, never one started since this view unmounted. */
export function clearPendingInvoicePayment(storage: Pick<Storage, "getItem" | "removeItem">, scope: string, key: string) {
  if (readPendingInvoicePayment(storage, scope)?.key === key) storage.removeItem(scope);
}

/** These payment-specific responses are only returned when the keyed write did not commit. */
export function invoicePaymentNotRecorded(error: unknown): boolean {
  return error instanceof ApiError && (
    (error.status === 400 && ["amount_invalid", "method_required"].includes(error.code))
    || (error.status === 409 && ["invoice_void", "invoice_overpayment", "accounting_accounts_missing"].includes(error.code))
  );
}
