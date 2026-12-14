package com.elepay.common;

import java.time.OffsetDateTime;
import java.util.*;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Business settings managed by operations administrators in the console.
 *
 * <p>Each module declares its settings ({@link SettingDefinitions}); the code holds the default and an approved
 * change saved here overrides it. Changes reach this class only through maker-checker approval
 * ({@code PLATFORM_SETTING_CHANGE}), are versioned and audited, and every replica picks them up within the
 * refresh interval. A stored value that no longer validates is ignored in favour of the default and logged.
 */
@Service
public class PlatformSettings {
    private static final Logger log = LoggerFactory.getLogger(PlatformSettings.class);

    public record Stored(String value, int version, String updatedBy, OffsetDateTime updatedAt) {}

    /** What the console shows for one setting. */
    public record View(String key, String area, String label, String description, String unit, String defaultValue,
                       String value, int version, String updatedBy, OffsetDateTime updatedAt) {}

    public record HistoryEntry(int version, String oldValue, String newValue, String changedBy, String proposedBy,
                               UUID proposalId, String reason, OffsetDateTime changedAt) {}

    private final JdbcClient db;
    private final Audit audit;
    private final Map<String, SettingDefinition> definitions;
    private final long refreshMillis;
    private volatile Map<String, Stored> snapshot = Map.of();
    private volatile long loadedAt = Long.MIN_VALUE;

    @Autowired
    public PlatformSettings(JdbcClient db, Audit audit, List<SettingDefinitions> modules,
                            @Value("${elepay.platform-settings.refresh-ms:10000}") long refreshMillis) {
        this.db = db;
        this.audit = audit;
        Map<String, SettingDefinition> defs = new TreeMap<>();
        for (SettingDefinitions module : modules) {
            for (SettingDefinition d : module.settings()) {
                if (defs.putIfAbsent(d.key(), d) != null) throw new IllegalStateException("Duplicate setting " + d.key());
            }
        }
        this.definitions = Collections.unmodifiableMap(defs);
        this.refreshMillis = Math.max(0L, refreshMillis);
    }

    /** Current value: the approved stored value, or the code default. */
    public String get(SettingDefinition definition) {
        Stored s = current().get(definition.key());
        return s != null ? s.value() : definition.defaultValue();
    }

    public long getLong(SettingDefinition definition) {
        return Long.parseLong(get(definition));
    }

    public int getInt(SettingDefinition definition) {
        return Math.toIntExact(getLong(definition));
    }

    public double getDouble(SettingDefinition definition) {
        return Double.parseDouble(get(definition));
    }

    /** For services also built without Spring (tests): no store means the code default. */
    public static String valueOf(PlatformSettings settings, SettingDefinition definition) {
        return settings == null ? definition.defaultValue() : settings.get(definition);
    }

    public SettingDefinition definition(String key) {
        SettingDefinition d = definitions.get(key);
        if (d == null) throw ApiException.notFound("Unknown setting " + key);
        return d;
    }

    public List<View> list() {
        Map<String, Stored> stored = current();
        List<View> out = new ArrayList<>();
        for (SettingDefinition d : definitions.values()) {
            Stored s = stored.get(d.key());
            out.add(new View(d.key(), d.area(), d.label(), d.description(), d.unit(), d.defaultValue(),
                    s != null ? s.value() : d.defaultValue(), s != null ? s.version() : 0,
                    s != null ? s.updatedBy() : null, s != null ? s.updatedAt() : null));
        }
        out.sort(Comparator.comparing(View::area).thenComparing(View::key));
        return out;
    }

    public int version(String key) {
        Stored s = current().get(key);
        return s == null ? 0 : s.version();
    }

    /** Validates a proposed value against its rules and the other settings' current values. */
    public String validate(String key, String value) {
        SettingDefinition d = definition(key);
        if (value == null || value.isBlank()) throw ApiException.badRequest("invalid_setting", "A value is required");
        if (value.length() > 2000) throw ApiException.badRequest("invalid_setting", "Value is too long");
        try {
            return d.validator().validate(value, this::currentByKey);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("invalid_setting", d.label() + ": " + e.getMessage());
        }
    }

