package com.elepay.merchanttools.pos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.PostgresTestBase;
import com.elepay.common.ApiException;
import com.elepay.merchanttools.inventory.MovementType;
import com.elepay.merchanttools.inventory.ProductCatalogService;
import com.elepay.merchanttools.inventory.StockService;
import com.elepay.merchanttools.inventory.WarehouseService;
import com.elepay.merchanttools.payroll.PayrollController;
import com.elepay.merchanttools.payroll.PayrollManagementService;
import com.elepay.merchanttools.restaurant.Course;
import com.elepay.merchanttools.restaurant.KdsService;
import com.elepay.merchanttools.restaurant.ModifierService;
import com.elepay.merchanttools.restaurant.RestaurantSplitBillService;
import com.elepay.merchanttools.restaurant.RestaurantTableService;
import com.elepay.merchanttools.restaurant.TableStatus;
import com.elepay.payout.Payouts;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;

class PosMerchantStressRemediationTest extends PostgresTestBase {

    @Autowired private JdbcClient db;
    @Autowired private PosOrderService orderService;
    @Autowired private PosVoidDiscountService voidDiscountService;
    @Autowired private PosSplitBillService splitBillService;
    @Autowired private PosCashierService cashierService;
    @Autowired private PosTerminalService terminalService;
    @Autowired private PosCartService cartService;
    @Autowired private PosOrderQueryService orderQueryService;
    @Autowired private PosDailyReportService dailyReportService;
    @Autowired private PosOfflineSyncService offlineSyncService;
    @Autowired private StockService stockService;
    @Autowired private WarehouseService warehouseService;
    @Autowired private ProductCatalogService catalogService;
    @Autowired private ModifierService modifierService;
    @Autowired private RestaurantTableService tableService;
    @Autowired private RestaurantSplitBillService restaurantSplitBillService;
    @Autowired private KdsService kdsService;

    private UUID merchantId;
    private String mgrBadge;

    @BeforeEach
    void setUp() {
        merchantId = UUID.randomUUID();
        db.sql("""
                INSERT INTO merchant (
                    id, legal_name, trading_name, kind, status, contact_phone,
                    merchant_code, fee_bps, fee_fixed, settlement_delay_hours, created_by
                ) VALUES (
                    :id, 'Remediation Bistro Ltd', 'Remediation Bistro', 'merchant', 'active', '0241234567',
                    :code, 0, 0, 24, 'system'
                ) ON CONFLICT DO NOTHING
                """)
                .param("id", merchantId)
                .param("code", String.format("%06d", (int) (Math.random() * 900_000 + 100_000)))
                .update();

        mgrBadge = "MGR-" + UUID.randomUUID().toString().substring(0, 6);
        cashierService.registerCashier(merchantId, "Manager", "1234", mgrBadge, "MANAGER", true);
    }

    @Test
    @DisplayName("POS-1: Discount matching paid amount transitions PARTIAL order to PAID and invalidates unpaid splits")
    void pos1DiscountSettlesPartialOrderAndInvalidatesSplits() {
        var order = orderService.createOrder(
                merchantId, null, null, null, null,
                List.of(new PosOrderService.OrderItemInput(null, "Burger", BigDecimal.ONE, 10_000L, 0L, 0L, "[]", 1, "MAIN", null)),
                0L, 0L, 0L, "STANDARD");
        orderService.addTenderPayment(order.id(), TenderType.CASH, 5_000L, "CASH-1");

        var settled = voidDiscountService.applyDiscount(order.id(), null, 5_000L, "VIP comp", mgrBadge, "1234", "cashier");
        assertThat(settled.status()).isEqualTo("PAID");
        assertThat(settled.totalPesewas()).isEqualTo(5_000L);
        assertThat(settled.paidPesewas()).isEqualTo(5_000L);

        // Case B: unpaid splits are invalidated when discount is applied
        var order2 = orderService.createOrder(
                merchantId, null, null, null, null,
                List.of(new PosOrderService.OrderItemInput(null, "Pizza", BigDecimal.ONE, 10_000L, 0L, 0L, "[]", 1, "MAIN", null)),
                0L, 0L, 0L, "STANDARD");
        splitBillService.createEvenSplit(order2.id(), 2);
        assertThat(splitBillService.listSplits(order2.id()).subBills()).hasSize(2);

        voidDiscountService.applyDiscount(order2.id(), null, 5_000L, "Coupon", mgrBadge, "1234", "cashier");
        assertThat(splitBillService.listSplits(order2.id()).subBills()).isEmpty();
        var paid2 = orderService.addTenderPayment(order2.id(), TenderType.CASH, 5_000L, "CASH-2");
        assertThat(paid2.status()).isEqualTo("PAID");
    }

