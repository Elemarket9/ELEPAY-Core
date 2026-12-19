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

    @Test
    void retryOfRecordedInvoiceReceiptKeepsExactlyOnePostingPerPayment() {
        TestApi api = new TestApi(port);
        String owner = "invoice-retry-" + UUID.randomUUID();
        UUID merchant = createMerchant(owner);
        String token = api.token(owner);
        var created = api.call("POST", "/v1/invoicing/invoices", token, null,
                Map.of("merchantId", merchant, "customerName", "Receipt test customer",
                        "items", List.of(Map.of("description", "Goods", "quantity", 1,
                                "unitPricePesewas", 10_000))));
        assertThat(created.status()).isEqualTo(200);
        UUID invoice = UUID.fromString(created.body().path("id").asString());
        String path = "/v1/invoicing/invoices/" + invoice + "/payments";

        var partial = Map.of("amountPesewas", 3_000, "method", "CASH");
        assertThat(api.call("POST", path, token, null, partial).status()).isEqualTo(400);
        String partialKey = UUID.randomUUID().toString();
        var first = api.call("POST", path, token, partialKey, partial);
        assertThat(first.status()).isEqualTo(200);
        assertThat(first.body().path("status").asString()).isEqualTo("PARTIALLY_PAID");
        assertThat(first.body().path("paidAmountPesewas").asLong()).isEqualTo(3_000L);
        var retry = api.call("POST", path, token, partialKey, partial);
        assertThat(retry.status()).isEqualTo(200);
        assertThat(retry.body()).isEqualTo(first.body());
        var changed = api.call("POST", path, token, partialKey,
                Map.of("amountPesewas", 3_000, "method", "BANK"));
        assertThat(changed.status()).isEqualTo(409);

        String finalKey = UUID.randomUUID().toString();
        var remainder = Map.of("amountPesewas", 7_000, "method", "BANK");
        var paid = api.call("POST", path, token, finalKey, remainder);
        assertThat(paid.status()).isEqualTo(200);
        assertThat(paid.body().path("status").asString()).isEqualTo("PAID");
        assertThat(paid.body().path("paidAmountPesewas").asLong()).isEqualTo(10_000L);
        var finalRetry = api.call("POST", path, token, finalKey, remainder);
        assertThat(finalRetry.status()).isEqualTo(200);
        assertThat(finalRetry.body()).isEqualTo(paid.body());

        assertThat(db.sql("""
                SELECT count(*) FROM merchant_gl_journal_entry
                WHERE merchant_id = :merchant AND reference_id = :invoice AND reference_type = 'INVOICE_PAYMENT'
                """).param("merchant", merchant).param("invoice", invoice).query(Long.class).single()).isEqualTo(2L);
        assertThat(db.sql("SELECT paid_amount_pesewas FROM merchant_invoice WHERE id = :invoice")
                .param("invoice", invoice).query(Long.class).single()).isEqualTo(10_000L);
    }

    @Test
    void keyedInvoiceAndQuoteCreationCanRetryWithoutDuplicateDocumentsOrJournal() {
        TestApi api = new TestApi(port);
        String owner = "document-create-retry-" + UUID.randomUUID();
        UUID merchant = createMerchant(owner);
        String token = api.token(owner);
        String key = UUID.randomUUID().toString();
        var items = List.of(Map.of("description", "Goods", "quantity", 1, "unitPricePesewas", 10_000));
        var request = Map.of("merchantId", merchant, "customerName", "Retry test", "items", items);
        var different = Map.of("merchantId", merchant, "customerName", "Another customer", "items", items);

        var invoice = api.call("POST", "/v1/invoicing/invoices", token, key, request);
        assertThat(invoice.status()).isEqualTo(200);
        var repeatedInvoice = api.call("POST", "/v1/invoicing/invoices", token, key, request);
        assertThat(repeatedInvoice.status()).isEqualTo(200);
        assertThat(repeatedInvoice.body()).isEqualTo(invoice.body());
        assertThat(api.call("POST", "/v1/invoicing/invoices", token, key, different).status()).isEqualTo(409);

        var quote = api.call("POST", "/v1/invoicing/quotes", token, key, request);
        assertThat(quote.status()).isEqualTo(200);
        var repeatedQuote = api.call("POST", "/v1/invoicing/quotes", token, key, request);
        assertThat(repeatedQuote.status()).isEqualTo(200);
        assertThat(repeatedQuote.body()).isEqualTo(quote.body());
        assertThat(api.call("POST", "/v1/invoicing/quotes", token, key, different).status()).isEqualTo(409);

        assertThat(db.sql("SELECT count(*) FROM merchant_invoice WHERE merchant_id = :m")
                .param("m", merchant).query(Long.class).single()).isEqualTo(1L);
        assertThat(db.sql("SELECT count(*) FROM merchant_quote WHERE merchant_id = :m")
                .param("m", merchant).query(Long.class).single()).isEqualTo(1L);
        assertThat(db.sql("""
                SELECT count(*) FROM merchant_gl_journal_entry WHERE merchant_id = :m AND reference_type = 'INVOICE'
                """).param("m", merchant).query(Long.class).single()).isEqualTo(1L);
    }

    @Test
    void keylessDocumentCreationStillWorksButIsWarnedAboutDuplicates() {
        TestApi api = new TestApi(port);
        String owner = "document-keyless-" + UUID.randomUUID();
        UUID merchant = createMerchant(owner);
        String token = api.token(owner);
        var request = Map.of("merchantId", merchant, "customerName", "Keyless client",
                "items", List.of(Map.of("description", "Goods", "quantity", 1, "unitPricePesewas", 10_000)));
        for (String path : List.of("/v1/invoicing/invoices", "/v1/invoicing/quotes")) {
            var keyless = api.http.post().uri(path).headers(h -> h.setBearerAuth(token)).body(request)
                    .exchange((req, res) -> java.util.Map.entry(res.getStatusCode().value(),
                            String.valueOf(res.getHeaders().getFirst("Warning"))));
            assertThat(keyless.getKey()).isEqualTo(200);
            assertThat(keyless.getValue()).contains("Idempotency-Key");
            var keyed = api.http.post().uri(path).headers(h -> {
                        h.setBearerAuth(token);
                        h.set("Idempotency-Key", UUID.randomUUID().toString());
                    }).body(request)
                    .exchange((req, res) -> java.util.Map.entry(res.getStatusCode().value(),
                            String.valueOf(res.getHeaders().getFirst("Warning"))));
            assertThat(keyed.getKey()).isEqualTo(200);
            assertThat(keyed.getValue()).isEqualTo("null");
        }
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
