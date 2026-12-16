import { ApiError, type ElepayClient } from "./api";

/** Whether ELEPAY may collect and hold this merchant's funds (licensed) or only records its sales. */
export type CustodyMode = "NON_CUSTODIAL" | "CUSTODIAL";

/**
 * The merchant's custody mode. Deployments without the POS module answer 404: those are payments-core
 * deployments, so they are treated as custodial and keep the balance, collect and withdraw screens.
 */
export async function fetchCustodyMode(client: ElepayClient, merchantId: string): Promise<CustodyMode> {
  try {
    const o = await client.call<{ custodyMode: CustodyMode }>(
      `/v1/pos/payment-options?merchantId=${encodeURIComponent(merchantId)}`,
    );
    return o.custodyMode === "CUSTODIAL" ? "CUSTODIAL" : "NON_CUSTODIAL";
  } catch (error) {
    return error instanceof ApiError && error.status === 404 ? "CUSTODIAL" : "NON_CUSTODIAL";
  }
}

/** Today's business date in Africa/Accra (UTC+0, no daylight saving) as YYYY-MM-DD. */
export function accraToday(now: Date = new Date()): string {
  return now.toISOString().slice(0, 10);
}

export function accraDaysAgo(days: number, now: Date = new Date()): string {
  const d = new Date(Date.UTC(now.getUTCFullYear(), now.getUTCMonth(), now.getUTCDate()));
  d.setUTCDate(d.getUTCDate() - days);
  return d.toISOString().slice(0, 10);
}

export const TENDER_LABELS: Record<string, string> = {
  CASH: "Cash",
  EXTERNAL_MOMO: "Own mobile money",
  EXTERNAL_CARD: "Card machine",
  EXTERNAL_POS: "Other terminal",
  BANK_TRANSFER: "Bank transfer",
  MOMO: "ELEPAY mobile money",
  CARD: "ELEPAY Card",
  GHQR: "ELEPAY GhQR",
  WALLET: "ELEPAY Wallet",
};

export function tenderLabel(tenderType: string): string {
  return TENDER_LABELS[tenderType] ?? tenderType;
}

/** Payments the restaurant declares at end of day, in the order the form shows them. */
export const DECLARABLE_TENDERS = ["CASH", "EXTERNAL_MOMO", "EXTERNAL_CARD", "EXTERNAL_POS", "BANK_TRANSFER"] as const;
export type DeclarableTender = (typeof DECLARABLE_TENDERS)[number];

export interface DailyTender { tenderType: string; count: number; amountPesewas: number }

export interface DailyReportSummary {
  businessDate: string;
  sales: { netSalesPesewas: number; totalCollectedPesewas: number; paidOrderCount: number; openOrderCount: number };
  tenderMix: DailyTender[];
}

export interface ReconciliationLine {
  tenderType: string;
  settlementChannel: string;
  recordedPesewas: number;
  recordedCount: number;
  referencedCount: number;
  declaredPesewas: number;
  variancePesewas: number;
}

export interface Reconciliation {
  id: string;
  branchId: string | null;
  businessDate: string;
  status: "MATCHED" | "VARIANCE";
  recordedTotalPesewas: number;
  declaredTotalPesewas: number;
  varianceTotalPesewas: number;
  tolerancePesewas: number;
  revision: number;
  notes: string | null;
  submittedBy: string;
  lines: ReconciliationLine[];
}

export interface TractionSummary {
  from: string;
  to: string;
  summary: {
    recordedGmvPesewas: number;
    paymentCount: number;
    paidOrderCount: number;
    averageOrderValuePesewas: number;
    cashPesewas: number;
    externalPesewas: number;
    referencedSharePercent: number;
  };
  reconciliation: { matchedDays: number; varianceDays: number; matchedSharePercent: number };
  disclosure: string;
}