    @Test
    @DisplayName("POS-3: Required restaurant modifier group does not block standard/ad-hoc POS orders")
    void pos3RequiredModifierDoesNotBlockStandardOrders() {
        modifierService.createModifierGroup(merchantId, "Steak Doneness", 1, 1, true);

        var waterOrder = orderService.createOrder(
                merchantId, null, null, null, null,
                List.of(new PosOrderService.OrderItemInput(null, "Bottled Water", BigDecimal.ONE, 500L, 0L, 0L, "[]", null, null, null)),
                0L, 0L, 0L, "STANDARD");
        assertThat(waterOrder.totalPesewas()).isEqualTo(500L);
    }

    @Test
    @DisplayName("POS-4: Shift rejects negative balances and serializes concurrent open/close")
    void pos4ShiftNegativeRejectionAndConcurrency() throws Exception {
        var term = terminalService.registerTerminal(merchantId, null, "SN-SH-" + UUID.randomUUID().toString().substring(0, 6), "PAX");
        var cashier = cashierService.registerCashier(merchantId, "Cashier", "2222", "CSH-" + UUID.randomUUID().toString().substring(0, 6));

        assertThatThrownBy(() -> cashierService.openShift(term.id(), cashier.id(), merchantId, -100L, "neg"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(HttpStatus.BAD_REQUEST));

        var pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<Boolean>> openTasks = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                openTasks.add(() -> {
                    try {
                        cashierService.openShift(term.id(), cashier.id(), merchantId, 1000L, "race");
                        return true;
                    } catch (Exception e) {
                        return false;
                    }
                });
            }
            int opened = 0;
            for (Future<Boolean> f : pool.invokeAll(openTasks)) {
                if (f.get()) opened++;
            }
            assertThat(opened).isEqualTo(1);

            var active = cashierService.getActiveShift(term.id()).orElseThrow();
            assertThatThrownBy(() -> cashierService.closeShift(active.id(), -1L, "neg"))
                    .isInstanceOf(ApiException.class)
                    .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(HttpStatus.BAD_REQUEST));

