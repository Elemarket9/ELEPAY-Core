package com.elepay.merchanttools.payroll;

import org.springframework.stereotype.Component;

/**
 * Domain 6: Ghanaian Statutory Deductions Calculator.
 * Implements:
 * 1. Social Security and National Insurance Trust (SSNIT) Act 766:
 *    - Tier 1 (Employer Mandatory): 13.5% of basic salary
 *    - Tier 2 (Employee Mandatory): 5.5% of basic salary
 *    - Tier 3 (Voluntary Provident Fund): Optional employee/employer contribution (tax-exempt up to 16.5%)
 * 2. Ghana Revenue Authority (GRA) PAYE (Pay-As-You-Earn) Graduated Monthly Tax Bands (Income Tax Act 2024/2025).
 */
@Component
public class GhanaianStatutoryDeductionsCalculator {

    public static final int SSNIT_TIER1_EMPLOYER_BPS = 1350; // 13.5%
    public static final int SSNIT_TIER2_EMPLOYEE_BPS = 550;  // 5.5%
    public static final int MAX_TIER3_TAX_EXEMPT_BPS = 1650; // 16.5%

    // GRA Monthly PAYE Tax Bands (in pesewas)
    public static final long BAND_1_LIMIT_PESEWAS = 49_000;    // First GHS 490 @ 0%
    public static final long BAND_2_CHUNK_PESEWAS = 11_000;    // Next GHS 110 @ 5%
    public static final long BAND_3_CHUNK_PESEWAS = 13_000;    // Next GHS 130 @ 10%
    public static final long BAND_4_CHUNK_PESEWAS = 316_667;   // Next GHS 3,166.67 @ 17.5%
    public static final long BAND_5_CHUNK_PESEWAS = 1_600_000; // Next GHS 16,000 @ 25%
    public static final long BAND_6_CHUNK_PESEWAS = 3_052_000; // Next GHS 30,520 @ 30%
    // Remaining balance @ 35%

    public record StatutoryDeductionsResult(
            long baseSalaryPesewas,
            long allowancesPesewas,
            long grossSalaryPesewas,
            long employeeSsnitTier2Pesewas,
            long employerSsnitTier1Pesewas,
            long employeeTier3VoluntaryPesewas,
            long employerTier3VoluntaryPesewas,
            long reliefsPesewas,
            long taxableIncomePesewas,
            long graPayeTaxPesewas,
            long totalEmployeeDeductionsPesewas,
            long netPayPesewas,
            long totalCostToEmployerPesewas
    ) {}

    /**
     * Calculates all Ghanaian statutory deductions and net salary.
     * All monetary inputs and outputs are in minor units (pesewas).
     */
    public StatutoryDeductionsResult calculate(long baseSalaryPesewas,
                                              long allowancesPesewas,
                                              int employeeTier3Bps,
                                              int employerTier3Bps,
                                              long reliefsPesewas,
                                              long otherDeductionsPesewas) {
        if (baseSalaryPesewas < 0 || allowancesPesewas < 0 || reliefsPesewas < 0
                || otherDeductionsPesewas < 0 || employeeTier3Bps < 0 || employeeTier3Bps > 10000
                || employerTier3Bps < 0 || employerTier3Bps > 10000) {
            throw new IllegalArgumentException("Salary, deductions and contribution rates are outside supported bounds");
        }

        long grossSalary = Math.addExact(baseSalaryPesewas, allowancesPesewas);

        // SSNIT Tier 1 & Tier 2 calculated strictly on base salary
        long ssnitTier2Employee = basisPoints(baseSalaryPesewas, SSNIT_TIER2_EMPLOYEE_BPS);
        long ssnitTier1Employer = basisPoints(baseSalaryPesewas, SSNIT_TIER1_EMPLOYER_BPS);

        // Tier 3 voluntary
        long tier3Employee = basisPoints(baseSalaryPesewas, employeeTier3Bps);
        long tier3Employer = basisPoints(baseSalaryPesewas, employerTier3Bps);

        // Tax exempt portion of Tier 3 (capped at 16.5% of basic salary)
        long tier3TaxExemptMax = basisPoints(baseSalaryPesewas, MAX_TIER3_TAX_EXEMPT_BPS);
        long taxDeductibleTier3 = Math.min(tier3Employee, tier3TaxExemptMax);

        // Taxable income = Gross Salary - Employee SSNIT Tier 2 - Tax Deductible Tier 3 - Reliefs
        long afterStatutory = grossSalary - ssnitTier2Employee;
        long afterTier3 = Math.max(0L, afterStatutory - taxDeductibleTier3);
        long taxableIncome = Math.max(0L, afterTier3 - reliefsPesewas);

        // GRA PAYE graduated tax
        long payeTax = calculateGraPayeTax(taxableIncome);

        long totalDeductions = Math.addExact(Math.addExact(ssnitTier2Employee, tier3Employee),
                Math.addExact(payeTax, otherDeductionsPesewas));
        if (totalDeductions > grossSalary) {
            throw new IllegalArgumentException("Employee deductions exceed gross salary");
        }
        long netPay = Math.subtractExact(grossSalary, totalDeductions);

        long totalEmployerCost = Math.addExact(Math.addExact(grossSalary, ssnitTier1Employer), tier3Employer);

        return new StatutoryDeductionsResult(
                baseSalaryPesewas,
                allowancesPesewas,
                grossSalary,
                ssnitTier2Employee,
                ssnitTier1Employer,
                tier3Employee,
                tier3Employer,
                reliefsPesewas,
                taxableIncome,
                payeTax,
                totalDeductions,
                netPay,
                totalEmployerCost
        );
    }

