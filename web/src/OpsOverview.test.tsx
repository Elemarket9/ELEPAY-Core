import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import { activeSweepAccounts, Overview } from "./Ops";
import { useApiQuery } from "./useApiQuery";

vi.mock("./useApiQuery", () => ({ useApiQuery: vi.fn() }));

function renderOverview(railData: object[] | null, railError: string | null, ledgerError: string | null = null) {
  vi.mocked(useApiQuery).mockImplementation((path) => {
    const rails = path === "/v1/ops/rails/open";
    const ledger = path === "/v1/ops/ledger/integrity";
    const error = rails ? railError : ledger ? ledgerError : null;
    const data = rails ? railData : ledger
      ? { accountsWithDrift: 0, unbalancedTransactions: 0, netByCurrency: { GHS: 0 } }
      : { paid_24h: 12345, checkouts_24h: 1 };
    return { data: error ? null : data, error, loading: !error && data === null, reload: vi.fn() };
  });
  return renderToStaticMarkup(<Overview canManageFinance={false} canViewTechnical />);
}

describe("operations overview", () => {
  it("does not report a clear queue while loading or after a failed request", () => {
    const loading = renderOverview(null, null);
    expect(loading).toContain("Loading rail transactions");
    expect(loading).not.toContain("No open or stuck");
    const failed = renderOverview(null, "timeout");
    expect(failed).toContain("Open rail transactions unavailable");
    expect(failed).not.toContain("No open or stuck");
    expect(failed).toContain("Ledger Integrity Verified");
    expect(renderOverview([], null)).toContain("No open or stuck");
  });

  it("keeps successful figures and open payments visible when the ledger check fails", () => {
    const html = renderOverview([{
      id: "tx", rail: "mtn", amount: 500, currency: "GHS", reference: "pending-123", status: "pending",
    }], null, "unavailable");
    expect(html).toContain("123.45");
    expect(html).toContain("pending-123");
    expect(html).toContain("Ledger integrity unavailable");
    expect(html).not.toContain("Ledger Integrity Verified");
  });

  it("limits the operating account choices to active accounts in the selected currency", () => {
    const accounts = [
      { id: "old", status: "inactive", currency: "GHS" },
      { id: "other", status: "active", currency: "USD" },
      { id: "current", status: "active", currency: "GHS" },
    ];
    expect(activeSweepAccounts(accounts, "GHS")).toEqual([accounts[2]]);
    expect(activeSweepAccounts(accounts, "EUR")).toEqual([]);
  });
});
