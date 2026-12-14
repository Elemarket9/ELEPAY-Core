package com.elepay.wallet;

import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.elepay.security.ApprovedActionHandler;
import com.elepay.security.MakerCheckerService;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Applies an approved {@code KYC_TIER_CHANGE} proposal to a customer wallet. */
@Component
class KycTierChangeHandler implements ApprovedActionHandler {
    private final JdbcClient db;
    private final Audit audit;

    KycTierChangeHandler(JdbcClient db, Audit audit) {
        this.db = db;
        this.audit = audit;
    }

    @Override
    public boolean supports(String actionType) {
        return "KYC_TIER_CHANGE".equals(actionType);
    }

    @Override
    public void execute(MakerCheckerService.Proposal proposal) {
        Map<String, Object> payload = proposal.payload();
        if (payload == null || payload.get("customerId") == null || payload.get("tier") == null) {
            throw ApiException.badRequest("invalid_proposal_payload", "KYC_TIER_CHANGE needs customerId and tier");
        }
        UUID customer = UUID.fromString(String.valueOf(payload.get("customerId")));
        int tier;
        try {
            tier = Integer.parseInt(String.valueOf(payload.get("tier")));
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("invalid_proposal_payload", "KYC_TIER_CHANGE tier must be 1, 2 or 3");
        }
        apply(db, audit, customer, tier, String.valueOf(payload.get("reason")), String.valueOf(payload.get("evidence")),
                proposal.reviewedBy());
    }

    static void apply(JdbcClient db, Audit audit, UUID customer, int tier, String reason, String evidence, String by) {
        if (tier < 1 || tier > 3) {
            throw ApiException.badRequest("invalid_tier", "KYC tier must be 1, 2 or 3");
        }
        Integer before = db.sql("SELECT kyc_tier FROM customer WHERE id = :id FOR UPDATE")
                .param("id", customer).query(Integer.class).optional()
                .orElseThrow(() -> ApiException.notFound("Unknown customer"));
        db.sql("UPDATE customer SET kyc_tier = :t WHERE id = :id").param("t", tier).param("id", customer).update();
        audit.record(by, "customer.kyc_tier_changed", "customer:" + customer, Map.of(
                "from", before, "to", tier, "reason", String.valueOf(reason), "evidence", String.valueOf(evidence)));
    }
}
