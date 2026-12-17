import { describe, expect, it } from "vitest";
import { ApiError } from "../api";
import { isConnectionProblem, newOfflineSale, sendOfflineSales, type OfflineSale, type SaleStore } from "./offlineSales";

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
