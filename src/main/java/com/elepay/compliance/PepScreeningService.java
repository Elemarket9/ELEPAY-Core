package com.elepay.compliance;

import com.elepay.common.ApiException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Politically Exposed Persons (PEP) screening engine (Algorithm 043).
 * Screens individuals against PEP registers across risk tiers (Tier 1-4),
 * mandates Senior Compliance Officer Enhanced Due Diligence (EDD) sign-off,
 * and maintains immutable audit trails.
 */
@Service
public class PepScreeningService {

    public enum PepTier {
        TIER_1, // Head of State, Prime Minister, Cabinet Ministers
        TIER_2, // Members of Parliament, Supreme Court Judges, Central Bank Executives
        TIER_3, // High-ranking military officials, State-Owned Enterprise (SOE) CEOs
        TIER_4  // Immediate family members & close associates
    }

    public enum PepCaseStatus {
        SENIOR_REVIEW_REQUIRED,
        APPROVED_BY_SENIOR,
        REJECTED
    }

    public record PepEntry(
            UUID id,
            String fullName,
            String positionTitle,
            String jurisdiction,
            PepTier tier,
            String soundexCode,
            boolean active
    ) {}

    public record PepScreeningCase(
            UUID caseId,
            UUID customerId,
            String queryName,
            UUID matchedPepId,
            double matchConfidence,
            PepCaseStatus status,
            UUID seniorReviewerId,
            String eddNotes,
            Instant createdAt,
            Instant signedOffAt
    ) {}

    private final JdbcClient db;
    private final Map<UUID, PepEntry> pepRegistry = new ConcurrentHashMap<>();
    private final Map<UUID, PepScreeningCase> cases = new ConcurrentHashMap<>();
    private final double jaroWinklerThreshold;
    private final double soundexSecondaryThreshold;

    private com.elepay.common.SettingValues liveSettings;

