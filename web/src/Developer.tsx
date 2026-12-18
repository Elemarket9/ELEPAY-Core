import { useEffect, useState } from "react";
import { api, newKey } from "./api";
import { config } from "./config";
import { useApiQuery } from "./useApiQuery";

interface MerchantView { id: string; tradingName: string; kind: string; status: string; merchantCode: string; role: string }

interface ApiKey {
  id: string;
  prefix: string;
  environment: "live" | "test";
  label: string | null;
  scopes: string[];
  createdAt: string;
  revokedAt: string | null;
  lastUsedAt: string | null;
  /** Set after a rotation with an overlap: the key stops working at this time. */
  expiresAt?: string | null;
}

/** Where a key stands: revoked, stopped after its overlap, still working until its overlap ends, or active. */
export function keyState(
  k: { revokedAt: string | null; expiresAt?: string | null },
  now: Date = new Date(),
): { kind: "revoked" | "expired" | "expiring" | "active"; label: string } {
  if (k.revokedAt) return { kind: "revoked", label: "Revoked" };
  if (k.expiresAt) {
    const end = new Date(k.expiresAt);
    if (end.getTime() <= now.getTime()) return { kind: "expired", label: "Replaced" };
    return { kind: "expiring", label: `Works until ${end.toLocaleString()}` };
  }
  return { kind: "active", label: "Active" };
}

interface WebhookEndpoint {
  id: string;
  url: string;
  secret: string;
  environment: "live" | "test";
  description: string | null;
  eventTypes: string[];
  active: boolean;
  failureCount: number;
  lastDeliveryAt: string | null;
  createdAt: string;
}

interface WebhookLog {
  id: string;
  deliveryId: string;
  endpointId: string;
  eventId: string;
  merchantId: string;
  eventType: string;
  requestUrl: string;
  requestHeaders: string;
  requestPayload: string;
  responseCode: number | null;
  responseHeaders: string | null;
  responseBody: string | null;
  durationMs: number;
  status: "PENDING" | "DELIVERED" | "FAILED" | "RETRYING" | "DEAD";
  attemptNumber: number;
  isManualRetry: boolean;
  createdAt: string;
}

const DEV_TABS = ["API Keys", "Checkout Return", "Webhooks", "Delivery Logs & Replay", "API Explorer", "SDK Snippets", "WooCommerce Plugin"] as const;

export function DeveloperPortal() {
  const [merchants, setMerchants] = useState<MerchantView[]>([]);
  const [currentMerchantId, setCurrentMerchantId] = useState<string | null>(null);
  const [tab, setTab] = useState<(typeof DEV_TABS)[number]>("API Keys");
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    api<MerchantView[]>("/v1/merchants")
      .then((m) => {
        setMerchants(m);
        if (m.length > 0) setCurrentMerchantId(m[0].id);
      })
      .catch((e) => setError(String(e.message ?? e)));
  }, []);

  const merchant = merchants.find((m) => m.id === currentMerchantId);

  return (
    <main>
      <div className="flex-between">
        <div>
          <h1>Developer Platform</h1>
          <p className="muted">API keys, webhooks, interactive explorer, SDK code snippets & WooCommerce gateway.</p>
        </div>
        {merchants.length > 1 && (
          <select value={currentMerchantId ?? ""} onChange={(e) => setCurrentMerchantId(e.target.value)}>
            {merchants.map((m) => (
              <option key={m.id} value={m.id}>{m.tradingName} ({m.merchantCode})</option>
            ))}
          </select>
        )}
      </div>

      {error && <p className="error">{error}</p>}

      {merchant ? (
        <>
          <nav className="tabs">
            {DEV_TABS.map((t) => (
              <button key={t} className={t === tab ? "active" : ""} onClick={() => setTab(t)}>
                {t}
              </button>
            ))}
          </nav>

          {tab === "API Keys" && <ApiKeysView merchantId={merchant.id} />}
          {tab === "Checkout Return" && <CheckoutReturnView key={merchant.id} merchantId={merchant.id} />}
          {tab === "Webhooks" && <WebhooksView merchantId={merchant.id} />}
          {tab === "Delivery Logs & Replay" && <DeliveryLogsView merchantId={merchant.id} />}
          {tab === "API Explorer" && <ApiExplorerView key={merchant.id} merchantId={merchant.id} />}
          {tab === "SDK Snippets" && <SdkSnippetsView />}
          {tab === "WooCommerce Plugin" && <WooCommerceView merchantId={merchant.id} />}
        </>
      ) : (
        <p className="muted">No merchant accounts found. Please register or select an active merchant account.</p>
      )}
    </main>
  );
}

// -------------------------------------------------------------------------------------------------
// 1. API Keys View
// -------------------------------------------------------------------------------------------------
interface StoreReturnSettings {
  host: string | null;
  pathTemplate: string | null;
  dnsRecord: string | null;
  dnsValue: string | null;
  verifiedAt: string | null;
}

