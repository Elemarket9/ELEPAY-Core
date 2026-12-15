import {describe, expect, it} from "vitest";
import {canSelectTable, isTerminalWaiterSubmitError, tableChoice} from "./waiterOrders";

describe("waiter submissions", () => {
  it("unlocks rejected orders, preserving the key for uncertain outcomes", () => {
    for (const code of ["table_in_use", "order_not_modifiable", "split_already_in_progress", "kds_ticket_failed"]) {
      expect(isTerminalWaiterSubmitError(409, code)).toBe(true);
    }
    expect(isTerminalWaiterSubmitError(409, "idempotency_in_progress")).toBe(false);
    expect(isTerminalWaiterSubmitError(409, "ambiguous_payment_outcome")).toBe(false);
    expect([401, 408, 429, 503].map(status => isTerminalWaiterSubmitError(status, "error")))
      .toEqual([false, false, false, false]);
  });

  it("limits add-ons to the selected order and the waiter's own open tables", () => {
    const table = {id: "t", currentOrderId: "o", status: "OCCUPIED", ownedByMe: true};
    const free = {...table, status: "AVAILABLE", currentOrderId: null};
    expect(canSelectTable(free, [])).toBe(true);
    expect(new Set([tableChoice(free), tableChoice(table), tableChoice({...table, currentOrderId: "next"})]).size).toBe(3);
    const orders = [{orderId: "o", orderStatus: "PARTIAL"}];
    expect(canSelectTable(table, orders)).toBe(true);
    expect(canSelectTable({...table, ownedByMe: false}, orders)).toBe(false);
    expect(canSelectTable(table, [])).toBe(false);
    expect(canSelectTable(table, [{orderId: "o", orderStatus: "PAID"}])).toBe(false);
  });
});
