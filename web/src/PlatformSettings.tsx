import { useEffect, useState } from "react";
import { api } from "./api";
import { useApiQuery } from "./useApiQuery";
import { formatMoney } from "./money";

export interface SettingView {
  key: string;
  area: string;
  label: string;
  description: string;
  unit: string;
  defaultValue: string;
  value: string;
  version: number;
  updatedBy: string | null;
  updatedAt: string | null;
}

export interface PendingChange {
  proposalId: string;
  value: string;
  proposedBy: string;
  reason: string | null;
  proposedAt: string;
}

export interface SettingRow {
  setting: SettingView;
  pending: PendingChange | null;
  /** True when the signed-in person's department owns this setting. */
  canPropose: boolean;
}

interface HistoryEntry {
  version: number;
  oldValue: string | null;
  newValue: string;
  changedBy: string;
  proposedBy: string | null;
  reason: string | null;
  changedAt: string;
}

/** Human-readable value, keeping the exact stored value visible for amounts and rates. */
export function formatSettingValue(unit: string, value: string): string {
  const n = Number(value);
  if (unit === "pesewas" && Number.isFinite(n)) return `${formatMoney(n)} (${value})`;
  if (unit === "bps" && Number.isFinite(n)) return `${(n / 100).toLocaleString(undefined, { maximumFractionDigits: 2 })}% (${value} bps)`;
  if (unit === "percent" && Number.isFinite(n)) return `${value}%`;
  if (unit === "factor") return `${value}×`;
  return value;
}

/** Settings grouped by area, in a stable order. */
export function groupByArea(rows: SettingRow[]): [string, SettingRow[]][] {
  const groups = new Map<string, SettingRow[]>();
  for (const row of rows) {
    const list = groups.get(row.setting.area) ?? [];
    list.push(row);
    groups.set(row.setting.area, list);
  }
  return [...groups.entries()].sort(([a], [b]) => a.localeCompare(b));
}

