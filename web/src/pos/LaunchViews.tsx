import { useCallback, useEffect, useState } from "react";
import { api, ApiError } from "../api";
import { config } from "../config";
import { useApiQuery } from "../useApiQuery";
import { formatMoney, parseMoney } from "../money";
import { IconAlertTriangle, IconCheckCircle, IconDownload, IconRefresh, IconShieldCheck } from "../ui/Icons";
import { formatPesewasDecimal, formatTenderLabel, todayInAccra, type BranchView, type DailyReport } from "./reportingHelpers";

// -------------------------------------------------------------------------------------------------
// Custody mode: whether ELEPAY may collect and hold this merchant's funds (licensed) or only records
// sales paid in cash or through the restaurant's own mobile money, card machine or bank account.
// -------------------------------------------------------------------------------------------------

export type CustodyMode = "NON_CUSTODIAL" | "CUSTODIAL";

interface PaymentOptions {
  merchantId: string;
  custodyMode: CustodyMode;
}

/**
 * The merchant's custody mode, or null while loading. Deployments without the POS module answer 404:
 * those are payments-core deployments, so they are treated as custodial and keep every finance screen.
 */
export function useCustodyMode(merchantId: string | null): CustodyMode | "UNAVAILABLE" | null {
  const [result, setResult] = useState<{ merchantId: string; mode: CustodyMode | "UNAVAILABLE" } | null>(null);
  useEffect(() => {
    let cancelled = false;
    if (!merchantId) return;
    api<PaymentOptions>(`/v1/pos/payment-options?merchantId=${encodeURIComponent(merchantId)}`)
      .then((o) => { if (!cancelled) setResult({ merchantId, mode: o.custodyMode === "CUSTODIAL" ? "CUSTODIAL" : "NON_CUSTODIAL" }); })
      .catch((error) => {
        if (!cancelled) setResult({ merchantId, mode: error instanceof ApiError && error.status === 404 ? "CUSTODIAL" : "UNAVAILABLE" });
      });
    return () => { cancelled = true; };
  }, [merchantId]);
  return result && result.merchantId === merchantId ? result.mode : null;
}

export function NonCustodialNotice() {
  return (
    <div className="panel" style={{ display: "flex", gap: "0.75rem", alignItems: "flex-start" }}>
      <IconShieldCheck size={22} />
      <div>
        <h3 style={{ margin: "0 0 0.25rem" }}>Payments go straight to your business</h3>
        <p className="small muted" style={{ margin: 0 }}>
          Take cash, or use your own mobile money number, card machine or bank account. ELEPAY records every sale and its
          reference, but never collects or holds your money, so there are no ELEPAY balances, settlements or
          withdrawals. Check your takings each night under <strong>End of Day</strong>.
        </p>
      </div>
    </div>
  );
}

// -------------------------------------------------------------------------------------------------
// End-of-day reconciliation
// -------------------------------------------------------------------------------------------------

const DECLARABLE_TENDERS = ["CASH", "EXTERNAL_MOMO", "EXTERNAL_CARD", "EXTERNAL_POS", "BANK_TRANSFER"] as const;
type DeclarableTender = (typeof DECLARABLE_TENDERS)[number];

const DECLARE_HINT: Record<DeclarableTender, string> = {
  CASH: "Counted cash in the drawer",
  EXTERNAL_MOMO: "Your mobile money merchant statement",
  EXTERNAL_CARD: "Card machine batch / settlement report",
  EXTERNAL_POS: "Other terminal's end-of-day report",
  BANK_TRANSFER: "Bank statement credits",
};

interface ReconciliationLine {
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
  merchantId: string;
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
  submittedAt: string;
  lines: ReconciliationLine[];
}

function varianceClass(v: number): string {
  if (v === 0) return "muted";
  return v < 0 ? "text-danger" : "text-warn";
}

function signedMoney(v: number): string {
  if (v === 0) return formatMoney(0);
  return (v > 0 ? "+" : "−") + formatMoney(Math.abs(v));
}

function StatusTag({ status }: { status: "MATCHED" | "VARIANCE" }) {
  return status === "MATCHED"
    ? <span className="tag active"><IconCheckCircle size={12} /> Matched</span>
    : <span className="tag pending"><IconAlertTriangle size={12} /> Variance</span>;
}

