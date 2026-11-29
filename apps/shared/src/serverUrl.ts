/**
 * Server URL rules for the ELEPAY mobile apps.
 *
 * Release builds talk to the production API over HTTPS only. The default comes from the build-time
 * EXPO_PUBLIC_ELEPAY_API_URL variable; development builds fall back to the local emulator address.
 */

const LOCAL_HOSTS = new Set(["localhost", "127.0.0.1", "10.0.2.2", "[::1]"]);

/** The server URL a fresh install starts with. */
export function defaultServerUrl(platformOs: string, isDev: boolean, configured?: string | null): string {
  const fromBuild = (configured ?? "").trim();
  if (fromBuild) return fromBuild.replace(/\/+$/, "");
  if (isDev) return platformOs === "android" ? "http://10.0.2.2:8080" : "http://localhost:8080";
  return "";
}

/**
 * Returns a human-readable problem with the server URL, or null when it may be used.
 * Outside development only https:// is accepted, so tokens, PINs and kitchen signing secrets never travel in clear text.
 */
export function serverUrlProblem(raw: string, isDev: boolean): string | null {
  const value = raw.trim();
  if (!value) return "Enter the ELEPAY server URL.";
  let url: URL;
  try {
    url = new URL(value);
  } catch {
    return "Enter a full server URL, for example https://api.example.com";
  }
  if (url.username || url.password) return "The server URL must not contain a username or password.";
  if (url.search || url.hash) return "The server URL must not contain a query string or fragment.";
  if (url.protocol === "https:") return null;
  if (url.protocol === "http:" && isDev && LOCAL_HOSTS.has(url.hostname)) return null;
  return isDev
    ? "Use https://, or http:// only for a local development server."
    : "The server URL must start with https://";
}
