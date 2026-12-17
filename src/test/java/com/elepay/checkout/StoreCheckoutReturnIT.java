package com.elepay.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

class StoreCheckoutReturnIT extends PostgresTestBase {
    @LocalServerPort int port;
    @MockitoBean CheckoutDomainProof dns;

    @Test
    void aVerifiedStoreGetsItsOwnOrderPathAndCanDisableExistingReturns() {
        var api = new TestApi(port);
        String owner = api.token("return-owner-" + UUID.randomUUID());
        String ops = api.token("return-ops-" + UUID.randomUUID(), "ops");
        var merchant = api.call("POST", "/v1/merchants", owner, null, Map.of(
                "kind", "merchant", "legalName", "Test Orders", "tradingName", "Test Orders", "contactPhone", "0241234567"));
        assertThat(merchant.status()).as(merchant.body().toString()).isEqualTo(200);
        String base = "/v1/merchants/" + merchant.body().path("id").asString();
        assertThat(api.call("POST", base.replace("/v1/merchants", "/v1/ops/merchants") + "/review", ops, null,
                Map.of("decision", "approve")).status()).isEqualTo(200);
        String settings = base + "/checkout-return";
        var configured = api.call("PUT", settings, owner, null, Map.of(
                "host", "shop.example.com", "pathTemplate", "/order/{orderReference}"));
        assertThat(configured.status()).as(configured.body().toString()).isEqualTo(200);
        assertThat(configured.body().path("dnsRecord").asString()).isEqualTo("_elepay-checkout.shop.example.com");
        assertThat(api.call("POST", settings + "/verify", owner, null, null).status()).isEqualTo(409);

        String unverified = create(api, base, owner, "1041");
        assertThat(publicView(api, unverified).body().path("storeReturnUrl").asString("")).isEmpty();
        when(dns.matches(configured.body().path("dnsRecord").asString(), configured.body().path("dnsValue").asString()))
                .thenReturn(true);
        assertThat(api.call("POST", settings + "/verify", owner, null, null).status()).isEqualTo(200);

        String reference = create(api, base, owner, "1042");
        var view = publicView(api, reference);
        assertThat(view.body().path("storeReturnUrl").asString()).isEqualTo("https://shop.example.com/order/1042");
        assertThat(view.body().path("status").asString()).isEqualTo("open");
        assertThat(publicView(api, unverified).body().path("storeReturnUrl").asString("")).isEmpty();
        assertThat(publicView(api, create(api, base, owner, null)).body().path("storeReturnUrl").asString("")).isEmpty();

        var order = api.http.get().uri(base + "/orders/1042").headers(h -> h.setBearerAuth(owner))
                .retrieve().toBodilessEntity();
        assertThat(order.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(api.call("GET", settings, api.token("different-store-" + UUID.randomUUID()), null, null)
                .status()).isEqualTo(404);

        assertThat(api.call("DELETE", settings, owner, null, null).status()).isEqualTo(204);
        assertThat(publicView(api, reference).body().path("storeReturnUrl").asString("")).isEmpty();
    }

    private static String create(TestApi api, String base, String owner, String order) {
        var response = api.call("POST", base + "/checkouts", owner, UUID.randomUUID().toString(),
                order == null ? Map.of("amount", 1000) : Map.of("amount", 1000, "orderReference", order));
        assertThat(response.status()).as(response.body().toString()).isEqualTo(200);
        return response.body().path("reference").asString();
    }

    private static TestApi.Response publicView(TestApi api, String reference) {
        return api.call("GET", "/v1/public/checkouts/" + reference, null, null, null);
    }
}
