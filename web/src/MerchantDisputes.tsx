import { formatMoney } from "./money";
import { useApiQuery } from "./useApiQuery";

interface MerchantDispute {
  id: string;
  checkout: string;
  line: number;
  amount: number;
  reason: string;
  status: string;
  refund: string | null;
}

function outcome(status: string) {
  switch (status) {
    case "open": return { label: "Open", tone: "pending" };
    case "merchant_won": return { label: "Resolved for merchant", tone: "active" };
    case "customer_won": return { label: "Resolved for customer", tone: "info" };
    default: return { label: status ? status.replaceAll("_", " ") : "Unknown", tone: "info" };
  }
}

export function MerchantDisputes({ merchantId }: { merchantId: string }) {
  const { data, error, loading, reload } = useApiQuery<MerchantDispute[]>(`/v1/merchants/${merchantId}/disputes`);

  return (
    <div>
      <div className="flex-between">
        <h3>Disputes</h3>
        <button type="button" className="secondary small" disabled={loading} onClick={reload}>Refresh disputes</button>
      </div>
      {loading ? <p className="muted" role="status">Loading disputes…</p>
        : error || !Array.isArray(data) ? <p className="notice error" role="alert">Disputes unavailable. Use Refresh disputes to try again.</p>
        : data.length === 0 ? <p className="muted">No disputes found.</p>
        : <div className="table-wrap">
          <table className="grid">
            <thead><tr><th>Checkout</th><th>Allocation line</th><th className="num">Disputed amount</th><th>Reason</th><th>Outcome</th><th>Refund reference</th></tr></thead>
            <tbody>{data.map((row) => {
              const stage = outcome(row.status);
              return <tr key={row.id}>
                <td className="mono small">{row.checkout}</td>
                <td>{row.line}</td>
                <td className="num mono">{Number.isSafeInteger(row.amount) ? formatMoney(row.amount) : "—"}</td>
                <td>{row.reason}</td>
                <td><span className={`tag ${stage.tone}`}>{stage.label}</span></td>
                <td className="mono small">{row.refund || "—"}</td>
              </tr>;
            })}</tbody>
          </table>
          {data.some((row) => row.refund) && <p className="small muted">A refund reference does not mean the money has returned. Check Refunds for its status.</p>}
        </div>}
    </div>
  );
}
