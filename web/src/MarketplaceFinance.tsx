import { useState, type FormEvent, type ReactNode } from "react";
import { formatMoney } from "./money";
import { useApiQuery } from "./useApiQuery";

const TABS = ["Overview", "Subaccounts", "Split transactions", "Settlements", "Payouts", "Refunds", "Reconciliation"] as const;
type Tab = typeof TABS[number];

interface Workspace { id: string; tradingName: string; role: string; status: string }
interface Balances { available: number; pending: number; reserved: number; currency: string }
interface Seller { merchantId: string; tradingName: string; kind: string; status: string }
interface SellerMatch { externalSellerId: string; merchantId: string; status: string; payoutDestinationReady: boolean }
export interface Allocation {
  line: number; description: string | null; kind: string; amount: number; fee: number; commission: number;
  processingFee: number; net: number; refunded: number; pending: number; settled: number; status: string;
}
export interface CollectedCheckout {
  reference: string; status: string; subtotal: number; totalPaid: number | null;
  method: string | null; createdAt: string; lines: Allocation[]; currency?: string | null;
}
interface Settlement { reference: string; amount: number; currency?: string | null; lines: number; createdAt: string }
// Payouts are paid from the cedi payout balance only (Payouts.bucket uses GHS), so cedis are correct here.
interface Payout { reference: string; amount: number; status: string; createdAt: string }
interface Refund { reference: string; checkout: string; line: number; amount: number; currency?: string | null; status: string }

export function marketplaceFinanceScope(id: string) {
  const base = `/v1/merchants/${encodeURIComponent(id)}`;
  return {
    balances: `${base}/balances`,
    sellers: `${base}/sellers`,
    seller: (externalId: string) => `${base}/seller-directory/${encodeURIComponent(externalId)}`,
    checkouts: `${base}/checkouts?limit=50`,
    checkout: (reference: string) => `${base}/checkouts/${encodeURIComponent(reference)}`,
    settlements: `${base}/settlements`,
    payouts: `${base}/payouts?limit=100`,
    refunds: `${base}/refunds`,
  };
}

export function allocationCheck(checkout: Pick<CollectedCheckout, "subtotal" | "lines">): "matches" | "review" | "unavailable" {
  if (!Number.isSafeInteger(checkout.subtotal) || checkout.subtotal < 0 || !Array.isArray(checkout.lines) || !checkout.lines.length) {
    return "unavailable";
  }
  let sum = 0;
  for (const { amount } of checkout.lines) {
    if (!Number.isSafeInteger(amount) || amount < 0) return "unavailable";
    sum += amount;
    if (!Number.isSafeInteger(sum)) return "unavailable";
  }
  return sum === checkout.subtotal ? "matches" : "review";
}

export function filterSubaccounts(sellers: Seller[], filter: string): Seller[] {
  const term = filter.trim().toLowerCase();
  return sellers.filter(row => !term || [row.tradingName, row.merchantId, row.status, row.kind]
    .some(value => value.toLowerCase().includes(term)));
}

function label(value: string) { return value.replace(/[_-]/g, " "); }
function date(value: string) {
  const parsed = new Date(value);
  return Number.isNaN(parsed.valueOf()) ? "—" : parsed.toLocaleString("en-GH", { timeZone: "Africa/Accra" });
}
const money = (value: number) => formatMoney(value, "GHS");

function State({ query }: { query: { loading: boolean; error: string | null; reload: () => void } }) {
  if (query.loading) return <p role="status">Loading…</p>;
  if (!query.error) return null;
  return <div className="notice error" role="alert"><p>{query.error}</p><button type="button" className="secondary small" onClick={query.reload}>Retry</button></div>;
}

function Table({ columns, children, empty, count }: { columns: string[]; children: ReactNode; empty: string; count: number }) {
  return count === 0 ? <p className="muted">{empty}</p> : (
    <div className="table-wrap"><table className="grid">
      <thead><tr>{columns.map(name => <th scope="col" key={name}>{name}</th>)}</tr></thead>
      <tbody>{children}</tbody>
    </table></div>
  );
}

function Overview({ scope }: { scope: ReturnType<typeof marketplaceFinanceScope> }) {
  const q = useApiQuery<Balances>(scope.balances);
  return <section className="panel">
    <h2>Marketplace balances</h2>
    <p className="muted">These balances belong to the marketplace account. They are not a total of sellers’ balances.</p>
    <State query={q} />
    {q.data && <dl className="confirm">
      <dt>Available</dt><dd>{formatMoney(q.data.available, q.data.currency)}</dd>
      <dt>Pending</dt><dd>{formatMoney(q.data.pending, q.data.currency)}</dd>
      <dt>Reserved</dt><dd>{formatMoney(q.data.reserved, q.data.currency)}</dd>
    </dl>}
  </section>;
}

