import { describe, expect, it } from "vitest";
import { formatMoney, normalizeGhanaPhone, parseMoney } from "./money";

describe("money", () => {
  it("formats pesewas exactly", () => {
    expect(formatMoney(15000)).toBe("GH₵150.00");
    expect(formatMoney(5)).toBe("GH₵0.05");
    expect(formatMoney(4096, "USD")).toBe("US$40.96");
  });
  it("parses cedi input without floating point", () => {
    expect(parseMoney("80")).toBe(8000);
    expect(parseMoney("0.1")).toBe(10);
    expect(parseMoney("19.99")).toBe(1999);
    expect(parseMoney("1.999")).toBeNull();
    expect(parseMoney("abc")).toBeNull();
  });
  it("allows thousands separators only in groups of three before the decimal", () => {
    expect(parseMoney(" 1,234.50 ")).toBe(123450);
    expect(parseMoney("999,999,999.99")).toBe(99999999999);
    for (const input of ["12,50", ",10", "50,", "1,,234", "1,23,456", "1.2,5", "1,000,000,000"]) {
      expect(parseMoney(input)).toBeNull();
    }
  });
  it("treats local and +233 forms as the same number", () => {
    expect(normalizeGhanaPhone("024 123 4567")).toBe("233241234567");
    expect(normalizeGhanaPhone("+233 24 123 4567")).toBe("233241234567");
    expect(normalizeGhanaPhone("12345")).toBeNull();
  });
});
