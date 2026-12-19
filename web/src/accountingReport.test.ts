import { describe, expect, it } from "vitest";
import { accountingReportPaths } from "./MerchantTools";

describe("merchant accounting reports", () => {
  it("keys all reports to the selected merchant and dates", () => {
    expect(accountingReportPaths("merchant", "2026-12-01", "2026-12-19")).toEqual({
      pl: "/v1/accounting/merchant/merchant/profit-and-loss?from=2026-12-01&to=2026-12-19",
      bs: "/v1/accounting/merchant/merchant/balance-sheet?asOf=2026-12-19",
      tb: "/v1/accounting/merchant/merchant/trial-balance?asOf=2026-12-19",
      sales: "/v1/merchants/merchant/transactions/summary?from=2026-12-01&to=2026-12-19",
    });
  });

  it("does not request reports on a missing or inverted range", () => {
    expect(accountingReportPaths("m", "", "2026-12-19")).toBeNull();
    expect(accountingReportPaths("m", "2026-12-01", "")).toBeNull();
    expect(accountingReportPaths("m", "2026-12-20", "2026-12-19")).toBeNull();
  });
});
