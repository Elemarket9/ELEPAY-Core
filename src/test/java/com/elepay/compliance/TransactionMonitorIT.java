package com.elepay.compliance;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.checkout.PosCheckoutGateway;
import com.elepay.common.SubjectOnboarded;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Bug-hunt I1/I2: monitoring is wired to money movements, cases are unique, holds and PEP hits persist. */
class TransactionMonitorIT extends PostgresTestBase {

    @Autowired JdbcClient db;
    @Autowired TransactionMonitor monitor;
    @Autowired ApplicationEventPublisher events;

    private long cases(UUID subject, String type) {
        return db.sql("SELECT count(*) FROM compliance_case WHERE customer_id = :s AND case_type = :t")
                .param("s", subject).param("t", type).query(Long.class).single();
    }

    private long opsItems(String kind, String subjectLike) {
        return db.sql("SELECT count(*) FROM ops_item WHERE kind = :k AND subject LIKE :s")
                .param("k", kind).param("s", subjectLike).query(Long.class).single();
    }

    @Test
    void structuredTopUpsOpenOneStructuringCaseAndAlertCompliance() {
        UUID customer = UUID.randomUUID();
        for (int i = 0; i < 4; i++) {
            monitor.record("customer", customer, "INFLOW", 1_900_000L, "wallet_topup", "test:" + customer + ":" + i);
        }
        // Replaying the same movement is recorded once.
        monitor.record("customer", customer, "INFLOW", 1_900_000L, "wallet_topup", "test:" + customer + ":0");

        long events = db.sql("SELECT count(*) FROM aml_monitoring_event WHERE subject_id = :s")
                .param("s", customer).query(Long.class).single();
        assertThat(events).isEqualTo(4);
        assertThat(cases(customer, "STRUCTURING")).as("one open case per window, not one per payment").isEqualTo(1);
        String subjectType = db.sql("SELECT subject_type FROM compliance_case WHERE customer_id = :s")
                .param("s", customer).query(String.class).single();
        assertThat(subjectType).isEqualTo("customer");
        assertThat(opsItems("aml_case_opened", "compliance_case:STRUC-%")).isGreaterThanOrEqualTo(1);
    }

    @Test
    void merchantsReceivingManySmallPaymentsAreNotStructuring() {
        UUID merchant = UUID.randomUUID();
        for (int i = 0; i < 5; i++) {
            monitor.record("merchant", merchant, "INFLOW", 1_900_000L, "checkout", "test:" + merchant + ":" + i);
        }
        assertThat(cases(merchant, "STRUCTURING")).isZero();
    }

    @Test
    void passThroughPayoutOpensRapidMovementCaseOnce() {
        UUID customer = UUID.randomUUID();
        monitor.record("customer", customer, "INFLOW", 500_000L, "wallet_topup", "test:" + customer + ":in1");
        monitor.record("customer", customer, "OUTFLOW", 450_000L, "payout", "test:" + customer + ":out1");
        monitor.record("customer", customer, "INFLOW", 500_000L, "wallet_topup", "test:" + customer + ":in2");
        monitor.record("customer", customer, "OUTFLOW", 480_000L, "payout", "test:" + customer + ":out2");

        long rapid = db.sql("""
                SELECT count(*) FROM compliance_case WHERE customer_id = :s AND triggered_rule = 'RAPID_MOVEMENT'""")
                .param("s", customer).query(Long.class).single();
        assertThat(rapid).as("deduplicated while the first case is open").isEqualTo(1);
    }

    @Test
    void newSubjectsDoNotTriggerVelocitySpikes() {
        UUID customer = UUID.randomUUID();
        monitor.record("customer", customer, "INFLOW", 600_000L, "wallet_topup", "test:" + customer + ":a");
        monitor.record("customer", customer, "INFLOW", 600_000L, "wallet_topup", "test:" + customer + ":b");
        long spikes = db.sql("""
                SELECT count(*) FROM compliance_case WHERE customer_id = :s AND triggered_rule = 'VELOCITY_SPIKE'""")
                .param("s", customer).query(Long.class).single();
        assertThat(spikes).isZero();
    }

    @Test
    void theTillEventDoesNotRecordTheCheckoutASecondTime() {
        UUID merchant = UUID.randomUUID();
        String reference = "POS-" + UUID.randomUUID();
        events.publishEvent(new PosCheckoutGateway.CheckoutPaidEvent(reference, merchant, null, "momo", 12_345L, UUID.randomUUID()));
        long recorded = db.sql("SELECT count(*) FROM aml_monitoring_event WHERE subject_id = :m")
                .param("m", merchant).query(Long.class).single();
        assertThat(recorded).as("the checkout's own event already recorded this payment").isZero();
    }

    @Test
    void caseNumbersComeFromASequenceAndNeverCollide() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 200; i++) assertThat(seen.add(CaseNumbers.next(db, "AML-TEST"))).isTrue();
    }

    @Test
    void legalHoldsAreReadFromTheDatabaseOnEveryInstance() {
        UUID customer = UUID.randomUUID();
        var placed = new Retention(db).applyLegalHold(customer, null, "Court order 42", UUID.randomUUID());

        Retention otherInstance = new Retention(db);
        assertThat(otherInstance.hasActiveLegalHold(customer)).isTrue();
        assertThat(otherInstance.listLegalHolds(customer)).extracting(Retention.LegalHold::holdId).contains(placed.holdId());

        otherInstance.releaseLegalHold(placed.holdId());
        assertThat(new Retention(db).hasActiveLegalHold(customer)).isFalse();
    }

    @Test
    void onboardingScreensAgainstThePepDirectory() {
        UUID pepId = UUID.randomUUID();
        String name = "Yaw Onboard Pep " + pepId.toString().substring(0, 6);
        db.sql("""
                INSERT INTO pep_directory (id, full_name, position_title, jurisdiction, pep_tier, soundex_code, active)
                VALUES (:id, :n, 'Deputy Minister', 'GH', 'TIER_1', :sdx, true)""")
                .param("id", pepId).param("n", name).param("sdx", SanctionsScreeningService.computeSoundex(name)).update();

        UUID customer = UUID.randomUUID();
        events.publishEvent(new SubjectOnboarded("customer", customer, name));

        long pepCases = db.sql("SELECT count(*) FROM pep_screening_case WHERE customer_id = :c AND matched_pep_id = :p")
                .param("c", customer).param("p", pepId).query(Long.class).single();
        assertThat(pepCases).isEqualTo(1);
        assertThat(opsItems("pep_match", "customer:" + customer)).isEqualTo(1);
    }
}
