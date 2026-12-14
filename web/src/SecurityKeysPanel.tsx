import { useEffect, useState } from "react";
import { api, ApiError } from "./api";
import { signOut } from "./auth";
import { IconKey } from "./ui/Icons";
import { createCredential, webAuthnSupported } from "./webauthn";

interface SecurityKeyView {
  id: string;
  nickname: string;
  createdAt: string;
  lastUsedAt: string | null;
  transports: string[];
}

interface SecurityKeyStatus {
  enabled: boolean;
  eligible: boolean;
  required: boolean;
  keyRequiredAtSignIn: boolean;
  keys: SecurityKeyView[];
  recoveryCodesRemaining: number;
}

interface AccountRow {
  id: string;
  fullName: string;
  email: string;
  roles: string[];
}

const ADMIN_ROLES = ["ops_admin", "finance_ops"];

function formatDate(value: string | null): string {
  if (!value) return "Never";
  return new Date(value).toLocaleString();
}

/** One-time display of recovery codes, with copy and download. */
function RecoveryCodes({ codes, onDone }: { codes: string[]; onDone: () => void }) {
  const [saved, setSaved] = useState(false);
  const text = `ELEPAY recovery codes (each works once instead of your security key)\n\n${codes.join("\n")}\n`;
  return (
    <div className="panel" role="dialog" aria-label="Recovery codes" style={{ marginTop: "1rem" }}>
      <h3 style={{ marginTop: 0 }}>Save your recovery codes</h3>
      <p className="small muted">
        If you lose your security keys, each code below lets you sign in once instead of the key. They are shown
        only now. Store them offline (printed or in a password manager), never in email or chat.
      </p>
      <ol className="mono" style={{ columns: 2, paddingLeft: "1.5rem" }}>
        {codes.map((c) => <li key={c}>{c}</li>)}
      </ol>
      <div className="flex-row" style={{ gap: "0.5rem" }}>
        <button type="button" className="small secondary" onClick={() => void navigator.clipboard?.writeText(text)}>
          Copy
        </button>
        <button
          type="button"
          className="small secondary"
          onClick={() => {
            const url = URL.createObjectURL(new Blob([text], { type: "text/plain" }));
            const a = document.createElement("a");
            a.href = url;
            a.download = "elepay-recovery-codes.txt";
            a.click();
            URL.revokeObjectURL(url);
          }}
        >
          Download .txt
        </button>
      </div>
      <label className="small" style={{ display: "flex", gap: "0.5rem", alignItems: "center", marginTop: "0.75rem" }}>
        <input type="checkbox" checked={saved} onChange={(e) => setSaved(e.target.checked)} />
        I have saved these codes somewhere safe
      </label>
      <button type="button" disabled={!saved} onClick={onDone} style={{ marginTop: "0.5rem" }}>
        Done
      </button>
    </div>
  );
}

/**
 * Security keys for the signed-in staff member (ops_admin / finance_ops): add a hardware key or passkey,
 * remove keys, and regenerate recovery codes. With adminTools, an ops_admin can also reset another admin's
 * keys after they lose them.
 */
