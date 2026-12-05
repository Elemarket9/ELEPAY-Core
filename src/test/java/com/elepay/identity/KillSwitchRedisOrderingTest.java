package com.elepay.identity;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Bug-hunt C2: unfreezing must reach Redis (read first by every instance) only after the database change
 * commits; freezing is written at once.
 */
class KillSwitchRedisOrderingTest {

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    @SuppressWarnings("unchecked")
    private final SetOperations<String, String> sets = mock(SetOperations.class);

    private KillSwitchService service() {
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForSet()).thenReturn(sets);
        return new KillSwitchService(null, null, null, redis, true, true, true, true, true, true);
    }

    @AfterEach
    void clear() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private void commit() {
        for (TransactionSynchronization s : TransactionSynchronizationManager.getSynchronizations()) {
            s.afterCommit();
        }
    }

    @Test
    void unfreezeIsWrittenToRedisOnlyAfterCommit() {
        KillSwitchService ks = service();
        TransactionSynchronizationManager.initSynchronization();
        ks.setGlobalFrozen(false, null, "ops");
        verify(values, never()).set(KillSwitchService.REDIS_GLOBAL_KEY, "false");
        commit();
        verify(values).set(KillSwitchService.REDIS_GLOBAL_KEY, "false");
    }

    @Test
    void freezeIsWrittenImmediately() {
        KillSwitchService ks = service();
        TransactionSynchronizationManager.initSynchronization();
        ks.setGlobalFrozen(true, "incident", "ops");
        verify(values).set(KillSwitchService.REDIS_GLOBAL_KEY, "true");
    }

    @Test
    void merchantUnfreezeWaitsForCommitButFreezeDoesNot() {
        KillSwitchService ks = service();
        UUID merchant = UUID.randomUUID();
        TransactionSynchronizationManager.initSynchronization();
        ks.setMerchantFrozen(merchant, true, "fraud", "ops");
        verify(sets).add(anyString(), org.mockito.ArgumentMatchers.eq(merchant.toString()));
        ks.setMerchantFrozen(merchant, false, null, "ops");
        verify(sets, never()).remove(anyString(), org.mockito.ArgumentMatchers.<Object>any());
        commit();
        verify(sets).remove(anyString(), org.mockito.ArgumentMatchers.<Object>eq(merchant.toString()));
    }

    @Test
    void withoutATransactionWritesHappenAtOnce() {
        KillSwitchService ks = service();
        ks.setGlobalFrozen(false, null, "ops");
        verify(values).set(KillSwitchService.REDIS_GLOBAL_KEY, "false");
    }
}
