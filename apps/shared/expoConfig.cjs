/**
 * Shared Expo app.config.js helper for all ELEPAY mobile apps.
 *
 * Allows environment-driven overrides for bundle/package IDs, deep-link scheme, EAS project ID,
 * and forwards EXPO_PUBLIC_ELEPAY_* operational settings into `expo.extra` so both
 * `process.env.EXPO_PUBLIC_*` and `Constants.expoConfig?.extra` stay in sync.
 */

const EXTRA_ENV_MAP = {
  apiUrl: "EXPO_PUBLIC_ELEPAY_API_URL",
  devApiUrl: "EXPO_PUBLIC_ELEPAY_DEV_API_URL",
  devApiPort: "EXPO_PUBLIC_ELEPAY_DEV_API_PORT",
  apiTimeoutMs: "EXPO_PUBLIC_ELEPAY_API_TIMEOUT_MS",
  allowDevSignIn: "EXPO_PUBLIC_ELEPAY_ALLOW_DEV_SIGNIN",
  kdsPollIntervalMs: "EXPO_PUBLIC_ELEPAY_KDS_POLL_INTERVAL_MS",
  kdsMaxBackoffMs: "EXPO_PUBLIC_ELEPAY_KDS_MAX_BACKOFF_MS",
  kdsKeepFinishedMs: "EXPO_PUBLIC_ELEPAY_KDS_KEEP_FINISHED_MS",
  kdsWarnMinutes: "EXPO_PUBLIC_ELEPAY_KDS_WARN_MINUTES",
  kdsCriticalMinutes: "EXPO_PUBLIC_ELEPAY_KDS_CRITICAL_MINUTES",
  noticeDismissMs: "EXPO_PUBLIC_ELEPAY_NOTICE_DISMISS_MS",
  posSyncBackoffBaseMs: "EXPO_PUBLIC_ELEPAY_POS_SYNC_BACKOFF_BASE_MS",
  posSyncBackoffMaxMs: "EXPO_PUBLIC_ELEPAY_POS_SYNC_BACKOFF_MAX_MS",
  posSyncInitialDelayMs: "EXPO_PUBLIC_ELEPAY_POS_SYNC_INITIAL_DELAY_MS",
  posOfflineMaxHistory: "EXPO_PUBLIC_ELEPAY_POS_OFFLINE_MAX_HISTORY",
  tenderPollIntervalMs: "EXPO_PUBLIC_ELEPAY_TENDER_POLL_INTERVAL_MS",
  tenderPollMaxMs: "EXPO_PUBLIC_ELEPAY_TENDER_POLL_MAX_MS",
  ordersPollIntervalMs: "EXPO_PUBLIC_ELEPAY_ORDERS_POLL_INTERVAL_MS",
  ordersAgeTickMs: "EXPO_PUBLIC_ELEPAY_ORDERS_AGE_TICK_MS",
  ordersPageSize: "EXPO_PUBLIC_ELEPAY_ORDERS_PAGE_SIZE",
  waiterPollIntervalMs: "EXPO_PUBLIC_ELEPAY_WAITER_POLL_INTERVAL_MS",
  currencyCode: "EXPO_PUBLIC_ELEPAY_CURRENCY_CODE",
  currencySymbol: "EXPO_PUBLIC_ELEPAY_CURRENCY_SYMBOL",
  phoneCountryCode: "EXPO_PUBLIC_ELEPAY_PHONE_COUNTRY_CODE",
  phoneNationalLength: "EXPO_PUBLIC_ELEPAY_PHONE_NATIONAL_LENGTH",
  defaultTaxPercent: "EXPO_PUBLIC_ELEPAY_DEFAULT_TAX_PERCENT",
  locale: "EXPO_PUBLIC_ELEPAY_LOCALE",
  timeZone: "EXPO_PUBLIC_ELEPAY_TIMEZONE",
};

function envStr(name, env = process.env) {
  const value = env[name];
  if (typeof value !== "string") return undefined;
  const trimmed = value.trim();
  return trimmed ? trimmed : undefined;
}

function withElepayEnvConfig(config, env = process.env) {
  const iosBundleId = envStr("IOS_BUNDLE_IDENTIFIER", env);
  const androidPackage = envStr("ANDROID_PACKAGE", env);
  const scheme = envStr("APP_SCHEME", env);
  const easProjectId = envStr("EAS_PROJECT_ID", env);

  const extra = { ...(config.extra || {}) };
  for (const [extraKey, envName] of Object.entries(EXTRA_ENV_MAP)) {
    const val = envStr(envName, env);
    if (val !== undefined) {
      extra[extraKey] = val;
    }
  }
  if (easProjectId) {
    extra.eas = { ...(extra.eas || {}), projectId: easProjectId };
  }

  return {
    ...config,
    ...(scheme ? { scheme } : {}),
    ios: {
      ...(config.ios || {}),
      ...(iosBundleId ? { bundleIdentifier: iosBundleId } : {}),
    },
    android: {
      ...(config.android || {}),
      ...(androidPackage ? { package: androidPackage } : {}),
    },
    ...(Object.keys(extra).length > 0 ? { extra } : {}),
  };
}

module.exports = { withElepayEnvConfig, EXTRA_ENV_MAP };