    /** Business thresholds are console settings (maker-checker), not environment variables. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlatformSettings(com.elepay.common.PlatformSettings platformSettings) {
        this.liveSettings = platformSettings;
    }

    private double jaroWinklerThreshold() {
        return liveSettings != null ? liveSettings.getDouble(ComplianceSettings.PEP_MATCH) : jaroWinklerThreshold;
    }

    private double soundexSecondaryThreshold() {
        return liveSettings != null ? liveSettings.getDouble(ComplianceSettings.PEP_SECONDARY) : soundexSecondaryThreshold;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public PepScreeningService(JdbcClient db) {
        this(db, 0.85, 0.70);
    }

    public PepScreeningService(
            JdbcClient db,
            double jaroWinklerThreshold,
            double soundexSecondaryThreshold) {
        this.db = db;
        this.jaroWinklerThreshold = jaroWinklerThreshold;
        this.soundexSecondaryThreshold = soundexSecondaryThreshold;
    }

    public void registerPep(PepEntry entry) {
        pepRegistry.put(entry.id(), entry);
        if (db != null) {
            db.sql("""
                INSERT INTO pep_directory
                (id, full_name, position_title, jurisdiction, pep_tier, soundex_code, active, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, now())
                ON CONFLICT (id) DO UPDATE SET
                    full_name = EXCLUDED.full_name,
                    position_title = EXCLUDED.position_title,
                    jurisdiction = EXCLUDED.jurisdiction,
                    pep_tier = EXCLUDED.pep_tier,
                    soundex_code = EXCLUDED.soundex_code,
                    active = EXCLUDED.active
                """)
                .params(entry.id(), entry.fullName(), entry.positionTitle(), entry.jurisdiction(), entry.tier().name(), entry.soundexCode(), entry.active())
                .update();
        }
    }

    public PepScreeningCase screenCustomer(UUID customerId, String customerName) {
        Objects.requireNonNull(customerId, "customerId cannot be null");
        Objects.requireNonNull(customerName, "customerName cannot be null");

        String normQuery = SanctionsScreeningService.normalize(customerName);
        String querySoundex = SanctionsScreeningService.computeSoundex(normQuery);

        Map<UUID, PepEntry> activeEntries = new java.util.LinkedHashMap<>();
        if (db != null) {
            db.sql("""
                    SELECT id, full_name, position_title, jurisdiction, pep_tier, soundex_code, active
                    FROM pep_directory
                    WHERE active = true""")
                    .query((rs, i) -> new PepEntry(
                            rs.getObject("id", UUID.class),
                            rs.getString("full_name"),
                            rs.getString("position_title"),
                            rs.getString("jurisdiction"),
                            PepTier.valueOf(rs.getString("pep_tier")),
                            rs.getString("soundex_code"),
                            rs.getBoolean("active")
                    ))
                    .list()
                    .forEach(e -> activeEntries.put(e.id(), e));
        }
        pepRegistry.values().stream()
                .filter(PepEntry::active)
                .forEach(e -> activeEntries.putIfAbsent(e.id(), e));

        PepEntry bestMatch = null;
        double highestConfidence = 0.0;

        for (PepEntry entry : activeEntries.values()) {
            if (!entry.active()) continue;

            String normPep = SanctionsScreeningService.normalize(entry.fullName());
            if (normQuery.equals(normPep)) {
                bestMatch = entry;
                highestConfidence = 1.0;
                break;
            }

            double jw = SanctionsScreeningService.computeJaroWinkler(normQuery, normPep);
            if (jw >= jaroWinklerThreshold() && jw > highestConfidence) {
                bestMatch = entry;
                highestConfidence = jw;
            } else if (querySoundex.equals(entry.soundexCode()) && jw >= soundexSecondaryThreshold() && jw > highestConfidence) {
                bestMatch = entry;
                highestConfidence = jw;
            }
        }

        if (bestMatch == null) {
            return null; // Clean, no PEP hit
        }

        UUID caseId = UUID.randomUUID();
        Instant now = Instant.now();
        PepScreeningCase pepCase = new PepScreeningCase(
                caseId,
                customerId,
                customerName,
                bestMatch.id(),
                highestConfidence,
                PepCaseStatus.SENIOR_REVIEW_REQUIRED,
                null,
                null,
                now,
                null
        );

        if (db == null) cases.put(caseId, pepCase);

        if (db != null) {
            db.sql("""
                INSERT INTO pep_screening_case
                (id, customer_id, query_name, matched_pep_id, match_confidence, status, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """)
                .params(caseId, customerId, customerName, bestMatch.id(), highestConfidence, PepCaseStatus.SENIOR_REVIEW_REQUIRED.name(), java.sql.Timestamp.from(now))
                .update();
        }

        return pepCase;
    }

    public PepScreeningCase seniorSignOff(UUID caseId, UUID seniorReviewerId, PepCaseStatus decision, String eddNotes) {
        // The database is the record: lock the case so two reviewers cannot decide it at once, and never trust a
        // copy cached on this instance (another instance may already have decided it).
        PepScreeningCase existing = db == null ? cases.get(caseId) : null;
        if (db != null) {
            existing = db.sql("""
                    SELECT id, customer_id, query_name, matched_pep_id, match_confidence, status,
                           senior_reviewer_id, edd_notes, created_at, signed_off_at
                    FROM pep_screening_case
                    WHERE id = :id FOR UPDATE""")
                    .param("id", caseId)
                    .query((rs, i) -> new PepScreeningCase(
                            rs.getObject("id", UUID.class),
                            rs.getObject("customer_id", UUID.class),
                            rs.getString("query_name"),
                            rs.getObject("matched_pep_id", UUID.class),
                            rs.getDouble("match_confidence"),
                            PepCaseStatus.valueOf(rs.getString("status")),
                            rs.getObject("senior_reviewer_id", UUID.class),
                            rs.getString("edd_notes"),
                            rs.getTimestamp("created_at").toInstant(),
                            rs.getTimestamp("signed_off_at") != null ? rs.getTimestamp("signed_off_at").toInstant() : null
                    ))
                    .optional()
                    .orElse(null);
        }
        if (existing == null) {
            throw ApiException.notFound("PEP case not found: " + caseId);
        }
        if (existing.status() != PepCaseStatus.SENIOR_REVIEW_REQUIRED) {
            throw ApiException.conflict("pep_case_decided",
                    "This PEP case was already decided (" + existing.status() + "); open a new screening to revisit it");
        }
        if (decision == PepCaseStatus.SENIOR_REVIEW_REQUIRED) {
            throw ApiException.badRequest("invalid_decision", "Decision must be APPROVED_BY_SENIOR or REJECTED");
        }
        if (eddNotes == null || eddNotes.trim().length() < 5) {
            throw ApiException.badRequest("edd_notes_required", "Detailed Enhanced Due Diligence (EDD) justification notes are required for PEP sign-off");
        }

        Instant now = Instant.now();
        PepScreeningCase updated = new PepScreeningCase(
                existing.caseId(),
                existing.customerId(),
                existing.queryName(),
                existing.matchedPepId(),
                existing.matchConfidence(),
                decision,
                seniorReviewerId,
                eddNotes,
                existing.createdAt(),
                now
        );

        if (db == null) cases.put(caseId, updated);

        if (db != null) {
            db.sql("""
                UPDATE pep_screening_case
                SET status = ?, senior_reviewer_id = ?, edd_notes = ?, signed_off_at = ?
                WHERE id = ?
                """)
                .params(decision.name(), seniorReviewerId, eddNotes, java.sql.Timestamp.from(now), caseId)
                .update();
        }

        return updated;
    }

    public List<PepScreeningCase> getPendingSeniorReviews() {
        if (db != null) {
            return db.sql("""
                    SELECT id, customer_id, query_name, matched_pep_id, match_confidence, status,
                           senior_reviewer_id, edd_notes, created_at, signed_off_at
                    FROM pep_screening_case
                    WHERE status = 'SENIOR_REVIEW_REQUIRED'""")
                    .query((rs, i) -> new PepScreeningCase(
                            rs.getObject("id", UUID.class),
                            rs.getObject("customer_id", UUID.class),
                            rs.getString("query_name"),
                            rs.getObject("matched_pep_id", UUID.class),
                            rs.getDouble("match_confidence"),
                            PepCaseStatus.valueOf(rs.getString("status")),
                            rs.getObject("senior_reviewer_id", UUID.class),
                            rs.getString("edd_notes"),
                            rs.getTimestamp("created_at").toInstant(),
                            rs.getTimestamp("signed_off_at") != null ? rs.getTimestamp("signed_off_at").toInstant() : null
                    ))
                    .list();
        }
        return cases.values().stream()
                .filter(c -> c.status() == PepCaseStatus.SENIOR_REVIEW_REQUIRED)
                .toList();
    }
}
