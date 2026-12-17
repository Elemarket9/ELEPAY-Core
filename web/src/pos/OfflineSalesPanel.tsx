import { useCallback, useEffect, useRef, useState, type FormEvent } from "react";
import { api } from "../api";
import { formatMoney, parseMoney } from "../money";
import type { PosCartLine } from "./posHelpers";
import { deviceSales, newOfflineSale, persistOfflineSale, sendOfflineSales, type OfflineSale } from "./offlineSales";

const RETRY_MS = 30_000;

/** Lets a till finish a cash sale without a connection, and sends saved sales once it is back. */
export function OfflineSalesPanel({ merchantId, sale, onSaved, onConnected }: {
  merchantId: string;
  /** The sale that could not reach the server, or null when there is nothing to save. */
  sale: { branchId: string | null; terminalId: string; cashierId: string; lines: PosCartLine[]; taxPesewas: number; totalPesewas: number; forKitchen: boolean } | null;
  onSaved: () => void;
  onConnected: () => void;
}) {
  const [waiting, setWaiting] = useState<OfflineSale[]>([]);
  const [cash, setCash] = useState("");
  const [notice, setNotice] = useState("");
  const [error, setError] = useState("");
  const [queueError, setQueueError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const working = useRef(false);

  const send = useCallback(async (again = false) => {
    if (working.current) return;
    working.current = true;
    try {
      if (!(await deviceSales.list(merchantId)).length) { setWaiting([]); setQueueError(null); return; }
      const result = await sendOfflineSales(deviceSales, merchantId,
        (payload) => api<{ status: string; message: string }>("/v1/pos/sync", { body: payload }), again);
      setWaiting(result.waiting);
      setQueueError(null);
      if (result.sent) {
        setNotice(`${result.sent} offline ${result.sent === 1 ? "sale" : "sales"} recorded.`
          + (result.notes.length ? ` ${result.notes.join(" ")}` : ""));
        onConnected();
      }
    } catch (err) {
      // A failed read is not evidence that the device has no previously saved sales.
      setQueueError(err instanceof Error ? err.message : String(err));
    } finally { working.current = false; }
  }, [merchantId, onConnected]);

  useEffect(() => {
    void send();
    const online = () => void send();
    const timer = window.setInterval(online, RETRY_MS);
    window.addEventListener("online", online);
    return () => { window.clearInterval(timer); window.removeEventListener("online", online); };
  }, [send]);

  async function save(e: FormEvent) {
    e.preventDefault();
    if (!sale || busy) return;
    const received = parseMoney(cash);
    if (received === null) { setError("Enter the cash received, e.g. 50.00"); return; }
    setBusy(true);
    setError("");
    try {
      const saved = newOfflineSale({ merchantId, ...sale, cashPesewas: received });
      const result = await persistOfflineSale(deviceSales, saved);
      setWaiting((previous) => result.waiting ?? [...previous.filter((s) => s.id !== saved.id), saved]);
      setQueueError(result.queueReadError);
      // Persistence permission is advisory: it cannot undo a completed sale write.
      try { void navigator.storage?.persist?.().catch(() => false); } catch { /* optional browser capability */ }
      setCash("");
      setNotice(`Sale saved on this device. Change: ${formatMoney(saved.changePesewas)}.`
        + (sale.forKitchen ? " The kitchen has not been told; tell them yourself." : ""));
      onSaved();
    } catch (err) {
      setError(`Sale not saved: ${err instanceof Error ? err.message : String(err)}`);
    } finally { setBusy(false); }
  }

  const refused = waiting.filter((s) => s.problem);
  const unsent = waiting.length - refused.length;
  if (!sale && !waiting.length && !notice && !queueError) return null;
  return (
    <div className="panel" style={{ marginBottom: "0.65rem" }}>
      {sale && (
        <form onSubmit={(e) => void save(e)}>
          <h4 style={{ marginTop: 0 }}>No connection: cash sale only</h4>
          <p className="small muted">
            Take {formatMoney(sale.totalPesewas)} in cash and save the sale on this device. It is recorded when the
            connection is back. Keep this page open, and do not clear this browser's data before then.
          </p>
          <label>Cash received<input inputMode="decimal" value={cash} disabled={busy} onChange={(e) => setCash(e.target.value)} /></label>
          <button disabled={busy || !cash}>Save cash sale</button>
        </form>
      )}
      {error && <p className="notice error" role="alert">{error}</p>}
      {notice && <p className="notice ok" role="status">{notice}</p>}
      {queueError && <p className="notice error" role="alert">Offline sale queue unavailable. {queueError} Keep this device's saved data. <button type="button" className="secondary small" onClick={() => void send()}>Retry</button></p>}
      {unsent > 0 && (
        <p className="small">{unsent} {unsent === 1 ? "sale is" : "sales are"} waiting to be sent.{" "}
          <button type="button" className="secondary small" onClick={() => void send()}>Send now</button></p>
      )}
      {refused.length > 0 && (
        <div className="notice error" role="alert">
          <strong>Not recorded. A manager must look at these:</strong>
          <ul>{refused.map((s) => <li key={s.id}>{new Date(s.savedAt).toLocaleString()} · {formatMoney(s.payload.totalPesewas)} · {s.problem}</li>)}</ul>
          <button type="button" className="secondary small" onClick={() => void send(true)}>Try again</button>
        </div>
      )}
    </div>
  );
}
