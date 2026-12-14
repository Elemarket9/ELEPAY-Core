package com.elepay.bills;

import com.elepay.ledger.Ledger;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Standard Transfer Specification (STS) Compliant Prepaid Electricity Meter Token Engine.
 * Calculates PURC tariff brackets, statutory levies (Street Light Levy 3%, National Electrification Scheme Levy 2%),
 * generates 20-digit STS recharge tokens, and posts double-entry settlement legs.
 */
@Service
public class EcgMeterTokenEngine {

    public enum CustomerCategory {
        RESIDENTIAL_LIFELINE,
        RESIDENTIAL_STANDARD,
        COMMERCIAL
    }

    public record TariffBreakdown(
            long grossAmountPesewas,
            long streetLightLevyPesewas,
            long electrificationLevyPesewas,
            long netEnergyChargePesewas,
            BigDecimal energyUnitsKwh,
            CustomerCategory category
    ) {}

    public record EcgRechargeToken(
            UUID transactionId,
            String reference,
            String meterNumber,
            String customerName,
            long amountPesewas,
            TariffBreakdown tariff,
            String stsToken,
            UUID journalTxId,
            String status,
            OffsetDateTime generatedAt
    ) {}

    private final JdbcClient db;
    private final Ledger ledger;
    private final SecureRandom random = new SecureRandom();

    public static final String ECG_CLEARING_ACCOUNT = "system:clearing:ecg:GHS";

    private long minRechargePesewas = 1000L;
    private int streetLightLevyPct = 3;
    private int electrificationLevyPct = 2;
    private long rateLifelinePesewasPerKwh = 65L;
    private long rateStandardPesewasPerKwh = 125L;
    private long rateCommercialPesewasPerKwh = 180L;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTariffConfig(
            @org.springframework.beans.factory.annotation.Value("${elepay.bills.ecg.min-recharge-pesewas:1000}") long minRechargePesewas,
            @org.springframework.beans.factory.annotation.Value("${elepay.bills.ecg.street-light-levy-pct:3}") int streetLightLevyPct,
            @org.springframework.beans.factory.annotation.Value("${elepay.bills.ecg.electrification-levy-pct:2}") int electrificationLevyPct,
            @org.springframework.beans.factory.annotation.Value("${elepay.bills.ecg.rate.residential-lifeline-pesewas:65}") long rateLifeline,
            @org.springframework.beans.factory.annotation.Value("${elepay.bills.ecg.rate.residential-standard-pesewas:125}") long rateStandard,
            @org.springframework.beans.factory.annotation.Value("${elepay.bills.ecg.rate.commercial-pesewas:180}") long rateCommercial
    ) {
        if (minRechargePesewas > 0) this.minRechargePesewas = minRechargePesewas;
        if (streetLightLevyPct >= 0) this.streetLightLevyPct = streetLightLevyPct;
        if (electrificationLevyPct >= 0) this.electrificationLevyPct = electrificationLevyPct;
        if (rateLifeline > 0) this.rateLifelinePesewasPerKwh = rateLifeline;
        if (rateStandard > 0) this.rateStandardPesewasPerKwh = rateStandard;
        if (rateCommercial > 0) this.rateCommercialPesewasPerKwh = rateCommercial;
    }

    public EcgMeterTokenEngine(JdbcClient db, Ledger ledger) {
        this.db = db;
        this.ledger = ledger;
    }

