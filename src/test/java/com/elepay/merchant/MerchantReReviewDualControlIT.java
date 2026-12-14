package com.elepay.merchant;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;

/** A re-review of an already reviewed merchant is held for a checker and must apply every field it proposed. */
@TestPropertySource(properties = "elepay.security.dual-control.enforced=true")
class MerchantReReviewDualControlIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired JdbcClient db;

    @Test
    void heldReReviewKeepsSettlementDelayChange() {
        var api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        String ops = api.token("ops-" + s, "ops");
        String owner = api.token("owner-" + s);
        UUID merchant = UUID.fromString(api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Delay " + s,
                "tradingName", "Delay " + s, "kind", "merchant", "contactPhone", "0241234567")).body().get("id").asString());
        assertThat(api.call("POST", "/v1/ops/merchants/" + merchant + "/review", ops, null,
                Map.of("decision", "approve")).status()).isEqualTo(200);

        var held = api.call("POST", "/v1/ops/merchants/" + merchant + "/review", ops, null,
                Map.of("decision", "approve", "settlementDelayHours", 48));
        assertThat(held.status()).as(held.body().toString()).isEqualTo(202);
        String detail = held.body().get("detail").asString();
        UUID proposalId = UUID.fromString(detail.substring(detail.lastIndexOf(' ') + 1));

        String checker = api.token("checker-" + s, "ops", "ops_admin");
        var approved = api.call("POST", "/v1/ops/maker-checker/proposals/" + proposalId + "/approve", checker, null,
                Map.of("note", "delay agreed with merchant"));
        assertThat(approved.status()).as(approved.body().toString()).isEqualTo(200);
        assertThat(db.sql("SELECT settlement_delay_hours FROM merchant WHERE id = :id").param("id", merchant)
                .query(Integer.class).single()).isEqualTo(48);
    }
}
