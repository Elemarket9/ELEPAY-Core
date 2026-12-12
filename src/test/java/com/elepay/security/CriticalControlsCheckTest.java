package com.elepay.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.common.MoneyControlsReport;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

class CriticalControlsCheckTest {

    private static MoneyControlsReport report(String name, String... missing) {
        return new MoneyControlsReport() {
            @Override public String moneyComponentName() { return name; }
            @Override public List<String> missingMoneyControls() { return List.of(missing); }
        };
    }

    @Test
    void aFullyWiredApplicationStarts() {
        assertThat(CriticalControlsCheck.problems(List.of(report("Wallets"), report("Payouts")))).isEmpty();
    }

    @Test
    void aMissingControlIsReported() {
        assertThat(CriticalControlsCheck.problems(List.of(
                report("Wallets", "RiskEngineService"),
                report("Payouts", "KillSwitchService", "SanctionsScreener"))))
                .hasSize(3)
                .anyMatch(p -> p.startsWith("Wallets was built without RiskEngineService"))
                .anyMatch(p -> p.startsWith("Payouts was built without KillSwitchService"))
                .anyMatch(p -> p.startsWith("Payouts was built without SanctionsScreener"));
    }

    @Test
    void aMissingMoneyComponentIsReported() {
        assertThat(CriticalControlsCheck.problems(List.of(report("Wallets"))))
                .containsExactly("Payouts is not in the application context, so its controls cannot be verified");
    }

    @Test
    void bootFailsWhenNothingReports() {
        var check = new CriticalControlsCheck(new StaticListableBeanFactory().getBeanProvider(MoneyControlsReport.class));
        assertThatThrownBy(check::afterSingletonsInstantiated)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Wallets")
                .hasMessageContaining("Payouts");
    }

    @Test
    void bootFailsWhenABeanReportsAMissingControl() {
        var beans = new StaticListableBeanFactory();
        beans.addBean("wallets", report("Wallets"));
        beans.addBean("payouts", report("Payouts", "SanctionsScreener"));
        var check = new CriticalControlsCheck(beans.getBeanProvider(MoneyControlsReport.class));
        assertThatThrownBy(check::afterSingletonsInstantiated)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Payouts was built without SanctionsScreener");
    }
}
