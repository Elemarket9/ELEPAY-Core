import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import { Payouts } from "./Merchant";
import { useApiQuery } from "./useApiQuery";

vi.mock("./useApiQuery", () => ({ useApiQuery: vi.fn() }));

function renderPayouts(data: object[] | null, error: string | null, destinationError: string | null = null, canManage = false) {
  vi.mocked(useApiQuery).mockImplementation((path) => {
    const payout = path === "/v1/merchants/test-merchant/payouts";
    return { data: payout ? data : destinationError ? null : [], error: payout ? error : destinationError,
      loading: payout && data === null && error === null, reload: vi.fn() };
  });
  return renderToStaticMarkup(<Payouts id="test-merchant" canManage={canManage} />);
}

describe("merchant payout history", () => {
  it("does not show an empty result when payout history is still loading", () => {
    const html = renderPayouts(null, null);
    expect(html).toContain("Loading payout history");
    expect(html).not.toContain("No payouts recorded yet");
  });
  it("reports a failed read instead of an empty history and permits refresh", () => {
    const html = renderPayouts(null, "timeout");
    expect(html).toContain("Payout history unavailable");
    expect(html).toContain("Refresh payouts");
    expect(html).not.toContain("No payouts recorded yet");
  });
  it("keeps recorded payouts visible even if settlement destinations fail", () => {
    const html = renderPayouts([{ reference: "test-payout", amount: 500, status: "succeeded", clientReference: "test-client", failureReason: null }], null, "unavailable");
    expect(html).toContain("test-payout");
    expect(html).toContain("Settlement destinations unavailable");
    expect(html).not.toContain("No payouts recorded yet");
  });
  it("only shows destination registration to merchant managers", () => {
    expect(renderPayouts([], null, null, false)).not.toContain("Add a payout destination");
    expect(renderPayouts([], null, null, true)).toContain("Add a payout destination");
  });
  it("only shows destination registration to merchant managers", () => {
    expect(renderPayouts([], null, null, false)).not.toContain("Add a payout destination");
    expect(renderPayouts([], null, null, true)).toContain("Add a payout destination");
  });
  it("only shows the empty state for a successful empty read", () => {
    expect(renderPayouts([], null)).toContain("No payouts recorded yet");
  });
});
