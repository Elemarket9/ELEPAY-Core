package com.elepay.merchanttools.inventory;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import com.elepay.common.OpsQueue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
public class StockService {
    private final JdbcClient db;
    private final OpsQueue opsQueue;
    private final ObjectMapper json;

    public StockService(JdbcClient db, OpsQueue opsQueue, ObjectMapper json) {
        this.db = db;
        this.opsQueue = opsQueue;
        this.json = json;
    }

    public record Stock(
            UUID id,
            UUID warehouseId,
            UUID variantId,
            BigDecimal quantityOnHand,
            BigDecimal quantityReserved,
            BigDecimal reorderPoint,
            BigDecimal reorderQuantity,
            OffsetDateTime updatedAt
    ) {
        public BigDecimal quantityAvailable() {
            return quantityOnHand.subtract(quantityReserved);
        }
    }

    public record StockMovement(
            UUID id,
            UUID stockId,
            UUID variantId,
            UUID warehouseId,
            BigDecimal quantityChange,
            BigDecimal quantityAfter,
            MovementType movementType,
            UUID referenceId,
            String notes,
            OffsetDateTime createdAt
    ) {}

    public record LowStockAlert(
            UUID variantId,
            String sku,
            String variantName,
            String productName,
            UUID warehouseId,
            String warehouseName,
            BigDecimal quantityOnHand,
            BigDecimal reorderPoint,
            String severity
    ) {}

    @Transactional
    public Stock getOrCreateStock(UUID warehouseId, UUID variantId) {
        Optional<Stock> existing = db.sql("""
            SELECT id, warehouse_id, variant_id, quantity_on_hand, quantity_reserved,
                   reorder_point, reorder_quantity, updated_at
            FROM inventory_stock
            WHERE warehouse_id = :warehouseId AND variant_id = :variantId
            FOR UPDATE
            """)
            .param("warehouseId", warehouseId)
            .param("variantId", variantId)
            .query(Stock.class)
            .optional();

        if (existing.isPresent()) {
            return existing.get();
        }

        UUID id = UUID.randomUUID();
        db.sql("""
            INSERT INTO inventory_stock (
                id, warehouse_id, variant_id, quantity_on_hand, quantity_reserved,
                reorder_point, reorder_quantity, updated_at
            ) VALUES (
                :id, :warehouseId, :variantId, 0, 0, 10, 50, now()
            )
            ON CONFLICT (warehouse_id, variant_id) DO NOTHING
            """)
            .param("id", id)
            .param("warehouseId", warehouseId)
            .param("variantId", variantId)
            .update();

        return db.sql("""
            SELECT id, warehouse_id, variant_id, quantity_on_hand, quantity_reserved,
                   reorder_point, reorder_quantity, updated_at
            FROM inventory_stock
            WHERE warehouse_id = :warehouseId AND variant_id = :variantId
            FOR UPDATE
            """)
            .param("warehouseId", warehouseId)
            .param("variantId", variantId)
            .query(Stock.class)
            .single();
    }

    @Transactional
    public Stock setReorderPoint(UUID warehouseId, UUID variantId, BigDecimal reorderPoint) {
        if (reorderPoint == null || reorderPoint.signum() < 0)
            throw new IllegalArgumentException("Reorder point must be zero or more");
        Stock stock = getOrCreateStock(warehouseId, variantId);
        db.sql("UPDATE inventory_stock SET reorder_point = :r, updated_at = now() WHERE id = :id")
                .param("r", reorderPoint).param("id", stock.id()).update();
        return getOrCreateStock(warehouseId, variantId);
    }

