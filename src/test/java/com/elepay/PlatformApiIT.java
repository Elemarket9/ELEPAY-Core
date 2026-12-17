package com.elepay;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.ledger.Ledger;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.JsonNode;

/** Platform API orders, scoped credentials, delegated withdrawals and event recovery. */
@org.springframework.test.context.TestPropertySource(properties = "elepay.rails.recovery-enabled=false")
class PlatformApiIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired Ledger ledger;
    @Autowired org.springframework.jdbc.core.simple.JdbcClient db;

    TestApi api;
    String ops, mpOwner, sellerOwner;
    UUID marketplace, seller;

    @BeforeEach
    void setUp() {
        api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        ops = api.token("ops-" + s, "ops");
        mpOwner = api.token("mp-" + s);
        sellerOwner = api.token("seller-" + s);
        marketplace = merchant(mpOwner, "Sample Marketplace " + s, "marketplace");
        seller = merchant(sellerOwner, "Seller " + s, "merchant");
        String code = api.call("GET", "/v1/merchants/" + seller, sellerOwner, null, null).body().get("merchantCode").asString();
        api.call("POST", "/v1/merchants/" + marketplace + "/sellers", mpOwner, null, Map.of("merchantCode", code));
        api.call("POST", "/v1/merchants/" + seller + "/marketplaces/" + marketplace + "/accept", sellerOwner, null, null);
    }

    UUID merchant(String owner, String name, String kind) {
        UUID id = UUID.fromString(api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", name, "tradingName", name,
                "kind", kind, "contactPhone", "0241234567")).body().get("id").asString());
        api.call("POST", "/v1/ops/merchants/" + id + "/review", ops, null, Map.of("decision", "approve"));
        return id;
    }

    String key(UUID merchant, String owner, String... scopes) {
        java.util.List<String> scopeList = List.of(scopes);
        boolean payout = scopeList.contains("withdraw") || scopeList.contains("payouts");
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("label", "server");
        body.put("scopes", scopeList);
        body.put("keyType", payout ? "payout" : "secret");
        if (payout) body.put("allowedIps", List.of("127.0.0.1/32"));
        return api.call("POST", "/v1/merchants/" + merchant + "/api-keys", owner, null, body).body().get("secret").asString();
    }

    TestApi.Response withKey(String method, String path, String key, String idem, Object body) {
        return switch (method) {
            case "GET" -> api.http.get().uri(path).header("X-Elepay-Api-Key", key)
                    .exchange((rq, rs) -> new TestApi.Response(rs.getStatusCode().value(), read(rs)));
            default -> api.http.post().uri(path).header("X-Elepay-Api-Key", key)
                    .headers(h -> { if (idem != null) h.set("Idempotency-Key", idem); })
                    .body(body == null ? Map.of() : body)
                    .exchange((rq, rs) -> new TestApi.Response(rs.getStatusCode().value(), read(rs)));
        };
    }

    static JsonNode read(org.springframework.http.client.ClientHttpResponse rs) throws java.io.IOException {
        byte[] b = rs.getBody().readAllBytes();
        return b.length == 0 ? tools.jackson.databind.node.JsonNodeFactory.instance.nullNode()
                : new tools.jackson.databind.ObjectMapper().readTree(b);
    }

    @Test
    void sellerSyncResolvesExternalIdsAndIsolatesInvalidRows() {
        String base = "/v1/merchants/" + marketplace;
        String sync = base + "/seller-directory/sync";
        String credential = key(marketplace, mpOwner, "view", "seller_sync", "collect");
        String code = api.call("GET", "/v1/merchants/" + seller, sellerOwner, null, null).body().get("merchantCode").asString();
        var batch = List.of(Map.of("externalSellerId", "invalid seller"),
                Map.of("externalSellerId", "seller-1", "merchantCode", code));
        var result = withKey("POST", sync, credential, null, batch);
        assertThat(result.status()).as(result.body().toString()).isEqualTo(200);
        assertThat(result.body().get(0).get("status").asString()).isEqualTo("invalid_entry");
        assertThat(result.body().get(1).get("merchantId").asString()).isEqualTo(seller.toString());
        assertThat(withKey("POST", sync, credential, null, batch).body()).isEqualTo(result.body());
        var order = Map.of("allocations", List.of(Map.of("externalSellerId", "seller-1", "amount", 2500)));
        assertThat(withKey("POST", base + "/checkouts", credential, UUID.randomUUID().toString(), order).status()).isEqualTo(200);
        assertThat(withKey("POST", sync, key(marketplace, mpOwner, "collect"), null, batch).status()).isEqualTo(403);
        assertThat(withKey("POST", base + "/seller-directory/seller-1/destinations", credential, null,
                Map.of("type", "bank", "network", "GCB", "accountNumber", "1234567890", "accountName", "Example")).status()).isEqualTo(404);
    }

    @Test
    void approvedMarketplaceCanEnrollAndLaterAttestPendingSellers() {
        String path = "/v1/merchants/" + marketplace + "/seller-directory/sync";
        String credential = key(marketplace, mpOwner, "seller_sync");
        var profile = Map.of("kind","merchant","legalName","Test Seller","tradingName","Test Seller","contactPhone","0241234567");
        var missingEvidence = withKey("POST", path, credential, null,
                List.of(Map.of("externalSellerId","no-evidence","profile",profile,"marketplaceApproved",true))).body().get(0);
        assertThat(missingEvidence.get("status").asString()).isEqualTo("evidence_required");
        var batch = List.of(Map.of("externalSellerId","verified","profile",profile,"marketplaceApproved",true,"evidenceReference","kyc-001"),
                Map.of("externalSellerId","pending","profile",profile));
        var result = withKey("POST", path, credential, null, batch);
        assertThat(result.status()).as(result.body().toString()).isEqualTo(200);
        assertThat(result.body().get(0).get("status").asString()).isEqualTo("active");
        assertThat(result.body().get(1).get("status").asString()).isEqualTo("pending_review");
        var approval = List.of(Map.of("externalSellerId","pending","marketplaceApproved",true,"evidenceReference","kyc-002"));
        var enrolled = withKey("POST", path, credential, null, approval).body().get(0);
        assertThat(enrolled.get("merchantId")).isEqualTo(result.body().get(1).get("merchantId"));
        assertThat(enrolled.get("status").asString()).isEqualTo("active");
        assertThat(withKey("POST", path, credential, null, approval).body().get(0)).isEqualTo(enrolled);
    }

    @Test
    void pepFlaggedMarketplaceSellerIsSuspendedAndCannotBeAttested() {
        String pepName = "Kwame Flagged Seller " + UUID.randomUUID().toString().substring(0, 6);
        db.sql("""
                INSERT INTO pep_directory (id, full_name, position_title, jurisdiction, pep_tier, soundex_code, active)
                VALUES (:id, :n, 'Minister', 'GH', 'TIER_1', :sdx, true)""")
                .param("id", UUID.randomUUID()).param("n", pepName)
                .param("sdx", com.elepay.compliance.SanctionsScreeningService.computeSoundex(pepName)).update();
        String path = "/v1/merchants/" + marketplace + "/seller-directory/sync";
        String credential = key(marketplace, mpOwner, "seller_sync");
        var profile = Map.of("kind","merchant","legalName",pepName,"tradingName","Flagged","contactPhone","0241234567");

        // Auto-onboarding still activates instantly; screening then suspends the flagged seller.
        var enrolled = withKey("POST", path, credential, null, List.of(Map.of("externalSellerId","pep-auto",
                "profile",profile,"marketplaceApproved",true,"evidenceReference","kyc-pep-1"))).body().get(0);
        UUID autoId = UUID.fromString(enrolled.get("merchantId").asString());
        assertThat(db.sql("SELECT status FROM merchant WHERE id=:id").param("id", autoId).query(String.class).single())
                .isEqualTo("suspended");
        // Ops sees why: who onboarded it, the suspension note and the open screening flags.
        var controls = api.call("GET", "/v1/ops/merchants/" + autoId + "/controls", ops, null, null).body();
        assertThat(controls.get("merchant").get("reviewed_by").asString()).startsWith("partner-attestation:");
        assertThat(controls.get("merchant").get("managed_by_marketplace").asString()).startsWith("Sample Marketplace");
        assertThat(controls.get("merchant").get("review_note").asString()).contains("pep_match");
        assertThat(controls.get("screening").size()).isGreaterThan(0);
        // Support can open the merchant but not learn who was flagged as politically exposed.
        var supportView = api.call("GET", "/v1/ops/merchants/" + autoId + "/controls",
                api.token("support-" + UUID.randomUUID(), "support_agent"), null, null).body();
        assertThat(supportView.get("merchant").get("status").asString()).isEqualTo("suspended");
        assertThat(supportView.has("screening")).isFalse();
        assertThat(supportView.toString()).doesNotContain("pep_");

        // A flagged seller left pending cannot be activated by a later attestation.
        var pending = withKey("POST", path, credential, null,
                List.of(Map.of("externalSellerId","pep-later","profile",profile))).body().get(0);
        UUID laterId = UUID.fromString(pending.get("merchantId").asString());
        withKey("POST", path, credential, null, List.of(Map.of("externalSellerId","pep-later",
                "marketplaceApproved",true,"evidenceReference","kyc-pep-2")));
        assertThat(db.sql("SELECT status FROM merchant WHERE id=:id").param("id", laterId).query(String.class).single())
                .isEqualTo("pending_review");
    }

    @Test
    void platformCreatesQueriesAndCancelsOrdersAndRecoversEvents() {
        String collect = key(marketplace, mpOwner, "view", "collect", "refund");
        Map<String, Object> order = Map.of("orderReference", "ELM-1001", "description", "Sample Marketplace order 1001",
                "allocations", List.of(Map.of("merchantId", seller, "kind", "sale", "amount", 2500)));
        String idem = UUID.randomUUID().toString();
        var created = withKey("POST", "/v1/merchants/" + marketplace + "/checkouts", collect, idem, order);
        assertThat(created.status()).as(created.body().toString()).isEqualTo(200);
        assertThat(withKey("POST", "/v1/merchants/" + marketplace + "/checkouts", collect, idem, order).body())
                .isEqualTo(created.body());
        assertThat(withKey("POST", "/v1/merchants/" + marketplace + "/checkouts", collect, UUID.randomUUID().toString(), order)
                .body().get("code").asString()).isEqualTo("order_exists");
        JsonNode byOrder = withKey("GET", "/v1/merchants/" + marketplace + "/orders/ELM-1001", collect, null, null).body();
        assertThat(byOrder.get("reference").asString()).isEqualTo(created.body().get("reference").asString());
        assertThat(byOrder.get("status").asString()).isEqualTo("open");

        // Cancel the unpaid order; a cancelled order cannot be paid.
        String reference = created.body().get("reference").asString();
        assertThat(withKey("POST", "/v1/merchants/" + marketplace + "/checkouts/" + reference + "/cancel", collect, null, null)
                .body().get("status").asString()).isEqualTo("cancelled");
        assertThat(api.call("POST", "/v1/public/checkouts/" + reference + "/pay", null, UUID.randomUUID().toString(),
                Map.of("method", "momo", "phone", "0245550005", "network", "mtn")).status()).isEqualTo(409);

        // Event recovery API: stable ids in sequence order, scoped to the merchant.
        JsonNode events = withKey("GET", "/v1/merchants/" + marketplace + "/events?after=0", collect, null, null).body();
        assertThat(events.findValues("type").stream().map(JsonNode::asString).toList()).contains("checkout.cancelled");
        long last = events.get(events.size() - 1).get("sequence").asLong();
        assertThat(withKey("GET", "/v1/merchants/" + marketplace + "/events?after=" + last, collect, null, null).body()).isEmpty();
        assertThat(withKey("GET", "/v1/merchants/" + seller + "/events", collect, null, null).status()).isEqualTo(404);

        // The collect-scoped key cannot withdraw or submit payouts.
        assertThat(withKey("POST", "/v1/merchants/" + marketplace + "/payout-batches", collect, UUID.randomUUID().toString(),
                Map.of("items", List.of(Map.of("reference", "x", "amount", 1, "type", "momo", "network", "mtn",
                        "accountNumber", "0245550005", "accountName", "X")))).status()).isEqualTo(403);
    }

    @Test
    void singleStoreSignsCheckoutRetriesAndConfirmsPaidByOrderReference() {
        String owner = api.token("test-store-" + UUID.randomUUID());
        UUID store = merchant(owner, "Single store " + UUID.randomUUID(), "merchant");
        String base = "/v1/merchants/" + store;
        JsonNode bundle = api.call("POST", base + "/api-keys", owner, null,
                Map.of("label", "store", "scopes", List.of("view", "collect"), "keyType", "secret")).body();
        String apiKey = bundle.get("secret").asString();
        String signingSecret = bundle.get("signingSecret").asString();
        String checkoutPath = base + "/checkouts";
        String key = UUID.randomUUID().toString();
        String body = "{\"amount\":12000,\"orderReference\":\"STORE-1042\"}";
        var created = signedStorePost(checkoutPath, body, key, apiKey, signingSecret);
        assertThat(created.status()).as(created.body().toString()).isEqualTo(200);
        String reference = created.body().get("reference").asString();
        assertThat(created.body().get("payUrl").asString()).endsWith("/pay/" + reference);
        assertThat(signedStorePost(checkoutPath, body, key, apiKey, signingSecret).body()).isEqualTo(created.body());

        String orderPath = base + "/orders/STORE-1042";
        assertThat(withKey("GET", orderPath, apiKey, null, null).body().get("status").asString()).isEqualTo("open");
        String publicCheckout = "/v1/public/checkouts/" + reference;
        var offered = api.call("GET", publicCheckout, null, null, null);
        assertThat(offered.status()).isEqualTo(200);
        assertThat(offered.body().path("methods").findValues("method").stream().map(JsonNode::asString).toList())
                .doesNotContain("bank");
        assertThat(api.call("POST", publicCheckout + "/pay", null, UUID.randomUUID().toString(),
                Map.of("method", "bank")).status()).isEqualTo(422);
        assertThat(withKey("GET", orderPath, apiKey, null, null).body().get("status").asString()).isEqualTo("open");

        // Provider accepts the charge, but the phone never sees a definitive response.
        var initiated = api.call("POST", "/v1/public/checkouts/" + reference + "/pay", null, UUID.randomUUID().toString(),
                Map.of("method", "momo", "phone", "0245550002", "network", "mtn"));
        assertThat(initiated.status()).as(initiated.body().toString()).isEqualTo(200);
        assertThat(initiated.body().get("status").asString()).isEqualTo("processing");
        assertThat(initiated.body().get("railStatus").asString()).isEqualTo("unknown");
        assertThat(withKey("GET", orderPath, apiKey, null, null).body().get("status").asString()).isEqualTo("processing");
        String eventsPath = base + "/events?after=0";
        var beforeConfirmation = withKey("GET", eventsPath, apiKey, null, null);
        assertThat(beforeConfirmation.status()).isEqualTo(200);
        assertThat(beforeConfirmation.body().findValues("type").stream().map(JsonNode::asString).toList())
                .doesNotContain("checkout.paid");

        // No browser return or payment retry. Core asks the provider from the server.
        assertThat(api.call("POST", "/v1/ops/rails/recover", ops, null, null).status()).isEqualTo(200);

        var verified = withKey("GET", orderPath, apiKey, null, null);
        assertThat(verified.status()).isEqualTo(200);
        assertThat(verified.body().get("status").asString()).isEqualTo("paid");
        assertThat(verified.body().get("reference").asString()).isEqualTo(reference);
        assertThat(verified.body().get("subtotal").asLong()).isEqualTo(12000L);
        var events = withKey("GET", eventsPath, apiKey, null, null);
        assertThat(events.status()).isEqualTo(200);
        assertThat(java.util.stream.StreamSupport.stream(events.body().spliterator(), false)
                .filter(e -> e.path("type").asString().equals("checkout.paid")
                        && e.path("aggregateId").asString().equals(reference))
                .count()).isEqualTo(1L);
    }

    private TestApi.Response signedStorePost(String path, String body, String key, String apiKey, String secret) {
        String t = Long.toString(java.time.Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString();
        String signature = com.elepay.identity.RequestSigningFilter.computeSignatureV2(secret, t, "POST", path, "", nonce, key, body);
        return api.http.post().uri(path).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .header("X-Elepay-Api-Key", apiKey).header("Idempotency-Key", key)
                .header("X-Elepay-Timestamp", t).header("X-Elepay-Nonce", nonce)
                .header("X-Elepay-Signature-Version", "2").header("X-Elepay-Enforce-Signature", "true")
                .header("X-Elepay-Signature", signature).body(body)
                .exchange((rq, rs) -> new TestApi.Response(rs.getStatusCode().value(), read(rs)));
    }

    @Test
    void withdrawalScopeVerifiedDestinationAndDelegatedWithdrawal() {
        ledger.post(Ledger.Posting.of("test-funding", seller.toString(), "funding", List.of(
                Ledger.Leg.debit(Ledger.clearing("sandbox"), 50_000),
                Ledger.Leg.credit(Ledger.code("merchant", seller, "available", "GHS"), 50_000))));
        JsonNode destination = api.call("POST", "/v1/merchants/" + seller + "/settlement-destinations", sellerOwner, null,
                Map.of("type", "momo", "network", "mtn", "accountNumber", "0245550005", "accountName", "Seller")).body();
        assertThat(destination.get("verification").asString()).isEqualTo("verified");
        JsonNode unverified = api.call("POST", "/v1/merchants/" + seller + "/settlement-destinations", sellerOwner, null,
                Map.of("type", "bank", "network", "GCB", "accountNumber", "1234567899", "accountName", "Seller")).body();
        assertThat(unverified.get("verification").asString()).isEqualTo("unverified");
        assertThat(api.call("POST", "/v1/merchants/" + seller + "/settlement-destinations", sellerOwner, null,
                Map.of("type", "bank", "network", "GCB", "accountNumber", "1234567890", "accountName", "Seller"))
                .body().get("code").asString()).isEqualTo("account_not_found");

        String withdrawKey = key(seller, sellerOwner, "view", "withdraw");
        String path = "/v1/merchants/" + seller + "/withdrawals";
        assertThat(withKey("POST", path, withdrawKey, UUID.randomUUID().toString(),
                Map.of("amount", 1000, "destinationId", unverified.get("id").asString())).body().get("code").asString())
                .isEqualTo("destination_unverified");
        String idem = UUID.randomUUID().toString();
        var w = withKey("POST", path, withdrawKey, idem, Map.of("amount", 10_000, "destinationId", destination.get("id").asString()));
        assertThat(w.status()).as(w.body().toString()).isEqualTo(200);
        String withdrawal = w.body().get("items").get(0).get("reference").asString();
        assertThat(withKey("POST", path, withdrawKey, idem, Map.of("amount", 10_000,
                "destinationId", destination.get("id").asString())).body().get("reference").asString())
                .isEqualTo(w.body().get("reference").asString());
        assertThat(ledger.balance(Ledger.code("merchant", seller, "reserved", "GHS"))).isEqualTo(10_000);
        api.call("POST", "/v1/ops/rails/recover", ops, null, null);
        assertThat(withKey("GET", path + "/" + withdrawal, withdrawKey, null, null).body().get("status").asString())
                .isEqualTo("succeeded");
        assertThat(withKey("GET", path, withdrawKey, null, null).body()).hasSize(1);

        // Newer non-withdrawal payouts must not hide the old withdrawal from either read endpoint.
        db.sql("""
                INSERT INTO payout (id, reference, client_reference, owner_type, owner_id, destination,
                                    amount, rail, status, requested_by, created_at)
                SELECT gen_random_uuid(), p.reference || '-other-' || n, 'vendor-' || n, p.owner_type, p.owner_id,
                       p.destination, p.amount, p.rail, 'rejected', 'test', p.created_at + interval '1 second'
                FROM payout p CROSS JOIN generate_series(1, 500) AS n WHERE p.reference = :ref
                """).param("ref", withdrawal).update();
        assertThat(withKey("GET", path + "/" + withdrawal, withdrawKey, null, null).status()).isEqualTo(200);
        assertThat(withKey("GET", path, withdrawKey, null, null).body()).hasSize(1);

        // A platform key acts for the seller only with delegated withdrawal permission.
        String platformKey = key(marketplace, mpOwner, "view", "withdraw");
        Map<String, Object> body = Map.of("amount", 5_000, "destinationId", destination.get("id").asString());
        assertThat(withKey("POST", path, platformKey, UUID.randomUUID().toString(), body).status()).isEqualTo(404);
        api.call("PUT", "/v1/merchants/" + seller + "/delegations/" + marketplace, sellerOwner, null,
                Map.of("permissions", List.of("withdraw")));
        assertThat(withKey("POST", path, platformKey, UUID.randomUUID().toString(), body).status()).isEqualTo(200);
        // Delegation covers withdrawals only, not viewing balances.
        assertThat(withKey("GET", "/v1/merchants/" + seller + "/balances", platformKey, null, null).status()).isEqualTo(404);
        api.call("DELETE", "/v1/merchants/" + seller + "/delegations/" + marketplace, sellerOwner, null, null);
        assertThat(withKey("POST", path, platformKey, UUID.randomUUID().toString(), body).status()).isEqualTo(404);
        api.call("POST", "/v1/ops/rails/recover", ops, null, null);
        assertThat(ledger.balance(Ledger.code("merchant", seller, "available", "GHS"))).isEqualTo(35_000);
        assertThat(ledger.integrity().ok()).isTrue();
    }
}
