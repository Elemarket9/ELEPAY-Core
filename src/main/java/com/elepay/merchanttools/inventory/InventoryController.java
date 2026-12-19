package com.elepay.merchanttools.inventory;

import com.elepay.common.ApiException;
import com.elepay.common.Idempotency;
import com.elepay.common.IdempotencyKeyPolicy;
import com.elepay.merchanttools.MerchantToolAccess;
import static com.elepay.merchanttools.MerchantToolAccess.Resource.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/v1/inventory")
public class InventoryController {
    private final MerchantToolAccess access;
    private final WarehouseService warehouseService;
    private final ProductCatalogService catalogService;
    private final StockService stockService;
    private final BatchTrackingService batchService;
    private final StockTransferService transferService;
    private final PurchaseOrderService poService;
    private final Idempotency idempotency;
    private final IdempotencyKeyPolicy keyPolicy;

    public InventoryController(
            MerchantToolAccess access,
            WarehouseService warehouseService,
            ProductCatalogService catalogService,
            StockService stockService,
            BatchTrackingService batchService,
            StockTransferService transferService,
            PurchaseOrderService poService,
            Idempotency idempotency,
            IdempotencyKeyPolicy keyPolicy
    ) {
        this.access = access;
        this.warehouseService = warehouseService;
        this.catalogService = catalogService;
        this.stockService = stockService;
        this.batchService = batchService;
        this.transferService = transferService;
        this.poService = poService;
        this.idempotency = idempotency;
        this.keyPolicy = keyPolicy;
    }

    // Warehouse endpoints
    public record CreateWarehouseRequest(UUID merchantId, UUID branchId, String code, String name, String address) {}

    @PostMapping("/warehouses")
    public WarehouseService.Warehouse createWarehouse(@RequestBody CreateWarehouseRequest req) {
        access.manage(req.merchantId());
        access.branch(req.merchantId(), req.branchId());
        return warehouseService.createWarehouse(req.merchantId(), req.branchId(), req.code(), req.name(), req.address());
    }

    @GetMapping("/warehouses/merchant/{merchantId}")
    public List<WarehouseService.Warehouse> listWarehouses(@PathVariable UUID merchantId) {
        access.manage(merchantId);
        return warehouseService.listWarehouses(merchantId);
    }

    // Product & Variant endpoints
    public record CreateCategoryRequest(UUID merchantId, String name) {}

    @PostMapping("/categories")
    public ProductCatalogService.Category createCategory(@RequestBody CreateCategoryRequest req) {
        access.manage(req.merchantId());
        return catalogService.createCategory(req.merchantId(), req.name());
    }

    public record CreateProductRequest(UUID merchantId, UUID categoryId, String name, String description, String brand) {}

    @PostMapping("/products")
    @Transactional
    public ProductCatalogService.Product createProduct(@RequestBody CreateProductRequest req,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        access.manage(req.merchantId());
        if (req.categoryId() != null) access.belongs(req.merchantId(), CATEGORY, req.categoryId());
        java.util.function.Supplier<ProductCatalogService.Product> create = () -> catalogService.createProduct(
                req.merchantId(), req.categoryId(), req.name(), req.description(), req.brand());
        // A keyed retry after a lost response returns the product already created instead of a duplicate.
        return key == null ? create.get() : idempotency.execute(
                "product-create:" + req.merchantId(), key, req, ProductCatalogService.Product.class, create);
    }

    public record CreateVariantRequest(
            UUID merchantId, UUID productId, String sku, String barcode,
            String variantName, String attributesJson, long costPricePesewas,
            long retailPricePesewas, boolean trackInventory
    ) {}

    @PostMapping("/variants")
    @Transactional
    public ProductCatalogService.Variant createVariant(@RequestBody CreateVariantRequest req,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        access.manage(req.merchantId());
        access.belongs(req.merchantId(), PRODUCT, req.productId());
        java.util.function.Supplier<ProductCatalogService.Variant> create = () -> catalogService.createVariant(
                req.merchantId(), req.productId(), req.sku(), req.barcode(),
                req.variantName(), req.attributesJson(), req.costPricePesewas(),
                req.retailPricePesewas(), req.trackInventory());
        return key == null ? create.get() : idempotency.execute(
                "variant-create:" + req.merchantId(), key, req, ProductCatalogService.Variant.class, create);
    }

    @GetMapping("/categories/merchant/{merchantId}")
    public List<ProductCatalogService.Category> listCategories(@PathVariable UUID merchantId) {
        access.view(merchantId);
        return catalogService.listCategories(merchantId);
    }

