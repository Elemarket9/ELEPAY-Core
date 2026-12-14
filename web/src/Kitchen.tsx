import { readKitchenPairing } from "./restaurantSetupLinks";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { ApiError, newKey } from "./api";
import { getToken } from "./auth";
import { config } from "./config";
import { kitchenClient, learnServerTime, loadDevice, pairDevice, saveDevice, type DeviceCredential, type KitchenCall } from "./kds/device";
import {
  applySync, backoff, bump, cancel, elapsed, groupByCourse, groupByLane, hasAutoReadyAtStation,
  KDS_CANCEL_REASONS, LANES, load, nextStatus, save, settle, stationStatus, storageKey, urgency, visible,
  type BumpResult, type KdsState, type QueuedAction, type Status, type SyncResult, type TicketView,
} from "./kds/engine";
import { kitchenSetupKey, staffKitchenScope } from "./kds/setup";
import "./kds/kitchen.css";
import { BrandMark, IconAlertTriangle, IconChefHat, IconPrinter, IconWifi, IconWifiOff } from "./ui/Icons";

interface MerchantView { id: string; tradingName: string; role: string }
interface Station { id: string; name: string; output: "SCREEN" | "PRINTER" | "BOTH"; printerAddress: string | null }
interface Setup { merchantId: string; merchantName: string; stationId: string | null; stationName: string; hasPrinter: boolean }

const BASE = "/v1/restaurant/kds";

function store(): Storage | null {
  try { return window.localStorage; } catch { return null; }
}

function readSetup(key: string | null): Setup | null {
  try { const raw = key ? store()?.getItem(key) : null; return raw ? JSON.parse(raw) as Setup : null; } catch { return null; }
}

