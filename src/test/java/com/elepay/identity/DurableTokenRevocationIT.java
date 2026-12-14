package com.elepay.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Bug-hunt II, S1: "revoke all tokens" survives a Redis loss and applies on every instance. */
class DurableTokenRevocationIT extends PostgresTestBase {

    @Autowired JdbcClient db;

    @Test
    void userWideRevocationIsSeenByAFreshInstanceWithNoRedis() {
        String userId = UUID.randomUUID().toString();
        String email = "suspended-" + userId.substring(0, 8) + "@example.com";
        Instant issuedEarlier = Instant.now().minusSeconds(120);

        new DistributedSessionService(db, null, null).revokeAllForUser(userId, email);

        // Another instance (or this one after a Redis flush and restart): nothing in memory or Redis.
        DistributedSessionService other = new DistributedSessionService(db, null, null);
        assertThat(other.isTokenRevoked("jwt-" + userId, userId, null, issuedEarlier)).isTrue();
        assertThat(other.isTokenRevoked("jwt-x", "someone-else", email.toUpperCase(), issuedEarlier)).isTrue();
        assertThat(other.isTokenRevoked("jwt-y", userId, null, Instant.now().plusSeconds(5)))
                .as("tokens issued after the revocation still work").isFalse();
    }
}
