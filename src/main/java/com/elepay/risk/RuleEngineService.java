package com.elepay.risk;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Algorithm 024: Rules engine and risk score.
 * Versioned declarative rule evaluation producing explainable numeric risk scores
 * and auditable decision trees.
 */
@Service
public class RuleEngineService {

    public static final String ENGINE_VERSION = "2.4.0";

    private final JdbcClient db;
    private final ObjectMapper objectMapper;
    private final int geoVpnScore;
    private final int simAgingScore;
    private final int simUnavailableScore;
    private final long highValueAmountMinorUnits;
    private final int deviceCompromiseScore;

    private com.elepay.common.SettingValues liveSettings;

    /** Business thresholds are console settings (maker-checker), not environment variables. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlatformSettings(com.elepay.common.PlatformSettings platformSettings) {
        this.liveSettings = platformSettings;
    }

    private int geoVpnScore() {
        return liveSettings != null ? (int) liveSettings.getLong(RiskSettings.RULE_GEO_VPN) : geoVpnScore;
    }

    private int simAgingScore() {
        return liveSettings != null ? (int) liveSettings.getLong(RiskSettings.RULE_SIM_AGING) : simAgingScore;
    }

    private int simUnavailableScore() {
        return liveSettings != null ? (int) liveSettings.getLong(RiskSettings.RULE_SIM_UNAVAILABLE) : simUnavailableScore;
    }

    private long highValueAmountMinorUnits() {
        return liveSettings != null ? liveSettings.getLong(RiskSettings.RULE_HIGH_VALUE) : highValueAmountMinorUnits;
    }

    private int deviceCompromiseScore() {
        return liveSettings != null ? (int) liveSettings.getLong(RiskSettings.RULE_DEVICE_COMPROMISE) : deviceCompromiseScore;
    }

    public RuleEngineService(JdbcClient db) {
        this(db, new ObjectMapper(), 25, 20, 15, 200_000L, 50);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public RuleEngineService(JdbcClient db, @org.springframework.beans.factory.annotation.Autowired(required = false) ObjectMapper objectMapper) {
        this(db, objectMapper, 25, 20, 15, 200_000L, 50);
    }

    public RuleEngineService(JdbcClient db, ObjectMapper objectMapper, int geoVpnScore, int simAgingScore, int simUnavailableScore) {
        this(db, objectMapper, geoVpnScore, simAgingScore, simUnavailableScore, 200_000L, 50);
    }

    public RuleEngineService(
            JdbcClient db,
            @org.springframework.beans.factory.annotation.Autowired(required = false) ObjectMapper objectMapper,
            int geoVpnScore,
            int simAgingScore,
            int simUnavailableScore,
            long highValueAmountMinorUnits,
            int deviceCompromiseScore) {
        this.db = db;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.geoVpnScore = Math.max(0, geoVpnScore);
        this.simAgingScore = Math.max(0, simAgingScore);
        this.simUnavailableScore = Math.max(0, simUnavailableScore);
        this.highValueAmountMinorUnits = highValueAmountMinorUnits > 0 ? highValueAmountMinorUnits : 200_000L;
        this.deviceCompromiseScore = deviceCompromiseScore > 0 ? deviceCompromiseScore : 50;
    }

    public record RiskContext(
            String actorId,
            String referenceId,
            String actionType,
            long amountMinorUnits,
            String currency,
            VelocityService.VelocityCheckResult velocityResult,
            DeviceRiskService.DeviceRiskResult deviceResult,
            GeoVelocityService.GeoVelocityResult geoResult,
            SimSwapService.SimSwapEvaluation simResult,
            AccountTakeoverService.AtoAssessment atoResult,
            BehavioralBiometricsService.BiometricAssessment biometricResult,
            GradientBoostedFraudModel.PredictionResult mlResult
    ) {}

    public record RuleHit(
            String ruleId,
            String ruleName,
            String version,
            int scoreContribution,
            RiskDecision overrideDecision,
            String explanation
    ) {}

    public record DecisionTreeNode(
            String nodeName,
            String conditionEvaluated,
            boolean satisfied,
            String actionTaken
    ) {}

    public record RiskEvaluationResult(
            UUID evaluationId,
            String actorId,
            int overallRiskScore,
            RiskDecision decision,
            String engineVersion,
            List<RuleHit> triggeredRules,
            List<DecisionTreeNode> decisionTreeTrace,
            OffsetDateTime evaluatedAt
    ) {}

    @Transactional
    public RiskEvaluationResult evaluate(RiskContext context) {
        OffsetDateTime now = OffsetDateTime.now();
        UUID evalId = UUID.randomUUID();

        List<RuleHit> hits = new ArrayList<>();
        List<DecisionTreeNode> treeTrace = new ArrayList<>();
        int totalScore = 0;
        RiskDecision worstDecision = RiskDecision.ALLOW;

        // Rule 1: High Single Transaction Amount (Declarative threshold)
        boolean isHighValue = context.amountMinorUnits() >= highValueAmountMinorUnits();
        treeTrace.add(new DecisionTreeNode(
                "Check_High_Value",
                "amount >= " + highValueAmountMinorUnits() + " minor units",
                isHighValue,
                isHighValue ? "Add score +20, require STEP_UP" : "Pass"
        ));
        if (isHighValue) {
            hits.add(new RuleHit("RULE_AMT_001", "High Value Transfer Threshold", ENGINE_VERSION, 20, RiskDecision.STEP_UP,
                    String.format("Transaction amount exceeds %.2f threshold", highValueAmountMinorUnits() / 100.0)));
            totalScore += 20;
            worstDecision = elevate(worstDecision, RiskDecision.STEP_UP);
        }

        // Rule 2: Velocity Limit Breach
        boolean velocityBreached = context.velocityResult() != null && !context.velocityResult().allowed();
        treeTrace.add(new DecisionTreeNode(
                "Check_Velocity",
                "velocityResult.allowed == false",
                velocityBreached,
                velocityBreached ? "Add score +40, REJECT" : "Pass"
        ));
        if (velocityBreached) {
            hits.add(new RuleHit("RULE_VEL_002", "Rolling Window Velocity Breach", ENGINE_VERSION, 40, RiskDecision.REJECT,
                    context.velocityResult().violationReason()));
            totalScore += 40;
            worstDecision = elevate(worstDecision, RiskDecision.REJECT);
        }

        // Rule 3: Geo-velocity Impossible Travel / VPN Shift Anomaly
        boolean impossibleTravel = context.geoResult() != null && context.geoResult().impossibleTravel();
        boolean geoElevated = context.geoResult() != null
                && context.geoResult().decision() != null
                && context.geoResult().decision() != RiskDecision.ALLOW;
        boolean geoTriggered = impossibleTravel || geoElevated;
        treeTrace.add(new DecisionTreeNode(
                "Check_GeoVelocity",
                "geoResult.impossibleTravel == true or geoResult.decision != ALLOW",
                geoTriggered,
                impossibleTravel ? "Add score +35, REJECT"
                        : (geoElevated ? "Add score +" + geoVpnScore() + ", apply geo decision (" + context.geoResult().decision() + ")" : "Pass")
        ));
        if (impossibleTravel) {
            hits.add(new RuleHit("RULE_GEO_003", "Impossible Travel Speed Anomaly", ENGINE_VERSION, 35, RiskDecision.REJECT,
                    context.geoResult().explanation()));
            totalScore += 35;
            worstDecision = elevate(worstDecision, RiskDecision.REJECT);
        } else if (geoElevated) {
            RiskDecision geoDec = context.geoResult().decision();
            hits.add(new RuleHit("RULE_GEO_003", "Geo-Velocity Anomaly (VPN/Proxy Shift)", ENGINE_VERSION, geoVpnScore(), geoDec,
                    context.geoResult().explanation()));
            totalScore += geoVpnScore();
            worstDecision = elevate(worstDecision, geoDec);
        }

        // Rule 4: Device Compromise (Emulator or Rooted)
        boolean deviceCompromised = context.deviceResult() != null &&
                (context.deviceResult().riskScore() >= deviceCompromiseScore() || context.deviceResult().isMultiAccount());
        treeTrace.add(new DecisionTreeNode(
                "Check_Device_Trust",
                "deviceRisk >= " + deviceCompromiseScore() + " or isMultiAccount",
                deviceCompromised,
                deviceCompromised ? "Add score +30, STEP_UP" : "Pass"
        ));
        if (deviceCompromised) {
            hits.add(new RuleHit("RULE_DEV_004", "Untrusted Device Environment", ENGINE_VERSION, 30, RiskDecision.STEP_UP,
                    "Device signals indicate emulator, rooted OS, or multi-accounting cluster"));
            totalScore += 30;
            worstDecision = elevate(worstDecision, RiskDecision.STEP_UP);
        }

        // Rule 5: Telco SIM Swap (< 48h, aging swap, or signal unavailable)
        boolean recentSimSwap = context.simResult() != null &&
                context.simResult().status() == SimSwapService.SimSignalStatus.VERIFIED_RECENT_SWAP;
        boolean simElevated = context.simResult() != null
                && context.simResult().decision() != null
                && context.simResult().decision() != RiskDecision.ALLOW;
        boolean simTriggered = recentSimSwap || simElevated;
        treeTrace.add(new DecisionTreeNode(
                "Check_Sim_Swap",
                "simResult.status == VERIFIED_RECENT_SWAP or simResult.decision != ALLOW",
                simTriggered,
                recentSimSwap ? "Add score +35, apply SIM decision"
                        : (simElevated ? "Apply SIM decision (" + context.simResult().decision() + ")" : "Pass")
        ));
        if (recentSimSwap) {
            RiskDecision simDec = context.simResult().decision();
            hits.add(new RuleHit("RULE_SIM_005", "Recent IMSI SIM Swap Alert", ENGINE_VERSION, 35, simDec,
                    context.simResult().explanation()));
            totalScore += 35;
            worstDecision = elevate(worstDecision, simDec);
        } else if (simElevated) {
            RiskDecision simDec = context.simResult().decision();
            int simScore = context.simResult().status() == SimSwapService.SimSignalStatus.VERIFIED_AGING_SWAP
                    ? simAgingScore() : simUnavailableScore();
            String simRuleName = context.simResult().status() == SimSwapService.SimSignalStatus.SIGNAL_UNAVAILABLE
                    ? "Telco SIM Signal Unavailable"
                    : "Aging IMSI SIM Swap Alert";
            hits.add(new RuleHit("RULE_SIM_005", simRuleName, ENGINE_VERSION, simScore, simDec,
                    context.simResult().explanation()));
            totalScore += simScore;
            worstDecision = elevate(worstDecision, simDec);
        }

        // Rule 6: Account Takeover Aggregation
        boolean atoElevated = context.atoResult() != null && context.atoResult().atoScore() >= 50;
        treeTrace.add(new DecisionTreeNode(
                "Check_ATO",
                "atoScore >= 50",
                atoElevated,
                atoElevated ? "Add score +35, apply ATO decision" : "Pass"
        ));
        if (atoElevated) {
            hits.add(new RuleHit("RULE_ATO_006", "Correlated Account Takeover Signals", ENGINE_VERSION, 35,
                    context.atoResult().decision(), context.atoResult().summary()));
            totalScore += 35;
            worstDecision = elevate(worstDecision, context.atoResult().decision());
        }

        // Rule 7: Bot Cadence Biometrics
        boolean botDetected = context.biometricResult() != null && context.biometricResult().isBotCadence();
        treeTrace.add(new DecisionTreeNode(
                "Check_Biometrics",
                "biometrics.isBotCadence == true",
                botDetected,
                botDetected ? "Add score +45, REJECT" : "Pass"
        ));
        if (botDetected) {
            hits.add(new RuleHit("RULE_BIO_007", "Automated Script / Bot Interaction Cadence", ENGINE_VERSION, 45, RiskDecision.REJECT,
                    "Telemetry indicates zero-variance keystroke or linear trajectory"));
            totalScore += 45;
            worstDecision = elevate(worstDecision, RiskDecision.REJECT);
        }

        // The fraud model is recorded for comparison only. It adds no score and cannot change the decision: its weights
        // were written by hand, not learned from real payments, so it must never stop anyone's money.
        boolean mlHighFraud = context.mlResult() != null && context.mlResult().fraudProbability() >= 0.70;
        treeTrace.add(new DecisionTreeNode(
                "Observe_ML_Fraud_Model",
                "mlResult.fraudProbability >= 0.70",
                mlHighFraud,
                "Recorded only; never affects the decision"
        ));

        int finalScore = Math.min(100, Math.max(0, totalScore));

        // Aggregate decision: score gates
        if (finalScore >= 80) {
            worstDecision = elevate(worstDecision, RiskDecision.REJECT);
        } else if (finalScore >= 50) {
            worstDecision = elevate(worstDecision, RiskDecision.STEP_UP);
        } else if (finalScore >= 30) {
            worstDecision = elevate(worstDecision, RiskDecision.REVIEW);
        }

        String jsonHits;
        String jsonTrace;
        try {
            jsonHits = objectMapper.writeValueAsString(hits);
            jsonTrace = objectMapper.writeValueAsString(treeTrace);
        } catch (JacksonException e) {
            jsonHits = "[]";
            jsonTrace = "[]";
        }

        // Persist evaluation
        db.sql("""
            INSERT INTO risk_evaluations (
                id, actor_id, reference_id, action_type, amount_minor_units,
                risk_score, decision, rule_version, triggered_rules_json, explanation_json, created_at
            ) VALUES (
                :id, :actorId, :refId, :actionType, :amount,
                :score, :decision, :version, :hits, :trace, :now
            )
        """)
                .param("id", evalId)
                .param("actorId", context.actorId())
                .param("refId", context.referenceId())
                .param("actionType", context.actionType())
                .param("amount", context.amountMinorUnits())
                .param("score", finalScore)
                .param("decision", worstDecision.name())
                .param("version", ENGINE_VERSION)
                .param("hits", jsonHits)
                .param("trace", jsonTrace)
                .param("now", now)
                .update();

        return new RiskEvaluationResult(
                evalId,
                context.actorId(),
                finalScore,
                worstDecision,
                ENGINE_VERSION,
                hits,
                treeTrace,
                now
        );
    }

    /** Saves the record of a payment that was stopped, again if the payment's own rollback removed it. */
    void saveStopped(RiskEvaluationResult r, RiskEngineService.AssessmentRequest q, String reason) {
        db.sql("""
                INSERT INTO risk_evaluations (id, actor_id, reference_id, action_type, amount_minor_units, risk_score, decision,
                    rule_version, triggered_rules_json, explanation_json, created_at, stopped, reason)
                VALUES (:id, :actor, :ref, :action, :amount, :score, :decision, :version, :hits, :trace, :at, true, :reason)
                ON CONFLICT (id) DO UPDATE SET stopped = true, reason = EXCLUDED.reason""")
                .param("id", r.evaluationId()).param("actor", r.actorId()).param("ref", q.referenceId())
                .param("action", q.actionType()).param("amount", q.amountMinorUnits()).param("score", r.overallRiskScore())
                .param("decision", r.decision().name()).param("version", r.engineVersion())
                .param("hits", objectMapper.writeValueAsString(r.triggeredRules()))
                .param("trace", objectMapper.writeValueAsString(r.decisionTreeTrace()))
                .param("at", r.evaluatedAt()).param("reason", reason).update();
    }

