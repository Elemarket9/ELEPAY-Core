package com.elepay.checkout;

import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import java.time.OffsetDateTime;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;

@Service
class StoreCheckoutReturns {
    private static final String ORDER = "{orderReference}";
    private static final String RECORD = "_elepay-checkout.";
    private static final Pattern HOST = Pattern.compile(
            "(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])");
    private static final Pattern PATH = Pattern.compile("(?:/[A-Za-z0-9_:.~-]+)+/?");
    private static final Pattern ORDER_REF = Pattern.compile("[A-Za-z0-9._:-]{1,100}");

    private final JdbcClient db;
    private final CheckoutDomainProof dns;
    private final Audit audit;
    private final TransactionTemplate tx;

    StoreCheckoutReturns(JdbcClient db, CheckoutDomainProof dns, Audit audit, PlatformTransactionManager tm) {
        this.db = db;
        this.dns = dns;
        this.audit = audit;
        this.tx = new TransactionTemplate(tm);
    }

    record Configuration(String host, String pathTemplate, String dnsRecord, String dnsValue, OffsetDateTime verifiedAt) {}
    private record Binding(UUID id, String host, String template, String proof, OffsetDateTime verifiedAt) {
        Configuration configuration() {
            return new Configuration(host, template, RECORD + host, proof, verifiedAt);
        }
    }

    private java.util.Optional<Binding> binding(UUID merchant) {
        return db.sql("""
                SELECT binding_id, host, path_template, proof, verified_at FROM checkout_return_domain
                WHERE merchant_id = :merchant""").param("merchant", merchant).query((rs, row) ->
                new Binding(rs.getObject("binding_id", UUID.class), rs.getString("host"),
                        rs.getString("path_template"), rs.getString("proof"),
                        rs.getObject("verified_at", OffsetDateTime.class))).optional();
    }

    Configuration settings(UUID merchant) {
        return binding(merchant).map(Binding::configuration)
                .orElseGet(() -> new Configuration(null, null, null, null, null));
    }

    Configuration configure(UUID merchant, String domain, String path, String actor) {
        String host = normalizeHost(domain);
        if (path.length() > 400 || path.indexOf(ORDER) < 0 || path.indexOf(ORDER) != path.lastIndexOf(ORDER)
                || !path.matches(".*?/\\{orderReference}(?:/.*)?") || resolvePath(path, "1042") == null) {
            throw ApiException.badRequest("invalid_return_path",
                    "Use an order path such as /order/{orderReference}, with the reference as its own path segment.");
        }
        return tx.execute(ignored -> {
            db.sql("""
                    INSERT INTO checkout_return_domain (merchant_id, binding_id, host, path_template, proof)
                    VALUES (:merchant, :id, :host, :path, :proof)
                    ON CONFLICT (merchant_id) DO UPDATE SET
                        host = excluded.host, path_template = excluded.path_template,
                        binding_id = CASE WHEN checkout_return_domain.host = excluded.host
                            THEN checkout_return_domain.binding_id ELSE excluded.binding_id END,
                        proof = CASE WHEN checkout_return_domain.host = excluded.host
                            THEN checkout_return_domain.proof ELSE excluded.proof END,
                        verified_at = CASE WHEN checkout_return_domain.host = excluded.host
                            THEN checkout_return_domain.verified_at ELSE NULL END
                    """).param("merchant", merchant).param("id", UUID.randomUUID()).param("host", host)
                    .param("path", path).param("proof", "elepay-checkout=" + UUID.randomUUID()).update();
            audit.record(actor, "checkout.return.configured", "merchant:" + merchant, Map.of("host", host));
            return settings(merchant);
        });
    }

    Configuration verify(UUID merchant, String actor) {
        Binding current = binding(merchant).orElseThrow(() -> ApiException.notFound("No checkout return domain configured"));
        if (!dns.matches(RECORD + current.host(), current.proof())) {
            throw ApiException.conflict("return_domain_not_verified", "The expected DNS TXT record is not visible yet.");
        }
        return tx.execute(ignored -> {
            int verified = db.sql("""
                    UPDATE checkout_return_domain SET verified_at = now()
                    WHERE merchant_id = :merchant AND binding_id = :id
                    """).param("merchant", merchant).param("id", current.id()).update();
            if (verified != 1) throw ApiException.conflict("return_domain_changed", "The return domain changed. Verify it again.");
            audit.record(actor, "checkout.return.verified", "merchant:" + merchant, Map.of("host", current.host()));
            return settings(merchant);
        });
    }

    void remove(UUID merchant, String actor) {
        tx.executeWithoutResult(ignored -> {
            if (db.sql("DELETE FROM checkout_return_domain WHERE merchant_id = :merchant")
                    .param("merchant", merchant).update() == 1) {
                audit.record(actor, "checkout.return.removed", "merchant:" + merchant, Map.of());
            }
        });
    }

    void bind(UUID merchant, UUID checkout, String orderReference) {
        if (orderReference == null) return;
        binding(merchant).filter(b -> b.verifiedAt() != null).ifPresent(b -> {
            String path = resolvePath(b.template(), orderReference);
            if (path == null) return;
            db.sql("UPDATE checkout SET return_binding_id = :binding, return_path = :path WHERE id = :id")
                    .param("binding", b.id()).param("path", path).param("id", checkout).update();
        });
    }

    String url(UUID checkout) {
        return db.sql("""
                SELECT d.host, c.return_path FROM checkout c
                JOIN checkout_return_domain d ON d.merchant_id = c.collector_id AND d.binding_id = c.return_binding_id
                WHERE c.id = :checkout AND d.verified_at IS NOT NULL
                """).param("checkout", checkout)
                .query((rs, row) -> "https://" + rs.getString(1) + rs.getString(2))
                .optional().orElse(null);
    }

    static String normalizeHost(String domain) {
        String host = domain.trim().toLowerCase(Locale.ROOT);
        // Leave space for the TXT label. Use a DNS host only, not a URL, wildcard, port or IP.
        if (host.length() + RECORD.length() > 253 || !HOST.matcher(host).matches()
                || host.equals("localhost") || host.endsWith(".localhost") || host.endsWith(".local")) {
            throw ApiException.badRequest("invalid_return_domain", "Enter the store's exact DNS hostname, without a scheme or path.");
        }
        return host;
    }

    static String resolvePath(String template, String reference) {
        if (!ORDER_REF.matcher(reference).matches() || reference.equals(".") || reference.equals("..")) return null;
        String path = template.replace(ORDER, reference);
        if (!PATH.matcher(path).matches() || path.length() > 512) return null;
        for (String part : path.split("/")) {
            if (part.equals(".") || part.equals("..")) return null;
        }
        return path;
    }
}