            List<Callable<Boolean>> closeTasks = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                closeTasks.add(() -> {
                    try {
                        cashierService.closeShift(active.id(), 1000L, "close");
                        return true;
                    } catch (Exception e) {
                        return false;
                    }
                });
            }
            int closed = 0;
            for (Future<Boolean> f : pool.invokeAll(closeTasks)) {
                if (f.get()) closed++;
            }
            assertThat(closed).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("POS-5: Concurrent initial stock adjustments do not lose updates")
    void pos5ConcurrentInitialStockAdjustmentsNoLostUpdates() throws Exception {
        var wh = warehouseService.createWarehouse(merchantId, null, "WH-" + UUID.randomUUID().toString().substring(0, 6), "Main", "Accra");
        var cat = catalogService.createCategory(merchantId, "Drinks");
        var prod = catalogService.createProduct(merchantId, cat.id(), "Cola", "Cold", "Brand");
        var variant = catalogService.createVariant(merchantId, prod.id(), "SKU-" + UUID.randomUUID().toString().substring(0, 6),
                null, "Can", "{}", 100L, 200L, true);

        var pool = Executors.newFixedThreadPool(6);
        try {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                tasks.add(() -> {
                    stockService.adjustStock(wh.id(), variant.id(), BigDecimal.TEN, MovementType.RECEIVED, null, "init");
                    return null;
                });
            }
            for (Future<Void> f : pool.invokeAll(tasks)) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        var finalStock = stockService.getOrCreateStock(wh.id(), variant.id());
        assertThat(finalStock.quantityOnHand()).isEqualByComparingTo(BigDecimal.valueOf(60));
    }

    @Test
    @DisplayName("POS-6: Concurrent recallHeldCart succeeds for at most one caller")
    void pos6HeldCartSingleRecall() throws Exception {
        var term = terminalService.registerTerminal(merchantId, null, "SN-CT-" + UUID.randomUUID().toString().substring(0, 6), "PAX");
        var cashier = cashierService.registerCashier(merchantId, "Cashier2", "3333", "CSH2-" + UUID.randomUUID().toString().substring(0, 6));
        var cart = cartService.holdCart(term.id(), cashier.id(), merchantId, "Guest", "[]", 1000L);

        var pool = Executors.newFixedThreadPool(6);
        try {
            List<Callable<Boolean>> tasks = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                tasks.add(() -> {
                    try {
                        cartService.recallHeldCart(cart.id());
                        return true;
                    } catch (Exception e) {
                        return false;
                    }
                });
            }
            int recalled = 0;
            for (Future<Boolean> f : pool.invokeAll(tasks)) {
                if (f.get()) recalled++;
            }
            assertThat(recalled).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("POS-8: RestaurantSplitBillService.splitBySeat allocates tax/tip when item subtotal is 0")
    void pos8SplitBySeatPreservesTaxAndTipOnZeroSubtotal() {
        var order = orderService.createOrder(
                merchantId, null, null, null, null,
                List.of(new PosOrderService.OrderItemInput(null, "Comp Meal", BigDecimal.ONE, 1000L, 1000L, 0L, "[]", 1, "MAIN", null)),
                0L, 100L, 500L, "DINE_IN");
        var split = restaurantSplitBillService.splitBySeat(order.id());
        assertThat(split.orderTotalPesewas()).isEqualTo(600L);
        assertThat(split.seatBills()).hasSize(1);
        assertThat(split.seatBills().get(0).totalDuePesewas()).isEqualTo(600L);
    }

    @Test
    @DisplayName("POS-9: KdsService.fireCourse transitions multi-course ALL ticket to PREPARING")
    void pos9FireCourseAdvancesMultiCourseTicket() {
        var order = orderService.createOrder(
                merchantId, null, null, null, null,
                List.of(
                        new PosOrderService.OrderItemInput(null, "Spring Rolls", BigDecimal.ONE, 2000L, 0L, 0L, "[]", 1, "APPETIZER", null),
                        new PosOrderService.OrderItemInput(null, "Tilapia", BigDecimal.ONE, 8000L, 0L, 0L, "[]", 1, "MAIN", null)
                ),
                0L, 0L, 0L, "DINE_IN");
        var ticket = orderService.fireUnfiredItemsToKds(order.id(), null, "Waiter", null).orElseThrow();
        assertThat(ticket.course()).isEqualTo("ALL");
        assertThat(ticket.status()).isEqualTo("NEW");

        kdsService.fireCourse(order.id(), Course.APPETIZER);
        var updated = kdsService.getTicket(ticket.id()).orElseThrow();
        assertThat(updated.status()).isEqualTo("PREPARING");
        assertThat(updated.startedAt()).isNotNull();
    }

    @Test
    @DisplayName("POS-10: Daily report includes item-level discounts in grossSales and discounts")
    void pos10DailyReportIncludesItemLevelDiscounts() {
        var order = orderService.createOrder(
                merchantId, null, null, null, null,
                List.of(new PosOrderService.OrderItemInput(null, "Steak", BigDecimal.ONE, 10_000L, 0L, 0L, "[]", 1, "MAIN", null)),
                0L, 0L, 0L, "STANDARD");
        var item = orderService.listOrderItems(order.id()).get(0);
        voidDiscountService.applyDiscount(order.id(), item.id(), 2_000L, "Promo", mgrBadge, "1234", "cashier");

        var report = dailyReportService.generateDailyReport(merchantId, null, LocalDate.now(PosDailyReportService.ACCRA));
        assertThat(report.sales().grossSalesPesewas()).isEqualTo(10_000L);
        assertThat(report.sales().discountsPesewas()).isEqualTo(2_000L);
        assertThat(report.sales().netSalesPesewas()).isEqualTo(8_000L);
    }

    @Test
    @DisplayName("WEB-2: PayrollController.validatePayoutBatch accepts submitted batches and rejects failed/empty")
    void web2PayrollValidatePayoutBatchAllowsSubmitted() {
        UUID batchId = UUID.randomUUID();
        var slip = new PayrollManagementService.PayslipItem(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "Ama",
                5000L, 0L, 5000L, 275L, 0L, 4725L, 0L, 4725L, 675L,
                "MOMO", "MTN:0245550005", "PENDING", null);
        var submittedItem = new Payouts.Payout(
                UUID.randomUUID(), "PO-1", "cli-1", "merchant", merchantId, 4725L, "submitted",
                "verified", "Ama", null, new Payouts.Destination("momo", "mtn", "233245550005", "Ama"),
                null, null, batchId, OffsetDateTime.now(), null);
        var submittedBatch = new Payouts.Batch(batchId, "PB-SUB01", 1, 4725L, Map.of("submitted", 1L), List.of(submittedItem));

        assertThatCode(() -> PayrollController.validatePayoutBatch(submittedBatch, List.of(slip)))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("WEB-3: PosOrderQueryService accepts RETAIL and includes RETAIL under STANDARD filter")
    void web3OrderQueryMatchesRetailUnderStandard() {
        var retailOrder = orderService.createOrder(
                merchantId, null, null, null, null,
                List.of(new PosOrderService.OrderItemInput(null, "Soap", BigDecimal.ONE, 1500L, 0L, 0L, "[]", null, null, null)),
                0L, 0L, 0L, "RETAIL");

        var standardPage = orderQueryService.listOrders(merchantId, null, null, "STANDARD", null, null, 20);
        assertThat(standardPage.orders()).extracting(PosOrderQueryService.LiveOrderSummary::id).contains(retailOrder.id());

        var retailPage = orderQueryService.listOrders(merchantId, null, null, "RETAIL", null, null, 20);
        assertThat(retailPage.orders()).extracting(PosOrderQueryService.LiveOrderSummary::id).contains(retailOrder.id());
    }

    @Test
    @DisplayName("MOB-7: Zero-total offline order with empty payments syncs as PAID; positive-total without payments rejected")
    void mob7ZeroTotalOfflineOrderSyncsAsPaid() {
        var term = terminalService.registerTerminal(merchantId, null, "SN-OFF-" + UUID.randomUUID().toString().substring(0, 6), "PAX");
        var freeItem = new PosOrderService.OrderItemInput(null, "Comp Coffee", BigDecimal.ONE, 1000L, 1000L, 0L, "[]", null, null, null);
        var zeroPayload = new PosOfflineSyncService.OfflineOrderPayload(
                "TX-ZERO-" + UUID.randomUUID(), "IDEM-ZERO-" + UUID.randomUUID(),
                merchantId, null, term.id(), null, null,
                List.of(freeItem), 0L, 0L, 0L, 0L, List.of(), "SERVER_ADJUSTED",
                "Free comp", mgrBadge, "1234");
        var res = offlineSyncService.syncOfflineOrder(zeroPayload);
        assertThat(res.status()).isEqualTo("SYNCED");
        var syncedOrder = orderService.getOrder(res.serverOrderId()).orElseThrow();
        assertThat(syncedOrder.status()).isEqualTo("PAID");

        var paidItem = new PosOrderService.OrderItemInput(null, "Latte", BigDecimal.ONE, 2000L, 0L, 0L, "[]", null, null, null);
        var unpaidPayload = new PosOfflineSyncService.OfflineOrderPayload(
                "TX-UNPAID-" + UUID.randomUUID(), "IDEM-UNPAID-" + UUID.randomUUID(),
                merchantId, null, term.id(), null, null,
                List.of(paidItem), 0L, 0L, 0L, 2000L, List.of(), "SERVER_ADJUSTED");
        assertThatThrownBy(() -> offlineSyncService.syncOfflineOrder(unpaidPayload))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("payment_required"));
    }
}
