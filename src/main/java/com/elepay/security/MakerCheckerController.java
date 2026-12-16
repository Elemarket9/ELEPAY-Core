package com.elepay.security;

import com.elepay.identity.Actor;
import com.elepay.identity.Duty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

/**
 * Operations REST Controller for Mandatory Maker-Checker Dual Control (Dead-End Gate 2).
 */
@RestController
@RequestMapping("/v1/ops/maker-checker")
public class MakerCheckerController {
    private final MakerCheckerService service;

    public MakerCheckerController(MakerCheckerService service) {
        this.service = service;
    }

    public record ProposeRequest(
            @NotBlank String actionType,
            @NotBlank String resourceType,
            @NotBlank String resourceId,
            UUID merchantId,
            Map<String, Object> payload,
            String reason
    ) {}

    public record ReviewRequest(String note) {}

    @PostMapping("/proposals")
    public MakerCheckerService.Proposal propose(@Valid @RequestBody ProposeRequest request) {
        Actor actor = Actor.current();
        requireMakerRole(actor, request.actionType());
        return service.propose(
                request.actionType(),
                request.resourceType(),
                request.resourceId(),
                request.merchantId(),
                request.payload(),
                request.reason(),
                actor.subject()
        );
    }

    private static void requireMakerRole(Actor actor, String rawActionType) {
        String actionType = rawActionType == null ? "" : rawActionType.trim().toUpperCase(java.util.Locale.ROOT);
        switch (actionType) {
            case "REVENUE_SWEEP", "LARGE_PAYOUT", "CUSTODIAN_CONFIG", "OPERATING_ACCOUNT_REGISTER",
                    "VELOCITY_CEILING_CHANGE", "FORCE_SETTLEMENT", "ESCROW_RELEASE",
                    "SETTLEMENT_RULE_CHANGE", "FEE_SCHEDULE_CHANGE" -> actor.requireFinance();
            case "KILL_SWITCH_CHANGE", "MODULE_ENABLE", "MERCHANT_UNFREEZE" -> actor.requireOpsAdmin();
            case "DISPUTE_RESOLUTION" -> actor.require(Duty.RESOLVE_DISPUTES);
            case "DESTINATION_OPS_VERIFY" -> actor.requireOnboarding();
            case "PHONE_CHANGE" -> actor.requireSupport();
            case "PAYMENT_ROUTE_CHANGE" -> actor.require(Duty.CHANGE_ROUTES);
            case "KYC_TIER_CHANGE", "FRAUD_MODEL_CHANGE" -> actor.requireFreezeRisk();
            default -> actor.requireOpsAdmin();
        }
    }

    /** A support supervisor approves support requests; everything else needs an operations administrator. */
    private static boolean mayCheck(Actor actor, MakerCheckerService.Proposal p) {
        return actor.isOpsAdmin() || ("PHONE_CHANGE".equals(p.actionType()) && actor.can(Duty.APPROVE_SUPPORT));
    }

    private static void requireChecker(Actor actor, MakerCheckerService.Proposal p) {
        if (!mayCheck(actor, p)) actor.requireOpsAdmin();
    }

    private static boolean maySee(Actor actor, MakerCheckerService.Proposal p) {
        return actor.can(Duty.VIEW_BUSINESS) || mayCheck(actor, p) || actor.subject().equals(p.proposedBy());
    }

    @GetMapping("/proposals")
    public List<MakerCheckerService.Proposal> list(@RequestParam(required = false) String status) {
        Actor actor = Actor.current();
        actor.requireOps();
        return service.listProposals(status).stream().filter(p -> maySee(actor, p)).toList();
    }

    @GetMapping("/proposals/{id}")
    public MakerCheckerService.Proposal get(@PathVariable UUID id) {
        Actor actor = Actor.current();
        actor.requireOps();
        var proposal = service.getProposal(id);
        if (!maySee(actor, proposal)) throw com.elepay.common.ApiException.forbidden("This request belongs to another department");
        return proposal;
    }

    @PostMapping("/proposals/{id}/approve")
    public MakerCheckerService.Proposal approve(
            @PathVariable UUID id,
            @RequestBody(required = false) ReviewRequest request
    ) {
        Actor actor = Actor.current();
        requireChecker(actor, service.getProposal(id));
        return service.approve(id, actor.subject(), request != null ? request.note() : null);
    }

    @PostMapping("/proposals/{id}/reject")
    public MakerCheckerService.Proposal reject(
            @PathVariable UUID id,
            @RequestBody(required = false) ReviewRequest request
    ) {
        Actor actor = Actor.current();
        requireChecker(actor, service.getProposal(id));
        return service.reject(id, actor.subject(), request != null ? request.note() : null);
    }
}
