package com.elepay.lending;

import java.math.BigInteger;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DelinquencyStateMachine {

    private final JdbcClient db;
    private final LoanContractService contractService;
    private final LoanProductService productService;
    private final int graceDays;
    private final int defaultDays;

    private com.elepay.common.SettingValues liveSettings;

    /** Business thresholds are console settings (maker-checker), not environment variables. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlatformSettings(com.elepay.common.PlatformSettings platformSettings) {
        this.liveSettings = platformSettings;
    }

    private int graceDays() {
        return liveSettings != null ? (int) liveSettings.getLong(LendingSettings.GRACE_DAYS) : graceDays;
    }

    private int defaultDays() {
        return liveSettings != null ? (int) liveSettings.getLong(LendingSettings.DEFAULT_DAYS) : defaultDays;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public DelinquencyStateMachine(JdbcClient db, LoanContractService contractService, LoanProductService productService) {
        this(db, contractService, productService, 7, 90);
    }

    public DelinquencyStateMachine(
            JdbcClient db,
            LoanContractService contractService,
            LoanProductService productService,
            int graceDays,
            int defaultDays) {
        this.db = db;
        this.contractService = contractService;
        this.productService = productService;
        this.graceDays = graceDays >= 0 ? graceDays : 7;
        this.defaultDays = defaultDays > 0 ? defaultDays : 90;
    }

    public record DelinquencyAssessment(
            UUID contractId,
            String previousState,
            String newState,
            int daysPastDue,
            long overduePrincipalPesewas,
            long accruedPenaltyPesewas
    ) {}

    @Transactional
    public DelinquencyAssessment evaluateContract(UUID contractId, LocalDate asOfDate) {
        if (asOfDate == null) {
            throw new IllegalArgumentException("asOfDate is required");
        }
        // Lock contract row to serialize concurrent delinquency evaluations
        db.sql("SELECT id FROM loan_contract WHERE id = ? FOR UPDATE")
                .param(contractId)
                .query(UUID.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Contract not found: " + contractId));

        var contract = contractService.getContract(contractId)
                .orElseThrow(() -> new IllegalArgumentException("Contract not found: " + contractId));

        if ("CLOSED".equals(contract.status()) || "WRITTEN_OFF".equals(contract.status())) {
            return new DelinquencyAssessment(contractId, contract.delinquencyState(), contract.delinquencyState(), 0, 0L, 0L);
        }

        List<LoanContractService.Installment> schedule = contractService.getSchedule(contractId);

        int maxDpd = 0;
        long overduePrincipal = 0L;

        for (var inst : schedule) {
            if ("PAID".equals(inst.status())) {
                continue;
            }

            if (inst.dueDate().isBefore(asOfDate)) {
                int dpd = (int) ChronoUnit.DAYS.between(inst.dueDate(), asOfDate);
                if (dpd > maxDpd) {
                    maxDpd = dpd;
                }
                long unpaidPrincipal = inst.principalDuePesewas() - inst.principalPaidPesewas();
                if (unpaidPrincipal > 0) {
                    overduePrincipal = Math.addExact(overduePrincipal, unpaidPrincipal);
                }
            }
        }

        String newState;
        if (maxDpd == 0) {
            newState = "PERFORMING";
        } else if (maxDpd <= graceDays()) {
            newState = "GRACE";
        } else if (maxDpd <= defaultDays()) {
            newState = "OVERDUE";
        } else {
            newState = "DEFAULT";
        }

        // Apply penalty fee idempotently once per (contractId, asOfDate)
        long accruedPenalty = 0L;
        if (maxDpd > graceDays() && overduePrincipal > 0) {
            String penaltyRef = "TXN-PEN-" + contractId.toString().substring(0, 8) + "-" + asOfDate;
            boolean alreadyAccrued = Boolean.TRUE.equals(db.sql("""
                    SELECT EXISTS (
                        SELECT 1 FROM loan_transaction
                        WHERE contract_id = ? AND transaction_type = 'PENALTY_ACCRUAL' AND reference = ?
                    )
                    """)
                    .params(contractId, penaltyRef)
                    .query(Boolean.class)
                    .single());
            if (!alreadyAccrued) {
                var product = productService.getProductById(contract.productId()).orElseThrow();
                if (product.penaltyRateBps() > 0) {
                    int priorDays = Math.max(0, contract.daysPastDue());
                    int incrementalDays = priorDays > 7 ? Math.max(1, maxDpd - priorDays) : maxDpd;
                    accruedPenalty = BigInteger.valueOf(overduePrincipal)
                            .multiply(BigInteger.valueOf(product.penaltyRateBps()))
                            .multiply(BigInteger.valueOf(incrementalDays))
                            .divide(BigInteger.valueOf(3650000L)).longValueExact();
                    if (accruedPenalty > 0) {
                        long newPenalties = Math.addExact(contract.outstandingPenaltiesPesewas(), accruedPenalty);
                        db.sql("""
                            UPDATE loan_contract
                            SET outstanding_penalties_pesewas = ?, updated_at = now()
                            WHERE id = ?
                        """).params(newPenalties, contractId).update();

                        UUID txnId = UUID.randomUUID();
                        db.sql("""
                            INSERT INTO loan_transaction
                            (id, contract_id, transaction_type, amount_pesewas, penalty_component_pesewas, reference, notes)
                            VALUES (?, ?, 'PENALTY_ACCRUAL', ?, ?, ?, ?)
                        """).params(txnId, contractId, accruedPenalty, accruedPenalty,
                                penaltyRef,
                                "Penalty accrued for " + incrementalDays + " incremental DPD (total " + maxDpd + ") on overdue principal " + overduePrincipal)
                        .update();
                    }
                }
            }
        }

        db.sql("""
            UPDATE loan_contract
            SET delinquency_state = ?,
                days_past_due = ?,
                updated_at = now()
            WHERE id = ?
        """).params(newState, maxDpd, contractId).update();

        return new DelinquencyAssessment(contractId, contract.delinquencyState(), newState, maxDpd, overduePrincipal, accruedPenalty);
    }
}
