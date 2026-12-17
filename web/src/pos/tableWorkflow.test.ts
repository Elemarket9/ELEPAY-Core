import { describe, expect, it } from "vitest";
import { buildTableBill, canParkKitchenTableOrder, tableCashBlockReason } from "./tableWorkflow";

describe("restaurant register workflow", () => {
  it("parks only an unpaid order still attached to its occupied table", () => {
    const order = { id: "order", status: "PENDING", paidPesewas: 0 };
    expect(canParkKitchenTableOrder(order, { currentOrderId: "order", status: "OCCUPIED" })).toBe(true);
    expect(canParkKitchenTableOrder(order, { currentOrderId: "order", status: "BILL_PRINTED" })).toBe(true);
    expect(canParkKitchenTableOrder(order, { currentOrderId: "other", status: "OCCUPIED" })).toBe(false);
    expect(canParkKitchenTableOrder(order, { currentOrderId: "order", status: "AVAILABLE" })).toBe(false);
    expect(canParkKitchenTableOrder({ ...order, paidPesewas: 1 }, { currentOrderId: "order", status: "OCCUPIED" })).toBe(false);
  });

  it("requires an active register, authenticated cashier and that cashier's open shift", () => {
    const terminal = { id: "register", status: "ACTIVE" };
    const cashier = { id: "cashier" };
    const shift = { terminalId: "register", cashierId: "cashier", status: "OPEN" };
    expect(tableCashBlockReason(terminal, cashier, shift)).toBeNull();
    expect(tableCashBlockReason(null, cashier, shift)).toContain("active terminal");
    expect(tableCashBlockReason({ ...terminal, status: "DISABLED" }, cashier, shift)).toContain("active terminal");
    expect(tableCashBlockReason(terminal, null, shift)).toContain("PIN");
    for (const notMine of [null, { ...shift, terminalId: "other" }, { ...shift, cashierId: "other" }, { ...shift, status: "CLOSED" }]) {
      expect(tableCashBlockReason(terminal, cashier, notMine)).toContain("Open a shift");
    }
  });
});

describe("unpaid table print preview", () => {
  it("keeps authoritative order totals and excludes voided items without treating partial payment as complete", () => {
    const order = { id: "o1", orderNumber: "0001", status: "PARTIAL", totalPesewas: 5500, paidPesewas: 500 };
    const first = { id: "l1", itemName: "Rice", quantity: "1.5", totalPesewas: 5500 };
    expect(buildTableBill(order, [first, { ...first, id: "l2", voided: true }])).toMatchObject({
      balancePesewas: 5000, totalPesewas: 5500, paidPesewas: 500,
      lines: [{ id: "l1", label: "Rice", quantity: "1.5", totalPesewas: 5500 }],
    });
    expect(buildTableBill({ ...order, status: "PAID" }, [first])).toBeNull();
    expect(buildTableBill({ ...order, status: "VOIDED" }, [first])).toBeNull();
  });
});
