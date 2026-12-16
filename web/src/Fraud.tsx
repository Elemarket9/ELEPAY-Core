import { useEffect, useState, type FormEvent } from "react";
import { api } from "./api";
import { formatMoney } from "./money";

export interface Results {
  testPayments: number; testFraud: number; auc: number; averagePrecision: number; alertsPerThousand: number;
  alertsThatWereFraud: number; fraudFound: number; verdict: string;
}
interface ModelView { id: string; version: number; status: string; trainedBy: string; trainedAt: string; activatedBy: string | null; results: Results }
interface Overview { examples: { fraud: number; genuine: number; fraudNeeded: number; genuineNeeded: number }; models: ModelView[] }
interface Review {
  id: string; action: string; amount: number; at: string; reference: string | null; stopped: boolean; reason: string | null;
  score: number | null; because: string[]; fraud: boolean | null; labelledBy: string | null;
}

const STATUS: Record<string, [string, string]> = {
  active: ["In use", "active"], candidate: ["Passed its test", "pending"], not_good_enough: ["Did not pass", "failed"], retired: ["Used before", "failed"],
};

/** The test result in words a manager can act on. */
export function describeResults(r: Results): string {
  const pct = (n: number) => `${Math.round(n * 100)}%`;
  return `Tested on ${r.testPayments.toLocaleString()} later payments it had never seen, ${r.testFraud} of them fraud. `
    + `It raised ${Math.round(r.alertsPerThousand)} alerts per 1,000 payments, ${pct(r.alertsThatWereFraud)} of the alerts were fraud, and it found ${pct(r.fraudFound)} of all the fraud.`;
}

/** Where the risk team judges payments, which is what the model learns from, and looks after the model. */
export function Fraud({ canJudge }: { canJudge: boolean }) {
  const [overview, setOverview] = useState<Overview | null>(null);
  const [rows, setRows] = useState<Review[] | null>(null);
  const [reference, setReference] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [msg, setMsg] = useState<string | null>(null);

  async function load(ref = reference.trim()) {
    const [o, r] = await Promise.all([
      api<Overview>("/v1/ops/fraud"),
      api<Review[]>(`/v1/ops/fraud/reviews${ref ? `?reference=${encodeURIComponent(ref)}` : ""}`),
    ]);
    setOverview(o);
    setRows(r);
  }

  async function run(action: () => Promise<string | null>) {
    setBusy(true);
    setError(null);
    setMsg(null);
    try {
      const done = await action();
      await load();
      setMsg(done);
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  useEffect(() => { void run(async () => null); }, []);

  const judge = (r: Review, fraud: boolean) => run(async () => {
    await api(`/v1/ops/fraud/reviews/${r.id}`, { body: { fraud } });
    return fraud ? "Marked as fraud. This does not reverse the payment or freeze anyone." : "Marked as genuine.";
  });
  const e = overview?.examples;
  const ready = e && e.fraud >= e.fraudNeeded && e.genuine >= e.genuineNeeded;

  return (
    <div>
      {error && <p className="notice error" role="alert">{error}</p>}
      {msg && <p className="notice ok">{msg}</p>}

      <section className="panel" style={{ marginBottom: "0.85rem" }}>
        <h3 style={{ marginTop: 0 }}>Payments to check</h3>
        <p className="small muted">Payments the rules stopped or the model picked out. Only mark a payment once you have checked it: the model learns from your answers.</p>
        <form onSubmit={(ev: FormEvent) => { ev.preventDefault(); void run(async () => null); }}>
          <label>Find a payment by its reference
            <input value={reference} onChange={(ev) => setReference(ev.target.value)} placeholder="Leave empty for the waiting list" />
          </label>
          <button className="small" disabled={busy}>Find</button>
        </form>
        <div className="table-wrap" style={{ marginTop: "0.75rem" }}>
          <table className="grid">
            <thead><tr><th>When</th><th>Payment</th><th>Why it is here</th><th /></tr></thead>
            <tbody>
              {rows?.map((r) => (
                <tr key={r.id}>
                  <td className="small">{new Date(r.at).toLocaleString()}</td>
                  <td className="small">{formatMoney(r.amount)}<div className="mono muted">{r.reference}</div></td>
                  <td className="small">
                    {r.stopped && <div>Stopped: {r.reason}</div>}
                    {r.score !== null && <div>Model: {Math.round(r.score * 100)}% likely fraud{r.because.length > 0 ? `, because of ${r.because.join("; ")}` : ""}</div>}
                    {r.fraud !== null && <div className="muted">Marked {r.fraud ? "fraud" : "genuine"} by {r.labelledBy}</div>}
                  </td>
                  <td className="num">
                    {canJudge && (
                      <>
                        <button type="button" className="small btn-danger" disabled={busy} onClick={() => void judge(r, true)}>Fraud</button>{" "}
                        <button type="button" className="small secondary" disabled={busy} onClick={() => void judge(r, false)}>Genuine</button>
                      </>
                    )}
                  </td>
                </tr>
              ))}
              {rows?.length === 0 && <tr><td colSpan={4} className="muted" style={{ textAlign: "center", padding: "1.5rem" }}>{reference.trim() ? "No payment has that reference." : "Nothing waiting."}</td></tr>}
            </tbody>
          </table>
        </div>
      </section>

      <section className="panel">
        <h3 style={{ marginTop: 0 }}>Fraud model</h3>
        <p className="small muted">It learns from your past payments and raises alerts here and under Exceptions. It cannot stop, delay or refuse a payment.</p>
        {e && (
          <p className="small">
            Examples to learn from: <strong>{e.fraud.toLocaleString()}</strong> fraud (needs {e.fraudNeeded}) and <strong>{e.genuine.toLocaleString()}</strong> genuine (needs {e.genuineNeeded.toLocaleString()}).
            {!ready && " It cannot learn until both are reached."}
          </p>
        )}
        {canJudge && ready && <button type="button" disabled={busy} onClick={() => void run(async () => (await api<ModelView>("/v1/ops/fraud/models", { method: "POST", timeoutMs: 180_000 })).results.verdict)}>{busy ? "Working…" : "Train a new model"}</button>}
        {overview?.models.map((m) => {
          const [label, tone] = STATUS[m.status] ?? [m.status, "pending"];
          return (
            <div key={m.id} style={{ borderTop: "1px solid var(--border, #ddd)", padding: "0.75rem 0", marginTop: "0.75rem" }}>
              <strong>Version {m.version}</strong> <span className={`tag ${tone}`}>{label}</span>
              <div className="small">{m.results.verdict} {describeResults(m.results)}</div>
              <div className="small muted">Trained {new Date(m.trainedAt).toLocaleString()} by {m.trainedBy}{m.activatedBy ? ` · switched on by ${m.activatedBy}` : ""}</div>
              {canJudge && (m.status === "candidate" || m.status === "retired") && (
                <button type="button" className="small" disabled={busy} onClick={() => void run(async () => {
                  const res = await api<{ code?: string }>(`/v1/ops/fraud/models/${m.id}/activate`, { method: "POST" });
                  return res.code === "pending_approval" ? "Asked for. An administrator must approve it under Maker-Checker." : "Switched on.";
                })}>Ask to use this model</button>
              )}
              {canJudge && m.status === "active" && (
                <button type="button" className="small secondary" disabled={busy} onClick={() => void run(async () => { await api("/v1/ops/fraud/models/switch-off", { method: "POST" }); return "Switched off. No more alerts from the model."; })}>Switch off</button>
              )}
            </div>
          );
        })}
      </section>
    </div>
  );
}