function CheckoutReturnView({ merchantId }: { merchantId: string }) {
  const path = `/v1/merchants/${merchantId}/checkout-return`;
  const [settings, setSettings] = useState<StoreReturnSettings | null>(null);
  const [host, setHost] = useState("");
  const [template, setTemplate] = useState("/order/{orderReference}");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  useEffect(() => {
    let current = true;
    api<StoreReturnSettings>(path).then(value => {
      if (!current) return;
      setSettings(value);
      setHost(value.host ?? "");
      setTemplate(value.pathTemplate ?? "/order/{orderReference}");
    }).catch(e => { if (current) setError(e instanceof Error ? e.message : String(e)); });
    return () => { current = false; };
  }, [path]);
  async function update(method: "PUT" | "POST" | "DELETE") {
    setBusy(true);
    setError("");
    try {
      if (method === "DELETE") {
        await api(path, { method });
        setSettings({ host: null, pathTemplate: null, dnsRecord: null, dnsValue: null, verifiedAt: null });
        setHost("");
        setTemplate("/order/{orderReference}");
      } else {
        const value = await api<StoreReturnSettings>(method === "POST" ? `${path}/verify` : path, {
          method, body: method === "PUT" ? { host: host.trim(), pathTemplate: template.trim() } : undefined,
        });
        setSettings(value);
        setHost(value.host ?? "");
        setTemplate(value.pathTemplate ?? "/order/{orderReference}");
      }
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }
  return <section className="card">
    <h2>Send buyers back to their order</h2>
    <p>Use your store’s HTTPS domain. If a checkout has order reference <code>1042</code>, a path of
      <code> /order/{"{orderReference}"}</code> returns the buyer to <code>/order/1042</code>.</p>
    <p className="small muted">Use the order API or a verified webhook to show payment status. A return is not proof of payment.</p>
    {error && <p className="error" role="alert">{error}</p>}
    {settings && <>
      <form onSubmit={event => { event.preventDefault(); void update("PUT"); }}>
        <label>Store hostname <input required value={host} maxLength={253} placeholder="Your store hostname"
          onChange={event => setHost(event.target.value)} /></label>
        <label>Order path <input required value={template} maxLength={400}
          onChange={event => setTemplate(event.target.value)} /></label>
        <button disabled={busy}>Save checkout return</button>
      </form>
      {settings.host && <div className="notice info">
        {settings.verifiedAt ? <p>Verified: {settings.host}. Enabled for new checkouts with an order reference.</p>
          : <p>Add this TXT record to your DNS, then verify the hostname.</p>}
        <p>Record name: <code>{settings.dnsRecord}</code><br />Value: <code>{settings.dnsValue}</code></p>
        {!settings.verifiedAt && <button type="button" disabled={busy} onClick={() => void update("POST")}>Verify domain</button>}
        <button type="button" className="secondary" disabled={busy} onClick={() => {
          if (window.confirm("Disable returns to this domain, including links already created?")) void update("DELETE");
        }}>Disable return</button>
      </div>}
    </>}
  </section>;
}

function ApiKeysView({ merchantId }: { merchantId: string }) {
  const [keys, setKeys] = useState<ApiKey[]>([]);
  const [envFilter, setEnvFilter] = useState<string>("all");
  const [msg, setMsg] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [showModal, setShowModal] = useState(false);
  const [newKeyBundle, setNewKeyBundle] = useState<{ apiKey: string; signingSecret?: string } | null>(null);
  const [busy, setBusy] = useState(false);

  // Form state
  const [label, setLabel] = useState("");
  const [env, setEnv] = useState<"live" | "test">("live");
  const [scopes, setScopes] = useState<string[]>(["view", "collect", "refund"]);
  const [keyType, setKeyType] = useState<"publishable" | "secret" | "payout">("secret");
  const [allowedIps, setAllowedIps] = useState("");

  const load = () => {
    const q = envFilter === "all" ? "" : `?environment=${envFilter}`;
    api<ApiKey[]>(`/v1/developer/merchants/${merchantId}/keys${q}`)
      .then((res) => { setKeys(res); setError(null); })
      .catch((e) => setError(e instanceof Error ? e.message : String(e)));
  };

  useEffect(() => { load(); }, [merchantId, envFilter]);

  async function createKey() {
    if (busy) return;
    setError(null);
    setMsg(null);
    setBusy(true);
    try {
      const ips = allowedIps.split(",").map((s) => s.trim()).filter(Boolean);
      const res = await api<{ apiKey: string; signingSecret?: string }>(`/v1/developer/merchants/${merchantId}/keys`, {
        body: { label: label || "Default Key", environment: env, scopes, keyType, allowedIps: ips },
      });
      setNewKeyBundle({ apiKey: res.apiKey, signingSecret: res.signingSecret });
      setShowModal(false);
      setLabel("");
      load();
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  async function revoke(id: string) {
    if (busy) return;
    if (!confirm("Are you sure you want to revoke this API key? This cannot be undone.")) return;
    setError(null);
    setMsg(null);
    setBusy(true);
    try {
      await api(`/v1/developer/merchants/${merchantId}/keys/${id}`, { method: "DELETE" });
      setMsg("API key revoked");
      load();
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  async function rotate(id: string, overlapHours: number) {
    if (busy) return;
    const question = overlapHours > 0
      ? `Rotate this API key? A new key is created and the old key keeps working for ${overlapHours} hours so your systems can switch over. Then it stops by itself.`
      : "Replace this API key now? A new key is created and the old key stops working immediately. Use this if the old key may have leaked.";
    if (!confirm(question)) return;
    setError(null);
    setMsg(null);
    setBusy(true);
    try {
      const res = await api<{ apiKey: string; signingSecret?: string; oldKeyExpiresAt?: string | null }>(`/v1/developer/merchants/${merchantId}/keys/${id}/rotate`, {
        body: { label: "Rotated Key", overlapHours },
      });
      setNewKeyBundle({ apiKey: res.apiKey, signingSecret: res.signingSecret });
      setMsg(res.oldKeyExpiresAt
        ? `New key created. The old key keeps working until ${new Date(res.oldKeyExpiresAt).toLocaleString()}.`
        : "New key created. The old key has stopped working.");
      load();
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <div>
      <div className="flex-between">
        <div className="flex-row">
          <label className="choice">
            Filter:
            <select value={envFilter} onChange={(e) => setEnvFilter(e.target.value)} style={{ width: "auto", display: "inline" }}>
              <option value="all">All Environments</option>
              <option value="live">Live Keys</option>
              <option value="test">Test Keys</option>
            </select>
          </label>
        </div>
        <button onClick={() => setShowModal(true)}>+ Generate New API Key</button>
      </div>

      {error && <p className="error">{error}</p>}
      {msg && <p className="notice ok">{msg}</p>}

      {newKeyBundle && (
        <div className="notice warn">
          <strong>New API Key Generated (shown once):</strong>
          <div style={{ margin: ".5rem 0" }}>
            <div className="small muted">API Key</div>
            <p className="mono" style={{ fontSize: "1.05rem", margin: ".2rem 0", background: "#fff", padding: ".5rem", borderRadius: "4px" }}>
              {newKeyBundle.apiKey}
            </p>
            {newKeyBundle.signingSecret && (
              <>
                <div className="small muted">Request Signing Secret (<code className="mono">X-Elepay-Signature</code>)</div>
                <p className="mono" style={{ fontSize: "1.05rem", margin: ".2rem 0", background: "#fff", padding: ".5rem", borderRadius: "4px" }}>
                  {newKeyBundle.signingSecret}
                </p>
              </>
            )}
          </div>
          <p className="small">Copy these credentials now. They are stored protected and will never be displayed again!</p>
          <button className="small" onClick={() => void navigator.clipboard.writeText(newKeyBundle.apiKey)}>Copy API Key</button>
          {newKeyBundle.signingSecret && (
            <button className="small" onClick={() => void navigator.clipboard.writeText(newKeyBundle.signingSecret!)}>Copy Signing Secret</button>
          )}
          <button className="small secondary" onClick={() => setNewKeyBundle(null)}>Dismiss</button>
        </div>
      )}

      <table className="grid" style={{ marginTop: "1rem" }}>
        <thead>
          <tr>
            <th>Prefix</th>
            <th>Env</th>
            <th>Label</th>
            <th>Scopes</th>
            <th>Created</th>
            <th>Status</th>
            <th>Actions</th>
          </tr>
        </thead>
        <tbody>
          {keys.map((k) => (
            <tr key={k.id}>
              <td className="mono">{k.prefix}…</td>
              <td><span className={`tag ${k.environment === "live" ? "active" : "info"}`}>{k.environment}</span></td>
              <td>{k.label || "—"}</td>
              <td className="small">{k.scopes.join(", ")}</td>
              <td className="small">{new Date(k.createdAt).toLocaleDateString()}</td>
              <td>
                {(() => {
                  const state = keyState(k);
                  const tag = state.kind === "active" ? "active" : state.kind === "expiring" ? "warn" : "failed";
                  return <span className={`tag ${tag}`}>{state.label}</span>;
                })()}
              </td>
              <td>
                {(keyState(k).kind === "active" || keyState(k).kind === "expiring") && (
                  <>
                    {keyState(k).kind === "active" && (
                      <>
                        <button className="small secondary" disabled={busy} onClick={() => void rotate(k.id, 24)}>Rotate</button>
                        <button className="small secondary" disabled={busy} onClick={() => void rotate(k.id, 0)}>Replace now</button>
                      </>
                    )}
                    <button className="small secondary" disabled={busy} style={{ color: "#a12a1f" }} onClick={() => void revoke(k.id)}>Revoke</button>
                  </>
                )}
              </td>
            </tr>
          ))}
          {keys.length === 0 && (
            <tr><td colSpan={7} className="muted">No API keys found. Click "+ Generate New API Key" to create one.</td></tr>
          )}
        </tbody>
      </table>

      {showModal && (
        <div className="modal-backdrop">
          <div className="modal-content">
            <h3>Generate API Key</h3>
            <label>Environment
              <select value={env} onChange={(e) => setEnv(e.target.value as "live" | "test")}>
                <option value="live">Live (Production transactions)</option>
                {config.testKeysEnabled && <option value="test">Test (no real money)</option>}
              </select>
            </label>
            <label>Key Label / Application Name
              <input value={label} onChange={(e) => setLabel(e.target.value)} placeholder="e.g. WooCommerce Store Main" />
            </label>
            <label>Key type
              <select value={keyType} onChange={(e) => setKeyType(e.target.value as "publishable" | "secret" | "payout")}>
                <option value="publishable">Publishable (checkout only)</option>
                <option value="secret">Secret (view, collect, refund)</option>
                <option value="payout">Payout (withdrawals, IP allowlist required)</option>
              </select>
            </label>
            {keyType === "payout" && (
              <label>Allowed IPs
                <input value={allowedIps} onChange={(e) => setAllowedIps(e.target.value)} placeholder="203.0.113.10/32" />
              </label>
            )}
            <fieldset>
              <legend>Permissions / Scopes</legend>
              {["view", "collect", "refund", "withdraw", "payouts"].map((sc) => (
                <label key={sc} className="choice">
                  <input
                    type="checkbox"
                    checked={scopes.includes(sc)}
                    onChange={(e) => {
                      if (e.target.checked) setScopes([...scopes, sc]);
                      else setScopes(scopes.filter((x) => x !== sc));
                    }}
                  />
                  {sc}
                </label>
              ))}
            </fieldset>
            <div style={{ marginTop: "1rem" }}>
              <button disabled={busy} onClick={() => void createKey()}>{busy ? "Generating…" : "Generate Key"}</button>
              <button className="secondary" disabled={busy} onClick={() => setShowModal(false)}>Cancel</button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}

// -------------------------------------------------------------------------------------------------
// 2. Webhooks View
// -------------------------------------------------------------------------------------------------
/** Subscriptions match an exact event type, a group ("refund.*") or every event ("*"). */
export const WEBHOOK_EVENT_OPTIONS: { value: string; label: string }[] = [
  { value: "*", label: "All events" },
  { value: "checkout.paid", label: "checkout.paid" },
  { value: "checkout.*", label: "checkout.* (paid, cancelled, delivered, reserve released)" },
  { value: "refund.*", label: "refund.* (pending, completed)" },
  { value: "dispute.*", label: "dispute.* (opened, resolved)" },
  { value: "mandate.*", label: "mandate.* (created, charges, suspended, cancelled)" },
  { value: "settlement.completed", label: "settlement.completed" },
  { value: "fx.*", label: "fx.* (transfer paid, failed, returned)" },
];

export function validateWebhookInput(url: string, selectedEvents: string[]): string | null {
  const trimmed = url.trim();
  if (!trimmed) return "Webhook URL is required.";
  try {
    const parsed = new URL(trimmed);
    if (parsed.protocol !== "https:") {
      return "Webhook URL must begin with https://";
    }
  } catch {
    return "Enter a valid https:// webhook URL.";
  }
  if (selectedEvents.length === 0) {
    return "Select at least one subscribed event.";
  }
  return null;
}

function WebhooksView({ merchantId }: { merchantId: string }) {
  const [endpoints, setEndpoints] = useState<WebhookEndpoint[]>([]);
  const [msg, setMsg] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [showAdd, setShowAdd] = useState(false);
  const [url, setUrl] = useState("");
  const [env, setEnv] = useState<"live" | "test">("live");
  const [desc, setDesc] = useState("");
  const [selectedEvents, setSelectedEvents] = useState<string[]>(["*"]);
  const [busy, setBusy] = useState(false);

  const load = () => {
    api<WebhookEndpoint[]>(`/v1/developer/merchants/${merchantId}/webhooks`)
      .then((res) => { setEndpoints(res); setError(null); })
      .catch((e) => setError(e instanceof Error ? e.message : String(e)));
  };

  useEffect(() => { load(); }, [merchantId]);

  async function register(e: React.FormEvent) {
    e.preventDefault();
    if (busy) return;
    setError(null);
    setMsg(null);
    const validationError = validateWebhookInput(url, selectedEvents);
    if (validationError) {
      setError(validationError);
      return;
    }
    setBusy(true);
    try {
      const created = await api<{ secret?: string }>(`/v1/developer/merchants/${merchantId}/webhooks`, {
        body: { url: url.trim(), environment: env, description: desc, eventTypes: selectedEvents },
      });
      setMsg(created.secret
        ? `Webhook endpoint registered. Signing secret (shown once): ${created.secret}`
        : "Webhook endpoint registered successfully.");
      setShowAdd(false);
      setUrl(""); setDesc("");
      load();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  }

  async function ping(id: string) {
    if (busy) return;
    setError(null);
    setMsg(null);
    setBusy(true);
    try {
      const res = await api<{ success: boolean; statusCode: number; durationMs: number }>(
        `/v1/developer/merchants/${merchantId}/webhooks/${id}/ping`,
        { method: "POST" }
      );
      setMsg(`Ping test completed: HTTP ${res.statusCode} in ${res.durationMs}ms (${res.success ? "Success" : "Failed"})`);
      load();
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  async function rotateSecret(id: string) {
    if (busy) return;
    if (!confirm("Rotate webhook signing secret? You will need to update your application server immediately.")) return;
    setError(null);
    setMsg(null);
    setBusy(true);
    try {
      const res = await api<{ secret: string }>(`/v1/developer/merchants/${merchantId}/webhooks/${id}/secret/rotate`, { method: "POST" });
      setMsg(`New secret generated: ${res.secret}`);
      load();
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <div>
      <div className="flex-between">
        <p className="muted">ELEPAY sends signed JSON payloads to your endpoints with the <code className="mono">Elepay-Signature</code> HMAC header.</p>
        <button onClick={() => { setError(null); setShowAdd(true); }}>+ Register Webhook Endpoint</button>
      </div>

      {error && <p className="notice error" role="alert">{error}</p>}
      {msg && <p className="notice ok">{msg}</p>}

      <table className="grid" style={{ marginTop: "1rem" }}>
        <thead>
          <tr>
            <th>URL</th>
            <th>Env</th>
            <th>Subscribed Events</th>
            <th>Signing Secret</th>
            <th>Status / Failures</th>
            <th>Actions</th>
          </tr>
        </thead>
        <tbody>
          {endpoints.map((ep) => (
            <tr key={ep.id}>
              <td>
                <div className="mono small">{ep.url}</div>
                {ep.description && <div className="muted small">{ep.description}</div>}
              </td>
              <td><span className={`tag ${ep.environment === "live" ? "active" : "info"}`}>{ep.environment}</span></td>
              <td className="small">{ep.eventTypes.join(", ")}</td>
              <td>
                <div className="mono small">{ep.secret ?? "Configured"}</div>
                <button className="small secondary" disabled={busy} onClick={() => void rotateSecret(ep.id)}>Rotate</button>
              </td>
              <td>
                {ep.active ? <span className="tag active">Active</span> : <span className="tag warn">Disabled</span>}
                {ep.failureCount > 0 && <span className="tag failed" style={{ marginLeft: ".25rem" }}>{ep.failureCount} fails</span>}
              </td>
              <td>
                <button className="small" disabled={busy} onClick={() => void ping(ep.id)}>Test Ping</button>
              </td>
            </tr>
          ))}
          {endpoints.length === 0 && (
            <tr><td colSpan={6} className="muted">No webhook endpoints registered. Click "+ Register Webhook Endpoint" to add one.</td></tr>
          )}
        </tbody>
      </table>

      {showAdd && (
        <div className="modal-backdrop">
          <div className="modal-content">
            <h3>Register Webhook Endpoint</h3>
            {error && <p className="notice error" role="alert">{error}</p>}
            <form onSubmit={(e) => void register(e)}>
              <label>Endpoint URL (must begin with https://)
                <input type="url" value={url} onChange={(e) => setUrl(e.target.value)} placeholder="https://" required />
              </label>
              <label>Environment
                <select value={env} onChange={(e) => setEnv(e.target.value as "live" | "test")}>
                  <option value="live">Live (Production)</option>
                  {config.testKeysEnabled && <option value="test">Test</option>}
                </select>
              </label>
              <label>Description / Name
                <input value={desc} onChange={(e) => setDesc(e.target.value)} placeholder="e.g. Primary ERP webhook" />
              </label>
              <fieldset>
                <legend>Subscribed Events</legend>
                {WEBHOOK_EVENT_OPTIONS.map(({ value: ev, label }) => (
                  <label key={ev} className="choice">
                    <input
                      type="checkbox"
                      checked={selectedEvents.includes(ev)}
                      onChange={(e) => {
                        if (e.target.checked) setSelectedEvents([...selectedEvents, ev]);
                        else setSelectedEvents(selectedEvents.filter((x) => x !== ev));
                      }}
                    />
                    {label}
                  </label>
                ))}
              </fieldset>
              <div style={{ marginTop: "1rem" }}>
                <button type="submit" disabled={busy}>{busy ? "Saving…" : "Save Endpoint"}</button>
                <button type="button" className="secondary" disabled={busy} onClick={() => setShowAdd(false)}>Cancel</button>
              </div>
            </form>
          </div>
        </div>
      )}
    </div>
  );
}

// -------------------------------------------------------------------------------------------------
// 3. Webhook Delivery Logs & Manual Retry Replay
// -------------------------------------------------------------------------------------------------
function DeliveryLogsView({ merchantId }: { merchantId: string }) {
  const [logs, setLogs] = useState<WebhookLog[]>([]);
  const [statusFilter, setStatusFilter] = useState("all");
  const [inspectLog, setInspectLog] = useState<WebhookLog | null>(null);
  const [msg, setMsg] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const load = () => {
    const q = statusFilter === "all" ? "" : `?status=${statusFilter}`;
    api<WebhookLog[]>(`/v1/developer/merchants/${merchantId}/webhooks/deliveries${q}`)
      .then((res) => { setLogs(res); setError(null); })
      .catch((e) => setError(e instanceof Error ? e.message : String(e)));
  };

  useEffect(() => { load(); }, [merchantId, statusFilter]);

  async function replay(id: string) {
    if (busy) return;
    setError(null);
    setMsg(null);
    setBusy(true);
    try {
      const res = await api<{ success: boolean; statusCode: number; durationMs: number }>(
        `/v1/developer/merchants/${merchantId}/webhooks/deliveries/${id}/replay`,
        { method: "POST" }
      );
      setMsg(`Manual retry executed: Status HTTP ${res.statusCode} (${res.success ? "DELIVERED" : "FAILED"}) in ${res.durationMs}ms`);
      load();
      if (inspectLog && inspectLog.id === id) setInspectLog(null);
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <div>
      <div className="flex-between">
        <div className="flex-row">
          <label className="choice">
            Status:
            <select value={statusFilter} onChange={(e) => setStatusFilter(e.target.value)} style={{ width: "auto", display: "inline" }}>
              <option value="all">All Deliveries</option>
              <option value="DELIVERED">Delivered (2xx)</option>
              <option value="FAILED">Failed</option>
              <option value="DEAD">Dead (Max retries)</option>
            </select>
          </label>
        </div>
        <button className="small secondary" onClick={() => load()}>Refresh Logs</button>
      </div>

      {error && <p className="error">{error}</p>}
      {msg && <p className="notice ok">{msg}</p>}

      <table className="grid" style={{ marginTop: "1rem" }}>
        <thead>
          <tr>
            <th>Timestamp</th>
            <th>Event</th>
            <th>URL</th>
            <th>HTTP Status</th>
            <th>Duration</th>
            <th>Status</th>
            <th>Actions</th>
          </tr>
        </thead>
        <tbody>
          {logs.map((l) => (
            <tr key={l.id}>
              <td className="small">{new Date(l.createdAt).toLocaleTimeString()}</td>
              <td className="mono small">{l.eventType}</td>
              <td className="mono small">{l.requestUrl}</td>
              <td>
                <span className={`tag ${l.responseCode && l.responseCode >= 200 && l.responseCode < 300 ? "active" : "failed"}`}>
                  {l.responseCode ?? "ERR"}
                </span>
              </td>
              <td className="small num">{l.durationMs}ms</td>
              <td>
                <span className={`tag ${l.status === "DELIVERED" ? "active" : "failed"}`}>{l.status}</span>
                {l.isManualRetry && <span className="tag info" style={{ marginLeft: ".25rem" }}>Retry</span>}
              </td>
              <td>
                <button className="small secondary" onClick={() => setInspectLog(l)}>Inspect</button>
                <button className="small" disabled={busy} onClick={() => void replay(l.id)}>Replay</button>
              </td>
            </tr>
          ))}
          {logs.length === 0 && (
            <tr><td colSpan={7} className="muted">No delivery logs recorded yet. Send a test ping to generate one.</td></tr>
          )}
        </tbody>
      </table>

      {inspectLog && (
        <div className="modal-backdrop">
          <div className="modal-content" style={{ maxWidth: "800px" }}>
            <div className="flex-between">
              <h3>Delivery Inspection ({inspectLog.eventType})</h3>
              <button className="small secondary" onClick={() => setInspectLog(null)}>✕ Close</button>
            </div>
            <p><strong>Endpoint URL:</strong> <code className="mono">{inspectLog.requestUrl}</code></p>
            <p><strong>Status:</strong> <span className={`tag ${inspectLog.status === "DELIVERED" ? "active" : "failed"}`}>{inspectLog.status}</span> (HTTP {inspectLog.responseCode ?? "ERR"}) in {inspectLog.durationMs}ms</p>

            <h4>Request Headers</h4>
            <div className="code-box">{inspectLog.requestHeaders}</div>

            <h4>Request Payload (JSON)</h4>
            <div className="code-box">{inspectLog.requestPayload}</div>

            <h4>Response Body</h4>
            <div className="code-box">{inspectLog.responseBody || "No response body received."}</div>

            <div style={{ marginTop: "1rem" }}>
              <button disabled={busy} onClick={() => void replay(inspectLog.id)}>{busy ? "Replaying…" : "Replay Delivery Now"}</button>
              <button className="secondary" disabled={busy} onClick={() => setInspectLog(null)}>Close</button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}

// -------------------------------------------------------------------------------------------------
// 4. Interactive API Explorer View
// -------------------------------------------------------------------------------------------------
function ApiExplorerView({ merchantId }: { merchantId: string }) {
  const [selectedEndpoint, setSelectedEndpoint] = useState("create_checkout");
  const [checkoutRef, setCheckoutRef] = useState("");
  const [orderRef, setOrderRef] = useState("");
  const [requestKey, setRequestKey] = useState(() => newKey());
  const [reqBody, setReqBody] = useState(`{
  "amount": 2500,
  "description": "Order #5001",
  "orderReference": "STORE-5001"
}`);
  const [resData, setResData] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);

  const ENDPOINTS = [
    { id: "create_checkout", method: "POST", path: `/v1/merchants/${merchantId}/checkouts`, label: "Create Checkout Session" },
    { id: "get_checkout_status", method: "GET", path: `/v1/public/checkouts/${encodeURIComponent(checkoutRef.trim() || "YOUR_REF")}/status`, label: "Get Checkout Status" },
    { id: "get_order_status", method: "GET", path: `/v1/merchants/${merchantId}/orders/${encodeURIComponent(orderRef.trim() || "YOUR_ORDER_REF")}`, label: "Verify a store order" },
    { id: "get_balances", method: "GET", path: `/v1/merchants/${merchantId}/balances`, label: "Get Merchant Balances" },
    { id: "list_transactions", method: "GET", path: `/v1/merchants/${merchantId}/transactions`, label: "List Transactions" },
  ];

  async function execute() {
    setLoading(true);
    setResData(null);
    try {
      const ep = ENDPOINTS.find((x) => x.id === selectedEndpoint);
      if (!ep) return;
      if (ep.id === "get_checkout_status" && !checkoutRef.trim()) {
        setResData(JSON.stringify({ error: "Enter a checkout reference first." }, null, 2));
        return;
      }
      if (ep.id === "get_order_status" && !orderRef.trim()) {
        setResData(JSON.stringify({ error: "Enter your store's order reference first." }, null, 2));
        return;
      }
      let bodyData = undefined;
      if (ep.method === "POST" && reqBody.trim()) {
        bodyData = JSON.parse(reqBody);
      }
      const res = await api(ep.path, { method: ep.method, body: bodyData, idempotencyKey: ep.method === "POST" ? requestKey : undefined });
      setResData(JSON.stringify(res, null, 2));
    } catch (e) {
      setResData(JSON.stringify(e instanceof Error ? { error: e.message } : e, null, 2));
    } finally {
      setLoading(false);
    }
  }

  const ep = ENDPOINTS.find((x) => x.id === selectedEndpoint)!;

  return (
    <div>
      <h3>Interactive API Explorer</h3>
      <p className="muted">Test ELEPAY endpoints directly from your browser with live session credentials.</p>

      <label>Select Endpoint
        <select value={selectedEndpoint} onChange={(e) => setSelectedEndpoint(e.target.value)}>
          {ENDPOINTS.map((x) => (
            <option key={x.id} value={x.id}>[{x.method}] {x.path} — {x.label}</option>
          ))}
        </select>
      </label>

      {selectedEndpoint === "get_checkout_status" && (
        <label>Checkout Reference
          <input
            className="mono"
            value={checkoutRef}
            onChange={(e) => setCheckoutRef(e.target.value)}
            placeholder="CHK-..."
          />
        </label>
      )}

      {selectedEndpoint === "get_order_status" && <label>Store order reference
        <input className="mono" value={orderRef} onChange={e => setOrderRef(e.target.value)} placeholder="STORE-5001" />
      </label>}
      {ep.method === "POST" && (
        <label>Request Body (JSON)
          <textarea
            rows={8}
            className="mono"
            style={{ width: "100%", padding: ".5rem", borderRadius: "6px", border: "1px solid var(--line)" }}
            value={reqBody}
            onChange={(e) => { setReqBody(e.target.value); setRequestKey(newKey()); }}
          />
        </label>
      )}

      <button onClick={() => void execute()} disabled={loading}>
        {loading ? "Executing…" : `Send ${ep.method} Request`}
      </button>

      {resData && (
        <div style={{ marginTop: "1rem" }}>
          <h4>Response</h4>
          <div className="code-box">{resData}</div>
        </div>
      )}
    </div>
  );
}

// -------------------------------------------------------------------------------------------------
// 5. Client SDK Code Snippets View
// -------------------------------------------------------------------------------------------------
function SdkSnippetsView() {
  const [lang, setLang] = useState("nodejs");
  const [action, setAction] = useState("create_checkout");
  const path = `/v1/developer/snippets?action=${action}&language=${lang}`;
  const query = useApiQuery<{ code: string }>(path);
  const snippet = query.data?.code;
  const [copyResult, setCopyResult] = useState<{ path: string; code: string; outcome: "copied" | "failed" } | null>(null);
  const feedback = copyResult?.path === path && copyResult.code === snippet ? copyResult.outcome : null;

  async function copySnippet() {
    if (!snippet) return;
    try {
      await navigator.clipboard.writeText(snippet);
      setCopyResult({ path, code: snippet, outcome: "copied" });
    } catch {
      setCopyResult({ path, code: snippet, outcome: "failed" });
    }
  }

  return (
    <div>
      <div className="flex-between">
        <h3>Store API examples</h3>
        <button type="button" className="small secondary" disabled={!snippet} onClick={() => void copySnippet()}>
          Copy Code
        </button>
      </div>

      <div className="flex-row" style={{ margin: "1rem 0" }}>
        <label className="choice">Action:
          <select value={action} onChange={(e) => { setAction(e.target.value); setCopyResult(null); }} style={{ width: "auto" }}>
            <option value="create_checkout">Create Checkout Session</option>
            <option value="verify_payment">Verify Payment Status</option>
            <option value="create_refund">Create Refund</option>
            <option value="register_webhook">Register Webhook</option>
          </select>
        </label>

        <label className="choice">Language:
          <select value={lang} onChange={(e) => { setLang(e.target.value); setCopyResult(null); }} style={{ width: "auto" }}>
            <option value="nodejs">Node.js 20+</option>
            <option value="python">Python</option>
          </select>
        </label>
      </div>

      {query.loading && <p role="status">Loading example…</p>}
      {query.error && <div className="notice error" role="alert">
        <p>Could not load this example. {query.error}</p>
        <button type="button" className="small secondary" onClick={query.reload}>Retry</button>
      </div>}
      {snippet && <div className="code-box">{snippet}</div>}
      <p className="small muted" role="status">{feedback === "copied" ? "Code copied."
        : feedback === "failed" ? "Clipboard unavailable. Select and copy the code manually." : null}</p>
    </div>
  );
}

// -------------------------------------------------------------------------------------------------
// 6. WooCommerce Plugin View
// -------------------------------------------------------------------------------------------------
function WooCommerceView({ merchantId }: { merchantId: string }) {
  return (
    <div className="cards" style={{ gridTemplateColumns: "1fr" }}>
      <section className="panel">
        <div className="flex-between">
          <div>
            <h3>Official ELEPAY WooCommerce Payment Gateway</h3>
            <p className="muted">Offer your customers ELEPAY checkout.</p>
          </div>
          <span className="tag active">v1.2.0</span>
        </div>

        <hr style={{ border: "0", borderTop: "1px solid var(--line)", margin: "1rem 0" }} />

        <h4>1. Payment methods</h4>
        <p>Checkout offers only the methods configured for this deployment. External payments require an installed adapter.</p>

        <h4>2. Plugin Installation</h4>
        <p>The plugin is located in <code className="mono">plugins/woocommerce-elepay/</code> in your repository.</p>
        <ol>
          <li>Copy the <code className="mono">plugins/woocommerce-elepay</code> folder into your WordPress site's <code className="mono">/wp-content/plugins/</code> directory.</li>
          <li>In WordPress Admin, navigate to <strong>Plugins &gt; Installed Plugins</strong> and click <strong>Activate</strong> on ELEPAY Payment Gateway.</li>
        </ol>

        <h4>3. WooCommerce Settings Configuration</h4>
        <p>Navigate to <strong>WooCommerce &gt; Settings &gt; Payments &gt; ELEPAY</strong> and enter your credentials:</p>
        <table className="grid">
          <tbody>
            <tr><td><strong>Merchant UUID</strong></td><td className="mono">{merchantId}</td></tr>
            <tr><td><strong>API Base URL</strong></td><td className="mono">{config.apiBaseUrl || window.location.origin}</td></tr>
            <tr><td><strong>Test Mode</strong></td><td>Leave off. Live payments need a live API key.</td></tr>
            <tr><td><strong>Request Signing Secret</strong></td><td>Your HMAC-SHA256 v2 signing secret for outbound API requests.</td></tr>
            <tr><td><strong>Webhook Notification URL</strong></td><td className="mono">&lt;your store address&gt;/wc-api/wc_gateway_elepay</td></tr>
          </tbody>
        </table>

        <h4>4. Security &amp; Compliance Highlights</h4>
        <ul>
          <li><strong>HMAC-SHA256 v2 Request Signing:</strong> All checkout and refund API requests from WooCommerce are signed using canonical v2 format (<code className="mono">X-Elepay-Signature-Version: 2</code>, <code className="mono">X-Elepay-Timestamp</code>, and <code className="mono">X-Elepay-Nonce</code>) with distributed replay protection.</li>
          <li><strong>Cryptographic Webhook Signatures:</strong> Every incoming notification is validated via HMAC-SHA256 signature verification with 300-second timestamp drift protection against replay attacks.</li>
          <li><strong>WooCommerce Blocks:</strong> Full compatibility with modern Gutenberg Cart &amp; Checkout Blocks.</li>
          <li><strong>HPOS Compatible:</strong> Declared compatibility with High-Performance Order Storage (Custom Order Tables).</li>
          <li><strong>One-Click Refunds:</strong> Issue full or partial refunds directly from the WooCommerce Order Management dashboard.</li>
        </ul>
      </section>
    </div>
  );
}