export function SecurityKeysPanel({ adminTools = false }: { adminTools?: boolean }) {
  const [status, setStatus] = useState<SecurityKeyStatus | null>(null);
  const [unavailable, setUnavailable] = useState<string | null>(null);
  const [nickname, setNickname] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [msg, setMsg] = useState<string | null>(null);
  const [codes, setCodes] = useState<string[] | null>(null);
  const [signOutAfterCodes, setSignOutAfterCodes] = useState(false);

  const load = async () => {
    try {
      setStatus(await api<SecurityKeyStatus>("/v1/auth/security-keys"));
      setUnavailable(null);
    } catch (e) {
      if (e instanceof ApiError && e.code === "not_native_account") {
        setUnavailable("Your sign-in is managed by your company identity provider; set up security keys there.");
      } else {
        setError(e instanceof Error ? e.message : String(e));
      }
    }
  };

  useEffect(() => { void load(); }, []);

  async function addKey() {
    setBusy(true);
    setError(null);
    setMsg(null);
    try {
      const start = await api<{ ceremonyId: string; publicKeyOptionsJson: string }>(
        "/v1/auth/security-keys/registration/options", { body: {} });
      const credential = await createCredential(start.publicKeyOptionsJson);
      const done = await api<{ key: SecurityKeyView; recoveryCodes: string[] | null }>(
        "/v1/auth/security-keys/registration",
        { body: { ceremonyId: start.ceremonyId, credential, nickname: nickname.trim() || "Security key" } });
      setNickname("");
      setMsg(`Added "${done.key.nickname}".`);
      if (done.recoveryCodes && done.recoveryCodes.length > 0) {
        // First key: the server ended every existing session, so sign in again once the codes are saved.
        setCodes(done.recoveryCodes);
        setSignOutAfterCodes(true);
      } else {
        await load();
      }
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  async function removeKey(key: SecurityKeyView) {
    if (!window.confirm(`Remove "${key.nickname}"? It will no longer sign you in.`)) return;
    setBusy(true);
    setError(null);
    setMsg(null);
    try {
      await api(`/v1/auth/security-keys/${encodeURIComponent(key.id)}`, { method: "DELETE" });
      setMsg(`Removed "${key.nickname}".`);
      await load();
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  async function regenerateCodes() {
    if (!window.confirm("Create new recovery codes? Your old codes stop working.")) return;
    setBusy(true);
    setError(null);
    try {
      const res = await api<{ recoveryCodes: string[] }>("/v1/auth/security-keys/recovery-codes", { body: {} });
      setCodes(res.recoveryCodes);
      setSignOutAfterCodes(false);
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  async function codesDone() {
    setCodes(null);
    if (signOutAfterCodes) {
      await signOut();
      window.location.reload();
      return;
    }
    await load();
  }

  if (unavailable) return <p className="notice">{unavailable}</p>;

  return (
    <div>
      <div className="panel" style={{ marginBottom: "1rem" }}>
        <h3 style={{ marginTop: 0, display: "flex", alignItems: "center", gap: "0.5rem" }}>
          <IconKey size={18} /> Security keys
        </h3>
        <p className="small muted" style={{ marginTop: 0 }}>
          A security key (for example a YubiKey, or a passkey on your phone or laptop) cannot be phished: it only
          works on the real ELEPAY site. It is optional. Once you add one, signing in needs your password, both
          codes and a tap on the key.
        </p>
        {error && <p className="notice error" role="alert">{error}</p>}
        {msg && <p className="notice ok">{msg}</p>}
        {codes && <RecoveryCodes codes={codes} onDone={() => void codesDone()} />}

        {status && !status.enabled && (
          <p className="notice">Security keys are not configured on this server yet.</p>
        )}
        {status && status.enabled && !status.eligible && (
          <p className="notice">Security keys are available for ops_admin and finance_ops accounts.</p>
        )}
        {status && status.required && status.eligible && status.keys.length === 0 && (
          <p className="notice error">
            Security keys are mandatory for your role. Add one now, then sign in again to use your admin access.
          </p>
        )}

        {status && status.enabled && status.eligible && !codes && (
          <>
            {status.keys.length > 0 && (
              <table>
                <thead>
                  <tr><th>Key</th><th>Added</th><th>Last used</th><th /></tr>
                </thead>
                <tbody>
                  {status.keys.map((k) => (
                    <tr key={k.id}>
                      <td>{k.nickname}</td>
                      <td className="small">{formatDate(k.createdAt)}</td>
                      <td className="small">{formatDate(k.lastUsedAt)}</td>
                      <td className="num">
                        <button className="small secondary" disabled={busy} onClick={() => void removeKey(k)}>
                          Remove
                        </button>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
            {status.keys.length === 1 && (
              <p className="small muted">Tip: add a second key as a backup and keep it somewhere safe.</p>
            )}
            {!webAuthnSupported() && (
              <p className="notice error">This browser does not support security keys. Use a current Chrome, Edge, Safari or Firefox.</p>
            )}
            <div className="flex-row" style={{ gap: "0.5rem", marginTop: "0.75rem", alignItems: "flex-end" }}>
              <label style={{ flex: 1 }}>
                Name for the new key
                <input
                  value={nickname}
                  maxLength={60}
                  onChange={(e) => setNickname(e.target.value)}
                  placeholder={status.keys.length === 0 ? "e.g. YubiKey on my keyring" : "e.g. Backup key in the safe"}
                />
              </label>
              <button disabled={busy || !webAuthnSupported()} onClick={() => void addKey()}>
                <IconKey size={15} /> {busy ? "Touch your key…" : status.keys.length === 0 ? "Add security key" : "Add another key"}
              </button>
            </div>
            {status.keyRequiredAtSignIn && (
              <p className="small muted" style={{ marginTop: "0.75rem" }}>
                Recovery codes left: <strong>{status.recoveryCodesRemaining}</strong>{" "}
                <button className="link small" disabled={busy} onClick={() => void regenerateCodes()}>
                  Create new codes
                </button>
              </p>
            )}
          </>
        )}
      </div>
      {adminTools && <AdminKeyReset />}
    </div>
  );
}

/** ops_admin: remove every key and recovery code of another admin who lost their keys. */
function AdminKeyReset() {
  const [accounts, setAccounts] = useState<AccountRow[]>([]);
  const [error, setError] = useState<string | null>(null);
  const [msg, setMsg] = useState<string | null>(null);
  const [target, setTarget] = useState<AccountRow | null>(null);
  const [reason, setReason] = useState("");
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    api<AccountRow[]>("/v1/auth/admin/accounts")
      .then((rows) => setAccounts(rows.filter((r) => r.roles.some((role) => ADMIN_ROLES.includes(role)))))
      .catch((e) => setError(e instanceof Error ? e.message : String(e)));
  }, []);

  async function reset() {
    if (!target) return;
    setBusy(true);
    setError(null);
    setMsg(null);
    try {
      const res = await api<{ revokedKeys: number }>(
        `/v1/auth/admin/accounts/${encodeURIComponent(target.id)}/security-keys/reset`,
        { body: { reason: reason.trim() } });
      setMsg(`Reset ${target.fullName}: ${res.revokedKeys} key(s) and all recovery codes removed. They can sign in with password and codes, then add new keys.`);
      setTarget(null);
      setReason("");
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className="panel">
      <h3 style={{ marginTop: 0 }}>Reset another admin's security keys</h3>
      <p className="small muted" style={{ marginTop: 0 }}>
        Use this only after confirming the person's identity in person or by a call to a known number. You
        cannot reset your own keys.
      </p>
      {error && <p className="notice error" role="alert">{error}</p>}
      {msg && <p className="notice ok">{msg}</p>}
      <table>
        <thead><tr><th>Name</th><th>Email</th><th>Roles</th><th /></tr></thead>
        <tbody>
          {accounts.map((a) => (
            <tr key={a.id}>
              <td>{a.fullName}</td>
              <td className="small">{a.email}</td>
              <td className="small">{a.roles.join(", ")}</td>
              <td className="num">
                <button className="small secondary" disabled={busy} onClick={() => { setTarget(a); setMsg(null); }}>
                  Reset keys
                </button>
              </td>
            </tr>
          ))}
        </tbody>
      </table>
      {target && (
        <div className="flex-row" style={{ gap: "0.5rem", marginTop: "0.75rem", alignItems: "flex-end" }}>
          <label style={{ flex: 1 }}>
            Reason (for the audit log) — resetting {target.fullName}
            <input value={reason} onChange={(e) => setReason(e.target.value)} placeholder="e.g. Lost keys, verified by phone" />
          </label>
          <button className="btn-danger" disabled={busy || reason.trim().length < 5} onClick={() => void reset()}>
            Confirm reset
          </button>
          <button className="secondary" disabled={busy} onClick={() => setTarget(null)}>Cancel</button>
        </div>
      )}
    </div>
  );
}
