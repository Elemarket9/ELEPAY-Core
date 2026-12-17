import { ApiError } from "../api";
import { config } from "../config";

export type OrderType = "STANDARD" | "DINE_IN" | "TAKEAWAY" | "DELIVERY";
export type MomoNetwork = string;
export type TenderMode = "CASH" | "TAP" | "MOMO" | "GHQR" | "NFC_CARD";

export const ORDER_TYPES: { value: OrderType; label: string }[] = [
  { value: "STANDARD", label: "Counter" },
  { value: "DINE_IN", label: "Dine-In" },
  { value: "TAKEAWAY", label: "Takeaway" },
  { value: "DELIVERY", label: "Delivery" },
];



export interface PosTerminal {
  id: string;
  merchantId: string;
  branchId: string | null;
  serialNumber: string;
  model: string;
  hardwareFingerprint: string | null;
  status: string;
  pairedAt: string | null;
  createdAt: string;
  pairingCode?: string | null;
  pairingCodeExpiresAt?: string | null;
}

export interface PosCashier {
  id: string;
  merchantId: string;
  name: string;
  badgeNumber: string;
  isActive: boolean;
  createdAt: string;
}

export interface PosShift {
  id: string;
  terminalId: string;
  cashierId: string;
  merchantId: string;
  openingBalancePesewas: number;
  closingBalancePesewas: number | null;
  expectedCashPesewas: number;
  cashDiscrepancyPesewas: number | null;
  status: string;
  shiftStart: string;
  shiftEnd: string | null;
  notes: string | null;
}

export interface HeldCart {
  id: string;
  terminalId: string;
  cashierId: string;
  merchantId: string;
  customerName: string | null;
  cartPayloadJson: string;
  totalPesewas: number;
  heldAt: string;
}

export interface DiningTable {
  id: string;
  sectionId: string;
  tableNumber: string;
  capacity: number;
  status: "AVAILABLE" | "OCCUPIED" | "RESERVED" | "DIRTY" | "BILL_PRINTED";
  currentOrderId?: string | null;
}

export interface PosOrder {
  id: string;
  orderNumber: string;
  totalPesewas: number;
  paidPesewas: number;
  changePesewas: number;
  status: string;
  orderType?: string;
}

export interface PosOrderItem {
  id: string;
  orderId: string;
  variantId: string;
  itemName: string;
  quantity: number | string;
  unitPricePesewas: number;
  discountPesewas: number;
  taxPesewas?: number;
  totalPesewas: number;
  modifiersJson?: string | null;
  seatNumber?: number | null;
  course?: string | null;
  notes?: string | null;
}

export interface PosReceipt {
  receiptNumber: string;
  escposFormattedText: string;
}

export interface EvenSplitPortion {
  portionIndex: number;
  amountPesewas: number;
}

export interface EvenSplitResult {
  orderId: string;
  totalPesewas: number;
  splitCount: number;
  portions: EvenSplitPortion[];
}

export interface SeatSplitGroup {
  seatNumber: number;
  subtotalPesewas: number;
  items: { id: string; itemName: string; quantity: number; totalPesewas: number }[];
}

export interface SeatSplitResult {
  orderId: string;
  totalPesewas: number;
  seatGroups: SeatSplitGroup[];
}

export type BackendTenderType = Exclude<TenderMode, "TAP"> | "CARD" | "WALLET";

export interface TenderInitiation {
  orderId?: string;
  orderStatus?: string | null;
  tenderType: BackendTenderType;
  amountPesewas: number;
  linkId?: string | null;
  checkoutRef?: string | null;
  checkoutReference?: string | null;
  reference?: string | null;
  attemptId?: string | null;
  paymentStatus?: string | null;
  status?: string | null;
  payUrl?: string | null;
  qrPayload?: string | null;
  qrReference?: string | null;
  prompt?: string | null;
  message?: string | null;
  order?: PosOrder | null;
}

export interface NormalizedTenderResult {
  checkoutRef: string | null;
  paymentStatus: string | null;
  orderStatus: string | null;
  qrPayload: string | null;
  qrReference: string | null;
  payUrl: string | null;
  prompt: string | null;
  order: PosOrder | null;
}

export interface NfcTapResult {
  authorizationId?: string;
  orderId: string;
  terminalId?: string;
  ksn?: string;
  ksnCounter?: number;
  cardScheme?: string | null;
  cvmMethod?: string | null;
  authCode?: string | null;
  checkoutRef?: string | null;
  payUrl?: string | null;
  amountPesewas?: number;
  status: string;
  reference?: string | null;
  authorizationCode?: string | null;
  maskedPan?: string | null;
  cardBrand?: string | null;
  message?: string | null;
  order?: PosOrder | null;
}

