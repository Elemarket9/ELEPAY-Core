package com.elepay.bills;

import com.elepay.PostgresTestBase;
import com.elepay.ledger.Ledger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class EcgMeterTokenEngineTest extends PostgresTestBase {

    @Autowired
    private EcgMeterTokenEngine tokenEngine;

    @Autowired
    private Ledger ledger;

    /** Tops up a customer's wallet from sandbox clearing so the purchase has real funds to draw on. */
    private void fund(UUID customerId, long pesewas) {
        String wallet = ledger.open("customer", customerId, "available", Ledger.GHS);
        ledger.post(Ledger.Posting.of("ecg-test-funding-" + customerId, customerId.toString(), "topup", List.of(
                Ledger.Leg.debit(Ledger.clearing("sandbox"), pesewas),
                Ledger.Leg.credit(wallet, pesewas))));
    }

    @Test
    @DisplayName("Calculate ECG tariff with street light and electrification levies")
    void testTariffCalculation() {
        long grossAmountPesewas = 10_000L; // 100.00 GHS

        var tariff = tokenEngine.calculateTariff(
                grossAmountPesewas,
                EcgMeterTokenEngine.CustomerCategory.RESIDENTIAL_STANDARD
        );

        assertThat(tariff).isNotNull();
        assertThat(tariff.grossAmountPesewas()).isEqualTo(10_000L);
        assertThat(tariff.streetLightLevyPesewas()).isGreaterThan(0L);
        assertThat(tariff.electrificationLevyPesewas()).isGreaterThan(0L);
        assertThat(tariff.netEnergyChargePesewas()).isLessThan(grossAmountPesewas);
        assertThat(tariff.energyUnitsKwh()).isGreaterThan(BigDecimal.ZERO);
    }

    @Test
    @DisplayName("Purchase ECG prepaid token: 20-digit STS generation and ledger deduction")
    void testPurchaseEcgPrepaidToken() {
        UUID customerId = UUID.randomUUID();
        String meterNumber = "14123456789";

        fund(customerId, 5_000L);
        var token = tokenEngine.purchaseToken(
                customerId,
                meterNumber,
                "Ama Serwaa",
                5_000L, // 50.00 GHS
                EcgMeterTokenEngine.CustomerCategory.RESIDENTIAL_STANDARD
        );

        assertThat(token).isNotNull();
        assertThat(token.reference()).startsWith("ECG-STS-");
        assertThat(token.stsToken()).hasSize(24); // 20 digits + 4 dashes = 24 chars
        assertThat(token.stsToken().replace("-", "")).hasSize(20);
        assertThat(token.status()).isEqualTo("COMPLETED");
        assertThat(token.journalTxId()).isNotNull();
    }
}
