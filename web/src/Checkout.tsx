import { useCallback, useEffect, useRef, useState } from "react";
import QRCode from "qrcode";
import { api, ApiError, newKey } from "./api";
import { getToken, oidcEnabled, signIn } from "./auth";
import { config } from "./config";
import { TemporaryBankTransfer, type BankInstructions } from "./BankTransferInstructions";
import { formatMoney, normalizeGhanaPhone, parseMoney } from "./money";
import { readPayer, savePayer, tapMethod } from "./tapPay";
import {
  BrandMark,
  IconAlertTriangle,
  IconCheckCircle,
  IconCreditCard,
  IconDownload,
  IconExternalLink,
  IconLock,
  IconLandmark,
  IconQrCode,
  IconSmartphone,
  IconWallet,
} from "./ui/Icons";

interface Line { merchant: string; kind: string; description: string | null; amount: number }
interface MethodTotal { method: string; fee: number; total: number }
interface PublicCheckout {
  reference: string; collector: string; description: string | null; status: string; currency: string; lines: Line[];
  subtotal: number; methods: MethodTotal[]; momoNetworks?: string[]; cardPhoneRequired?: boolean; storeReturnUrl?: string | null; expiresAt: string; paidAt: string | null;
}
interface PaymentStatus {
  reference: string; status: string; method: string | null; fee: number; total: number;
  attemptId?: string | null; railStatus: string | null; redirectUrl: string | null; message: string | null;
  qrPayload?: string | null;
  bankInstructions?: BankInstructions | null;
}


/** An open read can overtake a slow submission; a failed *older* attempt is not its outcome. */
export function unconfirmedCheckoutAttempt(
  pending: { reference: string; priorAttemptId: string | null } | null,
  status: Pick<PaymentStatus, "reference" | "status" | "railStatus" | "attemptId">,
): boolean {
  return pending?.reference === status.reference && status.status === "open"
    && !(status.railStatus === "failed" && !!status.attemptId && status.attemptId !== pending.priorAttemptId);
}

export function resolveInitialMethod(methods: Pick<MethodTotal, "method">[], currentMethod?: string): string {
  if (currentMethod && methods.some((m) => m.method === currentMethod)) {
    return currentMethod;
  }
  return methods[0]?.method ?? "momo";
}

// Merchant return comes only from the API. This is separate from the rail's authorization URL.
export function storeOrderReturnUrl(value: string | null | undefined): string | null {
  if (!value) return null;
  try {
    const url = new URL(value);
    return url.protocol === "https:" && !url.username && !url.password && !url.port && !url.search && !url.hash
      ? url.href : null;
  } catch { return null; }
}

export function checkoutTotalLabel(status: string | undefined): string {
  switch (status) {
    case "paid": return "Total paid";
    case "processing": return "Amount awaiting confirmation";
    case "expired":
    case "cancelled": return "Original order amount";
    default: return "Total due";
  }
}

export function checkoutMethodLabel(method: string): string {
  switch (method) {
    case "momo": return "Mobile money";
    case "card": return "Card";
    case "ghqr": return "GhQR";
    case "bank": return "Bank transfer";
    case "wallet": return "ELEPAY wallet";
    default: return method;
  }
}

export function cardPaymentBody(cardPhoneRequired: boolean, enteredPhone: string) {
  if (!cardPhoneRequired) return { method: "card" };
  const phone = normalizeGhanaPhone(enteredPhone);
  if (!phone) {
    throw new ApiError(400, "invalid_phone", "Enter the phone number associated with this checkout.");
  }
  return { method: "card", phone };
}

function methodIcon(method: string) {
  switch (method) {
    case "momo": return <IconSmartphone size={17} />;
    case "card": return <IconCreditCard size={17} />;
    case "ghqr": return <IconQrCode size={17} />;
    case "bank": return <IconLandmark size={17} />;
    case "wallet": return <IconWallet size={17} />;
    default: return <IconCreditCard size={17} />;
  }
}

