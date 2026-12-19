import { ApiError } from "./api";

/**
 * An invoice payment whose save could not be confirmed. Keeping it in the browser means closing the form,
 * reopening it or reloading the page retries with the same request key, so the server returns the saved
 * receipt instead of booking it again.
 */
export interface PendingInvoicePayment {
  invoiceId: string;
  amountPesewas: number;
  method: "CASH" | "BANK" | "MOMO";
  key: string;
  savedAt: number;
}

type Store = Pick<Storage, "getItem" | "setItem" | "removeItem">;

const PREFIX = "elepay.pendingInvoicePayment:";
/** The server keeps invoice payment keys for a year; drop browser copies after 30 days. */
export const PENDING_PAYMENT_MAX_AGE_MS = 30 * 24 * 60 * 60 * 1000;

const storageKey = (merchantId: string, invoiceId: string) => `${PREFIX}${merchantId}:${invoiceId}`;

export function browserStore(): Store | null {
  try { return typeof window === "undefined" ? null : window.localStorage; } catch { return null; }
}

export function readPendingInvoicePayment(store: Store | null, merchantId: string, invoiceId: string,
    now = Date.now()): PendingInvoicePayment | null {
  if (!store) return null;
  let raw: string | null;
  try { raw = store.getItem(storageKey(merchantId, invoiceId)); } catch { return null; }
  if (!raw) return null;
  try {
    const p = JSON.parse(raw) as Partial<PendingInvoicePayment>;
    const valid = p.invoiceId === invoiceId && typeof p.key === "string" && p.key.length > 0 && p.key.length <= 200
      && Number.isSafeInteger(p.amountPesewas) && (p.amountPesewas ?? 0) > 0
      && (p.method === "CASH" || p.method === "BANK" || p.method === "MOMO")
      && typeof p.savedAt === "number" && now - p.savedAt <= PENDING_PAYMENT_MAX_AGE_MS;
    if (valid) return p as PendingInvoicePayment;
  } catch { /* unreadable entry: drop it below */ }
  clearPendingInvoicePayment(store, merchantId, invoiceId);
  return null;
}

export function savePendingInvoicePayment(store: Store | null, merchantId: string, payment: PendingInvoicePayment): void {
  try { store?.setItem(storageKey(merchantId, payment.invoiceId), JSON.stringify(payment)); } catch { /* storage full or blocked */ }
}

export function clearPendingInvoicePayment(store: Store | null, merchantId: string, invoiceId: string): void {
  try { store?.removeItem(storageKey(merchantId, invoiceId)); } catch { /* storage blocked */ }
}

/** True when a write may have been saved even though no success response arrived. */
export function isUncertainWriteError(err: unknown): boolean {
  return !(err instanceof ApiError) || err.status === 408 || err.status >= 500
    || err.code === "invalid_response" || err.code === "idempotency_in_progress";
}