export function EndOfDayReconciliation({ merchantId }: { merchantId: string }) {
  const [branchId, setBranchId] = useState("");
  const [date, setDate] = useState(() => todayInAccra());
  const branchesQuery = useApiQuery<BranchView[]>(`/v1/merchants/${merchantId}/branches`);
  const reportParams = new URLSearchParams({ merchantId, date });
  const historyParams = new URLSearchParams({ merchantId });
  if (branchId) {
    reportParams.set("branchId", branchId);
    historyParams.set("branchId", branchId);
  }
  const reportQuery = useApiQuery<DailyReport>(date ? `/v1/pos/reports/daily?${reportParams.toString()}` : null);
  const historyQuery = useApiQuery<Reconciliation[]>(`/v1/pos/reconciliations?${historyParams.toString()}`);
  const selectedParams = new URLSearchParams(historyParams);
  selectedParams.set("from", date);
  selectedParams.set("to", date);
  const selectedQuery = useApiQuery<Reconciliation[]>(date ? `/v1/pos/reconciliations?${selectedParams.toString()}` : null);
  const branches = (branchesQuery.data ?? []).filter((br) => br.active);
  const history = historyQuery.data ?? [];
  const recorded: Record<string, { amount: number; count: number }> = {};
  for (const t of reportQuery.data?.tenderMix ?? []) recorded[t.tenderType] = { amount: t.amountPesewas, count: t.count };

  type DeclarationDraft = { declared: Record<DeclarableTender, string>; tolerance: string; notes: string };
  const [draft, setDraft] = useState<DeclarationDraft | null>(null);
  const [submitted, setSubmitted] = useState<Reconciliation | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  // The daily report carries the server-resolved branch, including for branch-scoped staff.
  const effectiveBranchId = reportQuery.data ? reportQuery.data.branchId ?? "" : branchId;
  const matchesScope = (h: Reconciliation) =>
    h.merchantId === merchantId && h.businessDate === date && (h.branchId ?? "") === effectiveBranchId;
  const saved = selectedQuery.data?.find(matchesScope);
  const currentSubmission = submitted && matchesScope(submitted) ? submitted : null;
  const result = currentSubmission && (!saved || currentSubmission.revision > saved.revision) ? currentSubmission : saved ?? null;

  const initialDeclared = Object.fromEntries(DECLARABLE_TENDERS.map((t) => {
    const line = result?.lines.find((l) => l.tenderType === t);
    return [t, line ? formatPesewasDecimal(line.declaredPesewas) : ""];
  })) as Record<DeclarableTender, string>;
  const form = draft ?? { declared: initialDeclared, tolerance: result ? formatPesewasDecimal(result.tolerancePesewas) : "", notes: result?.notes ?? "" };
  const { declared, tolerance, notes } = form;
  const setDeclared = (next: Record<DeclarableTender, string>) => setDraft({ ...form, declared: next });
  const setTolerance = (next: string) => setDraft({ ...form, tolerance: next });
  const setNotes = (next: string) => setDraft({ ...form, notes: next });
  const canSave = !!date && branchesQuery.data !== null && reportQuery.data !== null && selectedQuery.data !== null;

  function selectScope(nextBranch: string, nextDate: string) {
    setBranchId(nextBranch);
    setDate(nextDate);
    setDraft(null);
    setSubmitted(null);
    setError(null);
  }

  function refresh() {
    branchesQuery.reload();
    reportQuery.reload();
    historyQuery.reload();
    selectedQuery.reload();
  }

  const visibleTenders = DECLARABLE_TENDERS.filter(
    (t) => t === "CASH" || t === "EXTERNAL_MOMO" || (recorded[t]?.amount ?? 0) > 0 || declared[t] !== "",
  );
  const hiddenTenders = DECLARABLE_TENDERS.filter((t) => !visibleTenders.includes(t));

  async function submit() {
    if (busy || !canSave) return;
    setError(null);
    const body: Record<string, number> = {};
    for (const t of DECLARABLE_TENDERS) {
      const raw = declared[t].trim();
      if (raw === "") {
        if ((recorded[t]?.amount ?? 0) > 0) {
          setError(`Enter the ${formatTenderLabel(t)} total from: ${DECLARE_HINT[t].toLowerCase()}.`);
          return;
        }
        continue;
      }
      const amount = parseMoney(raw);
      if (amount === null || amount < 0) {
        setError(`${formatTenderLabel(t)}: enter an amount such as 250.00`);
        return;
      }
      body[t] = amount;
    }
    if (Object.keys(body).length === 0) {
      setError("Enter at least your counted cash.");
      return;
    }
    const tolerancePesewas = tolerance.trim() ? parseMoney(tolerance) : 0;
    if (tolerancePesewas === null || tolerancePesewas < 0) {
      setError("Tolerance must be an amount such as 1.00");
      return;
    }
    setBusy(true);
    try {
      const saved = await api<Reconciliation>("/v1/pos/reconciliations", {
        method: "POST",
        body: {
          merchantId,
          branchId: branchId || null,
          businessDate: date,
          declared: body,
          tolerancePesewas,
          notes: notes.trim() || null,
        },
      });
      setSubmitted(saved);
      setDraft(null);
      selectedQuery.reload();
      historyQuery.reload();
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <>
      <div className="panel" style={{ padding: "0.9rem 1rem" }}>
        <div className="flex-between" style={{ flexWrap: "wrap", gap: "0.75rem" }}>
          <div>
            <h3 style={{ margin: 0 }}>Check today&apos;s takings</h3>
            <p className="small muted" style={{ margin: "0.2rem 0 0" }}>
              Enter what you actually hold. ELEPAY compares it with the sales it recorded.
            </p>
          </div>
          <div className="flex-row" style={{ flexWrap: "wrap", gap: "0.5rem", alignItems: "center" }}>
            {branches.length > 0 && (
              <select aria-label="Branch" value={branchId} disabled={busy} onChange={(e) => selectScope(e.target.value, date)} style={{ width: "auto", margin: 0 }}>
                <option value="">Whole business</option>
                {branches.map((br) => <option key={br.id} value={br.id}>{br.name}</option>)}
              </select>
            )}
            <input type="date" aria-label="Business date" value={date} max={todayInAccra()}
              disabled={busy} onChange={(e) => selectScope(branchId, e.target.value)} style={{ width: "auto", margin: 0 }} />
            <button type="button" className="small secondary" disabled={busy} onClick={refresh}>
              <IconRefresh size={13} /> Refresh
            </button>
          </div>
        </div>
      </div>

      {error && <p className="notice error" role="alert">{error}</p>}
      {branchesQuery.error && <p className="notice error" role="alert">Branches unavailable. {branchesQuery.error}</p>}
      {reportQuery.loading && <p className="muted" role="status">Loading recorded takings…</p>}
      {reportQuery.error && <p className="notice error" role="alert">Recorded takings unavailable. {reportQuery.error}</p>}
      {selectedQuery.loading && <p className="muted" role="status">Loading saved reconciliation for the selected day…</p>}
      {selectedQuery.error && <p className="notice error" role="alert">Selected reconciliation unavailable. {selectedQuery.error}</p>}
      {historyQuery.loading && <p className="muted" role="status">Loading reconciliation history…</p>}
      {historyQuery.error && <p className="notice error" role="alert">Reconciliation history unavailable. {historyQuery.error}</p>}

      <div className="grid-2" style={{ alignItems: "start" }}>
        <div className="panel" style={{ margin: 0 }}>
          <h3 style={{ marginTop: 0 }}>Your totals</h3>
          {visibleTenders.map((t) => (
            <label key={t}>
              {formatTenderLabel(t)}{" "}
              <span className="small muted">
                {reportQuery.data ? <>· recorded {formatMoney(recorded[t]?.amount ?? 0)} ({recorded[t]?.count ?? 0})</> : "· recorded amount unavailable"}
              </span>
              <input
                inputMode="decimal"
                placeholder={DECLARE_HINT[t]}
                value={declared[t]} disabled={busy || !canSave}
                onChange={(e) => setDeclared({ ...declared, [t]: e.target.value })}
              />
            </label>
          ))}
          {hiddenTenders.length > 0 && (
            <div className="flex-row" style={{ flexWrap: "wrap", gap: "0.4rem", marginBottom: "0.6rem" }}>
              {hiddenTenders.map((t) => (
                <button key={t} type="button" className="small secondary" disabled={busy || !canSave} onClick={() => setDeclared({ ...declared, [t]: "0" })}>
                  + {formatTenderLabel(t)}
                </button>
              ))}
            </div>
          )}
          <label>
            Allowed difference ({config.defaultCurrencySymbol}, optional)
            <input inputMode="decimal" placeholder="0.00" value={tolerance} disabled={busy || !canSave} onChange={(e) => setTolerance(e.target.value)} />
          </label>
          <label>
            Notes (optional)
            <input maxLength={1000} placeholder={`e.g. ${config.defaultCurrencySymbol}2 short, given as change`} value={notes} disabled={busy || !canSave} onChange={(e) => setNotes(e.target.value)} />
          </label>
          <button type="button" disabled={busy || !canSave} onClick={() => void submit()}>
            {busy ? "Saving…" : result && result.businessDate === date ? "Update end of day" : "Save end of day"}
          </button>
        </div>

        <div className="panel" style={{ margin: 0 }}>
          <div className="flex-between">
            <h3 style={{ marginTop: 0 }}>Result</h3>
            {result && <StatusTag status={result.status} />}
          </div>
          {!result && <p className="muted small">Save your totals to see any difference.</p>}
          {result && (
            <>
              <div className="table-wrap" style={{ margin: 0 }}>
                <table className="grid">
                  <thead>
                    <tr><th>Payment</th><th className="num">Recorded</th><th className="num">You hold</th><th className="num">Difference</th></tr>
                  </thead>
                  <tbody>
                    {result.lines.map((l) => (
                      <tr key={l.tenderType}>
                        <td><strong>{formatTenderLabel(l.tenderType)}</strong>
                          {l.settlementChannel === "EXTERNAL" && l.recordedCount > 0 && (
                            <div className="small muted">{l.referencedCount}/{l.recordedCount} with reference</div>
                          )}
                        </td>
                        <td className="num mono">{formatMoney(l.recordedPesewas)}</td>
                        <td className="num mono">{formatMoney(l.declaredPesewas)}</td>
                        <td className={`num mono ${varianceClass(l.variancePesewas)}`}>{signedMoney(l.variancePesewas)}</td>
                      </tr>
                    ))}
                    <tr>
                      <td><strong>Total</strong></td>
                      <td className="num mono"><strong>{formatMoney(result.recordedTotalPesewas)}</strong></td>
                      <td className="num mono"><strong>{formatMoney(result.declaredTotalPesewas)}</strong></td>
                      <td className={`num mono ${varianceClass(result.varianceTotalPesewas)}`}><strong>{signedMoney(result.varianceTotalPesewas)}</strong></td>
                    </tr>
                  </tbody>
                </table>
              </div>
              <p className="small muted" style={{ marginBottom: 0 }}>
                {result.businessDate}{result.revision > 1 ? ` · revision ${result.revision}` : ""} · saved by {result.submittedBy}
                {result.tolerancePesewas > 0 ? ` · allowed difference ${formatMoney(result.tolerancePesewas)}` : ""}
                {result.notes ? ` · ${result.notes}` : ""}
              </p>
            </>
          )}
        </div>
      </div>

      <div className="panel" style={{ marginTop: "1rem" }}>
        <h3 style={{ marginTop: 0 }}>Last 30 days</h3>
        <div className="table-wrap" style={{ margin: 0 }}>
          <table className="grid">
            <thead>
              <tr><th>Day</th><th>Branch</th><th>Status</th><th className="num">Recorded</th><th className="num">Difference</th></tr>
            </thead>
            <tbody>
              {history.map((h) => (
                <tr key={h.id} style={{ cursor: "pointer" }} onClick={() => { if (!busy) selectScope(h.branchId ?? "", h.businessDate); }}>
                  <td className="mono">{h.businessDate}</td>
                  <td>{h.branchId ? (branches.find((b) => b.id === h.branchId)?.name ?? "Branch") : "Whole business"}</td>
                  <td><StatusTag status={h.status} /></td>
                  <td className="num mono">{formatMoney(h.recordedTotalPesewas)}</td>
                  <td className={`num mono ${varianceClass(h.varianceTotalPesewas)}`}>{signedMoney(h.varianceTotalPesewas)}</td>
                </tr>
              ))}
              {historyQuery.data !== null && history.length === 0 && (
                <tr><td colSpan={5} className="muted" style={{ textAlign: "center" }}>No end-of-day checks yet.</td></tr>
              )}
            </tbody>
          </table>
        </div>
      </div>
    </>
  );
}

// -------------------------------------------------------------------------------------------------
// Traction report (merchant or whole platform)
// -------------------------------------------------------------------------------------------------

export interface TractionReport {
  merchantId: string | null;
  branchId: string | null;
  from: string;
  to: string;
  timezone: string;
  generatedAt: string;
  custodyMode: CustodyMode;
  summary: {
    recordedGmvPesewas: number;
    paymentCount: number;
    paidOrderCount: number;
    averageOrderValuePesewas: number;
    cashPesewas: number;
    externalPesewas: number;
    externalReferencedPesewas: number;
    elepayCollectedPesewas: number;
    referencedSharePercent: number;
    activeMerchants: number;
    activeBranches: number;
    activeTerminals: number;
  };
  tenderMix: { tenderType: string; settlementChannel: string; paymentCount: number; amountPesewas: number; referencedCount: number; referencedPesewas: number }[];
  monthly: { month: string; paymentCount: number; recordedGmvPesewas: number; activeMerchants: number }[];
  reconciliation: { reconciledDays: number; matchedDays: number; varianceDays: number; matchedRecordedPesewas: number; matchedSharePercent: number };
  kitchen: { ticketCount: number; averageFiredToReadySeconds: number | null };
  disclosure: string;
}

function daysAgoInAccra(days: number): string {
  const [y, m, d] = todayInAccra().split("-").map(Number);
  const dt = new Date(Date.UTC(y, m - 1, d));
  dt.setUTCDate(dt.getUTCDate() - days);
  return dt.toISOString().slice(0, 10);
}

function cedis(pesewas: number): string {
  return (pesewas / 100).toFixed(2);
}

function tractionCsv(r: TractionReport): string {
  const cur = config.defaultCurrency;
  const rows: (string | number)[][] = [
    [`${config.brandName} traction report`, r.merchantId ?? "All merchants"],
    ["Period", `${r.from} to ${r.to} (${r.timezone})`],
    [`Recorded GMV (${cur})`, cedis(r.summary.recordedGmvPesewas)],
    ["Payments", r.summary.paymentCount],
    ["Paid orders", r.summary.paidOrderCount],
    [`Average order (${cur})`, cedis(r.summary.averageOrderValuePesewas)],
    ["Own-rail payments with reference (%)", r.summary.referencedSharePercent],
    ["Reconciled and matched (%)", r.reconciliation.matchedSharePercent],
    ["Active merchants", r.summary.activeMerchants],
    ["Active branches", r.summary.activeBranches],
    [],
    ["Month", "Payments", `Recorded GMV (${cur})`, "Active merchants"],
    ...r.monthly.map((m) => [m.month, m.paymentCount, cedis(m.recordedGmvPesewas), m.activeMerchants]),
    [],
    ["Note", r.disclosure],
  ];
  return rows.map((row) => row.map((c) => `"${String(c).replace(/"/g, '""')}"`).join(",")).join("\n");
}

export function TractionReportView({ merchantId, platform = false }: { merchantId?: string; platform?: boolean }) {
  const [from, setFrom] = useState(() => daysAgoInAccra(29));
  const [to, setTo] = useState(() => todayInAccra());
  const params = new URLSearchParams({ from, to });
  if (!platform && merchantId) params.set("merchantId", merchantId);
  const validDates = !!from && !!to && from <= to;
  const path = validDates && (platform || merchantId)
    ? `${platform ? "/v1/ops/traction" : "/v1/pos/reports/traction"}?${params}`
    : null;
  const { data: report, error, loading, reload } = useApiQuery<TractionReport>(path);

  function exportCsv() {
    if (!report) return;
    const blob = new Blob(["\ufeff" + tractionCsv(report)], { type: "text/csv;charset=utf-8;" });
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    a.href = url;
    a.download = `elepay-traction-${report.from}-to-${report.to}.csv`;
    document.body.appendChild(a);
    a.click();
    a.remove();
    URL.revokeObjectURL(url);
  }

  const s = report?.summary;
  return (
    <>
      <div className="panel" style={{ padding: "0.9rem 1rem" }}>
        <div className="flex-between" style={{ flexWrap: "wrap", gap: "0.75rem" }}>
          <div>
            <h3 style={{ margin: 0 }}>{platform ? "Platform traction" : `Sales recorded through ${config.brandName}`}</h3>
            <p className="small muted" style={{ margin: "0.2rem 0 0" }}>{report?.timezone ?? config.defaultTimezone} business days</p>
          </div>
          <div className="flex-row" style={{ flexWrap: "wrap", gap: "0.5rem", alignItems: "center" }}>
            <input type="date" aria-label="From" value={from} max={to} onChange={(e) => setFrom(e.target.value)} style={{ width: "auto", margin: 0 }} />
            <input type="date" aria-label="To" value={to} min={from} max={todayInAccra()} onChange={(e) => setTo(e.target.value)} style={{ width: "auto", margin: 0 }} />
            <button type="button" className="small secondary" disabled={loading || !path} onClick={reload}>
              <IconRefresh size={13} /> {loading ? "Loading…" : "Refresh"}
            </button>
            <button type="button" className="small" disabled={!report} onClick={exportCsv}>
              <IconDownload size={13} /> Export CSV
            </button>
          </div>
        </div>
      </div>

      {!validDates && <p className="notice error" role="alert">Choose a valid start and end date.</p>}
      {error && <p className="notice error" role="alert">Could not load the report: {error}</p>}

      {report && s && (
        <>
          <div className="kpi-grid">
            <div className="kpi-card primary">
              <div className="kpi-label">Recorded GMV</div>
              <div className="kpi-value">{formatMoney(s.recordedGmvPesewas)}</div>
              <div className="kpi-meta">{s.paymentCount} payments · {s.paidOrderCount} paid orders</div>
            </div>
            <div className="kpi-card">
              <div className="kpi-label">Average order</div>
              <div className="kpi-value">{formatMoney(s.averageOrderValuePesewas)}</div>
              <div className="kpi-meta">Cash {formatMoney(s.cashPesewas)} · Own rails {formatMoney(s.externalPesewas)}</div>
            </div>
            <div className="kpi-card">
              <div className="kpi-label">With reference</div>
              <div className="kpi-value">{s.referencedSharePercent}%</div>
              <div className="kpi-meta">of mobile money, card and bank value</div>
            </div>
            <div className="kpi-card">
              <div className="kpi-label">Reconciled</div>
              <div className="kpi-value">{report.reconciliation.matchedSharePercent}%</div>
              <div className="kpi-meta">{report.reconciliation.matchedDays} matched · {report.reconciliation.varianceDays} with difference</div>
            </div>
            {platform && (
              <div className="kpi-card">
                <div className="kpi-label">Active restaurants</div>
                <div className="kpi-value">{s.activeMerchants}</div>
                <div className="kpi-meta">{s.activeBranches} branches · {s.activeTerminals} terminals</div>
              </div>
            )}
          </div>

          <div className="grid-2" style={{ marginTop: "1rem", alignItems: "start" }}>
            <div className="panel" style={{ margin: 0 }}>
              <h3 style={{ marginTop: 0 }}>By payment type</h3>
              <div className="table-wrap" style={{ margin: 0 }}>
                <table className="grid">
                  <thead><tr><th>Payment</th><th className="num">Count</th><th className="num">Amount</th><th className="num">With ref</th></tr></thead>
                  <tbody>
                    {report.tenderMix.map((t) => (
                      <tr key={t.tenderType}>
                        <td><strong>{formatTenderLabel(t.tenderType)}</strong></td>
                        <td className="num mono">{t.paymentCount}</td>
                        <td className="num mono">{formatMoney(t.amountPesewas)}</td>
                        <td className="num mono muted">{t.settlementChannel === "CASH" ? "—" : `${t.referencedCount}/${t.paymentCount}`}</td>
                      </tr>
                    ))}
                    {report.tenderMix.length === 0 && (
                      <tr><td colSpan={4} className="muted" style={{ textAlign: "center" }}>No sales in this period.</td></tr>
                    )}
                  </tbody>
                </table>
              </div>
            </div>
            <div className="panel" style={{ margin: 0 }}>
              <h3 style={{ marginTop: 0 }}>By month</h3>
              <div className="table-wrap" style={{ margin: 0 }}>
                <table className="grid">
                  <thead><tr><th>Month</th><th className="num">Payments</th><th className="num">Recorded GMV</th>{platform && <th className="num">Restaurants</th>}</tr></thead>
                  <tbody>
                    {report.monthly.map((m) => (
                      <tr key={m.month}>
                        <td className="mono">{m.month}</td>
                        <td className="num mono">{m.paymentCount}</td>
                        <td className="num mono">{formatMoney(m.recordedGmvPesewas)}</td>
                        {platform && <td className="num mono">{m.activeMerchants}</td>}
                      </tr>
                    ))}
                    {report.monthly.length === 0 && (
                      <tr><td colSpan={platform ? 4 : 3} className="muted" style={{ textAlign: "center" }}>No sales in this period.</td></tr>
                    )}
                  </tbody>
                </table>
              </div>
              <p className="small muted" style={{ marginBottom: 0 }}>
                Kitchen: {report.kitchen.ticketCount} tickets
                {report.kitchen.averageFiredToReadySeconds != null && ` · avg ${Math.round(report.kitchen.averageFiredToReadySeconds / 60)} min to ready`}
              </p>
            </div>
          </div>
          <p className="small muted" style={{ marginTop: "0.75rem" }}>{report.disclosure}</p>
        </>
      )}
    </>
  );
}

// -------------------------------------------------------------------------------------------------
// Operations: deployment custody banner and per-merchant custody pin
// -------------------------------------------------------------------------------------------------

interface MerchantCustody {
  merchantId: string;
  deploymentMode: CustodyMode;
  storedMode: CustodyMode | null;
  effectiveMode: CustodyMode;
  reason: string | null;
  updatedBy: string | null;
  updatedAt: string | null;
}

interface PlatformCustody {
  allowedByDeployment: boolean;
  enabled: boolean;
  effectiveMode: CustodyMode;
  reason: string | null;
  updatedBy: string | null;
  updatedAt: string | null;
}

/**
 * Platform-wide payment custody switch. Custody is on from launch; any ops admin can switch it off at once,
 * and only the main admin can switch it back on. Everyone else sees the state.
 */
export function DeploymentCustodyBanner({ isOpsAdmin = false, isMainAdmin = false, askReason }: {
  isOpsAdmin?: boolean;
  isMainAdmin?: boolean;
  askReason?: (title: string) => Promise<string | null>;
}) {
  const [d, setD] = useState<PlatformCustody | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const load = useCallback(() => {
    api<PlatformCustody>("/v1/ops/custody-mode/platform").then(setD).catch(() => setD(null));
  }, []);
  useEffect(() => { load(); }, [load]);
  if (!d) return null;

  async function toggle(enabled: boolean) {
    if (!askReason) return;
    const raw = await askReason(enabled
      ? "Reason for switching payment custody ON for the whole platform:"
      : "Reason for switching payment custody OFF for the whole platform:");
    if (raw === null) return;
    if (!raw.trim()) { setError("A reason is required."); return; }
    setBusy(true);
    setError(null);
    try {
      setD(await api<PlatformCustody>("/v1/ops/custody-mode/platform", { method: "PUT", body: { enabled, reason: raw.trim() } }));
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  const on = d.effectiveMode === "CUSTODIAL";
  return (
    <div className={`notice ${on ? "" : "ok"}`} role="status" style={{ display: "flex", gap: "0.5rem", alignItems: "center", flexWrap: "wrap" }}>
      <IconShieldCheck size={16} />
      <span style={{ flex: 1 }}>
        <strong>Payment custody {on ? "ON" : "OFF"}.</strong>{" "}
        {on
          ? "ELEPAY checkout, mobile money and card rails, wallets and payouts are available."
          : d.allowedByDeployment
            ? "ELEPAY records sales only: checkout, rails, wallets and payouts are locked off."
            : "This deployment is fixed as non-custodial and cannot be switched on here."}
        {d.updatedBy && d.reason ? ` Last changed by ${d.updatedBy}: ${d.reason}` : ""}
      </span>
      {on && isOpsAdmin && (
        <button type="button" className="small btn-danger" disabled={busy} onClick={() => void toggle(false)}>
          Switch custody off
        </button>
      )}
      {!on && d.allowedByDeployment && isMainAdmin && (
        <button type="button" className="small" disabled={busy} onClick={() => void toggle(true)}>
          Switch custody on
        </button>
      )}
      {!on && d.allowedByDeployment && isOpsAdmin && !isMainAdmin && (
        <span className="small muted">Only the main admin can switch custody back on.</span>
      )}
      {error && <span className="small" role="alert" style={{ width: "100%", color: "var(--danger, #b42318)" }}>{error}</span>}
    </div>
  );
}

export function MerchantCustodyPanel({ merchantId, canEdit, canEnable = false, askReason }: {
  merchantId: string;
  canEdit: boolean;
  /** Only the main admin may move a merchant onto ELEPAY rails. */
  canEnable?: boolean;
  askReason: (title: string) => Promise<string | null>;
}) {
  const [c, setC] = useState<MerchantCustody | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const load = useCallback(async () => {
    try {
      setC(await api<MerchantCustody>(`/v1/ops/merchants/${merchantId}/custody-mode`));
      setError(null);
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    }
  }, [merchantId]);

  useEffect(() => { void load(); }, [load]);

  async function pin(mode: CustodyMode) {
    const raw = await askReason(mode === "CUSTODIAL"
      ? "Reason for moving this merchant onto ELEPAY rails (e.g. signed merchant agreement reference):"
      : "Reason for keeping this merchant non-custodial:");
    if (raw === null) return;
    if (!raw.trim()) {
      setError("A reason is required.");
      return;
    }
    setBusy(true);
    setError(null);
    try {
      setC(await api<MerchantCustody>(`/v1/ops/merchants/${merchantId}/custody-mode`, {
        method: "PUT",
        body: { mode, reason: raw.trim() },
      }));
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className="panel" style={{ margin: "1rem 0 0" }}>
      <div className="flex-between" style={{ flexWrap: "wrap", gap: "0.5rem" }}>
        <div>
          <h3 style={{ margin: 0 }}>Payment custody</h3>
          {c && (
            <p className="small muted" style={{ margin: "0.2rem 0 0" }}>
              {c.effectiveMode === "CUSTODIAL"
                ? "ELEPAY may collect and settle this merchant's payments."
                : "Paid directly (cash and own mobile money, card machine or bank); ELEPAY records sales only."}
              {c.storedMode ? ` Pinned ${c.storedMode.replace("_", "-").toLowerCase()} by ${c.updatedBy}: ${c.reason}` : " Follows the deployment setting."}
            </p>
          )}
        </div>
        {c && (
          <div className="flex-row" style={{ gap: "0.4rem", alignItems: "center" }}>
            <span className={`tag ${c.effectiveMode === "CUSTODIAL" ? "pending" : "active"}`}>
              {c.effectiveMode === "CUSTODIAL" ? "Custodial" : "Non-custodial"}
            </span>
            {canEdit && c.effectiveMode === "CUSTODIAL" && (
              <button type="button" className="small secondary" disabled={busy} onClick={() => void pin("NON_CUSTODIAL")}>
                Keep non-custodial
              </button>
            )}
            {canEnable && c.deploymentMode === "CUSTODIAL" && c.effectiveMode !== "CUSTODIAL" && (
              <button type="button" className="small" disabled={busy} onClick={() => void pin("CUSTODIAL")}>
                Move onto ELEPAY rails
              </button>
            )}
          </div>
        )}
      </div>
      {error && <p className="notice error" role="alert" style={{ marginBottom: 0 }}>{error}</p>}
    </div>
  );
}
