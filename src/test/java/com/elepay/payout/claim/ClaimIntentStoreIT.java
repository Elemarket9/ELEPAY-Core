package com.elepay.payout.claim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.elepay.PostgresTestBase;
import com.elepay.common.ApiException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

class ClaimIntentStoreIT extends PostgresTestBase {
    @Autowired ClaimIntentStore store;
    @Autowired JdbcClient db;

    private UUID merchant() {
        return db.sql("""
                INSERT INTO merchant (id, legal_name, trading_name, kind, contact_phone, merchant_code, created_by, status)
                SELECT gen_random_uuid(), 'Fixture', 'Fixture', 'merchant', '0240000000',
                       lpad(n::text, 6, '0'), 'claim-test', 'active'
                FROM generate_series(970000, 974000) n
                WHERE NOT EXISTS (SELECT 1 FROM merchant WHERE merchant_code = lpad(n::text, 6, '0'))
                LIMIT 1 RETURNING id
                """).query(UUID.class).single();
    }

    private static byte[] tag(byte value) {
        byte[] tag = new byte[32];
        Arrays.fill(tag, value);
        return tag;
    }

    private static OffsetDateTime future() {
        return OffsetDateTime.now(ZoneOffset.UTC).plusMinutes(10).truncatedTo(ChronoUnit.MICROS);
    }

    @Test
    void retriesBindMerchantReferenceToExpiryIdentityAndAmount() {
        var m = merchant();
        var ref = UUID.randomUUID();
        var exp = future();
        var first = store.create(m, ref, 1, tag((byte) 1), 150, exp);
        assertEquals(first, store.create(m, ref, 1, tag((byte) 1), 150, exp));
        assertThrows(ApiException.class, () -> store.create(m, ref, 1, tag((byte) 2), 150, exp));
        assertThrows(ApiException.class, () -> store.create(m, ref, 2, tag((byte) 1), 150, exp));
        assertThrows(ApiException.class, () -> store.create(m, ref, 1, tag((byte) 1), 151, exp));
        assertThrows(ApiException.class, () -> store.create(m, ref, 1, tag((byte) 1), 150, exp.plusSeconds(1)));
        assertNotEquals(first.claimId(), store.create(merchant(), ref, 1, tag((byte) 1), 150, exp).claimId());
    }

    @Test
    void concurrentRetriesConvergeOnOneIntent() throws Exception {
        var m = merchant();
        var ref = UUID.randomUUID();
        var exp = future();
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var left = pool.submit(() -> {
                assertTrue(gate.await(5, TimeUnit.SECONDS));
                return store.create(m, ref, 1, tag((byte) 1), 150, exp);
            });
            var right = pool.submit(() -> {
                assertTrue(gate.await(5, TimeUnit.SECONDS));
                return store.create(m, ref, 1, tag((byte) 1), 150, exp);
            });
            gate.countDown();
            assertEquals(left.get(10, TimeUnit.SECONDS), right.get(10, TimeUnit.SECONDS));
        }
        assertEquals(1, db.sql("SELECT count(*) FROM ghana_card_claim_intent WHERE merchant_id = :m AND client_reference = :r")
                .param("m", m).param("r", ref).query(Integer.class).single());
    }

    @Test
    void suspensionBlocksNewIntentsButPreservesAnExactReplay() {
        var m = merchant();
        var ref = UUID.randomUUID();
        var exp = future();
        var original = store.create(m, ref, 1, tag((byte) 1), 150, exp);
        db.sql("UPDATE merchant SET status = 'suspended' WHERE id = :id").param("id", m).update();

        assertEquals(original, store.create(m, ref, 1, tag((byte) 1), 150, exp));
        var blocked = assertThrows(ApiException.class,
                () -> store.create(m, UUID.randomUUID(), 1, tag((byte) 1), 150, exp));
        assertEquals("claim_not_admitted", blocked.code());
        var changed = assertThrows(ApiException.class,
                () -> store.create(m, ref, 1, tag((byte) 1), 151, exp));
        assertEquals("claim_reference_conflict", changed.code());
        assertEquals(1, db.sql("SELECT count(*) FROM ghana_card_claim_intent WHERE merchant_id = :m")
                .param("m", m).query(Integer.class).single());
    }

    @Test
    void missingMerchantCannotAdmitAnIntent() {
        var blocked = assertThrows(ApiException.class,
                () -> store.create(UUID.randomUUID(), UUID.randomUUID(), 1, tag((byte) 1), 150, future()));
        assertEquals("claim_not_admitted", blocked.code());
    }

    @Test
    void expiredNewIntentAndInsufficientTagAreRefused() {
        var m = merchant();
        assertThrows(ApiException.class,
                () -> store.create(m, UUID.randomUUID(), 1, tag((byte) 1), 150, future().minusHours(1)));
        assertThrows(ApiException.class,
                () -> store.create(m, UUID.randomUUID(), 1, new byte[31], 150, future()));
    }
}
