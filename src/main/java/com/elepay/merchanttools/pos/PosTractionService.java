package com.elepay.merchanttools.pos;

import com.elepay.common.ApiException;
import com.elepay.common.CustodyMode;
import com.elepay.common.PaymentCustody;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Traction report: what has been recorded through ELEPAY POS, for one merchant (optionally one branch) or
 * the whole platform.
 *
 * <p>In a non-custodial deployment every figure is <em>recorded</em> GMV: cash and the restaurant's own
 * Mobile money, card and bank payments settle directly to the restaurant and ELEPAY never holds them. The report
 * separates how much of it is evidenced (an external processor reference on every non-cash sale, and
 * days the restaurant has reconciled against its own statements) so it can be presented honestly to
 * investors and the Bank of Ghana.
 */
@Service
public class PosTractionService {
    public static final ZoneId ACCRA = PosDailyReportService.ACCRA;
    static final int MAX_DAYS = 731;
    static final String DISCLOSURE = "Recorded GMV is the value of sales recorded through ELEPAY POS. Cash and the "
            + "restaurant's own mobile money, card machine and bank payments settle directly to the restaurant; ELEPAY does "
            + "not collect, hold or settle these funds. Evidenced shares count non-cash sales carrying the external "
            + "processor's reference and days the restaurant reconciled against its own statements.";

    private final JdbcClient db;
    private final PaymentCustody custody;

    public PosTractionService(JdbcClient db, PaymentCustody custody) {
        this.db = db;
        this.custody = custody;
    }

    public record TractionTenderLine(String tenderType, String settlementChannel, int paymentCount, long amountPesewas,
                             int referencedCount, long referencedPesewas) {}

    public record TractionMonth(String month, int paymentCount, long recordedGmvPesewas, int activeMerchants) {}

    public record TractionSummary(long recordedGmvPesewas, int paymentCount, int paidOrderCount,
                          long averageOrderValuePesewas, long cashPesewas, long externalPesewas,
                          long externalReferencedPesewas, long elepayCollectedPesewas,
                          BigDecimal referencedSharePercent, int activeMerchants, int activeBranches,
                          int activeTerminals) {}

    public record TractionReconciliationCoverage(int reconciledDays, int matchedDays, int varianceDays,
                                         long matchedRecordedPesewas, BigDecimal matchedSharePercent) {}

    public record TractionKitchen(int ticketCount, Long averageFiredToReadySeconds) {}

    public record TractionReport(UUID merchantId, UUID branchId, LocalDate from, LocalDate to, String timezone,
                                 OffsetDateTime generatedAt, CustodyMode custodyMode, TractionSummary summary,
                                 List<TractionTenderLine> tenderMix, List<TractionMonth> monthly,
                                 TractionReconciliationCoverage reconciliation, TractionKitchen kitchen, String disclosure) {}

    /** Merchant-level report; {@code branchId} narrows it to one branch. */
    @Transactional(readOnly = true)
    public TractionReport forMerchant(UUID merchantId, UUID branchId, LocalDate from, LocalDate to) {
        if (merchantId == null) {
            throw ApiException.badRequest("merchant_required", "Merchant is required");
        }
        return build(merchantId, branchId, from, to, custody.modeFor(merchantId));
    }

    /** Platform-wide report across every merchant. */
    @Transactional(readOnly = true)
    public TractionReport platform(LocalDate from, LocalDate to) {
        return build(null, null, from, to, custody.deploymentMode());
    }

