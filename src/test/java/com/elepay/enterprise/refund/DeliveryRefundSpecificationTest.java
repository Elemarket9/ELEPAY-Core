package com.elepay.enterprise.refund;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DeliveryRefundSpecificationTest {
    private final UUID partner = UUID.randomUUID();

    @ParameterizedTest
    @CsvSource({"-1, 101, 0", "101, -1, 0", "101, 0, -1"})
    void rejectsNegativeComponentsEvenWhenTheBreakdownSumsToGross(long net, long marketplace, long platform) {
        assertThatThrownBy(() -> new DeliveryRefundSpecification(partner, 100, net, marketplace, platform, "Test correction"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("non-negative");
    }

    @Test
    void allowsZeroFeeComponentsAndPreservesValidBreakdown() {
        var refund = new DeliveryRefundSpecification(partner, 100, 100, 0, 0, "Test correction");
        assertThat(refund.deliveryNetReversalPesewas()).isEqualTo(100);
        assertThat(refund.marketplaceFeeReversalPesewas()).isZero();
        assertThat(refund.platformFeeReversalPesewas()).isZero();
    }
}
