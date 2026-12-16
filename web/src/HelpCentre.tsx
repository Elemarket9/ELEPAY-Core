import { useEffect, useState, type FormEvent } from "react";
import { api } from "./api";
import { config } from "./config";

export interface Article { audience: string; question: string; answer: string }
interface ServiceStatus { kind: string; network: string | null; state: string }
interface StaffArticle extends Article { id: string; published: boolean; updatedBy: string; updatedAt: string }

const AUDIENCES: Record<string, string> = { payer: "Paying with ELEPAY", merchant: "Businesses", developer: "Developers" };
const KINDS: Record<string, string> = { momo: "Mobile money", card: "Cards", ghqr: "GhQR" };
const STATES: Record<string, [string, string]> = {
  working: ["Working", "active"], disrupted: ["Having problems", "pending"], unavailable: ["Not available", "failed"],
};

/** Articles containing every word typed. */
export function searchArticles<T extends Article>(articles: T[], query: string): T[] {
  const words = query.toLowerCase().split(/\s+/).filter(Boolean);
  return articles.filter((a) => words.every((w) => `${a.question} ${a.answer}`.toLowerCase().includes(w)));
}

/** Public help: search the answers, see whether services are working, then reach a person. */
export function HelpCentre() {
  const [help, setHelp] = useState<{ articles: Article[]; services: ServiceStatus[] } | null>(null);
  const [query, setQuery] = useState("");
  const [error, setError] = useState(false);

  useEffect(() => {
    api<{ articles: Article[]; services: ServiceStatus[] }>("/v1/public/help").then(setHelp).catch(() => setError(true));
  }, []);

  const found = searchArticles(help?.articles ?? [], query);
  return (
    <main className="narrow">
      <h1>Help centre</h1>
      {error && <p className="notice error" role="alert">We could not load help right now. Please try again shortly.</p>}
      {help && (
        <>
          {help.articles.length > 0 && (
            <label>What do you need help with?
              <input type="search" value={query} onChange={(e) => setQuery(e.target.value)} placeholder="For example: payment not received" />
            </label>
          )}
          {Object.entries(AUDIENCES).map(([audience, title]) => {
            const list = found.filter((a) => a.audience === audience);
            return list.length > 0 && (
              <section key={audience} className="panel" style={{ marginBottom: "0.85rem" }}>
                <h2 style={{ marginTop: 0 }}>{title}</h2>
                {list.map((a) => <details key={a.question}><summary>{a.question}</summary><p style={{ whiteSpace: "pre-line" }}>{a.answer}</p></details>)}
              </section>
            );
          })}
          {help.articles.length > 0 && found.length === 0 && <p className="muted">No answer matches. Try fewer words{config.supportEmail || config.supportUrl ? ", or contact us below" : ""}.</p>}
          <section className="panel" style={{ marginBottom: "0.85rem" }}>
            <h2 style={{ marginTop: 0 }}>Service status</h2>
            {help.services.length === 0 && <p className="muted">No payment services are switched on yet.</p>}
            {help.services.map((s) => {
              const [label, tone] = STATES[s.state] ?? STATES.unavailable;
              return (
                <div key={`${s.kind}${s.network}`} className="flex-between" style={{ padding: "0.35rem 0" }}>
                  <span>{KINDS[s.kind] ?? s.kind}{s.network ? ` · ${s.network}` : ""}</span><span className={`tag ${tone}`}>{label}</span>
                </div>
              );
            })}
          </section>
        </>
      )}
      {(config.supportEmail || config.supportUrl) && (
        <section className="panel">
          <h2 style={{ marginTop: 0 }}>Talk to us</h2>
          {config.supportEmail && <p>Email <a href={`mailto:${config.supportEmail}`}>{config.supportEmail}</a> and include your payment reference. Never send your PIN.</p>}
          {config.supportUrl && <p><a href={config.supportUrl} target="_blank" rel="noopener noreferrer">More ways to contact us</a></p>}
        </section>
      )}
    </main>
  );
}

const BLANK = { audience: "payer", question: "", answer: "", published: false };

/** Staff write the answers here; nothing is public until it is published. */
export function HelpEditor({ canEdit }: { canEdit: boolean }) {
  const [rows, setRows] = useState<StaffArticle[]>([]);
  const [draft, setDraft] = useState<(typeof BLANK & { id?: string }) | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const load = () => api<StaffArticle[]>("/v1/ops/help-articles").then(setRows).catch((e) => setError(e instanceof Error ? e.message : String(e)));
  useEffect(() => { void load(); }, []);

  async function save(e: FormEvent) {
    e.preventDefault();
    if (!draft) return;
    setBusy(true);
    setError(null);
    try {
      const { id, ...body } = draft;
      await api(`/v1/ops/help-articles${id ? `/${id}` : ""}`, { method: id ? "PUT" : "POST", body });
      setDraft(null);
      await load();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  }

  return (
    <div>
      <div className="panel" style={{ marginBottom: "0.85rem" }}>
        <p className="small muted" style={{ marginTop: 0 }}>Answers on the public <a href="/help">help page</a>. Check each draft is right for your business before you publish it.</p>
        {canEdit && !draft && <button type="button" className="small" onClick={() => setDraft(BLANK)}>Add an answer</button>}
      </div>
      {error && <p className="notice error" role="alert">{error}</p>}
      {draft && (
        <form className="panel" style={{ marginBottom: "0.85rem" }} onSubmit={(e) => void save(e)}>
          <label>For
            <select value={draft.audience} onChange={(e) => setDraft({ ...draft, audience: e.target.value })}>
              {Object.entries(AUDIENCES).map(([k, v]) => <option key={k} value={k}>{v}</option>)}
            </select>
          </label>
          <label>Question<input required minLength={5} maxLength={200} value={draft.question} onChange={(e) => setDraft({ ...draft, question: e.target.value })} /></label>
          <label>Answer<textarea required minLength={5} maxLength={4000} rows={6} value={draft.answer} onChange={(e) => setDraft({ ...draft, answer: e.target.value })} /></label>
          <label style={{ display: "flex", gap: "0.5rem", alignItems: "center" }}>
            <input type="checkbox" style={{ width: "auto", margin: 0 }} checked={draft.published} onChange={(e) => setDraft({ ...draft, published: e.target.checked })} />
            Published: everyone can read it
          </label>
          <button disabled={busy}>Save</button>{" "}
          <button type="button" className="secondary" disabled={busy} onClick={() => setDraft(null)}>Cancel</button>
        </form>
      )}
      <div className="table-wrap">
        <table className="grid">
          <thead><tr><th>For</th><th>Question</th><th>State</th><th /></tr></thead>
          <tbody>
            {rows.map((a) => (
              <tr key={a.id}>
                <td className="small">{AUDIENCES[a.audience]}</td>
                <td className="small"><strong>{a.question}</strong><div className="muted">{a.answer}</div></td>
                <td><span className={`tag ${a.published ? "active" : "pending"}`}>{a.published ? "Public" : "Draft"}</span></td>
                <td className="num">{canEdit && <button type="button" className="small" onClick={() => setDraft({ id: a.id, audience: a.audience, question: a.question, answer: a.answer, published: a.published })}>Edit</button>}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </div>
  );
}
