import { useEffect, useRef, useState } from "react";
import { api, ApiError } from "./api";
import { Checkout } from "./Checkout";
import { TAP_POLL_MS, TAP_WAIT_MS, tapProof, type TapResult } from "./tapPay";
import { BrandMark, IconLock, IconSmartphone } from "./ui/Icons";

/**
 * Opened when a customer taps their phone on a till's NFC tag. Shows the till's live bill, or waits briefly
 * if the customer tapped before the cashier finished ringing it up.
 */
export function TapPay({ token }: { token: string }) {
  const [result, setResult] = useState<TapResult | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [round, setRound] = useState(0);
  const [timedOut, setTimedOut] = useState(false);
  const proof = useRef(tapProof(window.location.search));
  const pass = useRef<string | null>(null);

  useEffect(() => {
    let stopped = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    const deadline = Date.now() + TAP_WAIT_MS;
    // Keep the one-use proof in this component, not in the URL users copy or browser history.
    if (proof.current && window.location.search) {
      window.history.replaceState(null, "", window.location.pathname);
    }
    setTimedOut(false);
    setError(null);
    const look = async () => {
      let again = true;
      try {
        const r = await api<TapResult>(`/v1/public/tap/${encodeURIComponent(token)}`, {
          method: "POST",
          anonymous: true,
          ...(pass.current ? { body: { pass: pass.current } } : proof.current ? { body: proof.current } : {}),
        });
        if (stopped) return;
        pass.current = r.pass ?? null;
        setError(null);
        if (r.state === "READY" && r.reference) {
          // From here on this phone belongs to this bill: a refresh reopens it, never the next customer's.
          window.history.replaceState(null, "", `/pay/${encodeURIComponent(r.reference)}`);
        }
        setResult(r);
        again = r.state === "WAITING";
      } catch (e) {
        if (stopped) return;
        const known = e instanceof ApiError;
        setError(known ? e.message : "No connection. Trying again…");
        again = !known || e.status === 408 || e.status === 429 || e.status >= 500;
      }
      if (!again) return;
      if (Date.now() >= deadline) { setTimedOut(true); return; }
      timer = setTimeout(() => void look(), TAP_POLL_MS);
    };
    // Deferred so an effect that is set up and torn down at once never spends a single-use signed tap.
    timer = setTimeout(() => void look(), 0);
    return () => { stopped = true; if (timer) clearTimeout(timer); };
  }, [token, round]);

  if (result?.state === "READY" && result.reference) return <Checkout reference={result.reference} tapped />;

  return (
    <div className="checkout-shell">
      <div className="checkout-container">
        <div className="checkout-topbar">
          <span className="flex-row" style={{ gap: "0.5rem" }}>
            <BrandMark size={24} />
            <strong>ELEPAY</strong>
          </span>
          <span className="checkout-secure-pill"><IconLock size={13} /> Tap to pay</span>
        </div>
        <main className="checkout-card">
          <div className="checkout-body" style={{ textAlign: "center", padding: "2.25rem 1.5rem" }} aria-live="polite">
            <div className="checkout-status-icon" style={{ margin: "0 auto 0.75rem" }}><IconSmartphone size={24} /></div>
            <h1 style={{ fontSize: "1.25rem" }}>{result ? result.merchant : "Opening your bill"}</h1>
            {result?.state === "UNAVAILABLE" ? (
              <p>This till is not taking ELEPAY payments right now. Ask the cashier for another way to pay.</p>
            ) : timedOut ? (
              <>
                <p>The cashier has not sent a bill to this till yet.</p>
                <button type="button" className="large full-width" onClick={() => setRound((n) => n + 1)}>Check again</button>
              </>
            ) : error ? (
              <p className="notice error" role="alert">{error}</p>
            ) : (
              <div className="flex-row" style={{ justifyContent: "center" }}>
                <span className="spinner" />
                <span className="muted">{result ? "Waiting for the cashier to send your bill…" : "One moment…"}</span>
              </div>
            )}
          </div>
        </main>
      </div>
    </div>
  );
}
