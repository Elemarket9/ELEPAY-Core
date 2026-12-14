import { defaultCurrencySymbolFor, getMobileConfig } from "./config";

/** Formats integer minor units (pesewas) without floating point arithmetic. */
export function formatMoney(minor: number, currency?: string): string {
  const cfg = getMobileConfig();
  const code = (currency ?? cfg.currencyCode).trim().toUpperCase();
  const negative = minor < 0;
  const abs = Math.abs(Math.trunc(minor));
  const whole = Math.floor(abs / 100);
  const formattedWhole = String(whole).replace(/\B(?=(\d{3})+(?!\d))/g, ",");
  const cents = String(abs % 100).padStart(2, "0");
  const symbol = code === cfg.currencyCode ? cfg.currencySymbol : defaultCurrencySymbolFor(code);
  return `${negative ? "-" : ""}${symbol}${formattedWhole}.${cents}`;
}

/** Parses a user-entered cedi amount ("12", "12.5", "12.50") into pesewas, or null if invalid. */
export function parseMoney(input: string): number | null {
  const raw = input.trim();
  // Only remove commas from unambiguous thousands groups.
  const trimmed = /^\d{1,3}(,\d{3})+(\.\d{1,2})?$/.test(raw)
    ? raw.replace(/,/g, "")
    : raw;
  if (!/^\d{1,9}(\.\d{1,2})?$/.test(trimmed)) return null;
  const [whole, frac = ""] = trimmed.split(".");
  return Number(whole) * 100 + Number(frac.padEnd(2, "0"));
}

/** Normalizes a phone number to <countryCode><nationalNumber> using configured country prefix rules. */
export function normalizePhone(input: string, countryCode?: string, nationalLength?: number): string | null {
  const cfg = getMobileConfig();
  const cc = (countryCode ?? cfg.phoneCountryCode).replace(/\D/g, "");
  const natLen = nationalLength ?? cfg.phoneNationalLength;
  let digits = input.replace(/\D/g, "");
  if (digits.startsWith("0") && digits.length === natLen + 1) {
    digits = cc + digits.slice(1);
  }
  const pattern = new RegExp(`^${cc}[1-9]\\d{${natLen - 1}}$`);
  return pattern.test(digits) ? digits : null;
}

/** Normalizes a Ghana phone number to 233XXXXXXXXX (or configured country prefix), matching the ELEPAY server rule. */
export function normalizeGhanaPhone(input: string): string | null {
  return normalizePhone(input);
}
