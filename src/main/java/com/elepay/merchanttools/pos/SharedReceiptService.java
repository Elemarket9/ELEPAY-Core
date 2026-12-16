package com.elepay.merchanttools.pos;

import com.elepay.checkout.PosCheckoutGateway;
import com.elepay.common.ApiException;
import com.elepay.merchant.MerchantAccess;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Receipt links. They show what was bought, never payment references, phone numbers or staff names. */
@Service
public class SharedReceiptService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final JdbcClient db;
    private final PosReceiptService receipts;
    private final PosOrderService orders;
    private final MerchantAccess merchants;
    private final PosCheckoutGateway checkout;

    public SharedReceiptService(JdbcClient db, PosReceiptService receipts, PosOrderService orders,
                                MerchantAccess merchants, PosCheckoutGateway checkout) {
        this.db = db;
        this.receipts = receipts;
        this.orders = orders;
        this.merchants = merchants;
        this.checkout = checkout;
    }

    public record ReceiptLink(String url) {}
    public record ReceiptItem(String name, BigDecimal quantity, long totalPesewas) {}
    public record SharedReceipt(String shop, String receiptNumber, OffsetDateTime paidAt, List<ReceiptItem> items,
                                long subtotalPesewas, long discountPesewas, long taxPesewas, long tipPesewas,
                                long totalPesewas) {}

    @Transactional
    public ReceiptLink share(UUID orderId) {
        UUID receipt = receipts.generateReceipt(orderId).id();
        byte[] raw = new byte[24];
        RANDOM.nextBytes(raw);
        String token = db.sql("""
                UPDATE pos_receipt SET public_token = COALESCE(public_token, :token) WHERE id = :id RETURNING public_token
                """).param("token", Base64.getUrlEncoder().withoutPadding().encodeToString(raw)).param("id", receipt)
                .query(String.class).single();
        return new ReceiptLink(checkout.receiptUrl(token));
    }

    public SharedReceipt open(String token) {
        ApiException gone = ApiException.notFound("Receipt not found");
        if (token == null || !token.matches("[A-Za-z0-9_-]{32}")) throw gone;
        record Found(UUID orderId, String receiptNumber, OffsetDateTime createdAt) {}
        Found found = db.sql("SELECT order_id, receipt_number, created_at FROM pos_receipt WHERE public_token = :t")
                .param("t", token).query(Found.class).optional().orElseThrow(() -> gone);
        var order = orders.getOrder(found.orderId()).orElseThrow(() -> gone);
        String shop = merchants.find(order.merchantId()).map(MerchantAccess.Merchant::tradingName).orElse("");
        return new SharedReceipt(shop, found.receiptNumber(), found.createdAt(),
                orders.listOrderItems(order.id()).stream().filter(i -> !i.voided())
                        .map(i -> new ReceiptItem(i.itemName(), i.quantity(), i.totalPesewas())).toList(),
                order.subtotalPesewas(), order.discountPesewas(), order.taxPesewas(), order.tipPesewas(), order.totalPesewas());
    }
}
