package com.elepay.compliance;

import com.elepay.common.ApiException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Statutory retention policy and controlled redaction engine (Algorithm 048).
 * Enforces mandatory statutory record retention (e.g. 5-year retention for AML/CFT and financial transactions),
 * manages legal holds that block deletion, and executes genuine database redaction of sensitive PII
 * while strictly preserving immutable balanced double-entry financial ledger records.
 */
@Service
public class Retention {

    public enum RecordCategory {
        TRANSACTION,
        KYC_IDENTIFICATION,
        TAX,
        OPERATIONAL_LOG
    }

    public record RetentionPolicy(
            String policyName,
            RecordCategory category,
            int retentionMonths,
            String legalBasis
    ) {}

    public record LegalHold(
            UUID holdId,
            UUID customerId,
            String referenceId,
            String reason,
            UUID placedBy,
            boolean active,
            Instant createdAt,
            Instant releasedAt
    ) {}

    public record RedactionResult(
            boolean successful,
            UUID customerId,
            List<String> redactedFields,
            String targetTable,
            String auditId,
            String reason
    ) {}

    private final JdbcClient db;
    private final Map<RecordCategory, RetentionPolicy> policies = new ConcurrentHashMap<>();
    private final Map<UUID, LegalHold> legalHolds = new ConcurrentHashMap<>();
    private final List<RedactionResult> redactionAuditLog = new ArrayList<>();

    private com.elepay.common.SettingValues liveSettings;

    /** Retention periods are console settings (Settings → Record retention), not environment variables. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlatformSettings(com.elepay.common.PlatformSettings platformSettings) {
        this.liveSettings = platformSettings;
    }

    /** The current retention period for a category: the console value when live, else the registered policy. */
    private int retentionMonths(RecordCategory category, RetentionPolicy policy) {
        if (liveSettings == null) return policy.retentionMonths();
        return switch (category) {
            case TRANSACTION -> liveSettings.getInt(ComplianceSettings.RETAIN_TRANSACTIONS);
            case KYC_IDENTIFICATION -> liveSettings.getInt(ComplianceSettings.RETAIN_KYC);
            case TAX -> liveSettings.getInt(ComplianceSettings.RETAIN_TAX);
            case OPERATIONAL_LOG -> liveSettings.getInt(ComplianceSettings.RETAIN_OPERATIONAL);
        };
    }

    @org.springframework.beans.factory.annotation.Autowired
    public Retention(JdbcClient db) {
        this(db, 60, 60, 72, 12);
    }

    public Retention(
            JdbcClient db,
            int transactionMonths,
            int kycMonths,
            int taxMonths,
            int operationalLogMonths) {
        this.db = db;
        // Default statutory baselines
        registerPolicy(new RetentionPolicy("AML_FINANCIAL_RECORDS", RecordCategory.TRANSACTION, transactionMonths > 0 ? transactionMonths : 60, "Anti-Money Laundering Act, 2020 (Act 1044) & BoG Directives"));
        registerPolicy(new RetentionPolicy("KYC_CUSTOMER_ID", RecordCategory.KYC_IDENTIFICATION, kycMonths > 0 ? kycMonths : 60, "Payment Systems and Services Act (Act 987) § 38"));
        registerPolicy(new RetentionPolicy("TAX_INVOICES", RecordCategory.TAX, taxMonths > 0 ? taxMonths : 72, "Revenue Administration Act, 2016 (Act 915)"));
        registerPolicy(new RetentionPolicy("SYS_OPERATIONAL_LOGS", RecordCategory.OPERATIONAL_LOG, operationalLogMonths > 0 ? operationalLogMonths : 12, "Data Protection Act, 2012 (Act 843)"));
    }

    public void registerPolicy(RetentionPolicy policy) {
        policies.put(policy.category(), policy);
        if (db != null) {
            try {
                db.sql("""
                    INSERT INTO data_retention_policy
                    (id, policy_name, record_category, retention_period_months, legal_basis, active)
                    VALUES (gen_random_uuid(), ?, ?, ?, ?, true)
                    ON CONFLICT (policy_name) DO UPDATE SET retention_period_months = EXCLUDED.retention_period_months
                    """)
                    .params(policy.policyName(), policy.category().name(), policy.retentionMonths(), policy.legalBasis())
                    .update();
            } catch (Exception e) {
                // Runs at construction, possibly before migrations; the in-memory baseline still applies.
                org.slf4j.LoggerFactory.getLogger(Retention.class)
                        .warn("Could not persist retention policy {}: {}", policy.policyName(), e.getMessage());
            }
        }
    }

