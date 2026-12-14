package com.elepay.compliance;

import com.elepay.common.ApiException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * AML transaction monitoring engine (Algorithm 045).
 * Evaluates transactional behavior against scenario-based rules (rapid flow-through,
 * volume spikes, high-risk jurisdictions, and dormant reactivation) to generate auditable cases.
 */
public class AmlMonitoringService {

    public enum AmlRule {
        RAPID_MOVEMENT,
        VELOCITY_SPIKE,
        HIGH_RISK_JURISDICTION,
        DORMANT_ACTIVATION
    }

    public enum CaseStatus {
        OPEN,
        INVESTIGATING,
        ESCALATED_STR,
        CLOSED_FALSE_POSITIVE
    }

    public record AmlCase(
            UUID id,
            String caseNumber,
            UUID customerId,
            AmlRule triggeredRule,
            String priority,
            double priorityScore,
            long exposurePesewas,
            double confidenceScore,
            CaseStatus status,
            String evidencePayload,
            UUID assignedTo,
            Instant createdAt,
            Instant updatedAt
    ) {}

    public record AmlEvent(
            UUID transactionId,
            UUID customerId,
            String direction, // "INFLOW" or "OUTFLOW"
            long amountPesewas,
            String currency,
            String destinationCountry,
            Instant lastActivityTimestamp,
            long averageDailyBaselinePesewas,
            Instant timestamp
    ) {}

    private final JdbcClient db;
    private final Map<UUID, AmlCase> cases = new ConcurrentHashMap<>();
    private static final Set<String> HIGH_RISK_JURISDICTIONS = Set.of("IR", "KP", "MM", "SY", "YE");
    private final long dormancyDaysThreshold;
    private final long dormancyMinAmountPesewas;
    private final int velocitySpikeMultiplier;
    private final long rapidMovementWindowMinutes;
    private final double rapidMovementRatio;

    private com.elepay.common.SettingValues liveSettings;

    /** Business thresholds are console settings (maker-checker), not environment variables. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlatformSettings(com.elepay.common.PlatformSettings platformSettings) {
        this.liveSettings = platformSettings;
    }

    private long dormancyDaysThreshold() {
        return liveSettings != null ? liveSettings.getLong(ComplianceSettings.DORMANCY_DAYS) : dormancyDaysThreshold;
    }

    private long dormancyMinAmountPesewas() {
        return liveSettings != null ? liveSettings.getLong(ComplianceSettings.DORMANCY_MIN_AMOUNT) : dormancyMinAmountPesewas;
    }

    private int velocitySpikeMultiplier() {
        return liveSettings != null ? (int) liveSettings.getLong(ComplianceSettings.VELOCITY_SPIKE_MULTIPLIER) : velocitySpikeMultiplier;
    }

    private long rapidMovementWindowMinutes() {
        return liveSettings != null ? liveSettings.getLong(ComplianceSettings.RAPID_MOVEMENT_WINDOW) : rapidMovementWindowMinutes;
    }

    private double rapidMovementRatio() {
        return liveSettings != null ? liveSettings.getDouble(ComplianceSettings.RAPID_MOVEMENT_RATIO) : rapidMovementRatio;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AmlMonitoringService(JdbcClient db) {
        this(db, 180L, 1_000_000L, 4, 15L, 0.80);
    }

    public AmlMonitoringService(
            JdbcClient db,
            long dormancyDaysThreshold,
            long dormancyMinAmountPesewas,
            int velocitySpikeMultiplier,
            long rapidMovementWindowMinutes,
            double rapidMovementRatio) {
        this.db = db;
        this.dormancyDaysThreshold = dormancyDaysThreshold > 0 ? dormancyDaysThreshold : 180L;
        this.dormancyMinAmountPesewas = dormancyMinAmountPesewas >= 0 ? dormancyMinAmountPesewas : 1_000_000L;
        this.velocitySpikeMultiplier = velocitySpikeMultiplier > 0 ? velocitySpikeMultiplier : 4;
        this.rapidMovementWindowMinutes = rapidMovementWindowMinutes > 0 ? rapidMovementWindowMinutes : 15L;
        this.rapidMovementRatio = rapidMovementRatio > 0.0 ? rapidMovementRatio : 0.80;
    }

    public List<AmlCase> evaluateTransaction(AmlEvent event, List<AmlEvent> recentCustomerEvents) {
        return evaluateTransaction(event, recentCustomerEvents, "customer");
    }

    /**
     * Evaluates one movement for a subject ({@code customer}, {@code merchant} or {@code enterprise}).
     * A rule that already has an open case for the subject in the last 24 hours does not open another.
     */
    public List<AmlCase> evaluateTransaction(AmlEvent event, List<AmlEvent> recentCustomerEvents, String subjectType) {
        Objects.requireNonNull(event, "event cannot be null");
        currentSubjectType.set(subjectType == null ? "customer" : subjectType);
        try {
            return evaluate(event, recentCustomerEvents).stream().filter(Objects::nonNull).toList();
        } finally {
            currentSubjectType.remove();
        }
    }

