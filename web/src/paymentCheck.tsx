import { useEffect, useState, type FormEvent } from "react";
import { setCodePrompt, type CodePrompt } from "./api";

/** Asks for the code sent to the payer's phone. Any payment in the app can need it, so it lives at the top of the page. */
export function PaymentCheckDialog() {
  const [ask, setAsk] = useState<(Parameters<CodePrompt>[0] & { resolve: (code: string | null) => void }) | null>(null);
  const [code, setCode] = useState("");

  useEffect(() => {
    setCodePrompt((request) => new Promise((resolve) => { setCode(""); setAsk({ ...request, resolve }); }));
    return () => setCodePrompt(null);
  }, []);

  if (!ask) return null;
  const finish = (value: string | null) => { ask.resolve(value); setAsk(null); };
  return (
    <div role="dialog" aria-modal="true" aria-labelledby="payment-check-title" className="modal-backdrop">
      <form className="modal-content panel" onSubmit={(e: FormEvent) => { e.preventDefault(); finish(code.trim()); }}>
        <h3 id="payment-check-title" style={{ marginTop: 0 }}>Confirm it is you</h3>
        <p className="small">We sent a code to {ask.phone}. Check that the amount in the message is the one you are paying.</p>
        {ask.error && <p className="notice error" role="alert">{ask.error}</p>}
        <label>6-digit code
          <input autoFocus required inputMode="numeric" autoComplete="one-time-code" pattern="[0-9]{6}" maxLength={6} value={code} onChange={(e) => setCode(e.target.value)} />
        </label>
        <p className="small muted">Never give this code to anyone, including people who say they work for us.</p>
        <button>Confirm payment</button>{" "}
        <button type="button" className="secondary" onClick={() => finish(null)}>Cancel</button>
      </form>
    </div>
  );
}
