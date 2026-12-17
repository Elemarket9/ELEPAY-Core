package com.elepay.merchanttools.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.identity.KillSwitchService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

@Import(ManagedCardTerminalIT.TestAdapterConfig.class)
class ManagedCardTerminalIT extends PostgresTestBase {
    @TestConfiguration
    static class TestAdapterConfig {
        @Bean FixtureReader managedCardReader() { return new FixtureReader(); }
    }

    static class FixtureReader implements ManagedCardTerminal {
        private record Binding(UUID merchant, UUID terminal) {}
        final java.util.Set<Binding> readers = ConcurrentHashMap.newKeySet();
        final Map<UUID, Sale> prompts = new ConcurrentHashMap<>();
        final Map<UUID, Evidence> outcomes = new ConcurrentHashMap<>();
        void bind(UUID merchant, UUID terminal) { readers.add(new Binding(merchant, terminal)); }
        @Override public String accountKey() { return "isolated-test-reader"; }
        @Override public boolean isBound(UUID merchant, UUID terminal) {
            return readers.contains(new Binding(merchant, terminal));
        }
        @Override public void prompt(Sale sale) {
            Sale prior = prompts.putIfAbsent(sale.id(), sale);
            if (prior != null && !prior.equals(sale)) throw new IllegalStateException("Different sale used the same ID");
        }
        @Override public Evidence lookup(Sale sale) {
            return outcomes.getOrDefault(sale.id(), new Evidence(sale, Outcome.WAITING, null));
        }
        void finish(UUID id, Outcome result) {
            var sale = prompts.get(id);
            assertThat(sale).isNotNull();
            outcomes.put(id, new Evidence(sale, result, "test-card-" + id));
        }
    }

    @LocalServerPort int port;
    @Autowired FixtureReader reader;
    @Autowired KillSwitchService switches;
    @Autowired PosOrderService orders;
    TestApi api;
    String owner;
    UUID merchant;
    UUID terminal;

