package com.elepay.merchanttools.accounting;

import com.elepay.common.ApiException;
import com.elepay.common.Idempotency;
import com.elepay.common.IdempotencyKeyPolicy;
import com.elepay.merchant.MerchantAccess;
import com.elepay.merchanttools.MerchantToolAccess;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import static com.elepay.merchanttools.MerchantToolAccess.Resource.*;

/** Invoices and quotes the merchant issues to its own customers. ELEPAY records them; it does not deliver them. */
@RestController
@RequestMapping("/v1/invoicing")
public class InvoiceController {
    private final MerchantToolAccess access;
    private final MerchantAccess merchants;
    private final InvoiceAndQuoteService invoices;
    private final MerchantGeneralLedgerService ledger;
    private final Idempotency idempotency;
    private final IdempotencyKeyPolicy keyPolicy;

    public InvoiceController(MerchantToolAccess access, MerchantAccess merchants, InvoiceAndQuoteService invoices,
                             MerchantGeneralLedgerService ledger, Idempotency idempotency, IdempotencyKeyPolicy keyPolicy) {
        this.access = access;
        this.merchants = merchants;
        this.invoices = invoices;
        this.ledger = ledger;
        this.idempotency = idempotency;
        this.keyPolicy = keyPolicy;
    }

    public record Line(String description, java.math.BigDecimal quantity, long unitPricePesewas, Integer taxRateBps,
                       Long discountPesewas) {}

    public record DocumentRequest(UUID merchantId, String customerName, String customerPhone, String customerEmail,
                                  String customerTin, LocalDate issueDate, LocalDate dueDate, List<Line> items, String notes) {}

    @GetMapping("/invoices/merchant/{merchantId}")
    public List<InvoiceAndQuoteService.InvoiceSummary> listInvoices(@PathVariable UUID merchantId) {
        access.manage(merchantId);
        return invoices.listInvoices(merchantId);
    }

    @GetMapping("/invoices/{invoiceId}")
    public ResponseEntity<InvoiceAndQuoteService.InvoiceDocument> invoiceDocument(@PathVariable UUID invoiceId) {
        UUID merchantId = access.manage(INVOICE, invoiceId);
        String issuer = merchants.find(merchantId).orElseThrow(() -> ApiException.notFound("Merchant not found")).tradingName();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(invoices.document(merchantId, invoiceId, issuer));
    }

    @GetMapping("/quotes/merchant/{merchantId}")
    public List<InvoiceAndQuoteService.QuoteSummary> listQuotes(@PathVariable UUID merchantId) {
        access.manage(merchantId);
        return invoices.listQuotes(merchantId);
    }

    @PostMapping("/invoices")
    @Transactional
    public InvoiceAndQuoteService.InvoiceSummary createInvoice(@RequestBody DocumentRequest req,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        access.manage(req.merchantId());
        validate(req);
        // Older API clients can omit the key for now (see IdempotencyKeyPolicy). A keyed request commits
        // with its invoice and journal entry.
        key = keyPolicy.check(key, "invoice-create", req.merchantId());
        return key == null ? issueInvoice(req) : idempotency.execute("invoice-create:" + req.merchantId(),
                key, req, InvoiceAndQuoteService.InvoiceSummary.class, () -> issueInvoice(req));
    }

    private InvoiceAndQuoteService.InvoiceSummary issueInvoice(DocumentRequest req) {
        LocalDate issue = req.issueDate() == null ? LocalDate.now() : req.issueDate();
        LocalDate due = req.dueDate() == null ? issue.plusDays(14) : req.dueDate();
        if (due.isBefore(issue)) throw ApiException.badRequest("due_date_invalid", "Due date cannot be before the issue date");
        ledger.initializeStandardChartOfAccounts(req.merchantId());
        return invoices.createInvoice(new InvoiceAndQuoteService.CreateInvoiceCommand(req.merchantId(),
                null, null, null, req.customerName().strip(), blank(req.customerEmail()),
                blank(req.customerPhone()), blank(req.customerTin()), issue, due, "GHS", lines(req), blank(req.notes())));
    }

    @PostMapping("/quotes")
    @Transactional
    public InvoiceAndQuoteService.QuoteSummary createQuote(@RequestBody DocumentRequest req,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        access.manage(req.merchantId());
        validate(req);
        key = keyPolicy.check(key, "quote-create", req.merchantId());
        return key == null ? issueQuote(req) : idempotency.execute("quote-create:" + req.merchantId(),
                key, req, InvoiceAndQuoteService.QuoteSummary.class, () -> issueQuote(req));
    }

