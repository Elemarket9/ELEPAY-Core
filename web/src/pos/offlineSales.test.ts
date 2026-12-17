import { describe, expect, it } from "vitest";
import { ApiError } from "../api";
import { isConnectionProblem, newOfflineSale, sendOfflineSales, persistOfflineSale, type OfflineSale, type SaleStore } from "./offlineSales";

const line = { variantId: "v1", label: "Waakye", unitPricePesewas: 2500, qty: 2, seatNumber: null };
const base = { merchantId: "m", branchId: null, terminalId: "t", cashierId: "c", lines: [line], taxPesewas: 100, cashPesewas: 6000 };

function memory(...sales: OfflineSale[]): SaleStore & { all: Map<string, OfflineSale> } {
  const all = new Map(sales.map((s) => [s.id, s]));
  return {
    all,
    put: async (s) => { all.set(s.id, s); },
    remove: async (id) => { all.delete(id); },
    list: async () => [...all.values()],
  };
}

describe("offline cash sales", () => {
  it("saves only what the cash covers and works out the change", () => {
    const sale = newOfflineSale(base);
    expect(sale.payload.totalPesewas).toBe(5100);
    expect(sale.changePesewas).toBe(900);
    expect(sale.payload.payments).toEqual([{ tenderType: "CASH", amountPesewas: 6000, reference: `OFFLINE:${sale.id}` }]);
    expect(() => newOfflineSale({ ...base, cashPesewas: 5099 })).toThrow("cover the total");
    expect(() => newOfflineSale({ ...base, lines: [] })).toThrow();
  });

  it("uses the same line rounding as online POS for fractional quantities", () => {
    const sale = newOfflineSale({ ...base, lines: [
      { ...line, variantId: "a", unitPricePesewas: 101, qty: 0.5 },
      { ...line, variantId: "b", unitPricePesewas: 100, qty: 1.005 },
    ], taxPesewas: 0, cashPesewas: 200 });
    expect(sale.payload.totalPesewas).toBe(152);
    expect(sale.changePesewas).toBe(48);
  });

  it("keeps every sale and its key when the connection drops midway", async () => {
    const first = newOfflineSale(base, 1);
    const second = newOfflineSale(base, 2);
    const store = memory(second, first);
    const keys: string[] = [];
    const result = await sendOfflineSales(store, "m", async (p) => {
      keys.push(p.idempotencyKey);
      if (keys.length === 2) throw new TypeError("Failed to fetch");
      return { status: "SYNCED", message: "" };
    });
    expect(keys).toEqual([first.payload.idempotencyKey, second.payload.idempotencyKey]);
    expect(result.sent).toBe(1);
    expect(result.waiting).toEqual([second]);
  });

  it("sets a refused sale aside for a person and still sends the rest", async () => {
    const bad = newOfflineSale(base, 1);
    const good = newOfflineSale(base, 2);
    const store = memory(bad, good);
    const send = async (p: OfflineSale["payload"]) => {
      if (p.offlineTxId === bad.id) throw new ApiError(403, "forbidden", "Cashier does not match");
      return { status: "SYNCED", message: "" };
    };
    expect((await sendOfflineSales(store, "m", send)).sent).toBe(1);
    expect(store.all.get(bad.id)?.problem).toBe("Cashier does not match");
    const asked: string[] = [];
    await sendOfflineSales(store, "m", async (p) => { asked.push(p.offlineTxId); return { status: "SYNCED", message: "" }; });
    expect(asked).toEqual([]);
    await sendOfflineSales(store, "m", async () => ({ status: "SYNCED", message: "" }), true);
    expect(store.all.size).toBe(0);
  });

  it("does not mistake a signed-out till or a busy server for a refused sale", async () => {
    for (const status of [401, 408, 429, 500, 503]) {
      const sale = newOfflineSale(base);
      const store = memory(sale);
      await sendOfflineSales(store, "m", async () => { throw new ApiError(status, "x", "x"); });
      expect(store.all.get(sale.id)?.problem).toBeNull();
    }
    expect(isConnectionProblem(new TypeError("Failed to fetch"))).toBe(true);
    expect(isConnectionProblem(new ApiError(409, "x", "x"))).toBe(false);
  });
});

describe("offline sale durability and acknowledgement", () => {
  it.each(["PENDING", "UNRECOGNIZED", ""])("keeps a sale with a non-final acknowledgement (%s) and preserves subsequent sales", async (status) => {
    const first = newOfflineSale(base, 1);
    const second = newOfflineSale(base, 2);
    const store = memory(first, second);
    const keys: string[] = [];
    const result = await sendOfflineSales(store, "m", async (p) => {
      keys.push(p.idempotencyKey);
      return { status, message: "" };
    });
    expect(result.sent).toBe(0);
    expect(result.waiting).toEqual([first, second]);
    expect(keys).toEqual([first.payload.idempotencyKey]);
  });

  it("keeps a rejected sale flagged even if the response omits a usable message", async () => {
    const sale = newOfflineSale(base);
    const store = memory(sale);
    const result = await sendOfflineSales(store, "m", async () => ({ status: "REJECTED", message: " " }));
    expect(result.sent).toBe(0);
    expect(result.waiting[0].problem?.trim()).toBeTruthy();
    expect((await sendOfflineSales(store, "m", async () => ({ status: "SYNCED", message: "" }))).sent).toBe(0);
  });

  it("accepts the existing conflict-resolved terminal status", async () => {
    const sale = newOfflineSale(base);
    const store = memory(sale);
    const result = await sendOfflineSales(store, "m", async () => ({ status: "CONFLICT_RESOLVED", message: "" }));
    expect(result.sent).toBe(1);
    expect(result.waiting).toEqual([]);
  });

  it("passes on what the server says about a recorded sale whose price has changed", async () => {
    const note = "Prices changed since this sale: Pie: sold at GHS 10.00, price is now GHS 12.00";
    const result = await sendOfflineSales(memory(newOfflineSale(base)), "m", async () => ({ status: "CONFLICT_RESOLVED", message: note }));
    expect(result).toMatchObject({ sent: 1, waiting: [], notes: [note] });
  });

  it("keeps the original sale pending for a malformed successful response", async () => {
    const sale = newOfflineSale(base);
    const store = memory(sale);
    const result = await sendOfflineSales(store, "m", async () => { throw new ApiError(200, "invalid_response", "Bad response"); });
    expect(result.sent).toBe(0);
    expect(result.waiting).toEqual([sale]);
  });

  it("reports the completed local write even when the following list read fails", async () => {
    const sale = newOfflineSale(base);
    const store = memory();
    store.list = async () => { throw new Error("Read interrupted"); };
    const result = await persistOfflineSale(store, sale);
    expect(store.all.get(sale.id)).toEqual(sale);
    expect(result).toEqual({ waiting: null, queueReadError: "Read interrupted" });
  });

  it("does not claim a sale is saved when the actual write fails", async () => {
    const sale = newOfflineSale(base);
    const store = memory();
    store.put = async () => { throw new Error("Disk full"); };
    await expect(persistOfflineSale(store, sale)).rejects.toThrow("Disk full");
    expect(store.all.size).toBe(0);
  });
});
