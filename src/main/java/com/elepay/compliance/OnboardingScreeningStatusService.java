package com.elepay.compliance;

import com.elepay.common.OnboardingScreeningStatus;
import com.elepay.common.OpsQueue;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
class OnboardingScreeningStatusService implements OnboardingScreeningStatus {
    private final JdbcClient db;
    private final OpsQueue ops;

    OnboardingScreeningStatusService(JdbcClient db, OpsQueue ops) {
        this.db = db;
        this.ops = ops;
    }

    @Override
    public boolean blocksActivation(String subjectType, UUID subjectId) {
        if (subjectId == null) return true;
        boolean openCase = db.sql("""
                SELECT EXISTS (SELECT 1 FROM pep_screening_case
                    WHERE customer_id = :id AND status IN ('SENIOR_REVIEW_REQUIRED', 'REJECTED'))""")
                .param("id", subjectId).query(Boolean.class).single();
        return openCase || ops.openCount("pep_screening_failed", subjectType + ":" + subjectId) > 0;
    }
}
