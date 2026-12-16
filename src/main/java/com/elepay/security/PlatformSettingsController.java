package com.elepay.security;

import com.elepay.common.ApiException;
import com.elepay.common.PlatformSettings;
import com.elepay.identity.Actor;
import com.elepay.identity.Duty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

/**
 * Console view and change requests for business settings. The department that owns a setting (or an administrator)
 * proposes a change, and a different person who is an administrator approves it in the maker-checker queue.
 */
@RestController
@RequestMapping("/v1/ops/settings")
class PlatformSettingsController {
    private final PlatformSettings settings;
    private final MakerCheckerService makerChecker;
    private final DualControl dualControl;

    PlatformSettingsController(PlatformSettings settings, MakerCheckerService makerChecker, DualControl dualControl) {
        this.settings = settings;
        this.makerChecker = makerChecker;
        this.dualControl = dualControl;
    }

    record SettingView(PlatformSettings.View setting, PendingChange pending, boolean canPropose) {}

    /** The department that may ask for a change. An area not listed here stays with the administrators. */
    static Duty owner(String area) {
        for (String risk : List.of("Risk", "AML", "KYC", "Name screening", "Record retention", "Compliance", "Wallets", "Agents")) {
            if (area.startsWith(risk)) return Duty.CHANGE_RISK_SETTINGS;
        }
        for (String finance : List.of("Customer fees", "Checkout", "Treasury", "Payouts", "Credit", "Lending", "FX", "Payroll", "Rail routing")) {
            if (area.startsWith(finance)) return Duty.CHANGE_FINANCE_SETTINGS;
        }
        return Duty.ADMINISTER;
    }

    record PendingChange(String proposalId, String value, String proposedBy, String reason, String proposedAt) {}

    record ChangeRequest(@NotBlank @Size(max = 2000) String value, @NotBlank @Size(max = 500) String reason) {}

    @GetMapping
    List<SettingView> listSettings() {
        Actor actor = Actor.current();
        actor.require(Duty.VIEW_BUSINESS);
        Map<String, PendingChange> pending = pending();
        return settings.list().stream()
                .map(v -> new SettingView(v, pending.get(v.key()), actor.can(owner(v.area())))).toList();
    }

    @GetMapping("/{key}/history")
    List<PlatformSettings.HistoryEntry> settingHistory(@PathVariable String key) {
        Actor.current().require(Duty.VIEW_BUSINESS);
        return settings.history(key);
    }

    /** Validates now, so the checker only ever sees values that would be accepted. */
    @PostMapping("/{key}/changes")
    Map<String, Object> proposeSettingChange(@PathVariable String key, @Valid @RequestBody ChangeRequest request) {
        Actor actor = Actor.current();
        actor.requireOps();
        var definition = settings.definition(key);
        actor.require(owner(definition.area()));
        String value = settings.validate(key, request.value());
        if (value.equals(settings.get(definition))) {
            throw ApiException.badRequest("setting_unchanged", "That is already the current value");
        }
        if (pending().containsKey(key)) {
            throw ApiException.conflict("setting_change_pending",
                    "A change to this setting is already awaiting approval; approve or reject it first");
        }
        int version = settings.version(key);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("key", key);
        payload.put("label", definition.label());
        payload.put("from", settings.get(definition));
        payload.put("value", value);
        payload.put("expectedVersion", version);
        // Throws 202 pending_approval when dual control is on (always, outside local test runs).
        dualControl.hold(PlatformSettingChangeHandler.ACTION, "platform_setting", key, null, payload,
                request.reason(), actor);
        var applied = settings.apply(key, value, version, actor.subject(), actor.subject(), null, request.reason());
        return Map.of("status", "applied", "setting", applied);
    }

    private Map<String, PendingChange> pending() {
        Map<String, PendingChange> out = new LinkedHashMap<>();
        for (var p : makerChecker.listProposals("PENDING")) {
            if (!PlatformSettingChangeHandler.ACTION.equals(p.actionType()) || p.payload() == null) continue;
            if (p.expiresAt() != null && p.expiresAt().isBefore(java.time.OffsetDateTime.now())) continue;
            out.putIfAbsent(p.resourceId(), new PendingChange(p.id().toString(), String.valueOf(p.payload().get("value")),
                    p.proposedBy(), p.reason(), String.valueOf(p.proposedAt())));
        }
        return out;
    }
}