    @Transactional
    public Stock adjustStock(
            UUID warehouseId,
            UUID variantId,
            BigDecimal quantityChange,
            MovementType movementType,
            UUID referenceId,
            String notes
    ) {
        if (quantityChange == null || quantityChange.compareTo(BigDecimal.ZERO) == 0) {
            throw new IllegalArgumentException("Stock adjustment quantity must be non-zero");
        }
        if (movementType == null) {
            throw new IllegalArgumentException("Movement type is required");
        }
        if ((movementType == MovementType.RECEIVED || movementType == MovementType.TRANSFER_IN)
                && quantityChange.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Inbound stock movement quantity must be positive");
        }
        Stock stock = getOrCreateStock(warehouseId, variantId);
        BigDecimal newQuantity = stock.quantityOnHand().add(quantityChange);
        if (newQuantity.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalStateException("Stock cannot become negative: current=" + stock.quantityOnHand() + ", change=" + quantityChange);
        }

        db.sql("""
            UPDATE inventory_stock
            SET quantity_on_hand = :newQuantity, updated_at = now()
            WHERE id = :id
            """)
            .param("newQuantity", newQuantity)
            .param("id", stock.id())
            .update();

        UUID movementId = UUID.randomUUID();
        db.sql("""
            INSERT INTO inventory_stock_movement (
                id, stock_id, variant_id, warehouse_id, quantity_change,
                quantity_after, movement_type, reference_id, notes, created_at
            ) VALUES (
                :id, :stockId, :variantId, :warehouseId, :quantityChange,
                :quantityAfter, :movementType, :referenceId, :notes, now()
            )
            """)
            .param("id", movementId)
            .param("stockId", stock.id())
            .param("variantId", variantId)
            .param("warehouseId", warehouseId)
            .param("quantityChange", quantityChange)
            .param("quantityAfter", newQuantity)
            .param("movementType", movementType.name())
            .param("referenceId", referenceId)
            .param("notes", notes)
            .update();

        return new Stock(stock.id(), warehouseId, variantId, newQuantity, stock.quantityReserved(),
                stock.reorderPoint(), stock.reorderQuantity(), OffsetDateTime.now());
    }

    @Transactional
    public Stock reserveStock(UUID warehouseId, UUID variantId, BigDecimal quantity) {
        if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Reservation quantity must be positive");
        }
        Stock stock = getOrCreateStock(warehouseId, variantId);
        BigDecimal available = stock.quantityAvailable();
        if (available.compareTo(quantity) < 0) {
            throw new IllegalStateException("Insufficient available stock to reserve: available=" + available + ", requested=" + quantity);
        }

        BigDecimal newReserved = stock.quantityReserved().add(quantity);
        db.sql("""
            UPDATE inventory_stock
            SET quantity_reserved = :newReserved, updated_at = now()
            WHERE id = :id
            """)
            .param("newReserved", newReserved)
            .param("id", stock.id())
            .update();