    // Divide before multiplying so representable results do not overflow intermediate products.
    private static long basisPoints(long amount, int bps) {
        return Math.addExact(Math.multiplyExact(amount / 10_000L, bps),
                Math.multiplyExact(amount % 10_000L, bps) / 10_000L);
    }

    /**
     * Computes GRA PAYE graduated monthly income tax.
     */
    public long calculateGraPayeTax(long taxableIncomePesewas) {
        if (taxableIncomePesewas <= BAND_1_LIMIT_PESEWAS) {
            return 0; // First GHS 490 is tax-free (0%)
        }

        long remaining = taxableIncomePesewas - BAND_1_LIMIT_PESEWAS;
        long tax = 0;

        // Band 2: Next GHS 110 (11,000 pesewas) @ 5%
        long inBand2 = Math.min(remaining, BAND_2_CHUNK_PESEWAS);
        tax = Math.addExact(tax, basisPoints(inBand2, 500)); // 5%
        remaining -= inBand2;
        if (remaining <= 0) return tax;

        // Band 3: Next GHS 130 (13,000 pesewas) @ 10%
        long inBand3 = Math.min(remaining, BAND_3_CHUNK_PESEWAS);
        tax = Math.addExact(tax, basisPoints(inBand3, 1000)); // 10%
        remaining -= inBand3;
        if (remaining <= 0) return tax;

        // Band 4: Next GHS 3,166.67 (316,667 pesewas) @ 17.5%
        long inBand4 = Math.min(remaining, BAND_4_CHUNK_PESEWAS);
        tax = Math.addExact(tax, basisPoints(inBand4, 1750)); // 17.5%
        remaining -= inBand4;
        if (remaining <= 0) return tax;

        // Band 5: Next GHS 16,000 (1,600,000 pesewas) @ 25%
        long inBand5 = Math.min(remaining, BAND_5_CHUNK_PESEWAS);
        tax = Math.addExact(tax, basisPoints(inBand5, 2500)); // 25%
        remaining -= inBand5;
        if (remaining <= 0) return tax;

        // Band 6: Next GHS 30,520 (3,052,000 pesewas) @ 30%
        long inBand6 = Math.min(remaining, BAND_6_CHUNK_PESEWAS);
        tax = Math.addExact(tax, basisPoints(inBand6, 3000)); // 30%
        remaining -= inBand6;
        if (remaining <= 0) return tax;

        // Band 7: Exceeding amount @ 35%
        tax = Math.addExact(tax, basisPoints(remaining, 3500));

        return tax;
    }
}
