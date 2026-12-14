package com.elepay.credit;

import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Algorithm 066: Earned-wage access (EWA) eligibility.
 * Validates accrued salary, existing obligations, and employer advance limits.
 */
@Service
public class EwaEligibilityService {

    private final JdbcClient db;
    private final int minDaysWorked;
    private final double defaultAdvanceRatio;
    private final double maxAdvanceRatioCap;
    private final long minAdvancePesewas;

    private com.elepay.common.SettingValues liveSettings;

    /** Business thresholds are console settings (maker-checker), not environment variables. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlatformSettings(com.elepay.common.PlatformSettings platformSettings) {
        this.liveSettings = platformSettings;
    }

    private int minDaysWorked() {
        return liveSettings != null ? (int) liveSettings.getLong(CreditSettings.EWA_MIN_DAYS) : minDaysWorked;
    }

    private double defaultAdvanceRatio() {
        return liveSettings != null ? liveSettings.getDouble(CreditSettings.EWA_DEFAULT_RATIO) : defaultAdvanceRatio;
    }

    private double maxAdvanceRatioCap() {
        return liveSettings != null ? liveSettings.getDouble(CreditSettings.EWA_MAX_RATIO) : maxAdvanceRatioCap;
    }

    private long minAdvancePesewas() {
        return liveSettings != null ? liveSettings.getLong(CreditSettings.EWA_MIN_ADVANCE) : minAdvancePesewas;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public EwaEligibilityService(JdbcClient db) {
        this(db, 5, 0.50, 0.80, 5_000L);
    }

    public EwaEligibilityService(
            JdbcClient db,
            int minDaysWorked,
            double defaultAdvanceRatio,
            double maxAdvanceRatioCap,
            long minAdvancePesewas) {
        this.db = db;
        this.minDaysWorked = minDaysWorked >= 0 ? minDaysWorked : 5;
        this.defaultAdvanceRatio = defaultAdvanceRatio > 0.0 ? defaultAdvanceRatio : 0.50;
        this.maxAdvanceRatioCap = maxAdvanceRatioCap > 0.0 ? maxAdvanceRatioCap : 0.80;
        this.minAdvancePesewas = minAdvancePesewas >= 0 ? minAdvancePesewas : 5_000L;
    }

    public record EwaAssessment(
            UUID id,
            UUID employeeId,
            UUID employerId,
            long monthlySalaryPesewas,
            int daysWorked,
            long accruedSalaryPesewas,
            long maxAdvanceLimitPesewas,
            long activeAdvancesPesewas,
            long eligibleAmountPesewas,
            String status
    ) {}

    @Transactional
    public EwaAssessment calculateEligibility(UUID employeeId, UUID employerId, long monthlySalaryPesewas,
                                              int daysWorked, int totalDaysInCycle, long activeAdvancesPesewas,
                                              double maxAdvanceRatio) {
        if (daysWorked < minDaysWorked()) {
            return saveAndReturn(employeeId, employerId, monthlySalaryPesewas, daysWorked, 0L, 0L, activeAdvancesPesewas, 0L, "INELIGIBLE_MINIMUM_DAYS_NOT_MET");
        }

        if (monthlySalaryPesewas <= 0 || totalDaysInCycle <= 0) {
            return saveAndReturn(employeeId, employerId, monthlySalaryPesewas, daysWorked, 0L, 0L, activeAdvancesPesewas, 0L, "INELIGIBLE_INVALID_SALARY");
        }

        // Accrued earnings = floor(monthlySalary * (daysWorked / totalCycleDays))
        double dailyRate = (double) monthlySalaryPesewas / totalDaysInCycle;
        long accruedSalary = (long) Math.floor(dailyRate * daysWorked);

        // Max advance limit per employer policy
        double ratio = (maxAdvanceRatio > 0 && maxAdvanceRatio <= maxAdvanceRatioCap()) ? maxAdvanceRatio : defaultAdvanceRatio();
        long maxAdvanceLimit = (long) Math.floor(accruedSalary * ratio);

        // Net eligible advance
        long eligibleAmount = Math.max(0L, maxAdvanceLimit - activeAdvancesPesewas);

        String status = eligibleAmount >= minAdvancePesewas() ? "ELIGIBLE" : "INELIGIBLE_BELOW_MINIMUM_ADVANCE";

        return saveAndReturn(employeeId, employerId, monthlySalaryPesewas, daysWorked, accruedSalary, maxAdvanceLimit, activeAdvancesPesewas, eligibleAmount, status);
    }

    private EwaAssessment saveAndReturn(UUID employeeId, UUID employerId, long salary, int daysWorked,
                                        long accruedSalary, long maxLimit, long activeAdvances, long eligible, String status) {
        UUID id = UUID.randomUUID();
        db.sql("""
            INSERT INTO ewa_eligibility
            (id, employee_id, employer_id, monthly_salary_pesewas, days_worked, accrued_salary_pesewas,
             max_advance_limit_pesewas, active_advances_pesewas, eligible_amount_pesewas, status)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """).params(id, employeeId, employerId, salary, daysWorked, accruedSalary, maxLimit, activeAdvances, eligible, status)
        .update();

        return new EwaAssessment(id, employeeId, employerId, salary, daysWorked, accruedSalary, maxLimit, activeAdvances, eligible, status);
    }
}
