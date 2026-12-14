package com.elepay.merchanttools.accounting;

import java.time.LocalDate;
import com.elepay.common.ApiException;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Domain 5: Accounts Receivable (AR) & Accounts Payable (AP) Aging and Tracking Service.
 */
@Service
public class AccountsReceivableAndPayableService {

    private final JdbcClient db;

    public AccountsReceivableAndPayableService(JdbcClient db) {
        this.db = db;
    }

    public record AgingBucket(
            long currentPesewas,
            long days1To30Pesewas,
            long days31To60Pesewas,
            long days61To90Pesewas,
            long daysOver90Pesewas,
            long totalOutstandingPesewas
    ) {}

    public record ArAgingReport(
            UUID merchantId,
            LocalDate asOfDate,
            AgingBucket aging,
            int totalUnpaidInvoicesCount
    ) {}

    public record ApAgingReport(
            UUID merchantId,
            LocalDate asOfDate,
            AgingBucket aging,
            int totalUnpaidBillsCount
    ) {}

    public record OutstandingInvoice(
            UUID invoiceId,
            String invoiceNumber,
            String customerName,
            LocalDate dueDate,
            long outstandingPesewas,
            long daysOverdue
    ) {}

    public record OutstandingBill(
            UUID billId,
            String billNumber,
            String supplierName,
            LocalDate dueDate,
            long outstandingPesewas,
            long daysOverdue
    ) {}

    // Historical reports must not manufacture a date for legacy payments or reversals.
    private void verifyHistoricalInvoiceEvidence(UUID merchantId, LocalDate asOf) {
        boolean incomplete = db.sql("""
            SELECT EXISTS (
                SELECT 1 FROM merchant_invoice i
                WHERE i.merchant_id = :merchant AND i.issue_date <= :asOf
                  AND (i.status = 'VOID' OR EXISTS (
                      SELECT 1 FROM merchant_credit_note n
                      WHERE n.invoice_id = i.id AND n.merchant_id = i.merchant_id AND n.status = 'VOID'
                  ) OR i.paid_amount_pesewas <> COALESCE((
                      SELECT SUM(l.credit_pesewas - l.debit_pesewas)
                      FROM merchant_gl_journal_entry e
                      JOIN merchant_gl_journal_line l ON l.journal_entry_id = e.id
                      JOIN merchant_gl_account a ON a.id = l.account_id AND a.merchant_id = i.merchant_id
                      WHERE e.merchant_id = i.merchant_id AND e.reference_id = i.id
                        AND e.reference_type = 'INVOICE_PAYMENT' AND e.status = 'POSTED'
                        AND a.account_code = '1040'
                  ), 0))
            )
            """).param("merchant", merchantId).param("asOf", asOf).query(Boolean.class).single();
        if (incomplete) throw ApiException.conflict("historical_aging_unavailable",
                "Historical invoice evidence is incomplete; reconcile the source records before reporting");
    }

    private void verifyHistoricalBillEvidence(UUID merchantId, LocalDate asOf) {
        boolean incomplete = db.sql("""
            SELECT EXISTS (
                SELECT 1 FROM supplier_bill b
                WHERE b.merchant_id = :merchant AND b.bill_date <= :asOf
                  AND (b.status IN ('REJECTED','CANCELLED') OR b.paid_amount_pesewas <> COALESCE((
                      SELECT SUM(a.amount_pesewas) FROM supplier_payment_allocation a
                      JOIN supplier_payment_run r ON r.id = a.payment_run_id AND r.merchant_id = b.merchant_id
                      WHERE a.bill_id = b.id AND a.status = 'SUCCESS' AND r.status = 'EXECUTED'
                        AND r.executed_at IS NOT NULL
                  ), 0))
            )
            """).param("merchant", merchantId).param("asOf", asOf).query(Boolean.class).single();
        if (incomplete) throw ApiException.conflict("historical_aging_unavailable",
                "Historical supplier payment evidence is incomplete; reconcile the source records before reporting");
    }

