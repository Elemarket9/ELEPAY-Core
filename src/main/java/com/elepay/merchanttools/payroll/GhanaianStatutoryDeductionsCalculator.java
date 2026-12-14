package com.elepay.merchanttools.payroll;

import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Domain 6: Ghanaian Statutory Deductions Calculator.
 * Implements:
 * 1. Social Security and National Insurance Trust (SSNIT) Act 766:
 *    - Tier 1 (Employer Mandatory): 13.5% of basic salary by default
 *    - Tier 2 (Employee Mandatory): 5.5% of basic salary by default
 *    - Tier 3 (Voluntary Provident Fund): Optional employee/employer contribution (tax-exempt up to 16.5%)
 * 2. Ghana Revenue Authority (GRA) PAYE (Pay-As-You-Earn) graduated monthly tax bands.
 *
 * <p>Rates and bands change by statute, so they are configuration ({@code elepay.payroll.gh.*}), not code.
 * The defaults are the bands in force when this was written (Income Tax Act 2024/2025).
 */
@Component
public class GhanaianStatutoryDeductionsCalculator {

    /** Default GRA monthly bands: width in pesewas and rate in basis points; {@code *} is the open top band. */
    public static final String DEFAULT_PAYE_BANDS =
            "49000:0,11000:500,13000:1000,316667:1750,1600000:2500,3052000:3000,*:3500";

    /** One PAYE band: {@code widthPesewas} of income taxed at {@code bps}; the last band is unbounded. */
    public record PayeBand(long widthPesewas, int bps) {}

    private final int ssnitTier1EmployerBps;
    private final int ssnitTier2EmployeeBps;
    private final int maxTier3TaxExemptBps;
    private final List<PayeBand> payeBands;

    public GhanaianStatutoryDeductionsCalculator() {
        this(1350, 550, 1650, DEFAULT_PAYE_BANDS);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public GhanaianStatutoryDeductionsCalculator(
            @Value("${elepay.payroll.gh.ssnit-tier1-employer-bps:1350}") int ssnitTier1EmployerBps,
            @Value("${elepay.payroll.gh.ssnit-tier2-employee-bps:550}") int ssnitTier2EmployeeBps,
            @Value("${elepay.payroll.gh.tier3-tax-exempt-max-bps:1650}") int maxTier3TaxExemptBps,
            @Value("${elepay.payroll.gh.paye-bands:" + DEFAULT_PAYE_BANDS + "}") String payeBands) {
        this.ssnitTier1EmployerBps = checkBps("ssnit-tier1-employer-bps", ssnitTier1EmployerBps);
        this.ssnitTier2EmployeeBps = checkBps("ssnit-tier2-employee-bps", ssnitTier2EmployeeBps);
        this.maxTier3TaxExemptBps = checkBps("tier3-tax-exempt-max-bps", maxTier3TaxExemptBps);
        this.payeBands = parseBands(payeBands);
    }

    private static int checkBps(String name, int bps) {
        if (bps < 0 || bps > 10_000) {
            throw new IllegalStateException("elepay.payroll.gh." + name + " must be between 0 and 10000");
        }
        return bps;
    }

    /** Parses {@code width:bps,...,*:bps}. Fails at startup on a malformed schedule rather than mis-taxing pay. */
    static List<PayeBand> parseBands(String spec) {
        if (spec == null || spec.isBlank()) {
            throw new IllegalStateException("elepay.payroll.gh.paye-bands must not be blank");
        }
        String[] parts = spec.split(",");
        List<PayeBand> bands = new ArrayList<>(parts.length);
        for (int i = 0; i < parts.length; i++) {
            String[] kv = parts[i].trim().split(":");
            boolean last = i == parts.length - 1;
            try {
                if (kv.length != 2) throw new NumberFormatException(parts[i]);
                boolean open = "*".equals(kv[0].trim());
                if (open != last) {
                    throw new IllegalStateException("elepay.payroll.gh.paye-bands: only the last band may be '*', and it must be");
                }
                long width = open ? Long.MAX_VALUE : Long.parseLong(kv[0].trim());
                int bps = checkBps("paye-bands rate", Integer.parseInt(kv[1].trim()));
                if (width <= 0) throw new IllegalStateException("elepay.payroll.gh.paye-bands widths must be positive");
                bands.add(new PayeBand(width, bps));
            } catch (NumberFormatException e) {
                throw new IllegalStateException("elepay.payroll.gh.paye-bands entry is not width:bps: " + parts[i].trim(), e);
            }
        }
        return List.copyOf(bands);
    }

    public List<PayeBand> payeBands() {
        return payeBands;
    }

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
        long ssnitTier2Employee = basisPoints(baseSalaryPesewas, ssnitTier2EmployeeBps);
        long ssnitTier1Employer = basisPoints(baseSalaryPesewas, ssnitTier1EmployerBps);

        // Tier 3 voluntary
        long tier3Employee = basisPoints(baseSalaryPesewas, employeeTier3Bps);
        long tier3Employer = basisPoints(baseSalaryPesewas, employerTier3Bps);

        // Tax exempt portion of Tier 3 (capped at 16.5% of basic salary)
        long tier3TaxExemptMax = basisPoints(baseSalaryPesewas, maxTier3TaxExemptBps);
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
     * Computes GRA PAYE graduated monthly income tax over the configured bands.
     */
    public long calculateGraPayeTax(long taxableIncomePesewas) {
        long remaining = Math.max(0L, taxableIncomePesewas);
        long tax = 0;
        for (PayeBand band : payeBands) {
            if (remaining <= 0) break;
            long inBand = Math.min(remaining, band.widthPesewas());
            tax = Math.addExact(tax, basisPoints(inBand, band.bps()));
            remaining -= inBand;
        }
        return tax;
    }
}