export function safeRedirectUrl(url: string | null | undefined): string | null {
  if (!url) return null;
  try {
    const parsed = new URL(url);
    if (parsed.protocol === "https:" || parsed.protocol === "http:") {
      return parsed.toString();
    }
  } catch {
    return null;
  }
  return null;
}

export function isSplitReceiptAvailable(checkout: PublicCheckout): checkout is PublicCheckout & { paidAt: string } {
  return checkout.status === "paid" && typeof checkout.paidAt === "string" && Number.isFinite(Date.parse(checkout.paidAt));
}

export function formatSplitReceipt(checkout: PublicCheckout, fee: number, total: number): string {
  if (!isSplitReceiptAvailable(checkout)) {
    throw new Error("Receipt is not yet available. Refresh checkout details.");
  }
  const linesText = checkout.lines.map((l) =>
    `  • ${l.merchant}: ${l.kind} (${l.description ?? "Item"}) - ${formatMoney(l.amount, checkout.currency)}`
  ).join("\n");

  return `ELEPAY SPLIT-ORDER RECEIPT
===================================================
Receipt Reference: ${checkout.reference}
Collector: ${checkout.collector}
Date: ${new Date(checkout.paidAt).toLocaleString()}
Status: ${checkout.status.toUpperCase()}

ITEMIZED ALLOCATIONS:
${linesText}

Subtotal: ${formatMoney(checkout.subtotal, checkout.currency)}
Processing Fee: ${formatMoney(fee, checkout.currency)}
Total Paid: ${formatMoney(total, checkout.currency)}

===================================================
Thank you for your payment!
`;
}

/**
 * Universal Checkout with QR code presentation and itemized split-order receipts.
 */