    /**
     * Applies an approved change. Fails if the setting changed since the proposal was made, so two approved
     * proposals cannot silently overwrite each other.
     */
    @Transactional
    public View apply(String key, String value, int expectedVersion, String approvedBy, String proposedBy,
                      UUID proposalId, String reason) {
        String normalised = validate(key, value);
        Stored before = db.sql("""
                SELECT value, version, updated_by, updated_at FROM platform_setting WHERE key = :k FOR UPDATE""")
                .param("k", key)
                .query((rs, i) -> new Stored(rs.getString(1), rs.getInt(2), rs.getString(3),
                        rs.getObject(4, OffsetDateTime.class)))
                .optional().orElse(null);
        int currentVersion = before == null ? 0 : before.version();
        if (currentVersion != expectedVersion) {
            throw ApiException.conflict("setting_changed",
                    "This setting changed after the proposal was made; reject it and propose again");
        }
        int next = currentVersion + 1;
        String oldValue = before == null ? definition(key).defaultValue() : before.value();
        db.sql("""
                INSERT INTO platform_setting (key, value, version, updated_by, updated_at)
                VALUES (:k, :v, :n, :by, now())
                ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value, version = EXCLUDED.version,
                    updated_by = EXCLUDED.updated_by, updated_at = now()""")
                .param("k", key).param("v", normalised).param("n", next).param("by", approvedBy).update();
        db.sql("""
                INSERT INTO platform_setting_history
                    (id, key, version, old_value, new_value, changed_by, proposed_by, proposal_id, reason)
                VALUES (:id, :k, :n, :old, :new, :by, :maker, :p, :reason)""")
                .param("id", UUID.randomUUID()).param("k", key).param("n", next).param("old", oldValue)
                .param("new", normalised).param("by", approvedBy).param("maker", proposedBy)
                .param("p", proposalId).param("reason", reason).update();
        audit.record(approvedBy, "platform_setting.changed", "setting:" + key, Map.of(
                "from", oldValue, "to", normalised, "version", next, "proposedBy", String.valueOf(proposedBy),
                "proposal", String.valueOf(proposalId), "reason", String.valueOf(reason)));
        loadedAt = Long.MIN_VALUE; // this replica sees the change at once; others within the refresh interval
        return list().stream().filter(v -> v.key().equals(key)).findFirst().orElseThrow();
    }

    public List<HistoryEntry> history(String key) {
        definition(key);
        return db.sql("""
                SELECT version, old_value, new_value, changed_by, proposed_by, proposal_id, reason, changed_at
                FROM platform_setting_history WHERE key = :k ORDER BY version DESC LIMIT 100""")
                .param("k", key)
                .query((rs, i) -> new HistoryEntry(rs.getInt(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getObject(6, UUID.class), rs.getString(7),
                        rs.getObject(8, OffsetDateTime.class)))
                .list();
    }

    private String currentByKey(String key) {
        SettingDefinition d = definitions.get(key);
        return d == null ? null : get(d);
    }

    private Map<String, Stored> current() {
        long now = System.currentTimeMillis();
        if (loadedAt != Long.MIN_VALUE && now - loadedAt < refreshMillis) return snapshot;
        synchronized (this) {
            if (loadedAt != Long.MIN_VALUE && System.currentTimeMillis() - loadedAt < refreshMillis) return snapshot;
            try {
                Map<String, Stored> rows = new HashMap<>();
                db.sql("SELECT key, value, version, updated_by, updated_at FROM platform_setting")
                        .query((rs, i) -> Map.entry(rs.getString(1), new Stored(rs.getString(2), rs.getInt(3),
                                rs.getString(4), rs.getObject(5, OffsetDateTime.class))))
                        .list().forEach(e -> rows.put(e.getKey(), e.getValue()));
                Map<String, Stored> valid = new HashMap<>();
                Function<String, String> lookup = k -> {
                    Stored s = rows.get(k);
                    SettingDefinition d = definitions.get(k);
                    return s != null ? s.value() : d == null ? null : d.defaultValue();
                };
                rows.forEach((k, s) -> {
                    SettingDefinition d = definitions.get(k);
                    if (d == null) return; // a retired setting: ignore
                    try {
                        d.validator().validate(s.value(), lookup);
                        valid.put(k, s);
                    } catch (IllegalArgumentException e) {
                        log.error("Stored setting {} (version {}) is invalid and is ignored: {}", k, s.version(), e.getMessage());
                    }
                });
                snapshot = Map.copyOf(valid);
                loadedAt = System.currentTimeMillis();
            } catch (RuntimeException e) {
                // Keep serving the last good values rather than failing payments on a transient DB error.
                log.warn("Could not refresh platform settings; keeping the previous values: {}", e.getMessage());
                if (loadedAt == Long.MIN_VALUE) loadedAt = System.currentTimeMillis() - refreshMillis + 1000;
            }
            return snapshot;
        }
    }
}
