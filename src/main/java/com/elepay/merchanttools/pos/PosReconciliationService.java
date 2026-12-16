package com.elepay.merchanttools.pos;

import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * End-of-day reconciliation: the restaurant compares what ELEPAY recorded for a business day with what it
 * actually holds - counted cash, its own mobile money merchant statement, its card machine's batch report, its bank
 * statement - and ELEPAY stores the per-tender variance.
 *
 * <p>Only directly settled tenders (cash and the restaurant's own external rails) are declared here. ELEPAY
 * collected tenders, in a licensed deployment, are already evidenced by ELEPAY's own ledger.
 * Every recorded tender must be declared: a tender left out is declared as zero and shows as a variance.
 */
@Service
public class PosReconciliationService {
    static final ZoneId ACCRA = PosDailyReportService.ACCRA;
    static final int MAX_AGE_DAYS = 400;
    static final long MAX_TOLERANCE_PESEWAS = 10_000L; // GH₵100

    private final JdbcClient db;
    private final Audit audit;
    private final int maxAgeDays;
    private final long maxTolerancePesewas;

    private com.elepay.common.SettingValues liveSettings;

    /** Business thresholds are console settings (maker-checker), not environment variables. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlatformSettings(com.elepay.common.PlatformSettings platformSettings) {
        this.liveSettings = platformSettings;
    }

    private int maxAgeDays() {
        return liveSettings != null ? (int) liveSettings.getLong(com.elepay.merchanttools.PosSettings.RECON_MAX_AGE_DAYS) : maxAgeDays;
    }

    private long maxTolerancePesewas() {
        return liveSettings != null ? liveSettings.getLong(com.elepay.merchanttools.PosSettings.RECON_MAX_TOLERANCE) : maxTolerancePesewas;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public PosReconciliationService(JdbcClient db, Audit audit) {
        this(db, audit, MAX_AGE_DAYS, MAX_TOLERANCE_PESEWAS);
    }

    public PosReconciliationService(
            JdbcClient db,
            Audit audit,
            int maxAgeDays,
            long maxTolerancePesewas) {
        this.db = db;
        this.audit = audit;
        this.maxAgeDays = maxAgeDays > 0 ? maxAgeDays : MAX_AGE_DAYS;
        this.maxTolerancePesewas = maxTolerancePesewas >= 0 ? maxTolerancePesewas : MAX_TOLERANCE_PESEWAS;
    }

    public record SubmitRequest(UUID merchantId, UUID branchId, LocalDate businessDate,
                                Map<TenderType, Long> declared, Long tolerancePesewas, String notes) {}

    public record EodReconciliationLine(String tenderType, String settlementChannel, long recordedPesewas, int recordedCount,
                       int referencedCount, long declaredPesewas, long variancePesewas) {}

    public record EodReconciliation(UUID id, UUID merchantId, UUID branchId, LocalDate businessDate, String status,
                                 long recordedTotalPesewas, long declaredTotalPesewas, long varianceTotalPesewas,
                                 long tolerancePesewas, int revision, String notes, String submittedBy,
                                 OffsetDateTime submittedAt, List<EodReconciliationLine> lines) {}

    private record Recorded(long amount, int count, int referenced) {}

    @Transactional
    public EodReconciliation submit(SubmitRequest req, String actor) {
        if (req == null || req.merchantId() == null) {
            throw ApiException.badRequest("merchant_required", "Merchant is required");
        }
        LocalDate today = LocalDate.now(ACCRA);
        LocalDate day = req.businessDate() != null ? req.businessDate() : today;
        if (day.isAfter(today)) {
            throw ApiException.badRequest("future_business_date", "A business day in the future cannot be reconciled");
        }
        if (day.isBefore(today.minusDays(maxAgeDays()))) {
            throw ApiException.badRequest("business_date_too_old",
                    "Reconcile within " + maxAgeDays() + " days of the business day");
        }
        long tolerance = req.tolerancePesewas() != null ? req.tolerancePesewas() : 0L;
        if (tolerance < 0 || tolerance > maxTolerancePesewas()) {
            throw ApiException.badRequest("invalid_tolerance",
                    "Tolerance must be between 0 and " + maxTolerancePesewas() + " pesewas");
        }
        String notes = req.notes() == null || req.notes().isBlank() ? null : req.notes().trim();
        if (notes != null && notes.length() > 1000) {
            throw ApiException.badRequest("notes_too_long", "Notes must be 1000 characters or fewer");
        }
        Map<TenderType, Long> declared = new EnumMap<>(TenderType.class);
        if (req.declared() != null) {
            for (var e : req.declared().entrySet()) {
                TenderType type = e.getKey();
                if (type == null) {
                    throw ApiException.badRequest("invalid_tender", "Declared tender type is required");
                }
                if (!type.isDirectPosTender()) {
                    throw ApiException.badRequest("tender_not_declarable",
                            type.displayLabel() + " is collected by ELEPAY and is not declared at end of day");
                }
                long amount = e.getValue() == null ? 0L : e.getValue();
                if (amount < 0) {
                    throw ApiException.badRequest("invalid_amount", "Declared amounts cannot be negative");
                }
                declared.put(type, amount);
            }
        }
        if (declared.isEmpty()) {
            throw ApiException.badRequest("declaration_required",
                    "Declare at least one total (counted cash, mobile money statement, card batch or bank statement)");
        }

        // One granularity per merchant-day: either the whole merchant or individual branches, never both.
        boolean otherGranularity = Boolean.TRUE.equals(db.sql(req.branchId() == null
                        ? "SELECT EXISTS (SELECT 1 FROM pos_eod_reconciliation WHERE merchant_id = :m AND business_date = :d AND branch_id IS NOT NULL)"
                        : "SELECT EXISTS (SELECT 1 FROM pos_eod_reconciliation WHERE merchant_id = :m AND business_date = :d AND branch_id IS NULL)")
                .param("m", req.merchantId()).param("d", day).query(Boolean.class).single());
        if (otherGranularity) {
            throw ApiException.conflict("reconciliation_scope_conflict", req.branchId() == null
                    ? "This day is already reconciled branch by branch; reconcile each branch instead"
                    : "This day is already reconciled for the whole business; update that reconciliation instead");
        }

        Map<TenderType, Recorded> recorded = recorded(req.merchantId(), req.branchId(), day);
        TreeSet<TenderType> types = new TreeSet<>(declared.keySet());
        types.addAll(recorded.keySet());

        List<EodReconciliationLine> lines = new ArrayList<>();
        long recordedTotal = 0, declaredTotal = 0;
        boolean matched = true;
        for (TenderType type : types) {
            Recorded r = recorded.getOrDefault(type, new Recorded(0, 0, 0));
            long d = declared.getOrDefault(type, 0L);
            long variance = Math.subtractExact(d, r.amount());
            if (Math.abs(variance) > tolerance) matched = false;
            recordedTotal = Math.addExact(recordedTotal, r.amount());
            declaredTotal = Math.addExact(declaredTotal, d);
            lines.add(new EodReconciliationLine(type.name(), PosDailyReportService.classifySettlementChannel(type.name()),
                    r.amount(), r.count(), r.referenced(), d, variance));
        }
        String status = matched ? "MATCHED" : "VARIANCE";
        long varianceTotal = Math.subtractExact(declaredTotal, recordedTotal);

        UUID existingId = db.sql("""
                        SELECT id FROM pos_eod_reconciliation
                        WHERE merchant_id = :m AND business_date = :d
                          AND branch_id IS NOT DISTINCT FROM CAST(:b AS uuid)
                        FOR UPDATE""")
                .param("m", req.merchantId()).param("d", day).param("b", req.branchId())
                .query(UUID.class).optional().orElse(null);
        UUID id;
        try {
            if (existingId == null) {
                id = UUID.randomUUID();
                db.sql("""
                        INSERT INTO pos_eod_reconciliation (
                            id, merchant_id, branch_id, business_date, status, recorded_total_pesewas,
                            declared_total_pesewas, variance_total_pesewas, tolerance_pesewas, revision, notes,
                            submitted_by, submitted_at)
                        VALUES (:id, :m, :b, :d, :status, :rec, :dec, :var, :tol, 1, :notes, :by, now())""")
                        .param("id", id).param("m", req.merchantId()).param("b", req.branchId()).param("d", day)
                        .param("status", status).param("rec", recordedTotal).param("dec", declaredTotal)
                        .param("var", varianceTotal).param("tol", tolerance).param("notes", notes)
                        .param("by", actor != null ? actor : "system")
                        .update();
            } else {
                id = existingId;
                db.sql("""
                        UPDATE pos_eod_reconciliation SET
                            status = :status, recorded_total_pesewas = :rec, declared_total_pesewas = :dec,
                            variance_total_pesewas = :var, tolerance_pesewas = :tol, revision = revision + 1,
                            notes = :notes, submitted_by = :by, submitted_at = now()
                        WHERE id = :id""")
                        .param("id", id).param("status", status).param("rec", recordedTotal)
                        .param("dec", declaredTotal).param("var", varianceTotal).param("tol", tolerance)
                        .param("notes", notes).param("by", actor != null ? actor : "system")
                        .update();
                db.sql("DELETE FROM pos_eod_reconciliation_line WHERE reconciliation_id = :id").param("id", id).update();
            }
        } catch (DataIntegrityViolationException e) {
            throw ApiException.conflict("reconciliation_in_progress",
                    "Another reconciliation for this day was submitted at the same time; reload and try again");
        }
        for (EodReconciliationLine line : lines) {
            db.sql("""
                    INSERT INTO pos_eod_reconciliation_line (
                        reconciliation_id, tender_type, recorded_pesewas, recorded_count, referenced_count,
                        declared_pesewas, variance_pesewas)
                    VALUES (:id, :type, :rec, :cnt, :ref, :dec, :var)""")
                    .param("id", id).param("type", line.tenderType()).param("rec", line.recordedPesewas())
                    .param("cnt", line.recordedCount()).param("ref", line.referencedCount())
                    .param("dec", line.declaredPesewas()).param("var", line.variancePesewas())
                    .update();
        }
        if (audit != null) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("businessDate", day.toString());
            details.put("branchId", String.valueOf(req.branchId()));
            details.put("status", status);
            details.put("recordedTotalPesewas", recordedTotal);
            details.put("declaredTotalPesewas", declaredTotal);
            audit.record(actor != null ? actor : "system", "pos.eod_reconciliation_submitted",
                    "merchant:" + req.merchantId(), details);
        }
        return find(id);
    }

    @Transactional(readOnly = true)
    public List<EodReconciliation> list(UUID merchantId, UUID branchId, LocalDate from, LocalDate to) {
        if (merchantId == null) {
            throw ApiException.badRequest("merchant_required", "Merchant is required");
        }
        LocalDate end = to != null ? to : LocalDate.now(ACCRA);
        LocalDate start = from != null ? from : end.minusDays(30);
        if (start.isAfter(end)) {
            throw ApiException.badRequest("invalid_range", "from must be on or before to");
        }
        var query = db.sql("""
                        SELECT id FROM pos_eod_reconciliation
                        WHERE merchant_id = :m AND business_date >= :from AND business_date <= :to
                        """ + (branchId != null ? " AND branch_id = :b" : "") + """
                         ORDER BY business_date DESC, branch_id NULLS FIRST
                        LIMIT 400""")
                .param("m", merchantId).param("from", start).param("to", end);
        if (branchId != null) {
            query = query.param("b", branchId);
        }
        return query.query(UUID.class).list().stream().map(this::find).toList();
    }

    private Map<TenderType, Recorded> recorded(UUID merchantId, UUID branchId, LocalDate day) {
        OffsetDateTime start = day.atStartOfDay(ACCRA).toOffsetDateTime();
        OffsetDateTime end = day.plusDays(1).atStartOfDay(ACCRA).toOffsetDateTime();
        var query = db.sql("""
                        SELECT p.tender_type,
                               COUNT(*)::int AS cnt,
                               COALESCE(SUM(p.amount_pesewas), 0) AS amt,
                               COUNT(*) FILTER (WHERE p.reference IS NOT NULL AND btrim(p.reference) <> '')::int AS ref_cnt
                        FROM pos_tender_payment p
                        JOIN pos_order o ON o.id = p.order_id
                        WHERE o.merchant_id = :m
                          AND o.status <> 'VOIDED'
                          AND p.status = 'SUCCESS'
                          AND p.created_at >= :start
                          AND p.created_at < :end
                        """ + (branchId != null ? " AND o.branch_id = :b" : "") + """
                         GROUP BY p.tender_type""")
                .param("m", merchantId).param("start", start).param("end", end);
        if (branchId != null) {
            query = query.param("b", branchId);
        }
        Map<TenderType, Recorded> out = new EnumMap<>(TenderType.class);
        query.query((rs, i) -> {
            TenderType type;
            try {
                type = TenderType.valueOf(rs.getString("tender_type"));
            } catch (IllegalArgumentException e) {
                return null;
            }
            if (type.isDirectPosTender()) {
                out.put(type, new Recorded(rs.getLong("amt"), rs.getInt("cnt"), rs.getInt("ref_cnt")));
            }
            return null;
        }).list();
        return out;
    }

    private EodReconciliation find(UUID id) {
        List<EodReconciliationLine> lines = db.sql("""
                        SELECT tender_type, recorded_pesewas, recorded_count, referenced_count,
                               declared_pesewas, variance_pesewas
                        FROM pos_eod_reconciliation_line WHERE reconciliation_id = :id
                        ORDER BY tender_type""")
                .param("id", id)
                .query((rs, i) -> new EodReconciliationLine(rs.getString("tender_type"),
                        PosDailyReportService.classifySettlementChannel(rs.getString("tender_type")),
                        rs.getLong("recorded_pesewas"), rs.getInt("recorded_count"), rs.getInt("referenced_count"),
                        rs.getLong("declared_pesewas"), rs.getLong("variance_pesewas")))
                .list();
        return db.sql("""
                        SELECT id, merchant_id, branch_id, business_date, status, recorded_total_pesewas,
                               declared_total_pesewas, variance_total_pesewas, tolerance_pesewas, revision, notes,
                               submitted_by, submitted_at
                        FROM pos_eod_reconciliation WHERE id = :id""")
                .param("id", id)
                .query((rs, i) -> new EodReconciliation(
                        rs.getObject("id", UUID.class), rs.getObject("merchant_id", UUID.class),
                        rs.getObject("branch_id", UUID.class), rs.getObject("business_date", LocalDate.class),
                        rs.getString("status"), rs.getLong("recorded_total_pesewas"),
                        rs.getLong("declared_total_pesewas"), rs.getLong("variance_total_pesewas"),
                        rs.getLong("tolerance_pesewas"), rs.getInt("revision"), rs.getString("notes"),
                        rs.getString("submitted_by"), rs.getObject("submitted_at", OffsetDateTime.class), lines))
                .single();
    }
}
