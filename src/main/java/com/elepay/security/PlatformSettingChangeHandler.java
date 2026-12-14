package com.elepay.security;

import com.elepay.common.ApiException;
import com.elepay.common.PlatformSettings;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Applies an approved {@code PLATFORM_SETTING_CHANGE}: the checker's approval is what makes a new value live. */
@Component
class PlatformSettingChangeHandler implements ApprovedActionHandler {
    static final String ACTION = "PLATFORM_SETTING_CHANGE";

    private final PlatformSettings settings;

    PlatformSettingChangeHandler(PlatformSettings settings) {
        this.settings = settings;
    }

    @Override
    public boolean supports(String actionType) {
        return ACTION.equals(actionType);
    }

    @Override
    public void execute(MakerCheckerService.Proposal proposal) {
        Map<String, Object> p = proposal.payload();
        if (p == null || p.get("key") == null || p.get("value") == null || p.get("expectedVersion") == null) {
            throw ApiException.badRequest("invalid_proposal_payload", ACTION + " needs key, value and expectedVersion");
        }
        int expected;
        try {
            expected = Integer.parseInt(String.valueOf(p.get("expectedVersion")));
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("invalid_proposal_payload", "expectedVersion must be a number");
        }
        // The resource id is what the queue shows the checker; it must name the same setting as the payload.
        if (!String.valueOf(p.get("key")).equals(proposal.resourceId())) {
            throw ApiException.badRequest("invalid_proposal_payload", "Proposal resource does not match its setting");
        }
        settings.apply(String.valueOf(p.get("key")), String.valueOf(p.get("value")), expected,
                proposal.reviewedBy(), proposal.proposedBy(), proposal.id(), proposal.reason());
    }
}
