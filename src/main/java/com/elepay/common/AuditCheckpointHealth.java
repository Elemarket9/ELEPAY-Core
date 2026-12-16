package com.elepay.common;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

/** Failing audit readiness contributes to the health endpoint used by the deployment. */
@Component("auditCheckpoint")
final class AuditCheckpointHealth implements HealthIndicator {
    private final AuditCheckpoints checkpoints;

    AuditCheckpointHealth(AuditCheckpoints checkpoints) {
        this.checkpoints = checkpoints;
    }

    @Override
    public Health health() {
        try {
            return checkpoints.productionReady() ? Health.up().build() : Health.down().build();
        } catch (RuntimeException e) {
            return Health.down().build();
        }
    }
}
