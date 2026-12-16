/**
 * Central runtime configuration for the ELEPAY mobile apps.
 *
 * Values are read from build-time `process.env.EXPO_PUBLIC_*` variables first, then from
 * Expo's `Constants.expoConfig?.extra` (populated by each app's `app.config.js`), and finally
 * from safe operational defaults. Production builds never default to a localhost API URL.
 */

declare const require: ((id: string) => unknown) | undefined;

export interface MobileConfig {
  /** Production / configured API base URL. Empty string when unset (never localhost in prod). */
  apiUrl: string;
  /** Optional explicit API base URL used only in __DEV__ builds when apiUrl is unset. */
  devApiUrl: string;
  /** Port for the local dev emulator/simulator fallback URL in __DEV__ builds. */
  devApiPort: number;
  /** Default HTTP request timeout in milliseconds. */
  apiTimeoutMs: number;
  /** Whether the dev-only /dev/token sign-in tab is explicitly forced on or off (null = follow __DEV__). */
  allowDevSignIn: boolean | null;

  /** KDS polling interval when healthy (ms). */
  kdsPollIntervalMs: number;
  /** KDS maximum retry backoff when offline/failing (ms). */
  kdsMaxBackoffMs: number;
  /** How long finished (served/cancelled) KDS tickets are kept locally before pruning (ms). */
  kdsKeepFinishedMs: number;
  /** Default KDS ticket warning urgency threshold (minutes). */
  kdsWarnMinutes: number;
  /** Default KDS ticket critical urgency threshold (minutes). */
  kdsCriticalMinutes: number;
  /** Auto-dismiss duration for transient KDS notices (ms). */
  noticeDismissMs: number;

  /** POS offline sync base retry backoff (ms). */
  posSyncBackoffBaseMs: number;
  /** POS offline sync maximum retry backoff (ms). */
  posSyncBackoffMaxMs: number;
  /** Initial delay before starting background offline POS queue replay (ms). */
  posSyncInitialDelayMs: number;
  /** Maximum number of settled offline POS sync records retained locally. */
  posOfflineMaxHistory: number;

  /** POS digital tender (mobile money/GhQR/Card) status polling interval (ms). */
  tenderPollIntervalMs: number;
  /** Maximum time to poll a pending digital tender before prompting manual verification (ms). */
  tenderPollMaxMs: number;

  /** POS live orders screen auto-refresh interval (ms). */
  ordersPollIntervalMs: number;
  /** POS live orders screen age-display tick interval (ms). */
  ordersAgeTickMs: number;
  /** POS live orders page size. */
  ordersPageSize: number;

  /** Waiter app refresh polling interval (ms). */
  waiterPollIntervalMs: number;

  /** Default ISO 4217 currency code (e.g. "GHS"). */
  currencyCode: string;
  /** Default currency display symbol (e.g. "GH₵"). */
  currencySymbol: string;
  /** Default phone country calling code without leading "+" (e.g. "233"). */
  phoneCountryCode: string;
  /** Expected national significant number length after country code (e.g. 9 for Ghana). */
  phoneNationalLength: number;
  /** Default POS tax rate percentage string (e.g. "0"). */
  defaultTaxPercent: string;
  /** Default locale tag for date/time formatting (e.g. "en-GH"). */
  locale: string;
  /** Default IANA time zone for business clock display (e.g. "Africa/Accra"). */
  timeZone: string;
}

type ExtraRecord = Record<string, unknown>;

let expoExtraOverride: ExtraRecord | null = null;

/** Allows apps or tests to explicitly supply `Constants.expoConfig?.extra`. */
export function setExpoExtra(extra: ExtraRecord | null | undefined): void {
  expoExtraOverride = extra ?? null;
}

