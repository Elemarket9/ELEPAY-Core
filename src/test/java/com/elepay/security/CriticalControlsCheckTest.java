package com.elepay.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.elepay.common.SanctionsScreener;
import com.elepay.identity.KillSwitchService;
import com.elepay.payout.Payouts;
import com.elepay.risk.RiskEngineService;
import com.elepay.wallet.Wallets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

class CriticalControlsCheckTest {

    private static Wallets wallets(String... missing) {
        Wallets w = mock(Wallets.class);
        when(w.missingCriticalControls()).thenReturn(List.of(missing));
        return w;
    }

    private static Payouts payouts(String... missing) {
        Payouts p = mock(Payouts.class);
        when(p.missingCriticalControls()).thenReturn(List.of(missing));
        return p;
    }

    @Test
    void aFullyWiredApplicationStarts() {
        assertThat(CriticalControlsCheck.problems(true, true, true, wallets(), payouts())).isEmpty();
    }

    @Test
    void eachMissingControlBeanIsReported() {
        assertThat(CriticalControlsCheck.problems(false, false, false, null, null))
                .hasSize(3)
                .anyMatch(p -> p.contains("KillSwitchService"))
                .anyMatch(p -> p.contains("RiskEngineService"))
                .anyMatch(p -> p.contains("SanctionsScreener"));
    }

    @Test
    void aControlThatExistsButWasNotInjectedIsReported() {
        assertThat(CriticalControlsCheck.problems(true, true, true,
                wallets("RiskEngineService"), payouts("SanctionsScreener")))
                .containsExactly("Wallets was built without RiskEngineService",
                        "Payouts was built without SanctionsScreener");
    }

    @Test
    void bootFailsWhenControlsAreAbsent() {
        StaticListableBeanFactory empty = new StaticListableBeanFactory();
        var check = new CriticalControlsCheck(
                empty.getBeanProvider(KillSwitchService.class),
                empty.getBeanProvider(RiskEngineService.class),
                empty.getBeanProvider(SanctionsScreener.class),
                empty.getBeanProvider(Wallets.class),
                empty.getBeanProvider(Payouts.class));
        assertThatThrownBy(check::afterSingletonsInstantiated)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("KillSwitchService")
                .hasMessageContaining("SanctionsScreener");
    }

    @Test
    void twoSanctionsScreenersCountAsMissing() {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("killSwitch", mock(KillSwitchService.class));
        beans.addBean("risk", mock(RiskEngineService.class));
        beans.addBean("screenerA", mock(SanctionsScreener.class));
        beans.addBean("screenerB", mock(SanctionsScreener.class));
        ObjectProvider<Wallets> noWallets = beans.getBeanProvider(Wallets.class);
        var check = new CriticalControlsCheck(
                beans.getBeanProvider(KillSwitchService.class),
                beans.getBeanProvider(RiskEngineService.class),
                beans.getBeanProvider(SanctionsScreener.class),
                noWallets,
                beans.getBeanProvider(Payouts.class));
        assertThatThrownBy(check::afterSingletonsInstantiated)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SanctionsScreener")
                .hasMessageNotContaining("KillSwitchService");
    }
}
