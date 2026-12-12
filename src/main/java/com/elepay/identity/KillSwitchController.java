package com.elepay.identity;

import com.elepay.common.ApiException;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

/**
 * Stage 1 Kill-Switch Operations & Admin Endpoints.
 *
 * <p>Exposes:
 * <ul>
 *   <li>{@code POST /admin/kill-switch/global} and {@code POST /v1/ops/kill-switch/global}</li>
 *   <li>{@code POST /admin/kill-switch/merchants/{merchantId}} and {@code POST /v1/ops/kill-switch/merchants/{merchantId}}</li>
 *   <li>{@code POST /admin/kill-switch/modules/{moduleKey}} and {@code POST /v1/ops/kill-switch/modules/{moduleKey}}</li>
 *   <li>{@code POST /admin/kill-switch/api-keys/{keyId}} and {@code POST /v1/ops/kill-switch/api-keys/{keyId}}</li>
 *   <li>{@code GET /admin/kill-switch/status} and {@code GET /v1/ops/kill-switches}</li>
 * </ul>
 */
@RestController
public class KillSwitchController {
    private final KillSwitchService killSwitchService;
    private final ApiKeys apiKeys;
    private final JdbcClient db;
    private final ObjectMapper json;
    private final boolean dualControl;
    private final int proposalTtlHours;

    public KillSwitchController(KillSwitchService killSwitchService, ApiKeys apiKeys, JdbcClient db,
                                boolean dualControl) {
        this(killSwitchService, apiKeys, db, new ObjectMapper(), dualControl, 24);
    }

    public KillSwitchController(KillSwitchService killSwitchService, ApiKeys apiKeys, JdbcClient db,
                                ObjectMapper json, boolean dualControl) {
        this(killSwitchService, apiKeys, db, json, dualControl, 24);
    }

    @Autowired
    public KillSwitchController(KillSwitchService killSwitchService, ApiKeys apiKeys, JdbcClient db,
                                ObjectMapper json,
                                @Value("${elepay.security.dual-control.enforced:true}") boolean dualControl,
                                @Value("${elepay.security.maker-checker.proposal-ttl-hours:24}") int proposalTtlHours) {
        this.killSwitchService = killSwitchService;
        this.apiKeys = apiKeys;
        this.db = db;
        this.json = json != null ? json : new ObjectMapper();
        this.dualControl = dualControl;
        this.proposalTtlHours = Math.max(1, proposalTtlHours);
    }

    public record GlobalKillSwitchRequest(
            Boolean active,
            Boolean frozen,
            Boolean enabled,
            String reason,
            String proposedBy,
            String approvedBy
    ) {
        public boolean isFreezeAction() {
            if (frozen != null) return frozen;
            if (active != null) return active;
            if (enabled != null) return enabled;
            return true;
        }
    }

    public record MerchantKillSwitchRequest(
            Boolean active,
            Boolean frozen,
            Boolean enabled,
            String reason
    ) {
        public boolean isFreezeAction() {
            if (frozen != null) return frozen;
            if (active != null) return active;
            if (enabled != null) return enabled;
            return true;
        }
    }

    public record ModuleKillSwitchRequest(
            Boolean enabled,
            Boolean active,
            String reason
    ) {
        public boolean isEnabledAction() {
            if (enabled != null) return enabled;
            if (active != null) return active;
            return false;
        }
    }

    @GetMapping({"/admin/kill-switch/status", "/v1/ops/kill-switches", "/v1/ops/kill-switch/status"})
    public KillSwitchService.KillSwitchStatus status() {
        Actor.current().requireOps();
        return killSwitchService.status();
    }