/** Full-screen kitchen display for tablets and POS screens. Lives at /kitchen. */
export function Kitchen() {
  const [device, setDevice] = useState<DeviceCredential | null>(loadDevice);
  const [pairIntent,setPairIntent]=useState(()=>readKitchenPairing(window.location.hash));
  useEffect(()=>{
    if(pairIntent)window.history.replaceState(null,"",window.location.pathname+window.location.search);
  },[pairIntent]);
  const [staff, setStaff] = useState<boolean | null>(null);
  const [staffScope, setStaffScope] = useState<string | null>(null);
  const [setup, setSetup] = useState<Setup | null>(() => {
    const d = loadDevice();
    const saved = d ? readSetup(kitchenSetupKey(true, null)) : null;
    if (d && saved && saved.merchantId !== d.merchantId) return null;
    if (d && !saved && d.stationId !== undefined && d.stationName) {
      return { merchantId: d.merchantId, merchantName: d.merchantName, stationId: d.stationId, stationName: d.stationName, hasPrinter: Boolean(d.hasPrinter) };
    }
    return saved;
  });
  const [started, setStarted] = useState(false);
  const client = useMemo(() => kitchenClient(device), [device]);
  useEffect(() => {
    if (device) return;
    let cancelled = false;
    void (async () => {
      try {
        const token = await getToken();
        const scope = token ? await staffKitchenScope(token) : null;
        if (!cancelled) {
          setStaffScope(scope);
          setSetup(readSetup(kitchenSetupKey(false, scope)));
          setStaff(!!token);
        }
      } catch {
        if (!cancelled) { setStaffScope(null); setSetup(null); setStaff(false); }
      }
    })();
    return () => { cancelled = true; };
  }, [device]);

  useEffect(() => {
    // Lets the tablet reopen the screen without internet after a power cut.
    if ("serviceWorker" in navigator) {
      navigator.serviceWorker.register("/kitchen-sw.js", { scope: "/kitchen" })
        .then(() => navigator.serviceWorker.ready)
        .then((reg) => {
          // Save every app file this page has loaded, so the screen opens after a restart with no internet.
          const files = performance.getEntriesByType("resource").map((e) => new URL(e.name).pathname)
            .filter((p) => p.startsWith("/assets/") || p === "/favicon.svg");
          reg.active?.postMessage({ type: "cache", files });
        })
        .catch(() => {});
    }
    if (!document.querySelector('link[rel="manifest"]')) {
      const link = document.createElement("link");
      link.rel = "manifest"; link.href = "/kitchen.webmanifest";
      document.head.appendChild(link);
    }
    document.body.classList.add("kitchen-body");
    return () => document.body.classList.remove("kitchen-body");
  }, []);

  const setupKey = kitchenSetupKey(!!device, staffScope);
  const changeStation = () => {
    try { if (setupKey) store()?.removeItem(setupKey); } catch { /* ignore */ }
    setSetup(null); setStarted(false);
  };
  const unpair = () => {
    saveDevice(null); setDevice(null);
    try { store()?.removeItem(kitchenSetupKey(true, null)!); } catch { /* ignore */ }
    setStaff(null); setStaffScope(null); setSetup(null); setStarted(false);
  };
  if (!device && !pairIntent && staff === null) return null;
  if (!device && (pairIntent || !staff)) return <PairScreen initial={pairIntent} onPaired={(d) => {
    setPairIntent(null); saveDevice(d); setDevice(d);
    if (d.stationId && d.stationName) {
      const s: Setup = { merchantId: d.merchantId, merchantName: d.merchantName, stationId: d.stationId, stationName: d.stationName, hasPrinter: Boolean(d.hasPrinter) };
      try { store()?.setItem(kitchenSetupKey(true, null)!, JSON.stringify(s)); } catch { /* ignore */ }
      setSetup(s);
    } else {
      setSetup(null);
    }
  }} />;
  if (!setup) return <SetupScreen client={client} device={device} onDone={(s) => { try { if (setupKey) store()?.setItem(setupKey, JSON.stringify(s)); } catch { /* ignore */ } setSetup(s); }} />;
  if (!started) {
    return (
      <main className="kitchen-start">
        <div className="kitchen-start-card">
          <div className="flex-row" style={{ gap: "0.7rem", marginBottom: "1rem" }}>
            <BrandMark size={32} />
            <span className="small" style={{ color: "#9cb0a7", fontWeight: 700, letterSpacing: "0.08em", textTransform: "uppercase" }}>
              ELEPAY Kitchen Display
            </span>
          </div>
          <h1>{setup.merchantName}</h1>
          <p className="kitchen-station-name">{setup.stationName}</p>
          <button className="kitchen-big" onClick={() => { unlockAudio(); void keepAwake(); setStarted(true); }}>
            <IconChefHat size={22} />
            Start Kitchen Screen
          </button>
          <div className="flex-between" style={{ marginTop: "1rem" }}>
            <button className="link" onClick={changeStation}>
              Change station
            </button>
            {device && (
              <span className="small" style={{ color: "#9cb0a7" }}>
                Paired: {device.merchantName} · <button className="link" onClick={unpair}>Unpair</button>
              </span>
            )}
          </div>
        </div>
      </main>
    );
  }
  // Paired tablets keep their original durable offline board. Staff use an isolated board per login.
  const boardKey = storageKey(setup.merchantId, setup.stationId);
  const scopedKey = device ? boardKey : staffScope ? `${boardKey}.staff.${staffScope}` : null;
  return <KitchenScreen key={scopedKey ?? boardKey} cacheKey={scopedKey} setup={setup} client={client}
    paired={!!device} onUnpair={unpair} onChangeStation={changeStation} />;
}