    public LegalHold applyLegalHold(UUID customerId, String referenceId, String reason, UUID placedBy) {
        Objects.requireNonNull(reason, "reason cannot be null");
        Objects.requireNonNull(placedBy, "placedBy cannot be null");

        UUID holdId = UUID.randomUUID();
        Instant now = Instant.now();
        LegalHold hold = new LegalHold(holdId, customerId, referenceId, reason, placedBy, true, now, null);
        if (db == null) legalHolds.put(holdId, hold); // in-memory store is only for database-less unit tests

        if (db != null) {
            // No catch: a legal hold that was not stored must not look as if it was (redaction would ignore it).
            db.sql("""
                INSERT INTO legal_hold
                (id, customer_id, reference_id, reason, placed_by, active, created_at)
                VALUES (?, ?, ?, ?, ?, true, ?)
                """)
                .params(holdId, customerId, referenceId, reason, placedBy, java.sql.Timestamp.from(now))
                .update();
        }

        return hold;
    }

    @Transactional
    public LegalHold releaseLegalHold(UUID holdId) {
        LegalHold existing = db != null ? loadHoldForUpdate(holdId) : legalHolds.get(holdId);
        if (existing == null) {
            throw ApiException.notFound("Legal hold not found: " + holdId);
        }
        if (!existing.active()) {
            throw ApiException.conflict("legal_hold_already_released",
                    "Legal hold " + holdId + " has already been released");
        }

        Instant now = Instant.now();
        LegalHold released = new LegalHold(
                existing.holdId(),
                existing.customerId(),
                existing.referenceId(),
                existing.reason(),
                existing.placedBy(),
                false,
                existing.createdAt(),
                now
        );

        if (db == null) legalHolds.put(holdId, released);

        if (db != null) {
            int updated = db.sql("UPDATE legal_hold SET active = false, released_at = ? WHERE id = ? AND active = true")
                    .params(java.sql.Timestamp.from(now), holdId)
                    .update();
            if (updated == 0) {
                throw ApiException.conflict("legal_hold_already_released",
                        "Legal hold " + holdId + " has already been released");
            }
        }

        return released;
    }

    public boolean hasActiveLegalHold(UUID customerId) {
        if (db != null) {
            // The database is the record: a hold placed on another instance must block redaction here too.
            // A hold may name the customer directly or carry the customer id as its reference.
            return db.sql("""
                    SELECT EXISTS (SELECT 1 FROM legal_hold
                                   WHERE active = true AND (customer_id = ? OR reference_id = ?))""")
                    .params(customerId, customerId.toString()).query(Boolean.class).single();
        }
        return legalHolds.values().stream()
                .anyMatch(h -> h.active() && (Objects.equals(h.customerId(), customerId)
                        || customerId.toString().equals(h.referenceId())));
    }

    public boolean isEligibleForRedaction(RecordCategory category, Instant recordCreatedAt, UUID customerId) {
        if (hasActiveLegalHold(customerId)) {
            return false;
        }

        RetentionPolicy policy = policies.get(category);
        if (policy == null) {
            return false;
        }

        long daysElapsed = Duration.between(recordCreatedAt, Instant.now()).toDays();
        long requiredDays = (long) retentionMonths(category, policy) * 30L;
        return daysElapsed >= requiredDays;
    }

