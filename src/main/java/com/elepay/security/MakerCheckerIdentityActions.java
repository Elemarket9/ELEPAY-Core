package com.elepay.security;

import com.elepay.identity.Actor;
import com.elepay.identity.DualControlGate;
import com.elepay.identity.NativeAuthService;
import com.elepay.identity.SecurityKeyService;
import com.elepay.identity.StaffRoleGrants;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The maker-checker side of identity's sensitive changes: privileged staff role grants and security key resets are
 * held as proposals ({@link DualControlGate}) and applied here once a different person approves them.
 */
@Component
class MakerCheckerIdentityActions implements DualControlGate, ApprovedActionHandler {
    static final Set<String> ACTIONS = Set.of(STAFF_ROLE_GRANT, SECURITY_KEY_RESET);

    /** Lazy: DualControl needs MakerCheckerService, which needs this handler. */
    private final ObjectProvider<DualControl> dualControl;
    private final NativeAuthService accounts;
    private final SecurityKeyService securityKeys;
    private final StaffRoleGrants grants;

    @Autowired
    MakerCheckerIdentityActions(ObjectProvider<DualControl> dualControl, NativeAuthService accounts,
                                @Autowired(required = false) SecurityKeyService securityKeys,
                                StaffRoleGrants grants) {
        this.dualControl = dualControl;
        this.accounts = accounts;
        this.securityKeys = securityKeys;
        this.grants = grants;
    }

    @Override
    public boolean enforced() {
        return dualControl.getObject().enforced();
    }

    @Override
    public void hold(String actionType, String resourceType, String resourceId, Map<String, Object> payload,
                     String reason, Actor actor) {
        dualControl.getObject().hold(actionType, resourceType, resourceId, null, payload, reason, actor);
    }

    @Override
    public boolean supports(String actionType) {
        return ACTIONS.contains(actionType);
    }

    @Override
    public void execute(MakerCheckerService.Proposal proposal) {
        String checker = proposal.reviewedBy();
        UUID checkerAccount = grants.currentCallerAccount(checker).orElse(null);
        Map<String, Object> payload = proposal.payload();
        switch (proposal.actionType()) {
            case STAFF_ROLE_GRANT -> accounts.applyApprovedRoleChange(proposal.id(), payload, proposal.proposedBy(),
                    checker, checkerAccount);
            case SECURITY_KEY_RESET -> {
                if (securityKeys == null) throw new IllegalStateException("Security keys are not available");
                securityKeys.applyApprovedReset(UUID.fromString(String.valueOf(payload.get("accountId"))),
                        String.valueOf(payload.getOrDefault("reason", "admin_reset")), proposal.proposedBy(),
                        checker, checkerAccount);
            }
            default -> throw new IllegalStateException("Unsupported action " + proposal.actionType());
        }
    }
}