/** First run on a kitchen tablet: pair it with the codes a manager shows in the dashboard. */
function PairScreen({ initial, onPaired }: { initial: {merchantCode:string;code:string} | null; onPaired: (d: DeviceCredential) => void }) {
  const [merchantCode, setMerchantCode] = useState(initial?.merchantCode ?? "");
  const [code, setCode] = useState(initial?.code ?? "");
  const [name, setName] = useState("Kitchen tablet");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  return (
    <main className="kitchen-start">
      <div className="kitchen-start-card">
        <div className="flex-row" style={{ gap: "0.7rem", marginBottom: "1rem" }}>
          <BrandMark size={30} />
          <span className="small" style={{ color: "#9cb0a7", fontWeight: 700, letterSpacing: "0.08em", textTransform: "uppercase" }}>
            ELEPAY Kitchen Display
          </span>
        </div>
        <h1>Pair this kitchen screen</h1>
        <p className="small" style={{ marginBottom: "1.25rem" }}>
          {initial ? "The scanned codes are filled in. Confirm this is the kitchen tablet, give it a name, and pair it." : <>In the ELEPAY merchant dashboard, open <b>Restaurant &amp; KDS → Kitchen Display System</b> and tap <b>Pair a kitchen device</b>. Scan the QR code, or enter the two codes here.</>}
        </p>
        {error && <p className="notice error" role="alert">{error}</p>}
        <form onSubmit={async (e) => {
          e.preventDefault(); setBusy(true); setError(null);
          try { onPaired(await pairDevice(merchantCode.trim(), code.replace(/\s/g, ""), name)); }
          catch (err) { setError(err instanceof ApiError && err.status === 400 ? "Those codes did not work. Check them, or ask the manager for a new pairing code." : "Could not reach ELEPAY. Check the internet and try again."); }
          finally { setBusy(false); }
        }}>
          <label>Merchant code<input className="mono" inputMode="numeric" pattern="\d{6}" maxLength={6} placeholder="123456" value={merchantCode} onChange={(e) => setMerchantCode(e.target.value)} required /></label>
          <label>Pairing code<input className="mono" inputMode="numeric" pattern="[\d ]{6,7}" maxLength={7} placeholder="000 000" value={code} onChange={(e) => setCode(e.target.value)} required /></label>
          <label>Name for this device<input value={name} maxLength={64} onChange={(e) => setName(e.target.value)} /></label>
          <button className="kitchen-big" type="submit" disabled={busy}>{busy ? "Pairing…" : "Pair Device"}</button>
        </form>
        <p className="small" style={{ color: "#8fa39a", marginTop: "1rem" }}>
          Staff with an ELEPAY login can <a href="/merchant">sign in</a> instead, then come back to /kitchen.
        </p>
      </div>
    </main>
  );
}

