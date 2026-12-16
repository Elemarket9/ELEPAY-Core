package com.elepay.compliance;

import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.elepay.identity.Actor;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

/**
 * Operations API for the compliance team (bug-hunt I1): AML / structuring cases opened by transaction
 * monitoring, PEP reviews needing senior sign-off, and legal holds that block data redaction. Every change
 * is audited. Everything here needs risk/compliance, ops or ops admin: frontline support and onboarding staff
 * must not learn that a customer is under investigation (tipping-off, Act 1044). Releasing a hold needs ops admin.
 */
@RestController
@RequestMapping("/v1/ops/compliance")
class ComplianceOperations {
    private final AmlMonitoringService aml;
    private final PepScreeningService pep;
    private final Retention retention;
    private final Audit audit;

    ComplianceOperations(AmlMonitoringService aml, PepScreeningService pep, Retention retention, Audit audit) {
        this.aml = aml;
        this.pep = pep;
        this.retention = retention;
        this.audit = audit;
    }

    record CaseStatusChange(@NotNull AmlMonitoringService.CaseStatus status, @Size(max = 500) String note) {}
    record HoldRequest(UUID customerId, @Size(max = 128) String referenceId, @NotBlank @Size(max = 1000) String reason) {}
    record PepDecision(@NotNull PepScreeningService.PepCaseStatus decision, @NotBlank @Size(max = 4000) String eddNotes) {}

    @GetMapping("/cases")
    public List<Map<String, Object>> cases(@RequestParam(required = false) String status,
                                           @RequestParam(defaultValue = "100") int limit) {
        Actor.current().require(com.elepay.identity.Duty.VIEW_RISK);
        return aml.listCases(status, Math.max(1, Math.min(limit, 500)));
    }

    @PostMapping("/cases/{id}/status")
    @Transactional
    public AmlMonitoringService.AmlCase updateCase(@PathVariable UUID id, @Valid @RequestBody CaseStatusChange request) {
        Actor actor = Actor.current();
        actor.requireFreezeRisk();
        var updated = aml.updateCaseStatus(id, request.status(), operatorId(actor));
        audit.record(actor.subject(), "compliance.case.status", "compliance_case:" + id,
                Map.of("status", request.status().name(), "note", request.note() == null ? "" : request.note()));
        return updated;
    }

    @GetMapping("/pep/pending")
    public List<PepScreeningService.PepScreeningCase> pendingPep() {
        Actor.current().require(com.elepay.identity.Duty.VIEW_RISK);
        return pep.getPendingSeniorReviews();
    }

    @PostMapping("/pep/{id}/sign-off")
    @Transactional
    public PepScreeningService.PepScreeningCase signOff(@PathVariable UUID id, @Valid @RequestBody PepDecision request) {
        Actor actor = Actor.current();
        actor.requireFreezeRisk();
        var decided = pep.seniorSignOff(id, operatorId(actor), request.decision(), request.eddNotes());
        audit.record(actor.subject(), "compliance.pep.sign_off", "pep_screening_case:" + id,
                Map.of("decision", request.decision().name()));
        return decided;
    }

    @GetMapping("/legal-holds")
    public List<Retention.LegalHold> holds(@RequestParam(required = false) UUID customerId) {
        Actor.current().require(com.elepay.identity.Duty.VIEW_RISK);
        return retention.listLegalHolds(customerId);
    }

    @PostMapping("/legal-holds")
    @Transactional
    public Retention.LegalHold placeHold(@Valid @RequestBody HoldRequest request) {
        Actor actor = Actor.current();
        actor.requireFreezeRisk();
        if (request.customerId() == null && (request.referenceId() == null || request.referenceId().isBlank())) {
            throw ApiException.badRequest("hold_target_required", "A legal hold needs a customerId or a referenceId");
        }
        var hold = retention.applyLegalHold(request.customerId(), request.referenceId(), request.reason(), operatorId(actor));
        audit.record(actor.subject(), "compliance.legal_hold.placed", "legal_hold:" + hold.holdId(),
                Map.of("customerId", String.valueOf(request.customerId()), "reason", request.reason()));
        return hold;
    }

    @PostMapping("/legal-holds/{id}/release")
    @Transactional
    public Retention.LegalHold releaseHold(@PathVariable UUID id) {
        Actor actor = Actor.current();
        actor.requireOpsAdmin();
        var released = retention.releaseLegalHold(id);
        audit.record(actor.subject(), "compliance.legal_hold.released", "legal_hold:" + id, Map.of());
        return released;
    }

    /** Operator subjects are strings; the compliance tables keep a UUID, derived stably from the subject. */
    static UUID operatorId(Actor actor) {
        try {
            return UUID.fromString(actor.subject());
        } catch (IllegalArgumentException notUuid) {
            return UUID.nameUUIDFromBytes(("operator:" + actor.subject()).getBytes(StandardCharsets.UTF_8));
        }
    }
}
