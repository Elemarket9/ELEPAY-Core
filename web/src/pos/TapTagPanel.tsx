import { useCallback, useEffect, useState } from "react";
import { api, ApiError } from "../api";
import { canWriteTags, writeTag } from "../tapPay";

interface TapPoint {
  terminalId: string;
  active: boolean;
  signed: boolean;
  signedRequired?: boolean;
  signingKey: string | null;
  url: string | null;
  createdAt: string | null;
  lastTappedAt: string | null;
}

/** Managers set up, test, replace and switch off the NFC tag of one till. */
export function TapTagPanel({ terminalId }: { terminalId: string }) {
  const [point, setPoint] = useState<TapPoint | null>(null);
  const [lock, setLock] = useState(true);
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const path = `/v1/pos/terminals/${terminalId}/tap-point`;

  const run = useCallback(async (action: () => Promise<void>) => {
    setBusy(true);
    setError(null);
    setMessage(null);
    try {
      await action();
    } catch (e) {
      setError(e instanceof ApiError || e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }, []);

  useEffect(() => {
    let stopped = false;
    setPoint(null);
    setMessage(null);
    setError(null);
    api<TapPoint>(path)
      .then((p) => { if (!stopped) setPoint(p); })
      .catch((e) => { if (!stopped) setError(e instanceof Error ? e.message : String(e)); });
    return () => { stopped = true; };
  }, [path]);

  const issue = (signed: boolean) => {
    if (point?.active && !window.confirm("The tag on this till now will stop working, and you will need to write a new one. Continue?")) return;
    void run(async () => {
      setPoint(await api<TapPoint>(path, { body: { signed } }));
      setMessage(signed
        ? "Copy the address and key now and give them to whoever programs the tag. The key is not shown again."
        : "Address ready. Write it to an NFC tag, then stick the tag on the till.");
    });
  };
  const revoke = () => {
    if (!window.confirm("Switch off tap to pay on this till? Its tag will stop working.")) return;
    void run(async () => {
      setPoint(await api<TapPoint>(path, { method: "DELETE" }));
      setMessage("The tag is switched off.");
    });
  };

  return (
    <div className="pos-drawer">
      <strong>Tap to pay tag</strong>
      <p className="small muted" style={{ margin: "0.25rem 0 0.65rem" }}>
        Customers tap their own phone on this tag and their bill opens, ready to approve. They need no card and no app.
      </p>
      {error && <p className="notice error" role="alert">{error}</p>}
      {message && <p className="notice ok" role="status">{message}</p>}
      {point?.active && point.signedRequired && !point.signed && (
        <p className="notice">Replace this plain tag with a signed tag. Use checkout QR in the meantime.</p>
      )}
      {point?.active && point.url && (
        <>
          <label>
            Tag address
            <input className="mono" readOnly value={point.url} onFocus={(e) => e.target.select()} />
          </label>
          <p className="small muted">
            {point.lastTappedAt ? `Last tapped ${new Date(point.lastTappedAt).toLocaleString()}` : "Not tapped yet. Tap it once with your phone to test it."}
          </p>
          {point.signed ? (
            <>
              {point.signingKey && (
                <label>
                  Signing key (shown only once)
                  <input className="mono" readOnly value={point.signingKey} onFocus={(e) => e.target.select()} />
                </label>
              )}
              <p className="small muted">
                Signed tag: needs an NTAG 424 DNA tag, programmed by your tag supplier or with a desktop NFC writer. The tag
                replaces the zeros in the address on every tap, so copied addresses do not work.
                {!point.signingKey && " Lost the key? Replace the tag to get a new one."}
              </p>
            </>
          ) : canWriteTags() ? (
            <>
              <label className="flex-row" style={{ gap: "0.5rem" }}>
                <input type="checkbox" checked={lock} onChange={(e) => setLock(e.target.checked)} style={{ width: "auto" }} />
                Lock the tag so nobody can change it (permanent)
              </label>
              <button type="button" disabled={busy} onClick={() => void run(async () => {
                setMessage("Hold the blank tag against the back of this phone…");
                const { locked } = await writeTag(point.url!, lock);
                setMessage(locked ? "Tag written and locked. Stick it on the till."
                  : lock ? "Tag written, but this phone could not lock it. Lock it with an NFC app before you use it."
                    : "Tag written but not locked. Anyone with a phone could change it.");
              })}>
                {busy ? "Hold the tag to this phone…" : "Write to NFC tag"}
              </button>
            </>
          ) : (
            <p className="small muted">
              To write the tag, open this page in Chrome on an Android phone, or copy the address into any NFC writer
              app as a web link and lock the tag.
            </p>
          )}
        </>
      )}
      {point && (
        <div className="flex-row" style={{ marginTop: "0.65rem" }}>
          <button type="button" className={point.active ? "secondary small" : ""} disabled={busy} onClick={() => issue(Boolean(point.signedRequired || !point.active || point.signed))}>
            {point.active ? "Replace tag" : "Set up tap to pay"}
          </button>
          {!point.signedRequired && (
            <button type="button" className="secondary small" disabled={busy} onClick={() => issue(!point.signed)}>
              {point.signed ? "Use a plain tag" : "Use a signed tag"}
            </button>
          )}
          {point.active && <button type="button" className="secondary small" disabled={busy} onClick={revoke}>Switch off</button>}
        </div>
      )}
    </div>
  );
}