export interface NormalizedNfcTapResult {
  authorizationId: string | null;
  checkoutRef: string | null;
  authCode: string | null;
  cardScheme: string | null;
  cvmMethod: string | null;
  payUrl: string | null;
  status: string;
  message: string | null;
  order: PosOrder | null;
}

export function normalizeTenderResult(res: TenderInitiation): NormalizedTenderResult {
  return {
    checkoutRef: res.checkoutRef ?? res.checkoutReference ?? res.reference ?? null,
    paymentStatus: res.paymentStatus ?? res.status ?? null,
    orderStatus: res.orderStatus ?? res.status ?? null,
    qrPayload: res.qrPayload ?? null,
    qrReference: res.qrReference ?? null,
    payUrl: res.payUrl ?? null,
    prompt: res.prompt ?? res.message ?? null,
    order: res.order ?? null,
  };
}

export function normalizeNfcTapResult(res: NfcTapResult): NormalizedNfcTapResult {
  return {
    authorizationId: res.authorizationId ?? null,
    checkoutRef: res.checkoutRef ?? res.reference ?? null,
    authCode: res.authCode ?? res.authorizationCode ?? null,
    cardScheme: res.cardScheme ?? res.cardBrand ?? null,
    cvmMethod: res.cvmMethod ?? null,
    payUrl: res.payUrl ?? null,
    status: res.status,
    message: res.message ?? null,
    order: res.order ?? null,
  };
}

export interface KdsTicketSummary {
  id: string;
  ticketNumber?: string;
  status: string;
  stationName?: string | null;
}

export interface PosCartLine {
  variantId: string;
  label: string;
  unitPricePesewas: number;
  qty: number;
  seatNumber: number | null;
}

export interface HeldCartPayload {
  items: PosCartLine[];
  discount: string;
  taxPercent: string;
  orderType: OrderType;
  tableId: string | null;
}

/** Server response of GET /v1/pos/payment-options. */
export interface PaymentOptionsResponse {
  merchantId: string;
  custodyMode: "NON_CUSTODIAL" | "CUSTODIAL";
  tenders: { tenderType: string; label: string; settlementChannel: string; requiresReference: boolean }[];
}

/**
 * ELEPAY-collected tenders (ELEPAY mobile money, GhQR, card) are shown only when the server confirms the merchant is
 * custodial. Fails closed: no answer yet, an error, or a non-custodial merchant all hide them.
 */
export function allowsElepayTenders(options: PaymentOptionsResponse | null | undefined): boolean {
  return options?.custodyMode === "CUSTODIAL";
}

/** True when the server refused a payment because ELEPAY runs non-custodially for this merchant. */
export function isCustodialModeRequired(err: unknown): boolean {
  return err instanceof ApiError && err.code === "custodial_mode_required";
}

export function isFeatureNotEnabled(err: unknown): boolean {
  return err instanceof ApiError && err.code === "FEATURE_NOT_ENABLED";
}

/** Matches the server's BigDecimal multiplication and HALF_UP rounding per order line. */
export function computeLineTotal(line: Pick<PosCartLine, "unitPricePesewas" | "qty">): number {
  const { unitPricePesewas, qty } = line;
  if (!Number.isSafeInteger(unitPricePesewas) || unitPricePesewas < 0 || !Number.isFinite(qty) || qty <= 0) {
    return NaN;
  }
  // Interpret the decimal representation actually sent in the JSON quantity, including scientific notation.
  const [coefficient, exponent = "0"] = qty.toString().split("e");
  const [whole, fraction = ""] = coefficient.split(".");
  const scale = fraction.length - Number(exponent);
  const product = BigInt(whole + fraction) * BigInt(unitPricePesewas);
  if (scale <= 0) return Number(product * 10n ** BigInt(-scale));
  const divisor = 10n ** BigInt(scale);
  return Number((product + divisor / 2n) / divisor);
}

export function computeCartTotals(
  lines: Pick<PosCartLine, "unitPricePesewas" | "qty">[],
  discountPesewas: number | null,
  taxRatePercent: number,
): { subtotal: number; effectiveDiscount: number; tax: number; total: number } {
  const subtotal = lines.reduce((sum, l) => sum + computeLineTotal(l), 0);
  const clampedDiscount = discountPesewas !== null && discountPesewas > 0
    ? Math.min(discountPesewas, subtotal)
    : 0;
  const taxValid = Number.isFinite(taxRatePercent) && taxRatePercent >= 0 && taxRatePercent <= 100;
  const tax = taxValid ? Math.round(((subtotal - clampedDiscount) * taxRatePercent) / 100) : 0;
  return {
    subtotal,
    effectiveDiscount: clampedDiscount,
    tax,
    total: subtotal - clampedDiscount + tax,
  };
}

