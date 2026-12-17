import { ApiError } from "../api";
import { computeLineTotal, type PosCartLine } from "./posHelpers";

/**
 * Cash sales made while the till has no connection. A sale is on this device's disk before the cashier is told it
 * is saved, and is sent with the same key until the server answers, so it can be recorded only once.
 */
export interface OfflineSale {
  id: string;
  merchantId: string;
  savedAt: number;
  changePesewas: number;
  /** Why the server refused it. It then waits for a person and is not sent again by itself. */
  problem: string | null;
  payload: {
    offlineTxId: string;
    idempotencyKey: string;
    merchantId: string;
    branchId: string | null;
    terminalId: string;
    cashierId: string;
    customerId: null;
    items: object[];
    discountPesewas: 0;
    taxPesewas: number;
    tipPesewas: 0;
    totalPesewas: number;
    payments: { tenderType: "CASH"; amountPesewas: number; reference: string }[];
    conflictStrategy: "REJECT_FLAGGED";
  };
}

export interface SaleStore {
  put(sale: OfflineSale): Promise<void>;
  remove(id: string): Promise<void>;
  list(merchantId: string): Promise<OfflineSale[]>;
}

/** The server could not be reached, as opposed to the server saying no. */
export function isConnectionProblem(e: unknown): boolean {
  return !(e instanceof ApiError) || [408, 502, 503, 504].includes(e.status);
}

export function newOfflineSale(input: {
  merchantId: string; branchId: string | null; terminalId: string; cashierId: string;
  lines: PosCartLine[]; taxPesewas: number; cashPesewas: number;
}, now = Date.now()): OfflineSale {
  const { lines, taxPesewas, cashPesewas } = input;
  if (!lines.length) throw new Error("Add something to the sale first.");
  const subtotal = lines.reduce((sum, l) => sum + computeLineTotal(l), 0);
  const total = subtotal + taxPesewas;
  if (!Number.isSafeInteger(total) || total <= 0) throw new Error("The sale total is not valid.");
  if (!Number.isSafeInteger(cashPesewas) || cashPesewas < total) throw new Error("Cash received must cover the total.");
  const id = crypto.randomUUID();
  return {
    id, merchantId: input.merchantId, savedAt: now, changePesewas: cashPesewas - total, problem: null,
    payload: {
      offlineTxId: id, idempotencyKey: crypto.randomUUID(), merchantId: input.merchantId, branchId: input.branchId,
      terminalId: input.terminalId, cashierId: input.cashierId, customerId: null,
      items: lines.map((l) => ({
        variantId: l.variantId, itemName: l.label, quantity: l.qty, unitPricePesewas: l.unitPricePesewas,
        discountPesewas: 0, taxPesewas: 0, modifiersJson: null, seatNumber: l.seatNumber ?? null, course: null, notes: null,
      })),
      discountPesewas: 0, taxPesewas, tipPesewas: 0, totalPesewas: total,
      payments: [{ tenderType: "CASH", amountPesewas: cashPesewas, reference: `OFFLINE:${id}` }],
      conflictStrategy: "REJECT_FLAGGED",
    },
  };
}

/** A completed write is the authoritative local save. */
export async function persistOfflineSale(store: SaleStore, sale: OfflineSale): Promise<{ waiting: OfflineSale[] | null; queueReadError: string | null }> {
  await store.put(sale);
  try {
    return { waiting: await store.list(sale.merchantId), queueReadError: null };
  } catch (e) {
    // The transaction already committed. A list failure must not invite the cashier to save the sale again.
    return { waiting: null, queueReadError: e instanceof Error ? e.message : String(e) };
  }
}

/** Sends waiting sales, oldest first. Stops at the first connection problem and keeps everything not yet accepted. */
export async function sendOfflineSales(
  store: SaleStore, merchantId: string,
  send: (payload: OfflineSale["payload"]) => Promise<{ status: string; message: string }>,
  includeRefused = false,
): Promise<{ sent: number; waiting: OfflineSale[]; notes: string[] }> {
  let sent = 0;
  // Recorded, but the server has something to tell the merchant, such as a price that changed since the sale.
  const notes: string[] = [];
  const sales = (await store.list(merchantId)).filter((s) => includeRefused || !s.problem);
  for (const sale of sales.sort((a, b) => a.savedAt - b.savedAt)) {
    try {
      const answer = await send(sale.payload);
      if (answer?.status === "REJECTED") {
        const reason = typeof answer.message === "string" ? answer.message.trim() : "";
        await store.put({ ...sale, problem: reason || "The server rejected this sale without a reason." });
      } else if (answer?.status === "SYNCED" || answer?.status === "CONFLICT_RESOLVED") {
        await store.remove(sale.id);
        sent++;
        if (answer.status === "CONFLICT_RESOLVED" && answer.message?.trim()) notes.push(answer.message.trim());
      } else {
        // No final acknowledgement: retain this sale and its original key for the next retry.
        break;
      }
    } catch (e) {
      // Signed out, too many requests, server trouble or no connection: nothing is wrong with the sale itself.
      if (!(e instanceof ApiError) || e.status < 400 || e.status === 401 || e.status === 429 || e.status === 408 || e.status >= 500) break;
      await store.put({ ...sale, problem: e.message.trim() || "The server refused this sale without a reason." });
    }
  }
  return { sent, waiting: await store.list(merchantId), notes };
}

function open(): Promise<IDBDatabase> {
  if (typeof indexedDB === "undefined") return Promise.reject(new Error("This browser cannot keep sales offline."));
  return new Promise((resolve, reject) => {
    const request = indexedDB.open("elepay-till", 1);
    request.onupgradeneeded = () => {
      request.result.createObjectStore("sales", { keyPath: "id" }).createIndex("merchantId", "merchantId");
    };
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error ?? new Error("Could not open storage on this device."));
  });
}

async function run<T>(mode: IDBTransactionMode, act: (s: IDBObjectStore) => IDBRequest): Promise<T> {
  const db = await open();
  return new Promise<T>((resolve, reject) => {
    const tx = db.transaction("sales", mode, { durability: "strict" });
    const request = act(tx.objectStore("sales"));
    // Only a finished transaction is on disk.
    tx.oncomplete = () => { db.close(); resolve(request.result as T); };
    const fail = () => { db.close(); reject(tx.error ?? new Error("Could not save on this device.")); };
    tx.onerror = fail;
    tx.onabort = fail;
  });
}

export const deviceSales: SaleStore = {
  put: async (sale) => { await run("readwrite", (s) => s.put(sale)); },
  remove: async (id) => { await run("readwrite", (s) => s.delete(id)); },
  list: (merchantId) => run<OfflineSale[]>("readonly", (s) => s.index("merchantId").getAll(merchantId)),
};
