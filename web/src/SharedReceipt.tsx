import { useEffect, useState } from "react";
import { api, ApiError } from "./api";
import { formatMoney } from "./money";

interface Receipt {
  shop: string; receiptNumber: string; paidAt: string;
  items: { name: string; quantity: number; totalPesewas: number }[];
  subtotalPesewas: number; discountPesewas: number; taxPesewas: number; tipPesewas: number; totalPesewas: number;
}

/** A receipt the shop shared with its customer. */
export function SharedReceipt({ token }: { token: string }) {
  const [receipt, setReceipt] = useState<Receipt | null>(null);
  const [error, setError] = useState("");
  useEffect(() => {
    let live = true;
    api<Receipt>(`/v1/public/receipts/${encodeURIComponent(token)}`, { anonymous: true })
      .then((r) => { if (live) setReceipt(r); })
      .catch((e) => { if (live) setError(e instanceof ApiError ? e.message : "No connection. Reload the page to try again."); });
    return () => { live = false; };
  }, [token]);
  if (error) return <main className="narrow"><p className="notice error" role="alert">{error}</p></main>;
  if (!receipt) return <main className="narrow"><p role="status">Loading the receipt…</p></main>;
  const extra: [string, number][] = [["Discount", -receipt.discountPesewas], ["Tax", receipt.taxPesewas], ["Tip", receipt.tipPesewas]];
  return (
    <main className="narrow">
      <h1>{receipt.shop}</h1>
      <p className="small muted">Receipt {receipt.receiptNumber} · {new Date(receipt.paidAt).toLocaleString()}</p>
      <table className="grid">
        <tbody>
          {receipt.items.map((i, n) => <tr key={n}><td>{i.quantity} × {i.name}</td><td className="num">{formatMoney(i.totalPesewas)}</td></tr>)}
          {extra.some(([, amount]) => amount !== 0) && <tr><td>Subtotal</td><td className="num">{formatMoney(receipt.subtotalPesewas)}</td></tr>}
          {extra.filter(([, amount]) => amount !== 0).map(([name, amount]) => <tr key={name}><td>{name}</td><td className="num">{formatMoney(amount)}</td></tr>)}
          <tr><td><strong>Total paid</strong></td><td className="num"><strong>{formatMoney(receipt.totalPesewas)}</strong></td></tr>
        </tbody>
      </table>
      <button type="button" className="secondary" onClick={() => window.print()}>Print</button>
    </main>
  );
}
