import { useEffect, useState, type FormEvent } from "react";
import { api } from "./api";
import { formatMoney } from "./money";

export interface PaymentRoute {
  channel: string;
  network: string;
  mainRail: string;
  backupRail: string | null;
  costBps: number;
  costFixed: number;
  enabled: boolean;
  version: number;
  updatedBy: string;
  updatedAt: string;
}

interface PendingRoute {
  proposalId: string;
  change: Record<string, unknown>;
  proposedBy: string;
  reason: string | null;
}

interface RoutesView {
  routes: PaymentRoute[];
  pending: PendingRoute[];
  connections: { name: string; healthy: boolean }[];
  momoNetworks: string[];
}

interface HistoryEntry {
  version: number;
  mainRail: string;
  backupRail: string | null;
  costBps: number;
  costFixed: number;
  enabled: boolean;
  approvedBy: string;
  proposedBy: string;
  reason: string | null;
  changedAt: string;
}

const CHANNELS: Record<string, string> = { momo: "Mobile money", card: "Card", bank: "Bank transfer", ghqr: "GhQR" };

export function routeName(channel: string, network: string): string {
  return channel === "momo" ? `${CHANNELS.momo} · ${network}` : CHANNELS[channel] ?? channel;
}

/** What an approver is agreeing to, built from the exact values that will be applied. */
export function describeRoute(r: Record<string, unknown>): string {
  if (r.enabled === false) return "Switch this route off";
  const backup = r.backupRail ? `, backup ${String(r.backupRail)}` : ", no backup";
  return `Main ${String(r.mainRail)}${backup}, cost ${formatCost(Number(r.costBps), Number(r.costFixed))}`;
}

export function formatCost(bps: number, fixed: number): string {
  return `${bps / 100}% + ${formatMoney(fixed)}`;
}

/** "1.5" percent as 150 basis points, or null when it is not a percentage with at most two decimals. */
export function percentToBps(text: string): number | null {
  if (!/^\d{1,3}(\.\d{1,2})?$/.test(text.trim())) return null;
  const bps = Math.round(Number(text) * 100);
  return bps <= 10_000 ? bps : null;
}

interface Draft {
  channel: string;
  network: string;
  mainRail: string;
  backupRail: string;
  percent: string;
  fixed: string;
  version: number;
  reason: string;
}

const EMPTY: Draft = { channel: "momo", network: "", mainRail: "", backupRail: "", percent: "0", fixed: "0.00", version: 0, reason: "" };

