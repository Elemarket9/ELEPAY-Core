import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { InvoiceSheet, invoiceFilename, type InvoiceDocument } from "./InvoicePreview";

const document: InvoiceDocument = {
  merchantName: "Test merchant",
  invoice: { id: "test-id", invoiceNumber: "INV-42", customerName: "<script>alert(1)</script>", issueDate: "2026-12-01", dueDate: "2026-12-31",
    currency: "GHS", subtotalPesewas: "3000", taxPesewas: "280", discountPesewas: "200", totalPesewas: "3080",
    paidAmountPesewas: "500", status: "PARTIALLY_PAID", notes: "Thanks for your purchase." },
  lines: [{ description: "Goods", quantity: 1.5, unitPricePesewas: "2000", taxRateBps: 1000, discountPesewas: "200", totalPesewas: "3080" }],
};

describe("invoice sheet", () => {
  it("renders authoritative line values, escapes customer fields, and shows the recorded balance", () => {
    const html = renderToStaticMarkup(<InvoiceSheet document={document} />);
    expect(html).toContain("Invoice INV-42");
    expect(html).toContain("Goods");
    expect(html).toContain("GHS 30.80");
    expect(html).toContain("GHS 25.80");
    expect(html).toContain("&lt;script&gt;");
    expect(html).not.toContain("<script>");
    expect(html).toContain("not a payment receipt or tax certification");
  });

  it("keeps the final minor unit when amounts exceed Number.MAX_SAFE_INTEGER", () => {
    const html = renderToStaticMarkup(<InvoiceSheet document={{ ...document, invoice: { ...document.invoice,
      totalPesewas: "9007199254740993", paidAmountPesewas: "9007199254740992" } }} />);
    expect(html).toContain("GHS 90,071,992,547,409.93");
    expect(html).toContain("GHS 0.01");
  });

  it("does not display an amount due after the invoice is voided", () => {
    const html = renderToStaticMarkup(<InvoiceSheet document={{ ...document, invoice: { ...document.invoice, status: "VOID" } }} />);
    expect(html).toContain("Do not pay");
    expect(html).not.toContain("Balance due");
  });

  it("uses a local filename instead of interpreting arbitrary invoice numbers as paths", () => {
    expect(invoiceFilename("../../other.txt")).toBe("invoice-______other_txt.html");
  });
});
