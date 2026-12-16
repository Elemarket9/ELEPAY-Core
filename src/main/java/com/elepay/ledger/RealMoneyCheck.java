package com.elepay.ledger;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Refuses to start production on a database that has ever recorded simulated payments. Their customers and
 * merchants hold balances that no real money backs, so such a database must never be promoted to production.
 */
@Component
@Profile("prod | (!test & !sandbox & !dev)")
class RealMoneyCheck {
    RealMoneyCheck(JdbcClient db) {
        refuseSimulatedMoney(db);
    }

    static void refuseSimulatedMoney(JdbcClient db) {
        boolean found = db.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM ledger_account a
                    WHERE starts_with(a.code, 'system:clearing:sandbox:')
                      AND EXISTS (SELECT 1 FROM journal_entry e WHERE e.account_id = a.id))""")
                .query(Boolean.class).single();
        if (found) {
            throw new IllegalStateException("This database contains simulated payments (entries on "
                    + "system:clearing:sandbox accounts). Start production on a new database.");
        }
    }
}
