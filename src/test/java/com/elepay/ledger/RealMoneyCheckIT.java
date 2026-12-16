package com.elepay.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.PostgresTestBase;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

class RealMoneyCheckIT extends PostgresTestBase {
    @Autowired JdbcClient db;
    @Autowired Ledger ledger;
    @Autowired javax.sql.DataSource dataSource;

    @Test
    @DisplayName("Production refuses a database that has recorded simulated payments, and accepts one that has not")
    void refusesSimulatedMoney() throws Exception {
        String id = UUID.randomUUID().toString();
        ledger.post(Ledger.Posting.of("sim-" + id, id, "topup", List.of(
                Ledger.Leg.debit(Ledger.clearing("sandbox"), 100), Ledger.Leg.credit(Ledger.SUSPENSE, 100))));
        assertThatThrownBy(() -> RealMoneyCheck.refuseSimulatedMoney(db))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("simulated payments");

        // The same query against empty ledger tables, as on a new production database.
        try (var connection = dataSource.getConnection()) {
            var single = new SingleConnectionDataSource(connection, true);
            var clean = JdbcClient.create(single);
            clean.sql("CREATE TEMP TABLE journal_entry (account_id bigint)").update();
            try {
                assertThatCode(() -> RealMoneyCheck.refuseSimulatedMoney(clean)).doesNotThrowAnyException();
            } finally {
                clean.sql("DROP TABLE pg_temp.journal_entry").update();
            }
        }
    }

    @Test
    @DisplayName("No route falls back to the simulator, and none can be added")
    void routesAreLiveOnly() {
        assertThat(db.sql("SELECT count(*) FROM rail_route_config WHERE secondary_rail = 'sandbox' OR primary_rail = 'sandbox'")
                .query(Long.class).single()).isZero();
        assertThatThrownBy(() -> db.sql("UPDATE rail_route_config SET secondary_rail = 'sandbox'").update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
