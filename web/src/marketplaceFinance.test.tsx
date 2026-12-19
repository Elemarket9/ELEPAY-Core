import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { allocationCheck, filterSubaccounts, formatRecordedAmount, MarketplaceFinance, marketplaceFinanceScope, type Allocation } from "./MarketplaceFinance";

describe("Marketplace Finance", () => {
  it("offers its own navigation without POS, payroll or Developer controls", () => {
    const item = { id: "market-one", tradingName: "Example Market", role: "finance", status: "active" };
    const screen = renderToStaticMarkup(<MarketplaceFinance marketplace={item} workspaces={[item]} onSwitch={() => {}} />);
    expect(screen).toContain("Marketplace Finance");
    expect(screen).toContain("Read-only");
    for (const section of ["Subaccounts", "Split transactions", "Settlements", "Payouts", "Refunds", "Reconciliation"]) {
      expect(screen).toContain(section);
    }
    for (const section of ["POS Register", "Restaurant &amp; KDS", "Payroll", "Developer"]) expect(screen).not.toContain(section);
  });

  it("uses only the selected marketplace routes and encodes lookup input", () => {
    const scope = marketplaceFinanceScope("market-one");
    expect(scope.seller("vendor:123")).toBe("/v1/merchants/market-one/seller-directory/vendor%3A123");
    expect(scope.checkout("EP-ORDER")).toBe("/v1/merchants/market-one/checkouts/EP-ORDER");
    expect(scope.payouts).toBe("/v1/merchants/market-one/payouts?limit=100");
    expect(scope.settlements).toBe("/v1/merchants/market-one/settlements");
    expect(scope.refunds).toBe("/v1/merchants/market-one/refunds");
  });

  it("labels a subtotal check accurately without comparing fees, payouts, or customer total", () => {
    const line = (amount: number) => ({ amount }) as Allocation;
    expect(allocationCheck({ subtotal: 12000, lines: [line(6000), line(4000), line(2000)] })).toBe("matches");
    expect(allocationCheck({ subtotal: 12000, lines: [line(6000), line(2000)] })).toBe("review");
    expect(allocationCheck({ subtotal: 0, lines: [] })).toBe("unavailable");
    expect(allocationCheck({ subtotal: 12000, lines: [line(11999.9)] })).toBe("unavailable");
  });

  it("uses the recorded currency for settlements and checkout amounts instead of assuming cedis", () => {
    expect(formatRecordedAmount(9_500, "USD")).toBe("US$95.00");
    expect(formatRecordedAmount(9_500, "GHS")).toBe("GH₵95.00");
    expect(formatRecordedAmount(9_500, null)).toBe("Currency unavailable");
    expect(formatRecordedAmount(9_500, "unknown")).toBe("Currency unavailable");
  });

  it("filters only the returned linked accounts by name, ID or status", () => {
    const rows = [{ merchantId: "one", tradingName: "Green Shop", kind: "merchant", status: "active" },
      { merchantId: "two", tradingName: "Gold Shop", kind: "merchant", status: "invited" }];
    expect(filterSubaccounts(rows, " GREEN ")).toEqual([rows[0]]);
    expect(filterSubaccounts(rows, "invited")).toEqual([rows[1]]);
    expect(filterSubaccounts(rows, "missing")).toEqual([]);
  });
});
