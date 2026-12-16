/**
 * Which payment buttons a till shows. The server decides from admin switches in the Ops dashboard
 * (GET /v1/pos/tenders/available); cash is always available.
 */

export type TillTender =
  | "CASH"
  | "MOMO"
  | "GHQR"
  | "CARD"
  | "BANK_TRANSFER"
  | "EXTERNAL_MOMO"
  | "EXTERNAL_CARD"
  | "EXTERNAL_POS";

export interface AvailableTenders {
  momoNetworks?: string[];
  tenders: string[];
  elepayPayments: boolean;
  recordedPayments: boolean;
}

/** Cash only: what a till offers until the server confirms more, or when it cannot be reached. */
export const CASH_ONLY: AvailableTenders = { tenders: ["CASH"], elepayPayments: false, recordedPayments: false };

/** Keeps the given buttons (in their order) that the server allows. Cash is always kept. */
export function allowedTenderModes<T extends string>(modes: readonly T[], available: AvailableTenders | null): T[] {
  const allowed = new Set((available ?? CASH_ONLY).tenders);
  allowed.add("CASH");
  // Tap to pay opens ELEPAY checkout on the customer's phone, so it follows the ELEPAY payments switch.
  if (available?.elepayPayments) allowed.add("TAP");
  return modes.filter((m) => allowed.has(m));
}
