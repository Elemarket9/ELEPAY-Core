import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import { activityAmount, activityCounterparty, ExportStatements, walletActivityAvailable, walletBalanceDisplay } from "./Wallet";

vi.mock("./config", async (original) => {
  const actual = await original<typeof import("./config")>();
  return { ...actual, config: { ...actual.config, defaultCurrency: "USD", defaultCurrencySymbol: "US$", walletOperationsLimit: 2 } };
});

const account = { code: "test-wallet", bucket: "available", balance: 1234, currency: "GHS" };
const transactions = [
  { reference: "test-1", kind: "topup", amount: 100, status: "completed", counterparty: null, createdAt: "2026-11-01T00:00:00Z" },
  { reference: "test-2", kind: "topup", amount: 100, status: "completed", counterparty: null, createdAt: "2026-11-02T00:00:00Z" },
];

describe("wallet history and balance accuracy", () => {
  it("shows outgoing payments and transfers as debits, without flipping incoming amounts", () => {
    expect(activityAmount({ kind: "payment", amount: 500 })).toBe(-500);
    expect(activityAmount({ kind: "transfer_out", amount: -500 })).toBe(-500);
    expect(activityAmount({ kind: "transfer_in", amount: 500 })).toBe(500);
    expect(activityCounterparty({ kind: "transfer_in", counterparty: null })).toBe("Counterparty not recorded");
    expect(activityCounterparty({ kind: "transfer_out", counterparty: "Test merchant" })).toBe("Test merchant");
  });
  it("formats the balance using the account currency rather than the UI default", () => {
    expect(walletBalanceDisplay([account], "available", false, false)).toBe("GH₵12.34");
  });
  it("does not present a stale balance after wallet loading fails", () => {
    expect(walletBalanceDisplay([account], "available", false, true)).toBe("Unavailable");
  });
  it("does not enable exports for failed or disabled wallet reads", () => {
    expect(walletActivityAvailable(false, null, "wallet unavailable", false)).toBe(false);
    expect(walletActivityAvailable(false, null, null, true)).toBe(false);
    expect(walletActivityAvailable(false, "history unavailable", null, false)).toBe(false);
    expect(walletActivityAvailable(false, null, null, false)).toBe(true);
  });
  it("states the actual loaded record count and does not claim the export is bank-grade", () => {
    const html = renderToStaticMarkup(<ExportStatements operations={transactions} />);
    expect(html).toContain("2 loaded operations");
    expect(html).toContain("Older history may be omitted");
    expect(html).not.toContain("bank-grade");
  });
});
