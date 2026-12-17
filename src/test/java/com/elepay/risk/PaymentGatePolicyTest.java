package com.elepay.risk;

import com.elepay.common.PlatformSettings;
import com.elepay.common.VerificationDelivery;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class PaymentGatePolicyTest {
    @Test
    void secondApprovalDoesNotReplaceHardRiskPolicy() {
        var engine = mock(RiskEngineService.class);
        var request = mock(RiskEngineService.AssessmentRequest.class);
        var assessment = mock(RiskEngineService.ComprehensiveRiskAssessment.class, RETURNS_DEEP_STUBS);
        when(engine.assessPayment(request, true)).thenReturn(assessment);
        when(request.actionType()).thenReturn("PAYOUT");
        when(assessment.decision()).thenReturn(RiskDecision.REJECT);
        when(assessment.velocityResult().allowed()).thenReturn(true);
        when(assessment.ruleEvaluation().triggeredRules()).thenReturn(List.of());
        var gate = new PaymentGate(engine, mock(RuleEngineService.class), mock(StepUpAuthService.class),
                mock(VerificationDelivery.class), List.of(), mock(PlatformSettings.class),
                mock(PlatformTransactionManager.class));
        TransactionSynchronizationManager.initSynchronization();
        try {
            assertThatThrownBy(() -> gate.admit(request, "reviewer", "payment", true))
                    .isInstanceOf(PaymentStopped.class);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }
}