    /**
     * Computes Accounts Receivable (AR) aging report as of a specified date.
     */
    public ArAgingReport getArAgingReport(UUID merchantId, LocalDate asOfDate) {
        Objects.requireNonNull(asOfDate, "asOfDate");
        boolean historical = asOfDate.isBefore(LocalDate.now(java.time.ZoneOffset.UTC));
        if (historical) verifyHistoricalInvoiceEvidence(merchantId, asOfDate);
        var invoices = db.sql("""
            SELECT i.id, i.invoice_number, i.customer_name, i.due_date,
                   i.total_pesewas + COALESCE(c.future_credit, 0) AS total_pesewas,
                   CASE WHEN :historical THEN COALESCE(p.paid_as_of, 0)
                        ELSE i.paid_amount_pesewas END AS paid_amount_pesewas
            FROM merchant_invoice i
            LEFT JOIN LATERAL (
                SELECT SUM(n.amount_pesewas) AS future_credit FROM merchant_credit_note n
                WHERE n.invoice_id = i.id AND n.merchant_id = i.merchant_id
                  AND n.status IN ('ISSUED','APPLIED')
                  AND (n.created_at AT TIME ZONE 'UTC')::date > :asOf
            ) c ON :historical
            LEFT JOIN LATERAL (
                SELECT SUM(l.credit_pesewas - l.debit_pesewas) AS paid_as_of
                FROM merchant_gl_journal_entry e
                JOIN merchant_gl_journal_line l ON l.journal_entry_id = e.id
                JOIN merchant_gl_account a ON a.id = l.account_id AND a.merchant_id = i.merchant_id
                WHERE e.merchant_id = i.merchant_id AND e.reference_id = i.id
                  AND e.reference_type = 'INVOICE_PAYMENT' AND e.status = 'POSTED'
                  AND a.account_code = '1040' AND e.entry_date <= :asOf
            ) p ON :historical
            WHERE i.merchant_id = :merchant AND i.issue_date <= :asOf
              AND i.status IN ('ISSUED','SENT','PARTIALLY_PAID','OVERDUE','PAID')
        """).param("merchant", merchantId).param("asOf", asOfDate).param("historical", historical)
        .query((rs, rowNum) -> new OutstandingInvoice(
                rs.getObject("id", UUID.class),
                rs.getString("invoice_number"),
                rs.getString("customer_name"),
                rs.getDate("due_date").toLocalDate(),
                rs.getLong("total_pesewas") - rs.getLong("paid_amount_pesewas"),
                ChronoUnit.DAYS.between(rs.getDate("due_date").toLocalDate(), asOfDate)
        )).list().stream().filter(i -> i.outstandingPesewas() > 0).toList();

        long current = 0;
        long d1_30 = 0;
        long d31_60 = 0;
        long d61_90 = 0;
        long dOver90 = 0;

        for (var inv : invoices) {
            long remaining = Math.max(0, inv.outstandingPesewas());
            long days = inv.daysOverdue();

            if (days <= 0) {
                current = Math.addExact(current, remaining);
            } else if (days <= 30) {
                d1_30 = Math.addExact(d1_30, remaining);
            } else if (days <= 60) {
                d31_60 = Math.addExact(d31_60, remaining);
            } else if (days <= 90) {
                d61_90 = Math.addExact(d61_90, remaining);
            } else {
                dOver90 = Math.addExact(dOver90, remaining);
            }
        }

        long total = Math.addExact(Math.addExact(Math.addExact(Math.addExact(current, d1_30), d31_60), d61_90), dOver90);
        AgingBucket bucket = new AgingBucket(current, d1_30, d31_60, d61_90, dOver90, total);

        return new ArAgingReport(merchantId, asOfDate, bucket, invoices.size());
    }

    /**
     * Computes Accounts Payable (AP) aging report as of a specified date.
     */
    public ApAgingReport getApAgingReport(UUID merchantId, LocalDate asOfDate) {
        Objects.requireNonNull(asOfDate, "asOfDate");
        boolean historical = asOfDate.isBefore(LocalDate.now(java.time.ZoneOffset.UTC));
        if (historical) verifyHistoricalBillEvidence(merchantId, asOfDate);
        var bills = db.sql("""
            SELECT b.id, b.bill_number, s.name as supplier_name, b.due_date, b.total_amount_pesewas,
                   CASE WHEN :historical THEN COALESCE(p.paid_as_of, 0)
                        ELSE b.paid_amount_pesewas END AS paid_amount_pesewas
            FROM supplier_bill b
            JOIN supplier_master s ON b.supplier_id = s.id AND s.merchant_id = b.merchant_id
            LEFT JOIN LATERAL (
                SELECT SUM(a.amount_pesewas) AS paid_as_of
                FROM supplier_payment_allocation a
                JOIN supplier_payment_run r ON r.id = a.payment_run_id AND r.merchant_id = b.merchant_id
                WHERE a.bill_id = b.id AND a.status = 'SUCCESS' AND r.status = 'EXECUTED'
                  AND (r.executed_at AT TIME ZONE 'UTC')::date <= :asOf
            ) p ON :historical
            WHERE b.merchant_id = :merchant AND b.bill_date <= :asOf
              AND b.status IN ('PENDING_APPROVAL','APPROVED','PARTIALLY_PAID','PAID')
        """).param("merchant", merchantId).param("asOf", asOfDate).param("historical", historical)
        .query((rs, rowNum) -> new OutstandingBill(
                rs.getObject("id", UUID.class),
                rs.getString("bill_number"),
                rs.getString("supplier_name"),
                rs.getDate("due_date").toLocalDate(),
                rs.getLong("total_amount_pesewas") - rs.getLong("paid_amount_pesewas"),
                ChronoUnit.DAYS.between(rs.getDate("due_date").toLocalDate(), asOfDate)
        )).list().stream().filter(b -> b.outstandingPesewas() > 0).toList();

        long current = 0;
        long d1_30 = 0;
        long d31_60 = 0;
        long d61_90 = 0;
        long dOver90 = 0;

        for (var bill : bills) {
            long remaining = Math.max(0, bill.outstandingPesewas());
            long days = bill.daysOverdue();

            if (days <= 0) {
                current = Math.addExact(current, remaining);
            } else if (days <= 30) {
                d1_30 = Math.addExact(d1_30, remaining);
            } else if (days <= 60) {
                d31_60 = Math.addExact(d31_60, remaining);
            } else if (days <= 90) {
                d61_90 = Math.addExact(d61_90, remaining);
            } else {
                dOver90 = Math.addExact(dOver90, remaining);
            }
        }

        long total = Math.addExact(Math.addExact(Math.addExact(Math.addExact(current, d1_30), d31_60), d61_90), dOver90);
        AgingBucket bucket = new AgingBucket(current, d1_30, d31_60, d61_90, dOver90, total);

        return new ApAgingReport(merchantId, asOfDate, bucket, bills.size());
    }
}
