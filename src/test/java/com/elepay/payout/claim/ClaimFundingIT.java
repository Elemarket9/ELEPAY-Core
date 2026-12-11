package com.elepay.payout.claim;

import static org.junit.jupiter.api.Assertions.*;

import com.elepay.PostgresTestBase;
import com.elepay.common.ApiException;
import com.elepay.ledger.Ledger;
import com.elepay.ledger.Ledger.Leg;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = "elepay.claims.holds-enabled=true")
class ClaimFundingIT extends PostgresTestBase {
    @Autowired ClaimIntentStore intents;
    @Autowired ClaimFunding funding;
    @Autowired JdbcClient db;
    @Autowired Ledger ledger;

    private UUID merchant(long funds) {
        UUID merchant = db.sql("""
                INSERT INTO merchant (id, legal_name, trading_name, kind, contact_phone, merchant_code, created_by, status)
                SELECT gen_random_uuid(), 'Fixture', 'Fixture', 'merchant', '0240000000',
                       lpad(n::text, 6, '0'), 'claim-funding-test', 'active'
                FROM generate_series(975000, 979000) n
                WHERE NOT EXISTS (SELECT 1 FROM merchant WHERE merchant_code = lpad(n::text, 6, '0'))
                LIMIT 1 RETURNING id
                """).query(UUID.class).single();
        String available = ledger.open("merchant", merchant, "available", Ledger.GHS);
        if (funds > 0) ledger.post(Ledger.Posting.of("claim-fixture", merchant.toString(), "fixture", List.of(
                Leg.debit(ledger.openSystem(Ledger.CLEARING_MOMO, "clearing", Ledger.GHS, true), funds),
                Leg.credit(available, funds))));
        return merchant;
    }

    private UUID intent(UUID merchant, long amount) {
        byte[] fixtureTag = new byte[32];
        fixtureTag[0] = 1; // fixture only, no Ghana Card identifier
        return intents.create(merchant, UUID.randomUUID(), 1, fixtureTag, amount,
                OffsetDateTime.now(ZoneOffset.UTC).plusMinutes(10).truncatedTo(ChronoUnit.MICROS)).claimId();
    }

    private long balance(UUID merchant, String bucket) {
        return ledger.balance(Ledger.code("merchant", merchant, bucket, Ledger.GHS));
    }

    @Test
    void oneHoldUnderConcurrencyAndOneExpiryReversal() throws Exception {
        UUID merchant = merchant(1000);
        UUID claim = intent(merchant, 150);
        var start = new CountDownLatch(1);
        ClaimFunding.Receipt original;
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> {
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return funding.reserve(merchant, claim);
            });
            var b = pool.submit(() -> {
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return funding.reserve(merchant, claim);
            });
            start.countDown();
            original = a.get(10, TimeUnit.SECONDS);
            assertEquals(original, b.get(10, TimeUnit.SECONDS));
        }
        assertEquals(ClaimFunding.Status.RESERVED, original.status());
        assertEquals(850, balance(merchant, "available"));
        assertEquals(150, balance(merchant, ClaimFunding.HOLD_BUCKET));
        assertEquals(0, balance(merchant, "reserved"));
        assertEquals(new ClaimFunding.Reconciliation(150, 150), funding.reconcile(merchant));
        assertEquals("claim_not_expired",
                assertThrows(ApiException.class, () -> funding.releaseExpired(merchant, claim)).code());

        // Test-clock shortcut in the disposable database; production cannot update claim intents.
        db.sql("""
                UPDATE ghana_card_claim_intent
                SET created_at = statement_timestamp() - interval '2 minutes',
                    expires_at = statement_timestamp() - interval '1 minute'
                WHERE id = :id
                """).param("id", claim).update();
        var released = funding.releaseExpired(merchant, claim);
        assertEquals(ClaimFunding.Status.EXPIRED_RELEASED, released.status());
        assertNotNull(released.releaseTx());
        assertEquals(released, funding.releaseExpired(merchant, claim));
        assertEquals(released, funding.reserve(merchant, claim));
        assertEquals(1000, balance(merchant, "available"));
        assertEquals(0, balance(merchant, ClaimFunding.HOLD_BUCKET));
        assertTrue(funding.reconcile(merchant).balanced());
    }

    @Test
    void doesNotHoldForAnotherMerchantOrAnInsufficientBalance() {
        UUID merchant = merchant(100);
        UUID other = merchant(500);
        UUID claim = intent(merchant, 150);
        assertEquals("not_found", assertThrows(ApiException.class, () -> funding.reserve(other, claim)).code());
        assertThrows(ApiException.class, () -> funding.reserve(merchant, claim));
        assertEquals(100, balance(merchant, "available"));
        assertEquals(500, balance(other, "available"));
        assertEquals(new ClaimFunding.Reconciliation(0, 0), funding.reconcile(merchant));
    }

    @Test
    void suspensionAfterIntakeBlocksFunding() {
        UUID merchant = merchant(500);
        UUID claim = intent(merchant, 150);
        db.sql("UPDATE merchant SET status = 'suspended' WHERE id = :m").param("m", merchant).update();
        assertEquals("merchant_not_active",
                assertThrows(ApiException.class, () -> funding.reserve(merchant, claim)).code());
        assertEquals(500, balance(merchant, "available"));
    }
}