        return new Stock(stock.id(), warehouseId, variantId, stock.quantityOnHand(), newReserved,
                stock.reorderPoint(), stock.reorderQuantity(), OffsetDateTime.now());
    }

    @Transactional
    public Stock releaseStock(UUID warehouseId, UUID variantId, BigDecimal quantity) {
        Stock stock = getOrCreateStock(warehouseId, variantId);
        BigDecimal newReserved = stock.quantityReserved().subtract(quantity);
        if (newReserved.compareTo(BigDecimal.ZERO) < 0) {
            newReserved = BigDecimal.ZERO;
        }

        db.sql("""
            UPDATE inventory_stock
            SET quantity_reserved = :newReserved, updated_at = now()
            WHERE id = :id
            """)
            .param("newReserved", newReserved)
            .param("id", stock.id())
            .update();

        return new Stock(stock.id(), warehouseId, variantId, stock.quantityOnHand(), newReserved,
                stock.reorderPoint(), stock.reorderQuantity(), OffsetDateTime.now());
    }

    @Transactional
    public Stock deductStock(
            UUID warehouseId,
            UUID variantId,
            BigDecimal quantity,
            MovementType movementType,
            UUID referenceId,
            String notes
    ) {
        if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Deduction quantity must be positive");
        }
        Stock stock = getOrCreateStock(warehouseId, variantId);
        if (stock.quantityOnHand().compareTo(quantity) < 0) {
            throw new IllegalStateException("Insufficient stock on hand: onHand=" + stock.quantityOnHand() + ", requested=" + quantity);
        }

        BigDecimal newOnHand = stock.quantityOnHand().subtract(quantity);
        BigDecimal newReserved = stock.quantityReserved().compareTo(quantity) >= 0
                ? stock.quantityReserved().subtract(quantity)
                : BigDecimal.ZERO;

        db.sql("""
            UPDATE inventory_stock
            SET quantity_on_hand = :newOnHand, quantity_reserved = :newReserved, updated_at = now()
            WHERE id = :id
            """)
            .param("newOnHand", newOnHand)
            .param("newReserved", newReserved)
            .param("id", stock.id())
            .update();

        UUID movementId = UUID.randomUUID();
        db.sql("""
            INSERT INTO inventory_stock_movement (
                id, stock_id, variant_id, warehouse_id, quantity_change,
                quantity_after, movement_type, reference_id, notes, created_at
            ) VALUES (
                :id, :stockId, :variantId, :warehouseId, :quantityChange,
                :quantityAfter, :movementType, :referenceId, :notes, now()
            )
            """)
            .param("id", movementId)
            .param("stockId", stock.id())
            .param("variantId", variantId)
            .param("warehouseId", warehouseId)
            .param("quantityChange", quantity.negate())
            .param("quantityAfter", newOnHand)
            .param("movementType", movementType.name())
            .param("referenceId", referenceId)
            .param("notes", notes)
            .update();

        return new Stock(stock.id(), warehouseId, variantId, newOnHand, newReserved,
                stock.reorderPoint(), stock.reorderQuantity(), OffsetDateTime.now());
    }

    public List<LowStockAlert> listLowStockAlerts(UUID merchantId) {
        return db.sql("""
            SELECT v.id AS variant_id, v.sku, v.variant_name, p.name AS product_name,
                   w.id AS warehouse_id, w.name AS warehouse_name,
                   s.quantity_on_hand, s.reorder_point,
                   CASE WHEN s.quantity_on_hand <= 0 THEN 'CRITICAL' ELSE 'WARNING' END AS severity
            FROM inventory_stock s
            JOIN inventory_variant v ON v.id = s.variant_id
            JOIN inventory_product p ON p.id = v.product_id
            JOIN inventory_warehouse w ON w.id = s.warehouse_id
            WHERE w.merchant_id = :merchantId AND s.quantity_on_hand <= s.reorder_point
            ORDER BY s.quantity_on_hand ASC
            """)
            .param("merchantId", merchantId)
            .query(LowStockAlert.class)
            .list();
    }

    /**
     * A paid till sale whose stock was not taken off, so the merchant can adjust it: {@code no_store} (the branch has
     * no stock store and there is no merchant-wide one), {@code two_stores} (more than one store could hold it),
     * {@code not_enough_stock} or {@code not_enough_ingredients}. Items is a JSON array of item, quantity and variantId.
     */
    public record UnrecordedSale(UUID orderId, String problem, String branchId, String itemsJson, OffsetDateTime createdAt) {}

    /** Open problems where a paid till sale did not reduce stock, newest first. Operations see the same items. */
    private static final List<String> UNRECORDED_KINDS =
            List.of("pos_inventory_location", "pos_low_stock", "pos_recipe_low_stock");

    public List<UnrecordedSale> listUnrecordedSales(UUID merchantId) {
        // The operations queue belongs to common, so it is read through its API.
        return opsQueue.openWithDetail(UNRECORDED_KINDS, "merchantId", merchantId.toString(), 100).stream()
                .map(this::unrecordedSale).toList();
    }

    private UnrecordedSale unrecordedSale(OpsQueue.Item item) {
        JsonNode d = json.readTree(item.details() == null ? "{}" : item.details());
        String problem = switch (item.kind()) {
            case "pos_low_stock" -> "not_enough_stock";
            case "pos_recipe_low_stock" -> "not_enough_ingredients";
            default -> "ambiguous_warehouse".equals(text(d, "reason")) ? "two_stores" : "no_store";
        };
        JsonNode lines = d.path("lines");
        String items;
        if (!lines.isMissingNode() && !lines.isNull()) {
            items = lines.toString();
        } else {
            ObjectNode one = json.createObjectNode();
            one.set("variantId", d.path("variantId").isMissingNode() ? null : d.get("variantId"));
            one.set("quantity", d.path("quantity").isMissingNode() ? null : d.get("quantity"));
            items = json.createArrayNode().add(one).toString();
        }
        String orderId = text(d, "orderId");
        return new UnrecordedSale(orderId == null ? null : UUID.fromString(orderId), problem, text(d, "branchId"),
                items, item.createdAt());
    }

    private static String text(JsonNode d, String key) {
        JsonNode v = d.path(key);
        return v.isMissingNode() || v.isNull() ? null : v.asString();
    }
}
