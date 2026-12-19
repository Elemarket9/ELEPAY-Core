import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { api, ApiError, newKey } from "./api";
import { config } from "./config";
import { useApiQuery } from "./useApiQuery";
import { InvoicePreview } from "./InvoicePreview";
import {
  clearPendingInvoicePayment, invoicePaymentNotRecorded, invoicePaymentStorageKey, readPendingInvoicePayment,
  type InvoicePaymentMethod, type PendingInvoicePayment,
} from "./invoicePaymentRetry";
import { formatMoney, parseMoney } from "./money";
import {
  buildPosOrderPayload,
  computeCartTotals,
  computeLineTotal,
  DiningTable as PosDiningTable,
  formatKdsStatusLabel,
  HeldCart,
  isFeatureNotEnabled,
  KdsTicketSummary,
  ORDER_TYPES,
  OrderType,
  parseHeldCartPayload,
  PosCartLine,
  PosOrder,
  PosOrderItem,
  PosReceipt,
  PosShift,
  PosTerminal,
} from "./pos/posHelpers";
import { PosTerminalBar } from "./pos/PosTerminalBar";
import { canParkKitchenTableOrder, tableCashBlockReason } from "./pos/tableWorkflow";
import {
  buildItemSplitGroups,
  normalizeSplitPlan,
  PosTenderPanel,
  type SplitPlan,
  type SubBill,
} from "./pos/PosTenderPanel";
import { OfflineSalesPanel } from "./pos/OfflineSalesPanel";
import { isConnectionProblem } from "./pos/offlineSales";
import { IconCheckCircle, IconChefHat, IconPrinter, IconSearch } from "./ui/Icons";

/*
 * Merchant tools backed by the ELEPAY server. Nothing here is sample data or kept only in the browser:
 * every list is loaded from the API and every action is saved there, or the screen shows the error.
 */

interface MerchantRef { id: string; tradingName: string }

function message(e: unknown): string {
  if (e instanceof ApiError) return e.message || `Request failed (${e.status})`;
  return e instanceof Error ? e.message : String(e);
}

function useLoad<T>(path: string | null, initial: T): [T, () => Promise<void>, string | null, boolean] {
  const [data, setData] = useState<T>(initial);
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const load = useCallback(async () => {
    if (!path) return;
    setLoading(true);
    try { setData(await api<T>(path)); setError(null); } catch (e) { setError(message(e)); } finally { setLoading(false); }
  }, [path]);
  useEffect(() => {
    if (!path) { setLoading(false); return; }
    let cancelled = false;
    setLoading(true);
    api<T>(path)
      .then((res) => { if (!cancelled) { setData(res); setError(null); } })
      .catch((e) => { if (!cancelled) setError(message(e)); })
      .finally(() => { if (!cancelled) setLoading(false); });
    return () => { cancelled = true; };
  }, [path]);
  return [data, load, error, loading];
}

function money(input: string): number | null { return parseMoney(input); }

// =============================================================================================== Inventory

export interface CatalogRow {
  variantId: string; productId: string; productName: string; categoryId: string | null; categoryName: string | null;
  sku: string; barcode: string | null; variantName: string | null; costPricePesewas: number; retailPricePesewas: number;
  trackInventory: boolean; onHand: number; reorderPoint: number;
}
interface Category { id: string; name: string }
interface Warehouse { id: string; code: string; name: string; isActive: boolean }
/** A paid till sale whose stock was not taken off (see StockService.UnrecordedSale). */
export interface UnrecordedSale { orderId: string; problem: string; branchId: string | null; itemsJson: string; createdAt: string }

const UNRECORDED_REASONS: Record<string, string> = {
  no_store: "the branch has no stock store",
  two_stores: "more than one store could hold it",
  not_enough_stock: "there was not enough stock recorded",
  not_enough_ingredients: "there were not enough ingredients recorded",
};

/** One line per sale, saying why its stock was not taken off. */
export function unrecordedSaleLine(sale: UnrecordedSale): string {
  let items = "";
  try {
    const parsed = JSON.parse(sale.itemsJson) as { item?: string; quantity?: number | string }[];
    items = parsed.filter((l) => l.item).map((l) => `${Number(l.quantity)} × ${l.item}`).join(", ");
  } catch { /* the reason alone still helps */ }
  const reason = UNRECORDED_REASONS[sale.problem] ?? "stock could not be updated";
  return `${new Date(sale.createdAt).toLocaleString()}: ${items ? items + " " : ""}not taken off stock, because ${reason}`;
}

function itemLabel(r: CatalogRow) {
  return r.variantName && r.variantName !== "Standard" ? `${r.productName} (${r.variantName})` : r.productName;
}

/** One active location can be selected automatically; multiple locations need an explicit choice. */
export function stockLocation(warehouses: Warehouse[] | null, selected: string): string | null {
  const active = warehouses?.filter((w) => w.isActive) ?? [];
  if (selected) return active.find((w) => w.id === selected)?.id ?? null;
  return active.length === 1 ? active[0].id : null;
}

function StockLocationField({ warehouses, value, onChange, disabled }: {
  warehouses: Warehouse[]; value: string; onChange: (id: string) => void; disabled: boolean;
}) {
  return <label>Stock location<select value={value} disabled={disabled} onChange={(e) => onChange(e.target.value)} required>
    <option value="">Choose where to update stock</option>
    {warehouses.filter((w) => w.isActive).map((w) => <option key={w.id} value={w.id}>{w.name} ({w.code})</option>)}
  </select></label>;
}

async function createFirstWarehouse(merchantId: string): Promise<Warehouse> {
  return api<Warehouse>("/v1/inventory/warehouses", { body: { merchantId, code: "MAIN", name: "Main store", address: null } });
}

/**
 * One "Add product" attempt. Each step keeps its own retry key, and finished steps keep their result, so a retry
 * after a lost response finishes the product without a second product, variant or opening stock movement.
 */
export interface NewProductDraft {
  sku: string;
  productKey: string; variantKey: string; stockKey: string;
  categoryId?: string | null; productId?: string; variantId?: string; stockDone?: boolean; done?: boolean;
  /** Steps sent without a clear answer; their inputs must not change before the retry. */
  pending: { product?: boolean; variant?: boolean; stock?: boolean };
}

export function newProductDraft(makeKey: () => string): NewProductDraft {
  return { sku: `SKU-${makeKey().slice(0, 8).toUpperCase()}`, productKey: makeKey(), variantKey: makeKey(),
    stockKey: makeKey(), pending: {} };
}

/** True when a write may have been saved even though no success response arrived. */
function uncertainWrite(err: unknown): boolean {
  return !(err instanceof ApiError) || err.status === 408 || err.status >= 500
    || err.code === "invalid_response" || err.code === "idempotency_in_progress";
}

/** Which "Add product" inputs are fixed by steps that were saved or may have been saved. */
export function lockedProductFields(draft: NewProductDraft | null) {
  const product = !!draft && (!!draft.productId || !!draft.pending.product);
  const variant = !!draft && (!!draft.variantId || !!draft.pending.variant);
  const stock = !!draft && (!!draft.stockDone || !!draft.pending.stock);
  return { product, variant, stock, started: product || variant || stock };
}