    /** Everything the merchant sells with current stock. Cashiers can read it to ring up sales. */
    @GetMapping("/catalog/merchant/{merchantId}")
    public List<ProductCatalogService.CatalogRow> listCatalog(@PathVariable UUID merchantId) {
        access.view(merchantId);
        return catalogService.listCatalog(merchantId);
    }

    public record ReorderPointRequest(UUID warehouseId, UUID variantId, BigDecimal reorderPoint) {}

    @PostMapping("/stock/reorder-point")
    public StockService.Stock setReorderPoint(@RequestBody ReorderPointRequest req) {
        UUID merchant = access.manage(WAREHOUSE, req.warehouseId());
        access.belongs(merchant, VARIANT, req.variantId());
        return stockService.setReorderPoint(req.warehouseId(), req.variantId(), req.reorderPoint());
    }

    // Fast Scanner Lookups (Barcode & SKU)
    @GetMapping("/scan/barcode")
    public ResponseEntity<ProductCatalogService.VariantDetail> scanBarcode(
            @RequestParam UUID merchantId,
            @RequestParam String barcode
    ) {
        access.manage(merchantId);
        return catalogService.lookupByBarcode(merchantId, barcode)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/scan/sku")
    public ResponseEntity<ProductCatalogService.VariantDetail> scanSku(
            @RequestParam UUID merchantId,
            @RequestParam String sku
    ) {
        access.manage(merchantId);
        return catalogService.lookupBySku(merchantId, sku)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    // Stock endpoints
    public record StockAdjustmentRequest(
            UUID warehouseId, UUID variantId, BigDecimal quantityChange,
            MovementType movementType, UUID referenceId, String notes
    ) {}

    @PostMapping("/stock/adjust")
    @Transactional
    public StockService.Stock adjustStock(@RequestBody StockAdjustmentRequest req,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        UUID merchant = access.manage(WAREHOUSE, req.warehouseId());
        access.belongs(merchant, VARIANT, req.variantId());
        java.util.function.Supplier<StockService.Stock> apply = () -> stockService.adjustStock(
                req.warehouseId(), req.variantId(), req.quantityChange(),
                req.movementType(), req.referenceId(), req.notes());
        // Older integrations may omit the header for now (see IdempotencyKeyPolicy). A keyed adjustment and its
        // stock movement commit together.
        key = keyPolicy.check(key, "stock-adjustment", merchant);
        return key == null ? apply.get() : idempotency.execute(
                "stock-adjustment:" + merchant, key, req, StockService.Stock.class, apply);
    }

    @GetMapping("/stock/alerts/{merchantId}")
    public List<StockService.LowStockAlert> listAlerts(@PathVariable UUID merchantId) {
        access.manage(merchantId);
        return stockService.listLowStockAlerts(merchantId);
    }

    /** Paid till sales that did not reduce stock, so the merchant can see them and adjust their stock. */
    @GetMapping("/stock/unrecorded-sales/{merchantId}")
    public List<StockService.UnrecordedSale> listUnrecordedSales(@PathVariable UUID merchantId) {
        access.manage(merchantId);
        return stockService.listUnrecordedSales(merchantId);
    }

    // Batch tracking endpoints
    public record CreateBatchRequest(
            UUID warehouseId, UUID variantId, String batchNumber,
            LocalDate expiryDate, BigDecimal quantity, long costPricePesewas
    ) {}

    @PostMapping("/batches")
    public BatchTrackingService.Batch createBatch(@RequestBody CreateBatchRequest req) {
        UUID merchant = access.manage(WAREHOUSE, req.warehouseId());
        access.belongs(merchant, VARIANT, req.variantId());
        return batchService.createBatch(
                req.warehouseId(), req.variantId(), req.batchNumber(),
                req.expiryDate(), req.quantity(), req.costPricePesewas()
        );
    }

    // Stock Transfer endpoints
    public record CreateTransferRequest(
            UUID merchantId, UUID sourceWarehouseId, UUID destWarehouseId,
            List<StockTransferService.TransferItemInput> items,
            String trackingNumber, String notes
    ) {}

    @PostMapping("/transfers")
    public StockTransferService.TransferOrder createTransfer(@RequestBody CreateTransferRequest req) {
        access.manage(req.merchantId());
        access.belongs(req.merchantId(), WAREHOUSE, req.sourceWarehouseId());
        access.belongs(req.merchantId(), WAREHOUSE, req.destWarehouseId());
        if (req.items() == null || req.items().isEmpty()) {
            throw new IllegalArgumentException("Transfer order must include at least one item");
        }
        for (StockTransferService.TransferItemInput item : req.items()) {
            if (item == null || item.variantId() == null) {
                throw new IllegalArgumentException("Transfer item and variantId are required");
            }
            access.belongs(req.merchantId(), VARIANT, item.variantId());
        }
        return transferService.createTransferOrder(
                req.merchantId(), req.sourceWarehouseId(), req.destWarehouseId(),
                req.items(), req.trackingNumber(), req.notes()
        );
    }

    @PostMapping("/transfers/{id}/dispatch")
    public StockTransferService.TransferOrder dispatchTransfer(@PathVariable UUID id) {
        verifyTransfer(id);
        return transferService.dispatchTransferOrder(id);
    }

    @PostMapping("/transfers/{id}/receive")
    public StockTransferService.TransferOrder receiveTransfer(
            @PathVariable UUID id,
            @RequestBody(required = false) Map<UUID, BigDecimal> receivedQuantities
    ) {
        verifyTransfer(id);
        if (receivedQuantities != null) receivedQuantities.keySet().forEach(variant -> access.belongs(access.owner(TRANSFER, id), VARIANT, variant));
        return transferService.receiveTransferOrder(id, receivedQuantities);
    }

    // Purchase Order endpoints
    public record CreateSupplierRequest(UUID merchantId, String name, String email, String phone, String address) {}

    @PostMapping("/suppliers")
    public PurchaseOrderService.Supplier createSupplier(@RequestBody CreateSupplierRequest req) {
        access.manage(req.merchantId());
        return poService.createSupplier(req.merchantId(), req.name(), req.email(), req.phone(), req.address());
    }

    public record CreatePoRequest(
            UUID merchantId, UUID supplierId, UUID warehouseId,
            String poNumber, List<PurchaseOrderService.PoItemInput> items
    ) {}

    @PostMapping("/purchase-orders")
    public PurchaseOrderService.PurchaseOrder createPo(@RequestBody CreatePoRequest req) {
        access.manage(req.merchantId());
        access.belongs(req.merchantId(), SUPPLIER, req.supplierId());
        access.belongs(req.merchantId(), WAREHOUSE, req.warehouseId());
        if (req.items() == null || req.items().isEmpty()) {
            throw new IllegalArgumentException("Purchase order must include at least one item");
        }
        for (PurchaseOrderService.PoItemInput item : req.items()) {
            if (item == null || item.variantId() == null) {
                throw new IllegalArgumentException("Purchase order item and variantId are required");
            }
            access.belongs(req.merchantId(), VARIANT, item.variantId());
        }
        return poService.createPurchaseOrder(req.merchantId(), req.supplierId(), req.warehouseId(), req.poNumber(), req.items());
    }

    @PostMapping("/purchase-orders/{id}/issue")
    public PurchaseOrderService.PurchaseOrder issuePo(@PathVariable UUID id) {
        verifyPurchaseOrder(id);
        return poService.issuePurchaseOrder(id);
    }

    @PostMapping("/purchase-orders/{id}/receive")
    public PurchaseOrderService.PurchaseOrder receivePo(
            @PathVariable UUID id,
            @RequestBody(required = false) Map<UUID, BigDecimal> receivedQuantities
    ) {
        verifyPurchaseOrder(id);
        if (receivedQuantities != null) receivedQuantities.keySet().forEach(variant -> access.belongs(access.owner(PURCHASE_ORDER, id), VARIANT, variant));
        return poService.receivePoItems(id, receivedQuantities);
    }
    private void verifyTransfer(UUID id) {
        UUID merchant = access.manage(TRANSFER, id);
        var order = transferService.getTransferOrder(id)
                .orElseThrow(() -> ApiException.notFound("Transfer order not found"));
        access.belongs(merchant, WAREHOUSE, order.sourceWarehouseId());
        access.belongs(merchant, WAREHOUSE, order.destinationWarehouseId());
        transferService.listTransferItems(id).forEach(item -> access.belongs(merchant, VARIANT, item.variantId()));
    }

    private void verifyPurchaseOrder(UUID id) {
        UUID merchant = access.manage(PURCHASE_ORDER, id);
        var order = poService.getPurchaseOrder(id)
                .orElseThrow(() -> ApiException.notFound("Purchase order not found"));
        access.belongs(merchant, WAREHOUSE, order.warehouseId());
        access.belongs(merchant, SUPPLIER, order.supplierId());
        poService.listPoItems(id).forEach(item -> access.belongs(merchant, VARIANT, item.variantId()));
    }
}
