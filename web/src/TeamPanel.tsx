import { useCallback, useEffect, useState } from "react";
import { api } from "./api";
import { signOut } from "./auth";

/** Roles an ops admin may assign. main_admin is never assigned here: it is claimed once or handed on. */
export const ASSIGNABLE_ROLES = [
  "ops_admin", "ops", "finance_ops", "risk_compliance", "onboarding_officer", "support_agent", "user",
] as const;

const ROLE_LABELS: Record<string, string> = {
  main_admin: "Main admin",
  ops_admin: "Ops admin",
  ops: "Operations",
  finance_ops: "Finance",
  risk_compliance: "Risk & compliance",
  onboarding_officer: "Onboarding",
  support_agent: "Support",
  user: "User",
};

const STATUSES = ["active", "suspended", "pending_verification"] as const;

export interface TeamAccount {
  id: string;
  fullName: string;
  email: string;
  phone: string;
  roles: string[];
  status?: string;
}

export function isMainAdminAccount(a: Pick<TeamAccount, "roles">): boolean {
  return a.roles.includes("main_admin");
}

/** Who may edit which row: ops admins edit staff, only the main admin edits the main admin's own row. */
export function canEditAccount(row: Pick<TeamAccount, "roles">, callerIsOpsAdmin: boolean, callerIsMainAdmin: boolean): boolean {
  if (!callerIsOpsAdmin) return false;
  return !isMainAdminAccount(row) || callerIsMainAdmin;
}

/** Roles to send when saving: the main admin keeps main_admin (and so ops_admin) whatever the checkboxes say. */
export function rolesToSave(row: Pick<TeamAccount, "roles">, selected: string[]): string[] {
  const out = selected.filter((r) => r !== "main_admin");
  if (isMainAdminAccount(row)) {
    if (!out.includes("ops_admin")) out.unshift("ops_admin");
    out.push("main_admin");
  }
  return out.length ? out : ["user"];
}

/** Whether the caller (the main admin) can hand main admin to this row. */
export function canHandOverTo(row: TeamAccount, callerEmail: string, callerIsMainAdmin: boolean): boolean {
  return callerIsMainAdmin
    && !isMainAdminAccount(row)
    && row.email.toLowerCase() !== callerEmail.toLowerCase()
    && (row.status ?? "active") === "active"
    && row.roles.includes("ops_admin");
}

function label(role: string): string {
  return ROLE_LABELS[role] ?? role;
}

/**
 * Staff accounts and roles. Ops admins assign roles and suspend staff. The main admin (one account) is shown
 * on top; while nobody holds it an ops admin can claim it, and afterwards only the holder can hand it on.
 */