export function PaymentRoutes({ canPropose, canApprove, me }: { canPropose: boolean; canApprove: boolean; me: string }) {
  const [view, setView] = useState<RoutesView | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [msg, setMsg] = useState<string | null>(null);
  const [draft, setDraft] = useState<Draft | null>(null);
  const [busy, setBusy] = useState(false);
  const [history, setHistory] = useState<{ key: string; rows: HistoryEntry[] } | null>(null);

  async function load() {
    try {
      setView(await api<RoutesView>("/v1/ops/payment-routes"));
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    }
  }

  useEffect(() => { void load(); }, []);

  async function run(action: () => Promise<string>) {
    setBusy(true);
    setError(null);
    setMsg(null);
    try {
      setMsg(await action());
      setDraft(null);
      setHistory(null);
      await load();
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  const send = (body: Record<string, unknown>) => run(async () => {
    const res = await api<{ code?: string }>("/v1/ops/payment-routes/changes", { body });
    return res.code === "pending_approval"
      ? "Change proposed. A different operations administrator must approve it before payments follow it."
      : "Route changed. New payments follow it now.";
  });

  function submit(e: FormEvent) {
    e.preventDefault();
    if (!draft) return;
    const costBps = percentToBps(draft.percent);
    const fixed = /^\d{1,5}(\.\d{1,2})?$/.test(draft.fixed.trim()) ? Math.round(Number(draft.fixed) * 100) : null;
    if (costBps === null || fixed === null) {
      setError("Enter the cost as numbers, for example 1.5 and 0.50.");
      return;
    }
    void send({
      channel: draft.channel, network: draft.network || null, mainRail: draft.mainRail,
      backupRail: draft.backupRail || null, costBps, costFixed: fixed, enabled: true,
      expectedVersion: draft.version, reason: draft.reason.trim(),
    });
  }

  function switchOff(r: PaymentRoute) {
    const reason = window.prompt("Reason for switching this route off")?.trim();
    if (!reason) return;
    void send({
      channel: r.channel, network: r.network, mainRail: r.mainRail, backupRail: r.backupRail,
      costBps: r.costBps, costFixed: r.costFixed, enabled: false, expectedVersion: r.version, reason,
    });
  }

  function review(id: string, action: "approve" | "reject") {
    const note = action === "reject" ? window.prompt("Reason for rejecting")?.trim() : "";
    if (action === "reject" && !note) return;
    void run(async () => {
      await api(`/v1/ops/maker-checker/proposals/${id}/${action}`, { body: { note } });
      return action === "approve" ? "Approved. New payments follow this route now." : "Change rejected.";
    });
  }

  async function toggleHistory(r: PaymentRoute) {
    const key = `${r.channel}:${r.network}`;
    if (history?.key === key) {
      setHistory(null);
      return;
    }
    try {
      setHistory({ key, rows: await api<HistoryEntry[]>(`/v1/ops/payment-routes/${encodeURIComponent(r.channel)}/${encodeURIComponent(r.network)}/history`) });
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    }
  }

  function edit(r: PaymentRoute) {
    setMsg(null);
    setError(null);
    setDraft({
      channel: r.channel, network: r.network, mainRail: r.mainRail, backupRail: r.backupRail ?? "",
      percent: String(r.costBps / 100), fixed: (r.costFixed / 100).toFixed(2), version: r.version, reason: "",
    });
  }

  const set = (patch: Partial<Draft>) => setDraft((d) => (d ? { ...d, ...patch } : d));
  const connection = (name: string | null) => {
    if (!name) return <span className="muted">None</span>;
    const c = view?.connections.find((x) => x.name === name);
    return <>{name} <span className={`tag ${!c ? "failed" : c.healthy ? "active" : "pending"}`}>{!c ? "Not installed" : c.healthy ? "Working" : "Down"}</span></>;
  };

  return (
    <div>
      <div className="panel" style={{ padding: "0.85rem 1rem", marginBottom: "0.85rem" }}>
        <div className="flex-between">
          <div>
            <strong style={{ fontSize: "0.92rem" }}>Which connection carries each payment</strong>
            <div className="small muted">
              New payments use the main connection, or the backup while the main one is down. A payment already sent is
              never sent again on the backup. Without a route, a payment uses the connection named after its network.
              One administrator proposes a change and a different one approves it.
            </div>
          </div>
          {canPropose && !draft && (view?.connections.length ?? 0) > 0 && (
            <button type="button" className="small" onClick={() => { setMsg(null); setError(null); setDraft(EMPTY); }}>Add route</button>
          )}
        </div>
      </div>

      {!canPropose && <p className="notice warn">View-only: only an Operations Administrator (ops_admin) can propose changes.</p>}
      {error && <p className="notice error" role="alert">{error}</p>}
      {msg && <p className="notice ok">{msg}</p>}
      {!view && !error && <p className="muted">Loading routes…</p>}
      {view && view.connections.length === 0 && (
        <p className="notice warn">No payment connection is installed yet, so there is nothing to route to. Routes can be added once your developers install one.</p>
      )}

      {draft && view && (
        <form className="panel" onSubmit={submit} style={{ marginBottom: "0.85rem" }}>
          <h3 style={{ marginTop: 0 }}>{draft.version ? `Change ${routeName(draft.channel, draft.network)}` : "New route"}</h3>
          <div className="row" style={{ gap: "0.5rem", alignItems: "flex-end", flexWrap: "wrap" }}>
            {draft.version === 0 && (
              <label style={{ flex: "1 1 11rem" }}>Kind of payment
                <select value={draft.channel} onChange={(e) => set({ channel: e.target.value, network: "" })}>
                  {Object.entries(CHANNELS).map(([k, label]) => <option key={k} value={k}>{label}</option>)}
                </select>
              </label>
            )}
            {draft.version === 0 && draft.channel === "momo" && (
              <label style={{ flex: "1 1 11rem" }}>Network
                <select required value={draft.network} onChange={(e) => set({ network: e.target.value })}>
                  <option value="">Choose…</option>
                  {view.momoNetworks.map((n) => <option key={n} value={n}>{n}</option>)}
                </select>
              </label>
            )}
            <label style={{ flex: "1 1 11rem" }}>Main connection
              <select required value={draft.mainRail} onChange={(e) => set({ mainRail: e.target.value })}>
                <option value="">Choose…</option>
                {view.connections.map((c) => <option key={c.name} value={c.name}>{c.name}</option>)}
              </select>
            </label>
            <label style={{ flex: "1 1 11rem" }}>Backup connection
              <select value={draft.backupRail} onChange={(e) => set({ backupRail: e.target.value })}>
                <option value="">None</option>
                {view.connections.filter((c) => c.name !== draft.mainRail).map((c) => <option key={c.name} value={c.name}>{c.name}</option>)}
              </select>
            </label>
            <label style={{ flex: "1 1 8rem" }}>Expected cost (%)
              <input inputMode="decimal" required value={draft.percent} onChange={(e) => set({ percent: e.target.value })} />
            </label>
            <label style={{ flex: "1 1 8rem" }}>Plus fixed (GH₵)
              <input inputMode="decimal" required value={draft.fixed} onChange={(e) => set({ fixed: e.target.value })} />
            </label>
            <label style={{ flex: "2 1 16rem" }}>Reason
              <input required maxLength={500} value={draft.reason} onChange={(e) => set({ reason: e.target.value })} />
            </label>
            <button disabled={busy}>Propose change</button>
            <button type="button" className="secondary" disabled={busy} onClick={() => setDraft(null)}>Cancel</button>
          </div>
        </form>
      )}

      {view?.pending.map((p) => (
        <div key={p.proposalId} className="notice warn" style={{ marginBottom: "0.85rem" }}>
          <strong>Awaiting approval: {routeName(String(p.change.channel), String(p.change.network))}</strong>
          <div>{describeRoute(p.change)}</div>
          <div className="small">Proposed by {p.proposedBy}{p.reason ? ` — ${p.reason}` : ""}</div>
          {p.proposedBy === me ? <span className="small">A different administrator must approve this.</span> : canApprove && (
            <div className="row" style={{ gap: "0.5rem", marginTop: "0.4rem" }}>
              <button type="button" className="small" disabled={busy} onClick={() => review(p.proposalId, "approve")}>Approve</button>
              <button type="button" className="small secondary" disabled={busy} onClick={() => review(p.proposalId, "reject")}>Reject</button>
            </div>
          )}
        </div>
      ))}

      {view && view.routes.length === 0 && view.connections.length > 0 && <p className="muted">No routes yet. Each payment uses the connection named after its network.</p>}
      {view && view.routes.length > 0 && (
        <div className="table-wrap">
          <table className="grid">
            <thead><tr><th>Payment</th><th>Main</th><th>Backup</th><th>Expected cost</th><th>Last change</th><th>Actions</th></tr></thead>
            <tbody>
              {view.routes.map((r) => {
                const waiting = view.pending.some((p) => p.change.channel === r.channel && p.change.network === r.network);
                return (
                  <tr key={`${r.channel}:${r.network}`}>
                    <td className="small"><strong>{routeName(r.channel, r.network)}</strong>{!r.enabled && <> <span className="tag failed">Off</span></>}</td>
                    <td className="small">{connection(r.mainRail)}</td>
                    <td className="small">{connection(r.backupRail)}</td>
                    <td className="small">{formatCost(r.costBps, r.costFixed)}</td>
                    <td className="small">v{r.version} by {r.updatedBy}<div className="muted">{new Date(r.updatedAt).toLocaleString()}</div></td>
                    <td className="num" style={{ whiteSpace: "nowrap" }}>
                      {canPropose && !waiting && <button type="button" className="small" disabled={busy} onClick={() => edit(r)}>{r.enabled ? "Change" : "Switch on"}</button>}
                      {canPropose && !waiting && r.enabled && <button type="button" className="small secondary" disabled={busy} onClick={() => switchOff(r)}>Switch off</button>}
                      <button type="button" className="small secondary" onClick={() => void toggleHistory(r)}>History</button>
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      )}

      {history && (
        <div className="table-wrap" style={{ marginTop: "0.85rem" }}>
          <table className="grid">
            <caption>History of {routeName(...(history.key.split(":") as [string, string]))}</caption>
            <thead><tr><th>Version</th><th>Route</th><th>Proposed by</th><th>Approved by</th><th>Reason</th><th>When</th></tr></thead>
            <tbody>
              {history.rows.map((h) => (
                <tr key={h.version}>
                  <td className="small">v{h.version}</td>
                  <td className="small">{describeRoute({ ...h })}</td>
                  <td className="small">{h.proposedBy}</td>
                  <td className="small">{h.approvedBy}</td>
                  <td className="small">{h.reason ?? "—"}</td>
                  <td className="small">{new Date(h.changedAt).toLocaleString()}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </div>
  );
}