    private final ThreadLocal<String> currentSubjectType = new ThreadLocal<>();

    private List<AmlCase> evaluate(AmlEvent event, List<AmlEvent> recentCustomerEvents) {
        List<AmlCase> generated = new ArrayList<>();

        // Rule 1: High-risk jurisdiction
        if (event.destinationCountry() != null && HIGH_RISK_JURISDICTIONS.contains(event.destinationCountry().toUpperCase())) {
            generated.add(createCase(
                    event.customerId(),
                    AmlRule.HIGH_RISK_JURISDICTION,
                    "CRITICAL",
                    90.0,
                    event.amountPesewas(),
                    0.95,
                    String.format("{\"jurisdiction\":\"%s\",\"amount\":%d}", event.destinationCountry(), event.amountPesewas())
            ));
        }

        // Rule 2: Dormant account reactivation
        if (event.lastActivityTimestamp() != null) {
            long daysInactive = Duration.between(event.lastActivityTimestamp(), event.timestamp()).toDays();
            if (daysInactive >= dormancyDaysThreshold() && event.amountPesewas() >= dormancyMinAmountPesewas()) {
                generated.add(createCase(
                        event.customerId(),
                        AmlRule.DORMANT_ACTIVATION,
                        "HIGH",
                        75.0,
                        event.amountPesewas(),
                        0.85,
                        String.format("{\"daysInactive\":%d,\"amount\":%d}", daysInactive, event.amountPesewas())
                ));
            }
        }

        // Rule 3: Velocity Spike
        if (event.averageDailyBaselinePesewas() > 0) {
            if (event.amountPesewas() >= event.averageDailyBaselinePesewas() * velocitySpikeMultiplier()) {
                generated.add(createCase(
                        event.customerId(),
                        AmlRule.VELOCITY_SPIKE,
                        "MEDIUM",
                        60.0,
                        event.amountPesewas(),
                        0.80,
                        String.format("{\"baseline\":%d,\"spikeAmount\":%d}", event.averageDailyBaselinePesewas(), event.amountPesewas())
                ));
            }
        }

        // Rule 4: Rapid Movement of Funds
        if ("OUTFLOW".equalsIgnoreCase(event.direction()) && recentCustomerEvents != null) {
            Instant windowAgo = event.timestamp().minus(Duration.ofMinutes(rapidMovementWindowMinutes()));
            for (AmlEvent prior : recentCustomerEvents) {
                if ("INFLOW".equalsIgnoreCase(prior.direction()) && prior.timestamp().isAfter(windowAgo)) {
                    if (event.amountPesewas() >= (long) (prior.amountPesewas() * rapidMovementRatio())) {
                        generated.add(createCase(
                                event.customerId(),
                                AmlRule.RAPID_MOVEMENT,
                                "HIGH",
                                70.0,
                                event.amountPesewas(),
                                0.85,
                                String.format("{\"inflow\":%d,\"outflow\":%d,\"deltaMinutes\":%d}",
                                        prior.amountPesewas(), event.amountPesewas(), Duration.between(prior.timestamp(), event.timestamp()).toMinutes())
                        ));
                        break;
                    }
                }
            }
        }

        return generated;
    }

    public AmlCase updateCaseStatus(UUID caseId, CaseStatus newStatus, UUID analystId) {
        AmlCase existing = db != null ? loadCase(caseId) : cases.get(caseId);
        if (existing == null) {
            throw ApiException.notFound("AML case not found: " + caseId);
        }

        Instant now = Instant.now();
        AmlCase updated = new AmlCase(
                existing.id(),
                existing.caseNumber(),
                existing.customerId(),
                existing.triggeredRule(),
                existing.priority(),
                existing.priorityScore(),
                existing.exposurePesewas(),
                existing.confidenceScore(),
                newStatus,
                existing.evidencePayload(),
                analystId != null ? analystId : existing.assignedTo(),
                existing.createdAt(),
                now
        );

        if (db == null) cases.put(caseId, updated);

        if (db != null) {
            db.sql("UPDATE compliance_case SET status = ?, assigned_to = COALESCE(?, assigned_to), updated_at = ? WHERE id = ?")
                    .params(newStatus.name(), analystId, java.sql.Timestamp.from(now), caseId)
                    .update();
        }

        return updated;
    }

