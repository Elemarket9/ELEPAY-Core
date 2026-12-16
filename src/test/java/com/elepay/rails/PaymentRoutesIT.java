package com.elepay.rails;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.elepay.common.OpsQueue;
import com.elepay.identity.KillSwitchService;
import com.elepay.ledger.Ledger;
import com.elepay.security.MakerCheckerService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/** Real routes table, approvals, switches and payment lifecycle, over two stand-in connections. */
class PaymentRoutesIT extends PostgresTestBase {
    @Autowired PaymentRoutes routes;
    @Autowired JdbcClient db;
    @Autowired ObjectMapper json;
    @Autowired OpsQueue ops;
    @Autowired Audit audit;
    @Autowired Ledger ledger;
    @Autowired KillSwitchService killSwitch;
    @Autowired PlatformTransactionManager tm;
    @LocalServerPort int port;

    /** Routes and their history cannot be deleted, so each test uses a network of its own. */
    private final String network = "net-" + UUID.randomUUID().toString().substring(0, 8);
    private final Hub hubA = new Hub("hub-a");
    private final Hub hubB = new Hub("hub-b");
    private NetworkHealthDetector health;
    private RailRegistry registry;
    private RailTransactions payments;
    private MakerCheckerService makerChecker;
    private TransactionTemplate tx;

    static final class Hub implements PaymentRail {
        final String name;
        final List<String> sent = new ArrayList<>();
        Status answer = Status.PENDING;
        boolean payouts = true;

        Hub(String name) { this.name = name; }

