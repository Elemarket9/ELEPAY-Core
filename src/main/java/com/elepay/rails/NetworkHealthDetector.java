package com.elepay.rails;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Algorithm 016: Network health detection.
 * Maintains sliding-window partner health signals (error rates, timeouts, latencies)
 * and operates a circuit breaker state machine (CLOSED, OPEN, HALF_OPEN) for each rail.
 */
@Service
public class NetworkHealthDetector {
    private static final Logger log = LoggerFactory.getLogger(NetworkHealthDetector.class);

    public enum CircuitState { CLOSED, OPEN, HALF_OPEN }

    private static final int DEFAULT_WINDOW_SIZE = 50;
    private static final int DEFAULT_MIN_SAMPLES_FOR_CIRCUIT = 5;
    private static final double DEFAULT_ERROR_RATE_THRESHOLD = 0.40;
    private static final int DEFAULT_CONSECUTIVE_TIMEOUTS_THRESHOLD = 3;
    private static final Duration DEFAULT_OPEN_COOLDOWN = Duration.ofSeconds(30);

    public record RequestMetric(
            Instant timestamp,
            boolean success,
            boolean timeout,
            long latencyMs
    ) {}

    public record RailHealth(
            String rail,
            CircuitState circuitState,
            int totalRequests,
            int successfulRequests,
            int failedRequests,
            int timeoutRequests,
            double errorRate,
            double averageLatencyMs,
            double p95LatencyMs,
            Instant lastStateChange
    ) {}

    private static class RailState {
        final Deque<RequestMetric> metrics = new ConcurrentLinkedDeque<>();
        volatile CircuitState state = CircuitState.CLOSED;
        volatile Instant lastStateChange = Instant.now();
        final AtomicInteger consecutiveTimeouts = new AtomicInteger(0);
        final AtomicBoolean probing = new AtomicBoolean(false);
    }

    private final JdbcClient db;
    private final Map<String, RailState> railStates = new ConcurrentHashMap<>();
    private int windowSize = DEFAULT_WINDOW_SIZE;
    private int minSamplesForCircuit = DEFAULT_MIN_SAMPLES_FOR_CIRCUIT;
    private double errorRateThreshold = DEFAULT_ERROR_RATE_THRESHOLD;
    private int consecutiveTimeoutsThreshold = DEFAULT_CONSECUTIVE_TIMEOUTS_THRESHOLD;
    private Duration openCooldown = DEFAULT_OPEN_COOLDOWN;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCircuitPolicy(
            @org.springframework.beans.factory.annotation.Value("${elepay.rails.health.window-size:50}") int windowSize,
            @org.springframework.beans.factory.annotation.Value("${elepay.rails.health.min-samples:5}") int minSamplesForCircuit,
            @org.springframework.beans.factory.annotation.Value("${elepay.rails.health.error-rate-threshold:0.40}") double errorRateThreshold,
            @org.springframework.beans.factory.annotation.Value("${elepay.rails.health.consecutive-timeouts-threshold:3}") int consecutiveTimeoutsThreshold,
            @org.springframework.beans.factory.annotation.Value("${elepay.rails.health.open-cooldown-seconds:30}") long openCooldownSeconds
    ) {
        if (windowSize > 0) this.windowSize = windowSize;
        if (minSamplesForCircuit > 0) this.minSamplesForCircuit = minSamplesForCircuit;
        if (errorRateThreshold > 0.0 && errorRateThreshold <= 1.0) this.errorRateThreshold = errorRateThreshold;
        if (consecutiveTimeoutsThreshold > 0) this.consecutiveTimeoutsThreshold = consecutiveTimeoutsThreshold;
        if (openCooldownSeconds > 0) this.openCooldown = Duration.ofSeconds(openCooldownSeconds);
    }

    public NetworkHealthDetector(JdbcClient db) {
        this.db = db;
    }

    private RailState getOrCreate(String rail) {
        return railStates.computeIfAbsent(rail, r -> new RailState());
    }

