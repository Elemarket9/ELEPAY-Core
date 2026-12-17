package com.elepay.rails;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.ledger.Ledger;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

@ActiveProfiles({"test", "sandbox"})
class SandboxCardAuthorizationIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired Ledger ledger;

    @Test
    void hostedTestCardCanDeclineThenApproveAndReturningDoesNotChargeAgain() throws Exception {
        var api = new TestApi(port);
        var id = UUID.randomUUID();
        String owner = api.token("sandbox-card-merchant-" + id);
        String ops = api.token("sandbox-card-ops-" + id, "ops");
        var merchant = api.call("POST", "/v1/merchants", owner, null, Map.of(
                "kind", "merchant", "legalName", "Test Card Shop " + id, "tradingName", "Test Card Shop",
                "contactPhone", TestApi.uniquePhone()));
        assertThat(merchant.status()).isEqualTo(200);
        String merchantId = merchant.body().get("id").asString();
        assertThat(api.call("POST", "/v1/ops/merchants/" + merchantId + "/review", ops, null,
                Map.of("decision", "approve", "feeBps", 0, "feeFixed", 0, "settlementDelayHours", 0)).status()).isEqualTo(200);
        var created = api.call("POST", "/v1/merchants/" + merchantId + "/checkouts", owner,
                UUID.randomUUID().toString(), Map.of("amount", 1250, "description", "Test card checkout"));
        assertThat(created.status()).isEqualTo(200);
        String reference = created.body().get("reference").asString();
        String checkout = "/v1/public/checkouts/" + reference;
        long clearingBefore = ledger.balance(Ledger.clearing("sandbox"));

        var browser = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
        URI decline = startCard(api, checkout);
        long charged = api.call("GET", "/v1/public/fees/quote?amount=1250&method=card", null, null, null)
                .body().get("total").asLong();
        String declineNonce = open(browser, decline);
        assertThat(api.call("GET", checkout + "/status", null, null, null).body().get("status").asString()).isEqualTo("processing");
        decide(browser, decline, declineNonce, "decline", reference);
        assertThat(api.call("GET", checkout + "/status", null, null, null).body().get("status").asString()).isEqualTo("open");
        assertThat(ledger.balance(Ledger.clearing("sandbox"))).isEqualTo(clearingBefore);

        URI approve = startCard(api, checkout);
        assertThat(approve).isNotEqualTo(decline);
        decide(browser, approve, open(browser, approve), "approve", reference);
        assertThat(api.call("GET", checkout + "/status", null, null, null).body().get("status").asString()).isEqualTo("paid");
        assertThat(clearingBefore - ledger.balance(Ledger.clearing("sandbox"))).isEqualTo(charged);
        assertThat(browser.send(HttpRequest.newBuilder(approve).GET().build(), HttpResponse.BodyHandlers.ofString())
                .statusCode()).isEqualTo(303);
        assertThat(clearingBefore - ledger.balance(Ledger.clearing("sandbox"))).isEqualTo(charged);
        assertThat(ledger.integrity().ok()).isTrue();
    }

    private URI startCard(TestApi api, String checkout) {
        var started = api.call("POST", checkout + "/pay", null, UUID.randomUUID().toString(),
                Map.of("method", "card", "phone", TestApi.uniquePhone()));
        assertThat(started.status()).as(started.body().toString()).isEqualTo(200);
        assertThat(started.body().get("status").asString()).isEqualTo("processing");
        String path = URI.create(started.body().get("redirectUrl").asString()).getRawPath();
        assertThat(path).startsWith(SandboxCardAuthorization.PATH + "/");
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static String open(HttpClient browser, URI uri) throws Exception {
        var page = browser.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(page.statusCode()).as(page.body()).isEqualTo(200);
        assertThat(page.body()).contains("Approve test payment", "Decline test payment");
        var nonce = Pattern.compile("name=\"nonce\" value=\"([a-f0-9-]+)\"").matcher(page.body());
        assertThat(nonce.find()).isTrue();
        return nonce.group(1);
    }

    private static void decide(HttpClient browser, URI uri, String nonce, String decision, String reference) throws Exception {
        var request = HttpRequest.newBuilder(uri).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("nonce=" + nonce + "&decision=" + decision)).build();
        var result = browser.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(result.statusCode()).as(result.body()).isEqualTo(303);
        assertThat(result.headers().firstValue("Location")).contains("/pay/" + reference);
    }
}
