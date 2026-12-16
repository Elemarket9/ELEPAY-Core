package com.elepay.rails;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.identity.KillSwitchService;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Bug-hunt C1: payouts held by a kill switch must not starve rail recovery. Before the fix, 50+ held
 * payouts stayed at the head of the queue on every run and customer charges behind them were never polled.
 */
class RailRecoveryStarvationIT extends PostgresTestBase {
    @Autowired RailTransactions railTransactions;
    @Autowired KillSwitchService killSwitch;
    @Autowired JdbcClient db;

    @Test
    void heldPayoutsAreDeferredAndChargesBehindThemAreStillPolled() {
        String run = UUID.randomUUID().toString().substring(0, 8);
        List<UUID> held = new ArrayList<>();
        UUID charge = UUID.randomUUID();
        killSwitch.setGlobalFrozen(true, "starvation regression test", "test");
        try {
            for (int i = 0; i < 60; i++) {
                UUID id = UUID.randomUUID();
                held.add(id);
                db.sql("""
                        INSERT INTO rail_transaction (id, rail, direction, reference, purpose, purpose_id, amount, status,
                                                      created_at, next_check_at)
                        VALUES (:id, 'sandbox', 'payout', :ref, 'payout', :pid, 1000, 'created',
                                now() - interval '20 years', now() - interval '20 years')""")
                        .param("id", id).param("ref", "HELD-" + run + "-" + i).param("pid", UUID.randomUUID()).update();
            }
            // The charge is due, but later than every held payout.
            db.sql("""
                    INSERT INTO rail_transaction (id, rail, direction, reference, purpose, purpose_id, amount, status,
                                                  created_at, next_check_at)
                    VALUES (:id, 'sandbox', 'charge', :ref, 'checkout', :pid, 2500, 'pending',
                            now() - interval '10 years', now() - interval '10 years')""")
                    .param("id", charge).param("ref", "CHG-" + run).param("pid", UUID.randomUUID()).update();
            OffsetDateTime before = updatedAt(charge);

            railTransactions.recover(50, false);

            assertThat(updatedAt(charge)).as("the charge was polled").isAfter(before);
            // One query: the background sweep may move a payout between two separate counts.
            record Counts(int deferred, int stillDue) {}
            Counts counts = db.sql("""
                    SELECT count(*) FILTER (WHERE status = 'created' AND next_check_at > now()) AS deferred,
                           count(*) FILTER (WHERE next_check_at <= now()) AS still_due
                    FROM rail_transaction WHERE id IN (:ids)""")
                    .param("ids", held).query(Counts.class).single();
            // Every held payout that was looked at went to the back of the queue; none was sent.
            assertThat(counts.deferred()).isPositive();
            assertThat(counts.deferred() + counts.stillDue()).isEqualTo(60);
            assertThat(db.sql("SELECT count(*) FROM rail_transaction WHERE id IN (:ids) AND status <> 'created'")
                    .param("ids", held).query(Integer.class).single()).isZero();
        } finally {
            killSwitch.setGlobalFrozen(false, null, "test");
            List<UUID> all = new ArrayList<>(held);
            all.add(charge);
            db.sql("DELETE FROM rail_transaction WHERE id IN (:ids)").param("ids", all).update();
        }
    }

    private OffsetDateTime updatedAt(UUID id) {
        return db.sql("SELECT updated_at FROM rail_transaction WHERE id = :id").param("id", id)
                .query(OffsetDateTime.class).single();
    }
}