export function TeamPanel({ callerEmail, callerIsOpsAdmin, callerIsMainAdmin, askReason }: {
  callerEmail: string;
  callerIsOpsAdmin: boolean;
  callerIsMainAdmin: boolean;
  askReason: (title: string, defaultValue?: string) => Promise<string | null>;
}) {
  const [accounts, setAccounts] = useState<TeamAccount[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [msg, setMsg] = useState<string | null>(null);
  const [editing, setEditing] = useState<string | null>(null);
  const [draftRoles, setDraftRoles] = useState<string[]>([]);
  const [draftStatus, setDraftStatus] = useState<string>("active");
  const [busy, setBusy] = useState(false);
  const [filter, setFilter] = useState("");

  const load = useCallback(async () => {
    setLoading(true);
    try {
      setAccounts(await api<TeamAccount[]>("/v1/auth/admin/accounts"));
      setError(null);
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => { void load(); }, [load]);

  const mainAdmin = accounts.find(isMainAdminAccount) ?? null;
  const query = filter.trim().toLowerCase();
  // Staff by default; a search also finds newly registered accounts that have no staff role yet.
  const staff = accounts
    .filter((a) => query
      ? `${a.fullName} ${a.email}`.toLowerCase().includes(query)
      : a.roles.some((r) => r !== "user") || a.id === editing)
    .sort((a, b) => Number(isMainAdminAccount(b)) - Number(isMainAdminAccount(a)) || a.fullName.localeCompare(b.fullName));

  async function signOutSoon(text: string) {
    setMsg(text);
    setTimeout(() => { void signOut().then(() => window.location.assign("/")); }, 2500);
  }

  async function claim() {
    const typed = await askReason("Type CLAIM to become the main admin. You will be signed out and must sign in again.");
    if (typed === null) return;
    if (typed.trim().toUpperCase() !== "CLAIM") { setError("Type CLAIM to confirm."); return; }
    setBusy(true);
    setError(null);
    try {
      await api("/v1/auth/admin/main-admin/claim", { method: "POST" });
      await signOutSoon("You are now the main admin. Signing you out so your new role takes effect…");
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  async function handOver(row: TeamAccount) {
    const typed = await askReason(`Type ${row.email} to hand the main admin role to ${row.fullName}. You keep ops admin, lose main admin, and will be signed out.`);
    if (typed === null) return;
    if (typed.trim().toLowerCase() !== row.email.toLowerCase()) { setError("The email did not match; nothing changed."); return; }
    setBusy(true);
    setError(null);
    try {
      const roles = Array.from(new Set([...row.roles.filter((r) => r !== "user"), "ops_admin", "main_admin"]));
      await api(`/v1/auth/admin/accounts/${encodeURIComponent(row.id)}/roles`, {
        method: "PATCH", body: { roles, status: "active" },
      });
      await signOutSoon(`${row.fullName} is now the main admin. Signing you out…`);
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  function startEdit(row: TeamAccount) {
    setEditing(row.id);
    setDraftRoles(row.roles.filter((r) => r !== "main_admin"));
    setDraftStatus(row.status ?? "active");
    setMsg(null);
    setError(null);
  }

  async function save(row: TeamAccount) {
    setBusy(true);
    setError(null);
    try {
      const updated = await api<TeamAccount>(`/v1/auth/admin/accounts/${encodeURIComponent(row.id)}/roles`, {
        method: "PATCH", body: { roles: rolesToSave(row, draftRoles), status: draftStatus },
      });
      setAccounts((prev) => prev.map((a) => (a.id === row.id ? { ...a, ...updated } : a)));
      setEditing(null);
      setMsg(`${row.fullName}: saved. They are signed out and get the new access on their next sign-in.`);
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <section className="panel">
      <h3 style={{ marginTop: 0 }}>Team &amp; roles</h3>

      <div className="notice" role="status" style={{ display: "flex", gap: "0.5rem", alignItems: "center", flexWrap: "wrap" }}>
        <span style={{ flex: 1 }}>
          {mainAdmin
            ? <><strong>Main admin:</strong> {mainAdmin.fullName} ({mainAdmin.email}). Only the main admin can switch payment custody on and hand this role on.</>
            : <><strong>No main admin yet.</strong> The main admin is the one account that can switch payment custody on.</>}
        </span>
        {!mainAdmin && !loading && callerIsOpsAdmin && (
          <button type="button" className="small" disabled={busy} onClick={() => void claim()}>Claim main admin</button>
        )}
      </div>

      {error && <p className="notice error" role="alert">{error}</p>}
      {msg && <p className="notice ok" role="status">{msg}</p>}

      <label className="small" style={{ display: "block", margin: "0.5rem 0" }}>
        Search staff
        <input value={filter} onChange={(e) => setFilter(e.target.value)} placeholder="Name or email (also finds new sign-ups)" />
      </label>

      {loading && accounts.length === 0 && <p className="muted">Loading team…</p>}
      <div className="table-wrap">
        <table className="grid">
          <thead><tr><th>Name</th><th>Email</th><th>Roles</th><th>Status</th><th /></tr></thead>
          <tbody>
            {staff.map((row) => {
              const editable = canEditAccount(row, callerIsOpsAdmin, callerIsMainAdmin);
              const isEditing = editing === row.id;
              return (
                <tr key={row.id}>
                  <td>{row.fullName}{row.email.toLowerCase() === callerEmail.toLowerCase() ? " (you)" : ""}</td>
                  <td className="small">{row.email}</td>
                  <td>
                    {isEditing ? (
                      <div className="flex-row" style={{ flexWrap: "wrap", gap: "0.5rem" }}>
                        {ASSIGNABLE_ROLES.map((role) => (
                          <label key={role} className="small" style={{ display: "inline-flex", gap: "0.25rem", alignItems: "center" }}>
                            <input
                              type="checkbox"
                              checked={draftRoles.includes(role) || (role === "ops_admin" && isMainAdminAccount(row))}
                              disabled={busy || (role === "ops_admin" && isMainAdminAccount(row))}
                              onChange={(e) => setDraftRoles((prev) => e.target.checked
                                ? [...prev, role]
                                : prev.filter((r) => r !== role))}
                            />
                            {label(role)}
                          </label>
                        ))}
                      </div>
                    ) : (
                      <span className="flex-row" style={{ flexWrap: "wrap", gap: "0.25rem" }}>
                        {row.roles.map((r) => (
                          <span key={r} className={`tag ${r === "main_admin" ? "pending" : ""}`}>{label(r)}</span>
                        ))}
                      </span>
                    )}
                  </td>
                  <td>
                    {isEditing ? (
                      <select value={draftStatus} disabled={busy} onChange={(e) => setDraftStatus(e.target.value)}>
                        {STATUSES.map((s) => <option key={s} value={s}>{s.replace("_", " ")}</option>)}
                      </select>
                    ) : (
                      <span className={`tag ${row.status === "active" ? "active" : ""}`}>{(row.status ?? "—").replace("_", " ")}</span>
                    )}
                  </td>
                  <td style={{ whiteSpace: "nowrap" }}>
                    {isEditing ? (
                      <>
                        <button type="button" className="small" disabled={busy} onClick={() => void save(row)}>Save</button>{" "}
                        <button type="button" className="small secondary" disabled={busy} onClick={() => setEditing(null)}>Cancel</button>
                      </>
                    ) : (
                      <>
                        {editable && (
                          <button type="button" className="small secondary" disabled={busy} onClick={() => startEdit(row)}>Edit</button>
                        )}{" "}
                        {canHandOverTo(row, callerEmail, callerIsMainAdmin) && (
                          <button type="button" className="small" disabled={busy} onClick={() => void handOver(row)}>Make main admin</button>
                        )}
                        {!editable && isMainAdminAccount(row) && <span className="small muted">Only the main admin can change this account</span>}
                      </>
                    )}
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
      <p className="small muted" style={{ marginBottom: 0 }}>
        New staff register at the sign-in page; give them a role here. A role or status change signs that person out.
        To make someone main admin they must already be an active ops admin.
      </p>
    </section>
  );
}