    /**
     * Executes genuine redaction of sensitive personal data across compliance verification tables
     * following expiration of the statutory retention period (Algorithm 048).
     */
    @Transactional
    public RedactionResult redactCustomerPii(UUID customerId, Instant accountClosedAt, UUID authorizedOfficerId) {
        Objects.requireNonNull(customerId, "customerId cannot be null");

        // 1. Check legal hold
        if (hasActiveLegalHold(customerId)) {
            throw ApiException.conflict("legal_hold_active", "Cannot redact records for customer " + customerId + " due to active legal hold");
        }

        // 2. Check retention eligibility
        if (!isEligibleForRedaction(RecordCategory.KYC_IDENTIFICATION, accountClosedAt, customerId)) {
            throw ApiException.conflict("retention_period_active", "Cannot redact records: statutory retention period (60 months) has not expired");
        }

        List<String> fieldsRedacted = List.of("full_name", "email", "phone_number", "id_number", "date_of_birth",
                "verification_response", "id_photo_hash", "selfie_hash", "reviewer_notes");
        UUID auditId = UUID.randomUUID();

        // Genuine database redaction: overwrite PII with redacted placeholder tokens in compliance-owned tables
        if (db != null) {
            // Customer record (name, email, phone; account closed) through its owning module.
            new com.elepay.wallet.CustomerDirectory(db).redactPii(customerId);

            // Redact Ghana Card verification records
            db.sql("""
                UPDATE ghana_card_verification
                SET id_number = 'GHA-REDACTED',
                    full_name = 'REDACTED',
                    date_of_birth = '1970-01-01',
                    verification_response = 'REDACTED'
                WHERE customer_id = ?
                """).param(customerId).update();

            // Redact Biometric Face verification records
            db.sql("""
                UPDATE biometric_face_verification
                SET id_photo_hash = 'REDACTED',
                    selfie_hash = 'REDACTED',
                    reviewer_notes = 'REDACTED'
                WHERE customer_id = ?
                """).param(customerId).update();

            // Redact PEP screening case records
            db.sql("""
                UPDATE pep_screening_case
                SET query_name = 'REDACTED',
                    edd_notes = 'REDACTED'
                WHERE customer_id = ?
                """).param(customerId).update();

            // Record tamper-evident redaction audit: one row per table (target_table is varchar(64), so the
            // former single comma-joined row never fit and was silently dropped).
            for (String table : List.of("customer", "ghana_card_verification", "biometric_face_verification",
                    "pep_screening_case")) {
                db.sql("""
                    INSERT INTO redaction_audit
                    (id, target_table, record_id, fields_redacted, reason, executed_by, executed_at)
                    VALUES (?, ?, ?, ?, ?, ?, now())
                    """)
                    .params("customer".equals(table) ? auditId : UUID.randomUUID(), table,
                            customerId.toString(), fieldsRedacted.toString(),
                            "GDPR / Act 843 statutory erasure following 5-year retention expiry", authorizedOfficerId)
                    .update();
            }
        }

        RedactionResult result = new RedactionResult(
                true,
                customerId,
                fieldsRedacted,
                "ghana_card_verification,biometric_face_verification,pep_screening_case",
                auditId.toString(),
                "GDPR / Act 843 statutory erasure following 5-year retention expiry"
        );

        redactionAuditLog.add(result);
        return result;
    }

    public List<RedactionResult> getRedactionAuditTrail() {
        return List.copyOf(redactionAuditLog);
    }

    /** Legal holds, newest first; {@code customerId} null lists every active hold. */
    public List<LegalHold> listLegalHolds(UUID customerId) {
        if (db == null) {
            return legalHolds.values().stream()
                    .filter(h -> customerId == null ? h.active() : Objects.equals(h.customerId(), customerId))
                    .toList();
        }
        return db.sql("""
                SELECT id, customer_id, reference_id, reason, placed_by, active, created_at, released_at
                FROM legal_hold
                WHERE (CAST(:c AS uuid) IS NULL AND active = true) OR customer_id = :c
                ORDER BY created_at DESC LIMIT 500""")
                .param("c", customerId)
                .query((rs, i) -> toHold(rs)).list();
    }

    private LegalHold loadHold(UUID holdId) {
        return db.sql("""
                SELECT id, customer_id, reference_id, reason, placed_by, active, created_at, released_at
                FROM legal_hold WHERE id = :id""")
                .param("id", holdId).query((rs, i) -> toHold(rs)).optional().orElse(null);
    }

    private LegalHold loadHoldForUpdate(UUID holdId) {
        return db.sql("""
                SELECT id, customer_id, reference_id, reason, placed_by, active, created_at, released_at
                FROM legal_hold WHERE id = :id FOR UPDATE""")
                .param("id", holdId).query((rs, i) -> toHold(rs)).optional().orElse(null);
    }

    private static LegalHold toHold(java.sql.ResultSet rs) throws java.sql.SQLException {
        java.sql.Timestamp released = rs.getTimestamp("released_at");
        return new LegalHold(rs.getObject("id", UUID.class), rs.getObject("customer_id", UUID.class),
                rs.getString("reference_id"), rs.getString("reason"), rs.getObject("placed_by", UUID.class),
                rs.getBoolean("active"), rs.getTimestamp("created_at").toInstant(),
                released == null ? null : released.toInstant());
    }
}