    @PostMapping({"/admin/kill-switch/global", "/v1/ops/kill-switch/global", "/v1/ops/kill-switches/payouts/freeze"})
    public Map<String, Object> toggleGlobal(@RequestBody(required = false) GlobalKillSwitchRequest request) {
        Actor actor = Actor.current();
        actor.requireFreezeRisk();
        boolean freeze = request == null || request.isFreezeAction();
        String reason = (request != null && request.reason() != null)
                ? request.reason()
                : (freeze ? "Emergency global payout freeze" : "Global payout unfreeze");

        if (!freeze) {
            actor.requireOpsAdmin();
            String freezer = killSwitchService.globalFrozenBy();
            if (dualControl) {
                propose("KILL_SWITCH_CHANGE", "kill_switch", "global", null,
                        Map.of("target", "global", "frozen", false), reason, actor.subject());
            }
            if (freezer != null && freezer.trim().equalsIgnoreCase(actor.subject().trim())) {
                throw new ApiException(org.springframework.http.HttpStatus.FORBIDDEN,
                        "maker_checker_self_approval",
                        "Dual control violation: the operator who froze payouts cannot unfreeze them");
            }
        }

        killSwitchService.setGlobalFrozen(freeze, reason, actor.subject());
        return Map.of(
                "globalFrozen", killSwitchService.isGlobalFrozen(),
                "status", freeze ? "FROZEN" : "ACTIVE",
                "reason", reason
        );
    }

    @PostMapping({"/admin/kill-switch/merchants/{merchantId}", "/v1/ops/kill-switch/merchants/{merchantId}"})
    public Map<String, Object> toggleMerchant(
            @PathVariable UUID merchantId,
            @RequestBody(required = false) MerchantKillSwitchRequest request
    ) {
        Actor actor = Actor.current();
        actor.requireFreezeRisk();
        boolean freeze = request == null || request.isFreezeAction();
        String reason = (request != null && request.reason() != null)
                ? request.reason()
                : (freeze ? "Merchant emergency payout freeze" : "Merchant payout unfreeze");
        if (!freeze) {
            actor.requireOpsAdmin();
            if (dualControl) {
                propose("MERCHANT_UNFREEZE", "merchant", merchantId.toString(), merchantId,
                        Map.of("merchantId", merchantId.toString(), "frozen", false), reason, actor.subject());
            }
            String freezer = killSwitchService.merchantFrozenBy(merchantId);
            if (freezer != null && freezer.trim().equalsIgnoreCase(actor.subject().trim())) {
                throw new ApiException(org.springframework.http.HttpStatus.FORBIDDEN,
                        "maker_checker_self_approval",
                        "Dual control violation: the operator who froze this merchant cannot unfreeze it");
            }
        }
        killSwitchService.setMerchantFrozen(merchantId, freeze, reason, actor.subject());
        return Map.of(
                "merchantId", merchantId,
                "payoutsFrozen", killSwitchService.isMerchantFrozen(merchantId),
                "status", freeze ? "FROZEN" : "ACTIVE",
                "reason", reason
        );
    }

    @PostMapping({"/admin/kill-switch/modules/{moduleKey}", "/v1/ops/kill-switch/modules/{moduleKey}"})
    public Map<String, Object> toggleModule(
            @PathVariable String moduleKey,
            @RequestBody(required = false) ModuleKillSwitchRequest request
    ) {
        Actor actor = Actor.current();
        actor.requireFreezeRisk();
        boolean enabled = request != null && request.isEnabledAction();
        String reason = (request != null && request.reason() != null)
                ? request.reason()
                : (enabled ? "Module enabled" : "Module disabled by kill switch");
        if (enabled) {
            // Re-enabling a killed module is an ops_admin action regardless of dual-control mode,
            // matching global/merchant unfreeze.
            actor.requireOpsAdmin();
            // Refuse before any dual-control proposal is recorded: it could never be applied.
            if (killSwitchService.isLockedOffByCustody(moduleKey)) {
                throw ApiException.conflict(com.elepay.common.PaymentCustody.ERROR_CODE,
                        "Module '" + moduleKey + "' moves or holds customer funds and cannot be enabled in a "
                                + "non-custodial deployment");
            }
            if (!killSwitchService.isModuleLoadedForKillSwitch(moduleKey)) {
                throw ApiException.conflict("module_not_loaded",
                        "Module '" + moduleKey + "' is not loaded in this deployment's application context and cannot be enabled at runtime");
            }
            String disabler = killSwitchService.moduleDisabledBy(moduleKey);
            if (disabler != null && disabler.trim().equalsIgnoreCase(actor.subject().trim())) {
                throw new ApiException(org.springframework.http.HttpStatus.FORBIDDEN,
                        "maker_checker_self_approval",
                        "Dual control violation: the operator who disabled this module cannot re-enable it");
            }
            if (dualControl) {
                propose("MODULE_ENABLE", "module", moduleKey, null,
                        Map.of("target", "module", "module", moduleKey, "frozen", false),
                        reason, actor.subject());
            }
        }
        killSwitchService.setModuleEnabled(moduleKey, enabled, reason, actor.subject());
        return Map.of(
                "module", moduleKey,
                "enabled", killSwitchService.isModuleEnabled(moduleKey),
                "reason", reason
        );
    }

