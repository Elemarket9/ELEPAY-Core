package com.elepay.identity;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class ApiKeysTest {

    @Test
    @DisplayName("ApiKeys.create generates cryptographically secure dynamic signing secret")
    void createGeneratesDynamicSigningSecret() {
        JdbcClient db = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
        when(db.sql(anyString()).param(anyString(), any()).update()).thenReturn(1);

        ApiKeys apiKeys = new ApiKeys(db);
        UUID merchantId = UUID.randomUUID();

        ApiKeys.Created created = apiKeys.create(merchantId, "prod-keys", List.of("view", "collect"), "admin");

        assertThat(created).isNotNull();
        assertThat(created.id()).isNotNull();
        assertThat(created.prefix()).startsWith("sk_live_");
        assertThat(created.secret()).startsWith(created.prefix() + "_");
        assertThat(created.apiKey()).isEqualTo(created.secret());

        // Verify dynamic signing secret
        assertThat(created.signingSecret()).isNotNull();
        assertThat(created.signingSecret()).startsWith("sec_");
        // sec_ + 64 hex chars = 68 chars
        assertThat(created.signingSecret().length()).isGreaterThanOrEqualTo(68);
    }

    @Test
    @DisplayName("ApiKeys.create rejects invalid scopes")
    void createRejectsInvalidScopes() {
        JdbcClient db = mock(JdbcClient.class);
        ApiKeys apiKeys = new ApiKeys(db);
        UUID merchantId = UUID.randomUUID();

        assertThrows(Exception.class, () ->
                apiKeys.create(merchantId, "bad-keys", List.of("invalid_scope_name"), "admin")
        );
    }

    @Test
    @DisplayName("ApiKeys.revoke defers revocation cache writes until afterCommit so rollbacks do not brick active keys (AUTH-3)")
    void revokeDefersCacheWriteUntilAfterCommitWhenTransactionActive() {
        JdbcClient db = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
        UUID merchantId = UUID.randomUUID();
        UUID keyId = UUID.randomUUID();
        String rawKey = "kd_live_12345678_abcdef0123456789abcdef0123456789";
        String secretHash = com.elepay.common.Idempotency.sha256(rawKey);

        when(db.sql(anyString()).param(anyString(), any()).param(anyString(), any()).query(String.class).optional())
                .thenReturn(Optional.of(secretHash));
        when(db.sql(anyString()).param(anyString(), any()).param(anyString(), any()).update())
                .thenReturn(1);

        org.springframework.data.redis.core.StringRedisTemplate redis = mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        org.springframework.data.redis.core.ValueOperations<String, String> values = mock(org.springframework.data.redis.core.ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);

        ApiKeys apiKeys = new ApiKeys(db, redis);
        try {
            org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
            org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(true);

            assertThat(apiKeys.revoke(merchantId, keyId)).isTrue();
            // Before commit (e.g. if transaction rolls back), Redis and in-memory revocation caches are NOT written.
            verify(values, never()).set(anyString(), anyString(), any(java.time.Duration.class));
            assertThat(apiKeys.getSigningSecretForApiKey(rawKey)).isNotNull();

            // Once committed, revocation reaches Redis immediately.
            for (var sync : org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCommit();
            }
            verify(values, atLeastOnce()).set(eq(ApiKeys.REDIS_REVOKED_PREFIX + keyId), anyString(), any(java.time.Duration.class));
            verify(values, atLeastOnce()).set(eq(ApiKeys.REDIS_REVOKED_HASH_PREFIX + secretHash), anyString(), any(java.time.Duration.class));
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(false);
            if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
                org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
            }
        }
    }
}