function Subaccounts({ scope }: { scope: ReturnType<typeof marketplaceFinanceScope> }) {
  const q = useApiQuery<Seller[]>(scope.sellers);
  const [filter, setFilter] = useState("");
  const [externalInput, setExternalInput] = useState("");
  const [externalId, setExternalId] = useState("");
  const [invalid, setInvalid] = useState(false);
  const lookup = useApiQuery<SellerMatch>(externalId ? scope.seller(externalId) : null);
  function search(event: FormEvent) {
    event.preventDefault();
    const value = externalInput.trim();
    if (!/^[A-Za-z0-9._:-]{1,128}$/.test(value) || value === "." || value === "..") {
      setInvalid(true); setExternalId(""); return;
    }
    setInvalid(false);
    if (externalId === value) lookup.reload();
    else setExternalId(value);
  }
  const rows = q.data ? filterSubaccounts(q.data, filter) : null;
  return <section className="panel">
    <h2>Subaccounts</h2>
    <p className="muted">Sellers and delivery partners linked to this marketplace. The list shows relationship status, not private balances or bank details.</p>
    <label>Filter linked accounts<input type="search" value={filter} onChange={e => setFilter(e.target.value)} placeholder="Seller name or ELEPAY ID" /></label>
    <State query={q} />
    {rows && <Table columns={["Name", "Type", "Relationship", "ELEPAY ID"]} count={rows.length}
      empty={q.data?.length ? "No linked accounts match the filter." : "No subaccounts linked yet."}>
      {rows.map(row => <tr key={row.merchantId}><td>{row.tradingName}</td><td>{label(row.kind)}</td><td>{label(row.status)}</td>
        <td className="mono">{row.merchantId}</td></tr>)}
    </Table>}
    <form onSubmit={search}>
      <h3>Look up a synced seller</h3>
      <p className="muted small">Use the seller ID from your marketplace system. Destination readiness is not payout approval.</p>
      <label>Marketplace seller ID<input required maxLength={128} value={externalInput} onChange={e => {setExternalInput(e.target.value);setInvalid(false);setExternalId("");}} /></label>
      <button type="submit" disabled={lookup.loading}>Check seller</button>
    </form>
    {invalid && <p role="alert">Enter a valid marketplace seller ID.</p>}
    <State query={lookup} />
    {lookup.data && <dl className="confirm">
      <dt>Seller ID</dt><dd>{lookup.data.externalSellerId}</dd>
      <dt>Account status</dt><dd>{label(lookup.data.status)}</dd>
      <dt>Verified payout destination</dt><dd>{lookup.data.payoutDestinationReady ? "Ready" : "Not ready"}</dd>
    </dl>}
  </section>;
}

function Checkouts({ scope, checks = false }: { scope: ReturnType<typeof marketplaceFinanceScope>; checks?: boolean }) {
  const q = useApiQuery<CollectedCheckout[]>(scope.checkouts);
  const [open, setOpen] = useState<string | null>(null);
  const detail = useApiQuery<CollectedCheckout>(open ? scope.checkout(open) : null);
  const shown = detail.data;
  const amount = (minor: number) => formatRecordedAmount(minor, shown?.currency);
  return <section className="panel">
    <h2>{checks ? "Checkout allocation checks" : "Split transactions"}</h2>
    <p className="muted">{checks
      ? "Checks whether the original allocations add up to the checkout subtotal on the latest 50 checkouts. This does not match bank or acquirer statements."
      : "The latest 50 checkouts collected by this marketplace. Open a checkout to see its allocation, fees, refunds and settlement amounts."}</p>
    <State query={q} />
    {q.data && <Table columns={["Checkout", "Status", "Subtotal", checks ? "Allocation check" : "Customer paid", "Created"]}
      count={q.data.length} empty="No checkouts collected yet.">
      {q.data.map(row => <tr key={row.reference}>
        <td><button type="button" className="link" onClick={() => setOpen(row.reference)} aria-expanded={open === row.reference}>{row.reference}</button></td>
        <td>{label(row.status)}</td><td>{formatRecordedAmount(row.subtotal, row.currency)}</td>
        <td>{checks ? ({matches: "Matches subtotal", review: "Review difference", unavailable: "Unavailable"} as const)[allocationCheck(row)]
          : row.totalPaid == null ? "—" : formatRecordedAmount(row.totalPaid, row.currency)}</td>
        <td>{date(row.createdAt)}</td>
      </tr>)}
    </Table>}
    <State query={detail} />
    {shown && <>
      <h3>Allocations: {shown.reference}</h3>
      <p className="small muted">Amounts are scoped to this checkout. Net at allocation is not a seller’s current balance.</p>
      <Table columns={["Line", "Gross", "ELEPAY fee", "Commission", "Processing fee", "Net at allocation", "Refunded", "Pending", "Settled", "Status"]}
        count={shown.lines.length} empty="No allocation lines returned.">
        {shown.lines.map(line => <tr key={line.line}>
          <td>{line.line + 1}. {line.description || label(line.kind)}</td><td>{amount(line.amount)}</td>
          <td>{amount(line.fee)}</td><td>{amount(line.commission)}</td><td>{amount(line.processingFee)}</td>
          <td>{amount(line.net)}</td><td>{amount(line.refunded)}</td><td>{amount(line.pending)}</td><td>{amount(line.settled)}</td>
          <td>{label(line.status)}</td>
        </tr>)}
      </Table>
    </>}
  </section>;
}

