import { useEffect, useRef, useState } from "react";
import { createPortal } from "react-dom";
import { config } from "./config";
import { useApiQuery } from "./useApiQuery";
import "./invoice-preview.css";

export interface InvoiceDocument {
  merchantName: string;
  invoice: {
    id: string;
    invoiceNumber: string;
    customerName: string;
    issueDate: string;
    dueDate: string;
    currency: string;
    subtotalPesewas: string;
    taxPesewas: string;
    discountPesewas: string;
    totalPesewas: string;
    paidAmountPesewas: string;
    status: string;
    notes: string | null;
  };
  lines: {
    description: string;
    quantity: number;
    unitPricePesewas: string;
    taxRateBps: number;
    discountPesewas: string;
    totalPesewas: string;
  }[];
}

export function formatInvoiceMoney(value: string | bigint, currency: string): string {
  const minor = BigInt(value);
  const unsigned = minor < 0n ? -minor : minor;
  return `${minor < 0n ? "-" : ""}${currency} ${(unsigned / 100n).toLocaleString(config.defaultLocale)}.${String(unsigned % 100n).padStart(2, "0")}`;
}

export function InvoiceSheet({ document }: { document: InvoiceDocument }) {
  const { invoice: i, lines } = document;
  const money = (amount: string | bigint) => formatInvoiceMoney(amount, i.currency);
  const remaining = BigInt(i.totalPesewas) - BigInt(i.paidAmountPesewas);
  const status = i.status.toUpperCase();
  const statusLabel = status.replaceAll("_", " ").toLowerCase();

  return <article className="invoice-sheet" aria-label={`Invoice ${i.invoiceNumber}`}>
    <header>
      <p>{document.merchantName}</p>
      <h2>Invoice {i.invoiceNumber}</h2>
      <p className="invoice-status">Status: {statusLabel}</p>
    </header>
    <dl>
      <dt>Bill to</dt><dd>{i.customerName}</dd>
      <dt>Issued</dt><dd><time dateTime={i.issueDate}>{i.issueDate}</time></dd>
      <dt>Due date</dt><dd><time dateTime={i.dueDate}>{i.dueDate}</time></dd>
      <dt>Currency</dt><dd>{i.currency}</dd>
    </dl>
    <div className="invoice-lines">
      <table>
        <thead><tr><th scope="col">Description</th><th scope="col">Quantity</th><th scope="col">Unit price</th>
          <th scope="col">Discount</th><th scope="col">Tax rate</th><th scope="col">Total</th></tr></thead>
        <tbody>{lines.map((item, index) => <tr key={index}>
          <td>{item.description}</td><td>{item.quantity}</td><td>{money(item.unitPricePesewas)}</td>
          <td>{money(item.discountPesewas)}</td><td>{item.taxRateBps / 100}%</td><td>{money(item.totalPesewas)}</td>
        </tr>)}</tbody>
      </table>
    </div>
    <dl className="invoice-totals">
      <dt>Subtotal</dt><dd>{money(i.subtotalPesewas)}</dd>
      <dt>Discount</dt><dd>{money(i.discountPesewas)}</dd>
      <dt>Tax</dt><dd>{money(i.taxPesewas)}</dd>
      <dt>Total</dt><dd>{money(i.totalPesewas)}</dd>
      <dt>Recorded paid</dt><dd>{money(i.paidAmountPesewas)}</dd>
      {status !== "VOID" && status !== "DRAFT" && <><dt>Balance due</dt><dd>{money(remaining > 0n ? remaining : 0n)}</dd></>}
    </dl>
    {i.notes && <section className="invoice-notes"><h3>Notes</h3><p>{i.notes}</p></section>}
    {status === "VOID" && <p className="invoice-status">Void. Do not pay this invoice.</p>}
    {status === "DRAFT" && <p className="invoice-status">Draft. Not issued for payment.</p>}
    <footer>Merchant-issued invoice. This copy is not a payment receipt or tax certification.</footer>
  </article>;
}

