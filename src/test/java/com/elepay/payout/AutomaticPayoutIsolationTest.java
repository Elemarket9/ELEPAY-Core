package com.elepay.payout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.elepay.common.ApiException;
import com.elepay.common.OpsQueue;
import com.elepay.ledger.Ledger;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;

/** Bug-hunt M1: one merchant's failure must not stop automatic withdrawals for the merchants after it. */
class AutomaticPayoutIsolationTest {

    private final UUID blocked = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private final UUID sanctioned = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private final UUID broken = UUID.fromString("00000000-0000-0000-0000-000000000003");
    private final UUID frozen = UUID.fromString("00000000-0000-0000-0000-000000000004");
    private final UUID healthy = UUID.fromString("00000000-0000-0000-0000-000000000005");

    @Test
    void everyMerchantIsAttemptedAndFailuresAreRecordedForOperations() {
        Ledger ledger = mock(Ledger.class);
        OpsQueue ops = mock(OpsQueue.class);
        when(ledger.ownersWithBalance("merchant", "available", Ledger.GHS))
                .thenReturn(List.of(blocked, sanctioned, broken, frozen, healthy));
        List<UUID> attempted = new ArrayList<>();

        PayoutPolicies policies = new PayoutPolicies(null, ledger, null, null, null, ops,
                mock(PlatformTransactionManager.class), true) {
            @Override
            Payouts.Batch runAutomaticFor(UUID merchant) {
                attempted.add(merchant);
                if (merchant.equals(blocked)) throw new ApiException(HttpStatus.FORBIDDEN, "risk_blocked", "Risk engine rejected");
                if (merchant.equals(sanctioned)) throw new ApiException(HttpStatus.FORBIDDEN, "sanctions_match", "Name matched");
                if (merchant.equals(broken)) throw new IllegalStateException("rail timeout");
                if (merchant.equals(frozen)) throw new ApiException(HttpStatus.FORBIDDEN, "MERCHANT_KILL_SWITCH_ACTIVE", "frozen");
                return null;
            }
        };

        assertThat(policies.runAutomatic()).isEmpty();

        assertThat(attempted).containsExactly(blocked, sanctioned, broken, frozen, healthy);
        verify(ops).raise(eq("auto_withdrawal_failed"), eq("medium"), eq("merchant:" + blocked), any());
        verify(ops).raise(eq("auto_withdrawal_failed"), eq("medium"), eq("merchant:" + sanctioned), any());
        verify(ops).raise(eq("auto_withdrawal_failed"), eq("medium"), eq("merchant:" + broken), any());
        // Expected refusals (kill switch, no funds) are not operations problems.
        verify(ops, never()).raise(anyString(), anyString(), eq("merchant:" + frozen), any());
        verify(ops, times(3)).raise(eq("auto_withdrawal_failed"), anyString(), anyString(), any());
    }

    @Test
    void aFailingOpsQueueDoesNotStopTheRunEither() {
        Ledger ledger = mock(Ledger.class);
        OpsQueue ops = mock(OpsQueue.class);
        when(ledger.ownersWithBalance("merchant", "available", Ledger.GHS)).thenReturn(List.of(blocked, healthy));
        org.mockito.Mockito.doThrow(new IllegalStateException("db down")).when(ops).raise(anyString(), anyString(), anyString(), any());
        List<UUID> attempted = new ArrayList<>();
        PayoutPolicies policies = new PayoutPolicies(null, ledger, null, null, null, ops,
                mock(PlatformTransactionManager.class), true) {
            @Override
            Payouts.Batch runAutomaticFor(UUID merchant) {
                attempted.add(merchant);
                if (merchant.equals(blocked)) throw new ApiException(HttpStatus.FORBIDDEN, "risk_blocked", "x");
                return null;
            }
        };
        policies.runAutomatic();
        assertThat(attempted).containsExactly(blocked, healthy);
    }
}
