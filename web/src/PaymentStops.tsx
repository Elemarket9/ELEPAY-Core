import { useEffect, useState } from "react";
import { api } from "./api";
import { formatMoney } from "./money";

interface Stop { id: string; action: string; amount: number; stopped: boolean; reason: string | null; extraCheck: string | null; reference: string | null; at: string }

const ACTIONS: Record<string, string> = { WALLET_TRANSFER: "Wallet transfer", CHECKOUT_WALLET: "Wallet payment", PAYOUT: "Payout" };

/** Why a payment did not go through, so support can explain it. {@code query} names the customer or merchant. */
export function PaymentStops({ query }: { query: string }) {
  const [rows, setRows] = useState<Stop[] | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    let current = true;
    setRows(null);
    setError(null);
    api<Stop[]>(`/v1/ops/payment-stops?${query}`)
      .then((r) => { if (current) setRows(r); })
      .catch((e) => { if (current) setError(e instanceof Error ? e.message : String(e)); });
    return () => { current = false; };
  }, [query]);

  return (
    <div style={{ marginTop: "1rem" }}>
      <h4>Stopped payments and extra checks</h4>
      {error && <p className="notice error" role="alert">{error}</p>}
      {rows?.length === 0 && <p className="small muted">None recorded.</p>}
      {rows && rows.length > 0 && (
        <div className="table-wrap">
          <table className="grid">
            <thead><tr><th>When</th><th>Payment</th><th>What happened</th></tr></thead>
            <tbody>
              {rows.map((r) => (
                <tr key={r.id}>
                  <td className="small">{new Date(r.at).toLocaleString()}</td>
                  <td className="small">{ACTIONS[r.action] ?? "Checkout payment"} · {formatMoney(r.amount)}</td>
                  <td className="small"><span className={`tag ${r.stopped ? "failed" : "active"}`}>{r.stopped ? "Stopped" : "Checked"}</span> {r.stopped ? r.reason : r.extraCheck}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </div>
  );
}