const standaloneStyle = `body{margin:2rem auto;padding:0 1rem;max-width:55rem;font:15px/1.5 system-ui,sans-serif;color:#202630}
h2{margin:.35rem 0}header p{margin:.2rem 0}dl{display:grid;grid-template-columns:max-content 1fr;gap:.15rem 1rem}
dd{margin:0}.invoice-lines{overflow:auto}table{border-collapse:collapse;width:100%}th,td{border-bottom:1px solid #bbb;padding:.4rem;text-align:left}
.invoice-status{font-weight:bold}.invoice-notes p{white-space:pre-wrap}.invoice-totals{margin-left:auto;width:max-content}
footer{margin-top:2rem;color:#3a4350}tr{break-inside:avoid}@media print{body{max-width:none;margin:0;padding:0}.invoice-lines{overflow:visible}}`;

export function invoiceFilename(number: string): string {
  return `invoice-${number.replace(/[^a-zA-Z0-9_-]/g, "_").slice(0, 64) || "copy"}.html`;
}

// The supplied article comes from React-rendered DOM: values have been escaped as text nodes.
function invoiceFile(article: HTMLElement, invoiceNumber: string): File {
  const html = `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">
<title>Merchant invoice</title><style>${standaloneStyle}</style></head><body>${article.outerHTML}</body></html>`;
  return new File([html], invoiceFilename(invoiceNumber), { type: "text/html;charset=utf-8" });
}

export function InvoicePreview({ invoiceId, onClose }: { invoiceId: string; onClose: () => void }) {
  const { data, loading, error, reload } = useApiQuery<InvoiceDocument>(`/v1/invoicing/invoices/${encodeURIComponent(invoiceId)}`);
  const preview = useRef<HTMLElement>(null);
  const printable = useRef<HTMLDivElement>(null);
  const [notice, setNotice] = useState("");
  useEffect(() => {
    preview.current?.focus();
    const clearPrint = () => window.document.body.classList.remove("printing-invoice");
    window.addEventListener("afterprint", clearPrint);
    return () => {
      clearPrint();
      window.removeEventListener("afterprint", clearPrint);
    };
  }, []);

  function getFile() {
    const article = printable.current?.firstElementChild;
    return data && article instanceof HTMLElement ? invoiceFile(article, data.invoice.invoiceNumber) : null;
  }

  function print() {
    if (!printable.current) return;
    setNotice("");
    window.document.body.classList.add("printing-invoice");
    try { window.print(); }
    catch { window.document.body.classList.remove("printing-invoice"); setNotice("Printing is unavailable. Download the invoice instead."); }
  }

  function download() {
    const file = getFile();
    if (!file) return;
    const url = URL.createObjectURL(file);
    const link = window.document.createElement("a");
    link.href = url;
    link.download = file.name;
    window.document.body.appendChild(link);
    link.click();
    link.remove();
    window.setTimeout(() => URL.revokeObjectURL(url), 1000);
  }

  async function share() {
    const file = getFile();
    if (!file) return;
    setNotice("");
    try {
      if (!navigator.canShare?.({ files: [file] }) || !navigator.share) {
        setNotice("File sharing is unavailable here. Download the invoice or save it as a PDF to attach it yourself.");
        return;
      }
      await navigator.share({ title: "Merchant invoice", files: [file] });
    } catch (e) {
      if (!(e instanceof DOMException && e.name === "AbortError")) {
        setNotice("Could not open the share sheet. Download the invoice to send it yourself.");
      }
    }
  }

  return <section ref={preview} tabIndex={-1} className="panel" aria-labelledby="invoice-preview-heading">
    <div className="flex-between">
      <h3 id="invoice-preview-heading">Invoice preview</h3>
      <button className="secondary small" type="button" onClick={onClose}>Close invoice</button>
    </div>
    {loading && <p role="status">Loading invoice details…</p>}
    {error && <p className="notice error" role="alert">Invoice unavailable. <button type="button" onClick={reload}>Retry</button></p>}
    {data && <>
      <InvoiceSheet document={data} />
      <div className="flex-row">
        <button type="button" onClick={print}>Print / Save PDF</button>
        <button type="button" className="secondary" onClick={download}>Download invoice</button>
        <button type="button" className="secondary" onClick={() => void share()}>Share invoice</button>
        <button type="button" className="secondary" onClick={reload}>Refresh invoice</button>
      </div>
      <p className="small muted">This file contains customer details. Only share it with the intended recipient.</p>
      {notice && <p role="status">{notice}</p>}
      {createPortal(<div id="elepay-print-invoice" ref={printable}><InvoiceSheet document={data} /></div>, window.document.body)}
    </>}
  </section>;
}