    /**
     * Records an execution sample from an external rail call.
     */
    public void record(String rail, boolean success, boolean timeout, long latencyMs) {
        RailState rs = getOrCreate(rail);
        RequestMetric m = new RequestMetric(Instant.now(), success, timeout, Math.max(0, latencyMs));
        rs.metrics.addLast(m);
        while (rs.metrics.size() > windowSize) {
            rs.metrics.pollFirst();
        }

        if (timeout) {
            rs.consecutiveTimeouts.incrementAndGet();
        } else if (success) {
            rs.consecutiveTimeouts.set(0);
        }

        evaluateCircuit(rail, rs, success);
    }

    private synchronized void evaluateCircuit(String rail, RailState rs, boolean lastSuccess) {
        Instant now = Instant.now();

        if (rs.state == CircuitState.HALF_OPEN) {
            if (lastSuccess) {
                rs.state = CircuitState.CLOSED;
                rs.lastStateChange = now;
                rs.consecutiveTimeouts.set(0);
                rs.probing.set(false);
                log.info("Rail {} probe succeeded -> Circuit transitioned from HALF_OPEN to CLOSED", rail);
            } else {
                rs.state = CircuitState.OPEN;
                rs.lastStateChange = now;
                rs.probing.set(false);
                log.warn("Rail {} probe failed -> Circuit transitioned back to OPEN", rail);
            }
            return;
        }

        if (rs.state == CircuitState.OPEN) {
            if (now.isAfter(rs.lastStateChange.plus(openCooldown))) {
                rs.state = CircuitState.HALF_OPEN;
                rs.lastStateChange = now;
                rs.probing.set(false);
                log.info("Rail {} cooldown elapsed -> Circuit transitioned from OPEN to HALF_OPEN (probing)", rail);
            }
            return;
        }

        // Circuit is CLOSED: check if trip threshold exceeded
        int timeouts = rs.consecutiveTimeouts.get();
        if (timeouts >= consecutiveTimeoutsThreshold) {
            rs.state = CircuitState.OPEN;
            rs.lastStateChange = now;
            log.warn("Rail {} tripped circuit to OPEN due to {} consecutive timeouts", rail, timeouts);
            return;
        }

        List<RequestMetric> samples = new ArrayList<>(rs.metrics);
        if (samples.size() >= minSamplesForCircuit) {
            long failures = samples.stream().filter(s -> !s.success()).count();
            double errorRate = (double) failures / samples.size();
            if (errorRate >= errorRateThreshold) {
                rs.state = CircuitState.OPEN;
                rs.lastStateChange = now;
                log.warn("Rail {} tripped circuit to OPEN: error rate {}% exceeds threshold {}% (samples={})",
                        rail, (int)(errorRate * 100), (int)(errorRateThreshold * 100), samples.size());
            }
        }
    }

    /**
     * Checks if a rail is available to accept traffic (CLOSED or eligible HALF_OPEN probe).
     */
    public boolean isRailAvailable(String rail) {
        RailState rs = getOrCreate(rail);
        if (rs.state == CircuitState.CLOSED) return true;
        if (rs.state == CircuitState.OPEN) {
            // Check if cooldown elapsed for probe
            if (Instant.now().isAfter(rs.lastStateChange.plus(openCooldown))) {
                synchronized (this) {
                    if (rs.state == CircuitState.OPEN && Instant.now().isAfter(rs.lastStateChange.plus(openCooldown))) {
                        rs.state = CircuitState.HALF_OPEN;
                        rs.lastStateChange = Instant.now();
                        rs.probing.set(true);
                        log.info("Rail {} transitioned to HALF_OPEN for recovery probe", rail);
                        return true;
                    }
                }
            }
            return false;
        }
        // In HALF_OPEN, allow only a single concurrent probe
        return rs.probing.compareAndSet(false, true);
    }

    /**
     * Read-only availability check for route previews; never mutates circuit/probe state or creates entries.
     */
    public boolean isRailHealthyForRouting(String rail) {
        if (rail == null || rail.isBlank()) return false;
        RailState rs = railStates.get(rail);
        if (rs == null || rs.state == CircuitState.CLOSED) return true;
        if (rs.state == CircuitState.OPEN) {
            return Instant.now().isAfter(rs.lastStateChange.plus(openCooldown));
        }
        return !rs.probing.get();
    }

