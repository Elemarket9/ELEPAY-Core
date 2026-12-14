package com.elepay.payout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.elepay.common.ApiException;
import com.elepay.common.OpsQueue;
import com.elepay.ledger.Ledger;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;

class MoneyCoreRemediationTest {

    @Test
    void mon1PendingApprovalInAutomaticRunIsNotRecordedAsOpsFailure() {
        Ledger ledger = mock(Ledger.class);
        OpsQueue ops = mock(OpsQueue.class);
        UUID merchant = UUID.randomUUID();
        when(ledger.ownersWithBalance("merchant", "available", Ledger.GHS)).thenReturn(List.of(merchant));

        PayoutPolicies policies = new PayoutPolicies(null, ledger, null, null, null, ops,
                mock(PlatformTransactionManager.class), true) {
            @Override
            Payouts.Batch runAutomaticFor(UUID m) {
                throw new ApiException(HttpStatus.ACCEPTED, "pending_approval", "Dual control proposal created");
            }
        };

        assertThat(policies.runAutomatic()).isEmpty();
        verify(ops, never()).raise(anyString(), anyString(), anyString(), any());
    }

    @Test
    void mon4PayoutsCreateGuardsLongOverflowAsBadRequest() {
        Payouts payouts = new Payouts(null, null, null, null, null, null, null, null, null, null, null, null);
        Payouts.Destination dest = new Payouts.Destination("momo", "mtn", "0244123456", "Test User");
        List<Payouts.Item> items = List.of(
                new Payouts.Item("ref-1", Long.MAX_VALUE, dest, null, null),
                new Payouts.Item("ref-2", Long.MAX_VALUE, dest, null, null)
        );

        assertThatThrownBy(() -> payouts.create("merchant", UUID.randomUUID(), items, "overflow", "tester"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(api.code()).isEqualTo("amount_overflow");
                });
    }

    @Test
    void mon7VelocityCeilingsRejectNonPositiveAndInvertedLimits() {
        assertThatThrownBy(() -> PayoutVelocityService.validateCeilings(-1, 100, 10))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("invalid_velocity_ceilings"));
        assertThatThrownBy(() -> PayoutVelocityService.validateCeilings(100, 0, 10))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("invalid_velocity_ceilings"));
        assertThatThrownBy(() -> PayoutVelocityService.validateCeilings(100, 500, 200))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("invalid_velocity_ceilings"));
        assertThatThrownBy(() -> PayoutVelocityService.validateCeilings(1000, 500, 100))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("invalid_velocity_ceilings"));

        // Valid ordered ceilings pass
        PayoutVelocityService.validateCeilings(500, 1000, 100);
        PayoutVelocityService.validateCeilings(500, 500, 500);
    }
}
