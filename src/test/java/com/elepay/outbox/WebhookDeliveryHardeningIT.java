package com.elepay.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.common.OutboundUrlGuard;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

/** Bug-hunt II: W1 (stale claims), W2 (subscriptions), W3 (secrets encrypted at rest). */
class WebhookDeliveryHardeningIT extends PostgresTestBase {

    @Autowired JdbcClient db;
    @Autowired PlatformTransactionManager tm;
    @Autowired Webhooks webhooks;

    private UUID merchant() {
        UUID id = UUID.randomUUID();
        db.sql("""
                INSERT INTO merchant (id, legal_name, trading_name, kind, status, merchant_code, contact_phone, created_by)
                VALUES (:id, 'Hook Co', 'Hook Co', 'marketplace', 'active', :code, '0241234567', 'test')""")
                .param("id", id).param("code", String.valueOf(ThreadLocalRandom.current().nextInt(100000, 1000000)))
                .update();
        return id;
    }

    private UUID endpoint(UUID merchant, String url, String... events) {
        UUID id = UUID.randomUUID();
        db.sql("""
                INSERT INTO webhook_endpoint (id, merchant_id, url, secret, active, environment, event_types)
                VALUES (:id, :m, :url, 'whsec_plain', true, 'live', :ev)""")
                .param("id", id).param("m", merchant).param("url", url).param("ev", events).update();
        return id;
    }

    private UUID event(UUID merchant, String type) {
        UUID id = UUID.randomUUID();
        db.sql("""
                INSERT INTO outbox_event (id, aggregate_type, aggregate_id, event_type, payload, merchant_ids)
                VALUES (:id, 'test', :aid, :type, '{"ok":true}'::jsonb, :m)""")
                .param("id", id).param("aid", id.toString()).param("type", type).param("m", new UUID[] {merchant})
                .update();
        return id;
    }

    @Test
    void fanOutHonoursSubscriptions() {
        UUID m = merchant();
        UUID all = endpoint(m, "https://a.example/hook", "*");
        UUID refunds = endpoint(m, "https://b.example/hook", "refund.*");
        UUID paidOnly = endpoint(m, "https://c.example/hook", "checkout.paid");
        UUID e = event(m, "refund.completed");

        webhooks.handle(new Outbox.Event(e, 0, "test", e.toString(), "refund.completed", "{}", new UUID[] {m}));

        List<UUID> targets = db.sql("SELECT endpoint_id FROM webhook_delivery WHERE event_id = :e")
                .param("e", e).query(UUID.class).list();
        assertThat(targets).containsExactlyInAnyOrder(all, refunds).doesNotContain(paidOnly);
    }

    @Test
    void aWorkerWhoseClaimWasTakenOverDoesNotOverwriteTheDelivery() throws Exception {
        UUID m = merchant();
        UUID[] ids = new UUID[2];
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            // Another instance re-claims the delivery while this send is still in flight.
            db.sql("UPDATE webhook_delivery SET next_attempt_at = now() + interval '1 hour' WHERE event_id = :e")
                    .param("e", ids[0]).update();
            byte[] ok = "ok".getBytes();
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(ok); }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
            UUID endpoint = endpoint(m, url, "*");
            ids[0] = event(m, "checkout.paid");
            db.sql("""
                    INSERT INTO webhook_delivery (event_id, endpoint_id, status, next_attempt_at)
                    VALUES (:e, :w, 'pending', now() - interval '1 second')""")
                    .param("e", ids[0]).param("w", endpoint).update();

            OutboundUrlGuard permissive = new OutboundUrlGuard(true, true, false, Set.of(), Set.of(), Set.of());
            new Webhooks(db, false, permissive, tm).sendBatch(10);

            var row = db.sql("SELECT status, attempts FROM webhook_delivery WHERE event_id = :e")
                    .param("e", ids[0]).query((rs, i) -> rs.getString(1) + ":" + rs.getInt(2)).single();
            assertThat(row).as("the newer claim owns the row").isEqualTo("pending:0");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void signingSecretsAreEncryptedAtRestAndStillUsable() {
        UUID m = merchant();
        UUID id = UUID.randomUUID();
        webhooks.registerEndpoint(id, m, "https://d.example/hook", "whsec_secret123", "live", "d", List.of("*"));
        String stored = db.sql("SELECT secret FROM webhook_endpoint WHERE id = :id").param("id", id)
                .query(String.class).single();
        assertThat(stored).startsWith("ENC:v1:").doesNotContain("whsec_secret123");
        assertThat(webhooks.endpoint(m, id).orElseThrow().secret()).isEqualTo("whsec_secret123");

        UUID legacy = endpoint(m, "https://e.example/hook", "*");
        webhooks.encryptLegacySecrets();
        String migrated = db.sql("SELECT secret FROM webhook_endpoint WHERE id = :id").param("id", legacy)
                .query(String.class).single();
        assertThat(migrated).startsWith("ENC:v1:");
        assertThat(webhooks.endpoint(m, legacy).orElseThrow().secret()).isEqualTo("whsec_plain");
    }
}
