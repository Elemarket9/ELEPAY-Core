import { useState } from "react";
import { api, ApiError } from "./api";

type Checkpoint = {
  id: string; lastEntryId: number; lastEntryHash: string; entries: number; createdAt: string; keyId: string;
  algorithm: string; signatureVersion: number; signature: string | null;
  ed25519Signature: string | null; mldsa65Signature: string | null;
};
type Check = { id: string; lastEntryId: number; signatureVersion: number; keyTrusted: boolean; signatureValid: boolean; chainMatches: boolean };
type Report = { valid: boolean; entriesVerified: number; chainHead: string | null; failure: string | null; checkpoints: Check[] };
type PublicKeys = { current: string; keys: { key_id: string; fingerprint: string | null }[] };
type Operation = "verify" | "latest" | "create" | "keys";

export function auditIntegrityLabel(report: Report) {
  if (!report.valid || report.checkpoints.some((c) => !c.keyTrusted || !c.signatureValid || !c.chainMatches)) {
    return "Audit integrity check failed";
  }
  if (!report.checkpoints.length) return report.entriesVerified ? "No signed checkpoint verified" : "No audit entries yet";
  return "Audit integrity verified";
}

function downloadJson(data: unknown, name: string) {
  const href = URL.createObjectURL(new Blob([JSON.stringify(data, null, 2) + "\n"], { type: "application/json" }));
  const anchor = document.createElement("a");
  anchor.href = href;
  anchor.download = name;
  document.body.append(anchor);
  anchor.click();
  anchor.remove();
  window.setTimeout(() => URL.revokeObjectURL(href), 1000);
}

export function AuditIntegrityPanel({ canCreate }: { canCreate: boolean }) {
  const [busy, setBusy] = useState<Operation | null>(null);
  const [report, setReport] = useState<Report | null>(null);
  const [checkpoint, setCheckpoint] = useState<Checkpoint | null>(null);
  const [keys, setKeys] = useState<PublicKeys | null>(null);
  const [note, setNote] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);

  async function run(operation: Operation) {
    if (busy || (operation === "create" && !canCreate)) return;
    setBusy(operation);
    setNote(null);
    setError(null);
    if (operation === "verify" || operation === "create") setReport(null);
    if (operation === "latest" || operation === "create") setCheckpoint(null);
    if (operation === "keys") setKeys(null);
    try {
      if (operation === "verify") setReport(await api<Report>("/v1/ops/audit/verify", { timeoutMs: 60_000 }));
      if (operation === "latest") setCheckpoint(await api<Checkpoint>("/v1/ops/audit/checkpoints/latest"));
      if (operation === "create") {
        setCheckpoint(await api<Checkpoint>("/v1/ops/audit/checkpoints", { method: "POST" }));
        setNote("Checkpoint created. Run verification to check its signature and the audit chain.");
      }
      if (operation === "keys") setKeys(await api<PublicKeys>("/v1/public/integrity/keys", { anonymous: true }));
    } catch (e) {
      if (e instanceof ApiError && operation === "latest" && e.status === 404) {
        setNote("No signed checkpoint is available.");
      } else if (e instanceof ApiError && operation === "create" && e.status === 409) {
        setNote("No new audit entries to checkpoint.");
      } else {
        setError(e instanceof Error ? e.message : "The audit request failed.");
      }
    } finally {
      setBusy(null);
    }
  }

  const canDownload = checkpoint && Number.isSafeInteger(checkpoint.lastEntryId) && Number.isSafeInteger(checkpoint.entries);
  return (
    <section className="card" aria-busy={Boolean(busy)}>
      <h2>Audit integrity</h2>
      <p className="small muted">Check the audit chain and its signed checkpoints. Keep checkpoints and an independently pinned key fingerprint outside this system.</p>
      <div className="flex-row" style={{ flexWrap: "wrap", gap: "0.5rem" }}>
        <button type="button" disabled={Boolean(busy)} onClick={() => void run("verify")}>{busy === "verify" ? "Verifying…" : "Verify audit chain"}</button>
        <button type="button" className="secondary" disabled={Boolean(busy)} onClick={() => void run("latest")}>Load latest checkpoint</button>
        {canCreate && <button type="button" className="secondary" disabled={Boolean(busy)} onClick={() => void run("create")}>Create checkpoint</button>}
        <button type="button" className="secondary" disabled={Boolean(busy)} onClick={() => void run("keys")}>Load public keys</button>
      </div>
      {error && <p className="notice error" role="alert">{error}</p>}
      {note && <p className="notice" role="status">{note}</p>}
      {report && (
        <section aria-live="polite">
          <h3>{auditIntegrityLabel(report)}</h3>
          <p>{report.entriesVerified} entries checked · {report.checkpoints.length} signed checkpoints checked</p>
          {report.failure && <p className="notice error">{report.failure}</p>}
        </section>
      )}
      {checkpoint && (
        <section>
          <h3>Signed checkpoint</h3>
          <p>Entry {checkpoint.lastEntryId} · {checkpoint.algorithm} · {new Date(checkpoint.createdAt).toLocaleString()}</p>
          <p className="small mono">Key {checkpoint.keyId}</p>
          {canDownload
            ? <button type="button" className="secondary" onClick={() => downloadJson(checkpoint, "elepay-audit-checkpoint.json")}>Download signed checkpoint</button>
            : <p className="notice">Use the API to export this checkpoint without losing numeric precision.</p>}
        </section>
      )}
      {keys && (
        <section>
          <h3>Published signing keys</h3>
          <p className="small muted">Compare these fingerprints against a trusted copy. A key displayed here is not an independent trust record.</p>
          <ul>{keys.keys.map((key) => <li key={key.key_id} className="mono" style={{ overflowWrap: "anywhere" }}>
            {key.key_id}{key.key_id === keys.current ? " (current)" : ""}: {key.fingerprint ?? "Fingerprint unavailable"}
          </li>)}</ul>
          <button type="button" className="secondary" onClick={() => downloadJson(keys, "elepay-audit-public-keys.json")}>Download public keys</button>
        </section>
      )}
    </section>
  );
}