export function Checkout({ reference, tapped = false }: { reference: string; tapped?: boolean }) {
  const [checkout, setCheckout] = useState<PublicCheckout | null>(null);
  const [status, setStatus] = useState<PaymentStatus | null>(null);
  const [method, setMethod] = useState("");
  // Only a tap at a till uses the number kept on this phone; payment links opened elsewhere never show it.
  const [payer] = useState(() => (tapped ? readPayer() : null));
  const [phone, setPhone] = useState(payer?.phone ?? "");
  const [cardPhone, setCardPhone] = useState("");
  const [network, setNetwork] = useState(payer?.network ?? "");
  const [remember, setRemember] = useState(payer !== null);
  const [showQr, setShowQr] = useState(false);
  const [qrCodeUrl, setQrCodeUrl] = useState<string | null>(null);
  const [railQrPayload, setRailQrPayload] = useState<string | null>(null);
  const [railQrImage, setRailQrImage] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [interrupted, setInterrupted] = useState(false);
  const refreshGeneration = useRef(0);
  const unconfirmed = useRef<{ reference: string; priorAttemptId: string | null } | null>(null);
  const keyName = `elepay.pay.${reference}`;

  const clearIdempotencyKey = useCallback(() => {
    try { localStorage.removeItem(keyName); } catch { /* ignore */ }
  }, [keyName]);

  const refresh = useCallback(async (preserveError = false, allowManualRetry = false) => {
    const generation = ++refreshGeneration.current;
    try {
      const [c, s, signedIn] = await Promise.all([
        api<PublicCheckout>(`/v1/public/checkouts/${reference}`, { anonymous: true }),
        api<PaymentStatus>(`/v1/public/checkouts/${reference}/status`, { anonymous: true }),
        tapped ? getToken().then((t) => t !== null && t !== undefined && t !== "").catch(() => false) : false,
      ]);
      if (generation !== refreshGeneration.current) return;
      setCheckout(c);
      const networks = c.momoNetworks ?? [];
      setNetwork(prev => networks.includes(prev) ? prev : "");
      setMethod((prev) => resolveInitialMethod(c.methods, prev || (tapped ? tapMethod(c.methods, signedIn) : undefined)));
      setStatus(s);
      if (s.qrPayload) setRailQrPayload(s.qrPayload);
      const stillUnconfirmed = unconfirmedCheckoutAttempt(unconfirmed.current, s);
      if (s.status === "paid" || (s.railStatus === "failed" && !stillUnconfirmed)) {
        clearIdempotencyKey();
      }
      if (!preserveError && (!stillUnconfirmed || allowManualRetry)) {
        // Manual check can show the form again, but an ambiguous read never clears its stored retry key.
        // Keep the prior-attempt guard until the API actually resolves the submission or the next POST starts.
        if (!stillUnconfirmed) unconfirmed.current = null;
        setError(null);
        setInterrupted(false);
      }
    } catch (e) {
      if (generation !== refreshGeneration.current) return;
      if (!preserveError) {
        setError(e instanceof ApiError ? e.message : "No connection. Your payment reference is " + reference + ".");
      }
    }
  }, [reference, clearIdempotencyKey, tapped]);

  useEffect(() => {
    void refresh();
    const resume = () => { if (document.visibilityState === "visible") void refresh(); };
    document.addEventListener("visibilitychange", resume);
    window.addEventListener("online", resume);
    return () => {
      ++refreshGeneration.current;
      document.removeEventListener("visibilitychange", resume);
      window.removeEventListener("online", resume);
    };
  }, [refresh]);

  useEffect(() => {
    if (status?.status !== "processing" && !interrupted) return;
    let stopped = false;
    let timer: ReturnType<typeof setTimeout>;
    const schedule = () => {
      timer = setTimeout(async () => {
        if (navigator.onLine && document.visibilityState === "visible") await refresh();
        if (!stopped) schedule();
      }, config.checkoutPollIntervalMs);
    };
    schedule();
    return () => { stopped = true; clearTimeout(timer); };
  }, [status?.status, interrupted, refresh]);

  // Browser URL QR for opening checkout on another device
  useEffect(() => {
    if (showQr) {
      const payLink = window.location.href;
      QRCode.toDataURL(payLink, { margin: 1, width: 220 })
        .then(setQrCodeUrl)
        .catch(() => setQrCodeUrl(null));
    }
  }, [showQr]);

  // Dynamic rail GhQR payload image during processing
  const activeQrPayload = status?.qrPayload ?? railQrPayload;
  useEffect(() => {
    if (status?.status === "processing" && activeQrPayload) {
      QRCode.toDataURL(activeQrPayload, { margin: 1, width: 220 })
        .then(setRailQrImage)
        .catch(() => setRailQrImage(null));
    } else {
      setRailQrImage(null);
    }
  }, [status?.status, activeQrPayload]);

  const selected = checkout?.methods.find((m) => m.method === method);
  const isSettledOrProcessing = status?.status === "paid" || status?.status === "processing";
  const displayMethod = isSettledOrProcessing && status?.method ? status.method : method;
  const closedUnpaid = status?.status === "expired" || status?.status === "cancelled";
  const displayFee = isSettledOrProcessing ? status.fee : (closedUnpaid ? 0 : (selected?.fee ?? 0));
  const displayTotal = isSettledOrProcessing
    ? status.total : (closedUnpaid ? (checkout?.subtotal ?? 0) : (selected?.total ?? checkout?.subtotal ?? 0));

  const storeReturn = storeOrderReturnUrl(checkout?.storeReturnUrl);
  const paid = status?.status === "paid";
  useEffect(() => {
    if (!paid || !storeReturn || tapped) return;
    let timer: ReturnType<typeof setTimeout> | undefined;
    const canReturn = () => navigator.onLine && document.visibilityState === "visible";
    const scheduleReturn = () => {
      clearTimeout(timer);
      if (canReturn()) {
        timer = setTimeout(() => {
          if (canReturn()) window.location.replace(storeReturn);
        }, 6000);
      }
    };
    scheduleReturn();
    document.addEventListener("visibilitychange", scheduleReturn);
    window.addEventListener("online", scheduleReturn);
    window.addEventListener("offline", scheduleReturn);
    return () => {
      clearTimeout(timer);
      document.removeEventListener("visibilitychange", scheduleReturn);
      window.removeEventListener("online", scheduleReturn);
      window.removeEventListener("offline", scheduleReturn);
    };
  }, [paid, storeReturn, tapped]);

  async function pay() {
    let submitted = false;
    setBusy(true);
    setError(null);
    setInterrupted(false);
    try {
      if (method === "momo" && !network) throw new Error("No mobile money network is available.");
      let key: string;
      try {
        key = localStorage.getItem(keyName) ?? newKey();
        localStorage.setItem(keyName, key);
      } catch {
        key = newKey();
      }
      if (method === "wallet") {
        if (!(await getToken())) {
          if (oidcEnabled) {
            await signIn();
            return;
          }
          throw new ApiError(401, "sign_in_required", "Please sign in at /app before paying with your ELEPAY Wallet.");
        }
        unconfirmed.current = { reference, priorAttemptId: status?.attemptId ?? null };
        submitted = true;
        await api(`/v1/checkouts/${reference}/pay/wallet`, { method: "POST", idempotencyKey: key });
      } else {
        const msisdn = normalizeGhanaPhone(phone);
        if (method === "momo" && !msisdn) throw new ApiError(400, "invalid_phone", "Enter your mobile money number, e.g. 024 123 4567");
        if (tapped && method === "momo") savePayer(remember ? { phone, network } : null);
        unconfirmed.current = { reference, priorAttemptId: status?.attemptId ?? null };
        submitted = true;
        const result = await api<PaymentStatus>(`/v1/public/checkouts/${reference}/pay`, {
          method: "POST", anonymous: true, idempotencyKey: key,
          body: method === "momo" ? { method, phone: msisdn, network }
            : method === "card" ? cardPaymentBody(checkout?.cardPhoneRequired === true, cardPhone) : { method },
        });
        if (result.qrPayload) setRailQrPayload(result.qrPayload);
        if (method === "bank" && result.reference === reference) {
          // Keep fresh instructions in memory if connectivity drops before the refresh. Reopening
          // reads the same attempt from the status API instead of issuing another account.
          ++refreshGeneration.current;
          setStatus(previous => previous?.reference === reference && previous.status === "paid" ? previous : result);
        }
        const safeUrl = method === "bank" ? null : safeRedirectUrl(result.redirectUrl);
        if (safeUrl) window.location.assign(safeUrl);
      }
      await refresh();
    } catch (e) {
      if (e instanceof ApiError && e.status === 409 && e.code === "idempotency_conflict") {
        clearIdempotencyKey();
      }
      if (submitted && (!(e instanceof ApiError) || e.status === 408 || e.status >= 500)) {
        setInterrupted(true);
        setError("We couldn’t confirm the payment yet. Check its status before trying again.");
      } else {
        if (submitted) unconfirmed.current = null;
        setError(e instanceof Error ? e.message : String(e));
      }
      if (!(e instanceof ApiError && e.code === "invalid_phone")) {
        await refresh(true);
      }
    } finally {
      setBusy(false);
    }
  }

  function downloadSplitReceipt() {
    if (!checkout || status?.status !== "paid" || !isSplitReceiptAvailable(checkout)) return;
    const content = formatSplitReceipt(checkout, displayFee, displayTotal);
    const blob = new Blob([content], { type: "text/plain;charset=utf-8;" });
    const url = URL.createObjectURL(blob);
    const link = document.createElement("a");
    link.href = url;
    link.setAttribute("download", `receipt_${checkout.reference}.txt`);
    document.body.appendChild(link);
    link.click();
    document.body.removeChild(link);
    URL.revokeObjectURL(url);
  }

  if (!checkout) {
    return (
      <div className="checkout-shell">
        <div className="checkout-container">
          <div className="checkout-topbar">
            <span className="flex-row" style={{ gap: "0.5rem" }}>
              <BrandMark size={24} />
              <strong>ELEPAY</strong>
            </span>
            <span className="checkout-secure-pill"><IconLock size={13} /> Secured</span>
          </div>
          <div className="checkout-card">
            <div className="checkout-body" style={{ textAlign: "center", padding: "2.25rem 1.5rem" }}>
              {error ? (
                <p className="notice error" role="alert">{error}</p>
              ) : (
                <div className="flex-row" style={{ justifyContent: "center" }}>
                  <span className="spinner" />
                  <span className="muted">Loading checkout…</span>
                </div>
              )}
              <p className="small muted mono" style={{ marginTop: "0.75rem" }}>Ref {reference}</p>
            </div>
          </div>
        </div>
      </div>
    );
  }

  const safeStatusRedirect = status?.method === "bank" ? null : safeRedirectUrl(status?.redirectUrl);

  return (
    <div className="checkout-shell">
      <div className="checkout-container">
        <div className="checkout-topbar">
          <span className="flex-row" style={{ gap: "0.5rem" }}>
            <BrandMark size={24} />
            <strong style={{ letterSpacing: "0.03em" }}>ELEPAY</strong>
          </span>
          <span className="checkout-secure-pill">
            <IconLock size={13} />
            Secured Checkout
          </span>
        </div>

        <main className="checkout-card" style={{ padding: 0, maxWidth: "none" }}>
          <div className="checkout-merchant-head">
            <div className="flex-between" style={{ alignItems: "flex-start" }}>
              <div>
                <h1>Pay {checkout.collector}</h1>
                {checkout.description && <p className="small muted" style={{ margin: 0 }}>{checkout.description}</p>}
              </div>
              <div style={{ textAlign: "right" }}>
                <div className="small muted">{checkoutTotalLabel(status?.status)}</div>
                <div className="big mono" style={{ fontSize: "1.4rem", color: "var(--green-deep)" }}>
                  {formatMoney(displayTotal, checkout.currency)}
                </div>
              </div>
            </div>
          </div>

          <div className="checkout-body">
            {/* Itemized Split-Order Breakdown */}
            <div className="checkout-summary-box">
              <table className="lines">
                <tbody>
                  {checkout.lines.map((l, i) => (
                    <tr key={i}>
                      <td>
                        <strong style={{ fontSize: "0.875rem" }}>{l.merchant}</strong>
                        <div className="muted small">{l.kind === "delivery" ? "Delivery / Freight" : (l.description || "Order item")}</div>
                      </td>
                      <td className="num mono">{formatMoney(l.amount, checkout.currency)}</td>
                    </tr>
                  ))}
                  {!closedUnpaid && (
                    <tr>
                      <td className="small muted">Processing fee ({checkoutMethodLabel(displayMethod)})</td>
                      <td className="num small mono muted">{formatMoney(displayFee, checkout.currency)}</td>
                    </tr>
                  )}
                  <tr className="total">
                    <td>{checkoutTotalLabel(status?.status)}</td>
                    <td className="num mono">{formatMoney(displayTotal, checkout.currency)}</td>
                  </tr>
                </tbody>
              </table>
            </div>

            {storeReturn && (paid || status?.status === "processing" || status?.railStatus === "failed"
                || (status && status.status !== "open") || interrupted) && (
              <div className="notice info" role="status">
                {paid && !tapped && <span>You’ll return to your order when you’re online. </span>}
                {!paid && (status?.status === "processing" || interrupted) && <span>You can check for updates on your order. </span>}
                <a href={storeReturn} referrerPolicy="no-referrer">Back to your order <IconExternalLink size={14} /></a>
              </div>
            )}
            {status?.status === "paid" ? (
              <div className="checkout-status-card paid">
                <div className="checkout-status-icon" style={{ color: "var(--ok)" }}>
                  <IconCheckCircle size={24} />
                </div>
                <h2 style={{ margin: "0 0 0.25rem", fontSize: "1.15rem", color: "inherit" }}>Payment received</h2>
                <p className="small" style={{ marginBottom: "1rem" }}>
                  Receipt <span className="mono">{checkout.reference}</span>
                </p>
                {isSplitReceiptAvailable(checkout) ? (
                  <button className="small" onClick={downloadSplitReceipt}>
                    <IconDownload size={15} />
                    Download Itemized Receipt
                  </button>
                ) : (
                  <button className="small secondary" onClick={() => void refresh()}>
                    Refresh receipt details
                  </button>
                )}
              </div>
            ) : status?.status === "processing" || interrupted ? (
              <div className="checkout-status-card processing">
                <div className="checkout-status-icon">
                  <span className="spinner" />
                </div>
                <h2 style={{ margin: "0 0 0.3rem", fontSize: "1.1rem", color: "inherit" }}>Waiting for confirmation…</h2>
                {status?.message && !(interrupted && status.status === "open")
                  && <p className="small" style={{ marginBottom: "0.65rem" }}>{status.message}</p>}
                {displayMethod === "momo" && status?.status === "processing" && (
                  <div className="notice warn" style={{ textAlign: "left", margin: "0.75rem 0" }}>
                    <strong>Approve on your phone:</strong>
                    <span className="small">
                      1. Enter your mobile money PIN on the prompt sent to your phone.
                      <br />
                      2. No prompt? Open your mobile money menu or app and look for pending approvals.
                    </span>
                  </div>
                )}
                {status?.reference === reference && status.status === "processing" && status.method === "bank" && (
                  <TemporaryBankTransfer instructions={status.bankInstructions} total={status.total}
                    currency={checkout.currency} reference={checkout.reference} />
                )}
                {railQrImage && status?.method !== "bank" && (
                  <div className="qr-frame" style={{ margin: "0.75rem auto" }}>
                    <img src={railQrImage} alt="GhQR payment code" width={210} height={210} />
                    <p className="small muted" style={{ margin: "0.35rem 0 0" }}>
                      Scan with any GhQR banking or mobile money app to approve.
                    </p>
                  </div>
                )}
                {safeStatusRedirect && (
                  <p style={{ marginBottom: "0.75rem" }}>
                    <a href={safeStatusRedirect} className="tag info" style={{ padding: "0.45rem 0.9rem", fontSize: "0.82rem", textTransform: "none" }}>
                      Continue to approve payment <IconExternalLink size={14} />
                    </a>
                  </p>
                )}
                <div style={{ margin: "0.75rem 0" }}>
                  <button type="button" className="secondary small" onClick={() => void refresh(false, true)}>
                    Check payment status
                  </button>
                </div>
                <p className="small muted" style={{ margin: 0 }}>
                  You can close this page and reopen the same link. Reference <span className="mono">{checkout.reference}</span>.
                </p>
              </div>
            ) : status?.status !== "open" ? (
              <div className="notice warn">
                <div className="flex-row" style={{ gap: "0.5rem" }}>
                  <IconAlertTriangle size={17} />
                  <strong>{status?.status === "expired" ? "This payment link has expired."
                    : status?.status === "cancelled" ? "This payment link was cancelled."
                    : "This checkout is no longer accepting payment."}</strong>
                </div>
                <div className="small">
                  If you already sent money, contact the merchant before paying again. Otherwise, ask for a new payment link.
                </div>
              </div>
            ) : (
              <>
                <div className="flex-between" style={{ marginBottom: "0.75rem" }}>
                  <span className="small muted" style={{ fontWeight: 700, textTransform: "uppercase", letterSpacing: "0.04em" }}>
                    Payment method
                  </span>
                  <button type="button" className="small secondary" style={{ margin: 0 }} onClick={() => setShowQr(!showQr)}>
                    {showQr ? <><IconSmartphone size={14} /> Pay on this device</> : <><IconQrCode size={14} /> Open on another device</>}
                  </button>
                </div>

                {showQr ? (
                  <div className="qr-frame">
                    <h3 style={{ marginBottom: "0.2rem" }}>Open on another device</h3>
                    {qrCodeUrl ? (
                      <img src={qrCodeUrl} alt="Checkout link QR Code" width={210} height={210} />
                    ) : (
                      <p className="small muted">Generating QR…</p>
                    )}
                    <p className="small muted" style={{ margin: 0 }}>
                      Scan with your phone&apos;s camera to open this checkout link in another browser.
                    </p>
                  </div>
                ) : (
                  <form onSubmit={(e) => { e.preventDefault(); void pay(); }}>
                    <div className="method-list" role="radiogroup" aria-label="Payment method">
                      {checkout.methods.map((m) => {
                        const isSelected = method === m.method;
                        return (
                          <label key={m.method} className={`method-card ${isSelected ? "selected" : ""}`}>
                            <div className="method-card-left">
                              <input
                                type="radio"
                                name="method"
                                checked={isSelected}
                                onChange={() => {
                                  clearIdempotencyKey();
                                  setMethod(m.method);
                                }}
                              />
                              <span className="method-card-icon">{methodIcon(m.method)}</span>
                              <div>
                                <div className="method-card-title">{checkoutMethodLabel(m.method)}</div>
                                <div className="method-card-fee">
                                  {m.fee > 0 ? `Fee ${formatMoney(m.fee, checkout.currency)}` : "No processing fee"}
                                </div>
                              </div>
                            </div>
                            <span className="method-card-total">{formatMoney(m.total, checkout.currency)}</span>
                          </label>
                        );
                      })}
                    </div>

                    {method === "momo" && (
                      <div style={{ marginBottom: "1rem" }}>
                        <label style={{ marginBottom: "0.5rem" }}>
                          Mobile money network
                          <div className="network-pills">
                            {(checkout.momoNetworks ?? []).map(v => (
                              <button
                                key={v}
                                type="button"
                                className={`network-pill ${network === v ? "active" : ""}`}
                                onClick={() => {
                                  clearIdempotencyKey();
                                  setNetwork(v);
                                }}
                              >
                                {v.toUpperCase()}
                              </button>
                            ))}
                          </div>
                        </label>
                        <label>
                          Mobile money number
                          <input
                            inputMode="tel"
                            autoComplete="tel"
                            value={phone}
                            onChange={(e) => {
                              clearIdempotencyKey();
                              setPhone(e.target.value);
                            }}
                            placeholder="024 123 4567"
                            required
                          />
                        </label>
                        {tapped && (
                          <label className="flex-row" style={{ gap: "0.5rem", marginTop: "0.6rem" }}>
                            <input type="checkbox" checked={remember} onChange={(e) => setRemember(e.target.checked)} style={{ width: "auto" }} />
                            Keep this number on this phone for next time
                          </label>
                        )}
                      </div>
                    )}

                    {method === "card" && checkout.cardPhoneRequired === true && (
                      <label style={{ marginBottom: "1rem" }}>
                        Phone number for this checkout
                        <input
                          type="tel"
                          autoComplete="tel"
                          value={cardPhone}
                          onChange={(e) => {
                            clearIdempotencyKey();
                            setCardPhone(e.target.value);
                          }}
                          required
                        />
                        <span className="small muted">Enter the number associated with this payment link.</span>
                      </label>
                    )}

                    <button disabled={busy} type="submit" className="large full-width">
                      <IconLock size={16} />
                      {method === "bank"
                        ? (busy ? "Getting bank details…" : "Get bank transfer details")
                        : (busy ? "Processing…" : `Approve ${formatMoney(selected?.total ?? 0, checkout.currency)}`)}
                    </button>
                  </form>
                )}
              </>
            )}

            {error && <p className="notice error" role="alert" style={{ marginTop: "0.9rem" }}>{error}</p>}
          </div>
        </main>

        <p className="checkout-footer">
          Need help? Quote reference <strong className="mono">{checkout.reference}</strong> to {config.brandName} support
          {config.supportEmail ? <> (<a href={`mailto:${config.supportEmail}`}>{config.supportEmail}</a>)</> : null}
          {config.supportUrl ? <> · <a href={config.supportUrl} target="_blank" rel="noopener noreferrer">Help Center</a></> : null}.
        </p>
      </div>
    </div>
  );
}