function SetupScreen({ client, device, onDone }: { client: KitchenCall; device: DeviceCredential | null; onDone: (s: Setup) => void }) {
  const [merchants, setMerchants] = useState<MerchantView[]>([]);
  const [merchantId, setMerchantId] = useState("");
  const [stationList, setStationList] = useState<{ merchantId: string; items: Station[] } | null>(null);
  const stations = stationList?.merchantId === merchantId ? stationList.items : [];
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (device) {
      setMerchants([{ id: device.merchantId, tradingName: device.merchantName, role: "device" }]);
      setMerchantId(device.merchantId);
      return;
    }
    client<MerchantView[]>("/v1/merchants").then((m) => { setMerchants(m); if (m[0]) setMerchantId(m[0].id); })
      .catch((e) => setError(e instanceof ApiError && e.status === 401 ? "Sign in first, then come back to /kitchen." : String(e.message ?? e)));
  }, [client, device]);
  useEffect(() => {
    if (!merchantId) return;
    let cancelled = false;
    client<Station[]>(`${BASE}/stations/merchant/${merchantId}`)
      .then(items => { if (!cancelled) setStationList({ merchantId, items }); })
      .catch(e => { if (!cancelled) setError(String(e.message ?? e)); });
    return () => { cancelled = true; };
  }, [merchantId, client]);

  const merchant = merchants.find((m) => m.id === merchantId);
  return (
    <main className="kitchen-start">
      <div className="kitchen-start-card">
        <div className="flex-row" style={{ gap: "0.7rem", marginBottom: "1rem" }}>
          <BrandMark size={30} />
          <span className="small" style={{ color: "#9cb0a7", fontWeight: 700, letterSpacing: "0.08em", textTransform: "uppercase" }}>
            Station Setup
          </span>
        </div>
        <h1>Set up this kitchen screen</h1>
        {error && <p className="notice error">{error}</p>}
        {merchants.length > 1 && (
          <label>Restaurant
            <select value={merchantId} onChange={(e) => setMerchantId(e.target.value)}>
              {merchants.map((m) => <option key={m.id} value={m.id}>{m.tradingName}</option>)}
            </select>
          </label>
        )}
        {merchant && (
          <div className="kitchen-choices" style={{ marginTop: "1rem" }}>
            <p className="small">Which station is this screen for?</p>
            <button className="kitchen-big" onClick={() => onDone({ merchantId, merchantName: merchant.tradingName, stationId: null,
              stationName: "All orders (expo / pass)", hasPrinter: false })}>All orders (expo / pass)</button>
            {stations.map((s) => (
              <button key={s.id} className="kitchen-big secondary" onClick={() => onDone({ merchantId, merchantName: merchant.tradingName,
                stationId: s.id, stationName: s.name, hasPrinter: !!s.printerAddress })}>{s.name}</button>
            ))}
            {stations.length === 0 && <p className="small" style={{ color: "#8fa39a" }}>No stations yet. A manager can add Kitchen, Grill, Drinks… in Restaurant &amp; KDS.</p>}
          </div>
        )}
      </div>
    </main>
  );
}