        @Override public String name() { return name; }
        @Override public boolean supports(String direction, String channel, String network) {
            return payouts || !"payout".equals(direction);
        }
        private Result send(String reference) {
            sent.add(reference);
            return new Result(answer, "R-" + reference, null, null, null, null, null);
        }
        @Override public Result charge(Charge c) { return send(c.reference()); }
        @Override public Result payout(Payout p) { return send(p.reference()); }
        @Override public Result refund(Refund r) { return send(r.reference()); }
        @Override public Result query(String d, String reference, String r) { return Result.unknown("no answer"); }
        @Override public Callback verifyCallback(Map<String, String> h, String b) { throw new UnsupportedOperationException(); }
        @Override public boolean callbacksAreAuthoritative() { return false; }
    }

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(tm);
        health = new NetworkHealthDetector(db);
        registry = new RailRegistry(List.of(hubA, hubB), "");
        registry.setRouting(routes, health);
        payments = new RailTransactions(db, json, registry, event -> {}, ops, ledger, tm, false, null, killSwitch);
        payments.setHealth(health);
        var handler = new PaymentRouteChangeHandler(routes, registry, network, "");
        makerChecker = new MakerCheckerService(db, audit, ops, json, killSwitch, List.of(handler));
    }

    private MakerCheckerService.Proposal propose(String main, String backup, boolean enabled, int version) {
        return makerChecker.propose(PaymentRouteChangeHandler.ACTION, "payment_route", "momo:" + network, null,
                PaymentRouteChangeHandler.payload(new PaymentRoutes.Change("momo", network, main, backup, 100, 0,
                        enabled, version)), "new agreement", "ops-maker");
    }

    private void approve(MakerCheckerService.Proposal p, String by) {
        tx.executeWithoutResult(s -> makerChecker.approve(p.id(), by, null));
    }

    private RailTransactions.RailTx pay(String direction) {
        var created = tx.execute(s -> payments.create("ignored", direction, "route-test", UUID.randomUUID(), 1_000,
                RailTransactions.Request.momo("233241234567", network, "test")));
        return payments.submit(created.id());
    }

    @Test
    void livePaymentsFollowARouteOnlyAfterASecondPersonApproves() {
        assertThat(payments.available("charge", "momo", network)).as("no connection has this name").isFalse();
        var p = propose("hub-a", "hub-b", true, 0);
        assertThat(payments.available("charge", "momo", network)).as("proposed only").isFalse();
        assertThatThrownBy(() -> approve(p, "ops-maker")).hasMessageContaining("cannot approve their own");
        assertThat(payments.available("charge", "momo", network)).isFalse();

        approve(p, "ops-checker");

        assertThat(pay("charge").rail()).isEqualTo("hub-a");
        assertThat(hubA.sent).hasSize(1);
        assertThat(hubB.sent).isEmpty();
        var h = routes.history("momo", network);
        assertThat(h).hasSize(1);
        assertThat(h.getFirst().proposedBy()).isEqualTo("ops-maker");
        assertThat(h.getFirst().approvedBy()).isEqualTo("ops-checker");
        assertThatThrownBy(() -> db.sql("UPDATE payment_route_history SET main_rail = 'x'").update()).isNotNull();
        assertThatThrownBy(() -> db.sql("DELETE FROM payment_route").update()).isNotNull();
    }

    @Test
    void theBackupTakesNewPaymentsWhileTheMainIsDownAndNothingIsSentTwice() {
        approve(propose("hub-a", "hub-b", true, 0), "ops-checker");
        hubA.answer = PaymentRail.Status.UNKNOWN;
        var uncertain = List.of(pay("charge"), pay("charge"), pay("charge"));
        assertThat(hubB.sent).as("an uncertain payment is never sent again elsewhere").isEmpty();

        assertThat(pay("charge").rail()).isEqualTo("hub-b");

        for (var t : uncertain) {
            payments.submit(t.id());
            assertThat(payments.find(t.id()).orElseThrow().rail()).isEqualTo("hub-a");
            assertThat(hubB.sent).doesNotContain(t.reference());
        }
        assertThat(hubA.sent).hasSize(3);
    }

    @Test
    void theBackupDoesWhatTheMainCannot() {
        hubA.payouts = false;
        approve(propose("hub-a", "hub-b", true, 0), "ops-checker");
        assertThat(registry.select("charge", "momo", network)).isEqualTo("hub-a");
        assertThat(registry.select("payout", "momo", network)).isEqualTo("hub-b");
    }

    @Test
    void switchingMobileMoneyOffStopsItWhateverTheConnectionIsCalled() {
        approve(propose("hub-a", null, true, 0), "ops-checker");
        killSwitch.setModuleEnabled(KillSwitchService.MOBILE_MONEY_COLLECTIONS, false, "incident", "ops-admin-1");
        try {
            assertThat(payments.available("charge", "momo", network)).isFalse();
            assertThatThrownBy(() -> pay("charge")).hasMessageContaining("temporarily switched off");
            assertThat(payments.available("charge", "card", "card")).as("no card connection here").isFalse();
        } finally {
            killSwitch.setModuleEnabled(KillSwitchService.MOBILE_MONEY_COLLECTIONS, true, "resolved", "ops-admin-1");
        }
        assertThat(payments.available("charge", "momo", network)).isTrue();
        assertThat(hubA.sent).isEmpty();
    }

    @Test
    void aStaleOrImpossibleChangeIsRefusedAtApproval() {
        var first = propose("hub-a", null, true, 0);
        var second = propose("hub-b", null, true, 0);
        approve(first, "ops-checker");
        assertThatThrownBy(() -> approve(second, "ops-checker")).hasMessageContaining("changed after the proposal");
        assertThat(makerChecker.getProposal(second.id()).status()).isEqualTo("PENDING");
        assertThatThrownBy(() -> approve(propose("not-there", null, true, 1), "ops-checker"))
                .isInstanceOf(ApiException.class).hasMessageContaining("not installed");
        assertThatThrownBy(() -> approve(propose("hub-a", "hub-a", true, 1), "ops-checker"))
                .hasMessageContaining("different connection");
        assertThat(registry.select("charge", "momo", network)).isEqualTo("hub-a");

        approve(propose("hub-a", null, false, 1), "ops-checker");
        assertThat(payments.available("charge", "momo", network)).as("switched off").isFalse();
        assertThat(routes.history("momo", network)).hasSize(2);
    }

    @Test
    void onlyAnAdministratorCanProposeAndOpsCanLook() {
        var api = new TestApi(port);
        var body = Map.of("channel", "bank", "mainRail", "nowhere", "costBps", 0, "costFixed", 0, "enabled", true,
                "expectedVersion", 0, "reason", "test");
        String support = api.token("support-1", "ops");
        assertThat(api.call("GET", "/v1/ops/payment-routes", support, null, null).status()).isEqualTo(200);
        assertThat(api.call("POST", "/v1/ops/payment-routes/changes", support, null, body).status()).isEqualTo(403);
        var bad = api.call("POST", "/v1/ops/payment-routes/changes", api.token("ops-admin-1", "ops_admin"), null, body);
        assertThat(bad.status()).isEqualTo(400);
        assertThat(bad.body().path("code").asString()).isEqualTo("invalid_route");
        assertThat(api.call("GET", "/v1/ops/payment-routes", null, null, null).status()).isEqualTo(401);
    }
}
