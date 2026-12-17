package com.elepay.merchanttools.restaurant;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import static org.assertj.core.api.Assertions.assertThat;

/** Regressions found in the KDS + POS pre-launch audit, exercised through the real HTTP entry points. */
class KdsPosLaunchAuditIT extends PostgresTestBase {
    @LocalServerPort int port;
    @org.springframework.beans.factory.annotation.Autowired RestaurantTableService tables;
    @org.springframework.beans.factory.annotation.Autowired org.springframework.jdbc.core.simple.JdbcClient db;

    TestApi api;
    String owner;
    UUID merchant;
    String s;

    @BeforeEach
    void setUp() {
        api = new TestApi(port);
        s = UUID.randomUUID().toString().substring(0, 8);
        String ops = api.token("ops-" + s, "ops");
        owner = api.token("owner-" + s);
        merchant = UUID.fromString(api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Audit " + s,
                "tradingName", "Audit " + s, "kind", "merchant", "contactPhone", "0241234567")).body().get("id").asString());
        api.call("POST", "/v1/ops/merchants/" + merchant + "/review", ops, null, Map.of("decision", "approve"));
    }

    private String idem() {
        return UUID.randomUUID().toString();
    }

    private Map<String, Object> terminalBody(String connectionType, String city, String country) {
        Map<String, Object> body = new HashMap<>();
        body.put("merchantId", merchant.toString());
        body.put("serialNumber", "SN-" + UUID.randomUUID());
        body.put("model", "T2");
        body.put("connectionType", connectionType);
        body.put("city", city);
        body.put("country", country);
        return body;
    }

    private UUID order(UUID terminal, String type) {
        Map<String, Object> body = orderBody(terminal, type);
        if ("DINE_IN".equals(type)) body.put("tableId", createTable(merchant, null));
        var r = api.call("POST", "/v1/pos/orders", owner, idem(), body);
        assertThat(r.status()).as(String.valueOf(r.body())).isEqualTo(200);
        return UUID.fromString(r.body().get("id").asString());
    }

    private Map<String, Object> orderBody(UUID terminal, String type) {
        Map<String, Object> body = new HashMap<>();
        body.put("merchantId", merchant.toString());
        if (terminal != null) body.put("terminalId", terminal.toString());
        body.put("orderType", type);
        body.put("items", List.of(Map.of("itemName", "Jollof", "quantity", 1, "unitPricePesewas", 2000,
                "discountPesewas", 0, "taxPesewas", 0, "course", "MAIN")));
        body.put("discountPesewas", 0);
        body.put("taxPesewas", 0);
        body.put("tipPesewas", 0);
        return body;
    }

    private UUID createTable(UUID ownerMerchantId, UUID branchId) {
        var floor = tables.createFloorPlan(ownerMerchantId, "Audit " + idem(), "{}");
        return tables.createTable(ownerMerchantId, floor.id(), "T-" + idem().substring(0, 8), 4, branchId).id();
    }

    private long orderCount() {
        return db.sql("SELECT count(*) FROM pos_order WHERE merchant_id = :id")
                .param("id", merchant).query(Long.class).single();
    }

    @Test
    void dineInRejectsMissingTableAndAtomicallyClaimsAnAvailableTable() {
        var request = orderBody(null, "dine_in");
        var missing = api.call("POST", "/v1/pos/orders", owner, idem(), request);
        assertThat(missing.status()).isEqualTo(400);
        assertThat(missing.body().path("code").asString()).isEqualTo("table_required");

        var table = createTable(merchant, null);
        request.put("tableId", table);
        var key = idem();
        var created = api.call("POST", "/v1/pos/orders", owner, key, request);
        assertThat(created.status()).as(String.valueOf(created.body())).isEqualTo(200);
        assertThat(created.body().path("orderType").asString()).isEqualTo("DINE_IN");
        var orderId = UUID.fromString(created.body().path("id").asString());
        assertThat(tables.getTable(table).orElseThrow().currentOrderId()).isEqualTo(orderId);

        var replay = api.call("POST", "/v1/pos/orders", owner, key, request);
        assertThat(replay.status()).as(String.valueOf(replay.body())).isEqualTo(200);
        assertThat(replay.body().path("id").asString()).isEqualTo(orderId.toString());

        var busyTable = api.call("POST", "/v1/pos/orders", owner, idem(), request);
        assertThat(busyTable.status()).isEqualTo(409);
        assertThat(busyTable.body().path("code").asString()).isEqualTo("table_in_use");
        assertThat(orderCount()).isEqualTo(1);
        var otherTable = createTable(merchant, null);
        var wrongTicket = api.call("POST", "/v1/pos/orders/" + orderId + "/fire-kds", owner, idem(),
                Map.of("tableId", otherTable));
        assertThat(wrongTicket.status()).isEqualTo(409);
        assertThat(wrongTicket.body().path("code").asString()).isEqualTo("order_table_mismatch");
        var correctTicket = api.call("POST", "/v1/pos/orders/" + orderId + "/fire-kds", owner, idem(), Map.of());
        assertThat(correctTicket.status()).as(String.valueOf(correctTicket.body())).isEqualTo(200);
        assertThat(correctTicket.body().path("tableId").asString()).isEqualTo(table.toString());
    }

    @Test
    void dineInRejectsWrongBranchAndNonDineInCannotClaimATable() {
        var branch = UUID.randomUUID();
        db.sql("INSERT INTO merchant_branch (id, merchant_id, name, active) VALUES (:b, :m, 'Audit branch', true)")
                .param("b", branch).param("m", merchant).update();
        var table = createTable(merchant, branch);
        var request = orderBody(null, "DINE_IN");
        request.put("tableId", table);
        var wrongBranch = api.call("POST", "/v1/pos/orders", owner, idem(), request);
        assertThat(wrongBranch.status()).isEqualTo(404);
        assertThat(tables.getTable(table).orElseThrow().currentOrderId()).isNull();
        assertThat(orderCount()).isZero();
        request.put("branchId", branch);
        request.put("orderType", "TAKEAWAY");
        var takeout = api.call("POST", "/v1/pos/orders", owner, idem(), request);
        assertThat(takeout.status()).isEqualTo(400);
        assertThat(takeout.body().path("code").asString()).isEqualTo("table_not_applicable");
        assertThat(orderCount()).isZero();
    }

    @Test
    @DisplayName("The dashboard's 'WIFI' connection label registers a till; a till without a city still gets a country")
    void dashboardTerminalRegistrationWorks() {
        // web/src/pos/PosTerminalBar.tsx historically sent connectionType "WIFI" and was rejected.
        var wifi = api.call("POST", "/v1/pos/terminals/register", owner, null, terminalBody("WIFI", "Accra", "GH"));
        assertThat(wifi.status()).as(String.valueOf(wifi.body())).isEqualTo(200);

        // No city/country: used to hit the pos_terminal.country NOT NULL constraint (409 + stack trace).
        var bare = api.call("POST", "/v1/pos/terminals/register", owner, null, terminalBody(null, null, null));
        assertThat(bare.status()).as(String.valueOf(bare.body())).isEqualTo(200);

        var bad = api.call("POST", "/v1/pos/terminals/register", owner, null, terminalBody("CARRIER_PIGEON", "Accra", "GH"));
        assertThat(bad.status()).isEqualTo(400);
        assertThat(bad.body().get("code").asString()).isEqualTo("invalid_connection_type");
    }

    @Test
    @DisplayName("Live cash on a till needs an open shift so it lands in a drawer count")
    void cashOnTillRequiresOpenShift() {
        UUID terminal = UUID.fromString(api.call("POST", "/v1/pos/terminals/register", owner, null,
                terminalBody("NETWORK", "Accra", "GH")).body().get("id").asString());
        api.call("POST", "/v1/pos/cashiers/register", owner, null,
                Map.of("merchantId", merchant.toString(), "name", "Kofi", "pin", "4826", "badgeNumber", "B" + s));
        UUID cashier = UUID.fromString(api.call("POST", "/v1/pos/cashiers/auth", owner, null,
                Map.of("merchantId", merchant.toString(), "badgeNumber", "B" + s, "pin", "4826")).body().get("id").asString());

        UUID o = order(terminal, "TAKEAWAY");
        var cash = Map.of("tenderType", "CASH", "amountPesewas", 2000);
        var refused = api.call("POST", "/v1/pos/orders/" + o + "/payments", owner, idem(), cash);
        assertThat(refused.status()).isEqualTo(409);
        assertThat(refused.body().get("code").asString()).isEqualTo("shift_required");

        var shift = api.call("POST", "/v1/pos/shifts/open", owner, null, Map.of("terminalId", terminal.toString(),
                "cashierId", cashier.toString(), "merchantId", merchant.toString(), "openingBalancePesewas", 0));
        assertThat(shift.status()).isEqualTo(200);
        var paid = api.call("POST", "/v1/pos/orders/" + o + "/payments", owner, idem(), cash);
        assertThat(paid.status()).isEqualTo(200);
        assertThat(paid.body().get("status").asString()).isEqualTo("PAID");

        var closed = api.call("POST", "/v1/pos/shifts/" + shift.body().get("id").asString() + "/close", owner, null,
                Map.of("closingBalancePesewas", 2000));
        assertThat(closed.status()).as(String.valueOf(closed.body())).isEqualTo(200);
        assertThat(closed.body().get("expectedCashPesewas").asLong()).isEqualTo(2000L);
        assertThat(closed.body().get("cashDiscrepancyPesewas").asLong()).isZero();
    }

    @Test
    @DisplayName("Missing optional fields are 400s, never 500s or constraint 409s")
    void missingFieldsAreValidationErrors() {
        UUID terminal = UUID.fromString(api.call("POST", "/v1/pos/terminals/register", owner, null,
                terminalBody("NETWORK", "Accra", "GH")).body().get("id").asString());
        Map<String, Object> noHealth = new HashMap<>();
        noHealth.put("health", null);
        noHealth.put("status", null);
        var event = api.call("POST", "/v1/pos/terminals/" + terminal + "/events", owner, null, noHealth);
        assertThat(event.status()).as(String.valueOf(event.body())).isEqualTo(400);

        Map<String, Object> noModel = terminalBody("NETWORK", "Accra", "GH");
        noModel.put("model", null);
        assertThat(api.call("POST", "/v1/pos/terminals/register", owner, null, noModel).status()).isEqualTo(200);

        Map<String, Object> cart = new HashMap<>();
        cart.put("merchantId", merchant.toString());
        cart.put("terminalId", terminal.toString());
        cart.put("cartPayloadJson", null);
        cart.put("totalPesewas", 0);
        var held = api.call("POST", "/v1/pos/carts/hold", owner, null, cart);
        assertThat(held.status()).as(String.valueOf(held.body())).isEqualTo(400);
    }

    @Test
    @DisplayName("Nothing from a voided order can be sent to the kitchen")
    void voidedOrderCannotBeFiredToKitchen() {
        api.call("POST", "/v1/pos/cashiers/register", owner, null, Map.of("merchantId", merchant.toString(), "name", "Boss",
                "pin", "9137", "badgeNumber", "M" + s, "role", "manager", "isManager", true));
        UUID o = order(null, "DINE_IN");
        var voided = api.call("POST", "/v1/pos/orders/" + o + "/void", owner, null,
                Map.of("reason", "customer left", "managerBadgeNumber", "M" + s, "managerPin", "9137"));
        assertThat(voided.status()).as(String.valueOf(voided.body())).isEqualTo(200);
        assertThat(voided.body().get("status").asString()).isEqualTo("VOIDED");

        var fired = api.call("POST", "/v1/pos/orders/" + o + "/fire-kds", owner, null, Map.of());
        assertThat(fired.status()).isEqualTo(409);
        assertThat(fired.body().get("code").asString()).isEqualTo("order_voided");

        var active = api.call("GET", "/v1/restaurant/kds/tickets/active/" + merchant, owner, null, null);
        assertThat(active.status()).isEqualTo(200);
        active.body().forEach(t -> assertThat(t.path("ticket").path("orderId").asString(t.path("orderId").asString()))
                .isNotEqualTo(o.toString()));
    }
}
