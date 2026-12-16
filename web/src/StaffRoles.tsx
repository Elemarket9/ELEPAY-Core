import { useEffect, useState, type FormEvent } from "react";
import { api } from "./api";

export interface RoleView { code: string; title: string; department: string; assignable: boolean; duties: string[] }
interface Account { id: string; fullName: string; email: string; phone: string; roles: string[]; status?: string }

/** Roles by department, in the order the server lists them. */
export function byDepartment(roles: RoleView[]): [string, RoleView[]][] {
  const groups = new Map<string, RoleView[]>();
  for (const role of roles) groups.set(role.department, [...(groups.get(role.department) ?? []), role]);
  return [...groups.entries()];
}

/** What to save: no staff role at all leaves an ordinary customer account. */
export function rolesToSave(chosen: string[]): string[] {
  return chosen.length ? chosen : ["user"];
}

/** The main administrator may hand the role to another working administrator, and to nobody else. */
export function canReceiveMainAdmin(account: Pick<Account, "roles" | "status">, callerIsMainAdmin: boolean): boolean {
  return callerIsMainAdmin && account.status === "active"
    && account.roles.includes("ops_admin") && !account.roles.includes("main_admin");
}

/** Administrators give each member of staff the role for their job, and see exactly what each role may do. */
export function StaffRoles({ isMainAdmin }: { isMainAdmin: boolean }) {
  const [roles, setRoles] = useState<RoleView[]>([]);
  const [accounts, setAccounts] = useState<Account[]>([]);
  const [query, setQuery] = useState("");
  const [editing, setEditing] = useState<Account | null>(null);
  const [chosen, setChosen] = useState<string[]>([]);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [msg, setMsg] = useState<string | null>(null);
  const [noMainAdmin, setNoMainAdmin] = useState(false);

  async function load(q = "") {
    try {
      const rows = await api<Account[]>(`/v1/auth/admin/accounts${q ? `?q=${encodeURIComponent(q)}` : ""}`);
      // Only the full staff list can show that nobody holds the role; the server checks again on claiming.
      if (!q) setNoMainAdmin(!rows.some((a) => a.roles.includes("main_admin")));
      setAccounts(q ? rows : rows.filter((a) => a.roles.some((r) => r !== "user")));
      setError(null);
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    }
  }

  useEffect(() => {
    api<RoleView[]>("/v1/auth/admin/roles").then(setRoles).catch((e) => setError(e instanceof Error ? e.message : String(e)));
    void load();
  }, []);

  const title = (code: string) => roles.find((r) => r.code === code)?.title ?? code;

  async function save(e: FormEvent) {
    e.preventDefault();
    if (!editing) return;
    setBusy(true);
    setError(null);
    setMsg(null);
    try {
      await api(`/v1/auth/admin/accounts/${editing.id}/roles`, { method: "PATCH", body: { roles: rolesToSave(chosen) } });
      setMsg(`Saved. ${editing.fullName} has been signed out and gets the new access at their next sign-in.`);
      setEditing(null);
      await load(query.trim());
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  }

  async function mainAdmin(action: () => Promise<unknown>, done: string) {
    setBusy(true);
    setError(null);
    setMsg(null);
    try {
      await action();
      setNoMainAdmin(false);
      setMsg(done);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  }

  function claim() {
    if (!window.confirm("Become the main administrator? Only you will then be able to add or remove administrators.")) return;
    void mainAdmin(() => api("/v1/auth/admin/main-admin/claim", { method: "POST" }),
      "You are now the main administrator. Sign in again to use it.");
  }

  function handOver(a: Account) {
    if (!window.confirm(`Make ${a.fullName} the main administrator? You stay an administrator, but only they can hand the role back.`)) return;
    const next = [...a.roles.filter((r) => r !== "user"), "main_admin"];
    void mainAdmin(() => api(`/v1/auth/admin/accounts/${a.id}/roles`, { method: "PATCH", body: { roles: next } }),
      `${a.fullName} is now the main administrator. You both need to sign in again.`);
  }

  return (
    <div>
      {noMainAdmin && (
        <div className="notice warn">
          There is no main administrator yet. Until someone takes the role, any administrator can add or remove administrators.{" "}
          <button type="button" className="small" disabled={busy} onClick={claim}>Become main administrator</button>
        </div>
      )}
      <form className="panel" style={{ marginBottom: "0.85rem" }} onSubmit={(e) => { e.preventDefault(); void load(query.trim()); }}>
        <h3 style={{ marginTop: 0 }}>Staff accounts</h3>
        <label>Find someone by name, email or phone
          <input value={query} onChange={(e) => setQuery(e.target.value)} />
        </label>
        <button>Search</button>
        <p className="small muted">New staff create an ELEPAY account first; then find them here and give them a role.</p>
      </form>

      {error && <p className="notice error" role="alert">{error}</p>}
      {msg && <p className="notice ok">{msg}</p>}

      {editing && (
        <form className="panel" style={{ marginBottom: "0.85rem" }} onSubmit={(e) => void save(e)}>
          <h3 style={{ marginTop: 0 }}>Access for {editing.fullName}</h3>
          {byDepartment(roles.filter((r) => r.assignable || chosen.includes(r.code) || editing.roles.includes(r.code))).map(([department, list]) => (
            <fieldset key={department} style={{ border: 0, padding: 0, margin: "0 0 0.5rem" }}>
              <legend className="small muted">{department}</legend>
              {list.map((r) => (
                <label key={r.code} style={{ display: "flex", gap: "0.5rem", alignItems: "center" }}>
                  <input
                    type="checkbox"
                    style={{ width: "auto", margin: 0 }}
                    checked={chosen.includes(r.code)}
                    disabled={r.code === "main_admin" || (r.code === "ops_admin" && !isMainAdmin)}
                    onChange={(e) => setChosen((c) => (e.target.checked ? [...c, r.code] : c.filter((x) => x !== r.code)))}
                  />
                  {r.title}
                </label>
              ))}
            </fieldset>
          ))}
          <p className="small muted">Give one role per person where you can. Unticking everything removes staff access. Only the main administrator can add or remove administrators.</p>
          <button disabled={busy}>Save access</button>{" "}
          <button type="button" className="secondary" disabled={busy} onClick={() => setEditing(null)}>Cancel</button>
        </form>
      )}

      <div className="table-wrap">
        <table className="grid">
          <thead><tr><th>Name</th><th>Contact</th><th>Role</th><th /></tr></thead>
          <tbody>
            {accounts.map((a) => (
              <tr key={a.id}>
                <td className="small"><strong>{a.fullName}</strong></td>
                <td className="small">{a.email}<div className="muted">{a.phone}</div></td>
                <td className="small">{a.roles.filter((r) => r !== "user").map(title).join(", ") || "Customer"}</td>
                <td className="num">
                  {canReceiveMainAdmin(a, isMainAdmin) && (
                    <button type="button" className="small secondary" disabled={busy} onClick={() => handOver(a)}>Make main administrator</button>
                  )}{" "}
                  <button type="button" className="small" onClick={() => { setMsg(null); setError(null); setEditing(a); setChosen(a.roles.filter((r) => r !== "user")); }}>Change</button>
                </td>
              </tr>
            ))}
            {accounts.length === 0 && <tr><td colSpan={4} className="muted">No accounts found.</td></tr>}
          </tbody>
        </table>
      </div>

      <section className="panel" style={{ marginTop: "0.85rem" }}>
        <h3 style={{ marginTop: 0 }}>What each role may do</h3>
        {byDepartment(roles).map(([department, list]) => (
          <div key={department}>
            <h4 style={{ marginBottom: "0.25rem" }}>{department}</h4>
            {list.map((r) => (
              <details key={r.code}>
                <summary>{r.title}</summary>
                <ul className="small">{r.duties.map((d) => <li key={d}>{d}</li>)}</ul>
              </details>
            ))}
          </div>
        ))}
      </section>
    </div>
  );
}
