export interface RefundState {
  status: string;
  destination: string;
}

/** Match the service, which refunds captured payments, not in-progress checkouts. */
export function canRequestRefund(line: {
  paidAt: string | null;
  status: string;
  amount: number;
  refunded: number;
  disputed: number;
}): boolean {
  return !!line.paidAt && line.status !== "processing" && line.refunded + line.disputed < line.amount;
}

/** Rail returns are recorded as failed by CheckoutRefundService. */
export function canRetryRefund(refund: RefundState): boolean {
  return refund.destination === "rail" && refund.status === "failed";
}

export function refundRequestNotice(reference: string, status: string): string {
  if (status === "completed") return `Refund ${reference} completed.`;
  if (status === "pending") return `Refund ${reference} requested. Check Refunds for the latest status before trying again.`;
  if (status === "failed") return `Refund ${reference} failed. Check Refunds for the current status.`;
  return `Check Refunds for the latest status of ${reference} before trying again.`;
}

export function refundRetryNotice(reference: string, status: string): string {
  if (status === "completed") return `Refund ${reference} completed.`;
  if (status === "pending") return `Refund ${reference} is processing. Refresh to check its status.`;
  if (status === "failed") return `Refund ${reference} is still marked failed.`;
  return `Refresh to check the latest status of refund ${reference}.`;
}
