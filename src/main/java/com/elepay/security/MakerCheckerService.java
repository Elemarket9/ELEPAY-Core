package com.elepay.security;

import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.elepay.common.OpsQueue;
import com.elepay.identity.KillSwitchService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * Mandatory Maker-Checker Dual Control Service (Dead-End Gate 2).
 *
 * <p>No single ops/admin user can approve large payouts, override escrow/reserve holds,
 * force settlement releases, change settlement rules, or unfreeze global kill switches alone.
 * A single stolen admin account can only propose — never execute. Self-approval throws
 * {@code 403 Forbidden} ({@code maker_checker_self_approval}) and records an
 * {@link AdminAnomalyDetector.AnomalyType#SELF_APPROVAL} audit event.
 */
@Service
public class MakerCheckerService {
    public static final Set<String> ACTION_TYPES = Set.of(
            "LARGE_PAYOUT",
            "ESCROW_RELEASE",
            "FORCE_SETTLEMENT",
            "DISPUTE_RESOLUTION",
            "SETTLEMENT_RULE_CHANGE",
            "FEE_SCHEDULE_CHANGE",
            "DESTINATION_OPS_VERIFY",
            "KILL_SWITCH_CHANGE",
            "VELOCITY_CEILING_CHANGE",
            "PHONE_CHANGE",
            "CUSTODIAN_CONFIG",
            "OPERATING_ACCOUNT_REGISTER",
            "MODULE_ENABLE",
            "MERCHANT_UNFREEZE",
            "REVENUE_SWEEP",
            "KYC_TIER_CHANGE",
            "PLATFORM_SETTING_CHANGE",
            "PAYMENT_ROUTE_CHANGE",
            "FRAUD_MODEL_CHANGE",
            com.elepay.identity.DualControlGate.STAFF_ROLE_GRANT,
            com.elepay.identity.DualControlGate.SECURITY_KEY_RESET
    );

    /** Actions whose payload names the account they change; that account's holder can never approve them. */
    static final Set<String> ACCOUNT_ACTIONS = Set.of(
            com.elepay.identity.DualControlGate.STAFF_ROLE_GRANT,
            com.elepay.identity.DualControlGate.SECURITY_KEY_RESET);

    private final JdbcClient db;
    private final Audit audit;
    private final OpsQueue ops;
    private final ObjectMapper json;
    private final KillSwitchService killSwitchService;
    private final java.util.List<ApprovedActionHandler> handlers;
    private final AdminAnomalyDetector anomalyDetector;
    private final TransactionTemplate requiresNewTx;
    private final int proposalTtlHours;
    private final String trustedProxies;

    public MakerCheckerService(
            JdbcClient db,
            Audit audit,
            OpsQueue ops,
            ObjectMapper json,
            KillSwitchService killSwitchService,
            java.util.List<ApprovedActionHandler> handlers
    ) {
        this(db, audit, ops, json, killSwitchService, handlers, null,
                24, "", "22:00", "05:30", 10, 5, 900.0, 50.0, 100);
    }

    @Autowired
    public MakerCheckerService(
            JdbcClient db,
            Audit audit,
            OpsQueue ops,
            ObjectMapper json,
            @Autowired(required = false) KillSwitchService killSwitchService,
            @Autowired(required = false) java.util.List<ApprovedActionHandler> handlers,
            @Autowired(required = false) PlatformTransactionManager txManager,
            @org.springframework.beans.factory.annotation.Value("${elepay.security.maker-checker.proposal-ttl-hours:24}") int proposalTtlHours,
            @org.springframework.beans.factory.annotation.Value("${elepay.security.trusted-proxies:}") String trustedProxies,
            @org.springframework.beans.factory.annotation.Value("${elepay.security.anomaly.off-hours-start:22:00}") String offHoursStart,
            @org.springframework.beans.factory.annotation.Value("${elepay.security.anomaly.off-hours-end:05:30}") String offHoursEnd,
            @org.springframework.beans.factory.annotation.Value("${elepay.security.anomaly.bulk-enumeration-threshold:10}") int bulkEnumerationThreshold,
            @org.springframework.beans.factory.annotation.Value("${elepay.security.anomaly.bulk-enumeration-window-minutes:5}") int bulkEnumerationWindowMinutes,
            @org.springframework.beans.factory.annotation.Value("${elepay.security.anomaly.max-travel-speed-kmh:900.0}") double maxTravelSpeedKmH,
            @org.springframework.beans.factory.annotation.Value("${elepay.security.anomaly.instant-travel-distance-km:50.0}") double instantTravelDistanceKm,
            @org.springframework.beans.factory.annotation.Value("${elepay.security.anomaly.max-history-size:100}") int maxHistorySize
    ) {
        this.db = db;
        this.audit = audit;
        this.ops = ops;
        this.json = json;
        this.killSwitchService = killSwitchService;
        this.handlers = handlers == null ? java.util.List.of() : handlers;
        this.proposalTtlHours = Math.max(1, proposalTtlHours);
        this.trustedProxies = trustedProxies == null ? "" : trustedProxies;
        this.anomalyDetector = new AdminAnomalyDetector(
                db,
                parseLocalTime(offHoursStart, java.time.LocalTime.of(22, 0)),
                parseLocalTime(offHoursEnd, java.time.LocalTime.of(5, 30)),
                bulkEnumerationThreshold,
                java.time.Duration.ofMinutes(Math.max(1, bulkEnumerationWindowMinutes)),
                maxTravelSpeedKmH,
                instantTravelDistanceKm,
                maxHistorySize);
        if (txManager != null) {
            TransactionTemplate template = new TransactionTemplate(txManager);
            template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            this.requiresNewTx = template;
        } else {
            this.requiresNewTx = null;
        }
    }

    private static java.time.LocalTime parseLocalTime(String raw, java.time.LocalTime fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return java.time.LocalTime.parse(raw.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    public record Proposal(
            UUID id,
            String actionType,
            String resourceType,
            String resourceId,
            UUID merchantId,
            Map<String, Object> payload,
            String reason,
            String status,
            String proposedBy,
            OffsetDateTime proposedAt,
            String reviewedBy,
            OffsetDateTime reviewedAt,
            String reviewNote,
            OffsetDateTime expiresAt
    ) {}

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public Proposal propose(
            String actionType,
            String resourceType,
            String resourceId,
            UUID merchantId,
            Map<String, Object> payload,
            String reason,
            String proposerSubject
    ) {
        if (actionType == null || !ACTION_TYPES.contains(actionType.toUpperCase(Locale.ROOT))) {
            throw ApiException.badRequest("invalid_action_type", "Valid action types: " + ACTION_TYPES);
        }
        if (proposerSubject == null || proposerSubject.isBlank()) {
            throw ApiException.badRequest("missing_proposer", "Proposer subject is required");
        }
        String normalizedType = actionType.toUpperCase(Locale.ROOT);
        Map<String, Object> rawPayload = payload != null ? payload : Map.of();
        validateProposalPayload(normalizedType, resourceId, merchantId, rawPayload);
        validateKillSwitchProposal(normalizedType, rawPayload);
        Map<String, Object> enrichedPayload = new LinkedHashMap<>(rawPayload);
        enrichWithProposerIdentity(normalizedType, proposerSubject, enrichedPayload);
        UUID id = UUID.randomUUID();
        String payloadJson = json.writeValueAsString(enrichedPayload);

        db.sql("""
                INSERT INTO maker_checker_proposal (
                    id, action_type, resource_type, resource_id, merchant_id,
                    payload, reason, status, proposed_by, proposed_at, expires_at
                ) VALUES (
                    :id, :action, :rt, :rid, :mid,
                    CAST(:payload AS jsonb), :reason, 'PENDING', :by, now(), now() + make_interval(hours => :ttlHours)
                )""")
                .param("id", id)
                .param("action", normalizedType)
                .param("rt", resourceType != null ? resourceType : "resource")
                .param("rid", resourceId != null ? resourceId : id.toString())
                .param("mid", merchantId)
                .param("payload", payloadJson)
                .param("reason", reason)
                .param("by", proposerSubject)
                .param("ttlHours", proposalTtlHours)
                .update();

        if (audit != null) {
            audit.record(proposerSubject, "maker_checker.proposed",
                    normalizedType + ":" + resourceId,
                    Map.of("proposalId", id.toString(), "actionType", normalizedType,
                            "resourceType", String.valueOf(resourceType), "resourceId", String.valueOf(resourceId)));
        }

        return getProposal(id);
    }

    @Transactional
    public Proposal approve(UUID proposalId, String approverSubject, String note) {
        Proposal existing = lockProposal(proposalId);
        if (!"PENDING".equals(existing.status())) {
            throw ApiException.conflict("proposal_not_pending",
                    "Maker-checker proposal is already in terminal state: " + existing.status());
        }
        if (existing.expiresAt() != null && existing.expiresAt().isBefore(OffsetDateTime.now())) {
            db.sql("UPDATE maker_checker_proposal SET status = 'EXPIRED' WHERE id = :id")
                    .param("id", proposalId).update();
            throw ApiException.conflict("proposal_expired", "Maker-checker proposal has expired");
        }

        // Core Invariant: canonical proposer identities must be disjoint from canonical approver identities
        // across issuers (e.g. OIDC RS256 sub=UUID + email vs NativeAuth HS256 sub=email) and case/whitespace.
        Set<String> proposerIds = extractProposerIdentities(existing);
        Set<String> approverIds = currentActorIdentityTokens(approverSubject);
        if (identitiesOverlap(proposerIds, approverIds)) {
            runInNewTransaction(() -> recordSelfApprovalAttempt(proposalId, existing, approverSubject));
            throw new ApiException(HttpStatus.FORBIDDEN,
                    "maker_checker_self_approval",
                    "Dual control violation: Maker (" + existing.proposedBy() + ") cannot approve their own proposal");
        }

        refuseGrantConflicts(proposalId, existing, approverSubject, proposerIds, approverIds);

        db.sql("""
                UPDATE maker_checker_proposal
                SET status = 'APPROVED',
                    reviewed_by = :by,
                    reviewed_at = now(),
                    review_note = :note,
                    executed_at = now()
                WHERE id = :id""")
                .param("by", approverSubject)
                .param("note", note)
                .param("id", proposalId)
                .update();

        Proposal approved = getProposal(proposalId);
        for (ApprovedActionHandler handler : handlers) {
            if (handler.supports(approved.actionType())) handler.execute(approved);
        }

        // Execute kill-switch mutation inside the transaction so validation or custody failures roll back
        // the APPROVED status cleanly. KillSwitchService itself defers Redis unfreeze/enable writes until afterCommit.
        applyKillSwitchMutation(approved, approverSubject);

        if (audit != null) {
            audit.record(approverSubject, "maker_checker.approved",
                    "proposal:" + proposalId,
                    Map.of("actionType", existing.actionType(),
                            "maker", existing.proposedBy(),
                            "checker", approverSubject));
        }

        return getProposal(proposalId);
    }

    /**
     * Identity strings are not enough: the two people are resolved to their accounts and checked against the staff
     * role grant record. Refused when it is the same account, when the checker granted (or approved the grant of)
     * the maker's current role, when either role is still in its cooling period, or when the checker is the
     * account the request changes.
     */
    private void refuseGrantConflicts(UUID proposalId, Proposal existing, String approverSubject,
                                      Set<String> proposerIds, Set<String> approverIds) {
        if (staffGrants == null) return;
        Set<UUID> makerAccounts = staffGrants.accountsFor(proposerIds);
        Set<UUID> checkerAccounts = staffGrants.accountsFor(approverIds);
        Optional<com.elepay.identity.StaffRoleGrants.Conflict> conflict = Optional.empty();
        if (ACCOUNT_ACTIONS.contains(existing.actionType()) && existing.payload() != null) {
            String target = String.valueOf(existing.payload().get("accountId"));
            if (checkerAccounts.stream().anyMatch(a -> a.toString().equalsIgnoreCase(target))
                    || approverIds.contains(String.valueOf(existing.payload().get("email")).toLowerCase(Locale.ROOT))) {
                conflict = Optional.of(new com.elepay.identity.StaffRoleGrants.Conflict("maker_checker_self_approval",
                        "Dual control violation: you cannot approve a change to your own account"));
            }
        }
        if (conflict.isEmpty()) conflict = staffGrants.approvalConflict(makerAccounts, checkerAccounts);
        if (conflict.isEmpty()) return;
        var c = conflict.get();
        runInNewTransaction(() -> {
            if ("maker_checker_self_approval".equals(c.code())) {
                recordSelfApprovalAttempt(proposalId, existing, approverSubject);
            } else if (audit != null) {
                audit.record(approverSubject, "maker_checker.grant_conflict_blocked", "proposal:" + proposalId,
                        Map.of("actionType", existing.actionType(), "code", c.code(), "maker", existing.proposedBy()));
            }
        });
        throw new ApiException(HttpStatus.FORBIDDEN, c.code(), c.message());
    }

    private com.elepay.identity.StaffRoleGrants staffGrants;

    @Autowired(required = false)
    void setStaffGrants(com.elepay.identity.StaffRoleGrants staffGrants) {
        this.staffGrants = staffGrants;
    }

    private void validateKillSwitchProposal(String actionType, Map<String, Object> payload) {
        if (killSwitchService == null || payload == null) return;
        if ("MODULE_ENABLE".equals(actionType)) {
            requireModuleCanBeEnabled(String.valueOf(payload.get("module")));
        } else if ("KILL_SWITCH_CHANGE".equals(actionType)) {
            Object target = payload.get("target");
            Object frozenObj = payload.get("frozen");
            boolean frozen = frozenObj instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(frozenObj));
            if ("module".equalsIgnoreCase(String.valueOf(target)) && !frozen) {
                requireModuleCanBeEnabled(String.valueOf(payload.get("module")));
            }
        }
    }

    private void requireModuleCanBeEnabled(String moduleKey) {
        if (killSwitchService == null) return;
        if (killSwitchService.isLockedOffByCustody(moduleKey)) {
            throw ApiException.conflict(com.elepay.common.PaymentCustody.ERROR_CODE,
                    "Module '" + moduleKey + "' moves or holds customer funds and cannot be enabled in a non-custodial deployment");
        }
        if (!killSwitchService.isModuleLoadedForKillSwitch(moduleKey)) {
            throw ApiException.conflict("module_not_loaded",
                    "Module '" + moduleKey + "' is not loaded in this deployment's application context and cannot be enabled at runtime");
        }
    }

    private void applyKillSwitchMutation(Proposal approved, String approverSubject) {
        if (killSwitchService == null) return;
        if ("KILL_SWITCH_CHANGE".equals(approved.actionType())) {
            Object target = approved.payload().get("target");
            Object frozenObj = approved.payload().get("frozen");
            boolean frozen = frozenObj instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(frozenObj));
            if ("global".equalsIgnoreCase(String.valueOf(target))) {
                killSwitchService.setGlobalFrozen(frozen, approved.reason(), approverSubject);
            } else if ("merchant".equalsIgnoreCase(String.valueOf(target)) && approved.merchantId() != null) {
                killSwitchService.setMerchantFrozen(approved.merchantId(), frozen, approved.reason(), approverSubject);
            } else if ("module".equalsIgnoreCase(String.valueOf(target))) {
                String moduleKey = String.valueOf(approved.payload().get("module"));
                if (!frozen) {
                    requireModuleCanBeEnabled(moduleKey);
                }
                killSwitchService.setModuleEnabled(moduleKey, !frozen,
                        approved.reason(), approverSubject);
            }
        } else if ("MERCHANT_UNFREEZE".equals(approved.actionType()) && approved.merchantId() != null) {
            killSwitchService.setMerchantFrozen(approved.merchantId(), false, approved.reason(), approverSubject);
        } else if ("MODULE_ENABLE".equals(approved.actionType())) {
            String moduleKey = String.valueOf(approved.payload().get("module"));
            requireModuleCanBeEnabled(moduleKey);
            killSwitchService.setModuleEnabled(moduleKey, true,
                    approved.reason(), approverSubject);
        }
    }

    static void validateProposalPayload(String actionType, String resourceId, UUID merchantId, Map<String, Object> payload) {
        switch (actionType) {
            case "KILL_SWITCH_CHANGE" -> {
                Object targetObj = payload.get("target");
                String target = targetObj == null ? "" : String.valueOf(targetObj).trim();
                if (!Set.of("global", "merchant", "module").contains(target.toLowerCase(Locale.ROOT))) {
                    throw ApiException.badRequest("invalid_proposal_payload", "KILL_SWITCH_CHANGE requires payload.target in {global, merchant, module}");
                }
                if (!(payload.get("frozen") instanceof Boolean)) {
                    throw ApiException.badRequest("invalid_proposal_payload", "KILL_SWITCH_CHANGE requires boolean payload.frozen");
                }
                if ("merchant".equalsIgnoreCase(target) && merchantId == null) {
                    throw ApiException.badRequest("invalid_proposal_payload", "KILL_SWITCH_CHANGE target=merchant requires merchantId");
                }
                if ("module".equalsIgnoreCase(target)) {
                    Object mod = payload.get("module");
                    if (mod == null || String.valueOf(mod).isBlank()) {
                        throw ApiException.badRequest("invalid_proposal_payload", "KILL_SWITCH_CHANGE target=module requires non-blank payload.module");
                    }
                }
            }
            case "MODULE_ENABLE" -> {
                Object mod = payload.get("module");
                if (mod == null || String.valueOf(mod).isBlank()) {
                    throw ApiException.badRequest("invalid_proposal_payload", "MODULE_ENABLE requires non-blank payload.module");
                }
            }
            case "MERCHANT_UNFREEZE" -> {
                if (merchantId == null) {
                    throw ApiException.badRequest("invalid_proposal_payload", "MERCHANT_UNFREEZE requires merchantId");
                }
            }
            case "ESCROW_RELEASE" -> {
                if (merchantId == null) {
                    throw ApiException.badRequest("invalid_proposal_payload", "ESCROW_RELEASE requires merchantId");
                }
                Object ref = payload.get("reference");
                if (ref == null || String.valueOf(ref).isBlank() || "null".equalsIgnoreCase(String.valueOf(ref).trim())) {
                    throw ApiException.badRequest("invalid_proposal_payload", "ESCROW_RELEASE requires non-blank payload.reference");
                }
                if (parseWholeNonNegativeInt(payload.get("line")) == null) {
                    throw ApiException.badRequest("invalid_proposal_payload", "ESCROW_RELEASE requires non-negative integer payload.line");
                }
                Long amt = parseWholePositiveLong(payload.get("amount"));
                if (amt == null || amt <= 0) {
                    throw ApiException.badRequest("invalid_proposal_payload", "ESCROW_RELEASE requires positive integer payload.amount");
                }
            }
            default -> {
                if ((resourceId == null || resourceId.isBlank()) && payload.isEmpty()) {
                    throw ApiException.badRequest("invalid_proposal_payload", actionType + " requires a resourceId or non-empty payload");
                }
            }
        }
    }

    private static Integer parseWholeNonNegativeInt(Object value) {
        Long whole = parseWholeLong(value);
        if (whole == null || whole < 0 || whole > Integer.MAX_VALUE) {
            return null;
        }
        return whole.intValue();
    }

    private static Long parseWholePositiveLong(Object value) {
        Long whole = parseWholeLong(value);
        return (whole != null && whole > 0) ? whole : null;
    }

    private static Long parseWholeLong(Object value) {
        if (value == null) return null;
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            return ((Number) value).longValue();
        }
        if (value instanceof java.math.BigInteger bi) {
            try {
                return bi.longValueExact();
            } catch (ArithmeticException e) {
                return null;
            }
        }
        if (value instanceof java.math.BigDecimal bd) {
            try {
                return bd.longValueExact();
            } catch (ArithmeticException e) {
                return null;
            }
        }
        if (value instanceof Float || value instanceof Double) {
            double d = ((Number) value).doubleValue();
            if (!Double.isFinite(d)) return null;
            try {
                return java.math.BigDecimal.valueOf(d).longValueExact();
            } catch (ArithmeticException e) {
                return null;
            }
        }
        if (value instanceof Number n) {
            try {
                return new java.math.BigDecimal(n.toString()).longValueExact();
            } catch (RuntimeException e) {
                return null;
            }
        }
        if (value instanceof String s) {
            String trimmed = s.trim();
            if (trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed)) return null;
            try {
                return Long.parseLong(trimmed);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    @Transactional
    public Proposal reject(UUID proposalId, String reviewerSubject, String note) {
        Proposal existing = lockProposal(proposalId);
        if (!"PENDING".equals(existing.status())) {
            throw ApiException.conflict("proposal_not_pending",
                    "Maker-checker proposal is already in terminal state: " + existing.status());
        }
        db.sql("""
                UPDATE maker_checker_proposal
                SET status = 'REJECTED',
                    reviewed_by = :by,
                    reviewed_at = now(),
                    review_note = :note
                WHERE id = :id""")
                .param("by", reviewerSubject)
                .param("note", note)
                .param("id", proposalId)
                .update();

        if (audit != null) {
            audit.record(reviewerSubject, "maker_checker.rejected",
                    "proposal:" + proposalId,
                    Map.of("actionType", existing.actionType(), "maker", existing.proposedBy()));
        }
        return getProposal(proposalId);
    }

    public Proposal getProposal(UUID id) {
        return db.sql("""
                SELECT id, action_type, resource_type, resource_id, merchant_id,
                       payload::text, reason, status, proposed_by, proposed_at,
                       reviewed_by, reviewed_at, review_note, expires_at
                FROM maker_checker_proposal WHERE id = :id""")
                .param("id", id)
                .query(this::mapProposal)
                .optional()
                .orElseThrow(() -> ApiException.notFound("Maker-checker proposal not found: " + id));
    }

    public List<Proposal> listProposals(String status) {
        boolean filter = status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status);
        String sql = """
                SELECT id, action_type, resource_type, resource_id, merchant_id,
                       payload::text, reason, status, proposed_by, proposed_at,
                       reviewed_by, reviewed_at, review_note, expires_at
                FROM maker_checker_proposal"""
                + (filter ? " WHERE status = :st" : "")
                + " ORDER BY proposed_at DESC LIMIT 200";
        var client = db.sql(sql);
        if (filter) client = client.param("st", status.toUpperCase(Locale.ROOT));
        return client.query(this::mapProposal).list();
    }

    private Proposal lockProposal(UUID id) {
        return db.sql("""
                SELECT id, action_type, resource_type, resource_id, merchant_id,
                       payload::text, reason, status, proposed_by, proposed_at,
                       reviewed_by, reviewed_at, review_note, expires_at
                FROM maker_checker_proposal WHERE id = :id FOR UPDATE""")
                .param("id", id)
                .query(this::mapProposal)
                .optional()
                .orElseThrow(() -> ApiException.notFound("Maker-checker proposal not found: " + id));
    }

    @SuppressWarnings("unchecked")
    private Proposal mapProposal(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        String rawPayload = rs.getString(6);
        Map<String, Object> payloadMap = (rawPayload == null || rawPayload.isBlank())
                ? Map.of()
                : json.readValue(rawPayload, Map.class);
        return new Proposal(
                rs.getObject(1, UUID.class),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getObject(5, UUID.class),
                payloadMap,
                rs.getString(7),
                rs.getString(8),
                rs.getString(9),
                rs.getObject(10, OffsetDateTime.class),
                rs.getString(11),
                rs.getObject(12, OffsetDateTime.class),
                rs.getString(13),
                rs.getObject(14, OffsetDateTime.class)
        );
    }

    private void runInNewTransaction(Runnable action) {
        if (requiresNewTx != null) {
            requiresNewTx.executeWithoutResult(status -> action.run());
        } else {
            action.run();
        }
    }

    private void recordSelfApprovalAttempt(UUID proposalId, Proposal existing, String approverSubject) {
        UUID operatorUuid = toUuid(approverSubject);
        anomalyDetector.detectAnomalies(new AdminAnomalyDetector.AdminActionEvent(
                UUID.randomUUID(),
                operatorUuid,
                "ops_admin",
                "APPROVE_" + existing.actionType(),
                existing.resourceType(),
                existing.resourceId(),
                resolveCurrentClientIp(),
                "MakerCheckerService",
                null,
                null,
                operatorUuid,
                Instant.now()
        ));
        if (audit != null) {
            audit.record(approverSubject, "maker_checker.self_approval_blocked",
                    "proposal:" + proposalId,
                    Map.of("actionType", existing.actionType(), "anomaly", AdminAnomalyDetector.AnomalyType.SELF_APPROVAL.name()));
        }
        if (ops != null) {
            ops.raise("maker_checker_self_approval_attempt", "critical", "proposal:" + proposalId,
                    Map.of("actor", approverSubject, "actionType", existing.actionType()));
        }
    }

    private String resolveCurrentClientIp() {
        var attrs = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        if (attrs instanceof org.springframework.web.context.request.ServletRequestAttributes sra) {
            String resolved = com.elepay.identity.ClientIpResolver.resolve(sra.getRequest(), trustedProxies);
            if (resolved != null && !resolved.isBlank()) {
                return resolved;
            }
        }
        return "internal";
    }

    private static UUID toUuid(String subject) {
        if (subject == null) return UUID.randomUUID();
        try {
            return UUID.fromString(subject);
        } catch (IllegalArgumentException e) {
            return UUID.nameUUIDFromBytes(subject.getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * Records the proposer's canonical identity identifiers (subject + active JWT {@code sub},
     * {@code email}, {@code preferred_username}, {@code uid}) on the proposal payload, overwriting
     * any caller-supplied metadata keys so dual-control checks cannot be bypassed across issuers.
     */
    private static void enrichWithProposerIdentity(
            String normalizedType,
            String proposerSubject,
            Map<String, Object> payload
    ) {
        payload.remove("_proposerIdentities");
        payload.remove("_proposerEmail");
        payload.remove("_proposerUid");
        Set<String> tokens = currentActorIdentityTokens(proposerSubject);
        payload.put("_proposerIdentities", List.copyOf(tokens));
        String jwtEmail = currentJwtClaim("email");
        String jwtUid = currentJwtClaim("uid");
        if (jwtEmail != null) {
            payload.put("_proposerEmail", jwtEmail);
        }
        if (jwtUid != null) {
            payload.put("_proposerUid", jwtUid);
        }
        if ("REVENUE_SWEEP".equals(normalizedType)) {
            if (jwtEmail != null) payload.put("proposedByEmail", jwtEmail);
            if (jwtUid != null) payload.put("proposedByUid", jwtUid);
        } else if ("OPERATING_ACCOUNT_REGISTER".equals(normalizedType)
                || ("CUSTODIAN_CONFIG".equals(normalizedType)
                        && "REGISTER_OPERATING_ACCOUNT".equals(String.valueOf(payload.get("operation"))))) {
            if (jwtEmail != null) payload.put("verifiedByEmail", jwtEmail);
            if (jwtUid != null) payload.put("verifiedByUid", jwtUid);
        }
    }

    public static Set<String> extractProposerIdentities(Proposal proposal) {
        Set<String> tokens = new LinkedHashSet<>();
        if (proposal == null) return tokens;
        addNormalized(tokens, proposal.proposedBy());
        Map<String, Object> payload = proposal.payload();
        if (payload != null) {
            Object rawList = payload.get("_proposerIdentities");
            if (rawList instanceof Collection<?> col) {
                for (Object item : col) {
                    if (item != null) addNormalized(tokens, String.valueOf(item));
                }
            }
            for (String key : List.of("_proposerEmail", "_proposerUid",
                    "proposedByEmail", "proposedByUid", "verifiedByEmail", "verifiedByUid")) {
                Object v = payload.get(key);
                if (v != null) addNormalized(tokens, String.valueOf(v));
            }
        }
        return tokens;
    }

    public static Set<String> currentActorIdentityTokens(String explicitSubject) {
        Set<String> tokens = new LinkedHashSet<>();
        addNormalized(tokens, explicitSubject);
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof JwtAuthenticationToken jwt) {
            var token = jwt.getToken();
            addNormalized(tokens, token.getSubject());
            addNormalized(tokens, token.getClaimAsString("email"));
            addNormalized(tokens, token.getClaimAsString("preferred_username"));
            addNormalized(tokens, token.getClaimAsString("uid"));
        }
        return tokens;
    }

    public static boolean identitiesOverlap(Set<String> a, Set<String> b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return false;
        for (String token : a) {
            if (b.contains(token)) return true;
        }
        return false;
    }

    private static String currentJwtClaim(String claimName) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof JwtAuthenticationToken jwt) {
            String value = jwt.getToken().getClaimAsString(claimName);
            if (value != null && !value.isBlank()) {
                return value.trim().toLowerCase(Locale.ROOT);
            }
        }
        return null;
    }

    private static void addNormalized(Set<String> out, String value) {
        if (value != null && !value.isBlank()) {
            out.add(value.trim().toLowerCase(Locale.ROOT));
        }
    }
}