    public record RevokeApiKeyRequest(Boolean active, String reason) {}

    @PostMapping({"/admin/kill-switch/api-keys/{keyId}", "/v1/ops/kill-switch/api-keys/{keyId}"})
    public Map<String, Object> emergencyRevokeApiKey(
            @PathVariable UUID keyId,
            @RequestBody(required = false) RevokeApiKeyRequest request
    ) {
        Actor actor = Actor.current();
        actor.requireFreezeRisk();
        String reason = (request != null && request.reason() != null && !request.reason().isBlank())
                ? request.reason().strip()
                : "Emergency API key revocation";
        boolean revoked = apiKeys.emergencyRevokeById(keyId, actor.subject(), reason);
        if (!revoked) {
            boolean exists = Boolean.TRUE.equals(db.sql("SELECT EXISTS(SELECT 1 FROM api_credential WHERE id = :id)")
                    .param("id", keyId).query(Boolean.class).single());
            if (!exists) {
                throw ApiException.notFound("API key not found");
            }
            return Map.of(
                    "keyId", keyId,
                    "revoked", false,
                    "status", "ALREADY_REVOKED",
                    "reason", reason
            );
        }
        return Map.of(
                "keyId", keyId,
                "revoked", true,
                "status", "REVOKED",
                "reason", reason
        );
    }

    private void propose(String action, String resourceType, String resourceId, UUID merchantId,
                         Map<String, Object> payload, String reason, String proposer) {
        UUID id = UUID.randomUUID();
        Map<String, Object> enriched = new LinkedHashMap<>(payload != null ? payload : Map.of());
        enrichProposerIdentity(proposer, enriched);
        String payloadJson = json.writeValueAsString(enriched);
        db.sql("""
                INSERT INTO maker_checker_proposal (
                    id, action_type, resource_type, resource_id, merchant_id,
                    payload, reason, status, proposed_by, proposed_at, expires_at)
                VALUES (:id, :action, :rt, :rid, :mid,
                    CAST(:payload AS jsonb), :reason, 'PENDING', :by, now(), now() + make_interval(hours => :ttlHours))""")
                .param("id", id).param("action", action).param("rt", resourceType).param("rid", resourceId)
                .param("mid", merchantId).param("payload", payloadJson).param("reason", reason).param("by", proposer)
                .param("ttlHours", proposalTtlHours)
                .update();
        throw new ApiException(org.springframework.http.HttpStatus.ACCEPTED, "pending_approval",
                "A different operations administrator must approve proposal " + id);
    }

    private static void enrichProposerIdentity(String proposer, Map<String, Object> target) {
        Set<String> tokens = new LinkedHashSet<>();
        if (proposer != null && !proposer.isBlank()) {
            tokens.add(proposer.trim().toLowerCase(Locale.ROOT));
        }
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken jwt) {
            String sub = jwt.getToken().getSubject();
            if (sub != null && !sub.isBlank()) {
                tokens.add(sub.trim().toLowerCase(Locale.ROOT));
            }
            String email = jwt.getToken().getClaimAsString("email");
            if (email != null && !email.isBlank()) {
                String normEmail = email.trim().toLowerCase(Locale.ROOT);
                tokens.add(normEmail);
                target.putIfAbsent("_proposerEmail", normEmail);
            }
            String uid = jwt.getToken().getClaimAsString("uid");
            if (uid != null && !uid.isBlank()) {
                String normUid = uid.trim().toLowerCase(Locale.ROOT);
                tokens.add(normUid);
                target.putIfAbsent("_proposerUid", normUid);
            }
            String preferred = jwt.getToken().getClaimAsString("preferred_username");
            if (preferred != null && !preferred.isBlank()) {
                tokens.add(preferred.trim().toLowerCase(Locale.ROOT));
            }
        }
        if (!tokens.isEmpty()) {
            target.put("_proposerIdentities", new ArrayList<>(tokens));
        }
    }
}
