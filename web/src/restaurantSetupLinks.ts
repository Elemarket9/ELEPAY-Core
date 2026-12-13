const INVITE_PATTERN = /^[A-Za-z0-9_-]{43}$/;
const CODE = /^\d{6}$/;

export function waiterInviteToken(fragment: string): string | null {
  const value = new URLSearchParams(fragment.replace(/^#/, "")).get("invite");
  return value && INVITE_PATTERN.test(value) ? value : null;
}

export function waiterInviteLink(origin: string, token: string): string {
  if (!INVITE_PATTERN.test(token)) throw new Error("Invalid waiter invitation");
  return new URL("/merchant/waiter-invite#invite=" + token, origin).href;
}

export function kitchenPairingLink(origin: string, merchantCode: string, code: string): string {
  if (!CODE.test(merchantCode) || !CODE.test(code)) throw new Error("Invalid kitchen pairing codes");
  return new URL("/kitchen#merchant=" + merchantCode + "&pair=" + code, origin).href;
}

export function readKitchenPairing(fragment: string): {merchantCode: string; code: string} | null {
  const fields = new URLSearchParams(fragment.replace(/^#/, ""));
  const merchantCode = fields.get("merchant") ?? "", code = fields.get("pair") ?? "";
  return CODE.test(merchantCode) && CODE.test(code) ? {merchantCode, code} : null;
}

export const waiterInviteSessionKey = "elepay.pendingWaiterInvite";

export function captureWaiterInvite() {
  if (window.location.pathname !== "/merchant/waiter-invite" || !window.location.hash) return;
  const token = waiterInviteToken(window.location.hash);
  try {
    if (token) sessionStorage.setItem(waiterInviteSessionKey, token);
    else sessionStorage.removeItem(waiterInviteSessionKey);
    window.history.replaceState(null, "", window.location.pathname);
  } catch { /* If storage is blocked, leave the link available in this tab. */ }
}
