package com.elepay.fx;

import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.elepay.common.OpsQueue;
import com.elepay.ledger.Ledger;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.Year;
import java.time.ZoneOffset;
import java.time.DateTimeException;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * Algorithm #064: Multi-currency partner reconciliation.
 *
 * <p>Performs comprehensive dual-currency reconciliation against partner statements:
 * verifies source debit amounts, destination credit amounts, effective exchange rates,
 * partner network fees, and compares partner stated clearing balances against ELEPAY's
 * authoritative double-entry clearing ledger balances.
 */
@Service
public class FxDualReconciliationService {
    private final JdbcClient db;
    private final Ledger ledger;
    private final OpsQueue ops;
    private final Audit audit;
    private final ObjectMapper json;

    public FxDualReconciliationService(JdbcClient db, Ledger ledger, OpsQueue ops, Audit audit, ObjectMapper json) {
        this.db = db;
        this.ledger = ledger;
        this.ops = ops;
        this.audit = audit;
        this.json = json;
    }

    public record DualStatementLine(@jakarta.validation.constraints.NotBlank String reference,
                                    String sourceCurrency, long sourceAmount,
                                    String destinationCurrency, long destinationAmount,
                                    long feeAmount, String feeCurrency, String status) {}

    public record DualReconItem(String reference, String result, String detail, long sourceDiscrepancy,
                                long destDiscrepancy) {}

    public record DualReconReport(UUID statementId, String partner, String period, String currencyPair,
                                  long statedBalance, long computedBalance, long balanceDifference,
                                  String overallStatus, Map<String, Long> itemSummary,
                                  List<DualReconItem> items) {}

    private int currencyExponent(String currency) {
        return db.sql("SELECT exponent FROM currency WHERE code = :c").param("c", currency)
                .query(Integer.class).optional()
                .orElseThrow(() -> ApiException.badRequest("unknown_currency", "Unsupported currency " + currency));
    }