    private InvoiceAndQuoteService.QuoteSummary issueQuote(DocumentRequest req) {
        LocalDate issue = req.issueDate() == null ? LocalDate.now() : req.issueDate();
        LocalDate expiry = req.dueDate() == null ? issue.plusDays(30) : req.dueDate();
        if (expiry.isBefore(issue)) {
            throw ApiException.badRequest("invalid_argument", "Expiry date cannot be before issue date");
        }
        return invoices.createQuote(req.merchantId(), null, null,
                req.customerName().strip(), blank(req.customerEmail()), blank(req.customerPhone()), issue, expiry,
                lines(req), blank(req.notes()));
    }

    public record ConvertRequest(LocalDate dueDate) {}

    @PostMapping("/quotes/{quoteId}/convert")
    public InvoiceAndQuoteService.InvoiceSummary convert(@PathVariable UUID quoteId, @RequestBody(required = false) ConvertRequest req) {
        UUID merchantId = access.manage(QUOTE, quoteId);
        ledger.initializeStandardChartOfAccounts(merchantId);
        LocalDate due = req == null || req.dueDate() == null ? LocalDate.now().plusDays(14) : req.dueDate();
        return invoices.convertQuoteToInvoice(merchantId, quoteId, null, due);
    }

    public enum PaymentMethod { CASH, BANK, MOMO }

    public record PaymentRequest(long amountPesewas, PaymentMethod method) {}

    /** Records money the merchant already received outside ELEPAY (cash, bank transfer, mobile money to their own number). */
    @PostMapping("/invoices/{invoiceId}/payments")
    @Transactional
    public InvoiceAndQuoteService.InvoiceSummary recordPayment(
            @PathVariable UUID invoiceId, @RequestHeader("Idempotency-Key") String key, @RequestBody PaymentRequest req) {
        UUID merchantId = access.manage(INVOICE, invoiceId);
        if (req.amountPesewas() <= 0) throw ApiException.badRequest("amount_invalid", "Payment amount must be positive");
        if (req.method() == null) throw ApiException.badRequest("method_required", "Say how the payment was received");
        // Store the retry result in the same transaction as the invoice balance and journal entry.
        // Replay even after the remaining balance has changed, without booking the receipt again.
        return idempotency.executeDomain(Idempotency.FinancialDomain.INVOICE_PAYMENT,
                merchantId, invoiceId.toString(), key, "invoice:" + invoiceId, req,
                InvoiceAndQuoteService.InvoiceSummary.class, () -> {
                    ledger.initializeStandardChartOfAccounts(merchantId);
                    String account = switch (req.method()) { case CASH -> "1010"; case BANK -> "1020"; case MOMO -> "1030"; };
                    return invoices.recordPayment(merchantId, invoiceId, req.amountPesewas(), account);
                });
    }

    private static void validate(DocumentRequest req) {
        if (req.customerName() == null || req.customerName().isBlank())
            throw ApiException.badRequest("customer_required", "Customer name is required");
        if (req.customerName().strip().length() > 128)
            throw ApiException.badRequest("invalid_argument", "Customer name must not exceed 128 characters");
        if (req.customerEmail() != null && req.customerEmail().strip().length() > 128)
            throw ApiException.badRequest("invalid_argument", "Customer email must not exceed 128 characters");
        if (req.customerPhone() != null && req.customerPhone().strip().length() > 32)
            throw ApiException.badRequest("invalid_argument", "Customer phone must not exceed 32 characters");
        if (req.customerTin() != null && req.customerTin().strip().length() > 32)
            throw ApiException.badRequest("invalid_argument", "Customer TIN must not exceed 32 characters");
        if (req.items() == null || req.items().isEmpty())
            throw ApiException.badRequest("items_required", "Add at least one line");
        for (Line l : req.items()) {
            if (l.description() == null || l.description().isBlank() || l.unitPricePesewas() <= 0
                    || (l.quantity() != null && l.quantity().signum() <= 0))
                throw ApiException.badRequest("line_invalid", "Every line needs a description, a positive quantity and price");
            if (l.description().strip().length() > 255)
                throw ApiException.badRequest("invalid_argument", "Item description must not exceed 255 characters");
            if (l.taxRateBps() != null && (l.taxRateBps() < 0 || l.taxRateBps() > 10_000))
                throw ApiException.badRequest("tax_invalid", "Tax rate must be between 0% and 100%");
            if (l.discountPesewas() != null && l.discountPesewas() < 0)
                throw ApiException.badRequest("invalid_argument", "Line discount cannot be negative");
        }
    }

    private static List<InvoiceAndQuoteService.InvoiceItemCommand> lines(DocumentRequest req) {
        return req.items().stream().map(l -> new InvoiceAndQuoteService.InvoiceItemCommand(l.description().strip(),
                l.quantity() == null ? java.math.BigDecimal.ONE : l.quantity(), l.unitPricePesewas(),
                l.taxRateBps() == null ? 0 : l.taxRateBps(), l.discountPesewas() == null ? 0L : l.discountPesewas())).toList();
    }

    private static String blank(String s) { return s == null || s.isBlank() ? null : s.strip(); }
}
