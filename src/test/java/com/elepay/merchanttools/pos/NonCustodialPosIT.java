package com.elepay.merchanttools.pos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.PostgresTestBase;
import com.elepay.common.ApiException;
import com.elepay.common.CustodyMode;
import com.elepay.common.PaymentCustody;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * A merchant pinned to NON_CUSTODIAL (the launch mode) can sell with cash and its own MoMo, card machine or
 * bank account, but nothing routes funds through ELEPAY; every sale still counts towards traction.
 */
class NonCustodialPosIT extends PostgresTestBase {

    @Autowired private JdbcClient db;
    @Autowired private PaymentCustody custody;
    @Autowired private PosOrderService orderService;
    @Autowired private PosTerminalService terminalService;
    @Autowired private PosCashierService cashierService;
    @Autowired private PosOfflineTransactionEngine offlineEngine;
    @Autowired private PosPaymentOptions paymentOptions;
    @Autowired private PosReconciliationService reconciliations;
    @Autowired private PosTractionService traction;

    private UUID merchantId;
    private UUID branchId;
    private UUID terminalId;
    private UUID cashierId;

    @BeforeEach
    void restaurantOnOwnRails() {
        merchantId = merchant("Mama Pat Chop Bar");
        branchId = UUID.randomUUID();
        db.sql("""
                INSERT INTO merchant_branch (id, merchant_id, name, city, region, country)
                VALUES (:id, :m, 'Osu', 'Accra', 'Greater Accra', 'GH')""")
                .param("id", branchId).param("m", merchantId).update();
        custody.setMerchantMode(merchantId, CustodyMode.NON_CUSTODIAL, "Launch pilot: own MoMo and card machine",
                "ops-admin-1");
        terminalId = terminalService.registerTerminal(merchantId, branchId,
                "SN-NC-" + UUID.randomUUID().toString().substring(0, 8), "Sunmi V2").id();
        cashierId = cashierService.registerCashier(merchantId, "Ama Cashier", "1234",
                "NC-" + UUID.randomUUID().toString().substring(0, 6)).id();
    }

    @Test
    @DisplayName("ELEPAY MoMo, card, GhQR, wallet and digital checkout are refused; nothing is created")
    void custodialTendersAreRefused() {
        var order = order(12_000L);
        for (TenderType custodial : List.of(TenderType.MOMO, TenderType.CARD, TenderType.GHQR, TenderType.WALLET)) {
            assertThatThrownBy(() -> orderService.initiateTender(order.id(),
                    new PosOrderService.TenderRequest(custodial, 12_000L, null, "0241234567", "mtn", null, null),
                    "cashier"))
                    .isInstanceOf(ApiException.class)
                    .satisfies(e -> {
                        assertThat(((ApiException) e).status()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
                        assertThat(((ApiException) e).code()).isEqualTo(PaymentCustody.ERROR_CODE);
                    });
        }
        assertThatThrownBy(() -> orderService.startDigital(order.id(), "cashier"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo(PaymentCustody.ERROR_CODE));

        assertThat(db.sql("SELECT count(*) FROM pos_checkout_link WHERE order_id = :o")
                .param("o", order.id()).query(Long.class).single()).isZero();
        assertThat(db.sql("SELECT count(*) FROM checkout WHERE collector_id = :m")
                .param("m", merchantId).query(Long.class).single()).isZero();
    }

    @Test
    @DisplayName("Cash and the restaurant's own rails are recorded; own-rail sales need the processor reference")
    void cashAndOwnRailsAreRecorded() {
        var cashOrder = order(5_000L);
        var paid = orderService.initiateTender(cashOrder.id(),
                new PosOrderService.TenderRequest(TenderType.CASH, 6_000L, null, null, null, null, null), "cashier");
        assertThat(paid.orderStatus()).isEqualTo("PAID");

        var momoOrder = order(8_000L);
        assertThatThrownBy(() -> orderService.initiateTender(momoOrder.id(),
                new PosOrderService.TenderRequest(TenderType.EXTERNAL_MOMO, 8_000L, null, null, null, null, " "),
                "cashier"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("reference_required"));
        var momo = orderService.initiateTender(momoOrder.id(),
                new PosOrderService.TenderRequest(TenderType.EXTERNAL_MOMO, 8_000L, null, null, null, null,
                        "MTN-" + UUID.randomUUID().toString().substring(0, 10)), "cashier");
        assertThat(momo.orderStatus()).isEqualTo("PAID");

        var options = paymentOptions.forMerchant(merchantId);
        assertThat(options.custodyMode()).isEqualTo(CustodyMode.NON_CUSTODIAL);
        assertThat(options.tenders()).extracting(PosPaymentOptions.TenderOption::tenderType)
                .containsExactly(TenderType.CASH, TenderType.BANK_TRANSFER, TenderType.EXTERNAL_MOMO,
                        TenderType.EXTERNAL_CARD, TenderType.EXTERNAL_POS);
        assertThat(options.tenders()).filteredOn(t -> t.tenderType() != TenderType.CASH)
                .allMatch(PosPaymentOptions.TenderOption::requiresReference);

        UUID licensedMerchant = merchant("Licensed Grill");
        assertThat(paymentOptions.forMerchant(licensedMerchant).tenders())
                .extracting(PosPaymentOptions.TenderOption::tenderType)
                .contains(TenderType.MOMO, TenderType.CARD, TenderType.GHQR, TenderType.WALLET);
    }

    @Test
    @DisplayName("Offline card authorisation is refused and stored offline sales never credit a merchant balance")
    void offlineCardEngineNeverCreditsANonCustodialMerchant() {
        String tid = "TID-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        assertThatThrownBy(() -> offlineEngine.processOfflineTransaction(
                new PosOfflineTransactionEngine.OfflineTransactionRequest(tid, merchantId, "000001", 3_500L, "GHS",
                        "5812", "402234******7890", "071", OffsetDateTime.now())))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo(PaymentCustody.ERROR_CODE));

        // A sale stored before the merchant was pinned non-custodial stays queued, not posted.
        UUID queued = UUID.randomUUID();
        db.sql("""
                INSERT INTO pos_offline_transaction_queue (
                    id, terminal_id, merchant_id, offline_stan, auth_code, amount_pesewas, currency, mcc,
                    masked_pan, entry_mode, stored_at, sync_status, created_at, updated_at)
                VALUES (:id, :tid, :m, '000002', 'OFF-ABC123', 2500, 'GHS', '5812',
                        '402234******7890', '071', now(), 'PENDING_SYNC', now(), now())""")
                .param("id", queued).param("tid", tid).param("m", merchantId).update();

        var result = offlineEngine.syncTerminalBatch(merchantId, tid);
        assertThat(result.syncedCount()).isZero();
        assertThat(result.heldCount()).isEqualTo(1);
        assertThat(result.outcomes()).singleElement()
                .satisfies(o -> {
                    assertThat(o.syncStatus()).isEqualTo(PosOfflineTransactionEngine.HELD_NON_CUSTODIAL);
                    assertThat(o.ledgerTxId()).isNull();
                });
        assertThat(db.sql("SELECT sync_status FROM pos_offline_transaction_queue WHERE id = :id")
                .param("id", queued).query(String.class).single()).isEqualTo("PENDING_SYNC");
    }

