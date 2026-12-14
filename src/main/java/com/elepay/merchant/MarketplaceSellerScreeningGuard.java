package com.elepay.merchant;

import com.elepay.common.Audit;
import com.elepay.common.SubjectScreeningFlagged;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Marketplace-managed sellers are activated on the marketplace's attestation, before PEP screening has run.
 * When screening then matches or fails, the seller is suspended until operations clears it, so auto-onboarding
 * stays instant for clean sellers without letting a flagged one keep transacting.
 */
@Component
class MarketplaceSellerScreeningGuard {
    private static final Logger log = LoggerFactory.getLogger(MarketplaceSellerScreeningGuard.class);

    private final JdbcClient db;
    private final Audit audit;
    private final TransactionTemplate tx;

    MarketplaceSellerScreeningGuard(JdbcClient db, Audit audit, PlatformTransactionManager tm) {
        this.db = db;
        this.audit = audit;
        this.tx = new TransactionTemplate(tm);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @EventListener
    void onFlagged(SubjectScreeningFlagged event) {
        if (!"merchant".equals(event.subjectType()) || event.subjectId() == null) return;
        Integer suspended = tx.execute(s -> {
            int updated = db.sql("""
                    UPDATE merchant SET status = 'suspended', review_note = :note
                    WHERE id = :id AND status = 'active' AND reviewed_by LIKE 'partner-attestation:%'""")
                    .param("note", "Auto-suspended after onboarding screening: " + event.reason())
                    .param("id", event.subjectId()).update();
            if (updated == 1) {
                audit.record("system:onboarding-screening", "merchant.auto_suspended",
                        "merchant:" + event.subjectId(), Map.of("reason", event.reason()));
            }
            return updated;
        });
        if (suspended != null && suspended == 1) {
            log.warn("Suspended marketplace seller {} after {}", event.subjectId(), event.reason());
        }
    }
}