function readExpoExtra(): ExtraRecord {
  if (expoExtraOverride) return expoExtraOverride;
  const g = globalThis as { __EXPO_CONFIG_EXTRA__?: ExtraRecord };
  if (g.__EXPO_CONFIG_EXTRA__ && typeof g.__EXPO_CONFIG_EXTRA__ === "object") {
    return g.__EXPO_CONFIG_EXTRA__;
  }
  const isReactNative =
    typeof navigator !== "undefined" &&
    (navigator as { product?: string }).product === "ReactNative";
  if (isReactNative && typeof require === "function") {
    try {
      const mod = require("expo-constants") as {
        default?: { expoConfig?: { extra?: ExtraRecord | null } | null };
        expoConfig?: { extra?: ExtraRecord | null } | null;
      };
      const constants = mod?.default ?? mod;
      const extra = constants?.expoConfig?.extra;
      if (extra && typeof extra === "object") return extra;
    } catch {
      // expo-constants unavailable in this runtime; fall back to env/defaults.
    }
  }
  return {};
}

function readEnvSnapshot(): Record<string, string | undefined> {
  if (typeof process === "undefined" || !process.env) return {};
  // Explicit static property reads so Metro / Expo Babel can inline EXPO_PUBLIC_* at build time.
  return {
    EXPO_PUBLIC_ELEPAY_API_URL: process.env.EXPO_PUBLIC_ELEPAY_API_URL,
    EXPO_PUBLIC_ELEPAY_DEV_API_URL: process.env.EXPO_PUBLIC_ELEPAY_DEV_API_URL,
    EXPO_PUBLIC_ELEPAY_DEV_API_PORT: process.env.EXPO_PUBLIC_ELEPAY_DEV_API_PORT,
    EXPO_PUBLIC_ELEPAY_API_TIMEOUT_MS: process.env.EXPO_PUBLIC_ELEPAY_API_TIMEOUT_MS,
    EXPO_PUBLIC_ELEPAY_ALLOW_DEV_SIGNIN: process.env.EXPO_PUBLIC_ELEPAY_ALLOW_DEV_SIGNIN,
    EXPO_PUBLIC_ELEPAY_KDS_POLL_INTERVAL_MS: process.env.EXPO_PUBLIC_ELEPAY_KDS_POLL_INTERVAL_MS,
    EXPO_PUBLIC_ELEPAY_KDS_MAX_BACKOFF_MS: process.env.EXPO_PUBLIC_ELEPAY_KDS_MAX_BACKOFF_MS,
    EXPO_PUBLIC_ELEPAY_KDS_KEEP_FINISHED_MS: process.env.EXPO_PUBLIC_ELEPAY_KDS_KEEP_FINISHED_MS,
    EXPO_PUBLIC_ELEPAY_KDS_WARN_MINUTES: process.env.EXPO_PUBLIC_ELEPAY_KDS_WARN_MINUTES,
    EXPO_PUBLIC_ELEPAY_KDS_CRITICAL_MINUTES: process.env.EXPO_PUBLIC_ELEPAY_KDS_CRITICAL_MINUTES,
    EXPO_PUBLIC_ELEPAY_NOTICE_DISMISS_MS: process.env.EXPO_PUBLIC_ELEPAY_NOTICE_DISMISS_MS,
    EXPO_PUBLIC_ELEPAY_POS_SYNC_BACKOFF_BASE_MS: process.env.EXPO_PUBLIC_ELEPAY_POS_SYNC_BACKOFF_BASE_MS,
    EXPO_PUBLIC_ELEPAY_POS_SYNC_BACKOFF_MAX_MS: process.env.EXPO_PUBLIC_ELEPAY_POS_SYNC_BACKOFF_MAX_MS,
    EXPO_PUBLIC_ELEPAY_POS_SYNC_INITIAL_DELAY_MS: process.env.EXPO_PUBLIC_ELEPAY_POS_SYNC_INITIAL_DELAY_MS,
    EXPO_PUBLIC_ELEPAY_POS_OFFLINE_MAX_HISTORY: process.env.EXPO_PUBLIC_ELEPAY_POS_OFFLINE_MAX_HISTORY,
    EXPO_PUBLIC_ELEPAY_TENDER_POLL_INTERVAL_MS: process.env.EXPO_PUBLIC_ELEPAY_TENDER_POLL_INTERVAL_MS,
    EXPO_PUBLIC_ELEPAY_TENDER_POLL_MAX_MS: process.env.EXPO_PUBLIC_ELEPAY_TENDER_POLL_MAX_MS,
    EXPO_PUBLIC_ELEPAY_ORDERS_POLL_INTERVAL_MS: process.env.EXPO_PUBLIC_ELEPAY_ORDERS_POLL_INTERVAL_MS,
    EXPO_PUBLIC_ELEPAY_ORDERS_AGE_TICK_MS: process.env.EXPO_PUBLIC_ELEPAY_ORDERS_AGE_TICK_MS,
    EXPO_PUBLIC_ELEPAY_ORDERS_PAGE_SIZE: process.env.EXPO_PUBLIC_ELEPAY_ORDERS_PAGE_SIZE,
    EXPO_PUBLIC_ELEPAY_WAITER_POLL_INTERVAL_MS: process.env.EXPO_PUBLIC_ELEPAY_WAITER_POLL_INTERVAL_MS,
    EXPO_PUBLIC_ELEPAY_CURRENCY_CODE: process.env.EXPO_PUBLIC_ELEPAY_CURRENCY_CODE,
    EXPO_PUBLIC_ELEPAY_CURRENCY_SYMBOL: process.env.EXPO_PUBLIC_ELEPAY_CURRENCY_SYMBOL,
    EXPO_PUBLIC_ELEPAY_PHONE_COUNTRY_CODE: process.env.EXPO_PUBLIC_ELEPAY_PHONE_COUNTRY_CODE,
    EXPO_PUBLIC_ELEPAY_PHONE_NATIONAL_LENGTH: process.env.EXPO_PUBLIC_ELEPAY_PHONE_NATIONAL_LENGTH,
    EXPO_PUBLIC_ELEPAY_DEFAULT_TAX_PERCENT: process.env.EXPO_PUBLIC_ELEPAY_DEFAULT_TAX_PERCENT,
    EXPO_PUBLIC_ELEPAY_LOCALE: process.env.EXPO_PUBLIC_ELEPAY_LOCALE,
    EXPO_PUBLIC_ELEPAY_TIMEZONE: process.env.EXPO_PUBLIC_ELEPAY_TIMEZONE,
  };
}