    void noteExtraCheck(UUID evaluation, String how) {
        db.sql("UPDATE risk_evaluations SET extra_check = :how WHERE id = :id").param("how", how).param("id", evaluation).update();
    }

    record RecordedDecision(UUID id, String action, long amount, boolean stopped, String reason, String extraCheck,
                            String reference, OffsetDateTime at) {}

    List<RecordedDecision> recentConcerns(List<String> actors) {
        return db.sql("""
                SELECT id, action_type, amount_minor_units, stopped, reason, extra_check, reference_id, created_at
                FROM risk_evaluations WHERE actor_id IN (:actors) AND (stopped OR extra_check IS NOT NULL)
                ORDER BY created_at DESC LIMIT 20""").param("actors", actors)
                .query((rs, n) -> new RecordedDecision(rs.getObject(1, UUID.class), rs.getString(2), rs.getLong(3),
                        rs.getBoolean(4), rs.getString(5), rs.getString(6), rs.getString(7),
                        rs.getObject(8, OffsetDateTime.class))).list();
    }

    private RiskDecision elevate(RiskDecision current, RiskDecision incoming) {
        if (current == RiskDecision.REJECT || incoming == RiskDecision.REJECT) return RiskDecision.REJECT;
        if (current == RiskDecision.STEP_UP || incoming == RiskDecision.STEP_UP) return RiskDecision.STEP_UP;
        if (current == RiskDecision.REVIEW || incoming == RiskDecision.REVIEW) return RiskDecision.REVIEW;
        return RiskDecision.ALLOW;
    }
}
