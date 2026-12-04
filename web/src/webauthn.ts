/**
 * Browser side of FIDO2 / WebAuthn security keys. The server sends options as JSON with base64url strings
 * (what Yubico's toCredentialsCreateJson / toCredentialsGetJson produce); the browser API needs ArrayBuffers,
 * and the server expects the credential back as JSON with base64url strings.
 */

export function webAuthnSupported(): boolean {
  return typeof window !== "undefined"
    && typeof window.PublicKeyCredential !== "undefined"
    && typeof navigator.credentials?.create === "function";
}

export function base64UrlToBuffer(value: string): ArrayBuffer {
  const base64 = value.replace(/-/g, "+").replace(/_/g, "/");
  const padded = base64 + "=".repeat((4 - (base64.length % 4)) % 4);
  const binary = atob(padded);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
  return bytes.buffer;
}

export function bufferToBase64Url(buffer: ArrayBuffer | ArrayBufferView): string {
  const bytes = buffer instanceof ArrayBuffer
    ? new Uint8Array(buffer)
    : new Uint8Array(buffer.buffer, buffer.byteOffset, buffer.byteLength);
  let binary = "";
  for (let i = 0; i < bytes.length; i++) binary += String.fromCharCode(bytes[i]);
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

type JsonDescriptor = { id: string; type: string; transports?: string[] };

function unwrap(optionsJson: string): Record<string, unknown> {
  const parsed = JSON.parse(optionsJson) as Record<string, unknown>;
  return (parsed.publicKey as Record<string, unknown>) ?? parsed;
}

function descriptors(list: unknown): PublicKeyCredentialDescriptor[] | undefined {
  if (!Array.isArray(list)) return undefined;
  return (list as JsonDescriptor[]).map((d) => ({
    type: "public-key",
    id: base64UrlToBuffer(d.id),
    ...(d.transports ? { transports: d.transports as AuthenticatorTransport[] } : {}),
  }));
}

export function toCreationOptions(optionsJson: string): PublicKeyCredentialCreationOptions {
  const pk = unwrap(optionsJson);
  const user = pk.user as { id: string; name: string; displayName: string };
  return {
    ...(pk as unknown as PublicKeyCredentialCreationOptions),
    challenge: base64UrlToBuffer(pk.challenge as string),
    user: { ...user, id: base64UrlToBuffer(user.id) },
    excludeCredentials: descriptors(pk.excludeCredentials),
  };
}

export function toRequestOptions(optionsJson: string): PublicKeyCredentialRequestOptions {
  const pk = unwrap(optionsJson);
  return {
    ...(pk as unknown as PublicKeyCredentialRequestOptions),
    challenge: base64UrlToBuffer(pk.challenge as string),
    allowCredentials: descriptors(pk.allowCredentials),
  };
}

function credentialToJson(credential: PublicKeyCredential): string {
  const response = credential.response as AuthenticatorResponse & Record<string, unknown>;
  const out: Record<string, unknown> = {
    clientDataJSON: bufferToBase64Url(response.clientDataJSON),
  };
  if ("attestationObject" in response) {
    const att = response as unknown as AuthenticatorAttestationResponse;
    out.attestationObject = bufferToBase64Url(att.attestationObject);
    if (typeof att.getTransports === "function") out.transports = att.getTransports();
  } else {
    const asn = response as unknown as AuthenticatorAssertionResponse;
    out.authenticatorData = bufferToBase64Url(asn.authenticatorData);
    out.signature = bufferToBase64Url(asn.signature);
    if (asn.userHandle) out.userHandle = bufferToBase64Url(asn.userHandle);
  }
  return JSON.stringify({
    id: credential.id,
    rawId: bufferToBase64Url(credential.rawId),
    type: credential.type,
    response: out,
    clientExtensionResults: credential.getClientExtensionResults?.() ?? {},
  });
}

function friendly(err: unknown): Error {
  if (err instanceof DOMException) {
    if (err.name === "NotAllowedError") return new Error("The security key request was cancelled or timed out.");
    if (err.name === "InvalidStateError") return new Error("This security key is already registered.");
    if (err.name === "SecurityError") return new Error("Security keys only work on the official ELEPAY address over HTTPS.");
  }
  return err instanceof Error ? err : new Error(String(err));
}

/** Touch the key to register it; returns the credential JSON for the server. */
export async function createCredential(optionsJson: string): Promise<string> {
  if (!webAuthnSupported()) throw new Error("This browser does not support security keys.");
  try {
    const credential = await navigator.credentials.create({ publicKey: toCreationOptions(optionsJson) });
    if (!credential) throw new Error("No credential was created.");
    return credentialToJson(credential as PublicKeyCredential);
  } catch (err) {
    throw friendly(err);
  }
}

/** Touch the key to sign in; returns the assertion JSON for the server. */
export async function getAssertion(optionsJson: string): Promise<string> {
  if (!webAuthnSupported()) throw new Error("This browser does not support security keys.");
  try {
    const credential = await navigator.credentials.get({ publicKey: toRequestOptions(optionsJson) });
    if (!credential) throw new Error("No security key response.");
    return credentialToJson(credential as PublicKeyCredential);
  } catch (err) {
    throw friendly(err);
  }
}
