import type { DiningTable, PosOrder, PosShift, PosTerminal } from "./posHelpers";

/** The saved, unpaid order must still be recoverable through this table, not just in the browser cart. */
export function canParkKitchenTableOrder(order: Pick<PosOrder, "id" | "status" | "paidPesewas">,
  table: Pick<DiningTable, "currentOrderId" | "status">): boolean {
  return order.status === "PENDING" && order.paidPesewas === 0 && table.currentOrderId === order.id
    && (table.status === "OCCUPIED" || table.status === "BILL_PRINTED");
}

export function tableCashBlockReason(terminal: Pick<PosTerminal, "id" | "status"> | null,
  cashier: { id: string } | null, shift: Pick<PosShift, "terminalId" | "cashierId" | "status"> | null): string | null {
  if (terminal?.status !== "ACTIVE") return "Select an active terminal before recording table cash.";
  if (!cashier) return "Sign in with your cashier badge and PIN before recording table cash.";
  if (!shift || shift.terminalId !== terminal.id || shift.cashierId !== cashier.id || shift.status !== "OPEN") {
    return "Open a shift for this cashier and terminal before recording table cash.";
  }
  return null;
}

type BillOrder = Pick<PosOrder, "id" | "orderNumber" | "status" | "totalPesewas" | "paidPesewas">
  & { discountPesewas?: number; taxPesewas?: number; tipPesewas?: number };

type BillItem = { id: string; itemName: string; quantity: string | number; totalPesewas: number; voided?: boolean };

export interface TableBill {
  orderId: string;
  orderNumber: string;
  discountPesewas: number;
  taxPesewas: number;
  tipPesewas: number;
  totalPesewas: number;
  paidPesewas: number;
  balancePesewas: number;
  lines: { id: string; label: string; quantity: string | number; totalPesewas: number }[];
}

export function buildTableBill(order: BillOrder, items: BillItem[]): TableBill | null {
  const balance = order.totalPesewas - order.paidPesewas;
  if (!["PENDING", "PARTIAL"].includes(order.status) || balance <= 0) return null;
  return {
    orderId: order.id, orderNumber: order.orderNumber,
    discountPesewas: order.discountPesewas ?? 0, taxPesewas: order.taxPesewas ?? 0, tipPesewas: order.tipPesewas ?? 0,
    totalPesewas: order.totalPesewas, paidPesewas: order.paidPesewas, balancePesewas: balance,
    lines: items.filter(item => !item.voided).map(item => ({
      id: item.id, label: item.itemName, quantity: item.quantity, totalPesewas: item.totalPesewas,
    })),
  };
}
