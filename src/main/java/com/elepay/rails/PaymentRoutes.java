package com.elepay.rails;

import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The approved route of each kind of payment: its main connection and an optional backup. Read by
 * {@link RailRegistry#select} for every new payment, so a change takes effect on all replicas at once. Changes reach
 * this class only through maker-checker approval ({@link PaymentRouteChangeHandler}), are versioned and keep a history.
 */
@Service
public class PaymentRoutes {
    static final Set<String> CHANNELS = Set.of("momo", "card", "bank", "ghqr");

    public record Route(String channel, String network, String mainRail, String backupRail, int costBps, long costFixed,
                        boolean enabled, int version, String updatedBy, OffsetDateTime updatedAt) {}

    /** What a maker asks for. {@code expectedVersion} is the version they were looking at; 0 for a new route. */
    record Change(String channel, String network, String mainRail, String backupRail, int costBps, long costFixed,
                  boolean enabled, int expectedVersion) {}

    public record HistoryEntry(int version, String mainRail, String backupRail, int costBps, long costFixed,
                               boolean enabled, String approvedBy, String proposedBy, UUID proposalId, String reason,
                               OffsetDateTime changedAt) {}

    private final JdbcClient db;
    private final Audit audit;

    PaymentRoutes(JdbcClient db, Audit audit) {
        this.db = db;
        this.audit = audit;
    }

    /** Mobile money is routed per network; every other channel has one route, named after the channel. */
    static String networkKey(String channel, String network) {
        if (!"momo".equals(channel)) return channel;
        return network == null ? "" : network.trim().toLowerCase(Locale.ROOT);
    }

    /** The route in force, or empty when none was approved or it was switched off. */
    Optional<Route> active(String channel, String network) {
        return find(channel, networkKey(channel, network)).filter(Route::enabled);
    }

    Optional<Route> find(String channel, String network) {
        return db.sql("SELECT * FROM payment_route WHERE channel = :c AND network = :n")
                .param("c", channel).param("n", network).query(PaymentRoutes::map).optional();
    }

    List<Route> list() {
        return db.sql("SELECT * FROM payment_route ORDER BY channel, network").query(PaymentRoutes::map).list();
    }

    List<HistoryEntry> history(String channel, String network) {
        return db.sql("""
                SELECT * FROM payment_route_history WHERE channel = :c AND network = :n
                ORDER BY version DESC LIMIT 100""")
                .param("c", channel).param("n", network)
                .query((rs, i) -> new HistoryEntry(rs.getInt("version"), rs.getString("main_rail"),
                        rs.getString("backup_rail"), rs.getInt("cost_bps"), rs.getLong("cost_fixed"),
                        rs.getBoolean("enabled"), rs.getString("approved_by"), rs.getString("proposed_by"),
                        rs.getObject("proposal_id", UUID.class), rs.getString("reason"),
                        rs.getObject("changed_at", OffsetDateTime.class)))
                .list();
    }

    /** Applies an approved, validated change. Refused if the route changed since the proposal was made. */
    @Transactional
    Route apply(Change c, String approvedBy, String proposedBy, UUID proposalId, String reason) {
        int next = c.expectedVersion() + 1;
        // Insert a first version, or replace exactly the version the maker saw; anything else changes no row.
        int changed = c.expectedVersion() == 0
                ? bind(db.sql("""
                        INSERT INTO payment_route (channel, network, main_rail, backup_rail, cost_bps, cost_fixed,
                                                   enabled, version, updated_by)
                        VALUES (:c, :n, :main, :backup, :bps, :fixed, :enabled, :next, :by)
                        ON CONFLICT (channel, network) DO NOTHING"""), c, next, approvedBy).update()
                : bind(db.sql("""
                        UPDATE payment_route SET main_rail = :main, backup_rail = :backup, cost_bps = :bps,
                               cost_fixed = :fixed, enabled = :enabled, version = :next, updated_by = :by,
                               updated_at = now()
                        WHERE channel = :c AND network = :n AND version = :next - 1"""), c, next, approvedBy).update();
        if (changed != 1) {
            throw ApiException.conflict("route_changed",
                    "This route changed after the proposal was made; reject it and propose again");
        }
        bind(db.sql("""
                INSERT INTO payment_route_history (id, channel, network, version, main_rail, backup_rail, cost_bps,
                                                   cost_fixed, enabled, approved_by, proposed_by, proposal_id, reason)
                VALUES (:id, :c, :n, :next, :main, :backup, :bps, :fixed, :enabled, :by, :maker, :proposal, :reason)"""),
                c, next, approvedBy)
                .param("id", UUID.randomUUID()).param("maker", proposedBy).param("proposal", proposalId)
                .param("reason", reason).update();
        audit.record(approvedBy, "payment_route.changed", "route:" + c.channel() + ":" + c.network(), Map.of(
                "main", c.mainRail(), "backup", String.valueOf(c.backupRail()), "enabled", c.enabled(),
                "version", next, "proposedBy", proposedBy, "proposal", String.valueOf(proposalId),
                "reason", String.valueOf(reason)));
        return find(c.channel(), c.network()).orElseThrow();
    }

    private static JdbcClient.StatementSpec bind(JdbcClient.StatementSpec sql, Change c, int next, String by) {
        return sql.param("c", c.channel()).param("n", c.network()).param("main", c.mainRail())
                .param("backup", c.backupRail()).param("bps", c.costBps()).param("fixed", c.costFixed())
                .param("enabled", c.enabled()).param("next", next).param("by", by);
    }

    private static Route map(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Route(rs.getString("channel"), rs.getString("network"), rs.getString("main_rail"),
                rs.getString("backup_rail"), rs.getInt("cost_bps"), rs.getLong("cost_fixed"), rs.getBoolean("enabled"),
                rs.getInt("version"), rs.getString("updated_by"), rs.getObject("updated_at", OffsetDateTime.class));
    }
}
