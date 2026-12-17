import { describe, expect, it, vi } from "vitest";
import { renderToStaticMarkup } from "react-dom/server";
import { EndOfDayReconciliation, type Reconciliation } from "./LaunchViews";
import { useApiQuery } from "../useApiQuery";
import { todayInAccra } from "./reportingHelpers";

vi.mock("../useApiQuery", () => ({ useApiQuery: vi.fn() }));
const date = todayInAccra();
const saved: Reconciliation = {
  id: "test-check", merchantId: "test-merchant", branchId: null, businessDate: date, status: "VARIANCE",
  recordedTotalPesewas: 1000, declaredTotalPesewas: 980, varianceTotalPesewas: -20,
  tolerancePesewas: 10, revision: 2, notes: "Test count", submittedBy: "Test staff", submittedAt: "2026-11-01T00:00:00Z",
  lines: [{ tenderType: "CASH", settlementChannel: "CASH", recordedPesewas: 1000, recordedCount: 1, referencedCount: 0, declaredPesewas: 980, variancePesewas: -20 }],
};

function renderEndOfDay(report: object | null, error: string | null, history: object[] | null = [], historyError: string | null = null, selected: object[] | null = history, selectedError: string | null = historyError) {
  vi.mocked(useApiQuery).mockImplementation((path) => {
    const daily = path?.includes("/reports/daily");
    const hist = path?.includes("/reconciliations");
    const exactDay = hist && path?.includes("from=");
    const data = daily ? report : exactDay ? selected : hist ? history : [];
    const err = daily ? error : exactDay ? selectedError : hist ? historyError : null;
    return { data, error: err, loading: data === null && err === null, reload: vi.fn() };
  });
  return renderToStaticMarkup(<EndOfDayReconciliation merchantId="test-merchant" />);
}
describe("end-of-day statement accuracy", () => {
  it("does not display zero recorded takings while the report is loading", () => {
    const html = renderEndOfDay(null, null);
    expect(html).toContain("Loading recorded takings");
    expect(html).not.toContain("recorded GH₵0.00");
    expect(html).toMatch(/<button[^>]*disabled[^>]*>Save end of day/);
  });
  it("reports unavailable takings instead of a zero report", () => {
    const html = renderEndOfDay(null, "timeout");
    expect(html).toContain("Recorded takings unavailable");
    expect(html).not.toContain("recorded GH₵0.00");
  });
  it("does not present empty reconciliation history after a failed read", () => {
    const html = renderEndOfDay({ tenderMix: [] }, null, null, "timeout");
    expect(html).toContain("Reconciliation history unavailable");
    expect(html).not.toContain("No end-of-day checks yet");
  });
  it("loads saved selected-day data independently of the recent history list", () => {
    const html = renderEndOfDay({ branchId: null, tenderMix: [] }, null, [], null, [saved]);
    expect(useApiQuery).toHaveBeenCalledWith(expect.stringContaining(`from=${date}&to=${date}`));
    expect(html).toContain("Update end of day");
    expect(html).toContain('value="9.80"');
  });
  it("uses the server-resolved branch when selecting the saved declaration", () => {
    const html = renderEndOfDay({ branchId: "test-branch", tenderMix: [] }, null, [], null, [{ ...saved, branchId: "test-branch" }]);
    expect(html).toContain("Update end of day");
    expect(html).toContain('value="9.80"');
  });
  it("prefills the actual saved declaration, tolerance and notes when updating", () => {
    const html = renderEndOfDay({ tenderMix: [{ tenderType: "CASH", amountPesewas: 1000, count: 1 }] }, null, [saved]);
    expect(html).toContain("Update end of day");
    expect(html).toContain('value="9.80"');
    expect(html).toContain('value="0.10"');
    expect(html).toContain('value="Test count"');
    expect(html).toContain("recorded GH₵10.00");
  });
});
