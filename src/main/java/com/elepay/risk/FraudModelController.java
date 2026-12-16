package com.elepay.risk;

import com.elepay.identity.Actor;
import com.elepay.identity.Duty;
import com.elepay.security.ApprovedActionHandler;
import com.elepay.security.DualControl;
import com.elepay.security.MakerCheckerService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.*;

/** The risk team judges payments, trains the model and asks for it to be switched on; an administrator approves that. */
@RestController
@RequestMapping("/v1/ops/fraud")
class FraudModelController {
    static final String ACTION = "FRAUD_MODEL_CHANGE";

    private final FraudModel model;
    private final DualControl dualControl;

    FraudModelController(FraudModel model, DualControl dualControl) {
        this.model = model;
        this.dualControl = dualControl;
    }

    record FraudOverview(FraudModel.Readiness examples, List<FraudModel.ModelView> models) {}

    record Judgement(@NotNull Boolean fraud, @Size(max = 500) String note) {}

    @GetMapping
    FraudOverview fraudOverview() {
        Actor.current().require(Duty.VIEW_RISK);
        return new FraudOverview(model.readiness(), model.models());
    }

    @GetMapping("/reviews")
    List<FraudModel.Review> fraudReviews(@RequestParam(required = false) String reference) {
        Actor.current().require(Duty.VIEW_RISK);
        return reference == null || reference.isBlank() ? model.toReview() : model.find(reference.trim());
    }

    @PostMapping("/reviews/{id}")
    Map<String, String> judgePayment(@PathVariable UUID id, @Valid @RequestBody Judgement request) {
        Actor actor = Actor.current();
        actor.require(Duty.RISK);
        model.judge(id, request.fraud(), request.note(), actor.subject());
        return Map.of("status", "saved");
    }

    @PostMapping("/models")
    FraudModel.ModelView trainFraudModel() {
        Actor actor = Actor.current();
        actor.require(Duty.RISK);
        return model.train(actor.subject());
    }

    @PostMapping("/models/{id}/activate")
    Map<String, String> activateFraudModel(@PathVariable UUID id) {
        Actor actor = Actor.current();
        actor.require(Duty.RISK);
        model.requireUsable(id);
        dualControl.hold(ACTION, "fraud_model", id.toString(), null, Map.of("model", id.toString()), "Switch on this fraud model", actor);
        model.activate(id, actor.subject());
        return Map.of("status", "active");
    }

    /** Switching off needs no second person: it only stops alerts. */
    @PostMapping("/models/switch-off")
    Map<String, String> switchOffFraudModel() {
        Actor actor = Actor.current();
        actor.require(Duty.RISK);
        model.switchOff(actor.subject());
        return Map.of("status", "off");
    }

    @Component
    static class Approved implements ApprovedActionHandler {
        private final FraudModel model;

        Approved(FraudModel model) { this.model = model; }

        @Override
        public boolean supports(String actionType) { return ACTION.equals(actionType); }

        @Override
        public void execute(MakerCheckerService.Proposal proposal) {
            model.activate(UUID.fromString(proposal.resourceId()), proposal.reviewedBy());
        }
    }
}