    @Transactional
    public DualReconReport reconcileDual(String partner, String period, String sourceCurrency,
                                         String destinationCurrency, long statedClosingClearingBalance,
                                         List<DualStatementLine> lines, String actor) {
        if (statedClosingClearingBalance == Long.MIN_VALUE) {
            throw ApiException.badRequest("invalid_statement_line",
                    "Stated closing clearing balance is out of supported range");
        }
        LocalDate periodStart;
        LocalDate periodEnd;
        try {
            if (period != null && period.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
                periodStart = LocalDate.parse(period);
                periodEnd = periodStart.plusDays(1);
            } else if (period != null && period.matches("[0-9]{4}-[0-9]{2}")) {
                periodStart = YearMonth.parse(period).atDay(1);
                periodEnd = periodStart.plusMonths(1);
            } else if (period != null && period.matches("[0-9]{4}")) {
                periodStart = Year.parse(period).atDay(1);
                periodEnd = periodStart.plusYears(1);
            } else {
                throw new DateTimeException("Invalid period");
            }
        } catch (DateTimeException e) {
            throw ApiException.badRequest("invalid_period", "Use YYYY, YYYY-MM or YYYY-MM-DD");
        }
        OffsetDateTime from = periodStart.atStartOfDay().atOffset(ZoneOffset.UTC);
        OffsetDateTime to = periodEnd.atStartOfDay().atOffset(ZoneOffset.UTC);
        String pair = sourceCurrency + "/" + destinationCurrency;
        UUID statementId = UUID.randomUUID();
        List<DualReconItem> items = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        long totalSource = 0;
        long totalDest = 0;
        long totalFee = 0;
        String statementFeeCurrency = null;

        for (DualStatementLine line : lines) {
            if (line == null || line.reference() == null || line.reference().isBlank()) {
                throw ApiException.badRequest("invalid_statement_line", "Statement line reference is required");
            }
            if (line.sourceAmount() < 0 || line.destinationAmount() < 0 || line.feeAmount() < 0) {
                throw com.elepay.common.ApiException.badRequest("invalid_statement_line",
                        "Statement amounts and fees must be non-negative");
            }
            if (!Objects.equals(sourceCurrency, line.sourceCurrency())
                    || !Objects.equals(destinationCurrency, line.destinationCurrency())) {
                throw ApiException.badRequest("invalid_statement_line", "Statement line currency pair differs from the report");
            }
            if (line.feeCurrency() == null || !line.feeCurrency().matches("[A-Z]{3}")) {
                throw ApiException.badRequest("invalid_statement_line", "Fee currency is required");
            }
            if (statementFeeCurrency == null) statementFeeCurrency = line.feeCurrency();
            if (!statementFeeCurrency.equals(line.feeCurrency())) {
                throw ApiException.badRequest("mixed_fee_currencies", "Submit separate statements per fee currency");
            }
            try {
                totalSource = Math.addExact(totalSource, line.sourceAmount());
                totalDest = Math.addExact(totalDest, line.destinationAmount());
                totalFee = Math.addExact(totalFee, line.feeAmount());
            } catch (ArithmeticException e) {
                throw com.elepay.common.ApiException.badRequest("statement_amount_overflow",
                        "Statement line totals exceed maximum supported amount");
            }

            var internal = db.sql("""
                    SELECT id, reference, source_currency, source_amount, destination_currency, destination_amount,
                           rate, fee, status
                    FROM fx_transfer
                    WHERE partner = :p AND (reference = :r OR partner_reference = :r)
                      AND created_at >= :from AND created_at < :to""")
                    .param("p", partner).param("r", line.reference()).param("from", from).param("to", to)
                    .query((rs, i) -> new Object[]{rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                            rs.getLong(4), rs.getString(5), rs.getLong(6), rs.getBigDecimal(7), rs.getLong(8),
                            rs.getString(9)})
                    .optional();

            if (internal.isEmpty()) {
                items.add(new DualReconItem(line.reference(), "missing_internal", "Transaction not found in ELEPAY",
                        line.sourceAmount(), line.destinationAmount()));
                ops.raise("fx_dual_recon_missing_internal", "high", "fx-dual-recon:" + partner + ":" + line.reference(),
                        Map.of("period", period, "line", line.reference()));
                continue;
            }

            Object[] t = internal.get();
            String intRef = (String) t[1];
            if (!seen.add(intRef)) {
                throw ApiException.badRequest("duplicate_statement_line", "Multiple statement lines match the same transfer");
            }

            String intSrcCur = (String) t[2];
            long intSrcAmt = (long) t[3];
            String intDstCur = (String) t[4];
            long intDstAmt = (long) t[5];
            String intStatus = (String) t[8];

            long srcDiff;
            long dstDiff;
            try {
                srcDiff = Math.subtractExact(line.sourceAmount(), intSrcAmt);
                dstDiff = Math.subtractExact(line.destinationAmount(), intDstAmt);
            } catch (ArithmeticException e) {
                throw ApiException.badRequest("statement_amount_overflow",
                        "Statement line discrepancy exceeds maximum supported amount");
            }

            String result;
            String detail = null;

            if (!intSrcCur.equals(line.sourceCurrency()) || !intDstCur.equals(line.destinationCurrency())) {
                result = "currency_mismatch";
                detail = "Expected " + intSrcCur + "/" + intDstCur + " but got " + line.sourceCurrency() + "/" + line.destinationCurrency();
            } else if (srcDiff != 0 || dstDiff != 0) {
                result = "amount_mismatch";
                detail = "Source diff: " + srcDiff + " " + line.sourceCurrency() + ", Dest diff: " + dstDiff + " " + line.destinationCurrency();
            } else if (!intStatus.equalsIgnoreCase(line.status())) {
                result = "status_mismatch";
                detail = "Internal status is " + intStatus + ", partner reported " + line.status();
            } else if (!intSrcCur.equals(line.feeCurrency()) || line.feeAmount() != (long) t[7]) {
                // The transfer records a source-currency fee; a different partner fee or
                // denomination requires independent accounting evidence before a match.
                result = "fee_review_required";
                detail = "Reported fee cannot be reconciled to the recorded source-currency fee";
            } else {
                int srcExp = currencyExponent(intSrcCur);
                int dstExp = currencyExponent(intDstCur);
                BigDecimal expected = BigDecimal.valueOf(intSrcAmt).multiply((BigDecimal) t[6])
                        .movePointRight(dstExp - srcExp).setScale(0, RoundingMode.DOWN);
                if (expected.subtract(BigDecimal.valueOf(intDstAmt)).abs().compareTo(BigDecimal.ONE) > 0) {
                    result = "rate_review_required";
                    detail = "Recorded rate and currency amounts require reconciliation";
                } else {
                    result = "matched";
                }
            }

            if (!result.equals("matched")) {
                ops.raise("fx_dual_recon_" + result, "high", "fx-dual-recon:" + partner + ":" + line.reference(),
                        Map.of("period", period, "detail", String.valueOf(detail)));
            }

            items.add(new DualReconItem(line.reference(), result, detail, srcDiff, dstDiff));
        }

        // Check for missing partner transactions (present in ELEPAY but missing on statement)
        List<String> internalPendingOrPaid = db.sql("""
                SELECT reference FROM fx_transfer
                WHERE partner = :p AND source_currency = :sc AND destination_currency = :dc
                  AND status IN ('paid', 'returned')
                  AND created_at >= :from AND created_at < :to""")
                .param("p", partner).param("sc", sourceCurrency).param("dc", destinationCurrency)
                .param("from", from).param("to", to).query(String.class).list();

        for (String ref : internalPendingOrPaid) {
            if (!seen.contains(ref)) {
                items.add(new DualReconItem(ref, "missing_partner", "Internal transaction missing on partner statement", 0, 0));
                ops.raise("fx_dual_recon_missing_partner", "high", "fx-dual-recon:" + partner + ":" + ref,
                        Map.of("period", period, "reference", ref));
            }
        }

        // Authoritative ledger clearing balance check for destination currency
        String partnerClearingCode = "system:clearing:fx-" + partner + ":" + destinationCurrency;
        long computedClearingBalance = ledger.balanceBefore(partnerClearingCode, to);
        long balanceDifference;
        try {
            balanceDifference = Math.subtractExact(statedClosingClearingBalance, computedClearingBalance);
        } catch (ArithmeticException e) {
            throw ApiException.badRequest("statement_amount_overflow",
                    "Clearing balance discrepancy exceeds maximum supported amount");
        }

        String overallStatus = (balanceDifference == 0 && items.stream().allMatch(i -> i.result().equals("matched")))
                ? "matched" : "discrepancy";

        if (balanceDifference != 0) {
            ops.raise("fx_dual_recon_clearing_discrepancy", "high", "fx-clearing:" + partner + ":" + destinationCurrency,
                    Map.of("period", period, "stated", statedClosingClearingBalance, "computed", computedClearingBalance,
                            "difference", balanceDifference));
        }

        db.sql("""
                INSERT INTO fx_dual_currency_statement (id, partner, period, currency_pair, source_currency,
                    destination_currency, total_source_debits, total_destination_credits, partner_fee_amount,
                    fee_currency, clearing_balance_stated, clearing_balance_computed, status, reconciled_at, notes)
                VALUES (:id, :p, :per, :pair, :sc, :dc, :ts, :td, :fee, :fc, :cbs, :cbc, :st, now(), :notes)""")
                .param("id", statementId).param("p", partner).param("per", period).param("pair", pair)
                .param("sc", sourceCurrency).param("dc", destinationCurrency).param("ts", totalSource)
                .param("td", totalDest).param("fee", totalFee)
                .param("fc", statementFeeCurrency == null ? sourceCurrency : statementFeeCurrency)
                .param("cbs", statedClosingClearingBalance).param("cbc", computedClearingBalance)
                .param("st", overallStatus)
                .param("notes", "Reconciled " + items.size() + " items, status=" + overallStatus).update();

        Map<String, Long> summary = items.stream().collect(Collectors.groupingBy(DualReconItem::result, TreeMap::new, Collectors.counting()));

        audit.record(actor, "fx.dual_reconciled", "fx-recon:" + partner, Map.of(
                "period", period, "pair", pair, "status", overallStatus, "diff", balanceDifference));

        return new DualReconReport(statementId, partner, period, pair, statedClosingClearingBalance,
                computedClearingBalance, balanceDifference, overallStatus, summary, items);
    }
}
