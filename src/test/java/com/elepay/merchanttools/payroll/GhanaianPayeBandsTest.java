package com.elepay.merchanttools.payroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

class GhanaianPayeBandsTest {

    private final GhanaianStatutoryDeductionsCalculator defaults = new GhanaianStatutoryDeductionsCalculator();

    /** Expected values were produced by the previous hardcoded band implementation. */
    @ParameterizedTest
    @CsvSource({
            "0,0", "49000,0", "49001,0", "60000,550", "73000,1850", "389667,57266", "500000,84849",
            "1989667,457266", "5041667,1372866", "9999999,3108282", "123456789,42818158"
    })
    void defaultBandsMatchThePreviousSchedule(long taxable, long expected) {
        assertThat(defaults.calculateGraPayeTax(taxable)).isEqualTo(expected);
    }

    @Test
    void bandsAndSsnitRatesComeFromConfiguration() {
        var custom = new GhanaianStatutoryDeductionsCalculator(1300, 500, 1650, "100000:0,*:1000");
        assertThat(custom.calculateGraPayeTax(100_000)).isZero();
        assertThat(custom.calculateGraPayeTax(150_000)).isEqualTo(5_000);
        var result = custom.calculate(200_000, 0, 0, 0, 0, 0);
        assertThat(result.employeeSsnitTier2Pesewas()).isEqualTo(10_000);
        assertThat(result.employerSsnitTier1Pesewas()).isEqualTo(26_000);
    }

    @Test
    void malformedSchedulesFailAtStartup() {
        assertThatThrownBy(() -> new GhanaianStatutoryDeductionsCalculator(1350, 550, 1650, "49000:0,11000:500"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new GhanaianStatutoryDeductionsCalculator(1350, 550, 1650, "*:0,11000:500"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new GhanaianStatutoryDeductionsCalculator(1350, 550, 1650, "49000:abc,*:3500"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new GhanaianStatutoryDeductionsCalculator(1350, 550, 1650, "49000:0,*:12000"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new GhanaianStatutoryDeductionsCalculator(20_000, 550, 1650,
                GhanaianStatutoryDeductionsCalculator.DEFAULT_PAYE_BANDS))
                .isInstanceOf(IllegalStateException.class);
    }
}