    @Test
    @DisplayName("Per-merchant custody changes need a reason, an existing merchant, and are audited")
    void merchantCustodyChanges() {
        assertThat(custody.merchantCustody(merchantId).effectiveMode()).isEqualTo(CustodyMode.NON_CUSTODIAL);
        assertThatThrownBy(() -> custody.setMerchantMode(merchantId, CustodyMode.CUSTODIAL, " ", "ops-admin-1"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("reason_required"));
        assertThatThrownBy(() -> custody.setMerchantMode(UUID.randomUUID(), CustodyMode.NON_CUSTODIAL, "x", "ops"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).status()).isEqualTo(HttpStatus.NOT_FOUND));

        // The test deployment is licensed (custodial), so the merchant can be moved onto ELEPAY rails.
        var moved = custody.setMerchantMode(merchantId, CustodyMode.CUSTODIAL, "Signed ELEPAY merchant agreement",
                "ops-admin-2");
        assertThat(moved.effectiveMode()).isEqualTo(CustodyMode.CUSTODIAL);
        assertThat(custody.isCustodial(merchantId)).isTrue();
        assertThat(db.sql("SELECT count(*) FROM audit_log WHERE action = 'payments.custody_mode_changed' AND subject = :s")
                .param("s", "merchant:" + merchantId).query(Long.class).single()).isEqualTo(2L);
    }

