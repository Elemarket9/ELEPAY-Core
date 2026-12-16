package com.elepay.merchanttools.restaurant;

import com.elepay.checkout.PosCheckoutGateway;
import com.elepay.common.ApiException;
import com.elepay.common.Idempotency;
import com.elepay.merchant.MerchantAccess;
import com.elepay.merchanttools.inventory.ProductCatalogService;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Guests scan the QR code on their table, see the menu and ask for dishes. Anyone holding the code can ask, also
 * from outside, so nothing reaches the kitchen or a bill until a waiter at the branch accepts it. No payment here.
 */
@Service
public class GuestTableService {
    static final int WAIT_MINUTES = 20;
    static final int MAX_WAITING_PER_TABLE = 3;
    static final int MAX_PER_HOUR_PER_TABLE = 20;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcClient db;
    private final MerchantAccess merchants;
    private final ProductCatalogService catalog;
    private final PosCheckoutGateway checkout;
    private final ObjectMapper json;

    public GuestTableService(JdbcClient db, MerchantAccess merchants, ProductCatalogService catalog,
                             PosCheckoutGateway checkout, ObjectMapper json) {
        this.db = db;
        this.merchants = merchants;
        this.catalog = catalog;
        this.checkout = checkout;
        this.json = json;
    }

    public record TableLink(UUID tableId, String tableNumber, String url) {}
    public record MenuItem(UUID variantId, String name, String category, long pricePesewas) {}
    public record Menu(String restaurant, String tableNumber, List<MenuItem> items) {}
    public record Choice(UUID variantId, int quantity, String notes) {}
    public record Line(UUID variantId, String name, int quantity, long pricePesewas, String notes) {}
    public record RequestStatus(UUID id, String status) {}
    public record Waiting(UUID id, UUID tableId, String tableNumber, List<Line> items, long totalPesewas,
                          OffsetDateTime createdAt) {}
    public record Accepted(UUID tableId, List<Line> items, UUID orderId) {}
    private record Table(UUID id, UUID merchantId, String tableNumber, String restaurant) {}

    @Transactional
    public TableLink newLink(UUID merchantId, UUID tableId, String actor) {
        byte[] raw = new byte[24];
        RANDOM.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        db.sql("""
                INSERT INTO restaurant_table_link (table_id, merchant_id, token_hash, created_by)
                VALUES (:t, :m, :hash, :by)
                ON CONFLICT (table_id) DO UPDATE
                SET token_hash = EXCLUDED.token_hash, created_by = EXCLUDED.created_by, created_at = now()
                """).param("t", tableId).param("m", merchantId).param("hash", Idempotency.sha256(token))
                .param("by", actor).update();
        String number = db.sql("SELECT table_number FROM restaurant_table WHERE id = :t").param("t", tableId)
                .query(String.class).single();
        return new TableLink(tableId, number, checkout.tableUrl(token));
    }

    public void removeLink(UUID tableId) {
        db.sql("DELETE FROM restaurant_table_link WHERE table_id = :t").param("t", tableId).update();
    }

    private Table table(String token) {
        ApiException gone = ApiException.notFound("This table code no longer works. Ask a member of staff.");
        if (token == null || !token.matches("[A-Za-z0-9_-]{32}")) throw gone;
        record Found(UUID id, UUID merchantId, String tableNumber) {}
        Found found = db.sql("""
                SELECT t.id, l.merchant_id, t.table_number FROM restaurant_table_link l
                JOIN restaurant_table t ON t.id = l.table_id WHERE l.token_hash = :hash
                """).param("hash", Idempotency.sha256(token)).query(Found.class).optional().orElseThrow(() -> gone);
        var merchant = merchants.find(found.merchantId()).filter(m -> "active".equals(m.status())).orElseThrow(() -> gone);
        return new Table(found.id(), found.merchantId(), found.tableNumber(), merchant.tradingName());
    }

    static String label(ProductCatalogService.CatalogRow row) {
        return row.variantName() == null || row.variantName().equals("Standard") ? row.productName()
                : row.productName() + " (" + row.variantName() + ")";
    }

    public Menu menu(String token) {
        Table table = table(token);
        return new Menu(table.restaurant(), table.tableNumber(), catalog.listCatalog(table.merchantId()).stream()
                .map(r -> new MenuItem(r.variantId(), label(r), r.categoryName(), r.retailPricePesewas())).toList());
    }