    java.util.Set<String> recordedRails() {
        return java.util.Set.copyOf(railStates.keySet());
    }

    /** Returns true if metrics/state have been recorded for this rail. */
    public boolean hasRecordedRail(String rail) {
        return rail != null && railStates.containsKey(rail);
    }

    /**
     * Retrieves current health statistics for the given rail without mutating internal state.
     */
    public RailHealth getHealth(String rail) {
        RailState rs = railStates.get(rail);
        if (rs == null) {
            return new RailHealth(rail, CircuitState.CLOSED, 0, 0, 0, 0, 0.0, 0.0, 0.0, Instant.now());
        }
        List<RequestMetric> samples = new ArrayList<>(rs.metrics);
        int total = samples.size();
        int successful = (int) samples.stream().filter(RequestMetric::success).count();
        int failed = (int) samples.stream().filter(s -> !s.success()).count();
        int timeout = (int) samples.stream().filter(RequestMetric::timeout).count();
        double errorRate = total == 0 ? 0.0 : (double) failed / total;

        double avgLatency = samples.stream().mapToLong(RequestMetric::latencyMs).average().orElse(0.0);
        List<Long> latencies = samples.stream().map(RequestMetric::latencyMs).sorted().toList();
        double p95 = 0.0;
        if (!latencies.isEmpty()) {
            int idx = (int) Math.ceil(0.95 * latencies.size()) - 1;
            p95 = latencies.get(Math.max(0, Math.min(idx, latencies.size() - 1)));
        }

        return new RailHealth(
                rail, rs.state, total, successful, failed, timeout,
                errorRate, avgLatency, p95, rs.lastStateChange
        );
    }

    /**
     * Manually trips a rail's circuit to OPEN (for ops/testing).
     */
    public void tripCircuit(String rail) {
        RailState rs = getOrCreate(rail);
        rs.state = CircuitState.OPEN;
        rs.lastStateChange = Instant.now();
        rs.probing.set(false);
        log.warn("Circuit for rail {} manually tripped to OPEN", rail);
    }

    /**
     * Resets a rail's circuit to CLOSED.
     */
    public void resetCircuit(String rail) {
        RailState rs = getOrCreate(rail);
        rs.state = CircuitState.CLOSED;
        rs.lastStateChange = Instant.now();
        rs.consecutiveTimeouts.set(0);
        rs.probing.set(false);
        rs.metrics.clear();
        log.info("Circuit for rail {} reset to CLOSED", rail);
    }

    /**
     * Periodically persists sliding window snapshots to the database.
     */
    @Scheduled(fixedDelayString = "${elepay.rails.health.snapshot-ms:60000}")
    public void persistHealthWindows() {
        Instant now = Instant.now();
        Instant windowStart = now.minusSeconds(60);
        OffsetDateTime startTs = OffsetDateTime.ofInstant(windowStart, ZoneOffset.UTC);
        OffsetDateTime endTs = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        for (Map.Entry<String, RailState> entry : railStates.entrySet()) {
            String rail = entry.getKey();
            RailHealth h = getHealth(rail);
            try {
                db.sql("""
                        INSERT INTO rail_health_window (id, rail, window_start, window_end, total_requests,
                                                       successful_requests, failed_requests, timeout_requests,
                                                       average_latency_ms, p95_latency_ms, circuit_state)
                        VALUES (:id, :rail, :start, :end, :tot, :succ, :fail, :to, :avg, :p95, :st)""")
                        .param("id", UUID.randomUUID())
                        .param("rail", rail)
                        .param("start", startTs)
                        .param("end", endTs)
                        .param("tot", h.totalRequests())
                        .param("succ", h.successfulRequests())
                        .param("fail", h.failedRequests())
                        .param("to", h.timeoutRequests())
                        .param("avg", (int) Math.round(h.averageLatencyMs()))
                        .param("p95", (int) Math.round(h.p95LatencyMs()))
                        .param("st", h.circuitState().name().toLowerCase(Locale.ROOT))
                        .update();
            } catch (Exception e) {
                log.debug("Could not persist health window for {}: {}", rail, e.getMessage());
            }
        }
    }
}
