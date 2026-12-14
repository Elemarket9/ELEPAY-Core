package com.elepay.merchanttools.payroll;

import com.elepay.common.PlatformSettings;
import com.elepay.common.SettingDefinition;
import com.elepay.common.SettingDefinitions;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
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
 * <p>Rates and bands change by statute, so operations administrators set them in the console
 * (Settings → Payroll (Ghana), with maker-checker approval). The defaults are the bands in force when this was
 * written (Income Tax Act 2024/2025).
 */
@Component
public class GhanaianStatutoryDeductionsCalculator {

    /** Default GRA monthly bands: width in pesewas and rate in basis points; {@code *} is the open top band. */
    public static final String DEFAULT_PAYE_BANDS =
            "49000:0,11000:500,13000:1000,316667:1750,1600000:2500,3052000:3000,*:3500";

    private static final String AREA = "Payroll (Ghana)";
    public static final SettingDefinition PAYE_BANDS = new SettingDefinition("payroll.gh.paye_bands", AREA,
            "GRA PAYE monthly bands",
            "Monthly bands, lowest first, as width:rate. Width in pesewas, rate in basis points (500 = 5%). "
                    + "The last band must be *:rate (no upper limit).",
            "text", DEFAULT_PAYE_BANDS, SettingDefinition.parsedBy(GhanaianStatutoryDeductionsCalculator::parseBands));
    public static final SettingDefinition SSNIT_TIER1_EMPLOYER = new SettingDefinition(
            "payroll.gh.ssnit_tier1_employer_bps", AREA, "SSNIT Tier 1 (employer)",
            "Employer contribution on basic salary.", "bps", "1350", SettingDefinition.longBetween(0, 10_000));
    public static final SettingDefinition SSNIT_TIER2_EMPLOYEE = new SettingDefinition(
            "payroll.gh.ssnit_tier2_employee_bps", AREA, "SSNIT Tier 2 (employee)",
            "Employee contribution on basic salary; deducted before PAYE.", "bps", "550",
            SettingDefinition.longBetween(0, 10_000));
    public static final SettingDefinition TIER3_TAX_EXEMPT_MAX = new SettingDefinition(
            "payroll.gh.tier3_tax_exempt_max_bps", AREA, "Tier 3 tax-exempt cap",
            "Largest voluntary Tier 3 contribution, as a share of basic salary, that reduces taxable income.",
            "bps", "1650", SettingDefinition.longBetween(0, 10_000));

    /** Registers the payroll settings with the console. */
    @Component
    static class Settings implements SettingDefinitions {
        @Override
        public List<SettingDefinition> settings() {
            return List.of(PAYE_BANDS, SSNIT_TIER1_EMPLOYER, SSNIT_TIER2_EMPLOYEE, TIER3_TAX_EXEMPT_MAX);
        }
    }

    /** One PAYE band: {@code widthPesewas} of income taxed at {@code bps}; the last band is unbounded. */
    public record PayeBand(long widthPesewas, int bps) {}

    private record Rules(int ssnitTier1EmployerBps, int ssnitTier2EmployeeBps, int maxTier3TaxExemptBps,
                         List<PayeBand> payeBands) {}

    private final Supplier<Rules> rules;
    private volatile String cachedBandSpec;
    private volatile List<PayeBand> cachedBands;

    /** Built-in defaults, for use outside Spring. */
    public GhanaianStatutoryDeductionsCalculator() {
        this((PlatformSettings) null);
    }

    /** Live rules from the console settings. */
    @Autowired
    public GhanaianStatutoryDeductionsCalculator(@Autowired(required = false) PlatformSettings settings) {
        this.rules = () -> new Rules(
                Integer.parseInt(PlatformSettings.valueOf(settings, SSNIT_TIER1_EMPLOYER)),
                Integer.parseInt(PlatformSettings.valueOf(settings, SSNIT_TIER2_EMPLOYEE)),
                Integer.parseInt(PlatformSettings.valueOf(settings, TIER3_TAX_EXEMPT_MAX)),
                bands(PlatformSettings.valueOf(settings, PAYE_BANDS)));
    }

    /** Fixed rules, for tests and what-if calculations. */
    public GhanaianStatutoryDeductionsCalculator(int ssnitTier1EmployerBps, int ssnitTier2EmployeeBps,
                                                 int maxTier3TaxExemptBps, String payeBands) {
        Rules fixed = new Rules(checkBps("SSNIT Tier 1", ssnitTier1EmployerBps),
                checkBps("SSNIT Tier 2", ssnitTier2EmployeeBps), checkBps("Tier 3 cap", maxTier3TaxExemptBps),
                parseBands(payeBands));
        this.rules = () -> fixed;
    }

    private List<PayeBand> bands(String spec) {
        if (!spec.equals(cachedBandSpec)) {
            cachedBands = parseBands(spec);
            cachedBandSpec = spec;
        }
        return cachedBands;
    }

    private static int checkBps(String name, int bps) {
        if (bps < 0 || bps > 10_000) {
            throw new IllegalStateException(name + " must be between 0 and 10000 basis points");
        }
        return bps;
    }

    /** Parses {@code width:bps,...,*:bps}; rejects a malformed schedule rather than mis-taxing pay. */
    static List<PayeBand> parseBands(String spec) {
        if (spec == null || spec.isBlank()) {
            throw new IllegalStateException("PAYE bands must not be blank");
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
                    throw new IllegalStateException("Only the last PAYE band may be '*', and it must be");
                }
                long width = open ? Long.MAX_VALUE : Long.parseLong(kv[0].trim());
                int bps = checkBps("PAYE band rate", Integer.parseInt(kv[1].trim()));
                if (width <= 0) throw new IllegalStateException("PAYE band widths must be positive");
                bands.add(new PayeBand(width, bps));
            } catch (NumberFormatException e) {
                throw new IllegalStateException("PAYE band is not width:rate: " + parts[i].trim(), e);
            }
        }
        return List.copyOf(bands);
    }

    public List<PayeBand> payeBands() {
        return rules.get().payeBands();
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

        Rules r = rules.get();

        // SSNIT Tier 1 & Tier 2 calculated strictly on base salary
        long ssnitTier2Employee = basisPoints(baseSalaryPesewas, r.ssnitTier2EmployeeBps());
        long ssnitTier1Employer = basisPoints(baseSalaryPesewas, r.ssnitTier1EmployerBps());

        // Tier 3 voluntary
        long tier3Employee = basisPoints(baseSalaryPesewas, employeeTier3Bps);
        long tier3Employer = basisPoints(baseSalaryPesewas, employerTier3Bps);

        // Tax exempt portion of Tier 3 (capped at 16.5% of basic salary)
        long tier3TaxExemptMax = basisPoints(baseSalaryPesewas, r.maxTier3TaxExemptBps());
        long taxDeductibleTier3 = Math.min(tier3Employee, tier3TaxExemptMax);

        // Taxable income = Gross Salary - Employee SSNIT Tier 2 - Tax Deductible Tier 3 - Reliefs
        long afterStatutory = grossSalary - ssnitTier2Employee;
        long afterTier3 = Math.max(0L, afterStatutory - taxDeductibleTier3);
        long taxableIncome = Math.max(0L, afterTier3 - reliefsPesewas);

        // GRA PAYE graduated tax
        long payeTax = payeTax(taxableIncome, r.payeBands());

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
        return payeTax(taxableIncomePesewas, rules.get().payeBands());
    }

    private static long payeTax(long taxableIncomePesewas, List<PayeBand> payeBands) {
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
