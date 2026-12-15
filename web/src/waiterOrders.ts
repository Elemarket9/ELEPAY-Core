type Table = {id: string; status: string; currentOrderId: string | null; ownedByMe: boolean};
type Order = {orderId: string; orderStatus: string};

// Pin a draft to the round's order. A poll may reuse the same table for a new party.
export function tableChoice(table: Pick<Table, "id" | "currentOrderId">): string {
  return table.id + ":" + (table.currentOrderId ?? "");
}

export function canSelectTable(table: Table, orders: Order[]): boolean {
  if (!table.currentOrderId) return table.status === "AVAILABLE";
  return table.ownedByMe && orders.some(order => order.orderId === table.currentOrderId
    && (order.orderStatus === "PENDING" || order.orderStatus === "PARTIAL"));
}

export function isTerminalWaiterSubmitError(status: number, code: string): boolean {
  if (status === 409 && (code === "idempotency_in_progress" || code === "ambiguous_payment_outcome")) return false;
  return status >= 400 && status < 500 && status !== 401 && status !== 408 && status !== 429;
}
