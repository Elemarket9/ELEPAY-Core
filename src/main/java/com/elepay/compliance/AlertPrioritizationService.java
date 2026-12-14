package com.elepay.compliance;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Multi-factor alert prioritization engine (Algorithm 046).
 * Computes explainable priority scores for compliance cases across
 * rule severity, financial exposure, match confidence, and anti-starvation age weighting.
 */
public class AlertPrioritizationService {

    public enum PriorityTier {
        CRITICAL,
        HIGH,
        MEDIUM,
        LOW
    }

    public record PrioritizationBreakdown(
            double severityPoints,
            double exposurePoints,
            double confidencePoints,
            double agePoints,
            double totalScore,
            PriorityTier calculatedTier
    ) {}

    public record PrioritizedCase(
            UUID caseId,
            String caseNumber,
            String caseType,
            UUID customerId,
            long exposurePesewas,
            double confidenceScore,
            String triggeredRule,
            Instant createdAt,
            PrioritizationBreakdown breakdown
    ) {}

    private final JdbcClient db;
    private final Map<UUID, PrioritizedCase> caseQueue = new ConcurrentHashMap<>();
    private final long criticalExposurePesewas;
    private final long highExposurePesewas;
    private final long mediumExposurePesewas;
    private final double criticalScoreThreshold;
    private final double highScoreThreshold;
    private final double mediumScoreThreshold;

    public AlertPrioritizationService(JdbcClient db) {
        this(db, 10_000_000L, 2_000_000L, 500_000L, 75.0, 55.0, 35.0);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AlertPrioritizationService(
            JdbcClient db,
            @org.springframework.beans.factory.annotation.Value("${elepay.compliance.alerts.critical-exposure-pesewas:10000000}") long criticalExposurePesewas,
            @org.springframework.beans.factory.annotation.Value("${elepay.compliance.alerts.high-exposure-pesewas:2000000}") long highExposurePesewas,
            @org.springframework.beans.factory.annotation.Value("${elepay.compliance.alerts.medium-exposure-pesewas:500000}") long mediumExposurePesewas,
            @org.springframework.beans.factory.annotation.Value("${elepay.compliance.alerts.critical-score:75.0}") double criticalScoreThreshold,
            @org.springframework.beans.factory.annotation.Value("${elepay.compliance.alerts.high-score:55.0}") double highScoreThreshold,
            @org.springframework.beans.factory.annotation.Value("${elepay.compliance.alerts.medium-score:35.0}") double mediumScoreThreshold) {
        this.db = db;
        this.criticalExposurePesewas = criticalExposurePesewas;
        this.highExposurePesewas = highExposurePesewas;
        this.mediumExposurePesewas = mediumExposurePesewas;
        this.criticalScoreThreshold = criticalScoreThreshold;
        this.highScoreThreshold = highScoreThreshold;
        this.mediumScoreThreshold = mediumScoreThreshold;
    }

    public PrioritizationBreakdown calculateScore(
            String basePriority,
            long exposurePesewas,
            double confidence,
            Instant createdAt
    ) {
        // 1. Severity Points (max 40)
        double severityPoints = switch (basePriority != null ? basePriority.toUpperCase() : "MEDIUM") {
            case "CRITICAL" -> 40.0;
            case "HIGH" -> 30.0;
            case "MEDIUM" -> 20.0;
            default -> 10.0;
        };

        // 2. Exposure Points (max 30)
        double exposurePoints;
        if (exposurePesewas >= criticalExposurePesewas) {
            exposurePoints = 30.0;
        } else if (exposurePesewas >= highExposurePesewas) {
            exposurePoints = 20.0;
        } else if (exposurePesewas >= mediumExposurePesewas) {
            exposurePoints = 15.0;
        } else {
            exposurePoints = 10.0;
        }

        // 3. Confidence Points (max 20)
        double confidencePoints = Math.max(0.0, Math.min(1.0, confidence)) * 20.0;

        // 4. Age Points (max 15) - anti-starvation: +1 point per elapsed hour, capped at 15
        long hoursElapsed = Duration.between(createdAt != null ? createdAt : Instant.now(), Instant.now()).toHours();
        double agePoints = Math.min(15.0, Math.max(0.0, hoursElapsed * 1.0));

        double totalScore = severityPoints + exposurePoints + confidencePoints + agePoints;

        PriorityTier tier;
        if (totalScore >= criticalScoreThreshold) {
            tier = PriorityTier.CRITICAL;
        } else if (totalScore >= highScoreThreshold) {
            tier = PriorityTier.HIGH;
        } else if (totalScore >= mediumScoreThreshold) {
            tier = PriorityTier.MEDIUM;
        } else {
            tier = PriorityTier.LOW;
        }

        return new PrioritizationBreakdown(severityPoints, exposurePoints, confidencePoints, agePoints, totalScore, tier);
    }

    public PrioritizedCase enqueueCase(
            UUID caseId,
            String caseNumber,
            String caseType,
            UUID customerId,
            String basePriority,
            long exposurePesewas,
            double confidenceScore,
            String triggeredRule,
            Instant createdAt
    ) {
        PrioritizationBreakdown breakdown = calculateScore(basePriority, exposurePesewas, confidenceScore, createdAt);
        PrioritizedCase pCase = new PrioritizedCase(
                caseId,
                caseNumber,
                caseType,
                customerId,
                exposurePesewas,
                confidenceScore,
                triggeredRule,
                createdAt,
                breakdown
        );

        caseQueue.put(caseId, pCase);

        if (db != null) {
            db.sql("UPDATE compliance_case SET priority = ?, priority_score = ?, updated_at = now() WHERE id = ?")
                    .params(breakdown.calculatedTier().name(), breakdown.totalScore(), caseId)
                    .update();
        }

        return pCase;
    }

    public List<PrioritizedCase> getPrioritizedQueue() {
        return caseQueue.values().stream()
                .sorted(Comparator.comparingDouble((PrioritizedCase c) -> c.breakdown().totalScore()).reversed())
                .toList();
    }
}
