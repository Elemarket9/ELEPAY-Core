import {useEffect, useRef, useState, type FormEvent} from "react";
import { api } from "./api";
import { waiterInviteLink } from "./restaurantSetupLinks";

type Branch = { id: string; name: string; active: boolean };
type Pending = {id: string; email: string; branchId: string; expiresAt: string};
type Issued = {id: string; token: string; expiresAt: string};

/** A typed percentage as hundredths of a percent, or null when it is not a rate from 0 to 50. */
export function taxBpsFrom(percent: string): number | null {
  if (!/^\d{1,2}(\.\d{1,2})?$/.test(percent.trim())) return null;
  const bps = Math.round(Number(percent) * 100);
  return bps <= 5000 ? bps : null;
}

export function RestaurantSetup({ merchantId, openFloor, openKitchen, openRegister }: {
  merchantId: string; openFloor: () => void; openKitchen: () => void; openRegister: () => void;
}) {
  const base = `/v1/merchants/${merchantId}/waiter-invites`;
  const [branches, setBranches] = useState<Branch[]>([]);
  const [pending, setPending] = useState<Pending[]>([]);
  const [branchId, setBranchId] = useState("");
  const [email, setEmail] = useState("");
  const [branchName,setBranchName] = useState("");
  const [branchesLoaded,setBranchesLoaded] = useState(false);
  const [issued, setIssued] = useState<Issued|null>(null);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState("");
  const [error, setError] = useState("");
  const [taxPercent, setTaxPercent] = useState("");
  const running = useRef(false);
  const mounted = useRef(true);
  useEffect(() => {
    mounted.current = true;
    let live = true;
    api<Branch[]>(`/v1/merchants/${merchantId}/branches`).then(rows => {
      if (!live) return;
      const open = rows.filter(b => b.active);
      setBranches(open); setBranchId(open.length === 1 ? open[0].id : ""); setBranchesLoaded(true);
    }).catch(e => { if (live) setError(e.message); });
    api<Pending[]>(base).then(rows=>{if(live)setPending(rows);})
      .catch(e=>{if(live)setError(e.message);});
    api<{tableTaxBps:number}>(`/v1/pos/settings/${merchantId}`).then(s=>{if(live)setTaxPercent(String(s.tableTaxBps/100));})
      .catch(e=>{if(live)setError(e.message);});
    return () => {live = false; mounted.current = false;};
  }, [base, merchantId]);

  async function run(action: () => Promise<void>) {
    if (running.current) return;
    running.current = true; setBusy(true); setError(""); setNotice("");
    try { await action(); }
    catch (e) { if (mounted.current) setError(e instanceof Error ? e.message : "Could not finish the request."); }
    finally { running.current = false; if (mounted.current) setBusy(false); }
  }

  function create(e: FormEvent) {
    e.preventDefault();
    void run(async () => {
      const recipient = email.trim();
      const result = await api<Issued>(base, {body:{branchId,email:recipient}});
      if (!mounted.current) return;
      setIssued(result);
      setPending(rows => [{id:result.id,email:recipient,branchId,expiresAt:result.expiresAt},
        ...rows.filter(row=>row.email.toLowerCase()!==recipient.toLowerCase())]);
      setNotice("Invite created. Share the link privately with this waiter.");
    });
  }

  const link = issued ? waiterInviteLink(window.location.origin, issued.token) : "";
  return <div className="cards" aria-label="Restaurant setup checklist">
    <section className="panel">
      <h3>1. Invite a waiter</h3>
      <p className="muted">They sign in with the verified email you enter. The invite expires after 24 hours and grants waiter access only to the selected branch.</p>
      {branchesLoaded && branches.length===0 && <form onSubmit={e=>{
        e.preventDefault();
        const name=branchName.trim(); if(!name)return;
        void run(async()=>{
          const added=await api<Branch>(`/v1/merchants/${merchantId}/branches`,{body:{name}});
          if(!mounted.current)return;
          setBranches([added]);setBranchId(added.id);setBranchName("");setNotice("Branch added.");
        });
      }}><p>Add your first branch before inviting staff.</p><label>Branch name<input value={branchName} maxLength={100} required disabled={busy} onChange={e=>setBranchName(e.target.value)} /></label>
        <button type="submit" disabled={busy||!branchName.trim()}>Add branch</button></form>}
      <form onSubmit={create}>
        <label>Waiter email<input type="email" required maxLength={254} value={email} onChange={e=>setEmail(e.target.value)} disabled={busy} /></label>
        <label>Branch<select value={branchId} onChange={e=>setBranchId(e.target.value)} required disabled={busy||branches.length===0}>
          <option value="">Choose an active branch</option>
          {branches.map(b=><option key={b.id} value={b.id}>{b.name}</option>)}
        </select></label>
        <button type="submit" disabled={busy||!branchId}>Create waiter invite</button>
      </form>
      <p className="small">Waiters only see tables in their branch. <button type="button" className="link" onClick={openFloor}>Set up branch tables</button></p>
      {issued && <div>
        <label>Private invite link<input value={link} readOnly /></label>
        <button type="button" className="secondary" onClick={() => {
          if (!navigator.clipboard) { setNotice("Select and copy the private link above."); return; }
          void navigator.clipboard.writeText(link).then(()=>setNotice("Invite link copied.")).catch(()=>setNotice("Select and copy the private link above."));
        }}>Copy invite link</button>
      </div>}
      {pending.length>0&&<details>
        <summary>Pending waiter invites ({pending.length})</summary>
        <ul>{pending.map(i => <li key={i.id}>
          {i.email} · {branches.find(b => b.id === i.branchId)?.name ?? "Branch"} · expires {new Date(i.expiresAt).toLocaleString()}
          {" "}<button type="button" className="secondary small" disabled={busy}
            onClick={()=>void run(async()=>{
              await api(base+"/"+i.id,{method:"DELETE"});
              if (!mounted.current) return;
              setPending(rows=>rows.filter(row=>row.id!==i.id));
              setIssued(active=>active?.id===i.id?null:active);
              setNotice("Invite revoked.");
            })}>Revoke invite for {i.email}</button>
        </li>)}</ul>
      </details>}
      {notice && <p className="notice" role="status">{notice}</p>}
      {error && <p className="notice error" role="alert">{error}</p>}
    </section>
    <section className="panel">
      <h3>2. Pair a kitchen display</h3>
      <p className="muted">Choose a station and show the tablet a one-time QR code. No manager login is stored on the tablet.</p>
      <button type="button" onClick={openKitchen}>Open kitchen pairing</button>
    </section>
    <section className="panel">
      <h3>3. Open the POS register</h3>
      <p className="muted">Use the register to configure the terminal, sign in as cashier and open a shift.</p>
      <button type="button" onClick={openRegister}>Open POS register</button>
    </section>
    <section className="panel">
      <h3>4. Tax on table orders</h3>
      <p className="muted">Added to orders that waiters take at the table. Leave it at 0 if your menu prices already include tax.</p>
      <form onSubmit={e=>{
        e.preventDefault();
        const taxBps=taxBpsFrom(taxPercent);
        if(taxBps===null){setError("Enter a tax rate from 0 to 50, with up to two decimals.");return;}
        void run(async()=>{
          await api(`/v1/pos/settings/${merchantId}/table-tax`,{method:"PUT",body:{taxBps}});
          if(mounted.current)setNotice("Tax saved. It applies to new table orders.");
        });
      }}>
        <label>Tax rate (%)<input inputMode="decimal" value={taxPercent} disabled={busy} onChange={e=>setTaxPercent(e.target.value)} /></label>
        <button type="submit" disabled={busy||taxPercent===""}>Save tax rate</button>
      </form>
    </section>
  </div>;
}
