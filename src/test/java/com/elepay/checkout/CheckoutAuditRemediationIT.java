package com.elepay.checkout;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.ledger.Ledger;
import com.elepay.merchant.MerchantAccess;
import com.elepay.rails.RailEvents;
import com.elepay.rails.SimulatedRail;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class CheckoutAuditRemediationIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired Ledger ledger;
    @Autowired JdbcClient db;
    @Autowired CheckoutService checkoutService;
    @Autowired MerchantAccess merchantAccess;
    @Autowired SimulatedRail simulated;
    @Autowired ApplicationEventPublisher events;
    @Autowired org.springframework.transaction.PlatformTransactionManager txManager;
    @Autowired(required = false) com.elepay.identity.KillSwitchService killSwitchService;

    TestApi api;
    String ops, mpOwner, sellerOwner, customerToken;
    UUID marketplace, seller, customer;

    @BeforeEach
    void setUp() {
        if (killSwitchService != null) {
            killSwitchService.setModuleEnabled("consumer-wallet", true, "test setup", "test");
            killSwitchService.setModuleEnabled("mandates", true, "test setup", "test");
        }
        api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        ops = api.token("ops-" + s, "ops");
        mpOwner = api.token("mp-" + s);
        sellerOwner = api.token("seller-" + s);
        marketplace = createMerchant(mpOwner, "MP " + s, "marketplace", 0);
        seller = createMerchant(sellerOwner, "Seller " + s, "merchant", 0);

        String code = api.call("GET", "/v1/merchants/" + seller, sellerOwner, null, null)
                .body().get("merchantCode").asString();
        assertThat(api.call("POST", "/v1/merchants/" + marketplace + "/sellers", mpOwner, null,
                Map.of("merchantCode", code)).status()).isEqualTo(200);
        assertThat(api.call("POST", "/v1/merchants/" + seller + "/marketplaces/" + marketplace + "/accept",
                sellerOwner, null, null).status()).isEqualTo(200);

        String custSub = "cust-" + s;
        customerToken = api.token(custSub);
        customer = api.enroll(ops, custSub, TestApi.uniquePhone(), "Ama Buyer");
        fundCustomerWallet(20_000L);
    }

    UUID createMerchant(String owner, String name, String kind, int feeBps) {
        var created = api.call("POST", "/v1/merchants", owner, null, Map.of(
                "legalName", name + " Ltd", "tradingName", name, "kind", kind, "contactPhone", "0241234567"));
        assertThat(created.status()).isEqualTo(200);
        UUID id = UUID.fromString(created.body().get("id").asString());
        assertThat(api.call("POST", "/v1/ops/merchants/" + id + "/review", ops, null,
                Map.of("decision", "approve", "feeBps", feeBps, "feeFixed", 0, "settlementDelayHours", 0))
                .body().get("status").asString()).isEqualTo("active");
        return id;
    }

    void fundCustomerWallet(long amount) {
        var topUp = api.call("POST", "/v1/wallet/topups", customerToken, "topup-" + UUID.randomUUID(),
                Map.of("amount", amount, "method", "momo", "phone", "0245550005", "network", "mtn"));
        assertThat(topUp.status()).as("topup: %s", topUp.body()).isEqualTo(200);
        api.call("POST", "/v1/ops/rails/recover", ops, null, null);
        assertThat(ledger.balance(Ledger.code("customer", customer, "available", "GHS")))
                .as("wallet balance after topup+recover").isEqualTo(amount);
    }

    String createPaidReserveCheckout(long amount, int reserveBps) {
        var created = api.call("POST", "/v1/merchants/" + marketplace + "/checkouts", mpOwner,
                UUID.randomUUID().toString(),
                Map.of("description", "Reserve Order", "allocations", List.of(
                        Map.of("merchantId", seller, "kind", "sale", "amount", amount,
                                "description", "Item", "reserveBps", reserveBps))));
        assertThat(created.status()).isEqualTo(200);
        String ref = created.body().get("reference").asString();
        var paid = api.call("POST", "/v1/checkouts/" + ref + "/pay/wallet", customerToken,
                UUID.randomUUID().toString(), null);
        assertThat(paid.status()).as("pay/wallet: %s", paid.body()).isEqualTo(200);
        return ref;
    }

    @Test
    void dueSettlementIsNotHiddenByFiveHundredFutureAllocations() {
        db.sql("UPDATE merchant SET settlement_delay_hours = 24 WHERE id = :seller")
                .param("seller", seller).update();
        String ready = createPaidReserveCheckout(5_000L, 0);
        UUID blocker = UUID.fromString("00000000-0000-0000-0000-000000000001");
        db.sql("UPDATE checkout SET paid_at = now() - interval '2 days' WHERE reference = :ref")
                .param("ref", ready).update();
        db.sql("""
                INSERT INTO checkout (id, reference, collector_id, status, subtotal, expires_at, paid_at, created_by)
                VALUES (:id, :reference, :collector, 'paid', 500, now() + interval '1 day', now(), 'test')
                """).param("id", blocker).param("reference", "future-" + seller)
                .param("collector", marketplace).update();
        try {
            db.sql("""
                    INSERT INTO checkout_allocation (checkout_id, line, merchant_id, kind, amount, merchant_fee, pending_amount)
                    SELECT :id, n, :seller, 'sale', 1, 0, 1 FROM generate_series(1, 500) AS n
                    """).param("id", blocker).param("seller", seller).update();

            var delivered = api.call("POST", "/v1/merchants/" + marketplace + "/checkouts/" + ready + "/deliveries",
                    mpOwner, null, Map.of("lines", List.of(0)));
            assertThat(delivered.status()).as("%s", delivered.body()).isEqualTo(200);
            db.sql("""
                    UPDATE checkout_allocation SET delivered_at = now() - interval '2 days'
                    WHERE checkout_id = (SELECT id FROM checkout WHERE reference = :ref)
                    """).param("ref", ready).update();
            assertThat(checkoutService.settleDue(false, seller)).hasSize(1);
            assertThat(db.sql("""
                    SELECT a.pending_amount FROM checkout_allocation a JOIN checkout c ON c.id = a.checkout_id
                    WHERE c.reference = :ref
                    """).param("ref", ready).query(Long.class).single()).isZero();
            assertThat(db.sql("SELECT count(*) FROM checkout_allocation WHERE checkout_id = :id AND pending_amount = 1")
                    .param("id", blocker).query(Long.class).single()).isEqualTo(500L);
        } finally {
            db.sql("DELETE FROM checkout_allocation WHERE checkout_id = :id").param("id", blocker).update();
            db.sql("DELETE FROM checkout WHERE id = :id").param("id", blocker).update();
        }
    }

    @Test
    @DisplayName("Finding 1: Seller and merchant owner cannot unilaterally release retained reserve; ops can")
    void testSellerCannotSelfReleaseReserve() {
        String ref = createPaidReserveCheckout(5_000L, 2000); // 1,000 reserved

        // Seller attempts to release their own reserve -> rejected with 403 (ops only)
        var sellerAttempt = api.call("POST",
                "/v1/merchants/" + seller + "/checkouts/" + ref + "/allocations/0/release-reserve",
                sellerOwner, null, Map.of("amount", 1_000L, "reason", "self-release"));
        assertThat(sellerAttempt.status()).isEqualTo(403);
        assertThat(ledger.balance(Ledger.code("merchant", seller, "reserved", "GHS"))).isEqualTo(1_000L);

        // Marketplace owner also cannot unilaterally release retained reserve -> rejected with 403
        var mpAttempt = api.call("POST",
                "/v1/merchants/" + marketplace + "/checkouts/" + ref + "/allocations/0/release-reserve",
                mpOwner, null, Map.of("amount", 1_000L, "reason", "owner-release"));
        assertThat(mpAttempt.status()).isEqualTo(403);
        assertThat(ledger.balance(Ledger.code("merchant", seller, "reserved", "GHS"))).isEqualTo(1_000L);

        // Ops releases reserve -> succeeds
        var opsRelease = api.call("POST",
                "/v1/merchants/" + marketplace + "/checkouts/" + ref + "/allocations/0/release-reserve",
                ops, UUID.randomUUID().toString(), Map.of("amount", 1_000L, "reason", "approved release"));
        assertThat(opsRelease.status()).isEqualTo(200);
        assertThat(ledger.balance(Ledger.code("merchant", seller, "reserved", "GHS"))).isEqualTo(0L);
    }

    @Test
    @DisplayName("Period sales totals cover every sale paid in the dates, by currency, net of refunds and fees")
    void transactionSummaryTotalsTheWholePeriodByCurrency() {
        java.util.List<UUID> fixtures = new java.util.ArrayList<>();
        try {
            java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneOffset.UTC);
            UUID ghs = UUID.randomUUID(), usd = UUID.randomUUID(), old = UUID.randomUUID(), open = UUID.randomUUID();
            insertSummaryCheckout(fixtures, ghs, "paid", "GHS", "now()");
            insertSummaryCheckout(fixtures, usd, "paid", "USD", "now()");
            insertSummaryCheckout(fixtures, old, "paid", "GHS", "now() - interval '40 days'");
            insertSummaryCheckout(fixtures, open, "open", "GHS", "NULL");
            db.sql("""
                    INSERT INTO checkout_allocation (checkout_id, line, merchant_id, kind, amount, merchant_fee, refunded,
                        refunded_fee, commission, processing_fee, refunded_platform_fee, pending_amount)
                    VALUES (:ghs, 0, :seller, 'sale', 10000, 200, 1000, 20, 300, 100, 0, 0),
                           (:usd, 0, :seller, 'sale', 5000, 0, 0, 0, 0, 0, 0, 0),
                           (:old, 0, :seller, 'sale', 7000, 0, 0, 0, 0, 0, 0, 0),
                           (:open, 0, :seller, 'sale', 9000, 0, 0, 0, 0, 0, 0, 0)""")
                    .param("ghs", ghs).param("usd", usd).param("old", old).param("open", open).param("seller", seller)
                    .update();
            // 150 more GHS sales today: more than the latest-100 transaction list, all counted in the period.
            for (int i = 0; i < 150; i++) {
                UUID extra = UUID.randomUUID();
                insertSummaryCheckout(fixtures, extra, "paid", "GHS", "now()");
                db.sql("""
                        INSERT INTO checkout_allocation (checkout_id, line, merchant_id, kind, amount, merchant_fee, pending_amount)
                        VALUES (:id, 0, :seller, 'sale', 100, 0, 0)""").param("id", extra).param("seller", seller).update();
            }

            String path = "/v1/merchants/" + seller + "/transactions/summary?from=" + today.minusDays(1) + "&to=" + today.plusDays(1);
            var summary = api.call("GET", path, sellerOwner, null, null);
            assertThat(summary.status()).as("%s", summary.body()).isEqualTo(200);
            assertThat(summary.body().get("fromDate").asString()).isEqualTo(today.minusDays(1).toString());
            var totals = summary.body().get("totals");
            assertThat(totals).hasSize(2);
            var cedis = totals.get(0);
            assertThat(cedis.get("currency").asString()).isEqualTo("GHS");
            assertThat(cedis.get("lines").asLong()).isEqualTo(151L);
            assertThat(cedis.get("sales").asLong()).isEqualTo(25_000L);
            assertThat(cedis.get("refunded").asLong()).isEqualTo(1_000L);
            assertThat(cedis.get("elepayFees").asLong()).isEqualTo(180L);
            assertThat(cedis.get("marketplaceFees").asLong()).isEqualTo(400L);
            assertThat(cedis.get("net").asLong()).isEqualTo(23_420L);
            var dollars = totals.get(1);
            assertThat(dollars.get("currency").asString()).isEqualTo("USD");
            assertThat(dollars.get("sales").asLong()).isEqualTo(5_000L);
            assertThat(dollars.get("net").asLong()).isEqualTo(5_000L);

            String earlier = "/v1/merchants/" + seller + "/transactions/summary?from=" + today.minusDays(45)
                    + "&to=" + today.minusDays(30);
            var before = api.call("GET", earlier, sellerOwner, null, null);
            assertThat(before.status()).isEqualTo(200);
            assertThat(before.body().get("totals")).hasSize(1);
            assertThat(before.body().get("totals").get(0).get("sales").asLong()).isEqualTo(7_000L);

            assertThat(api.call("GET", "/v1/merchants/" + seller + "/transactions/summary?from=" + today
                    + "&to=" + today.minusDays(1), sellerOwner, null, null).status()).isEqualTo(400);
            assertThat(api.call("GET", path, api.token("stranger-" + UUID.randomUUID()), null, null).status())
                    .isIn(403, 404);
        } finally {
            // These hand-made checkouts have no journal entries; remove them so ledger reconciliation in later
            // tests sharing this database is not thrown off.
            if (!fixtures.isEmpty()) {
                db.sql("DELETE FROM checkout_allocation WHERE checkout_id IN (:ids)").param("ids", fixtures).update();
                db.sql("DELETE FROM checkout WHERE id IN (:ids)").param("ids", fixtures).update();
            }
        }
    }

    private void insertSummaryCheckout(java.util.List<UUID> fixtures, UUID id, String status, String currency, String paidAt) {
        fixtures.add(id);
        db.sql("INSERT INTO checkout (id, reference, collector_id, status, subtotal, currency, expires_at, paid_at, created_by) "
                + "VALUES (:id, :ref, :collector, :status, 1, :currency, now() + interval '1 day', " + paidAt + ", 'test')")
                .param("id", id).param("ref", "SUM-" + id).param("collector", marketplace).param("status", status)
                .param("currency", currency).update();
    }

    @Test
    @DisplayName("Finding 2: Full refund on unsettled allocation with reserveBps > 0 and available == 0 succeeds")
    void testFullRefundPullsFromReservedWhenAvailableIsZero() {
        String ref = createPaidReserveCheckout(5_000L, 2000); // 4,000 pending, 1,000 reserved, 0 available
        assertThat(ledger.balance(Ledger.code("merchant", seller, "available", "GHS"))).isEqualTo(0L);

        var refund = api.call("POST",
                "/v1/merchants/" + marketplace + "/checkouts/" + ref + "/allocations/0/refunds",
                mpOwner, UUID.randomUUID().toString(),
                Map.of("amount", 5_000L, "reason", "full refund with reserve"));
        assertThat(refund.status()).isEqualTo(200);
        assertThat(ledger.balance(Ledger.code("merchant", seller, "pending", "GHS"))).isEqualTo(0L);
        assertThat(ledger.balance(Ledger.code("merchant", seller, "reserved", "GHS"))).isEqualTo(0L);
        assertThat(ledger.balance(Ledger.code("merchant", seller, "available", "GHS"))).isEqualTo(0L);

        Long reserveReleased = db.sql("""
                SELECT a.reserve_released FROM checkout_allocation a
                JOIN checkout c ON c.id = a.checkout_id WHERE c.reference = :r AND a.line = 0""")
                .param("r", ref).query(Long.class).single();
        assertThat(reserveReleased).isEqualTo(1_000L);
        assertThat(ledger.integrity().ok()).isTrue();

        var refunds = api.call("GET", "/v1/merchants/" + marketplace + "/refunds", mpOwner, null, null);
        assertThat(refunds.status()).isEqualTo(200);
        assertThat(refunds.body().get(0).get("currency").asString()).isEqualTo("GHS");
    }

    @Test
    @DisplayName("Finding 3: Releasing reserve before settleDue increments pending_amount so settleDue moves it to available")
    void testReleaseReserveBeforeSettleDueDoesNotStrandFunds() {
        String ref = createPaidReserveCheckout(5_000L, 2000); // 4,000 pending, 1,000 reserved

        // Ops releases reserve before delivery confirmation / settlement
        var rel = api.call("POST",
                "/v1/merchants/" + marketplace + "/checkouts/" + ref + "/allocations/0/release-reserve",
                ops, UUID.randomUUID().toString(), Map.of("amount", 1_000L, "reason", "early release"));
        assertThat(rel.status()).isEqualTo(200);

        // Confirm delivery and run settleDue
        var delivered = api.call("POST", "/v1/merchants/" + marketplace + "/checkouts/" + ref + "/deliveries",
                mpOwner, null, Map.of("lines", List.of(0)));
        assertThat(delivered.status()).isEqualTo(200);

        checkoutService.settleDue(true, seller);

        assertThat(ledger.balance(Ledger.code("merchant", seller, "pending", "GHS"))).isEqualTo(0L);
        assertThat(ledger.balance(Ledger.code("merchant", seller, "reserved", "GHS"))).isEqualTo(0L);
        assertThat(ledger.balance(Ledger.code("merchant", seller, "available", "GHS"))).isEqualTo(5_000L);
        assertThat(ledger.integrity().ok()).isTrue();
    }

    @Test
    @DisplayName("Finding 8: resetProcessing followed by RailEvents.Succeeded completes checkout without NPE")
    void testOnRailSucceededAfterResetProcessingDoesNotThrowNpe() {
        var created = api.call("POST", "/v1/merchants/" + marketplace + "/checkouts", mpOwner,
                UUID.randomUUID().toString(),
                Map.of("description", "Reset Race", "allocations", List.of(
                        Map.of("merchantId", seller, "kind", "sale", "amount", 5_000L, "description", "Item"))));
        assertThat(created.status()).isEqualTo(200);
        String ref = created.body().get("reference").asString();

        var pay = api.call("POST", "/v1/public/checkouts/" + ref + "/pay", null,
                UUID.randomUUID().toString(),
                Map.of("method", "momo", "phone", "0241112233", "network", "mtn"));
        assertThat(pay.status()).isEqualTo(200);
        UUID attemptId = UUID.fromString(pay.body().get("attemptId").asString());
        UUID railTxId = checkoutService.railTxOf(attemptId);

        // Reset processing while rail_transaction is in flight must be rejected with 409 rail_in_flight (prevents double-charge)
        var reset = api.call("POST", "/v1/merchants/" + marketplace + "/checkouts/" + ref + "/reset-payment",
                mpOwner, null, null);
        assertThat(reset.status()).isEqualTo(409);

        // Even if payment_method is NULL on checkout, late RailEvents.Succeeded must fall back to payment_attempt.method without NPE
        db.sql("UPDATE checkout SET payment_method = NULL WHERE reference = :ref").param("ref", ref).update();
        new org.springframework.transaction.support.TransactionTemplate(txManager).executeWithoutResult(status ->
                events.publishEvent(new RailEvents.Succeeded(
                        railTxId, "sandbox", "charge", "checkout", attemptId, 5_000L, 0L)));

        var status = api.call("GET", "/v1/public/checkouts/" + ref + "/status", null, null, null);
        assertThat(status.status()).isEqualTo(200);
        assertThat(status.body().get("status").asString()).isEqualTo("paid");
        assertThat(status.body().get("method").asString()).isEqualTo("momo");
    }

    @Test
    @DisplayName("Finding 9: CheckoutService.settleDue parameterizes DEFERRED_REVENUE and REVENUE by currency")
    void testSettleDueMultiCurrencyUsd() {
        UUID checkoutId = UUID.randomUUID();
        String ref = "EP-USD-" + UUID.randomUUID().toString().substring(0, 8);
        String clearingUsd = ledger.openSystem("system:clearing:card:USD", "clearing", "USD", true);
        String sellerPendingUsd = ledger.open("merchant", seller, "pending", "USD");
        String deferredUsd = ledger.openSystem("system:deferred_revenue:USD", "deferred_revenue", "USD", true);
        long revUsdBefore = ledger.balance("system:revenue:USD");

        var posted = ledger.post(Ledger.Posting.of("test-usd-checkout", checkoutId.toString(), "checkout_payment", List.of(
                Ledger.Leg.debit(clearingUsd, 10_000L),
                Ledger.Leg.credit(sellerPendingUsd, 9_500L),
                Ledger.Leg.credit(deferredUsd, 500L)
        )));

        db.sql("""
                INSERT INTO checkout (id, reference, collector_id, status, subtotal, currency, payment_method,
                                      customer_fee, total_paid, journal_tx, paid_at, expires_at, created_by)
                VALUES (:id, :ref, :col, 'paid', 10000, 'USD', 'card', 0, 10000, :tx, now(), now() + interval '1 hour', 'test')""")
                .param("id", checkoutId).param("ref", ref).param("col", marketplace).param("tx", posted.transactionId()).update();
        db.sql("""
                INSERT INTO checkout_allocation (checkout_id, line, merchant_id, kind, description, amount,
                    merchant_fee, pending_amount, fee_deferred, hold_until_delivered)
                VALUES (:id, 0, :m, 'sale', 'USD item', 10000, 500, 9500, 500, false)""")
                .param("id", checkoutId).param("m", seller).update();

        var batches = checkoutService.settleDue(true, seller, checkoutId);
        assertThat(batches).hasSize(1);
        assertThat(batches.getFirst().currency()).isEqualTo("USD");
        var listed = api.call("GET", "/v1/merchants/" + seller + "/settlements", sellerOwner, null, null);
        assertThat(listed.status()).isEqualTo(200);
        assertThat(listed.body()).hasSize(1);
        assertThat(listed.body().get(0).get("currency").asString()).isEqualTo("USD");
        assertThat(listed.body().get(0).get("amount").asLong()).isEqualTo(9_500L);

        // A refund on a USD checkout is listed in dollars for both the marketplace and the seller.
        db.sql("""
                INSERT INTO refund (id, reference, checkout_id, line, amount, fee_returned, destination, status,
                                    journal_tx, created_by)
                VALUES (:id, :ref, :checkout, 0, 2500, 0, 'wallet', 'completed', :tx, 'test')""")
                .param("id", UUID.randomUUID()).param("ref", "RF-" + ref).param("checkout", checkoutId)
                .param("tx", posted.transactionId()).update();
        for (var view : List.of(Map.entry(marketplace, mpOwner), Map.entry(seller, sellerOwner))) {
            var refunds = api.call("GET", "/v1/merchants/" + view.getKey() + "/refunds", view.getValue(), null, null);
            assertThat(refunds.status()).isEqualTo(200);
            assertThat(refunds.body().get(0).get("reference").asString()).isEqualTo("RF-" + ref);
            assertThat(refunds.body().get(0).get("currency").asString()).isEqualTo("USD");
            assertThat(refunds.body().get(0).get("amount").asLong()).isEqualTo(2_500L);
        }

        String merchantCheckout = "/v1/merchants/" + marketplace + "/checkouts";
        var checkoutList = api.call("GET", merchantCheckout, mpOwner, null, null);
        assertThat(checkoutList.status()).isEqualTo(200);
        assertThat(checkoutList.body().get(0).get("reference").asString()).isEqualTo(ref);
        assertThat(checkoutList.body().get(0).get("currency").asString()).isEqualTo("USD");
        var collectorDetail = api.call("GET", merchantCheckout + "/" + ref, mpOwner, null, null);
        assertThat(collectorDetail.status()).isEqualTo(200);
        assertThat(collectorDetail.body().get("currency").asString()).isEqualTo("USD");
        assertThat(collectorDetail.body().get("totalPaid").asLong()).isEqualTo(10_000L);

        var sellerDetail = api.call("GET", "/v1/merchants/" + seller + "/checkouts/" + ref, sellerOwner, null, null);
        assertThat(sellerDetail.status()).isEqualTo(200);
        assertThat(sellerDetail.body().get("currency").asString()).isEqualTo("USD");
        assertThat(sellerDetail.body().get("totalPaid").isNull()).isTrue();
        assertThat(sellerDetail.body().get("lines")).hasSize(1);


        assertThat(ledger.balance(Ledger.code("merchant", seller, "available", "USD"))).isEqualTo(9_500L);
        assertThat(ledger.balance("system:revenue:USD")).isEqualTo(revUsdBefore + 500L);
        assertThat(ledger.integrity().ok()).isTrue();
    }

    @Test
    @DisplayName("Finding 12: PublicCheckouts.pay ignores remoteAddr in idempotency scope and MandateService requires Idempotency-Key")
    void testPublicCheckoutIpIndependentIdempotencyAndMandateKeyRequired() {
        var created = api.call("POST", "/v1/merchants/" + marketplace + "/checkouts", mpOwner,
                UUID.randomUUID().toString(),
                Map.of("description", "Idem IP", "allocations", List.of(
                        Map.of("merchantId", seller, "kind", "sale", "amount", 4_000L, "description", "Item"))));
        String ref = created.body().get("reference").asString();
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = Map.of("method", "momo", "phone", "0241112233", "network", "mtn");

        // Verify idempotency row scope does NOT contain IP address
        var first = api.call("POST", "/v1/public/checkouts/" + ref + "/pay", null, key, body);
        assertThat(first.status()).isEqualTo(200);
        Long scopeCount = db.sql("SELECT count(*) FROM idempotent_request WHERE scope = :s AND key = :k")
                .param("s", "checkout-pay:" + ref).param("k", key).query(Long.class).single();
        assertThat(scopeCount).isEqualTo(1L);

        // MandateService.createMandate without Idempotency-Key -> 400
        var noKeyMandate = api.call("POST", "/v1/customers/mandates", customerToken, null,
                Map.of("merchantId", seller.toString(), "maxAmountPesewas", 5000,
                        "frequency", "monthly", "consentReference", "SUB-NO-KEY"));
        assertThat(noKeyMandate.status()).isEqualTo(400);
    }
}