function pickRaw(
  env: Record<string, string | undefined>,
  extra: ExtraRecord,
  envKey: string,
  extraKey: string,
): unknown {
  const fromEnv = env[envKey];
  if (fromEnv !== undefined && String(fromEnv).trim() !== "") return fromEnv;
  const fromExtra = extra[extraKey];
  if (fromExtra !== undefined && fromExtra !== null && String(fromExtra).trim() !== "") return fromExtra;
  return undefined;
}

function readString(
  env: Record<string, string | undefined>,
  extra: ExtraRecord,
  envKey: string,
  extraKey: string,
  fallback: string,
): string {
  const raw = pickRaw(env, extra, envKey, extraKey);
  if (raw === undefined) return fallback;
  const trimmed = String(raw).trim();
  return trimmed || fallback;
}

function readPositiveInt(
  env: Record<string, string | undefined>,
  extra: ExtraRecord,
  envKey: string,
  extraKey: string,
  fallback: number,
  min = 1,
): number {
  const raw = pickRaw(env, extra, envKey, extraKey);
  if (raw === undefined) return fallback;
  const parsed = Number(raw);
  if (!Number.isFinite(parsed) || parsed < min) return fallback;
  return Math.floor(parsed);
}

function readOptionalBool(
  env: Record<string, string | undefined>,
  extra: ExtraRecord,
  envKey: string,
  extraKey: string,
): boolean | null {
  const raw = pickRaw(env, extra, envKey, extraKey);
  if (raw === undefined) return null;
  if (typeof raw === "boolean") return raw;
  const norm = String(raw).trim().toLowerCase();
  if (norm === "true" || norm === "1" || norm === "yes") return true;
  if (norm === "false" || norm === "0" || norm === "no") return false;
  return null;
}

