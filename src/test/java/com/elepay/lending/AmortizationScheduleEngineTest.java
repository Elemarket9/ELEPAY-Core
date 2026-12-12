package com.elepay.lending;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AmortizationScheduleEngineTest {

    private final AmortizationScheduleEngine engine = new AmortizationScheduleEngine();

    @Test
    @DisplayName("French Amortization: Exact money conservation and zero remaining balance")
    void testFrenchAmortizationMoneyConservation() {
        long principal = 100_000L; // 1,000.00 GHS
        int annualRateBps = 2400; // 24% p.a.
        int tenorMonths = 12;
        LocalDate start = LocalDate.of(2026, 1, 1);

        var schedule = engine.generateSchedule(
                principal,
                annualRateBps,
                tenorMonths,
                start,
                AmortizationScheduleEngine.AmortizationMethod.EQUAL_INSTALLMENT_FRENCH
        );

        assertThat(schedule).isNotNull();
        assertThat(schedule.installments()).hasSize(12);

        long sumPrincipal = schedule.installments().stream()
                .mapToLong(AmortizationScheduleEngine.InstallmentPlanItem::principalDuePesewas)
                .sum();
        long sumInterest = schedule.installments().stream()
                .mapToLong(AmortizationScheduleEngine.InstallmentPlanItem::interestDuePesewas)
                .sum();

        assertThat(sumPrincipal).isEqualTo(principal);
        assertThat(sumInterest).isEqualTo(schedule.totalInterestPesewas());
        assertThat(schedule.installments().get(11).remainingPrincipalPesewas()).isZero();
    }

    @Test
    void rejectsInvalidTermsAndUnrepresentableTotals() {
        var method = AmortizationScheduleEngine.AmortizationMethod.BULLET_BALLOON;
        LocalDate date = LocalDate.of(2026, 1, 1);
        assertThatThrownBy(() -> engine.generateSchedule(100_000, -1, 12, date, method))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> engine.generateSchedule(100_000, 100, 601, date, method))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> engine.generateSchedule(Long.MAX_VALUE, 1200, 1, date, method))
                .isInstanceOf(ArithmeticException.class);
        for (var m : AmortizationScheduleEngine.AmortizationMethod.values()) {
            var schedule = engine.generateSchedule(100_003, 2400, 12, date, m);
            assertThat(schedule.installments().stream().mapToLong(
                    AmortizationScheduleEngine.InstallmentPlanItem::principalDuePesewas).sum()).isEqualTo(100_003L);
            assertThat(schedule.totalRepaymentPesewas()).isEqualTo(
                    Math.addExact(100_003L, schedule.totalInterestPesewas()));
            assertThat(schedule.installments()).allMatch(i -> i.principalDuePesewas() >= 0 && i.interestDuePesewas() >= 0);
        }
    }

    @Test
    @DisplayName("German Amortization: Fixed principal components and declining interest")
    void testGermanAmortization() {
        long principal = 120_000L; // 1,200.00 GHS
        int annualRateBps = 1800; // 18% p.a.
        int tenorMonths = 6;
        LocalDate start = LocalDate.of(2026, 1, 1);

        var schedule = engine.generateSchedule(
                principal,
                annualRateBps,
                tenorMonths,
                start,
                AmortizationScheduleEngine.AmortizationMethod.EQUAL_PRINCIPAL_GERMAN
        );

        assertThat(schedule).isNotNull();
        assertThat(schedule.installments()).hasSize(6);

        long sumPrincipal = schedule.installments().stream()
                .mapToLong(AmortizationScheduleEngine.InstallmentPlanItem::principalDuePesewas)
                .sum();
        assertThat(sumPrincipal).isEqualTo(principal);
        assertThat(schedule.installments().get(5).remainingPrincipalPesewas()).isZero();

        // Check that interest declines
        long interest1 = schedule.installments().get(0).interestDuePesewas();
        long interest6 = schedule.installments().get(5).interestDuePesewas();
        assertThat(interest1).isGreaterThan(interest6);
    }

    @Test
    @DisplayName("Bullet Repayment: Periodic interest only and 100% principal at maturity")
    void testBulletRepayment() {
        long principal = 500_000L; // 5,000.00 GHS
        int annualRateBps = 1500;
        int tenorMonths = 3;
        LocalDate start = LocalDate.of(2026, 1, 1);

        var schedule = engine.generateSchedule(
                principal,
                annualRateBps,
                tenorMonths,
                start,
                AmortizationScheduleEngine.AmortizationMethod.BULLET_BALLOON
        );

        assertThat(schedule.installments()).hasSize(3);
        assertThat(schedule.installments().get(0).principalDuePesewas()).isZero();
        assertThat(schedule.installments().get(1).principalDuePesewas()).isZero();
        assertThat(schedule.installments().get(2).principalDuePesewas()).isEqualTo(principal);
        assertThat(schedule.installments().get(2).remainingPrincipalPesewas()).isZero();
    }
}