    private TractionReport build(UUID merchantId, UUID branchId, LocalDate requestedFrom, LocalDate requestedTo,
                                 CustodyMode mode) {
        LocalDate to = requestedTo != null ? requestedTo : LocalDate.now(ACCRA);
        LocalDate from = requestedFrom != null ? requestedFrom : to.minusDays(29);
        if (from.isAfter(to)) {
            throw ApiException.badRequest("invalid_range", "from must be on or before to");
        }
        if (ChronoUnit.DAYS.between(from, to) + 1 > MAX_DAYS) {
            throw ApiException.badRequest("range_too_long", "The report covers at most " + MAX_DAYS + " days");
        }
        Scope scope = new Scope(merchantId, branchId,
                from.atStartOfDay(ACCRA).toOffsetDateTime(), to.plusDays(1).atStartOfDay(ACCRA).toOffsetDateTime());

        List<TractionTenderLine> tenders = tenderMix(scope);
        long gmv = 0, cash = 0, external = 0, externalReferenced = 0, elepay = 0;
        int payments = 0;
        for (TractionTenderLine t : tenders) {
            gmv = Math.addExact(gmv, t.amountPesewas());
            payments += t.paymentCount();
            switch (t.settlementChannel()) {
                case "CASH" -> cash = Math.addExact(cash, t.amountPesewas());
                case "EXTERNAL" -> {
                    external = Math.addExact(external, t.amountPesewas());
                    externalReferenced = Math.addExact(externalReferenced, t.referencedPesewas());
                }
                default -> elepay = Math.addExact(elepay, t.amountPesewas());
            }
        }
        long[] orders = paidOrders(scope);
        int[] active = activity(scope);
        TractionSummary summary = new TractionSummary(gmv, payments, (int) orders[0],
                orders[0] == 0 ? 0 : orders[1] / orders[0], cash, external, externalReferenced, elepay,
                percent(externalReferenced, external), active[0], active[1], active[2]);

        TractionReconciliationCoverage coverage = reconciliation(scope, from, to, gmv);
        return new TractionReport(merchantId, branchId, from, to, ACCRA.getId(), OffsetDateTime.now(ZoneOffset.UTC),
                mode, summary, tenders, monthly(scope), coverage, kitchen(scope), DISCLOSURE);
    }

    private record Scope(UUID merchantId, UUID branchId, OffsetDateTime start, OffsetDateTime end) {
        String orderFilter() {
            return (merchantId != null ? " AND o.merchant_id = :merchantId" : "")
                    + (branchId != null ? " AND o.branch_id = :branchId" : "") + "\n";
        }

        Map<String, Object> params() {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("start", start);
            p.put("end", end);
            if (merchantId != null) p.put("merchantId", merchantId);
            if (branchId != null) p.put("branchId", branchId);
            return p;
        }
    }

    private static final String TENDER_WHERE = """
            FROM pos_tender_payment p
            JOIN pos_order o ON o.id = p.order_id
            WHERE p.status = 'SUCCESS'
              AND o.status <> 'VOIDED'
              AND p.created_at >= :start
              AND p.created_at < :end
            """;

    private List<TractionTenderLine> tenderMix(Scope scope) {
        return db.sql("""
                        SELECT p.tender_type,
                               COUNT(*)::int AS cnt,
                               COALESCE(SUM(p.amount_pesewas), 0) AS amt,
                               COUNT(*) FILTER (WHERE p.reference IS NOT NULL AND btrim(p.reference) <> '')::int AS ref_cnt,
                               COALESCE(SUM(p.amount_pesewas)
                                        FILTER (WHERE p.reference IS NOT NULL AND btrim(p.reference) <> ''), 0) AS ref_amt
                        """ + TENDER_WHERE + scope.orderFilter() + """
                        GROUP BY p.tender_type
                        ORDER BY amt DESC, p.tender_type ASC
                        """)
                .params(scope.params())
                .query((rs, i) -> {
                    String type = rs.getString("tender_type");
                    return new TractionTenderLine(type, PosDailyReportService.classifySettlementChannel(type),
                            rs.getInt("cnt"), rs.getLong("amt"), rs.getInt("ref_cnt"), rs.getLong("ref_amt"));
                })
                .list();
    }

    private int[] activity(Scope scope) {
        return db.sql("""
                        SELECT COUNT(DISTINCT o.merchant_id)::int AS merchants,
                               COUNT(DISTINCT o.branch_id)::int AS branches,
                               COUNT(DISTINCT o.terminal_id)::int AS terminals
                        """ + TENDER_WHERE + scope.orderFilter())
                .params(scope.params())
                .query((rs, i) -> new int[]{rs.getInt("merchants"), rs.getInt("branches"), rs.getInt("terminals")})
                .single();
    }

