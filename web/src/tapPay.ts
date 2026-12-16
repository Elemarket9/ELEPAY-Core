/** What the server says is on the till's tag right now (POST /v1/public/tap/{token}). */
export interface TapResult {
  state: "READY" | "WAITING" | "UNAVAILABLE";
  merchant: string;
  reference: string | null;
  /** Given to a signed tap that is waiting; sent back to keep looking, because a signed tap works only once. */
  pass?: string | null;
}

/** The part of a signed tag's address that changes on every tap. Null for a plain tag. */
export function tapProof(search: string): { uid: string; counter: string; mac: string } | null {
  const q = new URLSearchParams(search);
  const uid = q.get("u"), counter = q.get("c"), mac = q.get("m");
  return uid && counter && mac ? { uid, counter, mac } : null;
}

/** How long a phone that tapped early keeps looking for the bill before asking the customer to tap again. */
export const TAP_WAIT_MS = 120_000;
export const TAP_POLL_MS = 2_000;

export interface RememberedPayer { phone: string; network: string }

const PAYER_KEY = "elepay.payer";

type Store = Pick<Storage, "getItem" | "setItem" | "removeItem">;

function store(): Store | null {
  try { return window.localStorage; } catch { return null; }
}

/** The mobile money number this customer chose to keep on this phone, so the next tap needs only a PIN. */
export function readPayer(s: Store | null = store()): RememberedPayer | null {
  try {
    const raw = JSON.parse(s?.getItem(PAYER_KEY) ?? "null") as Partial<RememberedPayer> | null;
    return raw && typeof raw.phone === "string" && raw.phone && typeof raw.network === "string"
      ? { phone: raw.phone, network: raw.network } : null;
  } catch {
    return null;
  }
}

/** Keeps the number only when the customer asked for it; otherwise forgets any number kept before. */
export function savePayer(payer: RememberedPayer | null, s: Store | null = store()): void {
  try {
    if (payer) s?.setItem(PAYER_KEY, JSON.stringify(payer));
    else s?.removeItem(PAYER_KEY);
  } catch { /* private browsing: nothing is kept */ }
}

/** A signed-in wallet customer pays from the wallet; everyone else starts on mobile money, which needs no account. */
export function tapMethod(methods: { method: string }[], signedIn: boolean): string {
  const offered = methods.map((m) => m.method);
  const order = signedIn ? ["wallet", "momo"] : ["momo", "ghqr", "card"];
  return order.find((m) => offered.includes(m)) ?? offered[0] ?? "momo";
}

// ---- writing the tag from the merchant dashboard (Web NFC: Chrome on Android) ---------------------------

interface NdefWriter {
  write(message: { records: { recordType: "url"; data: string }[] }, options?: { signal?: AbortSignal }): Promise<void>;
  makeReadOnly?(options?: { signal?: AbortSignal }): Promise<void>;
}

function ndefReader(): (new () => NdefWriter) | null {
  return (globalThis as { NDEFReader?: new () => NdefWriter }).NDEFReader ?? null;
}

export function canWriteTags(): boolean {
  return ndefReader() !== null;
}

/**
 * Writes the till's address to the tag held against this phone. Locking is permanent, and stops anyone from
 * rewriting the tag to send customers to a different page.
 */
export async function writeTag(url: string, lock: boolean, signal?: AbortSignal): Promise<{ locked: boolean }> {
  const Reader = ndefReader();
  if (!Reader) throw new Error("This phone or browser cannot write NFC tags. Use Chrome on an Android phone.");
  if (!/^https?:\/\//.test(url)) throw new Error("The tag address is not valid.");
  const ndef = new Reader();
  await ndef.write({ records: [{ recordType: "url", data: url }] }, { signal });
  if (!lock) return { locked: false };
  if (!ndef.makeReadOnly) return { locked: false };
  await ndef.makeReadOnly({ signal });
  return { locked: true };
}
