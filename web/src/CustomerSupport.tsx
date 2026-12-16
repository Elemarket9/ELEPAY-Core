import { useState, type FormEvent } from "react";
import { api } from "./api";
import { COMPLAINT_TYPES } from "./Complaints";
import { PaymentStops } from "./PaymentStops";

interface FoundCustomer { id: string; name: string; phone: string; status: string; kycTier: number }

type Task = "phone" | "pin" | "complaint" | "status";

/** The support desk: find the customer on the line, then ask for a change or log their complaint. */
export function CustomerSupport({ canSupport, canFreeze, describeOutcome }: {
  canSupport: boolean;
  canFreeze: boolean;
  describeOutcome: (res: unknown, done: string) => string;
}) {
  const [query, setQuery] = useState("");
  const [customer, setCustomer] = useState<FoundCustomer | null>(null);
  const [task, setTask] = useState<Task | null>(null);
  const [phone, setPhone] = useState("");
  const [type, setType] = useState("SERVICE_ERROR");
  const [text, setText] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [msg, setMsg] = useState<string | null>(null);

  async function run(action: () => Promise<string | null>) {
    setBusy(true);
    setError(null);
    setMsg(null);
    try {
      setMsg(await action());
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  function find(e: FormEvent) {
    e.preventDefault();
    setCustomer(null);
    setTask(null);
    void run(async () => {
      const rows = await api<FoundCustomer[]>(`/v1/ops/customers/find?q=${encodeURIComponent(query.trim())}`);
      setCustomer(rows[0] ?? null);
      return rows.length ? null : "No customer has that number or wallet ID.";
    });
  }

  function open(next: Task) {
    setTask(next);
    setText("");
    setPhone("");
    setMsg(null);
    setError(null);
  }

  function submit(e: FormEvent) {
    e.preventDefault();
    if (!customer) return;
    const base = `/v1/ops/customers/${customer.id}`;
    const reason = text.trim();
    void run(async () => {
      let done: string;
      if (task === "phone") {
        done = describeOutcome(await api(`${base}/phone`, { method: "PUT", body: { phone: phone.trim(), reason } }), "Phone number changed.");
      } else if (task === "pin") {
        done = describeOutcome(await api(`${base}/ussd-pin/reset`, { method: "POST" }), "PIN reset.");
      } else if (task === "complaint") {
        await api("/v1/complaints", { body: { type, description: reason, customerId: customer.id } });
        done = "Complaint logged.";
      } else {
        const status = customer.status === "active" ? "frozen" : "active";
        await api(`${base}/status`, { method: "PUT", body: { status, reason } });
        setCustomer({ ...customer, status });
        done = status === "frozen" ? "Wallet frozen." : "Wallet active again.";
      }
      setTask(null);
      return done;
    });
  }

  return (
    <div>
      <form className="panel" onSubmit={find} style={{ marginBottom: "0.85rem" }}>
        <h3 style={{ marginTop: 0 }}>Find a customer</h3>
        <label>Full phone number or wallet ID
          <input required value={query} onChange={(e) => setQuery(e.target.value)} placeholder="024 123 4567" />
        </label>
        <button disabled={busy}>Find</button>
        <p className="small muted">Every search is recorded with your name. Confirm who you are speaking to before changing anything.</p>
      </form>

      {error && <p className="notice error" role="alert">{error}</p>}
      {msg && <p className="notice ok">{msg}</p>}

      {customer && (
        <section className="panel">
          <h3 style={{ marginTop: 0 }}>{customer.name}</h3>
          <p className="small">
            <span className="mono">{customer.phone}</span> · KYC Tier {customer.kycTier} ·{" "}
            <span className={`tag ${customer.status === "active" ? "active" : "failed"}`}>{customer.status}</span>
            <br /><span className="mono muted">{customer.id}</span>
          </p>
          <div className="row" style={{ gap: "0.5rem", flexWrap: "wrap" }}>
            {canSupport && <button type="button" className="small secondary" onClick={() => open("phone")}>Change phone number</button>}
            {canSupport && <button type="button" className="small secondary" onClick={() => open("pin")}>Reset USSD PIN</button>}
            {canSupport && <button type="button" className="small secondary" onClick={() => open("complaint")}>Log a complaint</button>}
            {canFreeze && customer.status !== "closed" && (
              <button type="button" className="small secondary" onClick={() => open("status")}>{customer.status === "active" ? "Freeze wallet" : "Unfreeze wallet"}</button>
            )}
          </div>
          {task && (
            <form onSubmit={submit} style={{ marginTop: "0.85rem" }}>
              {task === "phone" && (
                <label>New phone number
                  <input required value={phone} onChange={(e) => setPhone(e.target.value)} />
                </label>
              )}
              {task === "complaint" && (
                <label>Kind of complaint
                  <select value={type} onChange={(e) => setType(e.target.value)}>
                    {Object.entries(COMPLAINT_TYPES).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
                  </select>
                </label>
              )}
              {task !== "pin" && (
                <label>{task === "complaint" ? "What happened" : "Reason"}
                  <input required maxLength={task === "complaint" ? 2000 : 500} value={text} onChange={(e) => setText(e.target.value)} />
                </label>
              )}
              {(task === "phone" || task === "pin") && <p className="small muted">A support supervisor or administrator must approve this before it happens.</p>}
              <button disabled={busy}>{task === "phone" ? "Ask for phone change" : task === "pin" ? "Ask for PIN reset" : task === "complaint" ? "Log complaint" : "Confirm"}</button>{" "}
              <button type="button" className="secondary" disabled={busy} onClick={() => setTask(null)}>Cancel</button>
            </form>
          )}
          <PaymentStops query={`customerId=${customer.id}&phone=${encodeURIComponent(customer.phone)}`} />
        </section>
      )}
    </div>
  );
}