export function PlatformSettings({ canApprove, me }: { canApprove: boolean; me: string }) {
  const [rows, setRows] = useState<SettingRow[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [msg, setMsg] = useState<string | null>(null);
  const [editing, setEditing] = useState<string | null>(null);
  const [draftValue, setDraftValue] = useState("");
  const [draftReason, setDraftReason] = useState("");
  const [busy, setBusy] = useState(false);
  const [historyFor, setHistoryFor] = useState<string | null>(null);
  const history = useApiQuery<HistoryEntry[]>(historyFor ? `/v1/ops/settings/${encodeURIComponent(historyFor)}/history` : null);

  async function load() {
    setLoading(true);
    try {
      setRows(await api<SettingRow[]>("/v1/ops/settings"));
      setError(null);
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => { void load(); }, []);

  function startEdit(s: SettingView) {
    setEditing(s.key);
    setDraftValue(s.value);
    setDraftReason("");
    setMsg(null);
    setError(null);
  }

  async function propose(key: string) {
    if (!draftReason.trim()) {
      setError("Give a reason, for example the circular or decision behind the change.");
      return;
    }
    setBusy(true);
    setError(null);
    try {
      const res = await api<{ code?: string; message?: string; status?: string }>(
        `/v1/ops/settings/${encodeURIComponent(key)}/changes`,
        { body: { value: draftValue.trim(), reason: draftReason.trim() } },
      );
      setMsg(res.code === "pending_approval"
        ? "Change proposed. A different operations administrator must approve it before it takes effect."
        : "Change applied.");
      setEditing(null);
      await load();
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  async function review(proposalId: string, action: "approve" | "reject") {
    const note = action === "reject" ? window.prompt("Reason for rejecting") : "";
    if (note === null) return;
    if (action === "reject" && !note.trim()) {
      setError("A rejection reason is required.");
      return;
    }
    setBusy(true);
    setError(null);
    try {
      await api(`/v1/ops/maker-checker/proposals/${proposalId}/${action}`, { body: { note } });
      setMsg(action === "approve" ? "Approved. The new value is now in effect." : "Change rejected.");
      history.reload();
      await load();
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <div>
      <div className="panel" style={{ padding: "0.85rem 1rem", marginBottom: "0.85rem" }}>
        <strong style={{ fontSize: "0.92rem" }}>Business settings</strong>
        <div className="small muted">
          Tax bands, KYC limits, loyalty, risk thresholds and batch limits. The department that owns a setting proposes a change;
          a different person, an administrator, approves it before it takes effect. Every change is kept in the history.
        </div>
      </div>

      {rows.length > 0 && !rows.some((x) => x.canPropose) && <p className="notice">You can view these settings. Their departments propose changes.</p>}
      {error && <p className="notice error" role="alert">{error}</p>}
      {msg && <p className="notice ok">{msg}</p>}
      {history.error && <p className="notice error" role="alert">Could not load history for {historyFor}. {history.error}</p>}
      {history.loading && <p className="muted">Loading history for {historyFor}…</p>}
      {loading && rows.length === 0 && <p className="muted">Loading settings…</p>}

      {groupByArea(rows).map(([area, list]) => (
        <section key={area} className="panel" style={{ marginBottom: "0.85rem" }}>
          <h3 style={{ marginTop: 0 }}>{area}</h3>
          <div className="table-wrap">
            <table className="grid">
              <thead>
                <tr><th>Setting</th><th>Current value</th><th>Last change</th><th>Actions</th></tr>
              </thead>
              <tbody>
                {list.map(({ setting: s, pending, canPropose }) => (
                  <SettingRowView
                    key={s.key}
                    s={s}
                    pending={pending}
                    me={me}
                    canPropose={canPropose}
                    canApprove={canApprove}
                    busy={busy}
                    editing={editing === s.key}
                    draftValue={draftValue}
                    draftReason={draftReason}
                    onDraftValue={setDraftValue}
                    onDraftReason={setDraftReason}
                    onEdit={() => startEdit(s)}
                    onCancel={() => setEditing(null)}
                    onPropose={() => void propose(s.key)}
                    onReview={(action) => pending && void review(pending.proposalId, action)}
                    onHistory={() => setHistoryFor(historyFor === s.key ? null : s.key)}
                    history={historyFor === s.key ? history.data : null}
                  />
                ))}
              </tbody>
            </table>
          </div>
        </section>
      ))}
    </div>
  );
}

interface RowProps {
  s: SettingView;
  pending: PendingChange | null;
  me: string;
  canPropose: boolean;
  canApprove: boolean;
  busy: boolean;
  editing: boolean;
  draftValue: string;
  draftReason: string;
  onDraftValue: (v: string) => void;
  onDraftReason: (v: string) => void;
  onEdit: () => void;
  onCancel: () => void;
  onPropose: () => void;
  onReview: (action: "approve" | "reject") => void;
  onHistory: () => void;
  history: HistoryEntry[] | null;
}

function SettingRowView(p: RowProps) {
  const { s, pending } = p;
  const isDefault = s.value === s.defaultValue;
  return (
    <>
      <tr>
        <td className="small" style={{ maxWidth: "22rem" }}>
          <strong>{s.label}</strong>
          <div className="muted">{s.description}</div>
          <div className="mono muted">{s.key}</div>
        </td>
        <td className="small">
          <span className="mono">{formatSettingValue(s.unit, s.value)}</span>
          {isDefault ? <div className="muted">Default</div> : <div className="muted">Default: {formatSettingValue(s.unit, s.defaultValue)}</div>}
          {pending && (
            <div className="notice warn" style={{ marginTop: "0.4rem" }}>
              Pending: <span className="mono">{formatSettingValue(s.unit, pending.value)}</span> by {pending.proposedBy}
              {pending.reason ? ` — ${pending.reason}` : ""}
            </div>
          )}
        </td>
        <td className="small">{s.version > 0 ? <>v{s.version} by {s.updatedBy}<div className="muted">{s.updatedAt ? new Date(s.updatedAt).toLocaleString() : ""}</div></> : <span className="muted">Never changed</span>}</td>
        <td className="num" style={{ whiteSpace: "nowrap" }}>
          {pending && p.canApprove && pending.proposedBy !== p.me && (
            <>
              <button className="small" disabled={p.busy} onClick={() => p.onReview("approve")}>Approve</button>
              <button className="small secondary" disabled={p.busy} onClick={() => p.onReview("reject")}>Reject</button>
            </>
          )}
          {pending && pending.proposedBy === p.me && <span className="small muted">Awaiting another admin</span>}
          {!pending && p.canPropose && !p.editing && <button className="small" disabled={p.busy} onClick={p.onEdit}>Change</button>}
          <button className="small secondary" onClick={p.onHistory}>History</button>
        </td>
      </tr>
      {p.editing && (
        <tr>
          <td colSpan={4}>
            <div className="row" style={{ gap: "0.5rem", alignItems: "flex-end", flexWrap: "wrap" }}>
              <label style={{ flex: "2 1 18rem" }}>
                New value
                <input aria-label={`New value for ${s.label}`} className="mono" value={p.draftValue} onChange={(e) => p.onDraftValue(e.target.value)} />
              </label>
              <label style={{ flex: "2 1 18rem" }}>
                Reason
                <input aria-label="Reason for the change" maxLength={500} placeholder="e.g. GRA 2027 bands" value={p.draftReason} onChange={(e) => p.onDraftReason(e.target.value)} />
              </label>
              <button disabled={p.busy} onClick={p.onPropose}>Propose change</button>
              <button className="secondary" disabled={p.busy} onClick={p.onCancel}>Cancel</button>
            </div>
          </td>
        </tr>
      )}
      {p.history && (
        <tr>
          <td colSpan={4}>
            {p.history.length === 0 ? <span className="small muted">No changes yet; the default applies.</span> : (
              <table className="grid">
                <thead><tr><th>Version</th><th>From</th><th>To</th><th>Proposed by</th><th>Approved by</th><th>Reason</th><th>When</th></tr></thead>
                <tbody>
                  {p.history.map((h) => (
                    <tr key={h.version}>
                      <td className="small">v{h.version}</td>
                      <td className="mono small">{h.oldValue ?? "—"}</td>
                      <td className="mono small">{h.newValue}</td>
                      <td className="small">{h.proposedBy ?? "—"}</td>
                      <td className="small">{h.changedBy}</td>
                      <td className="small">{h.reason ?? "—"}</td>
                      <td className="small">{new Date(h.changedAt).toLocaleString()}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
          </td>
        </tr>
      )}
    </>
  );
}
