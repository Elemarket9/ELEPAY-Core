package com.elepay.reliability;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Algorithm 092: Scaling signals and capacity metrics.
 * Evaluates connection pool saturation, outbox lag, queue depth, and p99 latency
 * to emit actionable autoscaling signals (SCALE_UP, SCALE_DOWN, STABLE).
 */
@Service
public class ScalingSignalService {

    private final JdbcClient db;
    private final double scaleUpPoolPct;
    private final int scaleUpQueueDepth;
    private final long scaleUpOutboxLagMs;
    private final long scaleUpP99LatencyMs;
    private final double scaleDownPoolPct;
    private final int scaleDownQueueDepth;
    private final long scaleDownOutboxLagMs;
    private final long scaleDownP99LatencyMs;

    public ScalingSignalService(JdbcClient db) {
        this(db, 80.0, 50, 5_000L, 1_000L, 20.0, 5, 200L, 100L);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ScalingSignalService(
            JdbcClient db,
            @org.springframework.beans.factory.annotation.Value("${elepay.reliability.scaling.scale-up-pool-pct:80.0}") double scaleUpPoolPct,
            @org.springframework.beans.factory.annotation.Value("${elepay.reliability.scaling.scale-up-queue-depth:50}") int scaleUpQueueDepth,
            @org.springframework.beans.factory.annotation.Value("${elepay.reliability.scaling.scale-up-outbox-lag-ms:5000}") long scaleUpOutboxLagMs,
            @org.springframework.beans.factory.annotation.Value("${elepay.reliability.scaling.scale-up-p99-latency-ms:1000}") long scaleUpP99LatencyMs,
            @org.springframework.beans.factory.annotation.Value("${elepay.reliability.scaling.scale-down-pool-pct:20.0}") double scaleDownPoolPct,
            @org.springframework.beans.factory.annotation.Value("${elepay.reliability.scaling.scale-down-queue-depth:5}") int scaleDownQueueDepth,
            @org.springframework.beans.factory.annotation.Value("${elepay.reliability.scaling.scale-down-outbox-lag-ms:200}") long scaleDownOutboxLagMs,
            @org.springframework.beans.factory.annotation.Value("${elepay.reliability.scaling.scale-down-p99-latency-ms:100}") long scaleDownP99LatencyMs) {
        this.db = db;
        this.scaleUpPoolPct = scaleUpPoolPct;
        this.scaleUpQueueDepth = scaleUpQueueDepth;
        this.scaleUpOutboxLagMs = scaleUpOutboxLagMs;
        this.scaleUpP99LatencyMs = scaleUpP99LatencyMs;
        this.scaleDownPoolPct = scaleDownPoolPct;
        this.scaleDownQueueDepth = scaleDownQueueDepth;
        this.scaleDownOutboxLagMs = scaleDownOutboxLagMs;
        this.scaleDownP99LatencyMs = scaleDownP99LatencyMs;
    }

    public enum ScaleAction {
        SCALE_UP,
        SCALE_DOWN,
        STABLE
    }

    public record ScalingSignal(
            UUID id,
            String component,
            double poolUtilizationPct,
            int queueDepth,
            long outboxLagMs,
            long p99LatencyMs,
            ScaleAction recommendation,
            String reason
    ) {}

    @Transactional
    public ScalingSignal evaluateScaling(String component, double poolUtilizationPct,
                                         int queueDepth, long outboxLagMs, long p99LatencyMs) {
        ScaleAction action;
        String reason;

        if (poolUtilizationPct > scaleUpPoolPct || queueDepth > scaleUpQueueDepth
                || outboxLagMs > scaleUpOutboxLagMs || p99LatencyMs > scaleUpP99LatencyMs) {
            action = ScaleAction.SCALE_UP;
            reason = String.format("High bottleneck detected: pool=%.1f%%, queue=%d, outboxLag=%dms, p99=%dms",
                    poolUtilizationPct, queueDepth, outboxLagMs, p99LatencyMs);
        } else if (poolUtilizationPct < scaleDownPoolPct && queueDepth < scaleDownQueueDepth
                && outboxLagMs < scaleDownOutboxLagMs && p99LatencyMs < scaleDownP99LatencyMs) {
            action = ScaleAction.SCALE_DOWN;
            reason = "Capacity underutilized across all metrics; scale down safe";
        } else {
            action = ScaleAction.STABLE;
            reason = "Capacity metrics within nominal operating boundaries";
        }

        UUID id = UUID.randomUUID();
        db.sql("""
            INSERT INTO scaling_signal_snapshot
            (id, component, pool_utilization_pct, queue_depth, outbox_lag_ms, p99_latency_ms, scale_recommendation)
            VALUES (?, ?, ?, ?, ?, ?, ?)
        """).params(id, component,
                BigDecimal.valueOf(poolUtilizationPct).setScale(2, RoundingMode.HALF_UP),
                queueDepth, outboxLagMs, p99LatencyMs, action.name())
        .update();

        return new ScalingSignal(id, component, poolUtilizationPct, queueDepth, outboxLagMs, p99LatencyMs, action, reason);
    }
}
