package com.elepay.merchanttools.restaurant;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.merchanttools.inventory.ProductCatalogService;
import com.elepay.merchanttools.pos.PosOrderService;
import com.elepay.merchanttools.pos.TenderType;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Guests are not charged for food the kitchen cancelled, and a colleague can take over a table. */
class WaiterKitchenBillIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired ProductCatalogService catalog;
    @Autowired RestaurantTableService tables;
    @Autowired PosOrderService orders;
    @Autowired JdbcClient db;

    private TestApi api;
    private String owner;
    private String ama;
    private String kofi;
    private UUID merchant;
    private UUID branch;
    private UUID table;
    private UUID jollof;
    private UUID drink;
    private String s;

    @BeforeEach
    void restaurant() {
        api = new TestApi(port);
        s = UUID.randomUUID().toString().substring(0, 8);
        owner = api.token("owner-" + s);
        merchant = id(api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Chop Bar " + s,
                "tradingName", "Chop Bar " + s, "kind", "merchant", "contactPhone", "0241234567")).body());
        assertThat(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", api.token("ops-" + s, "ops"), null,
                Map.of("decision", "approve")).status()).isEqualTo(200);
        branch = id(api.call("POST", "/v1/merchants/" + merchant + "/branches", owner, null, Map.of("name", "Osu")).body());
        ama = waiter("ama", branch);
        kofi = waiter("kofi", branch);
        table = tables.createTable(merchant, tables.createFloorPlan(merchant, "Hall", "{}").id(), "T1", 4, branch).id();
        var menu = catalog.createCategory(merchant, "Menu");
        jollof = dish(menu.id(), "Jollof", 5000);
        drink = dish(menu.id(), "Sobolo", 1000);
    }

    @Test
    void cancellingOneRoundTakesItOffTheBillAndCancellingTheLastFreesTheTable() {
        assertThat(api.call("PUT", "/v1/pos/settings/" + merchant + "/table-tax", ama, null, Map.of("taxBps", 1500)).status())
                .as("only a manager sets tax").isIn(403, 404);
        assertThat(api.call("PUT", "/v1/pos/settings/" + merchant + "/table-tax", owner, null, Map.of("taxBps", 5001)).status())
                .isEqualTo(400);
        assertThat(api.call("PUT", "/v1/pos/settings/" + merchant + "/table-tax", owner, null, Map.of("taxBps", 1500))
                .body().get("tableTaxBps").asInt()).isEqualTo(1500);

        var first = send(jollof);
        assertThat(first.get("totalPesewas").asLong()).isEqualTo(5750);
        UUID order = UUID.fromString(first.get("orderId").asString());
        var second = api.call("POST", waiterPath("/orders/" + order + "/items"), ama, "add-" + s,
                Map.of("items", List.of(Map.of("variantId", drink, "quantity", 2)))).body();
        assertThat(second.get("totalPesewas").asLong()).as("added dishes are taxed too").isEqualTo(8050);

        assertThat(cancel(second.get("ticketId").asString(), "Sobolo finished").get("applied").asBoolean()).isTrue();
        var afterOne = orders.getOrder(order).orElseThrow();
        assertThat(afterOne.status()).isEqualTo("PENDING");
        assertThat(afterOne.subtotalPesewas()).isEqualTo(5000);
        assertThat(afterOne.taxPesewas()).isEqualTo(750);
        assertThat(afterOne.totalPesewas()).isEqualTo(5750);
        assertThat(api.call("GET", waiterPath("/orders"), ama, null, null).body().get(0).get("kitchenStatus").asString())
                .as("the waiter follows the food still coming").isEqualTo("NEW");

        cancel(first.get("ticketId").asString(), "Out of rice");
        assertThat(orders.getOrder(order).orElseThrow().status()).isEqualTo("VOIDED");
        assertThat(tables.getTable(table).orElseThrow().currentOrderId()).isNull();
        assertThat(send(jollof).get("orderId").asString()).as("the table takes a new order").isNotEqualTo(order.toString());
        assertThat(db.sql("SELECT count(*) FROM pos_void_log WHERE order_id = :o AND voided_by = 'kitchen'")
                .param("o", order).query(Long.class).single()).isEqualTo(2);
    }

    @Test
    void aPaidOrderKeepsItsBillAndAsksForARefundDecision() {
        var sent = send(jollof);
        UUID order = UUID.fromString(sent.get("orderId").asString());
        orders.initiateTender(order, new PosOrderService.TenderRequest(TenderType.CASH, 2000L, null, null, null, null, null), "till");
        String ticket = sent.get("ticketId").asString();
        assertThat(cancel(ticket, "Gas finished").get("applied").asBoolean()).isTrue();

        var after = orders.getOrder(order).orElseThrow();
        assertThat(after.status()).isEqualTo("PARTIAL");
        assertThat(after.totalPesewas()).isEqualTo(5000);
        assertThat(after.paidPesewas()).isEqualTo(2000);
        assertThat(db.sql("SELECT status FROM restaurant_kds_ticket WHERE id = :t").param("t", UUID.fromString(ticket))
                .query(String.class).single()).isEqualTo("CANCELLED");
        assertThat(db.sql("SELECT count(*) FROM ops_item WHERE kind = 'kitchen_cancelled_paid_order' AND subject = :s")
                .param("s", "pos_order:" + order + ":" + ticket).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void requestingAndPreviewingABillDoNotMarkItPrinted() {
        String order = send(jollof).get("orderId").asString();
        String request = waiterPath("/orders/" + order + "/bill");
        String print = "/v1/restaurant/tables/" + table + "/print-bill";

        assertThat(api.call("POST", request, ama, null, null).status()).isEqualTo(200);
        assertThat(api.call("POST", request, ama, null, null).status()).isEqualTo(200);
        var requests = api.call("GET", waiterPath("/bill-requests"), owner, null, null);
        assertThat(requests.status()).isEqualTo(200);
        assertThat(requests.body().size()).isEqualTo(1);
        assertThat(requests.body().get(0).asString()).isEqualTo(order);
        assertThat(tables.getTable(table).orElseThrow().status()).isEqualTo("OCCUPIED");

        // These are the two read-only calls the web bill preview makes.
        assertThat(api.call("GET", "/v1/pos/orders/" + order, owner, null, null).status()).isEqualTo(200);
        assertThat(api.call("GET", "/v1/pos/orders/" + order + "/items", owner, null, null).status()).isEqualTo(200);
        assertThat(tables.getTable(table).orElseThrow().status()).isEqualTo("OCCUPIED");

        String stale = print + "?expectedOrderId=" + UUID.randomUUID();
        assertThat(api.call("POST", stale, owner, null, null).status()).isEqualTo(409);
        assertThat(tables.getTable(table).orElseThrow().status()).isEqualTo("OCCUPIED");
        String matching = print + "?expectedOrderId=" + order;
        var confirmed = api.call("POST", matching, owner, null, null);
        assertThat(confirmed.status()).isEqualTo(200);
        assertThat(confirmed.body().get("status").asString()).isEqualTo("BILL_PRINTED");
        assertThat(api.call("POST", matching, owner, null, null).status()).isEqualTo(200);
        assertThat(api.call("POST", stale, owner, null, null).status()).isEqualTo(409);
        assertThat(api.call("POST", request, ama, null, null).status()).isEqualTo(200);
        assertThat(tables.getTable(table).orElseThrow().status()).isEqualTo("BILL_PRINTED");
    }

    @Test
    void aColleagueAtTheSameBranchCanTakeOverATable() {
        String order = send(jollof).get("orderId").asString();
        assertThat(api.call("POST", waiterPath("/orders/" + order + "/bill"), kofi, "b1-" + s, null).status()).isEqualTo(404);
        assertThat(api.call("GET", waiterPath("/colleague-orders"), ama, null, null).body().size()).isZero();
        assertThat(api.call("GET", waiterPath("/colleague-orders"), kofi, null, null).body().get(0).get("orderId").asString())
                .isEqualTo(order);

        UUID elsewhere = id(api.call("POST", "/v1/merchants/" + merchant + "/branches", owner, null, Map.of("name", "Tema")).body());
        String other = waiter("esi", elsewhere);
        assertThat(api.call("GET", waiterPath("/colleague-orders"), other, null, null).body().size()).isZero();
        assertThat(api.call("POST", waiterPath("/orders/" + order + "/take-over"), other, null, null).status()).isEqualTo(404);

        assertThat(api.call("POST", waiterPath("/orders/" + order + "/take-over"), kofi, null, null).status()).isEqualTo(200);
        assertThat(api.call("GET", waiterPath("/orders"), ama, null, null).body().size()).isZero();
        assertThat(api.call("POST", waiterPath("/orders/" + order + "/bill"), kofi, "b2-" + s, null).status()).isEqualTo(200);
    }

    @Test
    void aGuestAsksFromTheTableAndOnlyAWaiterSendsItToTheKitchen() {
        String linkPath = "/v1/restaurant/tables/" + table + "/guest-link";
        assertThat(api.call("POST", linkPath, ama, null, null).status()).as("only a manager makes table codes").isIn(403, 404);
        String old = token(api.call("POST", linkPath, owner, null, null).body());
        String code = token(api.call("POST", linkPath, owner, null, null).body());
        assertThat(api.call("GET", "/v1/public/tables/" + old, null, null, null).status()).as("the old print stops working").isEqualTo(404);

        var menu = api.call("GET", "/v1/public/tables/" + code, null, null, null).body();
        assertThat(menu.get("tableNumber").asString()).isEqualTo("T1");
        assertThat(menu.get("items").size()).isEqualTo(2);
        assertThat(menu.toString()).as("no cost prices for guests").doesNotContain("cost");

        String ask = "/v1/public/tables/" + code + "/requests";
        var order = Map.of("items", List.of(Map.of("variantId", jollof, "quantity", 2, "notes", "no pepper")));
        var asked = api.call("POST", ask, null, "guest-key-1", order);
        assertThat(asked.status()).as(String.valueOf(asked.body())).isEqualTo(200);
        String request = asked.body().get("id").asString();
        assertThat(api.call("POST", ask, null, "guest-key-1", order).body().get("id").asString()).isEqualTo(request);
        assertThat(api.call("POST", ask, null, "guest-key-9", Map.of("items", List.of(Map.of("variantId", UUID.randomUUID(), "quantity", 1))))
                .status()).isEqualTo(409);
        assertThat(db.sql("SELECT count(*) FROM pos_order WHERE merchant_id = :m").param("m", merchant).query(Long.class).single())
                .as("a request is not an order").isZero();

        String stranger = waiter("esi", id(api.call("POST", "/v1/merchants/" + merchant + "/branches", owner, null, Map.of("name", "Tema")).body()));
        assertThat(api.call("GET", waiterPath("/guest-requests"), stranger, null, null).body().size()).isZero();
        assertThat(api.call("POST", waiterPath("/guest-requests/" + request + "/accept"), stranger, null, null).status()).isEqualTo(404);

        assertThat(api.call("GET", waiterPath("/guest-requests"), ama, null, null).body().get(0).get("totalPesewas").asLong()).isEqualTo(10000);
        var accepted = api.call("POST", waiterPath("/guest-requests/" + request + "/accept"), ama, null, null);
        assertThat(accepted.status()).as(String.valueOf(accepted.body())).isEqualTo(200);
        assertThat(accepted.body().get("totalPesewas").asLong()).isEqualTo(10000);
        var again = api.call("POST", waiterPath("/guest-requests/" + request + "/accept"), ama, null, null).body();
        assertThat(again.get("orderId").asString()).isEqualTo(accepted.body().get("orderId").asString());
        assertThat(api.call("GET", ask + "/" + request, null, null, null).body().get("status").asString()).isEqualTo("ACCEPTED");

        // A second request joins the same bill, but only through the waiter serving the table.
        String more = api.call("POST", ask, null, "guest-key-2", Map.of("items", List.of(Map.of("variantId", drink, "quantity", 1))))
                .body().get("id").asString();
        assertThat(api.call("POST", waiterPath("/guest-requests/" + more + "/accept"), kofi, null, null).body().get("code").asString())
                .isEqualTo("table_of_colleague");
        var joined = api.call("POST", waiterPath("/guest-requests/" + more + "/accept"), ama, null, null).body();
        assertThat(joined.get("orderId").asString()).isEqualTo(accepted.body().get("orderId").asString());
        assertThat(joined.get("totalPesewas").asLong()).isEqualTo(11000);
    }

    @Test
    void guestRequestsAreLimitedDeclinableAndNeverUseAnOldPrice() {
        String code = token(api.call("POST", "/v1/restaurant/tables/" + table + "/guest-link", owner, null, null).body());
        String ask = "/v1/public/tables/" + code + "/requests";
        var one = Map.of("items", List.of(Map.of("variantId", jollof, "quantity", 1)));
        String first = api.call("POST", ask, null, "limit-key-1", one).body().get("id").asString();
        api.call("POST", ask, null, "limit-key-2", one);
        api.call("POST", ask, null, "limit-key-3", one);
        assertThat(api.call("POST", ask, null, "limit-key-4", one).body().get("code").asString()).isEqualTo("too_many_requests");

        db.sql("UPDATE inventory_variant SET retail_price_pesewas = 6000 WHERE id = :v").param("v", jollof).update();
        assertThat(api.call("POST", waiterPath("/guest-requests/" + first + "/accept"), ama, null, null).body().get("code").asString())
                .isEqualTo("menu_changed");
        assertThat(api.call("POST", waiterPath("/guest-requests/" + first + "/decline"), ama, null, null).status()).isEqualTo(200);
        assertThat(api.call("GET", ask + "/" + first, null, null, null).body().get("status").asString()).isEqualTo("DECLINED");
        assertThat(api.call("POST", waiterPath("/guest-requests/" + first + "/accept"), ama, null, null).status()).isEqualTo(409);

        assertThat(api.call("DELETE", "/v1/restaurant/tables/" + table + "/guest-link", owner, null, null).status()).isEqualTo(200);
        assertThat(api.call("GET", "/v1/public/tables/" + code, null, null, null).status()).isEqualTo(404);
    }

    @Test
    void aSharedReceiptShowsThePurchaseButNotHowItWasPaid() {
        UUID order = UUID.fromString(send(jollof).get("orderId").asString());
        String share = "/v1/pos/orders/" + order + "/receipt/share";
        assertThat(api.call("POST", share, owner, null, null).status()).as("nothing paid yet").isEqualTo(409);
        orders.initiateTender(order, new PosOrderService.TenderRequest(TenderType.CASH, 5000L, null, null, null, null, null), "till");
        String code = token(api.call("POST", share, owner, null, null).body());
        assertThat(token(api.call("POST", share, owner, null, null).body())).as("sharing twice gives the same link").isEqualTo(code);
        var receipt = api.call("GET", "/v1/public/receipts/" + code, null, null, null);
        assertThat(receipt.status()).isEqualTo(200);
        assertThat(receipt.body().get("totalPesewas").asLong()).isEqualTo(5000);
        assertThat(receipt.body().get("items").get(0).get("name").asString()).isEqualTo("Jollof");
        assertThat(receipt.body().toString()).doesNotContain(order.toString(), "CASH", "ama");
        assertThat(api.call("GET", "/v1/public/receipts/" + "A".repeat(32), null, null, null).status()).isEqualTo(404);
    }

    private static String token(tools.jackson.databind.JsonNode link) {
        String url = link.get("url").asString();
        return url.substring(url.lastIndexOf('/') + 1);
    }

    private tools.jackson.databind.JsonNode send(UUID variant) {
        var sent = api.call("POST", waiterPath("/orders"), ama, "o-" + UUID.randomUUID(),
                Map.of("tableId", table, "items", List.of(Map.of("variantId", variant, "quantity", 1))));
        assertThat(sent.status()).as(String.valueOf(sent.body())).isEqualTo(200);
        return sent.body();
    }

    private tools.jackson.databind.JsonNode cancel(String ticket, String reason) {
        var res = api.call("POST", "/v1/restaurant/kds/tickets/" + ticket + "/cancel", owner, null,
                Map.of("actionId", "c-" + ticket, "reason", reason));
        assertThat(res.status()).as(String.valueOf(res.body())).isEqualTo(200);
        return res.body();
    }

    private String waiterPath(String rest) { return "/v1/restaurant/waiter/" + merchant + rest; }

    private String waiter(String name, UUID at) {
        String subject = name + "-" + s + "@chop.example";
        assertThat(api.call("PUT", "/v1/merchants/" + merchant + "/members/" + subject, owner, null,
                Map.of("role", "waiter", "branchId", at.toString())).status()).isEqualTo(200);
        return api.token(subject);
    }

    private UUID dish(UUID category, String name, long price) {
        var product = catalog.createProduct(merchant, category, name, null, null);
        return catalog.createVariant(merchant, product.id(), name + "-" + s, null, "Standard", "{}", 100L, price, false).id();
    }

    private static UUID id(tools.jackson.databind.JsonNode body) { return UUID.fromString(body.get("id").asString()); }
}