export function defaultCurrencySymbolFor(currencyCode: string): string {
  const upper = currencyCode.trim().toUpperCase();
  if (upper === "GHS") return "GH₵";
  if (upper === "USD") return "US$";
  return `${upper} `;
}

/**
 * Resolves the full mobile configuration from env vars and Expo `extra`, with safe defaults.
 * Accepts optional `env` and `extra` overrides for deterministic unit tests.
 */
export function resolveMobileConfig(
  env: Record<string, string | undefined> = readEnvSnapshot(),
  extra: ExtraRecord = readExpoExtra(),
): MobileConfig {
  const apiUrl = readString(env, extra, "EXPO_PUBLIC_ELEPAY_API_URL", "apiUrl", "").replace(/\/+$/, "");
  const devApiUrl = readString(env, extra, "EXPO_PUBLIC_ELEPAY_DEV_API_URL", "devApiUrl", "").replace(/\/+$/, "");
  const devApiPort = readPositiveInt(env, extra, "EXPO_PUBLIC_ELEPAY_DEV_API_PORT", "devApiPort", 8080, 1);

  const currencyCode = readString(env, extra, "EXPO_PUBLIC_ELEPAY_CURRENCY_CODE", "currencyCode", "GHS").toUpperCase();
  const currencySymbol = readString(
    env,
    extra,
    "EXPO_PUBLIC_ELEPAY_CURRENCY_SYMBOL",
    "currencySymbol",
    defaultCurrencySymbolFor(currencyCode),
  );

  const kdsWarnMinutes = readPositiveInt(env, extra, "EXPO_PUBLIC_ELEPAY_KDS_WARN_MINUTES", "kdsWarnMinutes", 10, 1);
  const rawCritMinutes = readPositiveInt(
    env,
    extra,
    "EXPO_PUBLIC_ELEPAY_KDS_CRITICAL_MINUTES",
    "kdsCriticalMinutes",
    15,
    1,
  );
  const kdsCriticalMinutes = rawCritMinutes > kdsWarnMinutes ? rawCritMinutes : kdsWarnMinutes + 5;

  const kdsPollIntervalMs = readPositiveInt(
    env,
    extra,
    "EXPO_PUBLIC_ELEPAY_KDS_POLL_INTERVAL_MS",
    "kdsPollIntervalMs",
    3_000,
    500,
  );
  const rawKdsMaxBackoff = readPositiveInt(
    env,
    extra,
    "EXPO_PUBLIC_ELEPAY_KDS_MAX_BACKOFF_MS",
    "kdsMaxBackoffMs",
    20_000,
    1_000,
  );

  const posSyncBackoffBaseMs = readPositiveInt(
    env,
    extra,
    "EXPO_PUBLIC_ELEPAY_POS_SYNC_BACKOFF_BASE_MS",
    "posSyncBackoffBaseMs",
    5_000,
    500,
  );
  const rawPosMaxBackoff = readPositiveInt(
    env,
    extra,
    "EXPO_PUBLIC_ELEPAY_POS_SYNC_BACKOFF_MAX_MS",
    "posSyncBackoffMaxMs",
    30_000,
    1_000,
  );

  const rawTax = readString(env, extra, "EXPO_PUBLIC_ELEPAY_DEFAULT_TAX_PERCENT", "defaultTaxPercent", "0");
  const taxNum = Number(rawTax);
  const defaultTaxPercent = Number.isFinite(taxNum) && taxNum >= 0 && taxNum <= 100 ? rawTax : "0";

  const phoneCountryCode = readString(
    env,
    extra,
    "EXPO_PUBLIC_ELEPAY_PHONE_COUNTRY_CODE",
    "phoneCountryCode",
    "233",
  ).replace(/\D/g, "") || "233";

  return {
    apiUrl,
    devApiUrl,
    devApiPort,
    apiTimeoutMs: readPositiveInt(env, extra, "EXPO_PUBLIC_ELEPAY_API_TIMEOUT_MS", "apiTimeoutMs", 20_000, 1_000),
    allowDevSignIn: readOptionalBool(env, extra, "EXPO_PUBLIC_ELEPAY_ALLOW_DEV_SIGNIN", "allowDevSignIn"),

    kdsPollIntervalMs,
    kdsMaxBackoffMs: Math.max(kdsPollIntervalMs, rawKdsMaxBackoff),
    kdsKeepFinishedMs: readPositiveInt(
      env,
      extra,
      "EXPO_PUBLIC_ELEPAY_KDS_KEEP_FINISHED_MS",
      "kdsKeepFinishedMs",
      2 * 60 * 1000,
      1_000,
    ),
    kdsWarnMinutes,
    kdsCriticalMinutes,
    noticeDismissMs: readPositiveInt(env, extra, "EXPO_PUBLIC_ELEPAY_NOTICE_DISMISS_MS", "noticeDismissMs", 6_000, 1_000),

    posSyncBackoffBaseMs,
    posSyncBackoffMaxMs: Math.max(posSyncBackoffBaseMs, rawPosMaxBackoff),
    posSyncInitialDelayMs: readPositiveInt(
      env,
      extra,
      "EXPO_PUBLIC_ELEPAY_POS_SYNC_INITIAL_DELAY_MS",
      "posSyncInitialDelayMs",
      1_500,
      100,
    ),
    posOfflineMaxHistory: readPositiveInt(
      env,
      extra,
      "EXPO_PUBLIC_ELEPAY_POS_OFFLINE_MAX_HISTORY",
      "posOfflineMaxHistory",
      50,
      1,
    ),

    tenderPollIntervalMs: readPositiveInt(
      env,
      extra,
      "EXPO_PUBLIC_ELEPAY_TENDER_POLL_INTERVAL_MS",
      "tenderPollIntervalMs",
      3_000,
      500,
    ),
    tenderPollMaxMs: readPositiveInt(
      env,
      extra,
      "EXPO_PUBLIC_ELEPAY_TENDER_POLL_MAX_MS",
      "tenderPollMaxMs",
      5 * 60 * 1000,
      5_000,
    ),

    ordersPollIntervalMs: readPositiveInt(
      env,
      extra,
      "EXPO_PUBLIC_ELEPAY_ORDERS_POLL_INTERVAL_MS",
      "ordersPollIntervalMs",
      10_000,
      1_000,
    ),
    ordersAgeTickMs: readPositiveInt(
      env,
      extra,
      "EXPO_PUBLIC_ELEPAY_ORDERS_AGE_TICK_MS",
      "ordersAgeTickMs",
      15_000,
      1_000,
    ),
    ordersPageSize: readPositiveInt(env, extra, "EXPO_PUBLIC_ELEPAY_ORDERS_PAGE_SIZE", "ordersPageSize", 30, 1),

    waiterPollIntervalMs: readPositiveInt(
      env,
      extra,
      "EXPO_PUBLIC_ELEPAY_WAITER_POLL_INTERVAL_MS",
      "waiterPollIntervalMs",
      5_000,
      1_000,
    ),

    currencyCode,
    currencySymbol,
    phoneCountryCode,
    phoneNationalLength: readPositiveInt(
      env,
      extra,
      "EXPO_PUBLIC_ELEPAY_PHONE_NATIONAL_LENGTH",
      "phoneNationalLength",
      9,
      6,
    ),
    defaultTaxPercent,
    locale: readString(env, extra, "EXPO_PUBLIC_ELEPAY_LOCALE", "locale", "en-GH"),
    timeZone: readString(env, extra, "EXPO_PUBLIC_ELEPAY_TIMEZONE", "timeZone", "Africa/Accra"),
  };
}

/** Returns the current mobile configuration resolved from env and Expo extra. */
export function getMobileConfig(): MobileConfig {
  return resolveMobileConfig();
}

/** Whether the dev-only /dev/token sign-in mode should be exposed in the UI. */
export function isDevSignInEnabled(isDev: boolean, config: MobileConfig = getMobileConfig()): boolean {
  return config.allowDevSignIn ?? isDev;
}
