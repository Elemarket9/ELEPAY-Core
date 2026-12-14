package com.elepay.risk;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Algorithm 030: Merchant risk scoring.
 * Continuously evaluates merchant processing volume, refund ratio, dispute / chargeback velocity,
 * and sudden volume surges to calculate a calibrated merchant risk score and tier.
 */
@Service
public class MerchantRiskService {

    private final JdbcClient db;
    private final double criticalRefundRatio;
    private final double elevatedRefundRatio;
    private final double criticalDisputeRatio;
    private final double elevatedDisputeRatio;
    private final int suspendedScoreThreshold;
    private final int probationScoreThreshold;
    private final int highScoreThreshold;
    private final int mediumScoreThreshold;

    // Volume-surge thresholds are set by operations in the console (Settings → Risk).
    private com.elepay.common.PlatformSettings settings;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlatformSettings(com.elepay.common.PlatformSettings settings) {
        this.settings = settings;
    }

    private String setting(com.elepay.common.SettingDefinition d) {
        return com.elepay.common.PlatformSettings.valueOf(settings, d);
    }

    public MerchantRiskService(JdbcClient db) {
        this(db, 0.15, 0.08, 0.02, 0.01, 90, 76, 51, 26);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public MerchantRiskService(
            JdbcClient db,
            @org.springframework.beans.factory.annotation.Value("${elepay.risk.merchant.critical-refund-ratio:0.15}") double criticalRefundRatio,
            @org.springframework.beans.factory.annotation.Value("${elepay.risk.merchant.elevated-refund-ratio:0.08}") double elevatedRefundRatio,
            @org.springframework.beans.factory.annotation.Value("${elepay.risk.merchant.critical-dispute-ratio:0.02}") double criticalDisputeRatio,
            @org.springframework.beans.factory.annotation.Value("${elepay.risk.merchant.elevated-dispute-ratio:0.01}") double elevatedDisputeRatio,
            @org.springframework.beans.factory.annotation.Value("${elepay.risk.merchant.suspended-score:90}") int suspendedScoreThreshold,
            @org.springframework.beans.factory.annotation.Value("${elepay.risk.merchant.probation-score:76}") int probationScoreThreshold,
            @org.springframework.beans.factory.annotation.Value("${elepay.risk.merchant.high-score:51}") int highScoreThreshold,
            @org.springframework.beans.factory.annotation.Value("${elepay.risk.merchant.medium-score:26}") int mediumScoreThreshold) {
        this.db = db;
        this.criticalRefundRatio = criticalRefundRatio;
        this.elevatedRefundRatio = elevatedRefundRatio;
        this.criticalDisputeRatio = criticalDisputeRatio;
        this.elevatedDisputeRatio = elevatedDisputeRatio;
        this.suspendedScoreThreshold = suspendedScoreThreshold;
        this.probationScoreThreshold = probationScoreThreshold;
        this.highScoreThreshold = highScoreThreshold;
        this.mediumScoreThreshold = mediumScoreThreshold;
    }

    public enum MerchantRiskTier {
        LOW,
        MEDIUM,
        HIGH,
        PROBATION,
        SUSPENDED
    }

    public record MerchantMetrics(
            String merchantId,
            long salesVolumeMinorUnits,
            long refundVolumeMinorUnits,
            int transactionCount,
            int disputeCount,
            long volumeLast24hMinorUnits
    ) {}

    public record MerchantRiskEvaluation(
            String merchantId,
            int riskScore,
            MerchantRiskTier riskTier,
            double refundRatio,
            double disputeRatio,
            double volumeSurgeFactor,
            String reviewStatus,
            List<String> riskFactors,
            OffsetDateTime assessedAt
    ) {}

    @Transactional
    public MerchantRiskEvaluation evaluateMerchantRisk(MerchantMetrics metrics) {
        OffsetDateTime now = OffsetDateTime.now();
        List<String> factors = new ArrayList<>();

        double refundRatio = metrics.salesVolumeMinorUnits() > 0
                ? (double) metrics.refundVolumeMinorUnits() / (double) metrics.salesVolumeMinorUnits()
                : 0.0;

        double disputeRatio = metrics.transactionCount() > 0
                ? (double) metrics.disputeCount() / (double) metrics.transactionCount()
                : 0.0;

        double expectedDailyVolume = (double) metrics.salesVolumeMinorUnits() / 30.0;
        double surgeFactor = expectedDailyVolume > 0
                ? (double) metrics.volumeLast24hMinorUnits() / expectedDailyVolume
                : 1.0;

        int score = 10; // Baseline healthy score

        // Refund ratio evaluation
        if (refundRatio >= criticalRefundRatio) {
            score += 40;
            factors.add(String.format("CRITICAL_REFUND_RATE (%.1f%% >= %.1f%%)", refundRatio * 100, criticalRefundRatio * 100));
        } else if (refundRatio >= elevatedRefundRatio) {
            score += 20;
            factors.add(String.format("ELEVATED_REFUND_RATE (%.1f%% >= %.1f%%)", refundRatio * 100, elevatedRefundRatio * 100));
        } else if (refundRatio >= 0.04) {
            score += 10;
            factors.add(String.format("MODERATE_REFUND_RATE (%.1f%%)", refundRatio * 100));
        }

        // Dispute ratio evaluation
        if (disputeRatio >= criticalDisputeRatio) {
            score += 45;
            factors.add(String.format("CRITICAL_DISPUTE_RATE (%.2f%% >= %.2f%%)", disputeRatio * 100, criticalDisputeRatio * 100));
        } else if (disputeRatio >= elevatedDisputeRatio) {
            score += 25;
            factors.add(String.format("ELEVATED_DISPUTE_RATE (%.2f%% >= %.2f%%)", disputeRatio * 100, elevatedDisputeRatio * 100));
        } else if (disputeRatio >= 0.005) {
            score += 10;
            factors.add(String.format("MODERATE_DISPUTE_RATE (%.2f%%)", disputeRatio * 100));
        }

        // Volume surge evaluation
        double surgeCriticalFactor = Double.parseDouble(setting(RiskSettings.SURGE_CRITICAL_FACTOR));
        long surgeCriticalMinVolume = Long.parseLong(setting(RiskSettings.SURGE_CRITICAL_MIN_VOLUME));
        double surgeModerateFactor = Double.parseDouble(setting(RiskSettings.SURGE_MODERATE_FACTOR));
        long surgeModerateMinVolume = Long.parseLong(setting(RiskSettings.SURGE_MODERATE_MIN_VOLUME));
        if (surgeFactor >= surgeCriticalFactor && metrics.volumeLast24hMinorUnits() > surgeCriticalMinVolume) {
            score += 25;
            factors.add(String.format("UNUSUAL_VOLUME_SURGE (%.1fx 30d daily average)", surgeFactor));
        } else if (surgeFactor >= surgeModerateFactor && metrics.volumeLast24hMinorUnits() > surgeModerateMinVolume) {
            score += 10;
            factors.add(String.format("MODERATE_VOLUME_SURGE (%.1fx 30d daily average)", surgeFactor));
        }

        int finalScore = Math.min(100, Math.max(0, score));

        MerchantRiskTier tier;
        String reviewStatus;

        if (finalScore >= suspendedScoreThreshold) {
            tier = MerchantRiskTier.SUSPENDED;
            reviewStatus = "SUSPENDED_PENDING_INVESTIGATION";
        } else if (finalScore >= probationScoreThreshold) {
            tier = MerchantRiskTier.PROBATION;
            reviewStatus = "PROBATION_REVIEW_REQUIRED";
        } else if (finalScore >= highScoreThreshold) {
            tier = MerchantRiskTier.HIGH;
            reviewStatus = "ELEVATED_MONITORING";
        } else if (finalScore >= mediumScoreThreshold) {
            tier = MerchantRiskTier.MEDIUM;
            reviewStatus = "NORMAL";
        } else {
            tier = MerchantRiskTier.LOW;
            reviewStatus = "NORMAL";
        }

        // Persist score
        db.sql("""
            INSERT INTO risk_merchant_scores (
                id, merchant_id, rolling_window_days, sales_volume_minor_units,
                refund_volume_minor_units, refund_ratio, dispute_count, dispute_ratio,
                volume_surge_factor, merchant_risk_score, risk_tier, review_status, assessed_at
            ) VALUES (
                :id, :merchantId, 30, :sales,
                :refunds, :refundRatio, :disputeCount, :disputeRatio,
                :surgeFactor, :score, :tier, :status, :now
            )
        """)
                .param("id", UUID.randomUUID())
                .param("merchantId", metrics.merchantId())
                .param("sales", metrics.salesVolumeMinorUnits())
                .param("refunds", metrics.refundVolumeMinorUnits())
                .param("refundRatio", refundRatio)
                .param("disputeCount", metrics.disputeCount())
                .param("disputeRatio", disputeRatio)
                .param("surgeFactor", surgeFactor)
                .param("score", finalScore)
                .param("tier", tier.name())
                .param("status", reviewStatus)
                .param("now", now)
                .update();

        return new MerchantRiskEvaluation(
                metrics.merchantId(),
                finalScore,
                tier,
                refundRatio,
                disputeRatio,
                surgeFactor,
                reviewStatus,
                factors,
                now
        );
    }
}
