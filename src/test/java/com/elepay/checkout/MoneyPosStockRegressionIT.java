package com.elepay.checkout;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.ledger.Ledger;
import com.elepay.merchanttools.inventory.*;
import com.elepay.merchanttools.pos.*;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Regressions for confirmed money, till and stock bugs. Each case failed before its fix. */
class MoneyPosStockRegressionIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired Ledger ledger;
    @Autowired JdbcClient db;
    @Autowired MandateService mandates;
    @Autowired PosOrderService orders;
    @Autowired PosCashierService cashiers;
    @Autowired PosTerminalService terminals;
    @Autowired PosOfflineSyncService offline;
    @Autowired ProductCatalogService catalog;
    @Autowired WarehouseService warehouses;
    @Autowired StockService stock;
    @Autowired StockTransferService transfers;
    @Autowired PlatformTransactionManager tm;
    @Autowired com.elepay.common.PlatformSettings settings;

    TestApi api; String ops, owner, customer; UUID merchant, customerId, till;
    PosCashierService.Cashier ama, kofi, boss;

    @BeforeEach void setUp() {
        api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        ops = api.token("ops-" + s, "ops"); owner = api.token("owner-" + s);
        var m = ok(api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Hunt " + s, "tradingName", "Hunt " + s,
                "kind", "merchant", "contactPhone", "0241112233")));
        merchant = UUID.fromString(m.body().get("id").asString());
        ok(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", ops, null,
                Map.of("decision", "approve", "feeBps", 0, "feeFixed", 0, "settlementDelayHours", 0)));
        customer = api.token("cust-" + s);
        customerId = api.enroll(ops, "cust-" + s, TestApi.uniquePhone(), "Kofi Buyer");
        till = terminals.registerTerminal(merchant, null, "SN-" + s, "PAX").id();
        ama = cashiers.registerCashier(merchant, "Ama", "1234", "A-" + s);
        kofi = cashiers.registerCashier(merchant, "Kofi", "1234", "K-" + s);
        boss = cashiers.registerCashier(merchant, "Boss", "9876", "M-" + s, "MANAGER", true);
    }

    static TestApi.Response ok(TestApi.Response r) { assertThat(r.status()).as(String.valueOf(r.body())).isEqualTo(200); return r; }
    static PosOrderService.OrderItemInput item(UUID variant, long price) {
        return new PosOrderService.OrderItemInput(variant, "Waakye", BigDecimal.ONE, price, 0, 0, "[]", null, null, null);
    }
    PosOrderService.PosOrder order(long price) {
        return orders.createOrder(merchant, null, till, ama.id(), null, List.of(item(null, price)), 0, 0, 0, "STANDARD");
    }
    PosOrderService.TenderResult momo(UUID order, long amount) {
        var r = orders.initiateTender(order, new PosOrderService.TenderRequest(TenderType.MOMO, amount, null, "0241000000", "mtn", null, null), "till");
        ok(api.call("POST", "/v1/ops/rails/recover", ops, null, null));
        return r;
    }
    long bal(String type, UUID id, String bucket) { return ledger.balance(Ledger.code(type, id, bucket, "GHS")); }

    @Test void secondMobileMoneyPaymentOnOneBill() {
        var o = order(10_000);
        momo(o.id(), 4_000);
        assertThat(orders.getOrder(o.id()).orElseThrow().paidPesewas()).as("first part paid").isEqualTo(4_000);
        var second = momo(o.id(), 6_000);
        var after = orders.getOrder(o.id()).orElseThrow();
        assertThat(after.status()).isEqualTo("PAID");
    }

    @Test void voidingPartPaidMomoBillRefundsCustomer() {
        var o = order(10_000);
        momo(o.id(), 4_000);
        assertThat(orders.getOrder(o.id()).orElseThrow().status()).isEqualTo("PARTIAL");
        var r = api.call("POST", "/v1/pos/orders/" + o.id() + "/void", owner, null, Map.of("reason", "Customer left",
                "managerBadgeNumber", boss.badgeNumber(), "managerPin", "9876", "refundPayments", true));
        assertThat(r.status()).as(String.valueOf(r.body())).isEqualTo(200);
        assertThat(db.sql("SELECT sum(r.amount) FROM refund r JOIN pos_checkout_link l ON l.order_id = :o JOIN checkout c ON c.reference = l.checkout_ref AND c.id = r.checkout_id")
                .param("o", o.id()).query(Long.class).single()).isEqualTo(4_000);
    }

    UUID mandate() {
        return UUID.fromString(ok(api.call("POST", "/v1/customers/mandates", customer, UUID.randomUUID().toString(),
                Map.of("merchantId", merchant.toString(), "maxAmountPesewas", 10_000, "frequency", "monthly", "consentReference", "S1")))
                .body().get("id").asString());
    }
    TestApi.Response charge(UUID mandate) {
        return api.call("POST", "/v1/merchants/" + merchant + "/mandates/" + mandate + "/charge", owner, UUID.randomUUID().toString(), Map.of("amount", 5_000));
    }
    void fund() {
        String acc = ledger.openSystem("system:clearing:hunt:GHS", "clearing", "GHS", true);
        ledger.post(Ledger.Posting.of("hunt", UUID.randomUUID().toString(), "test_fund", List.of(Ledger.Leg.debit(acc, 20_000),
                Ledger.Leg.credit(Ledger.code("customer", customerId, "available", "GHS"), 20_000))));
    }

    @Test void mandateMoneyReachesMerchantAvailableBalance() {
        fund();
        ok(charge(mandate()));
        ok(api.call("POST", "/v1/ops/settlements/run", api.token("fin-" + UUID.randomUUID(), "ops_admin"), null, Map.of("merchantId", merchant.toString())));
        assertThat(bal("merchant", merchant, "available")).isEqualTo(5_000);
        assertThat(bal("merchant", merchant, "pending")).isZero();
        ok(api.call("POST", "/v1/ops/settlements/run", api.token("fin-" + UUID.randomUUID(), "ops_admin"), null, Map.of("merchantId", merchant.toString())));
        assertThat(bal("merchant", merchant, "available")).as("settled once").isEqualTo(5_000);
    }

    @Test void monthlyMandateIsNotChargedTwiceByRetry() {
        UUID m = mandate();
        assertThat(charge(m).status()).isEqualTo(409);
        UUID schedule = db.sql("SELECT d.id FROM dunning_schedule d JOIN mandate_charge c ON c.id = d.charge_id WHERE c.mandate_id = :m").param("m", m).query(UUID.class).single();
        fund();
        ok(charge(m));
        mandates.progressDunning(schedule);
        assertThat(bal("customer", customerId, "available")).isEqualTo(15_000);
    }

    PosOfflineSyncService.SyncResult sync(UUID cashier, UUID variant, long price) {
        String k = UUID.randomUUID().toString();
        return offline.syncOfflineOrder(new PosOfflineSyncService.OfflineOrderPayload(k, k, merchant, null, till, cashier, null,
                List.of(item(variant, price)), 0, 0, 0, price,
                List.of(new PosOfflineSyncService.OfflinePayment(TenderType.CASH, price, null)), "REJECT_FLAGGED"));
    }

    @Test void offlineSaleKeepsThePriceTheCustomerPaid() {
        var r = sync(null, variant(1_200), 1_000); // sold offline at 10.00; price has since become 12.00
        var o = orders.getOrder(r.serverOrderId()).orElseThrow();
        assertThat(o.status()).isEqualTo("PAID");
        assertThat(o.totalPesewas()).isEqualTo(1_000);
        assertThat(r.status()).isEqualTo("CONFLICT_RESOLVED");
        assertThat(r.message()).contains("sold at GHS 10.00, price is now GHS 12.00");
    }

    @Test void offlineSaleSyncsAfterShiftChangeAndCountsInTheRightDrawer() {
        var amasShift = cashiers.openShift(till, ama.id(), merchant, 5_000, null);
        cashiers.closeShift(amasShift.id(), 6_000, null); // Ama's drawer holds 10.00 from a sale not synced yet
        var kofisShift = cashiers.openShift(till, kofi.id(), merchant, 5_000, null);
        var r = sync(ama.id(), null, 1_000);
        assertThat(r.status()).isEqualTo("SYNCED");
        var o = orders.getOrder(r.serverOrderId()).orElseThrow();
        assertThat(o.status()).isEqualTo("PAID");
        assertThat(o.cashierId()).isEqualTo(ama.id());
        assertThat(cashiers.getShift(amasShift.id()).orElseThrow().expectedCashPesewas()).isEqualTo(6_000);
        assertThat(cashiers.getShift(amasShift.id()).orElseThrow().cashDiscrepancyPesewas()).isZero();
        assertThat(cashiers.getShift(kofisShift.id()).orElseThrow().expectedCashPesewas()).isEqualTo(5_000);
    }

    @Test void onlineSaleStillUsesTheCataloguePriceAndTheOpenShift() {
        var v = variant(1_200);
        assertThat(orders.createOrder(merchant, null, till, null, null, List.of(item(v, 1)), 0, 0, 0, "STANDARD").totalPesewas()).isEqualTo(1_200);
        cashiers.openShift(till, kofi.id(), merchant, 0, null);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> order(1_000)).hasMessageContaining("active terminal shift");
    }

    UUID variant(long price) {
        var p = catalog.createProduct(merchant, catalog.createCategory(merchant, "C").id(), "Pie", "", "");
        return catalog.createVariant(merchant, p.id(), "PIE-" + UUID.randomUUID().toString().substring(0, 6), null, "Pie", "{}", 500L, price, true).id();
    }

    UUID[] transfer() {
        var p = catalog.createProduct(merchant, catalog.createCategory(merchant, "T").id(), "Rice", "", "");
        UUID a = catalog.createVariant(merchant, p.id(), "A-" + UUID.randomUUID().toString().substring(0, 6), null, "A", "{}", 1L, 2L, true).id();
        UUID b = catalog.createVariant(merchant, p.id(), "B-" + UUID.randomUUID().toString().substring(0, 6), null, "B", "{}", 1L, 2L, true).id();
        UUID src = warehouses.createWarehouse(merchant, null, "S" + UUID.randomUUID().toString().substring(0, 5), "S", "").id();
        UUID dst = warehouses.createWarehouse(merchant, null, "D" + UUID.randomUUID().toString().substring(0, 5), "D", "").id();
        for (UUID v : List.of(a, b)) stock.adjustStock(src, v, BigDecimal.TEN, MovementType.RECEIVED, null, "");
        UUID t = transfers.createTransferOrder(merchant, src, dst, List.of(new StockTransferService.TransferItemInput(a, BigDecimal.TEN),
                new StockTransferService.TransferItemInput(b, BigDecimal.TEN)), null, null).id();
        return new UUID[]{t, a, b, src};
    }

    @Test void transferWithOneMissingLineCanBeReceived() {
        UUID[] t = transfer();
        transfers.dispatchTransferOrder(t[0]);
        assertThat(transfers.receiveTransferOrder(t[0], Map.of(t[1], BigDecimal.TEN, t[2], BigDecimal.ZERO)).status()).isEqualTo("RECEIVED");
    }

    @Test void cancelDuringDispatchDoesNotLoseStock() throws Exception {
        UUID[] t = transfer();
        var result = new java.util.concurrent.atomic.AtomicReference<String>();
        Thread[] other = new Thread[1];
        new TransactionTemplate(tm).executeWithoutResult(s -> {
            transfers.dispatchTransferOrder(t[0]);
            other[0] = new Thread(() -> { try { result.set(transfers.cancelTransferOrder(t[0]).status()); } catch (RuntimeException e) { result.set("refused"); } });
            other[0].start();
            try { Thread.sleep(1500); } catch (InterruptedException e) { throw new RuntimeException(e); }
        });
        other[0].join();
        String status = transfers.getTransferOrder(t[0]).orElseThrow().status();
        assertThat(status).isEqualTo("DISPATCHED");
    }

    private void set(String key, String value) { settings.apply(key, value, settings.version(key), "checker", "maker", null, "test"); }

    @Test void consoleLimitsForLinksAndReservesTakeEffect() {
        Map<String, Object> link = Map.of("amount", 1_000, "expiresInMinutes", 20_000);
        String path = "/v1/merchants/" + merchant + "/checkouts";
        assertThat(api.call("POST", path, owner, UUID.randomUUID().toString(), link).status()).isEqualTo(400);
        try {
            set("checkout.max_expiry_minutes", "30000");
            set("checkout.max_reserve_bps", "8000");
            ok(api.call("POST", path, owner, UUID.randomUUID().toString(), link));
            ok(api.call("POST", path, owner, UUID.randomUUID().toString(),
                    Map.of("allocations", List.of(Map.of("merchantId", merchant.toString(), "kind", "sale", "amount", 1_000, "reserveBps", 7_000)))));
        } finally {
            set("checkout.max_expiry_minutes", "10080");
            set("checkout.max_reserve_bps", "5000");
        }
    }
}
