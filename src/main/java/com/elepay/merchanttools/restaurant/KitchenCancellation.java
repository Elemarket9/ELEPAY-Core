package com.elepay.merchanttools.restaurant;

import com.elepay.common.ApiException;
import com.elepay.common.OpsQueue;
import com.elepay.merchanttools.pos.PosOrderService;
import com.elepay.merchanttools.pos.PosVoidDiscountService;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * When the kitchen cancels food ("out of jollof"), guests must not be charged for what will never arrive.
 *
 * <ul>
 *   <li>Nothing paid yet: the cancelled dishes come off the bill. If nothing is left on it, the order is voided
 *       and its table freed, so the waiter can take a new order.</li>
 *   <li>Something paid, or a payment under way: the bill is left alone and a person is asked to decide on a
 *       refund. No money moves from here.</li>
 * </ul>
 */
@Service
public class KitchenCancellation {
    private final JdbcClient db;
    private final KdsService kitchen;
    private final PosOrderService orders;
    private final PosVoidDiscountService bills;
    private final OpsQueue ops;
    /** A refused bill change is undone on its own, so the kitchen's cancel still stands. */
    private final TransactionTemplate savepoint;

    public KitchenCancellation(JdbcClient db, KdsService kitchen, PosOrderService orders, PosVoidDiscountService bills,
                               OpsQueue ops, PlatformTransactionManager tm) {
        this.db = db;
        this.kitchen = kitchen;
        this.orders = orders;
        this.bills = bills;
        this.ops = ops;
        this.savepoint = new TransactionTemplate(tm);
        this.savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    }

    @Transactional
    public KdsService.BumpResult cancel(UUID ticketId, String actionId, String reason) {
        UUID orderId = db.sql("SELECT order_id FROM restaurant_kds_ticket WHERE id = :id").param("id", ticketId)
                .query((rs, i) -> java.util.Optional.ofNullable(rs.getObject(1, UUID.class))).optional()
                .flatMap(o -> o).orElse(null);
        // The order first, then its tickets: the same sequence as voiding at the till, so neither waits on the other.
        if (orderId != null) {
            db.sql("SELECT id FROM pos_order WHERE id = :id FOR UPDATE").param("id", orderId).query(UUID.class).optional();
        }
        KdsService.BumpResult result = kitchen.cancel(ticketId, actionId, reason);
        if (orderId == null || !result.applied()) return result;

        String why = reason == null || reason.isBlank() ? "Cancelled by the kitchen" : "Kitchen: " + reason.strip();
        try {
            savepoint.executeWithoutResult(tx -> bills.removeCancelledDishes(orderId, ticketId, why));
        } catch (ApiException e) {
            var order = orders.getOrder(orderId).orElseThrow();
            if (!"VOIDED".equals(order.status())) {
                ops.raise("kitchen_cancelled_paid_order", "high", "pos_order:" + orderId + ":" + ticketId, Map.of(
                        "merchantId", order.merchantId().toString(),
                        "orderNumber", order.orderNumber(),
                        "status", order.status(),
                        "paidPesewas", String.valueOf(order.paidPesewas()),
                        "totalPesewas", String.valueOf(order.totalPesewas()),
                        "reason", why));
            }
        }
        // The waiter follows the newest round that is still coming, not the cancelled one.
        db.sql("""
                UPDATE restaurant_waiter_order w SET ticket_id = live.id
                FROM (SELECT id FROM restaurant_kds_ticket WHERE order_id = :o AND status <> 'CANCELLED'
                      ORDER BY created_at DESC, id DESC LIMIT 1) live
                WHERE w.order_id = :o AND w.ticket_id = :t
                """).param("o", orderId).param("t", ticketId).update();
        return result;
    }
}