export function buildPosOrderPayload(params: {
  merchantId: string;
  branchId?: string | null;
  terminalId: string | null;
  cashierId: string | null;
  orderType: OrderType;
  tableId?: string | null;
  lines: PosCartLine[];
  discountPesewas: number;
  taxPesewas: number;
  discountReason?: string | null;
  managerBadgeNumber?: string | null;
  managerPin?: string | null;
}) {
  return {
    merchantId: params.merchantId,
    branchId: params.branchId ?? null,
    terminalId: params.terminalId,
    cashierId: params.cashierId,
    customerId: null,
    ...(params.orderType === "DINE_IN" && params.tableId ? { tableId: params.tableId } : {}),
    items: params.lines.map((l) => ({
      variantId: l.variantId,
      itemName: l.label,
      quantity: l.qty,
      unitPricePesewas: l.unitPricePesewas,
      discountPesewas: 0,
      taxPesewas: 0,
      modifiersJson: "[]",
      seatNumber: params.orderType === "DINE_IN" ? l.seatNumber : null,
      course: null,
      notes: null,
    })),
    discountPesewas: params.discountPesewas,
    taxPesewas: params.taxPesewas,
    tipPesewas: 0,
    orderType: params.orderType,
    ...(params.discountPesewas > 0
      ? {
          discountReason: params.discountReason?.trim() || null,
          managerBadgeNumber: params.managerBadgeNumber?.trim() || null,
          managerPin: params.managerPin?.trim() || null,
        }
      : {}),
  };
}

export function isTerminalStatusPaid(status: string | null | undefined): boolean {
  if (!status) return false;
  const norm = status.trim().toUpperCase();
  return norm === "PAID" || norm === "SUCCEEDED" || norm === "CAPTURED" || norm === "COMPLETED" || norm === "SETTLED";
}

export function isTerminalStatusFailed(status: string | null | undefined): boolean {
  if (!status) return false;
  const norm = status.trim().toUpperCase();
  return norm === "FAILED" || norm === "DECLINED" || norm === "CANCELLED" || norm === "EXPIRED";
}

export function isPollStatusFailed(st: { status?: string | null; railStatus?: string | null }): boolean {
  return isTerminalStatusFailed(st.status) || isTerminalStatusFailed(st.railStatus);
}

export function formatKdsStatusLabel(status: string | null | undefined): string {
  if (!status) return "Not sent";
  const norm = status.trim().toUpperCase();
  switch (norm) {
    case "NEW":
    case "QUEUED":
      return "Kitchen: Queued";
    case "IN_PROGRESS":
    case "PREPARING":
      return "Kitchen: Preparing";
    case "READY":
    case "BUMPED":
      return "Kitchen: Ready";
    case "COMPLETED":
    case "SERVED":
      return "Kitchen: Served";
    default:
      return `Kitchen: ${norm}`;
  }
}

export function parseHeldCartPayload(json: string): HeldCartPayload | null {
  try {
    const parsed = JSON.parse(json) as Partial<HeldCartPayload>;
    if (!Array.isArray(parsed.items)) return null;
    return {
      items: parsed.items,
      discount: typeof parsed.discount === "string" ? parsed.discount : "",
      taxPercent: typeof parsed.taxPercent === "string" ? parsed.taxPercent : config.defaultTaxPercent,
      orderType: (parsed.orderType as string | undefined) === "RETAIL" ? "STANDARD" : (parsed.orderType ?? "STANDARD"),
      tableId: parsed.tableId ?? null,
    };
  } catch {
    return null;
  }
}


/** Payment methods the till may offer (GET /v1/pos/tenders/available), driven by admin switches. */
export interface AvailableTenders {
  momoNetworks?: string[];
  tenders: string[];
  elepayPayments: boolean;
  recordedPayments: boolean;
}

/** What the till offers until the server answers, or when it cannot be reached. */
export const CASH_ONLY_TENDERS: AvailableTenders = { tenders: ["CASH"], elepayPayments: false, recordedPayments: false };

/** Whether a panel button may be shown. The panel's NFC_CARD button is the server's CARD tender; cash is always shown. */
export function isTenderModeAllowed(mode: string, available: AvailableTenders | null): boolean {
  if (mode === "CASH") return true;
  if (mode === "TAP") return (available ?? CASH_ONLY_TENDERS).elepayPayments;
  const serverType = mode === "NFC_CARD" ? "CARD" : mode;
  return (available ?? CASH_ONLY_TENDERS).tenders.includes(serverType);
}