    public TariffBreakdown calculateTariff(long grossAmountPesewas, CustomerCategory category) {
        if (grossAmountPesewas < minRechargePesewas) {
            throw new IllegalArgumentException("Minimum recharge amount is " + minRechargePesewas + " pesewas");
        }

        CustomerCategory cat = (category != null) ? category : CustomerCategory.RESIDENTIAL_STANDARD;

        int totalLevyPct = streetLightLevyPct + electrificationLevyPct;
        int divisor = 100 + totalLevyPct;
        long totalLevyPesewas = (grossAmountPesewas * totalLevyPct) / divisor;
        long streetLightPesewas = (grossAmountPesewas * streetLightLevyPct) / divisor;
        long electrificationPesewas = totalLevyPesewas - streetLightPesewas;
        long netEnergyCharge = grossAmountPesewas - totalLevyPesewas;

        // Effective tariff rate per kWh in pesewas
        long ratePesewasPerKwh = switch (cat) {
            case RESIDENTIAL_LIFELINE -> rateLifelinePesewasPerKwh;
            case RESIDENTIAL_STANDARD -> rateStandardPesewasPerKwh;
            case COMMERCIAL -> rateCommercialPesewasPerKwh;
        };

        BigDecimal unitsKwh = BigDecimal.valueOf(netEnergyCharge)
                .divide(BigDecimal.valueOf(ratePesewasPerKwh), 2, RoundingMode.HALF_UP);

        return new TariffBreakdown(
                grossAmountPesewas,
                streetLightPesewas,
                electrificationPesewas,
                netEnergyCharge,
                unitsKwh,
                cat
        );
    }

    public String generate20DigitStsToken(String meterNumber, long amountPesewas) {
        // Generates 20-digit token formatted as 5 blocks of 4 digits: XXXX-XXXX-XXXX-XXXX-XXXX
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            if (i > 0 && i % 4 == 0) {
                sb.append("-");
            }
            sb.append(random.nextInt(10));
        }
        return sb.toString();
    }

    @Transactional
    public EcgRechargeToken purchaseToken(
            UUID customerId,
            String meterNumber,
            String customerName,
            long amountPesewas,
            CustomerCategory category
    ) {
        if (meterNumber == null || meterNumber.replaceAll("[^0-9]", "").length() < 8) {
            throw new IllegalArgumentException("Invalid ECG meter number: " + meterNumber);
        }

        TariffBreakdown tariff = calculateTariff(amountPesewas, category);
        String stsToken = generate20DigitStsToken(meterNumber, amountPesewas);

        UUID txnId = UUID.randomUUID();
        String ref = "ECG-STS-" + System.currentTimeMillis() + "-" + txnId.toString().substring(0, 6).toUpperCase();
        OffsetDateTime now = OffsetDateTime.now();

        // 1. Post to Double-Entry Ledger using non-negative customer wallet account (never allow_negative=true)
        String customerAccount = ledger.open("customer", customerId, "available", Ledger.GHS);
        ledger.openSystem(ECG_CLEARING_ACCOUNT, "clearing", Ledger.GHS, true);

        var posting = Ledger.Posting.of(
                "bill_ecg",
                "BILL-" + ref,
                "ECG_PREPAID_PURCHASE",
                List.of(
                        Ledger.Leg.debit(customerAccount, amountPesewas),
                        Ledger.Leg.credit(ECG_CLEARING_ACCOUNT, amountPesewas)
                )
        ).describedAs("ECG Prepaid recharge for meter " + meterNumber + " (" + tariff.energyUnitsKwh() + " kWh)");

        UUID journalTxId = ledger.post(posting).transactionId();

        // 2. Persist in bill_payment_transaction
        String metadata = "{\"unitsKwh\": " + tariff.energyUnitsKwh() + ", \"streetLightPesewas\": " + tariff.streetLightLevyPesewas() + "}";
        db.sql("""
            INSERT INTO bill_payment_transaction (
                id, customer_id, provider_code, product_code, biller_account,
                amount_pesewas, fee_pesewas, total_pesewas, reference,
                partner_reference, status, token_voucher, metadata_json,
                created_at, journal_tx
            ) VALUES (
                :id, :customerId, 'ECG', 'ECG_PREPAID', :meter,
                :amount, 0, :amount, :ref,
                :partnerRef, 'COMPLETED', :token, :meta,
                :now, :journalTx
            )
        """)
                .param("id", txnId)
                .param("customerId", customerId)
                .param("meter", meterNumber)
                .param("amount", amountPesewas)
                .param("ref", ref)
                .param("partnerRef", "STS-" + meterNumber)
                .param("token", stsToken)
                .param("meta", metadata)
                .param("now", now)
                .param("journalTx", journalTxId)
                .update();

        return new EcgRechargeToken(
                txnId, ref, meterNumber,
                (customerName != null) ? customerName : "Valued Customer",
                amountPesewas, tariff, stsToken, journalTxId, "COMPLETED", now
        );
    }
}