    @Transactional
    public RequestStatus ask(String token, String key, List<Choice> choices) {
        Table table = table(token);
        if (key == null || !key.matches("[A-Za-z0-9._:-]{8,64}"))
            throw ApiException.badRequest("request_key_required", "Send a request key");
        if (choices == null || choices.isEmpty() || choices.size() > 30)
            throw ApiException.badRequest("invalid_order", "Choose 1 to 30 dishes");
        // One at a time per table, so the limits below hold for requests sent together.
        db.sql("SELECT id FROM restaurant_table WHERE id = :t FOR UPDATE").param("t", table.id()).query(UUID.class).single();
        var earlier = db.sql("SELECT id FROM restaurant_guest_request WHERE table_id = :t AND client_key = :k")
                .param("t", table.id()).param("k", key).query(UUID.class).optional();
        if (earlier.isPresent()) return status(token, earlier.get());

        record Load(long waiting, long recent) {}
        Load load = db.sql("""
                SELECT count(*) FILTER (WHERE status = 'PENDING' AND expires_at > now()) AS waiting,
                       count(*) AS recent
                FROM restaurant_guest_request WHERE table_id = :t AND created_at > now() - interval '1 hour'
                """).param("t", table.id()).query(Load.class).single();
        if (load.waiting() >= MAX_WAITING_PER_TABLE || load.recent() >= MAX_PER_HOUR_PER_TABLE)
            throw ApiException.conflict("too_many_requests", "Staff still have to look at this table's earlier requests");

        Map<UUID, ProductCatalogService.CatalogRow> menu = catalog.listCatalog(table.merchantId()).stream()
                .collect(Collectors.toMap(ProductCatalogService.CatalogRow::variantId, Function.identity()));
        List<Line> lines = new ArrayList<>();
        Set<UUID> seen = new HashSet<>();
        long total = 0;
        for (Choice c : choices) {
            if (c == null || c.variantId() == null || !seen.add(c.variantId()) || c.quantity() < 1 || c.quantity() > 20
                    || (c.notes() != null && c.notes().length() > 200))
                throw ApiException.badRequest("invalid_item", "Invalid quantity or item notes");
            var row = menu.get(c.variantId());
            if (row == null) throw ApiException.conflict("not_on_menu", "A dish you chose is no longer on the menu");
            String notes = c.notes() == null || c.notes().isBlank() ? null : c.notes().strip();
            lines.add(new Line(row.variantId(), label(row), c.quantity(), row.retailPricePesewas(), notes));
            total = Math.addExact(total, Math.multiplyExact(row.retailPricePesewas(), c.quantity()));
        }
        UUID id = UUID.randomUUID();
        db.sql("""
                INSERT INTO restaurant_guest_request (id, merchant_id, table_id, client_key, items, total_pesewas, expires_at)
                VALUES (:id, :m, :t, :k, CAST(:items AS jsonb), :total, now() + make_interval(mins => :mins))
                """).param("id", id).param("m", table.merchantId()).param("t", table.id()).param("k", key)
                .param("items", json.writeValueAsString(lines)).param("total", total).param("mins", WAIT_MINUTES).update();
        return new RequestStatus(id, "PENDING");
    }

    /** Only someone with the table's code can follow its requests. */
    public RequestStatus status(String token, UUID requestId) {
        Table table = table(token);
        return db.sql("""
                SELECT id, CASE WHEN status = 'PENDING' AND expires_at <= now() THEN 'EXPIRED' ELSE status END AS status
                FROM restaurant_guest_request WHERE id = :id AND table_id = :t
                """).param("id", requestId).param("t", table.id()).query(RequestStatus.class).optional()
                .orElseThrow(() -> ApiException.notFound("Request not found"));
    }

    public List<Waiting> waiting(UUID merchantId, UUID branchId) {
        return db.sql("""
                SELECT r.id, r.table_id, t.table_number, r.items::text, r.total_pesewas, r.created_at
                FROM restaurant_guest_request r JOIN restaurant_table t ON t.id = r.table_id
                WHERE r.merchant_id = :m AND COALESCE(t.branch_id, t.waiter_branch_id) = :b
                  AND r.status = 'PENDING' AND r.expires_at > now()
                ORDER BY r.created_at LIMIT 100
                """).param("m", merchantId).param("b", branchId)
                .query((rs, i) -> new Waiting(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                        lines(rs.getString(4)), rs.getLong(5), rs.getObject(6, OffsetDateTime.class))).list();
    }

    private List<Line> lines(String raw) {
        return json.readValue(raw, new TypeReference<List<Line>>() {});
    }

    /** Locks a request a waiter is deciding on. An accepted one comes back with its order, so a retry is harmless. */
    @Transactional
    public Accepted take(UUID merchantId, UUID branchId, UUID requestId) {
        record Row(UUID tableId, String items, String status, UUID orderId, OffsetDateTime expiresAt) {}
        Row row = db.sql("""
                SELECT r.table_id, r.items::text AS items, r.status, r.order_id, r.expires_at
                FROM restaurant_guest_request r JOIN restaurant_table t ON t.id = r.table_id
                WHERE r.id = :id AND r.merchant_id = :m AND COALESCE(t.branch_id, t.waiter_branch_id) = :b
                FOR UPDATE OF r
                """).param("id", requestId).param("m", merchantId).param("b", branchId).query(Row.class).optional()
                .orElseThrow(() -> ApiException.notFound("Request not found"));
        List<Line> lines = lines(row.items());
        if ("ACCEPTED".equals(row.status())) return new Accepted(row.tableId(), lines, row.orderId());
        if (!"PENDING".equals(row.status()) || row.expiresAt().isBefore(OffsetDateTime.now()))
            throw ApiException.conflict("request_closed", "This request was declined or has expired");
        Map<UUID, Long> prices = catalog.listCatalog(merchantId).stream().collect(Collectors.toMap(
                ProductCatalogService.CatalogRow::variantId, ProductCatalogService.CatalogRow::retailPricePesewas));
        for (Line line : lines) {
            if (!Long.valueOf(line.pricePesewas()).equals(prices.get(line.variantId())))
                throw ApiException.conflict("menu_changed",
                        line.name() + " changed price or left the menu. Decline this request and ask the guest to send it again.");
        }
        return new Accepted(row.tableId(), lines, null);
    }

    void close(UUID requestId, String status, UUID orderId, String actor) {
        db.sql("""
                UPDATE restaurant_guest_request SET status = :s, order_id = :o, decided_by = :by, decided_at = now()
                WHERE id = :id AND status = 'PENDING'
                """).param("s", status).param("o", orderId).param("by", actor).param("id", requestId).update();
    }
}