    private long[] paidOrders(Scope scope) {
        return db.sql("""
                        SELECT COUNT(*) AS cnt, COALESCE(SUM(o.total_pesewas), 0) AS total
                        FROM pos_order o
                        WHERE o.status = 'PAID'
                          AND o.created_at >= :start
                          AND o.created_at < :end
                        """ + scope.orderFilter())
                .params(scope.params())
                .query((rs, i) -> new long[]{rs.getLong("cnt"), rs.getLong("total")})
                .single();
    }

    private List<TractionMonth> monthly(Scope scope) {
        return db.sql("""
                        SELECT to_char(p.created_at AT TIME ZONE 'Africa/Accra', 'YYYY-MM') AS month,
                               COUNT(*)::int AS cnt,
                               COALESCE(SUM(p.amount_pesewas), 0) AS amt,
                               COUNT(DISTINCT o.merchant_id)::int AS merchants
                        """ + TENDER_WHERE + scope.orderFilter() + """
                        GROUP BY 1
                        ORDER BY 1
                        """)
                .params(scope.params())
                .query((rs, i) -> new TractionMonth(rs.getString("month"), rs.getInt("cnt"), rs.getLong("amt"),
                        rs.getInt("merchants")))
                .list();
    }

    private TractionReconciliationCoverage reconciliation(Scope scope, LocalDate from, LocalDate to, long gmv) {
        String filter = (scope.merchantId() != null ? " AND r.merchant_id = :merchantId" : "")
                + (scope.branchId() != null ? " AND r.branch_id = :branchId" : "");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("from", from);
        params.put("to", to);
        if (scope.merchantId() != null) params.put("merchantId", scope.merchantId());
        if (scope.branchId() != null) params.put("branchId", scope.branchId());
        return db.sql("""
                        SELECT COUNT(*)::int AS total,
                               COUNT(*) FILTER (WHERE r.status = 'MATCHED')::int AS matched,
                               COUNT(*) FILTER (WHERE r.status = 'VARIANCE')::int AS variance,
                               COALESCE(SUM(r.recorded_total_pesewas) FILTER (WHERE r.status = 'MATCHED'), 0) AS matched_amt
                        FROM pos_eod_reconciliation r
                        WHERE r.business_date >= :from
                          AND r.business_date <= :to
                        """ + filter)
                .params(params)
                .query((rs, i) -> {
                    long matchedAmt = rs.getLong("matched_amt");
                    return new TractionReconciliationCoverage(rs.getInt("total"), rs.getInt("matched"),
                            rs.getInt("variance"), matchedAmt, percent(Math.min(matchedAmt, gmv), gmv));
                })
                .single();
    }

    private TractionKitchen kitchen(Scope scope) {
        return db.sql("""
                        SELECT COUNT(*)::int AS tickets,
                               ROUND(AVG(EXTRACT(EPOCH FROM (t.ready_at - t.created_at)))
                                     FILTER (WHERE t.ready_at IS NOT NULL))::bigint AS avg_ready
                        FROM restaurant_kds_ticket t
                        JOIN pos_order o ON o.id = t.order_id
                        WHERE t.status <> 'CANCELLED'
                          AND t.created_at >= :start
                          AND t.created_at < :end
                        """ + scope.orderFilter())
                .params(scope.params())
                .query((rs, i) -> new TractionKitchen(rs.getInt("tickets"), (Long) rs.getObject("avg_ready", Long.class)))
                .single();
    }

    static BigDecimal percent(long part, long whole) {
        if (whole <= 0) {
            return BigDecimal.ZERO.setScale(1, RoundingMode.HALF_UP);
        }
        return BigDecimal.valueOf(part).multiply(BigDecimal.valueOf(100))
                .divide(BigDecimal.valueOf(whole), 1, RoundingMode.HALF_UP);
    }
}
