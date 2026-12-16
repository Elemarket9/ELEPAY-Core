package com.elepay.payout;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.identity.KillSwitchService;
import com.elepay.ledger.Ledger;
import com.elepay.rails.PaymentRail;
import com.elepay.rails.RailTransactions;
import com.elepay.rails.SimulatedRail;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

/**
 * A rail that reports SUCCEEDED after ELEPAY recorded a payment as failed. A failed payout releases its funds to
 * the owner's available balance; when the rail later says it paid after all, those funds must be taken back into a
 * hold, the owner's payouts must stop, and replaying the result must change nothing. A charge collected after it
 * failed must stay out of every merchant balance.
 */
class LateRailSuccessIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired Ledger ledger;
    @Autowired JdbcClient db;
    @Autowired SimulatedRail simulated;
    @Autowired RailTransactions rails;
    @Autowired KillSwitchService killSwitch;

    TestApi api;
    String ops, owner, s;
    UUID merchant;

    @BeforeEach
    void setUp() {
        api = new TestApi(port);
        s = UUID.randomUUID().toString().substring(0, 8);
        ops = api.token("ops-" + s, "ops");
        owner = api.token("owner-" + s);
        merchant = UUID.fromString(api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Late Co " + s,
                "tradingName", "Late Co " + s, "kind", "merchant", "contactPhone", "0241234567")).body().get("id").asString());
        api.call("POST", "/v1/ops/merchants/" + merchant + "/review", ops, null, Map.of("decision", "approve"));
        ledger.post(Ledger.Posting.of("test-funding", s, "platform_funding", List.of(
                Ledger.Leg.debit(Ledger.clearing("sandbox"), 100_000),
                Ledger.Leg.credit(available(), 100_000))));
        for (String[] dest : List.of(
                new String[]{"momo", "telecel", "233205550001", "Driver drv-declined"},
                new String[]{"momo", "mtn", "233245550005", "Driver drv-ok"})) {
            db.sql("""
                    INSERT INTO settlement_destination
                        (id, owner_type, owner_id, type, network, account_number, account_name, verification, verified_name, status, created_by, cooling_off_until)
                    VALUES (:id, 'merchant', :m, :t, :n, :a, :name, 'verified', :name, 'active', 'test', now() - interval '1 hour')""")
                    .param("id", UUID.randomUUID()).param("m", merchant).param("t", dest[0])
                    .param("n", dest[1]).param("a", dest[2]).param("name", dest[3]).update();
        }
    }

    @org.junit.jupiter.api.AfterEach
    void unfreeze() {
        if (killSwitch.isMerchantFrozen(merchant)) killSwitch.setMerchantFrozen(merchant, false, "test cleanup", "test");
    }

    String available() { return Ledger.code("merchant", merchant, "available", "GHS"); }
    String holding() { return Ledger.code("merchant", merchant, "holding", "GHS"); }

    Map<String, Object> declined(String ref, long amount) {
        return Map.of("reference", ref, "amount", amount, "type", "momo", "network", "telecel",
                "accountNumber", "0205550001", "accountName", "Driver drv-declined");
    }

    Map<String, Object> ok(String ref, long amount) {
        return Map.of("reference", ref, "amount", amount, "type", "momo", "network", "mtn",
                "accountNumber", "0245550005", "accountName", "Driver drv-ok");
    }

    TestApi.Response pay(Map<String, Object> item) {
        return api.call("POST", "/v1/merchants/" + merchant + "/payout-batches", owner, UUID.randomUUID().toString(),
                Map.of("description", "Payout " + item.get("reference"), "items", List.of(item)));
    }

    int callback(String railRef, String status, Long amount) {
        var signed = simulated.callback(railRef, status, amount);
        return api.http.post().uri("/v1/rails/sandbox/callbacks").header("x-sandbox-signature", signed.getKey())
                .header("Content-Type", "application/json").body(signed.getValue())
                .exchange((req, res) -> res.getStatusCode().value());
    }

    record RailRef(UUID id, String reference) {}

    RailRef railOf(String payoutRef) {
        return db.sql("SELECT t.id, t.reference FROM payout p JOIN rail_transaction t ON t.id = p.rail_tx WHERE p.reference = :r")
                .param("r", payoutRef).query((rs, i) -> new RailRef(rs.getObject(1, UUID.class), rs.getString(2))).single();
    }

    long opsItems(String kind, String subject) {
        return db.sql("SELECT count(*) FROM ops_item WHERE kind = :k AND subject = :s AND status = 'open'")
                .param("k", kind).param("s", subject).query(Long.class).single();
    }

    long payoutCount() {
        return db.sql("SELECT count(*) FROM payout WHERE owner_id = :o").param("o", merchant).query(Long.class).single();
    }

    @Test
    void failedPayoutThatSettlesLateIsTakenBackIntoAHoldAndStopsFurtherPayouts() {
        // 1. The payout fails and its funds are released back to available.
        var first = pay(declined("first", 20_000));
        assertThat(first.status()).as("payout: %s", first.body()).isEqualTo(200);
        JsonNode item = first.body().get("items").get(0);
        assertThat(item.get("status").asString()).isEqualTo("failed");
        String payoutRef = item.get("reference").asString();
        assertThat(ledger.balance(available())).isEqualTo(100_000);

        // 2. The owner withdraws the released funds again.
        var again = pay(ok("again", 60_000));
        assertThat(again.status()).isEqualTo(200);
        api.call("POST", "/v1/ops/rails/recover", ops, null, null);
        assertThat(ledger.balance(available())).isEqualTo(40_000);

        // 3. The first payout settles late: the rail says it paid after all.
        RailRef rail = railOf(payoutRef);
        long clearingBefore = ledger.balance(Ledger.clearing("sandbox"));
        assertThat(callback(rail.reference(), "succeeded", 20_000L)).isEqualTo(200);

        assertThat(ledger.balance(available())).isEqualTo(20_000);
        assertThat(ledger.balance(holding())).isEqualTo(20_000);
        assertThat(ledger.balance(Ledger.clearing("sandbox"))).isEqualTo(clearingBefore);
        assertThat(db.sql("SELECT status FROM rail_transaction WHERE id = :id").param("id", rail.id())
                .query(String.class).single()).isEqualTo("failed");
        assertThat(db.sql("SELECT late_success_at IS NOT NULL FROM rail_transaction WHERE id = :id")
                .param("id", rail.id()).query(Boolean.class).single()).isTrue();
        assertThat(opsItems("rail_status_conflict", "rail_tx:" + rail.reference())).isEqualTo(1);
        assertThat(opsItems("payout_late_success_held", "payout:" + payoutRef)).isEqualTo(1);
        assertThat(killSwitch.isMerchantFrozen(merchant)).isTrue();

        // 4. The owner cannot withdraw the held funds, nor anything else, nor retry the paid payout.
        long payoutsBefore = payoutCount();
        var blocked = pay(ok("blocked", 5_000));
        assertThat(blocked.status()).isEqualTo(403);
        assertThat(blocked.body().get("code").asString()).isEqualTo("MERCHANT_KILL_SWITCH_ACTIVE");
        assertThat(api.call("POST", "/v1/merchants/" + merchant + "/payouts/" + payoutRef + "/retry", owner,
                UUID.randomUUID().toString(), null).body().get("code").asString()).isEqualTo("payout_paid_late");
        // Even with the kill switch lifted, the hold alone stops payouts until operations resolve it.
        killSwitch.setMerchantFrozen(merchant, false, "test", "test");
        var stillBlocked = pay(ok("still-blocked", 5_000));
        assertThat(stillBlocked.status()).isEqualTo(409);
        assertThat(stillBlocked.body().get("code").asString()).isEqualTo("payouts_on_hold");
        assertThat(payoutCount()).isEqualTo(payoutsBefore);

        // 5. Replaying the late success (callback and status query) changes nothing.
        callback(rail.reference(), "succeeded", 20_000L);
        rails.apply(rail.id(), new PaymentRail.Result(PaymentRail.Status.SUCCEEDED, "SIM-" + rail.reference(),
                20_000L, "GHS", 0L, null, null), "query");
        rails.apply(rail.id(), new PaymentRail.Result(PaymentRail.Status.SUCCEEDED, "SIM-" + rail.reference(),
                20_000L, "GHS", 0L, null, "replayed"), "callback");
        assertThat(ledger.balance(available())).isEqualTo(20_000);
        assertThat(ledger.balance(holding())).isEqualTo(20_000);
        assertThat(db.sql("SELECT count(*) FROM journal_transaction WHERE idempotency_scope = 'payout-late-success-hold' AND idempotency_key = :k")
                .param("k", rail.id().toString()).query(Long.class).single()).isEqualTo(1);
        assertThat(opsItems("payout_late_success_held", "payout:" + payoutRef)).isEqualTo(1);
        assertThat(ledger.integrity().ok()).isTrue();
    }

    @Test
    void lateSuccessAfterTheOwnerSpentTheReleasedFundsRecordsTheShortfall() {
        var first = pay(declined("first", 30_000));
        String payoutRef = first.body().get("items").get(0).get("reference").asString();
        assertThat(first.body().get("items").get(0).get("status").asString()).isEqualTo("failed");
        // The owner withdraws everything, including the released 30,000.
        assertThat(pay(ok("all", 90_000)).status()).isEqualTo(200);
        api.call("POST", "/v1/ops/rails/recover", ops, null, null);
        assertThat(ledger.balance(available())).isEqualTo(10_000);
        long receivableBefore = ledger.account(Ledger.LATE_RAIL_SUCCESS_RECEIVABLE).map(Ledger.Account::balance).orElse(0L);

        RailRef rail = railOf(payoutRef);
        callback(rail.reference(), "succeeded", 30_000L);

        assertThat(ledger.balance(available())).isZero();
        assertThat(ledger.balance(holding())).isEqualTo(30_000);
        assertThat(ledger.account(Ledger.LATE_RAIL_SUCCESS_RECEIVABLE).orElseThrow().balance())
                .isEqualTo(receivableBefore - 20_000);
        assertThat(db.sql("SELECT details->>'shortfall' FROM ops_item WHERE kind = 'payout_late_success_held' AND subject = :s")
                .param("s", "payout:" + payoutRef).query(String.class).single()).isEqualTo("20000");

        rails.apply(rail.id(), new PaymentRail.Result(PaymentRail.Status.SUCCEEDED, "SIM-" + rail.reference(),
                30_000L, "GHS", 0L, null, null), "query");
        assertThat(ledger.balance(holding())).isEqualTo(30_000);
        assertThat(ledger.account(Ledger.LATE_RAIL_SUCCESS_RECEIVABLE).orElseThrow().balance())
                .isEqualTo(receivableBefore - 20_000);
        assertThat(ledger.integrity().ok()).isTrue();
    }

    @Test
    void chargeCollectedAfterItFailedIsKeptInSuspenseForRefund() {
        String sub = "cust-" + s;
        String token = api.token(sub);
        UUID customer = api.enroll(ops, sub, TestApi.uniquePhone(), "Late Payer");
        String wallet = Ledger.code("customer", customer, "available", "GHS");
        var topUp = api.call("POST", "/v1/wallet/topups", token, "topup-" + s,
                Map.of("amount", 7_500, "method", "momo", "phone", "0245550001", "network", "mtn"));
        assertThat(topUp.status()).as("topup: %s", topUp.body()).isEqualTo(200);
        UUID op = UUID.fromString(topUp.body().get("id").asString());
        assertThat(db.sql("SELECT status FROM wallet_operation WHERE id = :id").param("id", op)
                .query(String.class).single()).isEqualTo("failed");
        RailRef rail = db.sql("SELECT t.id, t.reference FROM wallet_operation o JOIN rail_transaction t ON t.id = o.rail_tx WHERE o.id = :id")
                .param("id", op).query((rs, i) -> new RailRef(rs.getObject(1, UUID.class), rs.getString(2))).single();
        long suspenseBefore = ledger.balance(Ledger.SUSPENSE);
        long clearingBefore = ledger.balance(Ledger.clearing("sandbox"));

        callback(rail.reference(), "succeeded", 7_500L);

        assertThat(ledger.balance(Ledger.SUSPENSE) - suspenseBefore).isEqualTo(7_500);
        assertThat(clearingBefore - ledger.balance(Ledger.clearing("sandbox"))).isEqualTo(7_500);
        assertThat(ledger.balance(wallet)).isZero();
        assertThat(db.sql("SELECT status FROM wallet_operation WHERE id = :id").param("id", op)
                .query(String.class).single()).isEqualTo("failed");
        assertThat(opsItems("late_charge_refund_due", "rail_tx:" + rail.reference())).isEqualTo(1);

        rails.apply(rail.id(), new PaymentRail.Result(PaymentRail.Status.SUCCEEDED, "SIM-" + rail.reference(),
                7_500L, "GHS", 0L, null, null), "query");
        assertThat(ledger.balance(Ledger.SUSPENSE) - suspenseBefore).isEqualTo(7_500);
        assertThat(ledger.integrity().ok()).isTrue();
    }

    @Test
    void topUpReturnDeliveredAfterItFailedIsCompletedOnce() {
        String sub = "ret-" + s;
        String token = api.token(sub);
        UUID customer = api.enroll(ops, sub, TestApi.uniquePhone(), "Late Return");
        String wallet = Ledger.code("customer", customer, "available", "GHS");
        // The payer's phone ends in 3: the simulated rail holds both the charge and the return until told otherwise.
        var topUp = api.call("POST", "/v1/wallet/topups", token, "topup-ret-" + s,
                Map.of("amount", 20_000, "method", "momo", "phone", "0245550003", "network", "mtn"));
        assertThat(topUp.status()).as("topup: %s", topUp.body()).isEqualTo(200);
        UUID op = UUID.fromString(topUp.body().get("id").asString());
        ledger.post(Ledger.Posting.of("fund-" + s, "fill", "topup", List.of(
                Ledger.Leg.debit(Ledger.clearing("sandbox"), 90_000),
                Ledger.Leg.credit(wallet, 90_000))));
        long inFlightBefore = ledger.balance(Ledger.REFUNDS_IN_FLIGHT);
        UUID charge = db.sql("SELECT rail_tx FROM wallet_operation WHERE id = :id").param("id", op)
                .query(UUID.class).single();
        // The charge settles but would breach the tier cap: the money is sent back and held in refunds_in_flight.
        rails.apply(charge, succeeded(charge, 20_000), "callback");
        assertThat(db.sql("SELECT status FROM wallet_operation WHERE id = :id").param("id", op)
                .query(String.class).single()).isEqualTo("returned");
        UUID ret = db.sql("""
                SELECT id FROM rail_transaction WHERE purpose = 'wallet_topup_refund' AND purpose_id = :id""")
                .param("id", op).query(UUID.class).single();
        rails.apply(ret, new PaymentRail.Result(PaymentRail.Status.FAILED, null, null, null, null, null, "Declined"),
                "callback");
        assertThat(ledger.balance(Ledger.REFUNDS_IN_FLIGHT) - inFlightBefore).isEqualTo(20_000);

        // The rail delivers the return after all, and the result is replayed.
        rails.apply(ret, succeeded(ret, 20_000), "callback");
        rails.apply(ret, succeeded(ret, 20_000), "query");

        assertThat(ledger.balance(Ledger.REFUNDS_IN_FLIGHT)).isEqualTo(inFlightBefore);
        assertThat(ledger.balance(wallet)).isEqualTo(90_000);
        assertThat(db.sql("SELECT count(*) FROM journal_transaction WHERE idempotency_scope = 'wallet-topup-refund-completion' AND idempotency_key = :k")
                .param("k", ret.toString()).query(Long.class).single()).isEqualTo(1);
        assertThat(opsItems("topup_return_paid_late", "wallet_operation:" + op)).isEqualTo(1);
        assertThat(ledger.integrity().ok()).isTrue();
    }

    /** A paid checkout and a rail refund of it that the rail declined; funds are kept in refunds_in_flight. */
    record FailedRefund(UUID refundId, UUID railTx) {}

    FailedRefund failedRailRefund(long amount) {
        var created = api.call("POST", "/v1/merchants/" + merchant + "/checkouts", owner, UUID.randomUUID().toString(),
                Map.of("description", "Order " + s, "allocations", List.of(
                        Map.of("merchantId", merchant, "kind", "sale", "amount", amount, "description", "Shoes"))));
        assertThat(created.status()).as("checkout: %s", created.body()).isEqualTo(200);
        String checkoutRef = created.body().get("reference").asString();
        assertThat(api.call("POST", "/v1/public/checkouts/" + checkoutRef + "/pay", null, UUID.randomUUID().toString(),
                Map.of("method", "momo", "phone", "0245550005", "network", "mtn")).status()).isEqualTo(200);
        api.call("POST", "/v1/ops/rails/recover", ops, null, null);
        var refund = api.call("POST", "/v1/merchants/" + merchant + "/checkouts/" + checkoutRef + "/allocations/0/refunds",
                owner, UUID.randomUUID().toString(), Map.of("amount", amount, "reason", "Customer requested refund"));
        assertThat(refund.status()).as("refund: %s", refund.body()).isEqualTo(200);
        UUID refundId = UUID.fromString(refund.body().get("id").asString());
        UUID railTx = db.sql("SELECT rail_tx FROM refund WHERE id = :id").param("id", refundId).query(UUID.class).single();
        rails.apply(railTx, new PaymentRail.Result(PaymentRail.Status.FAILED, null, null, null, null, null,
                "Declined"), "callback");
        assertThat(refundStatus(refundId)).isEqualTo("failed");
        return new FailedRefund(refundId, railTx);
    }

    String refundStatus(UUID refundId) {
        return db.sql("SELECT status FROM refund WHERE id = :id").param("id", refundId).query(String.class).single();
    }

    PaymentRail.Result succeeded(UUID railTx, long amount) {
        return new PaymentRail.Result(PaymentRail.Status.SUCCEEDED, "SIM-" + rails.find(railTx).orElseThrow().reference(),
                amount, "GHS", 0L, null, null);
    }

    @Test
    void refundPaidLateBeforeAnyRetryCompletesAndCanNoLongerBeRetried() {
        FailedRefund r = failedRailRefund(4_000);
        long inFlight = ledger.balance(Ledger.REFUNDS_IN_FLIGHT);

        rails.apply(r.railTx(), succeeded(r.railTx(), 4_000), "callback");
        rails.apply(r.railTx(), succeeded(r.railTx(), 4_000), "query");

        assertThat(refundStatus(r.refundId())).isEqualTo("completed");
        assertThat(inFlight - ledger.balance(Ledger.REFUNDS_IN_FLIGHT)).isEqualTo(4_000);
        var retry = api.call("POST", "/v1/merchants/" + merchant + "/refunds/" + r.refundId() + "/retry", owner,
                UUID.randomUUID().toString(), Map.of());
        assertThat(retry.status()).isEqualTo(409);
        assertThat(retry.body().get("code").asString()).isEqualTo("refund_not_retryable");
        assertThat(ledger.integrity().ok()).isTrue();
    }

    @Test
    void refundPaidLateAfterARetryIsRecordedAsPaidTwice() {
        FailedRefund r = failedRailRefund(3_000);
        var retry = api.call("POST", "/v1/merchants/" + merchant + "/refunds/" + r.refundId() + "/retry", owner,
                UUID.randomUUID().toString(), Map.of());
        assertThat(retry.status()).isEqualTo(200);
        api.call("POST", "/v1/ops/rails/recover", ops, null, null);
        assertThat(refundStatus(r.refundId())).isEqualTo("completed");
        long inFlight = ledger.balance(Ledger.REFUNDS_IN_FLIGHT);
        long receivable = ledger.account(Ledger.LATE_RAIL_SUCCESS_RECEIVABLE).map(Ledger.Account::balance).orElse(0L);
        String reference = db.sql("SELECT reference FROM refund WHERE id = :id").param("id", r.refundId())
                .query(String.class).single();

        rails.apply(r.railTx(), succeeded(r.railTx(), 3_000), "callback");
        rails.apply(r.railTx(), succeeded(r.railTx(), 3_000), "query");

        assertThat(ledger.balance(Ledger.REFUNDS_IN_FLIGHT)).isEqualTo(inFlight);
        assertThat(ledger.account(Ledger.LATE_RAIL_SUCCESS_RECEIVABLE).orElseThrow().balance())
                .isEqualTo(receivable - 3_000);
        assertThat(opsItems("refund_paid_twice", "refund:" + reference)).isEqualTo(1);
        assertThat(ledger.integrity().ok()).isTrue();
    }

    @Test
    void refundWhoseFirstAttemptWasPaidLateCannotBeRetriedAgain() {
        FailedRefund r = failedRailRefund(2_500);
        var retry = api.call("POST", "/v1/merchants/" + merchant + "/refunds/" + r.refundId() + "/retry", owner,
                UUID.randomUUID().toString(), Map.of());
        assertThat(retry.status()).isEqualTo(200);
        UUID second = db.sql("SELECT rail_tx FROM refund WHERE id = :id").param("id", r.refundId())
                .query(UUID.class).single();

        // While the retry is in flight, the first attempt turns out to have been paid after all.
        rails.apply(r.railTx(), succeeded(r.railTx(), 2_500), "callback");
        String reference = db.sql("SELECT reference FROM refund WHERE id = :id").param("id", r.refundId())
                .query(String.class).single();
        assertThat(opsItems("refund_paid_twice", "refund:" + reference)).isEqualTo(1);

        // The retry then fails: the customer already has the money, so a third attempt must not go out.
        rails.apply(second, new PaymentRail.Result(PaymentRail.Status.FAILED, null, null, null, null, null,
                "Declined"), "callback");
        assertThat(refundStatus(r.refundId())).isEqualTo("failed");
        var again = api.call("POST", "/v1/merchants/" + merchant + "/refunds/" + r.refundId() + "/retry", owner,
                UUID.randomUUID().toString(), Map.of());
        assertThat(again.status()).isEqualTo(409);
        assertThat(again.body().get("code").asString()).isEqualTo("refund_paid_late");
        assertThat(ledger.integrity().ok()).isTrue();
    }

    @Test
    void refundPaidLateAfterAFailedRetryCompletes() {
        FailedRefund r = failedRailRefund(1_500);
        api.call("POST", "/v1/merchants/" + merchant + "/refunds/" + r.refundId() + "/retry", owner,
                UUID.randomUUID().toString(), Map.of());
        UUID second = db.sql("SELECT rail_tx FROM refund WHERE id = :id").param("id", r.refundId())
                .query(UUID.class).single();
        rails.apply(second, new PaymentRail.Result(PaymentRail.Status.FAILED, null, null, null, null, null,
                "Declined"), "callback");
        long inFlight = ledger.balance(Ledger.REFUNDS_IN_FLIGHT);

        rails.apply(r.railTx(), succeeded(r.railTx(), 1_500), "callback");

        assertThat(refundStatus(r.refundId())).isEqualTo("completed");
        assertThat(inFlight - ledger.balance(Ledger.REFUNDS_IN_FLIGHT)).isEqualTo(1_500);
        assertThat(ledger.integrity().ok()).isTrue();
    }
}
