package com.elepay.operations;

import com.elepay.common.ApiException;
import com.elepay.identity.Actor;
import com.elepay.identity.Duty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Customer and operations complaints. Coordinates are not collected. */
@RestController
class ComplaintApi {
    private final ConsumerComplaints complaints;
    private final DeviceEvents events;
    private final JdbcClient db;

    private final com.elepay.common.Audit audit;

    ComplaintApi(ConsumerComplaints complaints, DeviceEvents events, JdbcClient db, com.elepay.common.Audit audit) {
        this.audit = audit;
        this.complaints = complaints;
        this.events = events;
        this.db = db;
    }

    record OpenRequest(@NotBlank String type, @NotBlank @Size(max = 2000) String description, UUID customerId) {}

    /** The only moves a customer makes on their own complaint: reopen it, or withdraw it with a reason. */
    static final java.util.Set<String> CUSTOMER_STATUSES = java.util.Set.of("REOPENED", "CLOSED");

    record StatusRequest(@NotBlank String status, @Size(max = 2000) String resolution) {}

    @PostMapping("/v1/complaints")
    public ConsumerComplaints.Complaint open(@Valid @RequestBody OpenRequest request) {
        Actor actor = Actor.current();
        UUID customerId;
        String userId;
        if (actor.isOps()) {
            actor.require(Duty.SUPPORT, Duty.COMPLAINTS, Duty.ONBOARD);
            customerId = request.customerId();
            userId = customerId == null ? actor.subject() : customerId.toString();
        } else {
            actor.requireUser();
            customerId = db.sql("SELECT id FROM customer WHERE subject = :s AND status = 'active'")
                    .param("s", actor.subject()).query(UUID.class).optional()
                    .orElseThrow(() -> ApiException.notFound("Active customer wallet not found"));
            userId = customerId.toString();
        }
        return complaints.open(customerId, userId, request.type(), request.description(), actor.subject());
    }

    @PostMapping("/v1/complaints/{id}/status")
    public ConsumerComplaints.Complaint status(@PathVariable UUID id, @Valid @RequestBody StatusRequest request) {
        Actor actor = Actor.current();
        ConsumerComplaints.requireStatus(request.status());
        if (!actor.isOps()) {
            UUID customerId = db.sql("SELECT customer_id FROM consumer_complaint WHERE id = :id")
                    .param("id", id).query(UUID.class).optional()
                    .orElseThrow(() -> ApiException.notFound("Complaint not found"));
            UUID mine = db.sql("SELECT id FROM customer WHERE subject = :s")
                    .param("s", actor.subject()).query(UUID.class).optional().orElse(null);
            if (mine == null || !mine.equals(customerId)) throw ApiException.forbidden("Complaint not found");
            // A customer may reopen a decided complaint or withdraw their own, never decide it.
            if (!CUSTOMER_STATUSES.contains(request.status())) {
                throw ApiException.forbidden("complaint_decided_by_staff",
                        "Only the complaints team can mark a complaint " + request.status());
            }
            if ("CLOSED".equals(request.status()) && (request.resolution() == null || request.resolution().isBlank())) {
                throw ApiException.badRequest("resolution_required", "Say why you are withdrawing the complaint");
            }
        } else {
            actor.require(Duty.COMPLAINTS);
            if (java.util.Set.of("RESOLVED", "CLOSED").contains(request.status())
                    && (request.resolution() == null || request.resolution().isBlank())) {
                throw ApiException.badRequest("resolution_required", "Say what was decided before closing the complaint");
            }
        }
        var changed = complaints.transition(id, request.status(), request.resolution(), actor.subject());
        audit.record(actor.subject(), "complaint.status_changed", "complaint:" + id,
                Map.of("status", request.status(), "resolution", String.valueOf(request.resolution())));
        return changed;
    }

    record ComplaintRow(UUID id, UUID customerId, String customerName, String type, String description, String status,
                        String resolution, boolean fromDispute, String openedBy, java.time.OffsetDateTime createdAt,
                        java.time.OffsetDateTime statusAt) {}

    /** The complaints queue, oldest first so nobody waits longest unseen. */
    @GetMapping("/v1/ops/complaints")
    public java.util.List<ComplaintRow> complaintQueue(@RequestParam(defaultValue = "true") boolean openOnly) {
        Actor.current().require(Duty.COMPLAINTS, Duty.SUPPORT, Duty.VIEW_RISK);
        return db.sql("""
                SELECT p.id, p.customer_id, c.display_name, p.complaint_type, p.type_description, p.status,
                       p.resolution_description, p.dispute_id IS NOT NULL, p.opened_by, p.created_at, p.status_at
                FROM consumer_complaint p LEFT JOIN customer c ON c.id = p.customer_id
                WHERE NOT :openOnly OR p.status NOT IN ('RESOLVED', 'CLOSED')
                ORDER BY p.status IN ('RESOLVED', 'CLOSED'), p.created_at LIMIT 200""")
                .param("openOnly", openOnly)
                .query((rs, i) -> new ComplaintRow(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getBoolean(8),
                        rs.getString(9), rs.getObject(10, java.time.OffsetDateTime.class),
                        rs.getObject(11, java.time.OffsetDateTime.class))).list();
    }

    @PostMapping("/v1/ops/device-events")
    public DeviceEvents.Event deviceEvent(@RequestBody Map<String, String> body) {
        Actor.current().require(Duty.RUN_PLATFORM, Duty.SUPPORT);
        return events.record(null, body.get("deviceId"), body.get("health"), body.get("status"),
                body.get("description"), null);
    }
}
