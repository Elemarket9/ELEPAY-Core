import { useEffect, useRef, useState } from "react";
import { api, ApiError, newKey } from "./api";
import { formatMoney } from "./money";

interface MenuItem { variantId: string; name: string; category: string | null; pricePesewas: number }
interface Menu { restaurant: string; tableNumber: string; items: MenuItem[] }
interface Choice { quantity: number; notes: string }
type Status = "PENDING" | "ACCEPTED" | "DECLINED" | "EXPIRED";
interface Asked { id: string; status: Status }

const MAX_EACH = 20;
const STATUS_TEXT: Record<Status, string> = {
  PENDING: "Waiting for a waiter to accept your order.",
  ACCEPTED: "Your waiter accepted the order and sent it to the kitchen.",
  DECLINED: "The waiter could not take this order. Please ask a member of staff.",
  EXPIRED: "Nobody answered in time. Please call a waiter, or send your order again.",
};

/** Menu items under their category, in the order the server sent them. */
export function byCategory(items: MenuItem[]): [string, MenuItem[]][] {
  const groups = new Map<string, MenuItem[]>();
  for (const item of items) {
    const name = item.category ?? "Menu";
    groups.set(name, [...(groups.get(name) ?? []), item]);
  }
  return [...groups];
}

/** Opened from the QR code on a restaurant table. */
export function GuestTable({ token }: { token: string }) {
  const base = `/v1/public/tables/${encodeURIComponent(token)}`;
  const [menu, setMenu] = useState<Menu | null>(null);
  const [chosen, setChosen] = useState<Record<string, Choice>>({});
  const [asked, setAsked] = useState<Asked | null>(null);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const attempt = useRef<{ content: string; key: string } | null>(null);

  useEffect(() => {
    let live = true;
    api<Menu>(base, { anonymous: true }).then((m) => { if (live) setMenu(m); })
      .catch((e) => { if (live) setError(e instanceof ApiError ? e.message : "No connection. Reload the page to try again."); });
    return () => { live = false; };
  }, [base]);

  useEffect(() => {
    if (asked?.status !== "PENDING") return;
    const timer = window.setInterval(() => {
      api<Asked>(`${base}/requests/${asked.id}`, { anonymous: true }).then(setAsked).catch(() => {});
    }, 5000);
    return () => window.clearInterval(timer);
  }, [asked, base]);

  const items = menu?.items ?? [];
  const order = items.filter((i) => chosen[i.variantId]?.quantity > 0);
  const total = order.reduce((sum, i) => sum + i.pricePesewas * chosen[i.variantId].quantity, 0);
  const change = (id: string, patch: Partial<Choice>) =>
    setChosen((all) => ({ ...all, [id]: { ...(all[id] ?? { quantity: 0, notes: "" }), ...patch } }));

  async function send() {
    if (busy || !order.length) return;
    setBusy(true);
    setError("");
    const body = { items: order.map((i) => ({ variantId: i.variantId, ...chosen[i.variantId] })) };
    // The same order sent again after a lost answer keeps its key, so the waiter sees it once.
    const content = JSON.stringify(body);
    if (attempt.current?.content !== content) attempt.current = { content, key: newKey() };
    try {
      setAsked(await api<Asked>(`${base}/requests`, { anonymous: true, body, idempotencyKey: attempt.current.key }));
      attempt.current = null;
      setChosen({});
    } catch (e) {
      setError(e instanceof ApiError ? e.message : "No connection. Your order was not sent; try again.");
    } finally { setBusy(false); }
  }

  return (
    <main className="narrow">
      <h1>{menu?.restaurant ?? "Menu"}</h1>
      {menu && <p>Table <strong>{menu.tableNumber}</strong>. A waiter checks your order before it goes to the kitchen. You pay the restaurant as usual.</p>}
      {error && <p className="notice error" role="alert">{error}</p>}
      {!menu && !error && <p role="status">Loading the menu…</p>}
      {asked && (
        <section className="panel" role="status">
          <p>{STATUS_TEXT[asked.status]}</p>
          {asked.status !== "PENDING" && <button type="button" onClick={() => setAsked(null)}>Order something else</button>}
        </section>
      )}
      {menu && asked?.status !== "PENDING" && (
        <>
          {items.length === 0 && <p>The menu is empty. Please ask a member of staff.</p>}
          {byCategory(items).map(([category, list]) => (
            <section key={category}>
              <h2>{category}</h2>
              {list.map((i) => {
                const q = chosen[i.variantId]?.quantity ?? 0;
                return (
                  <div key={i.variantId} className="card">
                    <div className="flex-between">
                      <span><strong>{i.name}</strong><br />{formatMoney(i.pricePesewas)}</span>
                      <span className="flex-row">
                        <button type="button" className="secondary" aria-label={`One ${i.name} less`} disabled={busy || q === 0} onClick={() => change(i.variantId, { quantity: q - 1 })}>−</button>
                        <span aria-live="polite">{q}</span>
                        <button type="button" className="secondary" aria-label={`One ${i.name} more`} disabled={busy || q >= MAX_EACH} onClick={() => change(i.variantId, { quantity: q + 1 })}>+</button>
                      </span>
                    </div>
                    {q > 0 && (
                      <label className="small">Note for the kitchen
                        <input value={chosen[i.variantId].notes} maxLength={200} disabled={busy} onChange={(e) => change(i.variantId, { notes: e.target.value })} />
                      </label>
                    )}
                  </div>
                );
              })}
            </section>
          ))}
          <p><strong>Total: {formatMoney(total)}</strong> <span className="small muted">before any tax</span></p>
          <button type="button" className="large full-width" disabled={busy || !order.length} onClick={() => void send()}>
            {busy ? "Sending…" : "Send to the waiter"}
          </button>
        </>
      )}
    </main>
  );
}
