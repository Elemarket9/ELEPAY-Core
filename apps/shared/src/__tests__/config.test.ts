import { afterEach, describe, expect, it } from "vitest";
import {
  defaultServerUrl,
  formatMoney,
  getMobileConfig,
  isDevSignInEnabled,
  kdsBackoff,
  normalizeGhanaPhone,
  normalizePhone,
  parseHeldCartPayload,
  posOfflineBackoff,
  resolveMobileConfig,
  setExpoExtra,
} from "../index";

afterEach(() => {
  setExpoExtra(null);
});

describe("mobile config externalization", () => {
  it("provides safe defaults and never defaults apiUrl to localhost", () => {
    const cfg = resolveMobileConfig({}, {});
    expect(cfg.apiUrl).toBe("");
    expect(cfg.devApiUrl).toBe("");
    expect(cfg.devApiPort).toBe(8080);
    expect(cfg.apiTimeoutMs).toBe(20_000);
    expect(cfg.allowDevSignIn).toBeNull();
    expect(cfg.kdsPollIntervalMs).toBe(3_000);
    expect(cfg.kdsMaxBackoffMs).toBe(20_000);
    expect(cfg.kdsKeepFinishedMs).toBe(120_000);
    expect(cfg.kdsWarnMinutes).toBe(10);
    expect(cfg.kdsCriticalMinutes).toBe(15);
    expect(cfg.posSyncBackoffBaseMs).toBe(5_000);
    expect(cfg.posSyncBackoffMaxMs).toBe(30_000);
    expect(cfg.posSyncInitialDelayMs).toBe(1_500);
    expect(cfg.posOfflineMaxHistory).toBe(50);
    expect(cfg.tenderPollIntervalMs).toBe(3_000);
    expect(cfg.tenderPollMaxMs).toBe(300_000);
    expect(cfg.ordersPollIntervalMs).toBe(10_000);
    expect(cfg.ordersAgeTickMs).toBe(15_000);
    expect(cfg.ordersPageSize).toBe(30);
    expect(cfg.waiterPollIntervalMs).toBe(5_000);
    expect(cfg.currencyCode).toBe("GHS");
    expect(cfg.currencySymbol).toBe("GH₵");
    expect(cfg.phoneCountryCode).toBe("233");
    expect(cfg.phoneNationalLength).toBe(9);
    expect(cfg.defaultTaxPercent).toBe("0");
    expect(cfg.locale).toBe("en-GH");
    expect(cfg.timeZone).toBe("Africa/Accra");
  });

  it("prefers EXPO_PUBLIC_* env vars over Expo extra and validates numeric/tax bounds", () => {
    const cfg = resolveMobileConfig(
      {
        EXPO_PUBLIC_ELEPAY_API_URL: "https://pilot.elepay.example///",
        EXPO_PUBLIC_ELEPAY_API_TIMEOUT_MS: "15000",
        EXPO_PUBLIC_ELEPAY_CURRENCY_CODE: "usd",
        EXPO_PUBLIC_ELEPAY_DEFAULT_TAX_PERCENT: "12.5",
        EXPO_PUBLIC_ELEPAY_KDS_WARN_MINUTES: "12",
        EXPO_PUBLIC_ELEPAY_KDS_CRITICAL_MINUTES: "5", // invalid (<= warn), auto-adjusted
      },
      {
        apiUrl: "https://extra.elepay.example",
        apiTimeoutMs: 9000,
        waiterPollIntervalMs: 8000,
        locale: "en-US",
        timeZone: "UTC",
      },
    );
    expect(cfg.apiUrl).toBe("https://pilot.elepay.example");
    expect(cfg.apiTimeoutMs).toBe(15_000);
    expect(cfg.waiterPollIntervalMs).toBe(8_000);
    expect(cfg.currencyCode).toBe("USD");
    expect(cfg.currencySymbol).toBe("US$");
    expect(cfg.defaultTaxPercent).toBe("12.5");
    expect(cfg.kdsWarnMinutes).toBe(12);
    expect(cfg.kdsCriticalMinutes).toBe(17);
    expect(cfg.locale).toBe("en-US");
    expect(cfg.timeZone).toBe("UTC");

    const invalid = resolveMobileConfig(
      {
        EXPO_PUBLIC_ELEPAY_API_TIMEOUT_MS: "-5",
        EXPO_PUBLIC_ELEPAY_DEFAULT_TAX_PERCENT: "999",
      },
      {},
    );
    expect(invalid.apiTimeoutMs).toBe(20_000);
    expect(invalid.defaultTaxPercent).toBe("0");
  });

  it("propagates Expo extra overrides into serverUrl, money, phone, backoff, tax, and dev-signin helpers", () => {
    setExpoExtra({
      apiUrl: "https://pilot-api.example.com/",
      devApiPort: 9090,
      currencyCode: "KES",
      currencySymbol: "KSh",
      phoneCountryCode: "254",
      phoneNationalLength: 9,
      kdsPollIntervalMs: 4_000,
      kdsMaxBackoffMs: 12_000,
      posSyncBackoffBaseMs: 2_000,
      posSyncBackoffMaxMs: 6_000,
      defaultTaxPercent: "15",
      allowDevSignIn: false,
    });

    expect(getMobileConfig().apiUrl).toBe("https://pilot-api.example.com");
    expect(defaultServerUrl("android", false)).toBe("https://pilot-api.example.com");
    expect(defaultServerUrl("android", true, "")).toBe("http://10.0.2.2:9090");
    expect(formatMoney(1250)).toBe("KSh12.50");
    expect(formatMoney(1250, "EUR")).toBe("EUR 12.50");
    expect(normalizePhone("0712345678")).toBe("254712345678");
    expect(normalizeGhanaPhone("0712345678")).toBe("254712345678");
    expect(kdsBackoff(0)).toBe(4_000);
    expect(kdsBackoff(2)).toBe(12_000);
    expect(posOfflineBackoff(0)).toBe(2_000);
    expect(posOfflineBackoff(2)).toBe(6_000);
    expect(isDevSignInEnabled(true)).toBe(false);
    expect(isDevSignInEnabled(false)).toBe(false);

    const parsed = parseHeldCartPayload(JSON.stringify({ items: [] }));
    expect(parsed?.taxPercent).toBe("15");
  });

  it("gates dev sign-in to __DEV__ by default", () => {
    expect(isDevSignInEnabled(false)).toBe(false);
    expect(isDevSignInEnabled(true)).toBe(true);
  });

  it("expoConfig.cjs applies env-driven bundle/package/scheme/projectId and extra overrides", async () => {
    const { createRequire } = await import("node:module");
    const req = createRequire(import.meta.url);
    const mod = req("../../expoConfig.cjs") as {
      withElepayEnvConfig: (
        config: Record<string, unknown>,
        env?: Record<string, string | undefined>,
      ) => {
        scheme?: string;
        ios: { bundleIdentifier: string };
        android: { package: string };
        extra: { eas?: { projectId?: string }; apiUrl?: string; apiTimeoutMs?: string };
      };
    };
    const result = mod.withElepayEnvConfig(
      {
        name: "ELEPAY Restaurant POS",
        slug: "elepay-restaurant-pos",
        ios: { supportsTablet: true, bundleIdentifier: "gh.elepay.pos" },
        android: { package: "gh.elepay.pos" },
      },
      {
        IOS_BUNDLE_IDENTIFIER: "gh.elepay.pos.pilot",
        ANDROID_PACKAGE: "gh.elepay.pos.pilot",
        APP_SCHEME: "elepay-pos",
        EAS_PROJECT_ID: "proj-123",
        EXPO_PUBLIC_ELEPAY_API_URL: "https://pilot.elepay.example",
        EXPO_PUBLIC_ELEPAY_API_TIMEOUT_MS: "25000",
      },
    );
    expect(result.scheme).toBe("elepay-pos");
    expect(result.ios.bundleIdentifier).toBe("gh.elepay.pos.pilot");
    expect(result.android.package).toBe("gh.elepay.pos.pilot");
    expect(result.extra.eas?.projectId).toBe("proj-123");
    expect(result.extra.apiUrl).toBe("https://pilot.elepay.example");
    expect(result.extra.apiTimeoutMs).toBe("25000");
  });
});