    @BeforeEach
    void setUp() {
        switches.resetForTesting();
        api = new TestApi(port);
        var suffix = UUID.randomUUID().toString().substring(0, 8);
        owner = api.token("owner-" + suffix);
        var ops = api.token("ops-" + suffix, "ops");
        merchant = uuid(ok(api.call("POST", "/v1/merchants", owner, null,
                Map.of("legalName", "Card Shop " + suffix, "tradingName", "Card Shop " + suffix,
                        "kind", "merchant", "contactPhone", "0241234567"))), "id");
        ok(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", ops, null, Map.of("decision", "approve")));
        String serial = "READER-" + suffix;
        var till = ok(api.call("POST", "/v1/pos/terminals/register", owner, null, Map.of(
                "merchantId", merchant, "serialNumber", serial, "model", "Simulated Reader",
                "city", "Accra", "region", "Greater Accra", "country", "GH", "connectionType", "NETWORK",
                "manufacturer", "Test fixtures only", "manufactureYear", 2026, "deviceName", serial)));
        terminal = uuid(till, "id");
        ok(api.call("POST", "/v1/pos/terminals/pair", owner, null, Map.of(
                "serialNumber", serial, "pairingCode", till.get("pairingCode").asString(), "hardwareFingerprint", serial)));
    }

    @Test void unboundReaderCannotStart() {
        var order = newOrder();
        assertThat(ok(api.call("GET", "/v1/pos/terminals/" + terminal + "/managed-card", owner, null, null))
                .get("available").asBoolean()).isFalse();
        var res = api.call("POST", route(order), owner, UUID.randomUUID().toString(), Map.of());
        assertThat(res.status()).isEqualTo(409);
        assertThat(orders.listTenderPayments(order)).isEmpty();
    }

    @Test void pendingThenCapturedRecordsExactlyOneExternalCardTender() {
        reader.bind(merchant, terminal);
        var order = newOrder();
        var key = UUID.randomUUID().toString();
        var first = ok(api.call("POST", route(order), owner, key, Map.of()));
        var id = uuid(first, "id");
        assertThat(first.get("amount").asLong()).isEqualTo(3500);
        assertThat(first.get("currency").asString()).isEqualTo("GHS");
        assertThat(ok(api.call("POST", route(order), owner, key, Map.of())).get("id").asString())
                .isEqualTo(id.toString());
        assertThat(state(order)).isEqualTo("WAITING");
        assertThat(orders.listTenderPayments(order)).isEmpty();

        reader.finish(id, ManagedCardTerminal.Outcome.CAPTURED);
        assertThat(state(order)).isEqualTo("RECORDED");
        assertThat(state(order)).isEqualTo("RECORDED");
        assertThat(orders.getOrder(order).orElseThrow().status()).isEqualTo("PAID");
        assertThat(orders.listTenderPayments(order)).singleElement().satisfies(p -> {
            assertThat(p.tenderType()).isEqualTo(TenderType.EXTERNAL_CARD.name());
            assertThat(p.amountPesewas()).isEqualTo(3500);
        });
    }

    @Test void declineDoesNotBookFundsAndResubmittingSameKeyDoesNotCreateNewSale() {
        reader.bind(merchant, terminal);
        var order = newOrder();
        var key = UUID.randomUUID().toString();
        var first = uuid(ok(api.call("POST", route(order), owner, key, Map.of())), "id");
        reader.finish(first, ManagedCardTerminal.Outcome.DECLINED);
        assertThat(state(order)).isEqualTo("DECLINED");
        assertThat(uuid(ok(api.call("POST", route(order), owner, key, Map.of())), "id")).isEqualTo(first);
        assertThat(orders.listTenderPayments(order)).isEmpty();
        assertThat(uuid(ok(api.call("POST", route(order), owner, UUID.randomUUID().toString(), Map.of())), "id"))
                .isNotEqualTo(first);
    }

    @Test void captureOnABillWithAnotherOpenCheckoutGoesToReviewAndBlocksANewCharge() {
        reader.bind(merchant, terminal);
        var order = newOrder();
        var id = uuid(ok(api.call("POST", route(order), owner, UUID.randomUUID().toString(), Map.of())), "id");
        orders.startDigital(order, "till");
        reader.finish(id, ManagedCardTerminal.Outcome.CAPTURED);

        var result = ok(api.call("POST", route(order) + "/verify", owner, null, Map.of()));
        assertThat(result.get("state").asString()).isEqualTo("REVIEW");
        assertThat(result.get("reference").asString()).isEqualTo("test-card-" + id);
        assertThat(orders.listTenderPayments(order)).isEmpty();
        assertThat(api.call("POST", route(order), owner, UUID.randomUUID().toString(), Map.of()).status()).isEqualTo(409);
    }

    private UUID newOrder() {
        return uuid(ok(api.call("POST", "/v1/pos/orders", owner, UUID.randomUUID().toString(), Map.of(
                "merchantId", merchant, "terminalId", terminal, "orderType", "TAKEAWAY", "tipPesewas", 0,
                "discountPesewas", 0, "taxPesewas", 0, "items", List.of(Map.of(
                "itemName", "Waakye", "quantity", 1, "unitPricePesewas", 3500, "discountPesewas", 0, "taxPesewas", 0))))), "id");
    }

    private String state(UUID id) {
        return ok(api.call("POST", route(id) + "/verify", owner, null, Map.of())).get("state").asString();
    }

    private static String route(UUID id) { return "/v1/pos/orders/" + id + "/managed-card"; }

    private static tools.jackson.databind.JsonNode ok(TestApi.Response res) {
        assertThat(res.status()).as(String.valueOf(res.body())).isEqualTo(200);
        return res.body();
    }

    private static UUID uuid(tools.jackson.databind.JsonNode node, String key) {
        return UUID.fromString(node.get(key).asString());
    }
}
