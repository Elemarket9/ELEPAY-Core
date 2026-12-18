package com.elepay.fx;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.elepay.rails.RailTransactions;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

class FxCallbackTransactionTest {
    private static final String PARTNER = "test-fx";
    private static final String EVENT = "callback-event";
    private static final String TRANSFER = "test-transfer";
    private static final String BODY = "{}";

    private final PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
    private final TransactionStatus transaction = mock(TransactionStatus.class);
    private final RailTransactions rails = mock(RailTransactions.class);
    private final FxService fx = mock(FxService.class);
    private final FxPartner partner = mock(FxPartner.class);
    private final FxApi api = new FxApi(fx, tx, rails);

    @BeforeEach
    void configureVerifiedNotification() {
        when(tx.getTransaction(any())).thenReturn(transaction);
        when(fx.partner(PARTNER)).thenReturn(partner);
        when(partner.verify(any(), eq(BODY)))
                .thenReturn(new FxPartner.Notification(EVENT, TRANSFER, FxPartner.Status.PAID, "confirmed"));
    }

    @Test
    void commitsOnlyAfterRecordingAndApplyingVerifiedNotification() {
        when(rails.recordCallbackOnce("fx:" + PARTNER, EVENT, TRANSFER, "fx", BODY)).thenReturn(true);

        assertThat(callback()).isEqualTo(Map.of("status", "accepted"));

        var order = inOrder(tx, rails, fx);
        order.verify(tx).getTransaction(any());
        order.verify(rails).recordCallbackOnce("fx:" + PARTNER, EVENT, TRANSFER, "fx", BODY);
        order.verify(fx).apply(TRANSFER, FxPartner.Status.PAID, null, "confirmed");
        order.verify(tx).commit(transaction);
    }

    @Test
    void duplicateDoesNotApplyTransferAgain() {
        when(rails.recordCallbackOnce("fx:" + PARTNER, EVENT, TRANSFER, "fx", BODY)).thenReturn(false);

        assertThat(callback()).isEqualTo(Map.of("status", "duplicate"));

        var order = inOrder(fx, tx, rails);
        order.verify(fx).partner(PARTNER);
        order.verify(tx).getTransaction(any());
        order.verify(rails).recordCallbackOnce("fx:" + PARTNER, EVENT, TRANSFER, "fx", BODY);
        order.verify(tx).commit(transaction);
        verifyNoMoreInteractions(fx, rails, tx);
    }

    private Map<String, String> callback() {
        var request = new MockHttpServletRequest();
        request.addHeader("X-Callback-Timestamp", Instant.now().toString());
        request.addHeader("X-Callback-Nonce", "test-nonce");
        return api.callback(PARTNER, BODY, request);
    }
}
