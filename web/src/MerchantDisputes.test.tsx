import { describe, expect, it, vi } from "vitest";
import { renderToStaticMarkup } from "react-dom/server";
import { MerchantDisputes } from "./MerchantDisputes";
import { useApiQuery } from "./useApiQuery";

vi.mock("./useApiQuery", () => ({ useApiQuery: vi.fn() }));

const row = { id: "d1", checkout: "CK-TEST", line: 0, amount: 3000, reason: "Test reason", status: "open", refund: null as string | null };
const merchantId = "merchant-a";
function render(data: typeof row[] | {error: string} | null, status: "loading" | "error" | "success" = "success") {
  vi.mocked(useApiQuery).mockReturnValue({
    data, loading: status === "loading", error: status === "error" ? "Request failed" : null, reload: vi.fn(),
  });
  return renderToStaticMarkup(<MerchantDisputes merchantId={merchantId} />);
}

describe("merchant disputes", () => {
  it("queries only the current merchant's existing finance endpoint", () => {
    render([row]);
    expect(useApiQuery).toHaveBeenLastCalledWith("/v1/merchants/merchant-a/disputes");
  });

  it("never shows stale rows, or false empty history, while refreshing or after a failure", () => {
    const loading = render([row], "loading");
    expect(loading).toContain("Loading disputes");
    expect(loading).not.toContain("CK-TEST");
    expect(loading).not.toContain("No disputes found");
    const failed = render([row], "error");
    expect(failed).toContain("Disputes unavailable");
    expect(failed).toContain("Refresh disputes");
    expect(failed).not.toContain("CK-TEST");
    expect(failed).not.toContain("No disputes found");
    expect(render(null)).toContain("Disputes unavailable");
    expect(render({ error: "unexpected" })).toContain("Disputes unavailable");
    expect(render([])).toContain("No disputes found");
  });

  it("displays a customer win and its refund reference without claiming completed payment", () => {
    const result = render([{ ...row, status: "customer_won", refund: "RF-TEST" }]);
    expect(result).toContain("Resolved for customer");
    expect(result).toContain("RF-TEST");
    expect(result).toContain("does not mean the money has returned");
    expect(result).toContain("CK-TEST");
  });
});
