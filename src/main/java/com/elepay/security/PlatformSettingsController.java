package com.elepay.security;

import com.elepay.common.ApiException;
import com.elepay.common.PlatformSettings;
import com.elepay.identity.Actor;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

/**
 * Console view and change requests for business settings. Any operations user can read them; an operations
 * administrator proposes a change and a different one approves it in the maker-checker queue.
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

    record SettingView(PlatformSettings.View setting, PendingChange pending) {}

    record PendingChange(String proposalId, String value, String proposedBy, String reason, String proposedAt) {}

    record ChangeRequest(@NotBlank @Size(max = 2000) String value, @NotBlank @Size(max = 500) String reason) {}

    @GetMapping
    List<SettingView> listSettings() {
        Actor.current().requireOps();
        Map<String, PendingChange> pending = pending();
        return settings.list().stream().map(v -> new SettingView(v, pending.get(v.key()))).toList();
    }

    @GetMapping("/{key}/history")
    List<PlatformSettings.HistoryEntry> settingHistory(@PathVariable String key) {
        Actor.current().requireOps();
        return settings.history(key);
    }

    /** Validates now, so the checker only ever sees values that would be accepted. */
    @PostMapping("/{key}/changes")
    Map<String, Object> proposeSettingChange(@PathVariable String key, @Valid @RequestBody ChangeRequest request) {
        Actor actor = Actor.current();
        actor.requireOpsAdmin();
        var definition = settings.definition(key);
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
