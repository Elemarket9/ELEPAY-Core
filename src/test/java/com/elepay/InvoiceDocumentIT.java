package com.elepay;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

class InvoiceDocumentIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired JdbcClient db;

    @Test
    void invoiceDocumentUsesSavedAmountsAndNeverCrossesMerchantBoundaries() {
        TestApi api = new TestApi(port);
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String owner = "invoice-owner-" + suffix;
        String outsider = "invoice-outsider-" + suffix;
        UUID merchant = createMerchant(owner);
        createMerchant(outsider);
        String ownerToken = api.token(owner);
        String outsiderToken = api.token(outsider);

        var issued = api.call("POST", "/v1/invoicing/invoices", ownerToken, null,
                Map.of("merchantId", merchant, "customerName", "Invoice customer", "customerEmail", "private@example.com",
                        "customerPhone", "0241234567",
                        "items", List.of(Map.of("description", "Goods <#1>", "quantity", 1.5,
                                "unitPricePesewas", 2_000, "taxRateBps", 1000, "discountPesewas", 200)),
                        "notes", "Customer copy"));
        assertThat(issued.status()).isEqualTo(200);
        String invoiceId = issued.body().path("id").asString();
        String path = "/v1/invoicing/invoices/" + invoiceId;
        var document = api.http.get().uri(path).headers(h -> h.setBearerAuth(ownerToken))
                .retrieve().toEntity(JsonNode.class);
        assertThat(document.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL)).contains("no-store");
        var data = document.getBody();
        assertThat(data.path("merchantName").asString()).isEqualTo("Invoice merchant");
        assertThat(data.path("invoice").path("invoiceNumber").asString())
                .isEqualTo(issued.body().path("invoiceNumber").asString());
        assertThat(data.path("invoice").path("totalPesewas").asString()).isEqualTo("3080");
        assertThat(data.path("invoice").path("notes").asString()).isEqualTo("Customer copy");
        assertThat(data.path("invoice").has("customerEmail")).isFalse();
        assertThat(data.path("invoice").has("customerPhone")).isFalse();
        assertThat(data.path("invoice").has("paymentLinkToken")).isFalse();
        assertThat(data.path("lines").size()).isEqualTo(1);
        assertThat(data.path("lines").get(0).path("description").asString()).isEqualTo("Goods <#1>");
        assertThat(data.path("lines").get(0).path("quantity").asDouble()).isEqualTo(1.5);
        assertThat(data.path("lines").get(0).path("discountPesewas").asString()).isEqualTo("200");
        assertThat(data.path("lines").get(0).path("totalPesewas").asString()).isEqualTo("3080");

        assertThat(api.call("GET", path, outsiderToken, null, null).status()).isEqualTo(404);
        assertThat(api.call("GET", path, null, null, null).status()).isEqualTo(401);
    }

    private UUID createMerchant(String owner) {
        UUID id = UUID.randomUUID();
        String code = String.format("%06d", Math.floorMod(id.hashCode(), 900000) + 100000);
        db.sql("""
                INSERT INTO merchant (id, legal_name, trading_name, kind, status, contact_phone, contact_email, merchant_code, created_by)
                VALUES (:id, 'Invoice merchant Ltd', 'Invoice merchant', 'merchant', 'active', '0241234567', :email, :code, :owner)
                """).param("id", id).param("email", owner + "@example.com").param("code", code).param("owner", owner).update();
        db.sql("INSERT INTO merchant_member (merchant_id, subject, role) VALUES (:id, :owner, 'owner')")
                .param("id", id).param("owner", owner).update();
        return id;
    }
}
