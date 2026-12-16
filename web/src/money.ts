import { config } from "./config";

/** Formats integer minor units without floating point. */
export function formatMoney(minor: number, currency = config.defaultCurrency): string {
  const negative = minor < 0;
  const abs = Math.abs(Math.trunc(minor));
  const major = Math.floor(abs / 100).toLocaleString(config.defaultLocale);
  const cents = String(abs % 100).padStart(2, "0");
  const symbol =
    currency === config.defaultCurrency
      ? config.defaultCurrencySymbol
      : currency === "GHS"
        ? "GH₵"
        : currency === "USD"
          ? "US$"
          : currency + " ";
  return `${negative ? "-" : ""}${symbol}${major}.${cents}`;
}

/** Parses a user-entered currency amount ("12", "12.5", "12.50") into minor units, or null if invalid. */
export function parseMoney(input: string): number | null {
  const trimmed = input.trim();
  // Validate grouping before removing commas so "12,50" cannot turn into "1250".
  if (!/^(?:\d{1,9}|\d{1,3}(?:,\d{3}){1,2})(?:\.\d{1,2})?$/.test(trimmed)) return null;
  const [whole, frac = ""] = trimmed.replace(/,/g, "").split(".");
  return Number(whole) * 100 + Number(frac.padEnd(2, "0"));
}

/** Normalizes a local/international phone number to <countryCode><nationalDigits>, matching the server's rule. */
export function normalizeGhanaPhone(input: string): string | null {
  let digits = input.replace(/\D/g, "");
  const prefix = config.phoneCountryCode;
  const natLen = config.phoneNationalLength;
  if (digits.startsWith("0") && digits.length === natLen + 1) digits = prefix + digits.slice(1);
  return new RegExp(`^${prefix}\\d{${natLen}}$`).test(digits) ? digits : null;
}
