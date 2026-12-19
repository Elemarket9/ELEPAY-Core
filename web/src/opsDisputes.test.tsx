import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import { Disputes } from "./Ops";
import { useApiQuery } from "./useApiQuery";

vi.mock("./useApiQuery", () => ({ useApiQuery: vi.fn() }));

function renderQueue(data: object[] | null, loading = false, error: string | null = null) {
  vi.mocked(useApiQuery).mockReturnValue({ data, loading, error, reload: vi.fn() });
  return renderToStaticMarkup(<Disputes canOpen canResolve />);
}

describe("operations dispute queue", () => {
  it("allows reloading a failed read without implying the queue is empty", () => {
    const html = renderQueue(null, false, "connection lost");
    expect(useApiQuery).toHaveBeenCalledWith("/v1/ops/disputes");
    expect(html).toContain("Dispute queue unavailable: connection lost");
    expect(html).toContain('class="small secondary">Refresh disputes');
    expect(html).not.toContain("No open disputes.");
    expect(html).not.toContain("Merchant won");
  });

  it("does not offer decisions while a replacement read is in flight", () => {
    const html = renderQueue(null, true);
    expect(html).toContain("Loading disputes");
    expect(html).not.toContain("No open disputes.");
    expect(html).not.toContain("Customer won");
  });

  it("shows decisions only for loaded rows and describes the returned count", () => {
    const html = renderQueue([{ id: "case-1", checkout: "chk_demo", line: 0, merchant: "Demo", amount: 250, reason: "Test case" }]);
    expect(html).toContain("1 open dispute shown");
    expect(html).toContain("chk_demo");
    expect(html).toContain("Merchant won");
    expect(html).toContain("Customer won");
    expect(renderQueue([])).toContain("No open disputes.");
  });
});
