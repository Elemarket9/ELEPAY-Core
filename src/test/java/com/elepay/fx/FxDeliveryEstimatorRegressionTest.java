package com.elepay.fx;

import java.time.OffsetDateTime;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class FxDeliveryEstimatorRegressionTest {
    private final FxDeliveryEstimator estimator = new FxDeliveryEstimator(null) {
        @Override
        public DeliveryRule resolveRule(String corridor, String method, String network) {
            return new DeliveryRule(UUID.randomUUID(), corridor, method, network,
                    2, 5, 10, 30, 15, 48);
        }
    };

    @Test
    void normalizesCutoffTimeAndReturnsActualMaximum() {
        var result = estimator.estimate("test", "bank", null,
                OffsetDateTime.parse("2026-12-10T16:00:00+02:00"));
        assertThat(result.cutoffApplied()).isFalse();
        assertThat(result.estimatedArrival()).isEqualTo(OffsetDateTime.parse("2026-12-10T14:05:00Z"));
        assertThat(result.maxMinutes()).isEqualTo(30);
        assertThat(result.displayText()).contains("Instant");
    }

    @Test
    void weekendDelayIsIncludedInAllAdvertisedDurations() {
        var result = estimator.estimate("test", "bank", null,
                OffsetDateTime.parse("2026-12-11T16:00:00Z"));
        assertThat(result.cutoffApplied()).isTrue();
        assertThat(result.weekendDelayApplied()).isTrue();
        assertThat(result.estimatedArrival()).isEqualTo(OffsetDateTime.parse("2026-12-14T09:05:00Z"));
        assertThat(result.estimatedMinutes()).isEqualTo(3905);
        assertThat(result.maxMinutes()).isEqualTo(3930);
        assertThat(result.displayText()).contains("Expected arrival").doesNotContain("Instant");
    }
}
