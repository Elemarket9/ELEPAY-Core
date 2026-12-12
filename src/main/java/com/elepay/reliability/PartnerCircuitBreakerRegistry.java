package com.elepay.reliability;

import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Registry managing partner-specific circuit breakers.
 */
@Service
public class PartnerCircuitBreakerRegistry {

    private final JdbcClient db;
    private final ConcurrentHashMap<String, PartnerCircuitBreaker> registry = new ConcurrentHashMap<>();
    private final int defaultWindowSize;
    private final double defaultFailureRateThresholdPct;
    private final long defaultOpenWaitMs;
    private final int defaultHalfOpenProbes;

    public PartnerCircuitBreakerRegistry(JdbcClient db) {
        this(db, 10, 50.0, 3_000L, 3);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public PartnerCircuitBreakerRegistry(
            JdbcClient db,
            @org.springframework.beans.factory.annotation.Value("${elepay.reliability.circuit-breaker.sliding-window-size:10}") int defaultWindowSize,
            @org.springframework.beans.factory.annotation.Value("${elepay.reliability.circuit-breaker.failure-rate-threshold-pct:50.0}") double defaultFailureRateThresholdPct,
            @org.springframework.beans.factory.annotation.Value("${elepay.reliability.circuit-breaker.open-wait-ms:3000}") long defaultOpenWaitMs,
            @org.springframework.beans.factory.annotation.Value("${elepay.reliability.circuit-breaker.half-open-probes:3}") int defaultHalfOpenProbes) {
        this.db = db;
        this.defaultWindowSize = defaultWindowSize > 0 ? defaultWindowSize : 10;
        this.defaultFailureRateThresholdPct = defaultFailureRateThresholdPct > 0.0 ? defaultFailureRateThresholdPct : 50.0;
        this.defaultOpenWaitMs = defaultOpenWaitMs > 0 ? defaultOpenWaitMs : 3_000L;
        this.defaultHalfOpenProbes = defaultHalfOpenProbes > 0 ? defaultHalfOpenProbes : 3;
    }

    public PartnerCircuitBreaker getOrCreate(String partnerId) {
        return registry.computeIfAbsent(partnerId, id -> new PartnerCircuitBreaker(
                id, defaultWindowSize, defaultFailureRateThresholdPct, defaultOpenWaitMs, defaultHalfOpenProbes, db));
    }

    public PartnerCircuitBreaker getOrCreate(String partnerId, int windowSize, double thresholdPct, long waitDurationMs, int probes) {
        return registry.computeIfAbsent(partnerId, id -> new PartnerCircuitBreaker(id, windowSize, thresholdPct, waitDurationMs, probes, db));
    }
}
