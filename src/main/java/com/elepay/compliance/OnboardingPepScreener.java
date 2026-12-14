package com.elepay.compliance;

import com.elepay.common.OpsQueue;
import com.elepay.common.SubjectOnboarded;
import com.elepay.common.SubjectScreeningFlagged;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Screens every newly enrolled customer and every merchant applicant against the PEP directory (bug-hunt I1).
 * A hit opens a case that needs senior sign-off and raises a high-priority operations item. Runs after the
 * onboarding transaction commits; a screening failure is raised to operations rather than lost.
 */
@Component
class OnboardingPepScreener {
    private static final Logger log = LoggerFactory.getLogger(OnboardingPepScreener.class);

    private final PepScreeningService pep;
    private final OpsQueue ops;
    private final TransactionTemplate tx;
    private org.springframework.context.ApplicationEventPublisher events;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setEvents(org.springframework.context.ApplicationEventPublisher events) {
        this.events = events;
    }

    OnboardingPepScreener(PepScreeningService pep, OpsQueue ops, PlatformTransactionManager tm) {
        this.pep = pep;
        this.ops = ops;
        this.tx = new TransactionTemplate(tm);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    void onOnboarded(SubjectOnboarded event) {
        if (event.subjectId() == null || event.name() == null || event.name().isBlank()) return;
        String subject = event.subjectType() + ":" + event.subjectId();
        try {
            var hit = tx.execute(s -> pep.screenCustomer(event.subjectId(), event.name()));
            if (hit != null) {
                ops.raise("pep_match", "high", subject, Map.of(
                        "pepCaseId", hit.caseId().toString(),
                        "confidence", String.format("%.2f", hit.matchConfidence()),
                        "subjectType", event.subjectType()));
                flag(event, "pep_match");
            }
        } catch (RuntimeException e) {
            log.error("PEP screening failed for {}: {}", subject, e.getMessage(), e);
            try {
                ops.raise("pep_screening_failed", "high", subject, Map.of(
                        "error", e.getClass().getSimpleName(),
                        "message", Optional.ofNullable(e.getMessage()).orElse("")));
            } catch (RuntimeException alert) {
                log.error("Could not raise pep_screening_failed for {}: {}", subject, alert.getMessage());
            }
            flag(event, "pep_screening_failed");
        }
    }

    private void flag(SubjectOnboarded event, String reason) {
        if (events == null) return;
        try {
            events.publishEvent(new SubjectScreeningFlagged(event.subjectType(), event.subjectId(), reason));
        } catch (RuntimeException e) {
            log.error("Could not act on {} for {}:{}: {}", reason, event.subjectType(), event.subjectId(), e.getMessage(), e);
        }
    }
}