function KitchenScreen({ setup, client, paired, onUnpair, onChangeStation, cacheKey }: {
  setup: Setup; client: KitchenCall; paired: boolean; onUnpair: () => void;
  onChangeStation: () => void; cacheKey: string | null;
}) {
  const key = cacheKey ?? "";
  const viewModeKey = `${key}.viewMode`;
  const [state, setState] = useState<KdsState>(() => load(cacheKey ? store() : null, key));
  const stateRef = useRef(state);
  const kickRef = useRef<(() => void) | null>(null);
  const [online, setOnline] = useState(true);
  const [signedOut, setSignedOut] = useState(false);
  const [stationUnavailable, setStationUnavailable] = useState(false);
  const [now, setNow] = useState(Date.now());
  const [fresh, setFresh] = useState<Set<string>>(new Set());
  const [viewMode, setViewMode] = useState<"grid" | "lanes">(() => {
    try {
      const saved = cacheKey ? store()?.getItem(viewModeKey) : null;
      return saved === "lanes" ? "lanes" : "grid";
    } catch {
      return "grid";
    }
  });
  const [menuFor, setMenuFor] = useState<string | null>(null);
  const [cancelTarget, setCancelTarget] = useState<TicketView | null>(null);
  const [cancelPreset, setCancelPreset] = useState<string | null>(null);
  const [cancelNote, setCancelNote] = useState("");
  const [notice, setNotice] = useState<string | null>(null);

  const update = useCallback((fn: (s: KdsState) => KdsState) => {
    const next = fn(stateRef.current);
    stateRef.current = next;
    save(cacheKey ? store() : null, key, next);
    setState(next);
  }, [key, cacheKey]);

  // Keep pulling changes. Fast when healthy, backing off when the network is down.
  useEffect(() => {
    let stopped = false;
    let failures = 0;
    let timer: number | undefined;
    let running = false;
    let kickPending = false;
    const freshTimers = new Set<number>();
    const run = async () => {
      if (stopped) return;
      if (running) {
        kickPending = true;
        return;
      }
      running = true;
      window.clearTimeout(timer);
      try {
        let more = true;
        while (more && !stopped) {
          const station = setup.stationId ? `&stationId=${setup.stationId}` : "";
          const result = await client<SyncResult>(`${BASE}/sync?merchantId=${setup.merchantId}&since=${stateRef.current.cursor}${station}`);
          if (stopped) return;
          learnServerTime(result.serverTime);
          let arrived: string[] = [];
          update((s) => { const r = applySync(s, result); arrived = r.arrived; return r.state; });
          if (arrived.length) {
            beep();
            setFresh((f) => new Set([...f, ...arrived]));
            const arrivedSet = new Set(arrived);
            const ft = window.setTimeout(() => {
              freshTimers.delete(ft);
              setFresh((f) => {
                const next = new Set(f);
                for (const id of arrivedSet) next.delete(id);
                return next;
              });
            }, config.kdsFreshHighlightMs);
            freshTimers.add(ft);
          }
          more = result.hasMore;
        }
        failures = 0; setOnline(true); setSignedOut(false);
        await flush();
      } catch (e) {
        if (stopped) return;
        if (e instanceof ApiError && e.status === 401) setSignedOut(true);
        if (!paired && e instanceof ApiError && (e.status === 403 || e.status === 404)) {
          setStationUnavailable(true);
          setOnline(false);
          return;
        }
        failures++; setOnline(false);
      } finally {
        running = false;
      }
      if (!stopped) {
        if (kickPending) {
          kickPending = false;
          void run();
        } else {
          timer = window.setTimeout(run, backoff(failures));
        }
      }
    };
    const flush = async () => {
      while (stateRef.current.queue.length && !stopped) {
        const action = stateRef.current.queue[0];
        try {
          const result = await send(client, action);
          if (stopped) return;
          update((s) => settle(s, action.actionId, result));
          if (!result.applied && result.reason === "STATUS_CHANGED") setNotice(`Order ${num(result.view)} was already updated on another screen.`);
        } catch (e) {
          if (e instanceof ApiError && e.status >= 400 && e.status < 500 && e.status !== 401 && e.status !== 429) {
            update((s) => settle(s, action.actionId, null));   // the server refused it; the next sync shows the truth
            setNotice(`Could not update order: ${e.message}`);
          } else {
            throw e;   // network down: keep it queued
          }
        }
      }
    };
    const kick = () => { window.clearTimeout(timer); void run(); };
    kickRef.current = kick;
    void run();
    window.addEventListener("online", kick);
    return () => {
      stopped = true;
      kickRef.current = null;
      window.clearTimeout(timer);
      for (const ft of freshTimers) window.clearTimeout(ft);
      freshTimers.clear();
      window.removeEventListener("online", kick);
    };
  }, [setup.merchantId, setup.stationId, update, client, paired]);

  useEffect(() => { const t = window.setInterval(() => setNow(Date.now()), 1000); return () => window.clearInterval(t); }, []);
  useEffect(() => {
    const again = () => { if (document.visibilityState === "visible") void keepAwake(); };
    document.addEventListener("visibilitychange", again);
    return () => document.removeEventListener("visibilitychange", again);
  }, []);
  useEffect(() => { if (!notice) return; const t = window.setTimeout(() => setNotice(null), config.kdsNoticeDismissMs); return () => window.clearTimeout(t); }, [notice]);

  const setAndPersistViewMode = (mode: "grid" | "lanes") => {
    setViewMode(mode);
    try { if (cacheKey) store()?.setItem(viewModeKey, mode); } catch { /* ignore */ }
  };

  const openCancelModal = (v: TicketView) => {
    setCancelTarget(v);
    setCancelPreset(null);
    setCancelNote("");
  };

  const closeCancelModal = () => {
    setCancelTarget(null);
    setCancelPreset(null);
    setCancelNote("");
  };

  const resolvedCancelReason = (() => {
    const trimmed = cancelNote.trim();
    if (cancelPreset === "Other") return trimmed;
    if (cancelPreset && trimmed) return `${cancelPreset}: ${trimmed}`;
    return (cancelPreset ?? trimmed).trim();
  })();

  const confirmCancelWithReason = () => {
    if (!cancelTarget || !resolvedCancelReason) return;
    const targetId = cancelTarget.ticket.id;
    update((s) => cancel(s, targetId, resolvedCancelReason, newKey()));
    setMenuFor(null);
    closeCancelModal();
    kickRef.current?.();
  };

  const tickets = stationUnavailable ? [] : visible(state, setup.stationId);
  const lanes = groupByLane(tickets, setup.stationId);
  const waiting = state.queue.length;
  const lastSync = state.lastSyncAt ? Math.round((now - state.lastSyncAt) / 1000) : null;

  const reprint = async (ticketId: string) => {
    setMenuFor(null);
    try {
      await client(`${BASE}/tickets/${ticketId}/reprint?stationId=${setup.stationId}`, { method: "POST" });
      setNotice("Sent to the printer.");
    } catch (e) {
      setNotice(`Could not reprint: ${e instanceof Error ? e.message : e}`);
    }
  };

  const renderCard = (v: TicketView) => {
    const status = stationStatus(v, setup.stationId);
    const next = nextStatus(status);
    const mine = setup.stationId ? v.items.filter((i) => i.stationId === setup.stationId || i.stationId === null) : v.items;
    const courseGroups = groupByCourse(mine);
    const isAddOn = (v.ticket.round ?? 1) >= 2;
    const tableLabel = v.ticket.tableNumber?.trim() ? `TABLE ${v.ticket.tableNumber.trim()}` : null;
    const canBump = Boolean(next) && (!(setup.stationId && next === "SERVED") || hasAutoReadyAtStation(v, setup.stationId));

    return (
      <article key={v.ticket.id} className={`kitchen-card ${urgency(v, now, state.urgencyThresholds)} ${status.toLowerCase()} ${fresh.has(v.ticket.id) ? "fresh" : ""}`}>
        {isAddOn && (
          <div className="kitchen-addon-banner">ADD-ON - ROUND {v.ticket.round}</div>
        )}
        {tableLabel && (
          <div className="kitchen-table-header">{tableLabel}</div>
        )}
        <header>
          <span className="kitchen-num">{num(v)}</span>
          <span className="kitchen-mode">{v.ticket.diningMode.replace("_", " ")}</span>
          <span className="kitchen-time">{elapsed(v, now)}</span>
        </header>
        {v.ticket.serverName && <p className="kitchen-server">Server: {v.ticket.serverName}</p>}
        <div className="kitchen-courses">
          {courseGroups.map((group) => (
            <div key={group.course ?? "__ALL__"} className="kitchen-course-group">
              {group.course && <div className="kitchen-course-header">[{group.course}]</div>}
              <ul>
                {group.items.map((i) => {
                  const isAutoReadyWaiting = Boolean(i.autoReady) && i.itemStatus === "READY";
                  const done = (i.itemStatus === "READY" && !isAutoReadyWaiting) || i.itemStatus === "SERVED";
                  return (
                    <li key={i.id} className={done ? "done" : ""}>
                      <div className="kitchen-item-main">
                        <span><b>{qty(i.quantity)}×</b> {i.itemName}</span>
                        {isAutoReadyWaiting && <span className="kitchen-autoready-badge">AUTO-READY</span>}
                      </div>
                      {i.modifiers && i.modifiers !== "[]" && <span className="kitchen-mod">+ {i.modifiers}</span>}
                    </li>
                  );
                })}
              </ul>
            </div>
          ))}
        </div>
        {v.ticket.notes && <p className="kitchen-note">{v.ticket.notes}</p>}
        <footer>
          {canBump && next && (
            <button className={`kitchen-bump to-${next.toLowerCase()}`}
              onClick={() => { update((s) => bump(s, v.ticket.id, setup.stationId, newKey())); kickRef.current?.(); }}>{LABEL[next]}</button>
          )}
          <button className="kitchen-more secondary" aria-label="More actions"
            onClick={() => setMenuFor(menuFor === v.ticket.id ? null : v.ticket.id)}>⋯</button>
        </footer>
        {menuFor === v.ticket.id && (
          <div className="kitchen-menu">
            {setup.hasPrinter && <button className="secondary" onClick={() => void reprint(v.ticket.id)}><IconPrinter size={15} /> Reprint</button>}
            <button className="danger" onClick={() => openCancelModal(v)}>Cancel order</button>
          </div>
        )}
      </article>
    );
  };

  return (
    <div className="kitchen">
      <div className="kitchen-bar">
        <BrandMark size={26} />
        <strong>{setup.stationName}</strong>
        <span className="muted">{setup.merchantName}</span>
        <div className="kitchen-telemetry">
          <div className="kitchen-view-toggle" role="group" aria-label="Board view">
            <button type="button" className={viewMode === "grid" ? "active" : ""} onClick={() => setAndPersistViewMode("grid")}>Grid</button>
            <button type="button" className={viewMode === "lanes" ? "active" : ""} onClick={() => setAndPersistViewMode("lanes")}>Lanes</button>
          </div>
          <span className="kitchen-pill kitchen-count">{tickets.length} open</span>
          <span className={`kitchen-pill kitchen-net ${online ? "on" : "off"}`}>
            {online ? <IconWifi size={15} /> : <IconWifiOff size={15} />}
            {stationUnavailable ? "Station unavailable" : online ? "Online" : "No internet"}
            {waiting > 0 && ` · ${waiting} queued`}
            {!online && lastSync !== null && ` · ${ago(lastSync)}`}
          </span>
          <span className="kitchen-clock">{new Date(now).toLocaleTimeString(config.defaultLocale, { hour: "2-digit", minute: "2-digit", timeZone: config.defaultTimezone })}</span>
        </div>
      </div>
      {stationUnavailable && (
        <div className="kitchen-alert" role="alert">
          This station is no longer available to this account. <button className="link" onClick={onChangeStation}>Change station</button>
        </div>
      )}
      {signedOut && (paired
        ? <div className="kitchen-alert"><IconAlertTriangle size={18} /> This device was removed in the dashboard. <button className="link" onClick={onUnpair}>Pair it again</button></div>
        : <div className="kitchen-alert"><IconAlertTriangle size={18} /> This screen has been signed out. Sign in again to keep receiving orders.</div>)}
      {state.printerFailures.map((f) => (
        <div key={f.id} className="kitchen-alert">
          <IconPrinter size={18} />
          Printer problem at {f.stationName}: {f.lastError ?? "not printing"}. Check paper and power, then reprint.
        </div>
      ))}
      {notice && <div className="kitchen-notice">{notice}</div>}
      {tickets.length === 0 ? (
        <div className="kitchen-empty">
          <IconChefHat size={48} strokeWidth={1.5} />
          <span>{stationUnavailable ? "Choose an available station to receive orders." : "No open orders — kitchen is clear"}</span>
        </div>
      ) : viewMode === "lanes" ? (
        <div className="kitchen-lanes">
          {LANES.map((lane) => {
            const laneTickets = lanes[lane];
            return (
              <section key={lane} className={`kitchen-lane lane-${lane.toLowerCase()}`}>
                <div className="kitchen-lane-header">
                  <span>{lane}</span>
                  <span className="kitchen-lane-count">{laneTickets.length}</span>
                </div>
                <div className="kitchen-lane-list">
                  {laneTickets.length === 0
                    ? <p className="kitchen-lane-empty">No {lane.toLowerCase()} orders</p>
                    : laneTickets.map(renderCard)}
                </div>
              </section>
            );
          })}
        </div>
      ) : (
        <div className="kitchen-grid">
          {tickets.map(renderCard)}
        </div>
      )}

      {cancelTarget && (
        <div className="kitchen-modal-backdrop" role="dialog" aria-modal="true" aria-labelledby="kds-cancel-title">
          <div className="kitchen-modal">
            <h2 id="kds-cancel-title">
              Cancel {num(cancelTarget)}
              {cancelTarget.ticket.tableNumber?.trim() ? ` · TABLE ${cancelTarget.ticket.tableNumber.trim()}` : ""}
            </h2>
            <p className="kitchen-modal-sub">Select a reason or enter details before cancelling.</p>
            <div className="kitchen-reason-chips">
              {KDS_CANCEL_REASONS.map((r) => (
                <button
                  key={r}
                  type="button"
                  className={`kitchen-reason-chip ${cancelPreset === r ? "selected" : ""}`}
                  onClick={() => setCancelPreset(cancelPreset === r ? null : r)}
                >
                  {r}
                </button>
              ))}
            </div>
            <input
              type="text"
              className="kitchen-reason-input"
              placeholder={cancelPreset === "Other" ? "Enter cancel reason (required)" : "Optional extra details..."}
              value={cancelNote}
              onChange={(e) => setCancelNote(e.target.value)}
              maxLength={200}
            />
            <div className="kitchen-modal-actions">
              <button type="button" className="secondary" onClick={closeCancelModal}>Keep order</button>
              <button type="button" className="danger" disabled={!resolvedCancelReason} onClick={confirmCancelWithReason}>
                Confirm cancel
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}

const LABEL: Record<Status, string> = { NEW: "", PREPARING: "Start", READY: "Ready", SERVED: "Served", CANCELLED: "" };

function num(v: TicketView) {
  return v.ticket.ticketNumber != null ? `#${String(v.ticket.ticketNumber).padStart(3, "0")}` : "#—";
}

function qty(q: number) { return Number.isInteger(q) ? String(q) : String(Number(q.toFixed(3))); }

function ago(secs: number) {
  if (secs < 60) return `${secs}s ago`;
  if (secs < 3600) return `${Math.floor(secs / 60)} min ago`;
  return `${Math.floor(secs / 3600)} h ago`;
}

function send(client: KitchenCall, a: QueuedAction): Promise<BumpResult> {
  if (a.kind === "cancel") return client<BumpResult>(`${BASE}/tickets/${a.ticketId}/cancel`, { body: { actionId: a.actionId, reason: a.reason } });
  const path = a.stationId ? `${BASE}/tickets/${a.ticketId}/stations/${a.stationId}/advance` : `${BASE}/tickets/${a.ticketId}/advance`;
  return client<BumpResult>(path, { body: { from: a.from, actionId: a.actionId } });
}

// ---------------------------------------------------------------- sound and screen

let audio: AudioContext | null = null;

function unlockAudio() {
  try { audio ??= new AudioContext(); void audio.resume(); } catch { audio = null; }
}

/** Two loud tones: easy to hear over a busy kitchen. */
function beep() {
  if (!audio) return;
  try {
    const t = audio.currentTime;
    for (const [at, freq] of [[0, 880], [0.25, 1175]] as const) {
      const osc = audio.createOscillator();
      const gain = audio.createGain();
      osc.frequency.value = freq;
      gain.gain.setValueAtTime(0.0001, t + at);
      gain.gain.exponentialRampToValueAtTime(0.6, t + at + 0.02);
      gain.gain.exponentialRampToValueAtTime(0.0001, t + at + 0.2);
      osc.connect(gain).connect(audio.destination);
      osc.start(t + at); osc.stop(t + at + 0.22);
    }
  } catch { /* no sound available */ }
}

/** Stop the tablet from sleeping while the kitchen is open. */
async function keepAwake() {
  try {
    const nav = navigator as Navigator & { wakeLock?: { request(type: "screen"): Promise<unknown> } };
    await nav.wakeLock?.request("screen");
  } catch { /* not supported or refused: the device's own sleep setting applies */ }
}
