import { describe, expect, it } from "vitest";
import { buildConfig, resolveApiUrl } from "./config";

describe("web config", () => {
  it("provides sensible defaults when no VITE_* env vars are set", () => {
    const cfg = buildConfig({ PROD: false });
    expect(cfg.apiBaseUrl).toBe("");
    expect(cfg.apiTimeoutMs).toBe(20_000);
    expect(cfg.oidcIssuer).toBeUndefined();
    expect(cfg.oidcClientId).toBeUndefined();
    expect(cfg.oidcCallbackPath).toBe("/app/callback");
    expect(cfg.devAuthEnabled).toBe(true);
    expect(cfg.defaultCurrency).toBe("GHS");
    expect(cfg.brandName).toBe("ELEPAY Core");
    expect(cfg.brandRegionTag).toBe("");
    expect(cfg.defaultCurrencySymbol).toBe("GH₵");
    expect(cfg.defaultLocale).toBe("en-GH");
    expect(cfg.defaultTimezone).toBe("Africa/Accra");
    expect(cfg.phoneCountryCode).toBe("233");
    expect(cfg.phoneNationalLength).toBe(9);
    expect(cfg.defaultTaxPercent).toBe("0");
    expect(cfg.checkoutPollIntervalMs).toBe(4_000);
    expect(cfg.posPollIntervalMs).toBe(3_000);
    expect(cfg.merchantOrdersPollIntervalMs).toBe(10_000);
    expect(cfg.walletOperationsLimit).toBe(200);
    expect(cfg.merchantOrdersPageSize).toBe(50);
    expect(cfg.opsRevenueSweepsLimit).toBe(20);
    expect(cfg.opsMmlExportDays).toBe(30);
    expect(cfg.opsMmlExportLimit).toBe(5_000);
  });

  it("applies VITE_* overrides cleanly", () => {
    const cfg = buildConfig({
      PROD: false,
      VITE_API_BASE_URL: "https://api.pilot.elepay.example/",
      VITE_API_TIMEOUT_MS: "15000",
      VITE_OIDC_ISSUER: "https://id.elepay.example",
      VITE_OIDC_CLIENT_ID: "elepay-web",
      VITE_DEFAULT_CURRENCY: "usd",
      VITE_DEFAULT_CURRENCY_SYMBOL: "$",
      VITE_DEFAULT_LOCALE: "en-US",
      VITE_DEFAULT_TIMEZONE: "UTC",
      VITE_PHONE_COUNTRY_CODE: "+1",
      VITE_BRAND_NAME: "Custom merchant portal",
      VITE_BRAND_REGION_TAG: "GH",
      VITE_PHONE_NATIONAL_LENGTH: "10",
      VITE_DEFAULT_TAX_PERCENT: "12.5",
      VITE_CHECKOUT_POLL_INTERVAL_MS: "5000",
      VITE_POS_POLL_INTERVAL_MS: "2500",
      VITE_MERCHANT_ORDERS_PAGE_SIZE: "25",
      VITE_SUPPORT_EMAIL: "support@elepay.example",
    });
    expect(cfg.apiBaseUrl).toBe("https://api.pilot.elepay.example");
    expect(cfg.apiTimeoutMs).toBe(15_000);
    expect(cfg.oidcIssuer).toBe("https://id.elepay.example");
    expect(cfg.oidcClientId).toBe("elepay-web");
    expect(cfg.defaultCurrency).toBe("USD");
    expect(cfg.defaultCurrencySymbol).toBe("$");
    expect(cfg.defaultLocale).toBe("en-US");
    expect(cfg.defaultTimezone).toBe("UTC");
    expect(cfg.phoneCountryCode).toBe("1");
    expect(cfg.brandName).toBe("Custom merchant portal");
    expect(cfg.brandRegionTag).toBe("GH");
    expect(cfg.phoneNationalLength).toBe(10);
    expect(cfg.defaultTaxPercent).toBe("12.5");
    expect(cfg.checkoutPollIntervalMs).toBe(5_000);
    expect(cfg.posPollIntervalMs).toBe(2_500);
    expect(cfg.merchantOrdersPageSize).toBe(25);
    expect(cfg.supportEmail).toBe("support@elepay.example");
  });

  it("strictly disables dev auth and rejects localhost API base URLs in PROD builds", () => {
    const cfgLocalhost = buildConfig({
      PROD: true,
      VITE_ENABLE_DEV_AUTH: "true",
      VITE_API_BASE_URL: "http://localhost:8080",
    });
    expect(cfgLocalhost.devAuthEnabled).toBe(false);
    expect(cfgLocalhost.apiBaseUrl).toBe("");

    const cfgLoopback = buildConfig({
      PROD: true,
      VITE_API_BASE_URL: "http://127.0.0.1:8080",
    });
    expect(cfgLoopback.apiBaseUrl).toBe("");

    const cfgProdApi = buildConfig({
      PROD: true,
      VITE_API_BASE_URL: "https://api.elepay.example",
    });
    expect(cfgProdApi.devAuthEnabled).toBe(false);
    expect(cfgProdApi.apiBaseUrl).toBe("https://api.elepay.example");
  });

  it("resolves API URLs against baseUrl without double slashes", () => {
    expect(resolveApiUrl("/v1/auth/me", "")).toBe("/v1/auth/me");
    expect(resolveApiUrl("/v1/auth/me", "https://api.elepay.example")).toBe("https://api.elepay.example/v1/auth/me");
    expect(resolveApiUrl("v1/auth/me", "https://api.elepay.example")).toBe("https://api.elepay.example/v1/auth/me");
    expect(resolveApiUrl("https://other.example/x", "https://api.elepay.example")).toBe("https://other.example/x");
  });
});
