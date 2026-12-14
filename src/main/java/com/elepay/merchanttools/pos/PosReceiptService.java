package com.elepay.merchanttools.pos;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PosReceiptService {
    private final JdbcClient db;
    private final PosOrderService orderService;
    private final com.elepay.merchant.MerchantAccess merchants;
    private final String defaultCurrency;
    private final String receiptFooter;
    private com.elepay.common.SettingValues liveSettings;

    /** Business values are console settings (maker-checker), not environment variables. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlatformSettings(com.elepay.common.PlatformSettings platformSettings) {
        this.liveSettings = platformSettings;
    }

    private com.elepay.common.SettingValues settingValues() {
        return liveSettings != null ? liveSettings : com.elepay.common.SettingValues.DEFAULTS;
    }

    /** Receipt footer wording (Settings → POS and kitchen). */
    private String receiptFooter() {
        return liveSettings != null ? liveSettings.get(com.elepay.merchanttools.PosSettings.POS_RECEIPT_FOOTER) : receiptFooter;
    }

    public PosReceiptService(JdbcClient db, PosOrderService orderService, com.elepay.merchant.MerchantAccess merchants) {
        this(db, orderService, merchants, "GHS", "THANK YOU FOR YOUR PATRONAGE");
    }

    @org.springframework.beans.factory.annotation.Autowired
    public PosReceiptService(
            JdbcClient db,
            PosOrderService orderService,
            com.elepay.merchant.MerchantAccess merchants,
            @org.springframework.beans.factory.annotation.Value("${elepay.pos.receipt.default-currency:GHS}") String defaultCurrency) {
        this(db, orderService, merchants, defaultCurrency, com.elepay.merchanttools.PosSettings.POS_RECEIPT_FOOTER.defaultValue());
    }

    public PosReceiptService(
            JdbcClient db,
            PosOrderService orderService,
            com.elepay.merchant.MerchantAccess merchants,
            String defaultCurrency,
            String receiptFooter) {
        this.merchants = merchants;
        this.db = db;
        this.orderService = orderService;
        this.defaultCurrency = (defaultCurrency == null || defaultCurrency.isBlank()) ? "GHS" : defaultCurrency.trim().toUpperCase(java.util.Locale.ROOT);
        this.receiptFooter = (receiptFooter == null || receiptFooter.isBlank()) ? "THANK YOU FOR YOUR PATRONAGE" : receiptFooter.trim();
    }

    public record PosReceipt(
            UUID id,
            String receiptNumber,
            UUID orderId,
            String digitalReceiptUrl,
            String qrPayload,
            String escposFormattedText,
            OffsetDateTime createdAt
    ) {}

    public static String generateReceiptNumber() {
        String date = LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE);
        String rand = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
        return "REC-" + date + "-" + rand;
    }

    @Transactional
    public PosReceipt generateReceipt(UUID orderId) {
        db.sql("SELECT id FROM pos_order WHERE id = :id FOR UPDATE")
                .param("id", orderId)
                .query(UUID.class)
                .optional()
                .orElseThrow();
        PosOrderService.PosOrder order = orderService.getOrder(orderId).orElseThrow();
        if (!"PAID".equals(order.status())) throw com.elepay.common.ApiException.conflict("order_unpaid", "Payment is not complete");
        Optional<PosReceipt> existing = findByOrderId(orderId);
        if (existing.isPresent()) {
            return existing.get();
        }
        List<PosOrderService.PosOrderItem> items = orderService.listOrderItems(orderId);
        List<PosOrderService.TenderPayment> payments = orderService.listTenderPayments(orderId).stream()
                .filter(p -> "SUCCESS".equals(p.status()))
                .toList();

        String receiptNumber = generateReceiptNumber();
        UUID receiptId = UUID.randomUUID();
        // There is no public receipt page yet, so the receipt carries no link rather than a link that does not work.
        String digitalReceiptUrl = null;
        String qrPayload = "ELEPAY:RECEIPT:" + receiptNumber + ":AMT:" + order.totalPesewas();
        String shopName = merchants.find(order.merchantId()).map(com.elepay.merchant.MerchantAccess.Merchant::tradingName)
                .orElse("Receipt").toUpperCase();
        if (shopName.length() > 40) shopName = shopName.substring(0, 40);

        // Build ESC/POS 80mm Plain Text format
        StringBuilder sb = new StringBuilder();
        sb.append("========================================\n");
        sb.append(" ".repeat((40 - shopName.length()) / 2)).append(shopName).append("\n");
        sb.append("========================================\n");
        sb.append("Receipt No: ").append(receiptNumber).append("\n");
        sb.append("Order No  : ").append(order.orderNumber()).append("\n");
        sb.append("Date      : ").append(OffsetDateTime.now().format(DateTimeFormatter.RFC_1123_DATE_TIME)).append("\n");
        sb.append("----------------------------------------\n");
        sb.append(String.format("%-20s %4s %12s\n", "ITEM", "QTY", "TOTAL (" + defaultCurrency + ")"));
        sb.append("----------------------------------------\n");

        for (PosOrderService.PosOrderItem item : items) {
            sb.append(String.format("%-20.20s %4s %12s\n", item.itemName(), item.quantity().stripTrailingZeros().toPlainString(), formatMinorUnits(item.totalPesewas())));
        }

        sb.append("----------------------------------------\n");
        sb.append(String.format("%-25s %12s\n", "Subtotal:", formatMinorUnits(order.subtotalPesewas())));
        if (order.discountPesewas() > 0) {
            sb.append(String.format("%-25s -%11s\n", "Discount:", formatMinorUnits(order.discountPesewas())));
        }
        if (order.taxPesewas() > 0) {
            sb.append(String.format("%-25s %12s\n", "Tax/VAT:", formatMinorUnits(order.taxPesewas())));
        }
        if (order.tipPesewas() > 0) {
            sb.append(String.format("%-25s %12s\n", "Tip:", formatMinorUnits(order.tipPesewas())));
        }
        sb.append("========================================\n");
        sb.append(String.format("%-25s %12s %s\n", "TOTAL DUE:", formatMinorUnits(order.totalPesewas()), defaultCurrency));
        sb.append("========================================\n");

        sb.append("PAYMENTS:\n");
        for (PosOrderService.TenderPayment p : payments) {
            String label = formatTenderLabel(p.tenderType());
            sb.append(String.format(" - %-13s %10s %s (%s)\n", label, formatMinorUnits(p.amountPesewas()), defaultCurrency, p.reference() == null ? "OK" : p.reference()));
        }
        if (order.changePesewas() > 0) {
            sb.append(String.format("%-25s %12s %s\n", "CHANGE GIVEN:", formatMinorUnits(order.changePesewas()), defaultCurrency));
        }

        sb.append("----------------------------------------\n");
        if (digitalReceiptUrl != null) {
            sb.append("Scan for Digital Receipt & Verification:\n");
            sb.append(digitalReceiptUrl).append("\n");
        }
        sb.append("========================================\n");
        String footer = receiptFooter();
        int pad = Math.max(0, (40 - footer.length()) / 2);
        sb.append(" ".repeat(pad)).append(footer).append("\n");
        sb.append("========================================\n");

        String escposText = sb.toString();

        db.sql("""
            INSERT INTO pos_receipt (
                id, receipt_number, order_id, digital_receipt_url,
                qr_payload, escpos_formatted_text, created_at
            ) VALUES (
                :id, :receiptNumber, :orderId, :digitalReceiptUrl,
                :qrPayload, :escposText, now()
            )
            """)
            .param("id", receiptId)
            .param("receiptNumber", receiptNumber)
            .param("orderId", orderId)
            .param("digitalReceiptUrl", digitalReceiptUrl)
            .param("qrPayload", qrPayload)
            .param("escposText", escposText)
            .update();

        return getReceipt(receiptId).orElseThrow();
    }

    public Optional<PosReceipt> getReceipt(UUID id) {
        return db.sql("""
            SELECT id, receipt_number, order_id, digital_receipt_url,
                   qr_payload, escpos_formatted_text, created_at
            FROM pos_receipt WHERE id = :id
            """)
            .param("id", id)
            .query(PosReceipt.class)
            .optional();
    }

    public Optional<PosReceipt> findByOrderId(UUID orderId) {
        return db.sql("""
            SELECT id, receipt_number, order_id, digital_receipt_url,
                   qr_payload, escpos_formatted_text, created_at
            FROM pos_receipt WHERE order_id = :orderId
            LIMIT 1
            """)
            .param("orderId", orderId)
            .query(PosReceipt.class)
            .optional();
    }

    private static String formatTenderLabel(String tenderTypeName) {
        if (tenderTypeName == null) return "Payment";
        try {
            return TenderType.valueOf(tenderTypeName).displayLabel();
        } catch (IllegalArgumentException e) {
            return tenderTypeName;
        }
    }

    private static String formatMinorUnits(long pesewas) {
        long whole = pesewas / 100L;
        long frac = Math.abs(pesewas % 100L);
        return String.format("%d.%02d", whole, frac);
    }
}