export function StartFromLink({ slug, code }: { slug?: string; code?: string }) {
  const [info, setInfo] = useState<{ title?: string; merchant: string; amount?: number | string } | null>(null);
  const [amount, setAmount] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const attempt = useRef<{ signature: string; key: string } | null>(null);
  const starting = useRef(false);

  useEffect(() => {
    if (slug) api<{ title: string; merchant: string; amount: number | string }>(`/v1/public/links/${slug}`, { anonymous: true })
      .then(setInfo).catch((e) => setError(e.message));
    else setInfo({ merchant: `Merchant code ${code}` });
  }, [slug, code]);

  async function start() {
    if (starting.current) return;
    starting.current = true;
    const pesewas = parseMoney(amount);
    setBusy(true);
    setError(null);
    try {
      if (!(info?.amount && info.amount !== "open") && !pesewas) throw new Error("Enter an amount, e.g. 10 or 12.50");
      const body = info?.amount && info.amount !== "open" ? {} : { amount: pesewas };
      const path = slug ? `/v1/public/links/${slug}/checkouts` : `/v1/public/merchant-codes/${code}/checkouts`;
      const signature = JSON.stringify([path, body]);
      if (attempt.current?.signature !== signature) attempt.current = { signature, key: newKey() };
      const r = await api<{ reference: string }>(path,
        { method: "POST", anonymous: true, body, idempotencyKey: attempt.current.key });
      window.location.assign(`/pay/${r.reference}`);
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      starting.current = false;
      setBusy(false);
    }
  }

  if (!info) {
    return (
      <div className="checkout-shell">
        <div className="checkout-container">
          <div className="checkout-card">
            <div className="checkout-body" style={{ textAlign: "center" }}>
              <p className={error ? "error" : "muted"}>{error ?? "Loading payment link…"}</p>
            </div>
          </div>
        </div>
      </div>
    );
  }
  const fixed = typeof info.amount === "number";
  return (
    <div className="checkout-shell">
      <div className="checkout-container">
        <div className="checkout-topbar">
          <span className="flex-row" style={{ gap: "0.5rem" }}>
            <BrandMark size={24} />
            <strong>{config.brandName}</strong>
          </span>
          <span className="checkout-secure-pill"><IconLock size={13} /> Payment Link</span>
        </div>
        <main className="checkout-card" style={{ padding: 0, maxWidth: "none" }}>
          <div className="checkout-merchant-head">
            <h1>{info.title ?? "Pay Merchant"}</h1>
            <p className="small muted" style={{ margin: 0 }}>{info.merchant}</p>
          </div>
          <div className="checkout-body">
            {fixed ? (
              <div className="checkout-summary-box" style={{ textAlign: "center", padding: "1.25rem" }}>
                <div className="small muted">Amount to pay</div>
                <div className="big mono" style={{ color: "var(--green-deep)", marginTop: "0.2rem" }}>
                  {formatMoney(info.amount as number)}
                </div>
              </div>
            ) : (
              <label>
                Amount ({config.defaultCurrencySymbol})
                <input
                  className="mono"
                  inputMode="decimal"
                  placeholder="0.00"
                  value={amount}
                  onChange={(e) => setAmount(e.target.value)}
                />
              </label>
            )}
            <button className="large full-width" disabled={busy} onClick={() => void start()} style={{ marginTop: "0.75rem" }}>
              {busy ? "Starting checkout…" : "Continue to Checkout"}
            </button>
            {error && <p className="notice error" style={{ marginTop: "0.75rem" }}>{error}</p>}
          </div>
        </main>
      </div>
    </div>
  );
}