export function formatRecordedAmount(amount: number, currency?: string | null): string {
  return currency && /^[A-Z]{3}$/.test(currency) && Number.isSafeInteger(amount)
    ? formatMoney(amount, currency) : "Currency unavailable";
}

export function Settlements({ path, marketplace = false }: { path: string; marketplace?: boolean }) {
  const q = useApiQuery<Settlement[]>(path);
  return <section className="panel"><h2>{marketplace ? "Marketplace settlements" : "Settlements"}</h2>
    <p className="muted">{marketplace
      ? "Settlement batches for this marketplace account only. Seller allocation status is under Split transactions."
      : "Settlement moves funds to your available ELEPAY balance. It does not send a payout to your bank or mobile money account."}</p>
    <State query={q} />
    {q.data && <Table columns={["Batch", "Amount", "Entries", "Created"]} count={q.data.length} empty="No settlement batches yet.">
      {q.data.map(row => <tr key={row.reference}><td>{row.reference}</td><td>{formatRecordedAmount(row.amount, row.currency)}</td>
        <td>{row.lines}</td><td>{date(row.createdAt)}</td></tr>)}
    </Table>}
  </section>;
}

function Payouts({ path }: { path: string }) {
  const q = useApiQuery<Payout[]>(path);
  return <section className="panel"><h2>Marketplace payouts</h2>
    <p className="muted">Payouts issued by this marketplace account, not sellers’ independent withdrawals. This view does not create or approve payouts.</p>
    <State query={q} />
    {q.data && <Table columns={["Reference", "Amount", "Status", "Created"]} count={q.data.length} empty="No marketplace payouts yet.">
      {q.data.map(row => <tr key={row.reference}><td>{row.reference}</td><td>{money(row.amount)}</td><td>{label(row.status)}</td><td>{date(row.createdAt)}</td></tr>)}
    </Table>}
  </section>;
}

function Refunds({ path }: { path: string }) {
  const q = useApiQuery<Refund[]>(path);
  return <section className="panel"><h2>Marketplace refunds</h2>
    <p className="muted">Refunds relating to this marketplace account. No refund can be issued from this view.</p>
    <State query={q} />
    {q.data && <Table columns={["Refund", "Checkout", "Line", "Amount", "Status"]} count={q.data.length} empty="No refunds yet.">
      {q.data.map(row => <tr key={row.reference}><td>{row.reference}</td><td>{row.checkout}</td><td>{row.line + 1}</td>
        <td>{formatRecordedAmount(row.amount, row.currency)}</td><td>{label(row.status)}</td></tr>)}
    </Table>}
  </section>;
}

export function MarketplaceFinance({ marketplace, workspaces, onSwitch, onOpenPaymentTools }: {
  marketplace: Workspace; workspaces: Workspace[]; onSwitch: (id: string) => void; onOpenPaymentTools?: () => void;
}) {
  const [tab, setTab] = useState<Tab>("Overview");
  const scope = marketplaceFinanceScope(marketplace.id);
  return <main className="workspace-main">
    <div className="workspace-shell">
      <aside className="workspace-sidebar" aria-label="Marketplace finance navigation">
        <div className="sidebar-context"><div className="sidebar-context-title">{marketplace.tradingName}</div>
          {workspaces.length > 1 && <label>Switch workspace
            <select value={marketplace.id} onChange={e => onSwitch(e.target.value)}>
              {workspaces.map(w => <option key={w.id} value={w.id}>{w.tradingName} ({w.role})</option>)}
            </select>
          </label>}
        </div>
        <nav className="sidebar-nav" aria-label="Marketplace sections">{TABS.map(item => (
          <button type="button" key={item} className={`sidebar-btn${tab === item ? " active" : ""}`}
            aria-current={tab === item ? "page" : undefined} onClick={() => setTab(item)}>{item}</button>
        ))}</nav>
      </aside>
      <section className="workspace-content">
        <div className="page-header"><div><h1>Marketplace Finance</h1>
          <p className="page-header-subtitle">{marketplace.tradingName} · {label(marketplace.status)} · {label(marketplace.role)}</p>
        </div><div className="flex-row"><span className="tag info">Read-only</span>
          {onOpenPaymentTools && <button type="button" className="secondary small" onClick={onOpenPaymentTools}>Payment tools</button>}
        </div></div>
        {tab === "Overview" && <Overview scope={scope} />}
        {tab === "Subaccounts" && <Subaccounts scope={scope} />}
        {tab === "Split transactions" && <Checkouts key={`${marketplace.id}:${tab}`} scope={scope} />}
        {tab === "Settlements" && <Settlements path={scope.settlements} marketplace />}
        {tab === "Payouts" && <Payouts path={scope.payouts} />}
        {tab === "Refunds" && <Refunds path={scope.refunds} />}
        {tab === "Reconciliation" && <Checkouts key={`${marketplace.id}:${tab}`} scope={scope} checks />}
      </section>
    </div>
  </main>;
}