    private AmlCase createCase(UUID customerId, AmlRule rule, String priority, double priorityScore, long exposure, double confidence, String evidence) {
        if (db != null) {
            // One open case per subject and rule per 24 hours; further hits are evidence for that case.
            boolean open = db.sql("""
                    SELECT EXISTS (SELECT 1 FROM compliance_case
                                   WHERE customer_id = ? AND triggered_rule = ? AND status IN ('OPEN', 'INVESTIGATING')
                                     AND created_at > now() - interval '24 hours')""")
                    .params(customerId, rule.name()).query(Boolean.class).single();
            if (open) return null;
        }
        UUID id = UUID.randomUUID();
        String caseNumber = CaseNumbers.next(db, "AML-" + rule.name().substring(0, 4));
        Instant now = Instant.now();
        AmlCase c = new AmlCase(id, caseNumber, customerId, rule, priority, priorityScore, exposure, confidence, CaseStatus.OPEN, evidence, null, now, now);
        if (db == null) cases.put(id, c); // in-memory store is only for database-less unit tests

        if (db != null) {
            // No catch: a case that was not stored must not look as if it was.
            String subjectType = currentSubjectType.get() == null ? "customer" : currentSubjectType.get();
            db.sql("""
                INSERT INTO compliance_case
                (id, case_number, case_type, customer_id, subject_type, priority, priority_score, exposure_amount_pesewas, confidence_score, triggered_rule, status, evidence_payload, created_at, updated_at)
                VALUES (?, ?, 'AML_MONITORING', ?, ?, ?, ?, ?, ?, ?, 'OPEN', ?, ?, ?)
                """)
                .params(id, caseNumber, customerId, subjectType, priority, priorityScore, exposure, confidence, rule.name(), evidence,
                        java.sql.Timestamp.from(now), java.sql.Timestamp.from(now))
                .update();
        }

        return c;
    }

    /** Open and in-progress compliance cases (AML and structuring), most urgent first. */
    public List<Map<String, Object>> listCases(String status, int limit) {
        if (db == null) return List.of();
        return db.sql("""
                SELECT id, case_number, case_type, customer_id, subject_type, priority, priority_score,
                       exposure_amount_pesewas, confidence_score, triggered_rule, status, evidence_payload,
                       assigned_to, created_at, updated_at
                FROM compliance_case
                WHERE (CAST(:status AS text) IS NULL AND status IN ('OPEN', 'INVESTIGATING', 'ESCALATED_STR'))
                   OR status = :status
                ORDER BY priority_score DESC, created_at DESC
                LIMIT :limit""")
                .param("status", status).param("limit", Math.max(1, Math.min(limit, 500)))
                .query((rs, i) -> {
                    Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("caseNumber", rs.getString("case_number"));
                    m.put("caseType", rs.getString("case_type"));
                    m.put("subjectId", rs.getObject("customer_id", UUID.class));
                    m.put("subjectType", rs.getString("subject_type"));
                    m.put("priority", rs.getString("priority"));
                    m.put("priorityScore", rs.getDouble("priority_score"));
                    m.put("exposurePesewas", rs.getLong("exposure_amount_pesewas"));
                    m.put("confidence", rs.getDouble("confidence_score"));
                    m.put("rule", rs.getString("triggered_rule"));
                    m.put("status", rs.getString("status"));
                    m.put("evidence", rs.getString("evidence_payload"));
                    m.put("assignedTo", rs.getObject("assigned_to", UUID.class));
                    m.put("createdAt", rs.getObject("created_at", java.time.OffsetDateTime.class));
                    m.put("updatedAt", rs.getObject("updated_at", java.time.OffsetDateTime.class));
                    return m;
                })
                .list();
    }

    private AmlCase loadCase(UUID caseId) {
        return db.sql("""
                SELECT id, case_number, customer_id, triggered_rule, priority, priority_score, exposure_amount_pesewas,
                       confidence_score, status, evidence_payload, assigned_to, created_at, updated_at
                FROM compliance_case WHERE id = :id""")
                .param("id", caseId)
                .query((rs, i) -> {
                    AmlRule rule;
                    try {
                        rule = AmlRule.valueOf(rs.getString("triggered_rule"));
                    } catch (IllegalArgumentException e) {
                        rule = null; // structuring and other case types share the table
                    }
                    return new AmlCase(rs.getObject("id", UUID.class), rs.getString("case_number"),
                            rs.getObject("customer_id", UUID.class), rule, rs.getString("priority"),
                            rs.getDouble("priority_score"), rs.getLong("exposure_amount_pesewas"),
                            rs.getDouble("confidence_score"), CaseStatus.valueOf(rs.getString("status")),
                            rs.getString("evidence_payload"), rs.getObject("assigned_to", UUID.class),
                            rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant());
                })
                .optional().orElse(null);
    }
}
