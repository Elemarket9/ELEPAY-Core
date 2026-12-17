/**
 * Centralized runtime configuration for the ELEPAY Web Frontend.
 *
 * Every externalized value reads from `import.meta.env.VITE_*` with safe defaults.
 * Production builds (`import.meta.env.PROD === true`) strictly disable dev/sandbox
 * auth shortcuts and reject accidental localhost/loopback API base URLs.
 */

export interface WebConfig {
  // API & Networking
  apiBaseUrl: string;
  apiTimeoutMs: number;

  // Auth & OIDC
  oidcIssuer: string | undefined;
  oidcClientId: string | undefined;
  oidcScope: string;
  oidcCallbackPath: string;
  devAuthEnabled: boolean;
  /** Test API keys work only on a separate test server; the live platform refuses them. */
  testKeysEnabled: boolean;
  authChallengeDefaultExpirySec: number;

  // Regional, Currency & Phone
  defaultCurrency: string;
  defaultCurrencySymbol: string;
  defaultLocale: string;
  defaultTimezone: string;
  phoneCountryCode: string;
  phoneNationalLength: number;
  defaultTaxPercent: string;

  // Brand & Support
  brandName: string;
  brandRegionTag: string;
  supportEmail: string;
  supportUrl: string;

  // Polling & UI Timers (ms)
  checkoutPollIntervalMs: number;
  posPollIntervalMs: number;
  merchantOrdersPollIntervalMs: number;
  merchantClockTickMs: number;
  kdsBackoffBaseMs: number;
  kdsBackoffMaxMs: number;
  kdsKeepFinishedMs: number;
  kdsWarningMinutes: number;
  kdsCriticalMinutes: number;
  kdsFreshHighlightMs: number;
  kdsNoticeDismissMs: number;

  // Pagination & Export Limits
  walletOperationsLimit: number;
  merchantOrdersPageSize: number;
  opsRevenueSweepsLimit: number;
  opsMmlExportDays: number;
  opsMmlExportLimit: number;
}

type EnvRecord = Record<string, string | boolean | undefined>;

function envStr(env: EnvRecord, key: string, fallback: string): string {
  const raw = env[key];
  if (typeof raw !== "string") return fallback;
  const trimmed = raw.trim();
  return trimmed.length > 0 ? trimmed : fallback;
}

function envOptionalStr(env: EnvRecord, key: string): string | undefined {
  const raw = env[key];
  if (typeof raw !== "string") return undefined;
  const trimmed = raw.trim();
  return trimmed.length > 0 ? trimmed : undefined;
}

function envPositiveInt(env: EnvRecord, key: string, fallback: number): number {
  const raw = env[key];
  if (typeof raw !== "string") return fallback;
  const parsed = Number.parseInt(raw.trim(), 10);
  return Number.isFinite(parsed) && parsed > 0 ? parsed : fallback;
}

function envBool(env: EnvRecord, key: string, fallback: boolean): boolean {
  const raw = env[key];
  if (typeof raw === "boolean") return raw;
  if (typeof raw !== "string") return fallback;
  const lower = raw.trim().toLowerCase();
  if (lower === "true" || lower === "1" || lower === "yes") return true;
  if (lower === "false" || lower === "0" || lower === "no") return false;
  return fallback;
}

function isLocalhostUrl(url: string): boolean {
  try {
    const parsed = new URL(url);
    const host = parsed.hostname.toLowerCase();
    return host === "localhost" || host === "127.0.0.1" || host === "::1" || host === "[::1]";
  } catch {
    return false;
  }
}

function sanitizeApiBaseUrl(raw: string, isProd: boolean): string {
  const trimmed = raw.trim().replace(/\/+$/, "");
  if (!trimmed) return "";
  if (isProd && isLocalhostUrl(trimmed)) {
    return "";
  }
  return trimmed;
}