export function InventoryAndStock({ merchantId }: { merchantId: string }) {
  const [rows, reload, loadError, loading] = useLoad<CatalogRow[]>(`/v1/inventory/catalog/merchant/${merchantId}`, []);
  const [categories, reloadCategories] = useLoad<Category[]>(`/v1/inventory/categories/merchant/${merchantId}`, []);
  const warehouses = useApiQuery<Warehouse[]>(`/v1/inventory/warehouses/merchant/${merchantId}`);
  const [openingWarehouseId, setOpeningWarehouseId] = useState("");
  const [adjustWarehouseId, setAdjustWarehouseId] = useState("");
  const openingLocation = stockLocation(warehouses.data, openingWarehouseId);
  const adjustmentLocation = stockLocation(warehouses.data, adjustWarehouseId);
  const firstLocation = warehouses.data?.length === 0;
  const [unrecorded] = useLoad<UnrecordedSale[]>(`/v1/inventory/stock/unrecorded-sales/${merchantId}`, []);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [search, setSearch] = useState("");
  const [adding, setAdding] = useState(false);
  const [form, setForm] = useState({ name: "", category: "", sku: "", barcode: "", cost: "", price: "", stock: "", reorder: "" });
  const [adjust, setAdjust] = useState<{ row: CatalogRow; qty: string; key: string; reason: "RECEIVED" | "DAMAGED" | "LOST" | "ADJUSTMENT" } | null>(null);
  const [busy, setBusy] = useState(false);
  const [adjustmentUnconfirmed, setAdjustmentUnconfirmed] = useState(false);
  const [productDraft, setProductDraft] = useState<NewProductDraft | null>(null);
  const locked = lockedProductFields(productDraft);

  const shown = rows.filter((r) => `${itemLabel(r)} ${r.sku} ${r.barcode ?? ""} ${r.categoryName ?? ""}`.toLowerCase().includes(search.toLowerCase()));
  const low = rows.filter((r) => r.trackInventory && Number(r.onHand) <= Number(r.reorderPoint));

  async function addProduct(e: React.FormEvent) {
    e.preventDefault(); if (busy || adjustmentUnconfirmed) return; setError(null); setNotice(null);
    if (!openingLocation && !firstLocation) { setError("Choose an active stock location"); return; }
    const price = money(form.price), cost = form.cost ? money(form.cost) : 0;
    const stock = form.stock ? Number(form.stock) : 0, reorder = form.reorder ? Number(form.reorder) : 0;
    if (!price) { setError("Enter a selling price like 25.00"); return; }
    if (cost === null) { setError("Enter a cost price like 12.50, or leave it empty"); return; }
    if (!Number.isFinite(stock) || stock < 0 || !Number.isFinite(reorder) || reorder < 0) { setError("Stock and reorder level must be zero or more"); return; }
    // Copy the draft so each finished step is kept even if a later step fails.
    const draft: NewProductDraft = productDraft ? { ...productDraft, pending: { ...productDraft.pending } } : newProductDraft(newKey);
    const keep = () => setProductDraft({ ...draft, pending: { ...draft.pending } });
    let step: "product" | "variant" | "stock" | null = null;
    setBusy(true);
    try {
      const warehouseId = openingLocation ?? (await createFirstWarehouse(merchantId)).id;
      if (firstLocation) warehouses.reload();
      if (draft.categoryId === undefined) {
        const catName = form.category.trim();
        const existing = catName ? categories.find((c) => c.name.toLowerCase() === catName.toLowerCase()) : undefined;
        draft.categoryId = !catName ? null : existing ? existing.id
          : (await api<Category>("/v1/inventory/categories", { body: { merchantId, name: catName } })).id;
      }
      if (!draft.productId) {
        step = "product"; draft.pending.product = true;
        draft.productId = (await api<{ id: string }>("/v1/inventory/products", { body: { merchantId, categoryId: draft.categoryId,
          name: form.name.trim(), description: null, brand: null }, idempotencyKey: draft.productKey })).id;
        draft.pending.product = false;
      }
      if (!draft.variantId) {
        step = "variant"; draft.pending.variant = true;
        draft.variantId = (await api<{ id: string }>("/v1/inventory/variants", { body: { merchantId, productId: draft.productId,
          sku: form.sku.trim() || draft.sku, barcode: form.barcode.trim() || null, variantName: "Standard", attributesJson: "{}",
          costPricePesewas: cost, retailPricePesewas: price, trackInventory: true }, idempotencyKey: draft.variantKey })).id;
        draft.pending.variant = false;
      }
      if (stock > 0 && !draft.stockDone) {
        step = "stock"; draft.pending.stock = true;
        await api("/v1/inventory/stock/adjust", { body: { warehouseId, variantId: draft.variantId, quantityChange: stock,
          movementType: "RECEIVED", referenceId: null, notes: "Opening stock" }, idempotencyKey: draft.stockKey });
        draft.stockDone = true; draft.pending.stock = false;
      }
      step = null;
      // Setting a reorder level replaces the value, so repeating it is harmless.
      await api("/v1/inventory/stock/reorder-point", { body: { warehouseId, variantId: draft.variantId, reorderPoint: reorder } });
      setProductDraft(null);
      setForm({ name: "", category: "", sku: "", barcode: "", cost: "", price: "", stock: "", reorder: "" });
      setAdding(false); setNotice(`${form.name.trim()} added.`);
      await Promise.all([reload(), reloadCategories()]);
    } catch (err) {
      if (firstLocation) warehouses.reload();
      // A refused step was not saved: its inputs can change and it can be sent again.
      if (step && !uncertainWrite(err)) draft.pending[step] = false;
      const started = lockedProductFields(draft).started;
      if (started) keep(); else setProductDraft(null);
      setError(started
        ? `${message(err)} Parts of ${form.name.trim()} are saved. Fix anything still editable and retry to finish this product, rather than adding it again.`
        : message(err));
    } finally { setBusy(false); }
  }

  async function saveAdjustment(e: React.FormEvent) {
    e.preventDefault(); if (!adjust || busy || !adjustmentLocation) return; setError(null); setNotice(null);
    const qty = Number(adjust.qty);
    if (!Number.isFinite(qty) || qty <= 0) { setError("Enter a quantity greater than zero"); return; }
    const change = adjust.reason === "RECEIVED" ? qty : -qty;
    setBusy(true);
    try {
      await api("/v1/inventory/stock/adjust", { body: { warehouseId: adjustmentLocation, variantId: adjust.row.variantId,
        quantityChange: change, movementType: adjust.reason, referenceId: null, notes: null },
        idempotencyKey: adjust.key });
      setAdjustmentUnconfirmed(false);
      setNotice(`Stock updated for ${itemLabel(adjust.row)}.`); setAdjust(null); await reload();
    } catch (err) {
      const uncertain = !(err instanceof ApiError) || err.status === 408 || err.status >= 500
        || err.code === "invalid_response" || err.code === "idempotency_in_progress";
      if (uncertain || adjustmentUnconfirmed) {
        setAdjustmentUnconfirmed(true);
        setError("Couldn't confirm this stock update. Retry this same update; don't enter it again as a new one.");
      } else {
        setError(message(err));
      }
    } finally { setBusy(false); }
  }

  return (
    <div>
      <div className="flex-between">
        <h3>Inventory &amp; stock</h3>
        <button disabled={busy || adjustmentUnconfirmed || locked.started} onClick={() => { setAdding(!adding); setProductDraft(null); setOpeningWarehouseId(""); setError(null); }}>{adding ? "Close" : "Add product"}</button>
      </div>
      {loadError && <p className="error">{loadError}</p>}
      {error && <p className="error">{error}</p>}
      {notice && <p className="notice ok">{notice}</p>}
      {(adding || adjust) && warehouses.loading && <p role="status">Loading stock locations…</p>}
      {(adding || adjust) && warehouses.error && <p className="error" role="alert">Stock locations unavailable. <button type="button" className="small secondary" onClick={warehouses.reload}>Retry</button></p>}
      {(adding || adjust) && warehouses.data && !warehouses.data.some((w) => w.isActive) && (!firstLocation || !adding) &&
        <p className="notice warn">No active stock location is available.</p>}
      {unrecorded.length > 0 && (
        <div className="notice warn" role="alert">
          <p>{unrecorded.length === 1 ? "1 paid sale" : `${unrecorded.length} paid sales`} did not reduce your stock. Check these items and use Update stock to correct them.</p>
          <ul>{unrecorded.slice(0, 10).map((u) => <li key={`${u.orderId}-${u.problem}-${u.createdAt}`}>{unrecordedSaleLine(u)}</li>)}</ul>
        </div>
      )}
      {low.length > 0 && <p className="notice warn">Running low: {low.map((r) => `${itemLabel(r)} (${Number(r.onHand)} left)`).join(", ")}</p>}
      {adding && (
        <form className="panel" onSubmit={addProduct}>
          <div className="grid-2">
            <label>Product name<input value={form.name} disabled={busy || locked.product} onChange={(e) => setForm({ ...form, name: e.target.value })} required maxLength={128} /></label>
            <label>Category<input list="inv-categories" value={form.category} disabled={busy || locked.product} onChange={(e) => setForm({ ...form, category: e.target.value })} placeholder="e.g. Drinks" /></label>
            <label>Selling price ({config.defaultCurrencySymbol})<input inputMode="decimal" value={form.price} disabled={busy || locked.variant} onChange={(e) => setForm({ ...form, price: e.target.value })} required /></label>
            <label>Cost price ({config.defaultCurrencySymbol})<input inputMode="decimal" value={form.cost} disabled={busy || locked.variant} onChange={(e) => setForm({ ...form, cost: e.target.value })} /></label>
            <label>Opening stock<input inputMode="decimal" value={form.stock} disabled={busy || locked.stock} onChange={(e) => setForm({ ...form, stock: e.target.value })} placeholder="0" /></label>
            <label>Warn me when stock is at or below<input inputMode="decimal" value={form.reorder} onChange={(e) => setForm({ ...form, reorder: e.target.value })} placeholder="0" /></label>
            <label>SKU (optional)<input value={form.sku} disabled={busy || locked.variant} onChange={(e) => setForm({ ...form, sku: e.target.value })} maxLength={64} /></label>
            <label>Barcode (optional)<input value={form.barcode} disabled={busy || locked.variant} onChange={(e) => setForm({ ...form, barcode: e.target.value })} maxLength={64} /></label>
          </div>
          <datalist id="inv-categories">{categories.map((c) => <option key={c.id} value={c.name} />)}</datalist>
          {firstLocation && <p className="muted">Opening stock will start in your new Main store.</p>}
          {warehouses.data && !firstLocation && <StockLocationField warehouses={warehouses.data} value={openingLocation ?? ""}
            onChange={setOpeningWarehouseId} disabled={busy || locked.stock} />}
          <button type="submit" disabled={busy || adjustmentUnconfirmed || (!openingLocation && !firstLocation)}>{busy ? "Saving…" : locked.started ? "Finish saving product" : "Save product"}</button>
        </form>
      )}
      <input placeholder="Search by name, SKU, barcode or category" value={search} onChange={(e) => setSearch(e.target.value)} style={{ margin: ".8rem 0" }} />
      {loading ? <p className="muted">Loading…</p> : rows.length === 0 ? <p className="muted">No products yet. Add your first product to start tracking stock and selling at the register.</p> : (
        <table className="grid">
          <thead><tr><th>Product</th><th>Category</th><th>SKU</th><th>Price</th><th>Cost</th><th>Available across locations</th><th /></tr></thead>
          <tbody>
            {shown.map((r) => (
              <tr key={r.variantId}>
                <td>{itemLabel(r)}</td>
                <td className="small">{r.categoryName ?? "—"}</td>
                <td className="small mono">{r.sku}</td>
                <td>{formatMoney(r.retailPricePesewas)}</td>
                <td className="small">{formatMoney(r.costPricePesewas)}</td>
                <td>{Number(r.onHand)}{r.trackInventory && Number(r.onHand) <= Number(r.reorderPoint) && <span className="tag warn" style={{ marginLeft: ".4rem" }}>low</span>}</td>
                <td><button className="secondary small" disabled={busy || adjustmentUnconfirmed} onClick={() => { setAdjustWarehouseId(""); setAdjust({ row: r, qty: "", key: newKey(), reason: "RECEIVED" }); }}>Update stock</button></td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {adjust && (
        <form className="panel" onSubmit={saveAdjustment} style={{ marginTop: "1rem" }}>
          <h4>Update stock: {itemLabel(adjust.row)}</h4>
          {warehouses.data && <StockLocationField warehouses={warehouses.data} value={adjustmentLocation ?? ""}
            onChange={setAdjustWarehouseId} disabled={busy || adjustmentUnconfirmed} />}
          <label>What happened
            <select value={adjust.reason} disabled={busy || adjustmentUnconfirmed} onChange={(e) => setAdjust({ ...adjust, reason: e.target.value as typeof adjust.reason })}>
              <option value="RECEIVED">Received new stock (adds)</option>
              <option value="DAMAGED">Damaged (removes)</option>
              <option value="LOST">Lost or stolen (removes)</option>
              <option value="ADJUSTMENT">Count correction (removes)</option>
            </select>
          </label>
          <label>Quantity<input inputMode="decimal" value={adjust.qty} disabled={busy || adjustmentUnconfirmed} onChange={(e) => setAdjust({ ...adjust, qty: e.target.value })} required /></label>
          <button type="submit" disabled={busy || !adjustmentLocation}>{adjustmentUnconfirmed ? "Retry stock update" : "Save"}</button>
          <button type="button" className="secondary" disabled={busy || adjustmentUnconfirmed} onClick={() => setAdjust(null)}>Cancel</button>
        </form>
      )}
    </div>
  );
}

// =============================================================================================== POS register

const TAX_KEY = (merchantId: string) => `elepay.pos.taxPercent.${merchantId}`;

export function PosRegister({ merchant }: { merchant: MerchantRef }) {
  const [catalog, reloadCatalog, loadError] = useLoad<CatalogRow[]>(`/v1/inventory/catalog/merchant/${merchant.id}`, []);
  const [moduleDisabled, setModuleDisabled] = useState(false);
  const disablePos = useCallback(() => setModuleDisabled(true), []);

  const [terminal, setTerminal] = useState<PosTerminal | null>(null);
  const [activeShift, setActiveShift] = useState<PosShift | null>(null);
  const [cashier, setCashier] = useState<{ id: string; badgeNumber: string; name?: string } | null>(null);

  const [search, setSearch] = useState("");
  const [selectedCategory, setSelectedCategory] = useState<string>("ALL");
  const [cart, setCart] = useState<PosCartLine[]>([]);
  const [orderType, setOrderType] = useState<OrderType>("STANDARD");
  const tablesQuery = useApiQuery<PosDiningTable[]>(orderType === "DINE_IN"
    ? `/v1/restaurant/tables/merchant/${merchant.id}` : null);
  const tables = tablesQuery.data ?? [];
  const reloadTables = tablesQuery.reload;
  const [tableId, setTableId] = useState<string>("");
  const [tableOrder, setTableOrder] = useState<PosOrder | null>(null);
  const [tableCash, setTableCash] = useState("");
  const tableCashKey = useRef<{ signature: string; key: string } | null>(null);
  const tableRequest = useRef(0);
  const kitchenFiring = useRef(false);
  const tenderAttempted = useRef(false);
  const parking = useRef(false);
  const [parkedNotice, setParkedNotice] = useState<{ orderNumber: string; tableNumber: string } | null>(null);
  const tableCashBlock = tableCashBlockReason(terminal, cashier, activeShift);
  const selectedTableOrderId = orderType === "DINE_IN"
    ? tables.find((t) => t.id === tableId)?.currentOrderId : null;

  async function loadTableOrder(orderId: string) {
    const request = ++tableRequest.current;
    setError(null);
    setBusy(true);
    try {
      const existing = await api<PosOrder>(`/v1/pos/orders/${orderId}`);
      if (request !== tableRequest.current) return;
      setTableOrder(existing);
      setTableCash("");
    } catch (e) {
      if (request === tableRequest.current) setError(message(e));
    } finally {
      if (request === tableRequest.current) setBusy(false);
    }
  }

  async function acceptTableCash() {
    if (busy || parking.current || !tableOrder) return;
    if (tableCashBlock || !terminal || !cashier) { setError(tableCashBlock); return; }
    const cash = money(tableCash);
    const due = tableOrder.totalPesewas - tableOrder.paidPesewas;
    if (cash === null || cash < due || due <= 0) { setError("Enter the cash received, at least the balance due."); return; }
    tenderAttempted.current = true;
    setBusy(true);
    setError(null);
    try {
      const signature = `${tableOrder.id}:${terminal.id}:${cashier.id}:${cash}`;
      if (tableCashKey.current?.signature !== signature) tableCashKey.current = { signature, key: newKey() };
      const paid = await api<PosOrder>(`/v1/pos/orders/${tableOrder.id}/register-cash`, {
        body: { terminalId: terminal.id, cashierId: cashier.id, amountPesewas: cash },
        idempotencyKey: tableCashKey.current.key,
      });
      // Keep the paid order recoverable if fetching its receipt fails.
      setTableOrder(paid);
      await finish(paid);
      setTableOrder(null);
      setTableCash("");
    } catch (e) {
      setError(message(e));
    } finally { setBusy(false); }
  }

  const [discount, setDiscount] = useState("");
  const [discountReason, setDiscountReason] = useState("");
  const [discountManagerBadge, setDiscountManagerBadge] = useState("");
  const [discountManagerPin, setDiscountManagerPin] = useState("");
  const [taxPercent, setTaxPercent] = useState(() => { try { return localStorage.getItem(TAX_KEY(merchant.id)) ?? config.defaultTaxPercent; } catch { return config.defaultTaxPercent; } });

  const [order, setOrder] = useState<PosOrder | null>(null);
  const [orderKey, setOrderKey] = useState<string>(() => newKey());
  const [receipt, setReceipt] = useState<{ receipt: PosReceipt; order: PosOrder } | null>(null);
  const [receiptLink, setReceiptLink] = useState<string | null>(null);
  /** The server could not be reached for this sale. Only then is an offline cash sale offered. */
  const [unreachable, setUnreachable] = useState(() => navigator.onLine === false);
  const connected = useCallback(() => setUnreachable(false), []);
  useEffect(() => {
    const lost = () => setUnreachable(true);
    window.addEventListener("offline", lost);
    window.addEventListener("online", connected);
    return () => { window.removeEventListener("offline", lost); window.removeEventListener("online", connected); };
  }, [connected]);

  async function shareReceipt(orderId: string) {
    setError(null);
    try {
      const { url } = await api<{ url: string }>(`/v1/pos/orders/${orderId}/receipt/share`, { method: "POST" });
      setReceiptLink(url);
      if (navigator.share) await navigator.share({ title: "Receipt", url }).catch(() => undefined);
    } catch (e) { setError(message(e)); }
  }

  const [heldCarts, setHeldCarts] = useState<HeldCart[]>([]);
  const [holdCustomer, setHoldCustomer] = useState("");
  const [splitCount, setSplitCount] = useState("2");
  const [splitMode, setSplitMode] = useState<"EVEN" | "SEAT" | "ITEM">("EVEN");
  const [splitPlan, setSplitPlan] = useState<SplitPlan | null>(null);
  const [selectedSplitKey, setSelectedSplitKey] = useState<string | null>(null);
  const [splitOrderItems, setSplitOrderItems] = useState<PosOrderItem[]>([]);
  const [itemBillCount, setItemBillCount] = useState(2);
  const [itemAssignments, setItemAssignments] = useState<Record<string, number>>({});
  const [kdsTicket, setKdsTicket] = useState<KdsTicketSummary | null>(null);

  const [voidModalOpen, setVoidModalOpen] = useState(false);
  const [voidReason, setVoidReason] = useState("");
  const [voidManagerBadge, setVoidManagerBadge] = useState("");
  const [voidManagerPin, setVoidManagerPin] = useState("");
  const [voidRefundPayments, setVoidRefundPayments] = useState(false);

  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const discountP = discount.trim() ? money(discount) : 0;
  const taxRate = Number(taxPercent);
  const taxValid = Number.isFinite(taxRate) && taxRate >= 0 && taxRate <= 100;
  const { subtotal, effectiveDiscount, tax, total } = computeCartTotals(cart, discountP, taxRate);
  const categories = useMemo(
    () => Array.from(new Set(catalog.map((r) => r.categoryName).filter((c): c is string => Boolean(c)))).sort(),
    [catalog],
  );
  const cartQtyByVariant = useMemo(() => new Map(cart.map((c) => [c.variantId, c.qty])), [cart]);
  const shown = catalog.filter((r) => {
    const matchCategory = selectedCategory === "ALL" || r.categoryName === selectedCategory;
    const matchQuery = `${itemLabel(r)} ${r.sku} ${r.barcode ?? ""}`.toLowerCase().includes(search.toLowerCase());
    return matchCategory && matchQuery;
  });

  useEffect(() => { try { localStorage.setItem(TAX_KEY(merchant.id), taxPercent); } catch { /* ignore */ } }, [taxPercent, merchant.id]);

  const loadHeldCarts = useCallback(async (tid: string | null) => {
    if (!tid || moduleDisabled) {
      setHeldCarts([]);
      return;
    }
    try {
      setHeldCarts(await api<HeldCart[]>(`/v1/pos/carts/held/${tid}`));
    } catch (e) {
      if (isFeatureNotEnabled(e)) setModuleDisabled(true);
    }
  }, [moduleDisabled]);

  useEffect(() => {
    void loadHeldCarts(terminal?.id ?? null);
  }, [terminal?.id, loadHeldCarts]);

  const add = (row: CatalogRow) => setCart((c) => c.some((x) => x.variantId === row.variantId)
    ? c.map((x) => x.variantId === row.variantId ? { ...x, qty: x.qty + 1 } : x)
    : [...c, { variantId: row.variantId, label: itemLabel(row), unitPricePesewas: row.retailPricePesewas, qty: 1, seatNumber: null }]);

  const setQty = (id: string, qty: number) => setCart((c) => qty <= 0
    ? c.filter((x) => x.variantId !== id)
    : c.map((x) => x.variantId === id ? { ...x, qty } : x));

  const setSeat = (id: string, seatNumber: number | null) => setCart((c) =>
    c.map((x) => x.variantId === id ? { ...x, seatNumber } : x));

  function clearDraftCart() {
    setCart([]);
    setDiscount("");
    setDiscountReason("");
    setDiscountManagerBadge("");
    setDiscountManagerPin("");
    setOrderKey(newKey());
    tenderAttempted.current = false;
  }

  async function ensureOrder(): Promise<PosOrder> {
    if (order) return order;
    if (orderType === "DINE_IN" && !tableId) throw new Error("Select a table for this dine-in order.");
    if (selectedTableOrderId) throw new Error("This table already has an order. Load its existing bill.");
    if (discountP === null) throw new Error("Enter the discount like 5.00");
    if (discountP > subtotal) throw new Error("Discount cannot exceed the item subtotal.");
    if (!taxValid) throw new Error("Tax must be between 0 and 100%");
    if (effectiveDiscount > 0 && !discountReason.trim()) {
      throw new Error("Enter a discount reason before creating the order");
    }
    try {
      const payload = buildPosOrderPayload({
        merchantId: merchant.id,
        branchId: terminal?.branchId ?? null,
        terminalId: terminal?.id ?? null,
        cashierId: cashier?.id ?? null,
        orderType,
        tableId,
        lines: cart,
        discountPesewas: effectiveDiscount,
        taxPesewas: tax,
        discountReason: effectiveDiscount > 0 ? discountReason.trim() : null,
        managerBadgeNumber: effectiveDiscount > 0 ? (discountManagerBadge.trim() || null) : null,
        managerPin: effectiveDiscount > 0 ? (discountManagerPin.trim() || null) : null,
      });
      const created = await api<PosOrder>("/v1/pos/orders", {
        body: payload,
        idempotencyKey: orderKey,
      });
      setOrder(created);
      setUnreachable(false);
      if (orderType === "DINE_IN") void reloadTables();
      return created;
    } catch (e) {
      if (isFeatureNotEnabled(e)) setModuleDisabled(true);
      setUnreachable(isConnectionProblem(e));
      throw e;
    }
  }

  async function fireCurrentOrder() {
    if (busy || kitchenFiring.current || parking.current) return;
    kitchenFiring.current = true;
    setBusy(true);
    try { await sendToKitchen(await ensureOrder()); }
    catch (e) { setError(message(e)); }
    finally { kitchenFiring.current = false; setBusy(false); }
  }

  async function parkKitchenOrder() {
    if (!order || busy || parking.current || kitchenFiring.current || !kdsTicket
      || splitPlan || tenderAttempted.current || orderType !== "DINE_IN" || !tableId) return;
    parking.current = true;
    setBusy(true);
    setError(null);
    try {
      // Verify that this saved order is still attached to a table before releasing the cart.
      const [freshTables, freshOrder] = await Promise.all([
        api<PosDiningTable[]>(`/v1/restaurant/tables/merchant/${merchant.id}`),
        api<PosOrder>(`/v1/pos/orders/${order.id}`),
      ]);
      const linkedTable = freshTables.find(t => t.id === tableId);
      if (!linkedTable || !canParkKitchenTableOrder(freshOrder, linkedTable)) {
        setError("This order is not linked to that table anymore. It is still open here; refresh the table before switching.");
        return;
      }
      // A tender must not have started while the table link was being checked.
      if (tenderAttempted.current) return;
      setParkedNotice({ orderNumber: order.orderNumber, tableNumber: linkedTable.tableNumber });
      setOrder(null);
      clearDraftCart();
      setTableId("");
      setTableOrder(null);
      setTableCash("");
      setHoldCustomer("");
      setKdsTicket(null);
      setSplitPlan(null);
      setSelectedSplitKey(null);
      setSplitOrderItems([]);
      setItemAssignments({});
      setVoidModalOpen(false);
      setVoidReason("");
      setVoidManagerBadge("");
      setVoidManagerPin("");
      setVoidRefundPayments(false);
      void reloadTables();
    } catch (err) { setError(`Could not check the saved table order: ${message(err)}`); }
    finally { parking.current = false; setBusy(false); }
  }

  async function ensureTenderOrder() {
    if (parking.current || kitchenFiring.current) throw new Error("Wait for the current order action to finish.");
    tenderAttempted.current = true;
    return ensureOrder();
  }

  async function sendToKitchen(targetOrder: PosOrder) {
    if (orderType === "STANDARD") return;
    setError(null);
    try {
      const selectedTable = tables.find((t) => t.id === tableId);
      const created = await api<KdsTicketSummary | null>(`/v1/pos/orders/${targetOrder.id}/fire-kds`, {
        method: "POST",
        body: {
          tableId: orderType === "DINE_IN" && tableId ? tableId : null,
          serverName: cashier?.name ?? cashier?.badgeNumber ?? null,
          notes: selectedTable ? `Table ${selectedTable.tableNumber}` : null,
        },
      });
      if (created) {
        setKdsTicket(created);
      }
    } catch (e) {
      if (isFeatureNotEnabled(e)) { setModuleDisabled(true); return; }
      setError(`Could not send to kitchen: ${message(e)}`);
    }
  }

  async function voidCurrentOrder() {
    if (!order || order.status === "PAID") return;
    if (!voidReason.trim()) {
      setError("Enter a reason to void this order.");
      return;
    }
    if (!voidManagerPin.trim()) {
      setError("Enter a manager PIN to void this order.");
      return;
    }
    setError(null);
    setBusy(true);
    try {
      await api<PosOrder>(`/v1/pos/orders/${order.id}/void`, {
        method: "POST",
        body: {
          reason: voidReason.trim(),
          managerBadgeNumber: voidManagerBadge.trim() || null,
          managerPin: voidManagerPin.trim(),
          refundPayments: order.status === "PARTIAL" ? voidRefundPayments : false,
        },
      });
      setOrder(null);
      tenderAttempted.current = false;
      setCart([]);
      setDiscount("");
      setDiscountReason("");
      setDiscountManagerBadge("");
      setDiscountManagerPin("");
      setVoidModalOpen(false);
      setVoidReason("");
      setVoidManagerBadge("");
      setVoidManagerPin("");
      setVoidRefundPayments(false);
      setOrderKey(newKey());
      setSplitPlan(null);
      setSelectedSplitKey(null);
      setSplitOrderItems([]);
      setItemAssignments({});
      setKdsTicket(null);
      setTableId("");
      void reloadTables();
    } catch (e) {
      if (isFeatureNotEnabled(e)) { setModuleDisabled(true); return; }
      setError(`Could not void order: ${message(e)}`);
    } finally {
      setBusy(false);
    }
  }

  async function finish(paidOrder: PosOrder) {
    const r = await api<PosReceipt>(`/v1/pos/orders/${paidOrder.id}/receipt`, { method: "POST" });
    const latest = await api<PosOrder>(`/v1/pos/orders/${paidOrder.id}`);
    setReceipt({ receipt: r, order: latest });
    setCart([]);
    setDiscount("");
    setDiscountReason("");
    setDiscountManagerBadge("");
    setDiscountManagerPin("");
    setVoidModalOpen(false);
    setVoidReason("");
    setVoidManagerBadge("");
    setVoidManagerPin("");
    setVoidRefundPayments(false);
    setKdsTicket(null);
    setTableId("");
    setOrder(null);
    tenderAttempted.current = false;
    setOrderKey(newKey());
    setSplitPlan(null);
    setSelectedSplitKey(null);
    setSplitOrderItems([]);
    setItemAssignments({});
    void reloadCatalog();
    void reloadTables();
  }

  async function holdCurrentCart() {
    if (!terminal || !cashier) {
      setError("Select a terminal and authenticate a cashier before holding a cart.");
      return;
    }
    if (cart.length === 0) return;
    setError(null);
    setBusy(true);
    try {
      const payloadJson = JSON.stringify({
        items: cart,
        discount,
        taxPercent,
        orderType,
        tableId: tableId || null,
      });
      await api<HeldCart>("/v1/pos/carts/hold", {
        body: {
          terminalId: terminal.id,
          cashierId: cashier.id,
          merchantId: merchant.id,
          customerName: holdCustomer.trim() || null,
          cartPayloadJson: payloadJson,
          totalPesewas: total,
        },
      });
      setCart([]);
      setDiscount("");
      setDiscountReason("");
      setDiscountManagerBadge("");
      setDiscountManagerPin("");
      setTableId("");
      setHoldCustomer("");
      await loadHeldCarts(terminal.id);
    } catch (e) {
      if (isFeatureNotEnabled(e)) { setModuleDisabled(true); return; }
      setError(`Could not hold cart: ${message(e)}`);
    } finally {
      setBusy(false);
    }
  }

  async function recallCart(hc: HeldCart) {
    setError(null);
    setBusy(true);
    try {
      const recalled = await api<HeldCart>(`/v1/pos/carts/held/${hc.id}/recall`, { method: "POST" });
      const parsed = parseHeldCartPayload(recalled.cartPayloadJson);
      if (parsed) {
        setCart(parsed.items);
        setDiscount(parsed.discount);
        setTaxPercent(parsed.taxPercent);
        setOrderType(parsed.orderType);
        setTableId(parsed.tableId ?? "");
        setOrder(null);
        setOrderKey(newKey());
      } else {
        setError("Held cart payload could not be parsed.");
      }
      await loadHeldCarts(terminal?.id ?? null);
    } catch (e) {
      if (isFeatureNotEnabled(e)) { setModuleDisabled(true); return; }
      setError(`Could not recall cart: ${message(e)}`);
    } finally {
      setBusy(false);
    }
  }

  async function refreshSplitPlan(orderId: string, preferredKey?: string | null) {
    try {
      const raw = await api<SplitPlan & { splits?: SubBill[] }>(`/v1/pos/orders/${orderId}/splits`);
      const norm = normalizeSplitPlan(raw);
      setSplitPlan(norm);
      if (norm.subBills.length > 0) {
        const keepKey = preferredKey ?? selectedSplitKey;
        const stillUnpaid = norm.subBills.find(
          (s) => s.splitKey === keepKey && s.status !== "PAID" && s.remainingPesewas > 0,
        );
        if (stillUnpaid) {
          setSelectedSplitKey(stillUnpaid.splitKey);
        } else {
          const nextUnpaid = norm.subBills.find((s) => s.status !== "PAID" && s.remainingPesewas > 0);
          setSelectedSplitKey(nextUnpaid?.splitKey ?? null);
        }
      }
    } catch {
      // Ignore if order has no persisted split plan yet
    }
  }

  async function handlePartialPaid(updatedOrder: PosOrder) {
    setOrder(updatedOrder);
    await refreshSplitPlan(updatedOrder.id);
  }

  async function runEvenSplit() {
    setError(null);
    const count = Number(splitCount);
    if (!Number.isInteger(count) || count < 2) {
      setError("Split count must be at least 2.");
      return;
    }
    setBusy(true);
    try {
      const ord = await ensureOrder();
      const raw = await api<SplitPlan & { splits?: SubBill[] }>(
        `/v1/pos/orders/${ord.id}/splits/even?count=${count}`,
        { method: "POST" },
      );
      const norm = normalizeSplitPlan(raw);
      setSplitPlan(norm);
      const firstUnpaid = norm.subBills.find((s) => s.status !== "PAID" && s.remainingPesewas > 0);
      setSelectedSplitKey(firstUnpaid?.splitKey ?? null);
    } catch (e) {
      if (isFeatureNotEnabled(e)) { setModuleDisabled(true); return; }
      setError(`Split failed: ${message(e)}`);
    } finally {
      setBusy(false);
    }
  }

  async function runSeatSplit() {
    setError(null);
    setBusy(true);
    try {
      const ord = await ensureOrder();
      const raw = await api<SplitPlan & { splits?: SubBill[] }>(
        `/v1/pos/orders/${ord.id}/splits/seats`,
        { method: "POST" },
      );
      const norm = normalizeSplitPlan(raw);
      setSplitPlan(norm);
      const firstUnpaid = norm.subBills.find((s) => s.status !== "PAID" && s.remainingPesewas > 0);
      setSelectedSplitKey(firstUnpaid?.splitKey ?? null);
    } catch (e) {
      if (isFeatureNotEnabled(e)) { setModuleDisabled(true); return; }
      setError(`Seat split failed: ${message(e)}`);
    } finally {
      setBusy(false);
    }
  }

  async function loadItemsForSplit() {
    setError(null);
    setBusy(true);
    try {
      const ord = await ensureOrder();
      const items = await api<PosOrderItem[]>(`/v1/pos/orders/${ord.id}/items`);
      setSplitOrderItems(items);
      setItemAssignments((prev) => {
        const next: Record<string, number> = { ...prev };
        for (const it of items) {
          if (!next[it.id]) next[it.id] = 1;
        }
        return next;
      });
    } catch (e) {
      if (isFeatureNotEnabled(e)) { setModuleDisabled(true); return; }
      setError(`Could not load order items for split: ${message(e)}`);
    } finally {
      setBusy(false);
    }
  }

  async function runItemSplit() {
    setError(null);
    if (splitOrderItems.length === 0) {
      setError("Load order items first to assign them to sub-bills.");
      return;
    }
    const groups = buildItemSplitGroups(
      splitOrderItems.map((it) => it.id),
      itemAssignments,
    );
    setBusy(true);
    try {
      const ord = await ensureOrder();
      const raw = await api<SplitPlan & { splits?: SubBill[] }>(
        `/v1/pos/orders/${ord.id}/splits/items`,
        {
          method: "POST",
          body: { groups },
        },
      );
      const norm = normalizeSplitPlan(raw);
      setSplitPlan(norm);
      const firstUnpaid = norm.subBills.find((s) => s.status !== "PAID" && s.remainingPesewas > 0);
      setSelectedSplitKey(firstUnpaid?.splitKey ?? null);
    } catch (e) {
      if (isFeatureNotEnabled(e)) { setModuleDisabled(true); return; }
      setError(`Item split failed: ${message(e)}`);
    } finally {
      setBusy(false);
    }
  }

  const selectedSubBill = splitPlan
    ? splitPlan.subBills.find((s) => s.splitKey === selectedSplitKey) ?? null
    : null;

  if (moduleDisabled) {
    return (
      <div className="panel">
        <h3>POS Register</h3>
        <p className="notice warn">POS module is disabled in this environment (Stage 1).</p>
      </div>
    );
  }

  if (receipt) {
    return (
      <div className="panel" style={{ maxWidth: "560px" }}>
        <div className="checkout-status-card paid" style={{ textAlign: "left", marginTop: 0 }}>
          <div className="flex-row" style={{ gap: "0.75rem" }}>
            <span className="checkout-status-icon" style={{ margin: 0, color: "var(--ok)" }}>
              <IconCheckCircle size={22} />
            </span>
            <div>
              <h3 style={{ margin: 0, color: "inherit" }}>Sale complete</h3>
              <p className="small" style={{ margin: "0.15rem 0 0" }}>
                Order <strong className="mono">{receipt.order.orderNumber}</strong> · <strong className="mono">{formatMoney(receipt.order.totalPesewas)}</strong>
                {receipt.order.changePesewas > 0 && <> · <strong>Change {formatMoney(receipt.order.changePesewas)}</strong></>}
                {kdsTicket && <> · <span className="tag active">{formatKdsStatusLabel(kdsTicket.status)}</span></>}
              </p>
            </div>
          </div>
        </div>
        <pre className="receipt">{receipt.receipt.escposFormattedText}</pre>
        <div className="flex-row">
          <button onClick={() => { setReceipt(null); setReceiptLink(null); setKdsTicket(null); }}>New sale</button>
          <button type="button" className="secondary" onClick={() => void shareReceipt(receipt.order.id)}>Share receipt link</button>
          <button type="button" className="secondary" onClick={() => window.print()}>
            <IconPrinter size={15} /> Print receipt
          </button>
        </div>
        {error && <p className="notice error" role="alert">{error}</p>}
        {receiptLink && <label>Receipt link<input className="mono" readOnly value={receiptLink} onFocus={(e) => e.target.select()} /></label>}
      </div>
    );
  }

  return (
    <div>
      <PosTerminalBar
        merchantId={merchant.id}
        terminalId={terminal?.id ?? null}
        cashierId={cashier?.id ?? null}
        onSelectTerminal={setTerminal}
        onSelectCashier={setCashier}
        onModuleDisabled={disablePos}
        onActiveShiftChange={setActiveShift}
      />
      <OfflineSalesPanel
        merchantId={merchant.id}
        sale={unreachable && !order && !selectedTableOrderId && cart.length > 0 && terminal && cashier && orderType !== "DINE_IN"
          && effectiveDiscount === 0 && taxValid
          ? { branchId: terminal.branchId, terminalId: terminal.id, cashierId: cashier.id, lines: cart, taxPesewas: tax, totalPesewas: total, forKitchen: orderType !== "STANDARD" }
          : null}
        onSaved={clearDraftCart}
        onConnected={connected}
      />

      <div className="pos-layout">
        <div>
          <div className="flex-between" style={{ marginBottom: "0.65rem" }}>
            <h3 style={{ margin: 0 }}>Products</h3>
            <span className="small muted">{shown.length} of {catalog.length} items</span>
          </div>
          {loadError && <p className="notice error">{loadError}</p>}
          <div className="pos-search-wrap">
            <IconSearch size={16} />
            <input
              placeholder="Search product or scan barcode (Enter to add)"
              value={search}
              onChange={(e) => setSearch(e.target.value)}
              onKeyDown={(e) => {
                if (e.key === "Enter") {
                  const hit = catalog.find((r) => r.barcode === search.trim() || r.sku === search.trim());
                  if (hit) { add(hit); setSearch(""); }
                }
              }}
            />
          </div>
          {categories.length > 0 && (
            <div className="category-pills">
              <button
                type="button"
                className={`category-pill ${selectedCategory === "ALL" ? "active" : ""}`}
                onClick={() => setSelectedCategory("ALL")}
              >
                All
              </button>
              {categories.map((cat) => (
                <button
                  key={cat}
                  type="button"
                  className={`category-pill ${selectedCategory === cat ? "active" : ""}`}
                  onClick={() => setSelectedCategory(cat)}
                >
                  {cat}
                </button>
              ))}
            </div>
          )}
          {catalog.length === 0 && !loadError && (
            <div className="panel">
              <p className="muted" style={{ margin: 0 }}>No products yet. Add them in <strong>Inventory &amp; Stock</strong> to start ringing up sales.</p>
            </div>
          )}
          <div className="pos-items">
            {shown.map((r) => {
              const inCartQty = cartQtyByVariant.get(r.variantId) ?? 0;
              const isLow = r.trackInventory && Number(r.onHand) <= Number(r.reorderPoint);
              return (
                <button
                  key={r.variantId}
                  type="button"
                  className={`pos-item ${inCartQty > 0 ? "in-cart" : ""}`}
                  disabled={!!order}
                  onClick={() => add(r)}
                >
                  {inCartQty > 0 && <span className="pos-item-badge">{inCartQty}</span>}
                  <span className="pos-item-name">{itemLabel(r)}</span>
                  <div>
                    <div className="pos-item-price">{formatMoney(r.retailPricePesewas)}</div>
                    {r.trackInventory && (
                      <div className={`pos-item-stock ${isLow ? "low" : ""}`}>
                        {Number(r.onHand)} in stock
                      </div>
                    )}
                  </div>
                </button>
              );
            })}
          </div>

          {heldCarts.length > 0 && (
            <div className="panel" style={{ marginTop: "1rem" }}>
              <h4>Held Carts ({heldCarts.length})</h4>
              <div className="table-wrap" style={{ margin: 0 }}>
                <table className="grid">
                  <tbody>
                    {heldCarts.map((hc) => (
                      <tr key={hc.id}>
                        <td><strong>{hc.customerName ?? "Walk-in"}</strong></td>
                        <td className="num mono">{formatMoney(hc.totalPesewas)}</td>
                        <td className="num">
                          <button type="button" className="secondary small" disabled={busy} onClick={() => void recallCart(hc)}>
                            Recall
                          </button>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </div>
          )}
        </div>

        <div className="panel pos-cart-panel">
          <div className="flex-between" style={{ marginBottom: "0.75rem" }}>
            <h3 style={{ margin: 0 }}>Current Sale</h3>
            <div className="flex-row" style={{ gap: "0.4rem" }}>
              {cart.length > 0 && <span className="tag info">{cart.reduce((n, c) => n + c.qty, 0)} items</span>}
              {kdsTicket && <span className="tag active">{formatKdsStatusLabel(kdsTicket.status)}</span>}
            </div>
          </div>

          <div className="grid-2" style={{ marginBottom: "0.75rem" }}>
            <label style={{ margin: 0 }}>
              Order Type
              <select value={orderType} disabled={!!order || busy} onChange={(e) => { setTableOrder(null); setOrderType(e.target.value as OrderType); }}>
                {ORDER_TYPES.map((ot) => <option key={ot.value} value={ot.value}>{ot.label}</option>)}
              </select>
            </label>
            {orderType === "DINE_IN" && (
              <label style={{ margin: 0 }}>
                Table
                <select value={tableId} disabled={!!order || busy || tablesQuery.loading || !!tablesQuery.error} onChange={(e) => { setTableOrder(null); setTableId(e.target.value); }}>
                  <option value="">-- Select a table to continue --</option>
                  {tables.map((t) => (
                    <option key={t.id} value={t.id}>
                      Table {t.tableNumber} ({t.capacity} seats · {t.status})
                    </option>
                  ))}
                </select>
              </label>
            )}
          </div>

          {orderType === "DINE_IN" && (
            <div className="flex-row" style={{ marginBottom: "0.75rem" }}>
              <button type="button" className="small secondary" disabled={busy || tablesQuery.loading}
                onClick={() => { setTableOrder(null); setTableCash(""); reloadTables(); }}>Refresh tables</button>
              {tablesQuery.loading && <span className="small muted" role="status">Loading current tables…</span>}
              {tablesQuery.error && <span className="small" role="alert">Could not refresh tables. Try again.</span>}
            </div>
          )}

          {parkedNotice && <p className="notice ok" role="status">
            Order <strong>{parkedNotice.orderNumber}</strong> stayed open on table {parkedNotice.tableNumber}. Select that table and load its bill to continue.
            <button type="button" className="link small" onClick={() => setParkedNotice(null)}>Dismiss</button>
          </p>}

          {selectedTableOrderId && (
            <section className="notice" aria-label="Existing table bill">
              {!tableOrder && <p>To take payment, select a terminal, sign in with your cashier PIN, and open a shift.</p>}
              {!tableOrder && (
                <button type="button" disabled={busy || (cart.length > 0 && order?.id !== selectedTableOrderId)}
                  onClick={() => void loadTableOrder(selectedTableOrderId)}>Load existing table bill</button>
              )}
              {cart.length > 0 && order?.id !== selectedTableOrderId && <p>
                Clear this cart before loading the existing bill.{" "}
                <button type="button" disabled={!!order || busy} onClick={clearDraftCart}>Clear new cart</button>
              </p>}
              {tableOrder && (
                <>
                  <p>{tableOrder.orderNumber} · Balance due {formatMoney(tableOrder.totalPesewas - tableOrder.paidPesewas)}</p>
                  {tableOrder.status === "PAID" ? (
                    <button type="button" onClick={() => void finish(tableOrder)
                      .then(() => setTableOrder(null)).catch(e => setError(message(e)))}>Open receipt</button>
                  ) : tableCashBlock ? (
                    <p role="status">{tableCashBlock}</p>
                  ) : (
                    <>
                      <label>Cash received for table bill<input inputMode="decimal" value={tableCash}
                        onChange={e => setTableCash(e.target.value)} /></label>
                      <button type="button" disabled={busy} onClick={() => void acceptTableCash()}>Record table cash</button>
                    </>
                  )}
                </>
              )}
            </section>
          )}

          {cart.length === 0 ? (
            <div style={{ textAlign: "center", padding: "1.75rem 1rem", background: "var(--surface-alt)", borderRadius: "var(--radius-sm)", border: "1px dashed var(--line-strong)" }}>
              <p className="muted small" style={{ margin: 0 }}>Tap products on the left or scan a barcode to build the order.</p>
            </div>
          ) : (
            <div className="table-wrap" style={{ margin: "0 0 0.75rem" }}>
              <table className="grid">
                <tbody>
                  {cart.map((c) => (
                    <tr key={c.variantId}>
                      <td>
                        <strong style={{ fontSize: "0.85rem" }}>{c.label}</strong>
                        {orderType === "DINE_IN" && (
                          <input
                            type="number"
                            min={1}
                            placeholder="Seat #"
                            value={c.seatNumber ?? ""}
                            disabled={!!order}
                            onChange={(e) => setSeat(c.variantId, e.target.value ? Number(e.target.value) : null)}
                            style={{ width: "4.8rem", marginTop: "0.25rem", padding: "0.25rem 0.45rem", fontSize: "0.78rem" }}
                          />
                        )}
                      </td>
                      <td style={{ whiteSpace: "nowrap" }}>
                        <div className="qty-stepper">
                          <button type="button" disabled={!!order} onClick={() => setQty(c.variantId, c.qty - 1)} aria-label="Decrease quantity">−</button>
                          <span>{c.qty}</span>
                          <button type="button" disabled={!!order} onClick={() => setQty(c.variantId, c.qty + 1)} aria-label="Increase quantity">+</button>
                        </div>
                      </td>
                      <td className="num mono" style={{ fontWeight: 600 }}>{formatMoney(computeLineTotal(c))}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}

          <div className="grid-2">
            <label style={{ margin: 0 }}>Discount ({config.defaultCurrencySymbol})<input className="mono" inputMode="decimal" value={discount} disabled={!!order} onChange={(e) => setDiscount(e.target.value)} placeholder="0.00" /></label>
            <label style={{ margin: 0 }}>Tax %<input className="mono" inputMode="decimal" value={taxPercent} disabled={!!order} onChange={(e) => setTaxPercent(e.target.value)} /></label>
          </div>

          {effectiveDiscount > 0 && (
            <div style={{ marginTop: "0.5rem", padding: "0.55rem", background: "var(--surface-alt)", borderRadius: "var(--radius-sm)", border: "1px solid var(--line)" }}>
              <label style={{ margin: "0 0 0.4rem" }}>
                Discount Reason *
                <input
                  value={discountReason}
                  disabled={!!order}
                  onChange={(e) => setDiscountReason(e.target.value)}
                  placeholder="e.g. Loyalty promo, staff meal"
                />
              </label>
              <div className="grid-2">
                <label style={{ margin: 0 }}>
                  Manager Badge (optional)
                  <input
                    value={discountManagerBadge}
                    disabled={!!order}
                    onChange={(e) => setDiscountManagerBadge(e.target.value)}
                    placeholder="MGR-01"
                  />
                </label>
                <label style={{ margin: 0 }}>
                  Manager PIN (if above limit)
                  <input
                    type="password"
                    inputMode="numeric"
                    value={discountManagerPin}
                    disabled={!!order}
                    onChange={(e) => setDiscountManagerPin(e.target.value)}
                    placeholder="PIN"
                  />
                </label>
              </div>
            </div>
          )}

          <div className="pos-totals-box">
            <dl className="confirm">
              <dt>Subtotal</dt><dd className="mono">{formatMoney(subtotal)}</dd>
              {effectiveDiscount > 0 && <><dt>Discount</dt><dd className="mono">-{formatMoney(effectiveDiscount)}</dd></>}
              {tax > 0 && <><dt>Tax ({taxPercent}%)</dt><dd className="mono">{formatMoney(tax)}</dd></>}
              <dt><strong style={{ color: "var(--ink)", fontSize: "0.95rem" }}>Total</strong></dt>
              <dd><strong className="mono" style={{ color: "var(--green-deep)", fontSize: "1.15rem" }}>{formatMoney(total)}</strong></dd>
            </dl>
          </div>

          {error && <p className="notice error" role="alert">{error}</p>}

          {order && order.status !== "PAID" && (
            <div style={{ marginBottom: "0.65rem" }}>
              <div className="flex-between" style={{ gap: "0.5rem" }}>
                <span className="small muted">
                  Order <strong className="mono">{order.orderNumber}</strong> ({order.status})
                </span>
                <div className="flex-row" style={{ gap: "0.4rem" }}>
                  {orderType !== "STANDARD" && !kdsTicket && (
                    <button
                      type="button"
                      className="secondary small"
                      style={{ margin: 0 }}
                      disabled={busy}
                      onClick={() => void fireCurrentOrder()}
                    >
                      <IconChefHat size={14} /> Send to Kitchen
                    </button>
                  )}
                  {kdsTicket && orderType === "DINE_IN" && !splitPlan && !tenderAttempted.current && (
                    <button type="button" className="secondary small" disabled={busy}
                      onClick={() => void parkKitchenOrder()}>Keep table order open and start next</button>
                  )}
                  <button
                    type="button"
                    className="secondary small"
                    style={{ margin: 0 }}
                    disabled={busy}
                    onClick={() => {
                      setError(null);
                      setVoidRefundPayments(false);
                      setVoidModalOpen((open) => !open);
                    }}
                  >
                    Void / New Order
                  </button>
                </div>
              </div>

              {voidModalOpen && (
                <form
                  onSubmit={(e) => {
                    e.preventDefault();
                    void voidCurrentOrder();
                  }}
                  style={{
                    marginTop: "0.55rem",
                    padding: "0.65rem",
                    background: "var(--surface-alt)",
                    borderRadius: "var(--radius-sm)",
                    border: "1px solid var(--line-strong)",
                  }}
                >
                  <div className="small" style={{ fontWeight: 600, marginBottom: "0.4rem" }}>
                    Void Order {order.orderNumber} (Manager Approval Required)
                  </div>
                  <label style={{ margin: "0 0 0.4rem" }}>
                    Reason *
                    <input
                      value={voidReason}
                      onChange={(e) => setVoidReason(e.target.value)}
                      placeholder="e.g. Customer cancelled, wrong entry"
                      required
                    />
                  </label>
                  <div className="grid-2" style={{ marginBottom: "0.45rem" }}>
                    <label style={{ margin: 0 }}>
                      Manager Badge (optional)
                      <input
                        value={voidManagerBadge}
                        onChange={(e) => setVoidManagerBadge(e.target.value)}
                        placeholder="MGR-01"
                      />
                    </label>
                    <label style={{ margin: 0 }}>
                      Manager PIN *
                      <input
                        type="password"
                        inputMode="numeric"
                        value={voidManagerPin}
                        onChange={(e) => setVoidManagerPin(e.target.value)}
                        placeholder="Manager PIN"
                        required
                      />
                    </label>
                  </div>
                  {order.status === "PARTIAL" && (
                    <label className="flex-row small" style={{ gap: "0.4rem", margin: "0 0 0.45rem", cursor: "pointer" }}>
                      <input
                        type="checkbox"
                        checked={voidRefundPayments}
                        onChange={(e) => setVoidRefundPayments(e.target.checked)}
                        style={{ width: "auto", margin: 0 }}
                      />
                      Refund partial payments ({formatMoney(order.paidPesewas)})
                    </label>
                  )}
                  <div className="flex-row" style={{ gap: "0.4rem" }}>
                    <button type="submit" className="small" style={{ margin: 0 }} disabled={busy}>
                      Confirm Void
                    </button>
                    <button
                      type="button"
                      className="secondary small"
                      style={{ margin: 0 }}
                      disabled={busy}
                      onClick={() => {
                        setVoidModalOpen(false);
                        setVoidReason("");
                        setVoidManagerBadge("");
                        setVoidManagerPin("");
                        setVoidRefundPayments(false);
                      }}
                    >
                      Cancel
                    </button>
                  </div>
                </form>
              )}
            </div>
          )}

          {cart.length > 0 && !order && (
            <div className="flex-row" style={{ marginBottom: "0.65rem" }}>
              <input
                placeholder="Hold name / table"
                value={holdCustomer}
                onChange={(e) => setHoldCustomer(e.target.value)}
                style={{ width: "auto", flex: "1 1 120px", margin: 0 }}
              />
              <button type="button" className="secondary small" style={{ margin: 0 }} disabled={busy} onClick={() => void holdCurrentCart()}>
                Hold Cart
              </button>
              {orderType !== "STANDARD" && (
                <button
                  type="button"
                  className="secondary small"
                  style={{ margin: 0 }}
                  disabled={busy}
                  onClick={() => void fireCurrentOrder()}
                >
                  <IconChefHat size={14} /> Send to Kitchen
                </button>
              )}
            </div>
          )}

          {cart.length > 0 && (
            <details style={{ marginBottom: "0.6rem" }} open={!!splitPlan}>
              <summary className="small muted" style={{ cursor: "pointer", fontWeight: 600 }}>
                Split Bill {splitPlan ? `(${splitPlan.subBills.filter((s) => s.status === "PAID").length}/${splitPlan.subBills.length} paid)` : ""}
              </summary>
              <div className="flex-row" style={{ marginTop: "0.5rem", gap: "0.35rem" }}>
                {(
                  [
                    ["EVEN", "Even"],
                    ["SEAT", "By Seat"],
                    ["ITEM", "By Item"],
                  ] as const
                ).map(([m, lbl]) => (
                  <button
                    key={m}
                    type="button"
                    className={splitMode === m ? "small" : "secondary small"}
                    style={{ margin: 0 }}
                    onClick={() => {
                      setSplitMode(m);
                      if (m === "ITEM" && splitOrderItems.length === 0) {
                        void loadItemsForSplit();
                      }
                    }}
                  >
                    {lbl}
                  </button>
                ))}
              </div>

              {splitMode === "EVEN" && (
                <div className="flex-row" style={{ marginTop: "0.5rem" }}>
                  <input
                    type="number"
                    min={2}
                    value={splitCount}
                    onChange={(e) => setSplitCount(e.target.value)}
                    style={{ width: "4.5rem", margin: 0 }}
                    aria-label="Number of even splits"
                  />
                  <button type="button" className="secondary small" style={{ margin: 0 }} disabled={busy} onClick={() => void runEvenSplit()}>
                    Create Even Split
                  </button>
                </div>
              )}

              {splitMode === "SEAT" && (
                <div className="flex-row" style={{ marginTop: "0.5rem" }}>
                  <button type="button" className="secondary small" style={{ margin: 0 }} disabled={busy} onClick={() => void runSeatSplit()}>
                    Create Seat Split
                  </button>
                </div>
              )}

              {splitMode === "ITEM" && (
                <div style={{ marginTop: "0.5rem" }}>
                  <div className="flex-between" style={{ marginBottom: "0.4rem" }}>
                    <span className="small muted">Sub-bills: <strong>{itemBillCount}</strong></span>
                    <div className="flex-row" style={{ gap: "0.35rem" }}>
                      <button type="button" className="secondary small" style={{ margin: 0 }} onClick={() => setItemBillCount((n) => Math.max(2, n - 1))}>−</button>
                      <button type="button" className="secondary small" style={{ margin: 0 }} onClick={() => setItemBillCount((n) => Math.min(8, n + 1))}>+</button>
                      <button type="button" className="secondary small" style={{ margin: 0 }} disabled={busy} onClick={() => void loadItemsForSplit()}>
                        Refresh Items
                      </button>
                    </div>
                  </div>
                  {splitOrderItems.length === 0 ? (
                    <p className="small muted">Click Refresh Items to assign items to sub-bills.</p>
                  ) : (
                    <>
                      <table className="grid" style={{ marginBottom: "0.5rem" }}>
                        <tbody>
                          {splitOrderItems.map((it) => (
                            <tr key={it.id}>
                              <td className="small">
                                <strong>{Number(it.quantity)}× {it.itemName}</strong>{" "}
                                <span className="mono muted">({formatMoney(it.totalPesewas)})</span>
                              </td>
                              <td className="num">
                                <select
                                  value={itemAssignments[it.id] ?? 1}
                                  onChange={(e) => setItemAssignments((prev) => ({ ...prev, [it.id]: Number(e.target.value) }))}
                                  style={{ width: "auto", margin: 0, padding: "0.2rem 0.4rem", fontSize: "0.8rem" }}
                                  aria-label={`Assign ${it.itemName} to bill`}
                                >
                                  {Array.from({ length: itemBillCount }, (_, idx) => idx + 1).map((billNum) => (
                                    <option key={billNum} value={billNum}>Bill {billNum}</option>
                                  ))}
                                </select>
                              </td>
                            </tr>
                          ))}
                        </tbody>
                      </table>
                      <button type="button" className="secondary small" style={{ margin: 0 }} disabled={busy} onClick={() => void runItemSplit()}>
                        Save Item Split
                      </button>
                    </>
                  )}
                </div>
              )}

              {splitPlan && splitPlan.subBills.length > 0 && (
                <div style={{ marginTop: "0.65rem" }}>
                  <div className="flex-between" style={{ marginBottom: "0.35rem" }}>
                    <span className="small muted">Select a sub-bill to pay below:</span>
                    {selectedSplitKey && (
                      <button type="button" className="secondary small" style={{ margin: 0 }} onClick={() => setSelectedSplitKey(null)}>
                        Clear Selection
                      </button>
                    )}
                  </div>
                  <table className="grid" style={{ margin: 0 }}>
                    <tbody>
                      {splitPlan.subBills.map((sb) => {
                        const isPaid = sb.status === "PAID" || sb.remainingPesewas <= 0;
                        const isSelected = sb.splitKey === selectedSplitKey;
                        return (
                          <tr key={sb.splitKey}>
                            <td className="small">
                              <strong>{sb.label}</strong>
                              <div className="muted">
                                Total <span className="mono">{formatMoney(sb.amountPesewas)}</span> · Paid <span className="mono">{formatMoney(sb.paidPesewas)}</span>
                              </div>
                            </td>
                            <td className="num">
                              <span className={`tag ${isPaid ? "active" : sb.status === "PARTIAL" ? "pending" : "info"}`}>
                                {sb.status}
                              </span>
                            </td>
                            <td className="num">
                              {!isPaid && (
                                <button
                                  type="button"
                                  className={isSelected ? "small" : "secondary small"}
                                  style={{ margin: 0 }}
                                  onClick={() => setSelectedSplitKey(sb.splitKey)}
                                >
                                  {isSelected ? "Selected" : `Pay ${formatMoney(sb.remainingPesewas)}`}
                                </button>
                              )}
                            </td>
                          </tr>
                        );
                      })}
                    </tbody>
                  </table>
                </div>
              )}
            </details>
          )}

          {cart.length > 0 && !selectedTableOrderId && (
            <PosTenderPanel
              merchantId={merchant.id}
              terminalId={terminal?.id ?? null}
              totalPesewas={total}
              ensureOrder={ensureTenderOrder}
              onOrderPaid={finish}
              onModuleDisabled={disablePos}
              onClearCart={() => {
                clearDraftCart();
                setOrder(null);
                setSplitPlan(null);
                setSelectedSplitKey(null);
                setSplitOrderItems([]);
                setItemAssignments({});
              }}
              hasOrder={!!order}
              order={order}
              splitKey={selectedSubBill?.splitKey ?? null}
              splitLabel={selectedSubBill?.label ?? null}
              splitAmountPesewas={selectedSubBill?.remainingPesewas ?? null}
              onPartialPaid={handlePartialPaid}
            />
          )}
        </div>
      </div>
    </div>
  );
}

// =============================================================================================== Floor plan

export { FloorPlanView } from "./pos/FloorPlanView";

// =============================================================================================== Invoices & quotes

interface Invoice { id: string; invoiceNumber: string; customerName: string; issueDate: string; dueDate: string; currency: string; totalPesewas: number; paidAmountPesewas: number; status: string }
interface Quote { id: string; quoteNumber: string; customerName: string; issueDate: string; expiryDate: string; totalPesewas: number; status: string; convertedInvoiceId: string | null }
interface DocLine { description: string; quantity: string; price: string; tax: string }

export function InvoicesAndQuotes({ merchantId, callerSubject }: { merchantId: string; callerSubject?: string }) {
  const invoicesQuery = useApiQuery<Invoice[]>(`/v1/invoicing/invoices/merchant/${merchantId}`);
  const quotesQuery = useApiQuery<Quote[]>(`/v1/invoicing/quotes/merchant/${merchantId}`);
  const invoices = invoicesQuery.data ?? [];
  const quotes = quotesQuery.data ?? [];
  const reloadInvoices = invoicesQuery.reload;
  const reloadQuotes = quotesQuery.reload;
  const [creating, setCreating] = useState<"invoice" | "quote" | null>(null);
  const [customer, setCustomer] = useState({ name: "", phone: "", email: "", due: "" });
  const [lines, setLines] = useState<DocLine[]>([{ description: "", quantity: "1", price: "", tax: config.defaultTaxPercent }]);
  const [invoiceView, setInvoiceView] = useState<{ merchantId: string; invoiceId: string } | null>(null);
  const invoiceViewTrigger = useRef<HTMLButtonElement | null>(null);
  const [payment, setPayment] = useState<{ invoice: Invoice; amount: string; method: InvoicePaymentMethod } | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const createKeyRef = useRef<{ sig: string; key: string } | null>(null);
  const [createUnconfirmed, setCreateUnconfirmed] = useState(false);
  const paymentScope = callerSubject && callerSubject !== "authenticated"
    ? invoicePaymentStorageKey(merchantId, callerSubject) : null;
  const [recovery, setRecovery] = useState<PendingInvoicePayment | null>(null);
  const [retryStorage, setRetryStorage] = useState<"loading" | "ready" | "unavailable">("loading");
  const paymentSending = useRef(false);
  const [paymentNotice, setPaymentNotice] = useState<string | null>(null);
  const recoveryInvoice = recovery && invoices.find((inv) => inv.id === recovery.invoiceId);
  useEffect(() => {
    try {
      setRecovery(paymentScope ? readPendingInvoicePayment(window.sessionStorage, paymentScope) : null);
      setRetryStorage(paymentScope ? "ready" : "unavailable");
    } catch {
      setRetryStorage("unavailable");
    }
  }, [paymentScope]);

  async function create(e: React.FormEvent) {
    e.preventDefault();
    if (busy || !creating) return;
    setError(null);
    const items = [];
    for (const l of lines) {
      const price = money(l.price), qty = Number(l.quantity), tax = Number(l.tax);
      if (!l.description.trim() || !price || !(qty > 0) || !(tax >= 0 && tax <= 100)) { setError("Each line needs a description, quantity, price and a tax % from 0 to 100"); return; }
      items.push({ description: l.description.trim(), quantity: qty, unitPricePesewas: price, taxRateBps: Math.round(tax * 100), discountPesewas: 0 });
    }
    const path = creating === "invoice" ? "/v1/invoicing/invoices" : "/v1/invoicing/quotes";
    const body = { merchantId, customerName: customer.name.trim(), customerPhone: customer.phone.trim() || null,
      customerEmail: customer.email.trim() || null, customerTin: null, issueDate: null, dueDate: customer.due || null, items, notes: null };
    const sig = path + JSON.stringify(body);
    if (createKeyRef.current?.sig !== sig) createKeyRef.current = { sig, key: newKey() };
    setBusy(true);
    try {
      await api(path, { body, idempotencyKey: createKeyRef.current.key });
      createKeyRef.current = null;
      setCreateUnconfirmed(false);
      setCreating(null); setCustomer({ name: "", phone: "", email: "", due: "" }); setLines([{ description: "", quantity: "1", price: "", tax: config.defaultTaxPercent }]);
      reloadInvoices(); reloadQuotes();
    } catch (err) {
      const uncertain = !(err instanceof ApiError) || err.status === 408 || err.status >= 500
        || err.code === "invalid_response" || err.code === "idempotency_in_progress";
      if (uncertain || createUnconfirmed) {
        setCreateUnconfirmed(true);
        setError(`Couldn't confirm whether the ${creating} was saved. Retry the same request rather than creating another.`);
      } else setError(message(err));
    } finally { setBusy(false); }
  }

  async function convert(q: Quote) {
    if (busy || createUnconfirmed) return;
    setError(null);
    setBusy(true);
    try { await api(`/v1/invoicing/quotes/${q.id}/convert`, { body: {} }); reloadInvoices(); reloadQuotes(); }
    catch (err) { setError(message(err)); }
    finally { setBusy(false); }
  }

  async function recordPayment(e: React.FormEvent, retry = false) {
    e.preventDefault();
    if (!paymentScope || retryStorage !== "ready" || busy || paymentSending.current || createUnconfirmed) return;
    setError(null);
    setPaymentNotice(null);

    let attempt: PendingInvoicePayment;
    try {
      const saved = readPendingInvoicePayment(window.sessionStorage, paymentScope);
      if (saved && (!retry || saved.key !== recovery?.key)) {
        setRecovery(saved);
        setPayment(null);
        return;
      }
      if (retry) {
        if (!saved) {
          setRecovery(null);
          reloadInvoices();
          return;
        }
        if (!recoveryInvoice) return;
        attempt = saved;
      } else {
        if (!payment || recovery) return;
        const amountPesewas = money(payment.amount);
        if (!amountPesewas) { setError("Enter the amount received"); return; }
        attempt = { invoiceId: payment.invoice.id, amountPesewas, method: payment.method, key: newKey() };
        // Save before sending: a reload can happen before fetch tells us the outcome.
        window.sessionStorage.setItem(paymentScope, JSON.stringify(attempt));
      }
    } catch {
      setRetryStorage("unavailable");
      return;
    }

    paymentSending.current = true;
    setBusy(true);
    const clearAttempt = () => {
      try {
        clearPendingInvoicePayment(window.sessionStorage, paymentScope, attempt.key);
        setRecovery(null);
      } catch {
        setRetryStorage("unavailable");
      }
    };
    try {
      const response = await api<{ id: string; paidAmountPesewas: number }>(`/v1/invoicing/invoices/${attempt.invoiceId}/payments`, {
        body: { amountPesewas: attempt.amountPesewas, method: attempt.method },
        idempotencyKey: attempt.key,
      });
      if (response?.id !== attempt.invoiceId || !Number.isSafeInteger(response.paidAmountPesewas)
        || response.paidAmountPesewas < attempt.amountPesewas) {
        throw new Error("Invoice receipt was not confirmed.");
      }
      clearAttempt();
      if (invoiceView?.invoiceId === attempt.invoiceId) setInvoiceView(null);
      setPayment(null);
      setPaymentNotice("Invoice payment recorded.");
      reloadInvoices();
    } catch (err) {
      if (invoicePaymentNotRecorded(err)) {
        clearAttempt();
        setError(message(err));
        reloadInvoices();
      } else {
        setRecovery(attempt);
        setPayment(null);
        setError("Couldn't confirm whether the payment was recorded. Retry the saved payment instead of recording it again.");
      }
    } finally {
      paymentSending.current = false;
      setBusy(false);
    }
  }

  const statusTag = (s: string) => s === "PAID" ? "active" : s === "PARTIALLY_PAID" || s === "ISSUED" || s === "DRAFT" ? "pending" : s === "CONVERTED" ? "info" : "failed";

  return (
    <div>
      <div className="flex-row">
        <button disabled={busy || createUnconfirmed} onClick={() => { createKeyRef.current = null; setCreating("invoice"); }}>New invoice</button>
        <button className="secondary" disabled={busy || createUnconfirmed} onClick={() => { createKeyRef.current = null; setCreating("quote"); }}>New quote</button>
      </div>
      {error && <p className="error" role="alert">{error}</p>}
      <button type="button" className="small secondary" disabled={busy || invoicesQuery.loading || quotesQuery.loading} onClick={() => { reloadInvoices(); reloadQuotes(); }}>Refresh invoices and quotes</button>
      {creating && (
        <form className="panel" onSubmit={create} style={{ marginTop: "1rem" }}>
          <h4>{creating === "invoice" ? "New invoice" : "New quote"}</h4>
          <fieldset disabled={busy || createUnconfirmed} style={{ border: 0, margin: 0, padding: 0 }}>
          <div className="grid-2">
            <label>Customer name<input value={customer.name} onChange={(e) => setCustomer({ ...customer, name: e.target.value })} required /></label>
            <label>Phone<input value={customer.phone} onChange={(e) => setCustomer({ ...customer, phone: e.target.value })} /></label>
            <label>Email<input type="email" value={customer.email} onChange={(e) => setCustomer({ ...customer, email: e.target.value })} /></label>
            <label>{creating === "invoice" ? "Due date" : "Valid until"}<input type="date" value={customer.due} onChange={(e) => setCustomer({ ...customer, due: e.target.value })} /></label>
          </div>
          {lines.map((l, i) => (
            <div key={i} className="doc-line">
              <input aria-label="Description" placeholder="Description" value={l.description} onChange={(e) => setLines(lines.map((x, j) => j === i ? { ...x, description: e.target.value } : x))} />
              <input aria-label="Quantity" inputMode="decimal" value={l.quantity} onChange={(e) => setLines(lines.map((x, j) => j === i ? { ...x, quantity: e.target.value } : x))} />
              <input aria-label={`Unit price ${config.defaultCurrencySymbol}`} placeholder="Price" inputMode="decimal" value={l.price} onChange={(e) => setLines(lines.map((x, j) => j === i ? { ...x, price: e.target.value } : x))} />
              <input aria-label="Tax %" inputMode="decimal" value={l.tax} onChange={(e) => setLines(lines.map((x, j) => j === i ? { ...x, tax: e.target.value } : x))} />
              {lines.length > 1 && <button type="button" className="secondary small" onClick={() => setLines(lines.filter((_, j) => j !== i))}>Remove</button>}
            </div>
          ))}
          <p className="small muted">Columns: description · quantity · unit price ({config.defaultCurrencySymbol}) · tax %</p>
          <button type="button" className="secondary" onClick={() => setLines([...lines, { description: "", quantity: "1", price: "", tax: config.defaultTaxPercent }])}>Add line</button>
          </fieldset>
          <button type="submit" disabled={busy}>{busy ? "Saving…" : createUnconfirmed ? "Retry save" : "Save"}</button>
          <button type="button" className="secondary" disabled={busy || createUnconfirmed}
            onClick={() => { createKeyRef.current = null; setCreating(null); }}>Cancel</button>
        </form>
      )}
      <h3>Invoices</h3>
      {paymentNotice && <p className="notice" role="status">{paymentNotice}</p>}
      {retryStorage === "unavailable" && <p className="notice error" role="alert">
        Payment recording is unavailable because this tab cannot keep a recovery record for your account. Check the invoice before recording the payment elsewhere.
      </p>}
      {recovery && <form className="panel" onSubmit={(e) => void recordPayment(e, true)}>
        <h4>Unconfirmed invoice payment{recoveryInvoice ? ` for ${recoveryInvoice.invoiceNumber}` : ""}</h4>
        {recoveryInvoice && <p>{formatMoney(recovery.amountPesewas, recoveryInvoice.currency)} · {
          { CASH: "Cash", BANK: "Bank transfer", MOMO: "Mobile money" }[recovery.method]
        }</p>}
        <p className="muted">Retry sends the original amount and method. Do not enter another payment for the same receipt.</p>
        {!recoveryInvoice && !invoicesQuery.loading && <p className="muted">The invoice is unavailable. Refresh invoices before retrying.</p>}
        <button type="submit" disabled={busy || createUnconfirmed || retryStorage !== "ready" || !recoveryInvoice}>
          {busy ? "Saving…" : "Retry saved payment"}
        </button>
      </form>}
      {invoicesQuery.loading ? <p className="muted" role="status">Loading invoices…</p> : invoicesQuery.error ? <p className="notice error" role="alert">Invoices unavailable. {invoicesQuery.error}</p> : invoices.length === 0 ? <p className="muted">No invoices yet.</p> : (
        <table className="grid">
          <thead><tr><th>Number</th><th>Customer</th><th>Due</th><th>Total</th><th>Paid</th><th>Status</th><th /></tr></thead>
          <tbody>{invoices.map((inv) => (
            <tr key={inv.id}>
              <td className="mono">{inv.invoiceNumber}</td><td>{inv.customerName}</td><td className="small">{inv.dueDate}</td>
              <td>{formatMoney(inv.totalPesewas, inv.currency)}</td><td>{formatMoney(inv.paidAmountPesewas, inv.currency)}</td>
              <td><span className={`tag ${statusTag(inv.status)}`}>{inv.status.replace("_", " ").toLowerCase()}</span></td>
              <td><button type="button" className="secondary small" onClick={(event) => { invoiceViewTrigger.current = event.currentTarget; setInvoiceView({ merchantId, invoiceId: inv.id }); }}>View invoice</button>{" "}{inv.status !== "PAID" && inv.status !== "VOID" && <button className="secondary small" disabled={busy || createUnconfirmed || !!recovery || retryStorage !== "ready"} onClick={() => { setPaymentNotice(null); setPayment({ invoice: inv, amount: ((inv.totalPesewas - inv.paidAmountPesewas) / 100).toFixed(2), method: "CASH" }); }}>Record payment</button>}</td>
            </tr>))}</tbody>
        </table>
      )}
      {invoiceView?.merchantId === merchantId && <InvoicePreview key={invoiceView.invoiceId} invoiceId={invoiceView.invoiceId} onClose={() => { setInvoiceView(null); invoiceViewTrigger.current?.focus(); }} />}
      {payment && !recovery && (
        <form className="panel" onSubmit={(e) => void recordPayment(e)} style={{ marginTop: "1rem" }}>
          <h4>Payment received for {payment.invoice.invoiceNumber}</h4>
          <p className="small muted">Record money you already received. ELEPAY does not collect invoice payments for you yet.</p>
          <label>Amount ({payment.invoice.currency})<input disabled={busy} inputMode="decimal" value={payment.amount} onChange={(e) => setPayment({ ...payment, amount: e.target.value })} /></label>
          <label>Received by<select disabled={busy} value={payment.method} onChange={(e) => setPayment({ ...payment, method: e.target.value as InvoicePaymentMethod })}>
            <option value="CASH">Cash</option><option value="BANK">Bank transfer</option><option value="MOMO">Mobile money</option></select></label>
          <button type="submit" disabled={busy || createUnconfirmed || retryStorage !== "ready"}>{busy ? "Saving…" : "Save payment"}</button>
          <button type="button" className="secondary" disabled={busy || createUnconfirmed} onClick={() => setPayment(null)}>Cancel</button>
        </form>
      )}
      <h3>Quotes</h3>
      {quotesQuery.loading ? <p className="muted" role="status">Loading quotes…</p> : quotesQuery.error ? <p className="notice error" role="alert">Quotes unavailable. {quotesQuery.error}</p> : quotes.length === 0 ? <p className="muted">No quotes yet.</p> : (
        <table className="grid">
          <thead><tr><th>Number</th><th>Customer</th><th>Valid until</th><th>Total</th><th>Status</th><th /></tr></thead>
          <tbody>{quotes.map((q) => (
            <tr key={q.id}>
              <td className="mono">{q.quoteNumber}</td><td>{q.customerName}</td><td className="small">{q.expiryDate}</td>
              <td>{formatMoney(q.totalPesewas)}</td><td><span className={`tag ${statusTag(q.status)}`}>{q.status.toLowerCase()}</span></td>
              <td>{!q.convertedInvoiceId && !["CONVERTED", "DECLINED", "EXPIRED"].includes(q.status.toUpperCase()) && <button className="secondary small" disabled={busy || createUnconfirmed} onClick={() => void convert(q)}>Turn into invoice</button>}</td>
            </tr>))}</tbody>
        </table>
      )}
    </div>
  );
}

// =============================================================================================== Customers & loyalty

interface Customer { id: string; customerCode: string; fullName: string; phone: string; email: string | null; totalSpendPesewas: number;
  transactionCount: number; rfmSegment: string; loyaltyTier: string; pointsBalance: number; lastPurchaseAt: string | null }

export function loyaltyActionBody(kind: "purchase" | "redeem", value: string): { amountPesewas: number } | { points: number } | null {
  if (kind === "purchase") {
    const amountPesewas = money(value);
    return amountPesewas ? { amountPesewas } : null;
  }
  if (!/^\d+$/.test(value.trim())) return null;
  const points = Number(value.trim());
  return Number.isSafeInteger(points) && points > 0 ? { points } : null;
}

export function CustomersAndLoyalty({ merchantId }: { merchantId: string }) {
  const list = useApiQuery<Customer[]>(`/v1/customers/merchant/${merchantId}`);
  const customers = list.data ?? [];
  const [form, setForm] = useState({ name: "", phone: "", email: "" });
  const [adding, setAdding] = useState(false);
  const [action, setAction] = useState<{ customer: Customer; kind: "purchase" | "redeem"; value: string } | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [search, setSearch] = useState("");
  const [busy, setBusy] = useState(false);
  const [actionUnconfirmed, setActionUnconfirmed] = useState(false);
  const actionKeyRef = useRef<{ sig: string; key: string } | null>(null);
  const shown = customers.filter((c) => `${c.fullName} ${c.phone} ${c.customerCode}`.toLowerCase().includes(search.toLowerCase()));

  async function add(e: React.FormEvent) {
    e.preventDefault(); if (busy || actionUnconfirmed) return; setError(null);
    setBusy(true);
    try { await api("/v1/customers", { body: { merchantId, fullName: form.name, phone: form.phone, email: form.email || null, address: null } });
      setForm({ name: "", phone: "", email: "" }); setAdding(false); list.reload(); }
    catch (err) { setError(message(err)); }
    finally { setBusy(false); }
  }

  async function act(e: React.FormEvent) {
    e.preventDefault(); if (!action || busy) return; setError(null); setNotice(null);
    const body = loyaltyActionBody(action.kind, action.value);
    if (!body) { setError(action.kind === "purchase" ? "Enter the purchase amount" : "Enter whole points to redeem"); return; }
    const sig = `${action.customer.id}:${action.kind}:${JSON.stringify(body)}`;
    if (actionKeyRef.current?.sig !== sig) {
      actionKeyRef.current = { sig, key: newKey() };
    }
    const idempotencyKey = actionKeyRef.current.key;
    setBusy(true);
    try {
      if ("amountPesewas" in body) {
        const r = await api<{ pointsDelta: number; newPointsBalance: number }>(`/v1/customers/${action.customer.id}/purchases`, { body, idempotencyKey });
        setNotice(`${action.customer.fullName} earned ${r.pointsDelta} points (now ${r.newPointsBalance}).`);
      } else {
        const r = await api<{ newPointsBalance: number; monetaryEquivalentPesewas: number }>(`/v1/customers/${action.customer.id}/redeem`, { body, idempotencyKey });
        setNotice(`Redeemed ${body.points} points (worth ${formatMoney(r.monetaryEquivalentPesewas)} off). ${r.newPointsBalance} points left.`);
      }
      actionKeyRef.current = null;
      setActionUnconfirmed(false);
      setAction(null);
      list.reload();
    } catch (err) {
      const uncertain = !(err instanceof ApiError) || err.status === 408 || err.status >= 500
        || err.code === "invalid_response" || err.code === "idempotency_in_progress";
      if (uncertain || actionUnconfirmed) {
        setActionUnconfirmed(true);
        setError("Couldn't confirm this loyalty update. Retry the same action before making another one.");
      } else {
        setError(message(err));
      }
    } finally { setBusy(false); }
  }

  return (
    <div>
      <div className="flex-between">
        <h3>Customers &amp; loyalty</h3>
        <button disabled={busy || actionUnconfirmed} onClick={() => setAdding(!adding)}>{adding ? "Close" : "Add customer"}</button>
      </div>
      <p className="small muted">Customers earn points on what they spend and can redeem them for a discount. Store credit and gift cards are not offered:
        they hold customer money, which needs Bank of Ghana approval first.</p>
      {error && <p className="error" role="alert">{error}</p>}
      {list.error && <p className="error" role="alert">Couldn't load customers. {list.error} <button type="button" className="secondary small" onClick={list.reload}>Refresh customers</button></p>}
      {notice && <p className="notice ok">{notice}</p>}
      {adding && (
        <form className="panel" onSubmit={add}>
          <div className="grid-2">
            <label>Name<input value={form.name} onChange={(e) => setForm({ ...form, name: e.target.value })} required /></label>
            <label>Phone<input value={form.phone} onChange={(e) => setForm({ ...form, phone: e.target.value })} required placeholder="024 000 0000" /></label>
            <label>Email<input type="email" value={form.email} onChange={(e) => setForm({ ...form, email: e.target.value })} /></label>
          </div>
          <button type="submit" disabled={busy || actionUnconfirmed}>{busy ? "Saving…" : "Save customer"}</button>
        </form>
      )}
      <input placeholder="Search by name or phone" value={search} onChange={(e) => setSearch(e.target.value)} style={{ margin: ".8rem 0" }} />
      {list.loading ? <p className="muted" role="status">Loading customers…</p> : list.error ? null : customers.length === 0 ? <p className="muted">No customers yet.</p> : (
        <table className="grid">
          <thead><tr><th>Customer</th><th>Phone</th><th>Spent</th><th>Visits</th><th>Tier</th><th>Points</th><th /></tr></thead>
          <tbody>{shown.map((c) => (
            <tr key={c.id}>
              <td>{c.fullName}<div className="small muted">{c.customerCode}</div></td><td className="small">{c.phone}</td>
              <td>{formatMoney(c.totalSpendPesewas)}</td><td>{c.transactionCount}</td>
              <td><span className="tag info">{c.loyaltyTier.toLowerCase()}</span></td><td>{c.pointsBalance}</td>
              <td style={{ whiteSpace: "nowrap" }}>
                <button className="secondary small" disabled={busy || actionUnconfirmed} onClick={() => { actionKeyRef.current = null; setAction({ customer: c, kind: "purchase", value: "" }); }}>Record purchase</button>
                <button className="secondary small" disabled={busy || actionUnconfirmed || c.pointsBalance <= 0} onClick={() => { actionKeyRef.current = null; setAction({ customer: c, kind: "redeem", value: "" }); }}>Redeem</button>
              </td>
            </tr>))}</tbody>
        </table>
      )}
      {action && (
        <form className="panel" onSubmit={act} style={{ marginTop: "1rem" }}>
          <h4>{action.kind === "purchase" ? `Purchase by ${action.customer.fullName}` : `Redeem points for ${action.customer.fullName} (${action.customer.pointsBalance} available)`}</h4>
          <label>{action.kind === "purchase" ? `Amount spent (${config.defaultCurrencySymbol})` : "Points"}<input inputMode={action.kind === "purchase" ? "decimal" : "numeric"} disabled={busy || actionUnconfirmed} value={action.value} onChange={(e) => setAction({ ...action, value: e.target.value })} required /></label>
          <button type="submit" disabled={busy}>{busy ? "Saving…" : actionUnconfirmed ? "Retry loyalty update" : "Save"}</button>
          <button type="button" className="secondary" disabled={busy || actionUnconfirmed} onClick={() => { actionKeyRef.current = null; setAction(null); }}>Cancel</button>
        </form>
      )}
    </div>
  );
}

// =============================================================================================== Payroll

interface Employee { id: string; employeeCode: string; fullName: string; phone: string | null; momoNetwork: string | null; momoNumber: string | null;
  bankCode: string | null; bankAccountNumber: string | null; employmentType: string; baseSalaryPesewas: number; allowancesPesewas: number }
interface PayrollRun { id: string; periodMonth: number; periodYear: number; totalGrossPesewas: number; totalPayeTaxPesewas: number; totalNetPayPesewas: number;
  status: string; initiatedBy: string; approvedBy: string | null }
interface Payslip { id: string; payrollRunId: string; employeeId: string; employeeName: string; grossPayPesewas: number; ssnitTier2Pesewas: number;
  payeTaxPesewas: number; netPayPesewas: number; ssnitTier1EmployerPesewas: number; paymentStatus: string; payoutReference: string | null }

const MONTHS = ["January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December"];

export function formatPayrollPayoutError(submittedBatchRef: string | null, errMessage: string): string {
  if (submittedBatchRef) {
    return `Payout batch ${submittedBatchRef} was submitted to ELEPAY Payouts, but linking it to this payroll run failed: ${errMessage}. Check the Payouts tab before retrying.`;
  }
  return `Staff were not paid: ${errMessage}`;
}

export function payrollPayslipsMatch(run: Pick<PayrollRun, "id" | "totalNetPayPesewas">,
    slips: Pick<Payslip, "id" | "payrollRunId" | "netPayPesewas">[]): boolean {
  return slips.length > 0 && new Set(slips.map((s) => s.id)).size === slips.length
    && slips.every((s) => s.payrollRunId === run.id && Number.isSafeInteger(s.netPayPesewas) && s.netPayPesewas >= 0)
    && Number.isSafeInteger(run.totalNetPayPesewas) && run.totalNetPayPesewas > 0
    && slips.reduce((net, s) => net + s.netPayPesewas, 0) === run.totalNetPayPesewas;
}

/** Pays staff through a real ELEPAY payout batch, then links the batch to this payroll. */
export function PayrollAndEmployees({ merchantId }: { merchantId: string }) {
  const [employees, reloadEmployees, empError] = useLoad<Employee[]>(`/v1/payroll/employees/merchant/${merchantId}`, []);
  const [runs, reloadRuns, runError] = useLoad<PayrollRun[]>(`/v1/payroll/runs/merchant/${merchantId}`, []);
  const [adding, setAdding] = useState(false);
  const [form, setForm] = useState({ name: "", phone: "", ssnit: "", tin: "", payBy: "momo" as "momo" | "bank", network: "", momo: "", bankCode: "", account: "", salary: "", allowances: "" });
  const now = new Date();
  const [period, setPeriod] = useState({ month: now.getMonth() + 1, year: now.getFullYear() });
  const [open, setOpen] = useState<PayrollRun | null>(null);
  const slipsQuery = useApiQuery<Payslip[]>(open ? `/v1/payroll/runs/${open.id}/payslips` : null);
  const slips = slipsQuery.data ?? [];
  const canPay = open?.status === "APPROVED" && payrollPayslipsMatch(open, slips);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const byId = useMemo(() => new Map(employees.map((e) => [e.id, e])), [employees]);

  async function addEmployee(e: React.FormEvent) {
    e.preventDefault(); setError(null);
    const salary = money(form.salary), allowances = form.allowances ? money(form.allowances) : 0;
    if (!salary) { setError("Enter the monthly basic salary"); return; }
    if (allowances === null) { setError("Enter allowances like 200.00, or leave empty"); return; }
    try {
      await api("/v1/payroll/employees", { body: { merchantId, fullName: form.name, phone: form.phone || null, email: null, ssnitNumber: form.ssnit || null, tin: form.tin || null,
        momoNetwork: form.payBy === "momo" ? form.network : null, momoNumber: form.payBy === "momo" ? form.momo : null,
        bankCode: form.payBy === "bank" ? form.bankCode : null, bankAccountNumber: form.payBy === "bank" ? form.account : null,
        employmentType: "FULL_TIME", baseSalaryPesewas: salary, allowancesPesewas: allowances } });
      setAdding(false); setForm({ ...form, name: "", phone: "", ssnit: "", tin: "", momo: "", account: "", salary: "", allowances: "" });
      await reloadEmployees();
    } catch (err) { setError(message(err)); }
  }

  function openRun(r: PayrollRun) {
    setOpen(r); setError(null);
    slipsQuery.reload();
  }

  async function createRun() {
    setError(null); setBusy(true);
    try { const r = await api<PayrollRun>("/v1/payroll/runs", { body: { merchantId, month: period.month, year: period.year } }); await reloadRuns(); openRun(r); }
    catch (err) { setError(message(err)); } finally { setBusy(false); }
  }

  async function step(path: "submit" | "approve") {
    if (!open || busy) return; setError(null); setBusy(true);
    try {
      const updated = await api<PayrollRun>(`/v1/payroll/runs/${open.id}/${path}`, { method: "POST" });
      await reloadRuns();
      setOpen(updated);
    }
    catch (err) { setError(message(err)); } finally { setBusy(false); }
  }

  /** Pays staff through a real ELEPAY payout batch, then links the batch to this payroll. */
  async function payStaff() {
    if (!open || busy || !canPay) return;
    setError(null); setNotice(null); setBusy(true);
    let submittedBatchRef: string | null = null;
    try {
      const items = slips.map((s) => {
        const emp = byId.get(s.employeeId);
        if (!emp) throw new Error(`${s.employeeName} is no longer an active employee`);
        const momo = !!emp.momoNumber;
        return { reference: `payroll-${open.periodYear}-${String(open.periodMonth).padStart(2, "0")}-${emp.employeeCode}`.slice(0, 64), amount: s.netPayPesewas,
          type: momo ? "momo" : "bank", network: momo ? (emp.momoNetwork ?? "").toLowerCase() : (emp.bankCode ?? ""),
          accountNumber: momo ? emp.momoNumber : emp.bankAccountNumber, accountName: emp.fullName, platform: null };
      });
      const batch = await api<{ reference: string }>(`/v1/merchants/${merchantId}/payout-batches`, {
        body: { items, description: `Payroll ${MONTHS[open.periodMonth - 1]} ${open.periodYear}` }, idempotencyKey: `payroll-run-${open.id}` });
      submittedBatchRef = batch.reference;
      await api(`/v1/payroll/runs/${open.id}/payout`, { body: { payoutBatchReference: batch.reference } });
      setNotice(`Payroll sent to ELEPAY Payouts as batch ${batch.reference}. Track each payment in the Payouts tab.`);
      await reloadRuns(); openRun({ ...open, status: "PAYMENT_SUBMITTED" });
    } catch (err) { setError(formatPayrollPayoutError(submittedBatchRef, message(err))); } finally { setBusy(false); }
  }

  const label = (s: string) => ({ DRAFT: "draft", SUBMITTED: "awaiting approval", APPROVED: "approved, not paid", PAYMENT_SUBMITTED: "sent to payouts" } as Record<string, string>)[s] ?? s.toLowerCase();

  return (
    <div>
      {(empError || runError || error) && <p className="error">{empError ?? runError ?? error}</p>}
      {notice && <p className="notice ok">{notice}</p>}
      <div className="flex-between"><h3>Employees</h3><button onClick={() => setAdding(!adding)}>{adding ? "Close" : "Add employee"}</button></div>
      {adding && (
        <form className="panel" onSubmit={addEmployee}>
          <div className="grid-2">
            <label>Full name<input value={form.name} onChange={(e) => setForm({ ...form, name: e.target.value })} required /></label>
            <label>Monthly basic salary ({config.defaultCurrencySymbol})<input inputMode="decimal" value={form.salary} onChange={(e) => setForm({ ...form, salary: e.target.value })} required /></label>
            <label>Allowances ({config.defaultCurrencySymbol})<input inputMode="decimal" value={form.allowances} onChange={(e) => setForm({ ...form, allowances: e.target.value })} /></label>
            <label>Phone<input value={form.phone} onChange={(e) => setForm({ ...form, phone: e.target.value })} /></label>
            <label>SSNIT number<input value={form.ssnit} onChange={(e) => setForm({ ...form, ssnit: e.target.value })} /></label>
            <label>TIN / Ghana Card<input value={form.tin} onChange={(e) => setForm({ ...form, tin: e.target.value })} /></label>
            <label>Pay by<select value={form.payBy} onChange={(e) => setForm({ ...form, payBy: e.target.value as "momo" | "bank" })}>
              <option value="momo">Mobile money</option><option value="bank">Bank account</option></select></label>
            {form.payBy === "momo" ? <>
              <label>Network<input required value={form.network} onChange={e => setForm({ ...form, network: e.target.value.trim().toUpperCase() })} /></label>
              <label>Mobile money number<input value={form.momo} onChange={(e) => setForm({ ...form, momo: e.target.value })} required /></label>
            </> : <>
              <label>Bank code<input value={form.bankCode} onChange={(e) => setForm({ ...form, bankCode: e.target.value.toUpperCase() })} required placeholder="Bank code" /></label>
              <label>Account number<input value={form.account} onChange={(e) => setForm({ ...form, account: e.target.value })} required /></label>
            </>}
          </div>
          <button type="submit">Save employee</button>
        </form>
      )}
      {employees.length === 0 ? <p className="muted">No employees yet.</p> : (
        <table className="grid">
          <thead><tr><th>Name</th><th>Basic salary</th><th>Allowances</th><th>Paid to</th></tr></thead>
          <tbody>{employees.map((e) => (
            <tr key={e.id}><td>{e.fullName}<div className="small muted">{e.employeeCode}</div></td><td>{formatMoney(e.baseSalaryPesewas)}</td>
              <td>{formatMoney(e.allowancesPesewas)}</td><td className="small">{e.momoNumber ? `${e.momoNetwork} ${e.momoNumber}` : `${e.bankCode} ${e.bankAccountNumber}`}</td></tr>))}</tbody>
        </table>
      )}
      <h3>Payroll</h3>
      <div className="flex-row">
        <select value={period.month} onChange={(e) => setPeriod({ ...period, month: Number(e.target.value) })} style={{ maxWidth: "10rem" }}>
          {MONTHS.map((m, i) => <option key={m} value={i + 1}>{m}</option>)}
        </select>
        <input inputMode="numeric" value={period.year} onChange={(e) => setPeriod({ ...period, year: Number(e.target.value) })} style={{ maxWidth: "6rem" }} aria-label="Year" />
        <button onClick={() => void createRun()} disabled={busy || employees.length === 0}>Calculate payroll</button>
      </div>
      {runs.length > 0 && (
        <table className="grid">
          <thead><tr><th>Month</th><th>Gross</th><th>PAYE</th><th>Net pay</th><th>Status</th><th /></tr></thead>
          <tbody>{runs.map((r) => (
            <tr key={r.id}><td>{MONTHS[r.periodMonth - 1]} {r.periodYear}</td><td>{formatMoney(r.totalGrossPesewas)}</td><td>{formatMoney(r.totalPayeTaxPesewas)}</td>
              <td>{formatMoney(r.totalNetPayPesewas)}</td><td><span className={`tag ${r.status === "PAYMENT_SUBMITTED" ? "info" : "pending"}`}>{label(r.status)}</span></td>
              <td><button className="secondary small" disabled={busy} onClick={() => openRun(r)}>Open</button></td></tr>))}</tbody>
        </table>
      )}
      {open && (
        <div className="panel" style={{ marginTop: "1rem" }}>
          <div className="flex-between"><h4>{MONTHS[open.periodMonth - 1]} {open.periodYear} · {label(open.status)}</h4>
            <button className="secondary small" disabled={busy} onClick={() => setOpen(null)}>Close</button></div>
          {slipsQuery.loading && <p role="status">Loading payslips…</p>}
          {slipsQuery.error && <p className="error" role="alert">Couldn't load payslips. {slipsQuery.error}</p>}
          {!slipsQuery.loading && <button type="button" className="secondary small" disabled={busy} onClick={slipsQuery.reload}>Refresh payslips</button>}
          {slipsQuery.data && <table className="grid">
            <thead><tr><th>Employee</th><th>Gross</th><th>Employee SSNIT</th><th>PAYE</th><th>Net pay</th><th>Payment</th></tr></thead>
            <tbody>{slips.map((s) => (
              <tr key={s.id}><td>{s.employeeName}</td><td>{formatMoney(s.grossPayPesewas)}</td><td>{formatMoney(s.ssnitTier2Pesewas)}</td>
                <td>{formatMoney(s.payeTaxPesewas)}</td><td><strong>{formatMoney(s.netPayPesewas)}</strong></td>
                <td className="small">{s.paymentStatus === "SUBMITTED" ? `sent to payouts (${s.payoutReference})` : s.paymentStatus.toLowerCase()}</td></tr>))}</tbody>
          </table>}
          {open.status === "DRAFT" && <button onClick={() => void step("submit")} disabled={busy}>Submit for approval</button>}
          {open.status === "SUBMITTED" && <button onClick={() => void step("approve")} disabled={busy}>Approve payroll</button>}
          {open.status === "APPROVED" && <>
            <p className="small muted">Paying sends one ELEPAY payout per employee from your available balance, with the usual payout checks.</p>
            {slipsQuery.data && !canPay && <p className="error" role="alert">Payslips don't match the approved payroll total. Refresh and review before paying.</p>}
            <button onClick={() => void payStaff()} disabled={busy || !canPay}>Pay staff ({formatMoney(open.totalNetPayPesewas)})</button>
          </>}
          {open.status === "PAYMENT_SUBMITTED" && <p className="small">Payments are being processed. See each one in the <strong>Payouts</strong> tab.</p>}
        </div>
      )}
    </div>
  );
}

// =============================================================================================== Business accounting

interface Balances { currency: string; pending: number; available: number; reserved: number }
interface ProfitAndLoss { fromDate: string; toDate: string; totalRevenuePesewas: number; totalCogsPesewas: number; grossProfitPesewas: number;
  totalOperatingExpensePesewas: number; netProfitPesewas: number }
interface BalanceSheet { asOfDate: string; totalAssetsPesewas: number; totalLiabilitiesPesewas: number; totalEquityPesewas: number; netIncomePesewas: number; isBalanced: boolean }
interface CurrencyTotals { currency: string; lines: number; sales: number; refunded: number; elepayFees: number; marketplaceFees: number; net: number }
interface SalesSummary { fromDate: string; toDate: string; totals: CurrencyTotals[] }
interface TrialBalance { asOfDate: string; lines: { accountCode: string; accountName: string; debitBalancePesewas: number; creditBalancePesewas: number }[];
  totalDebitPesewas: number; totalCreditPesewas: number; isBalanced: boolean }

export function accountingReportPaths(merchantId: string, from: string, to: string) {
  const isDate = (value: string) => /^\d{4}-\d{2}-\d{2}$/.test(value);
  if (!isDate(from) || !isDate(to) || from > to) return null;
  const base = `/v1/accounting/merchant/${encodeURIComponent(merchantId)}`;
  return {
    pl: `${base}/profit-and-loss?from=${from}&to=${to}`,
    bs: `${base}/balance-sheet?asOf=${to}`,
    tb: `${base}/trial-balance?asOf=${to}`,
    sales: `/v1/merchants/${encodeURIComponent(merchantId)}/transactions/summary?from=${from}&to=${to}`,
  };
}

export function BusinessAccounting({ merchantId, openTransactions }: { merchantId: string; openTransactions?: () => void }) {
  const today = new Date().toISOString().slice(0, 10);
  const [from, setFrom] = useState(today.slice(0, 8) + "01");
  const [to, setTo] = useState(today);
  const paths = accountingReportPaths(merchantId, from, to);
  const balancesQuery = useApiQuery<Balances>(`/v1/merchants/${encodeURIComponent(merchantId)}/balances`);
  const profit = useApiQuery<ProfitAndLoss>(paths?.pl ?? null);
  const sheet = useApiQuery<BalanceSheet>(paths?.bs ?? null);
  const trial = useApiQuery<TrialBalance>(paths?.tb ?? null);
  const salesQuery = useApiQuery<SalesSummary>(paths?.sales ?? null);
  const sales = salesQuery.data?.fromDate === from && salesQuery.data?.toDate === to ? salesQuery.data : null;
  const balances = balancesQuery.data;
  const pl = profit.data?.fromDate === from && profit.data?.toDate === to ? profit.data : null;
  const bs = sheet.data?.asOfDate === to ? sheet.data : null;
  const tb = trial.data?.asOfDate === to ? trial.data : null;
  const reportsLoading = profit.loading || sheet.loading || trial.loading;
  const ready = !!(pl && bs && tb);
  const accounts = tb?.lines.filter(l => l.debitBalancePesewas !== 0 || l.creditBalancePesewas !== 0) ?? [];
  const bookMoney = (minor: number) => formatMoney(minor, "GHS");
  const retryReports = () => { profit.reload(); sheet.reload(); trial.reload(); };

  return (
    <div>
      <section className="panel">
        <h3>Current ELEPAY balances</h3>
        <p className="small muted">These are current payment balances, not historical figures for the dates below.</p>
        {balancesQuery.loading && <p role="status">Loading payment balances…</p>}
        {balancesQuery.error && <p role="alert">Couldn't load payment balances. <button type="button" className="secondary small" onClick={balancesQuery.reload}>Retry balances</button></p>}
        {balances && <table className="lines"><tbody>
          <tr><td>Available to withdraw now</td><td className="num">{formatMoney(balances.available, balances.currency)}</td></tr>
          <tr><td>Waiting for settlement</td><td className="num">{formatMoney(balances.pending, balances.currency)}</td></tr>
          <tr><td>Held</td><td className="num">{formatMoney(balances.reserved, balances.currency)}</td></tr>
        </tbody></table>}
        {openTransactions && <button type="button" className="secondary small" onClick={openTransactions}>View recent transactions</button>}
      </section>
      <h3>Your books</h3>
      <p className="small muted">These reports use posted journal entries, including invoices, invoice payments and payroll. Checkout transactions aren't automatically posted to your books.</p>
      <div className="flex-row">
        <label>From<input type="date" value={from} max={to} onChange={e => setFrom(e.target.value)} /></label>
        <label>To<input type="date" value={to} min={from} onChange={e => setTo(e.target.value)} /></label>
      </div>
      {!paths && <p role="status">Choose a valid start and end date.</p>}
      {paths && <section className="panel">
        <h4>ELEPAY sales paid from {from} to {to}</h4>
        <p className="small muted">Every sale paid to you through ELEPAY on these dates, by payment date. Refunds and fees are for those same sales.</p>
        {salesQuery.loading && <p role="status">Loading sales for these dates…</p>}
        {salesQuery.error && <p role="alert">Couldn't load sales for these dates. <button type="button" className="secondary small" onClick={salesQuery.reload}>Retry sales</button></p>}
        {sales && sales.totals.length === 0 && <p className="muted">No ELEPAY sales were paid on these dates.</p>}
        {sales?.totals.map((t) => <table key={t.currency} className="lines"><tbody>
          <tr><td>Sales collected ({t.currency})</td><td className="num">{formatMoney(t.sales, t.currency)}</td></tr>
          <tr><td>Refunded to customers</td><td className="num">-{formatMoney(t.refunded, t.currency)}</td></tr>
          <tr><td>ELEPAY fees</td><td className="num">-{formatMoney(t.elepayFees, t.currency)}</td></tr>
          {t.marketplaceFees !== 0 && <tr><td>Marketplace commission and processing fees</td><td className="num">-{formatMoney(t.marketplaceFees, t.currency)}</td></tr>}
          <tr className="total"><td>Net received</td><td className="num">{formatMoney(t.net, t.currency)}</td></tr>
        </tbody></table>)}
      </section>}
      {paths && reportsLoading && <p role="status">Loading accounting reports…</p>}
      {paths && !reportsLoading && !ready && <p role="alert">Couldn't load the accounting reports for these dates. <button type="button" className="secondary small" onClick={retryReports}>Retry reports</button></p>}
      {paths && pl && bs && tb && <>
        <div className="grid-2">
          <section className="panel">
            <h4>Profit and loss: {from} to {to}</h4>
            <table className="lines"><tbody>
              <tr><td>Revenue</td><td className="num">{bookMoney(pl.totalRevenuePesewas)}</td></tr>
              <tr><td>Cost of goods sold</td><td className="num">{bookMoney(pl.totalCogsPesewas)}</td></tr>
              <tr className="total"><td>Gross profit</td><td className="num">{bookMoney(pl.grossProfitPesewas)}</td></tr>
              <tr><td>Operating expenses</td><td className="num">{bookMoney(pl.totalOperatingExpensePesewas)}</td></tr>
              <tr className="total"><td>Net profit before tax</td><td className="num">{bookMoney(pl.netProfitPesewas)}</td></tr>
            </tbody></table>
          </section>
          <section className="panel">
            <h4>Balance sheet as of {to}</h4>
            <table className="lines"><tbody>
              <tr><td>Assets</td><td className="num">{bookMoney(bs.totalAssetsPesewas)}</td></tr>
              <tr><td>Liabilities</td><td className="num">{bookMoney(bs.totalLiabilitiesPesewas)}</td></tr>
              <tr><td>Equity (incl. profit to date)</td><td className="num">{bookMoney(bs.totalEquityPesewas + bs.netIncomePesewas)}</td></tr>
              {!bs.isBalanced && <tr><td colSpan={2} className="error">The books do not balance; check recent entries.</td></tr>}
            </tbody></table>
          </section>
        </div>
        <h4>Trial balance as of {to}</h4>
        {!tb.isBalanced && <p className="error" role="alert">Trial balance debits and credits do not match.</p>}
        {accounts.length === 0 ? <p className="muted">No non-zero account balances on this date.</p> : (
          <table className="grid">
            <thead><tr><th>Code</th><th>Account</th><th>Debit</th><th>Credit</th></tr></thead>
            <tbody>
              {accounts.map(l => <tr key={l.accountCode}><td className="mono">{l.accountCode}</td><td>{l.accountName}</td>
                <td className="num">{l.debitBalancePesewas ? bookMoney(l.debitBalancePesewas) : ""}</td>
                <td className="num">{l.creditBalancePesewas ? bookMoney(l.creditBalancePesewas) : ""}</td></tr>)}
              <tr className="total"><td colSpan={2}>Total</td><td className="num">{bookMoney(tb.totalDebitPesewas)}</td><td className="num">{bookMoney(tb.totalCreditPesewas)}</td></tr>
            </tbody>
          </table>
        )}
        <button type="button" className="secondary" style={{ marginTop: "1rem" }} onClick={() => window.print()}>Print</button>
      </>}
    </div>
  );
}