    @Test
    @DisplayName("End-of-day reconciliation against own statements, and the traction report built from it")
    void reconciliationAndTraction() {
        var cashOrder = order(5_000L);
        orderService.initiateTender(cashOrder.id(),
                new PosOrderService.TenderRequest(TenderType.CASH, 5_000L, null, null, null, null, null), "cashier");
        var momoOrder = order(8_000L);
        orderService.initiateTender(momoOrder.id(),
                new PosOrderService.TenderRequest(TenderType.EXTERNAL_MOMO, 8_000L, null, null, null, null,
                        "MTN-" + UUID.randomUUID().toString().substring(0, 10)), "cashier");
        LocalDate today = LocalDate.now(PosDailyReportService.ACCRA);

        // Custodial tenders are not declared at end of day.
        assertThatThrownBy(() -> reconciliations.submit(new PosReconciliationService.SubmitRequest(
                merchantId, null, today, Map.of(TenderType.MOMO, 1L), null, null), "owner"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("tender_not_declarable"));

        // Forgetting the MoMo statement shows as a variance, not a pass.
        var partial = reconciliations.submit(new PosReconciliationService.SubmitRequest(
                merchantId, null, today, Map.of(TenderType.CASH, 5_000L), null, null), "owner");
        assertThat(partial.status()).isEqualTo("VARIANCE");
        assertThat(partial.lines()).filteredOn(l -> l.tenderType().equals("EXTERNAL_MOMO"))
                .singleElement().satisfies(l -> assertThat(l.variancePesewas()).isEqualTo(-8_000L));

        var matched = reconciliations.submit(new PosReconciliationService.SubmitRequest(
                merchantId, null, today, Map.of(TenderType.CASH, 5_000L, TenderType.EXTERNAL_MOMO, 8_000L),
                null, "Drawer counted, MoMo statement checked"), "owner");
        assertThat(matched.status()).isEqualTo("MATCHED");
        assertThat(matched.revision()).isEqualTo(2);
        assertThat(matched.recordedTotalPesewas()).isEqualTo(13_000L);
        assertThat(matched.lines()).filteredOn(l -> l.tenderType().equals("EXTERNAL_MOMO"))
                .singleElement().satisfies(l -> assertThat(l.referencedCount()).isEqualTo(1));

        assertThatThrownBy(() -> reconciliations.submit(new PosReconciliationService.SubmitRequest(
                merchantId, branchId, today, Map.of(TenderType.CASH, 5_000L), null, null), "branch-manager"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("reconciliation_scope_conflict"));
        assertThat(reconciliations.list(merchantId, null, today, today)).hasSize(1);

        var report = traction.forMerchant(merchantId, null, today, today);
        assertThat(report.custodyMode()).isEqualTo(CustodyMode.NON_CUSTODIAL);
        assertThat(report.summary().recordedGmvPesewas()).isEqualTo(13_000L);
        assertThat(report.summary().paymentCount()).isEqualTo(2);
        assertThat(report.summary().paidOrderCount()).isEqualTo(2);
        assertThat(report.summary().averageOrderValuePesewas()).isEqualTo(6_500L);
        assertThat(report.summary().cashPesewas()).isEqualTo(5_000L);
        assertThat(report.summary().externalPesewas()).isEqualTo(8_000L);
        assertThat(report.summary().externalReferencedPesewas()).isEqualTo(8_000L);
        assertThat(report.summary().elepayCollectedPesewas()).isZero();
        assertThat(report.summary().referencedSharePercent()).isEqualByComparingTo(new BigDecimal("100.0"));
        assertThat(report.summary().activeMerchants()).isEqualTo(1);
        assertThat(report.summary().activeBranches()).isEqualTo(1);
        assertThat(report.reconciliation().matchedDays()).isEqualTo(1);
        assertThat(report.reconciliation().matchedSharePercent()).isEqualByComparingTo(new BigDecimal("100.0"));
        assertThat(report.monthly()).singleElement()
                .satisfies(m -> assertThat(m.recordedGmvPesewas()).isEqualTo(13_000L));
        assertThat(report.disclosure()).contains("does not collect, hold or settle");

        var platform = traction.platform(today, today);
        assertThat(platform.merchantId()).isNull();
        assertThat(platform.summary().recordedGmvPesewas()).isGreaterThanOrEqualTo(13_000L);
        assertThat(platform.summary().activeMerchants()).isGreaterThanOrEqualTo(1);

        assertThatThrownBy(() -> traction.forMerchant(merchantId, null, today, today.minusDays(1)))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("invalid_range"));
    }

    private PosOrderService.PosOrder order(long amount) {
        return orderService.createOrder(merchantId, branchId, terminalId, cashierId, null,
                List.of(new PosOrderService.OrderItemInput(null, "Banku and tilapia", BigDecimal.ONE, amount,
                        0L, 0L, "[]", null, "MAIN", null)),
                0L, 0L, 0L, "DINE_IN");
    }

    private UUID merchant(String name) {
        UUID id = UUID.randomUUID();
        db.sql("""
                INSERT INTO merchant (
                    id, legal_name, trading_name, kind, status, contact_phone,
                    merchant_code, fee_bps, fee_fixed, settlement_delay_hours, created_by
                ) VALUES (:id, :name, :name, 'merchant', 'active', '0241234567', :code, 0, 0, 24, 'system')""")
                .param("id", id).param("name", name)
                .param("code", String.format("%06d", (int) (Math.random() * 900_000 + 100_000)))
                .update();
        return id;
    }
}