export function buildConfig(env: EnvRecord): WebConfig {
  const isProd = env.PROD === true || env.PROD === "true";
  const rawApiBase = envStr(env, "VITE_API_BASE_URL", "");
  const defaultTaxRaw = envStr(env, "VITE_DEFAULT_TAX_PERCENT", "0");
  const parsedTax = Number(defaultTaxRaw);
  const defaultTaxPercent = Number.isFinite(parsedTax) && parsedTax >= 0 && parsedTax <= 100 ? defaultTaxRaw : "0";

  return {
    apiBaseUrl: sanitizeApiBaseUrl(rawApiBase, isProd),
    apiTimeoutMs: envPositiveInt(env, "VITE_API_TIMEOUT_MS", 20_000),

    oidcIssuer: envOptionalStr(env, "VITE_OIDC_ISSUER"),
    oidcClientId: envOptionalStr(env, "VITE_OIDC_CLIENT_ID"),
    oidcScope: envStr(env, "VITE_OIDC_SCOPE", "openid profile email phone"),
    oidcCallbackPath: envStr(env, "VITE_OIDC_CALLBACK_PATH", "/app/callback"),
    // Never allow dev token login shortcuts in production builds.
    devAuthEnabled: isProd ? false : envBool(env, "VITE_ENABLE_DEV_AUTH", true),
    testKeysEnabled: envBool(env, "VITE_TEST_KEYS_ENABLED", !isProd),
    authChallengeDefaultExpirySec: envPositiveInt(env, "VITE_AUTH_CHALLENGE_EXPIRY_SEC", 600),

    defaultCurrency: envStr(env, "VITE_DEFAULT_CURRENCY", "GHS").toUpperCase(),
    defaultCurrencySymbol: envStr(env, "VITE_DEFAULT_CURRENCY_SYMBOL", "GH₵"),
    defaultLocale: envStr(env, "VITE_DEFAULT_LOCALE", "en-GH"),
    defaultTimezone: envStr(env, "VITE_DEFAULT_TIMEZONE", "Africa/Accra"),
    phoneCountryCode: envStr(env, "VITE_PHONE_COUNTRY_CODE", "233").replace(/\D/g, "") || "233",
    phoneNationalLength: envPositiveInt(env, "VITE_PHONE_NATIONAL_LENGTH", 9),
    defaultTaxPercent,

    brandName: envStr(env, "VITE_BRAND_NAME", "ELEPAY Core"),
    brandRegionTag: envStr(env, "VITE_BRAND_REGION_TAG", ""),
    supportEmail: envStr(env, "VITE_SUPPORT_EMAIL", ""),
    supportUrl: envStr(env, "VITE_SUPPORT_URL", ""),

    checkoutPollIntervalMs: envPositiveInt(env, "VITE_CHECKOUT_POLL_INTERVAL_MS", 4_000),
    posPollIntervalMs: envPositiveInt(env, "VITE_POS_POLL_INTERVAL_MS", 3_000),
    merchantOrdersPollIntervalMs: envPositiveInt(env, "VITE_MERCHANT_ORDERS_POLL_INTERVAL_MS", 10_000),
    merchantClockTickMs: envPositiveInt(env, "VITE_MERCHANT_CLOCK_TICK_MS", 15_000),
    kdsBackoffBaseMs: envPositiveInt(env, "VITE_KDS_BACKOFF_BASE_MS", 3_000),
    kdsBackoffMaxMs: envPositiveInt(env, "VITE_KDS_BACKOFF_MAX_MS", 20_000),
    kdsKeepFinishedMs: envPositiveInt(env, "VITE_KDS_KEEP_FINISHED_MS", 2 * 60 * 1000),
    kdsWarningMinutes: envPositiveInt(env, "VITE_KDS_WARNING_MINUTES", 10),
    kdsCriticalMinutes: envPositiveInt(env, "VITE_KDS_CRITICAL_MINUTES", 15),
    kdsFreshHighlightMs: envPositiveInt(env, "VITE_KDS_FRESH_HIGHLIGHT_MS", 8_000),
    kdsNoticeDismissMs: envPositiveInt(env, "VITE_KDS_NOTICE_DISMISS_MS", 6_000),

    walletOperationsLimit: envPositiveInt(env, "VITE_WALLET_OPERATIONS_LIMIT", 200),
    merchantOrdersPageSize: envPositiveInt(env, "VITE_MERCHANT_ORDERS_PAGE_SIZE", 50),
    opsRevenueSweepsLimit: envPositiveInt(env, "VITE_OPS_REVENUE_SWEEPS_LIMIT", 20),
    opsMmlExportDays: envPositiveInt(env, "VITE_OPS_MML_EXPORT_DAYS", 30),
    opsMmlExportLimit: envPositiveInt(env, "VITE_OPS_MML_EXPORT_LIMIT", 5_000),
  };
}

export const config: WebConfig = buildConfig(import.meta.env as unknown as EnvRecord);

/** Resolves an API path against `config.apiBaseUrl` (defaults to same-origin relative paths). */
export function resolveApiUrl(path: string, baseUrl: string = config.apiBaseUrl): string {
  if (!baseUrl || /^https?:\/\//i.test(path)) return path;
  const normalizedPath = path.startsWith("/") ? path : `/${path}`;
  return `${baseUrl}${normalizedPath}`;
}
