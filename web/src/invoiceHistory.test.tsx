import { describe, expect, it, vi } from "vitest";
import { renderToStaticMarkup } from "react-dom/server";
import { InvoicesAndQuotes } from "./MerchantTools";
import { useApiQuery } from "./useApiQuery";

vi.mock("./useApiQuery", () => ({ useApiQuery: vi.fn() }));

function renderDocs(invoices: object[] | null, quotes: object[] | null, invoiceError: string | null = null, quoteError: string | null = null) {
  vi.mocked(useApiQuery).mockImplementation((path) => {
    const inv = path?.includes("/invoices/");
    const data = inv ? invoices : quotes;
    const error = inv ? invoiceError : quoteError;
    return { data, error, loading: data === null && error === null, reload: vi.fn() };
  });
  return renderToStaticMarkup(<InvoicesAndQuotes merchantId="test-merchant" />);
}
const invoice = { id: "test-invoice", invoiceNumber: "INV-TEST", customerName: "Test customer", dueDate: "2026-11-02", issueDate: "2026-11-01", currency: "USD", totalPesewas: 1250, paidAmountPesewas: 250, status: "ISSUED" };
const quote = { id: "test-quote", quoteNumber: "QTE-TEST", customerName: "Test customer", expiryDate: "2026-11-02", issueDate: "2026-11-01", totalPesewas: 1250, convertedInvoiceId: null };
describe("invoice and quote history", () => {
  it("does not show a false empty history while loading or after failure", () => {
    const loading = renderDocs(null, null);
    expect(loading).toContain("Loading invoices");
    expect(loading).not.toContain("No invoices yet");
    const failed = renderDocs(null, null, "timeout", "timeout");
    expect(failed).toContain("Invoices unavailable");
    expect(failed).toContain("Quotes unavailable");
    expect(failed).not.toContain("No invoices yet");
    expect(failed).not.toContain("No quotes yet");
  });
  it("formats the invoice using its returned currency", () => {
    const html = renderDocs([invoice], []);
    expect(html).toContain("INV-TEST");
    expect(html).toContain("US$12.50");
    expect(html).toContain("US$2.50");
  });
  it.each(["DECLINED", "EXPIRED"])("does not offer to convert a %s quote", (status) => {
    const html = renderDocs([], [{ ...quote, status }]);
    expect(html).toContain("QTE-TEST");
    expect(html).not.toContain("Turn into invoice");
  });
  it("preserves conversion for an eligible quote", () => {
    expect(renderDocs([], [{ ...quote, status: "DRAFT" }])).toContain("Turn into invoice");
  });
});
