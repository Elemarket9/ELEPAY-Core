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
        Map<String, Object> body = new HashMap<>();
        body.put("merchantId", merchant.toString());
        if (terminal != null) body.put("terminalId", terminal.toString());
        body.put("orderType", type);
        body.put("items", List.of(Map.of("itemName", "Jollof", "quantity", 1, "unitPricePesewas", 2000,
                "discountPesewas", 0, "taxPesewas", 0, "course", "MAIN")));
        body.put("discountPesewas", 0);
        body.put("taxPesewas", 0);
        body.put("tipPesewas", 0);
        var r = api.call("POST", "/v1/pos/orders", owner, idem(), body);
        assertThat(r.status()).as(String.valueOf(r.body())).isEqualTo(200);
        return UUID.fromString(r.body().get("id").asString());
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
