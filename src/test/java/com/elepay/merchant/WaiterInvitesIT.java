package com.elepay.merchant;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.common.ApiException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WaiterInvitesIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired WaiterInvites invites;
    @Autowired JdbcClient db;
    UUID merchant, branch;
    String owner, email;

    @BeforeEach void merchant() {
        var api = new TestApi(port);
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        owner = "owner-" + suffix;
        email = "waiter-" + suffix + "@example.test";
        String ownerToken = api.token(owner);
        merchant = UUID.fromString(api.call("POST", "/v1/merchants", ownerToken, null, Map.of(
                "legalName", "Restaurant", "tradingName", "Restaurant " + suffix, "kind", "merchant",
                "contactPhone", "0241234567")).body().get("id").asString());
        var review = api.call("POST", "/v1/ops/merchants/" + merchant + "/review",
                api.token("ops-" + suffix, "ops"), null, Map.of("decision", "approve"));
        assertThat(review.status()).isEqualTo(200);
        branch = UUID.fromString(api.call("POST", "/v1/merchants/" + merchant + "/branches", ownerToken, null,
                Map.of("name", "Kitchen")).body().get("id").asString());
        authenticate(owner, owner + "@example.test", true);
    }

    @AfterEach void clearAuthentication() { SecurityContextHolder.clearContext(); }

    @Test void verifiedRecipientCanJoinOnlyTheAssignedBranchOnce() {
        var issued = issue();
        var stored = db.sql("SELECT token_hash FROM restaurant_waiter_invite WHERE id = :id")
                .param("id", issued.id()).query(String.class).single();
        assertThat(stored).hasSize(64).isNotEqualTo(issued.token());
        authenticate("unverified", email, false);
        assertThatThrownBy(() -> accept(issued)).isInstanceOf(ApiException.class);
        authenticate("another-user", "another@example.test", true);
        assertThatThrownBy(() -> accept(issued)).isInstanceOf(ApiException.class);

        authenticate("waiter-" + issued.id(), email, true);
        assertThat(accept(issued)).isEqualTo(new WaiterInvites.Accepted(merchant, branch));
        var member = db.sql("SELECT role, branch_id FROM merchant_member WHERE merchant_id = :m AND subject = :s")
                .param("m", merchant).param("s", "waiter-" + issued.id())
                .query((rs, row) -> Map.of("role", rs.getString(1), "branch", rs.getObject(2, UUID.class))).single();
        assertThat(member).containsEntry("role", "waiter").containsEntry("branch", branch);
        assertThatThrownBy(() -> accept(issued)).isInstanceOf(ApiException.class);
    }

    @Test void issuingAgainRevokesEarlierLinkAndManagerCanRevokeReplacement() {
        var first = issue();
        var next = issue();
        assertThat(invites.pending(merchant).getBody()).extracting(WaiterInvites.Pending::id).containsExactly(next.id());
        assertThat(invites.revoke(merchant, next.id()).getStatusCode().value()).isEqualTo(204);
        authenticate("waiter-" + next.id(), email, true);
        assertThatThrownBy(() -> accept(first)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> accept(next)).isInstanceOf(ApiException.class);
    }

    @Test void acceptingDoesNotChangeAnExistingRole() {
        var issued = issue();
        authenticate(owner, email, true);
        assertThatThrownBy(() -> accept(issued)).isInstanceOf(ApiException.class);
        assertThat(db.sql("SELECT role FROM merchant_member WHERE merchant_id = :m AND subject = :s")
                .param("m", merchant).param("s", owner).query(String.class).single()).isEqualTo("owner");
    }

    private WaiterInvites.Issued issue() { return invites.issue(merchant, new WaiterInvites.Issue(branch, email)).getBody(); }
    private WaiterInvites.Accepted accept(WaiterInvites.Issued issued) { return invites.accept(new WaiterInvites.Redeem(issued.token())); }
    private static void authenticate(String subject, String email, boolean verified) {
        var jwt = Jwt.withTokenValue("test-context").header("alg", "HS256").subject(subject)
                .claim("email", email).claim("email_verified", verified).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt, List.of()));
    }
}
