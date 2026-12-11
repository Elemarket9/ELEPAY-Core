package com.elepay.payout.claim;

import com.elepay.common.ApiException;
import com.elepay.identity.KillSwitchService;
import com.elepay.ledger.Ledger;
import com.elepay.ledger.Ledger.Leg;
import com.elepay.merchant.MerchantAccess;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Sandbox-only internal driver for unfunded claim intents. No endpoint, scheduled worker or
 * payment rail invokes this class. Callers must already be authorized to act for the merchant.
 */
@Service
@Profile("(sandbox | test) & !prod & !production")
@ConditionalOnProperty(prefix = "elepay.claims", name = "holds-enabled", havingValue = "true")
class ClaimFunding {
    static final String HOLD_BUCKET = "claim_reserved";
    private final JdbcClient db;
    private final Ledger ledger;
    private final KillSwitchService killSwitch;
    private final MerchantAccess merchantAccess;

    ClaimFunding(JdbcClient db, Ledger ledger, KillSwitchService killSwitch, MerchantAccess merchantAccess) {
        this.db = db;
        this.ledger = ledger;
        this.killSwitch = killSwitch;
        this.merchantAccess = merchantAccess;
    }

    enum Status { RESERVED, EXPIRED_RELEASED }

    record Receipt(UUID claimId, Status status, UUID reservationTx, UUID releaseTx) {}

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Receipt reserve(UUID merchantId, UUID claimId) {
        lockClaim(merchantId, claimId);
        var existing = receipt(claimId);
        if (existing != null) return existing;

        // Serialize admission with merchant review; check again even if the intent was valid when created.
        if (!merchantAccess.lockIfActive(merchantId)) {
            throw ApiException.conflict("merchant_not_active", "Merchant is not active");
        }
        long amount = db.sql("""
                SELECT amount_pesewas FROM ghana_card_claim_intent
                WHERE id = :claim AND merchant_id = :merchant
                """).param("claim", claimId).param("merchant", merchantId).query(Long.class).single();
        if (expired(claimId)) throw ApiException.conflict("claim_expired", "Claim has expired");
        killSwitch.requirePayoutsAllowed(merchantId);

        String available = Ledger.code("merchant", merchantId, "available", Ledger.GHS);
        String reserved = ledger.open("merchant", merchantId, HOLD_BUCKET, Ledger.GHS);
        var posted = ledger.post(Ledger.Posting.of("claim-reserve", claimId.toString(), "ghana_card_claim_reservation",
                List.of(Leg.debit(available, amount), Leg.credit(reserved, amount))));
        // The ledger could have waited on a balance lock. Do not keep a new hold after expiry.
        if (expired(claimId)) throw ApiException.conflict("claim_expired", "Claim has expired");
        db.sql("INSERT INTO ghana_card_claim_hold (claim_id, reservation_tx) VALUES (:claim, :tx)")
                .param("claim", claimId).param("tx", posted.transactionId()).update();
        return new Receipt(claimId, Status.RESERVED, posted.transactionId(), null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Receipt releaseExpired(UUID merchantId, UUID claimId) {
        lockClaim(merchantId, claimId);
        var existing = receipt(claimId);
        if (existing == null) throw ApiException.conflict("claim_unfunded", "Claim has no reservation");
        if (existing.status() == Status.EXPIRED_RELEASED) return existing;
        if (!expired(claimId)) throw ApiException.conflict("claim_not_expired", "Claim has not expired");

        // A full inverse of the original journal entry, not a caller-supplied destination or amount.
        // No payout or irreversible redemption path exists yet. Future conversion must use the same lock
        // and make the hold non-releasable once a payout may have been sent.
        var released = ledger.reverse(existing.reservationTx(), "claim-expiry-release", claimId.toString(),
                "Expired Ghana Card claim");
        db.sql("INSERT INTO ghana_card_claim_hold_release (claim_id, release_tx) VALUES (:claim, :tx)")
                .param("claim", claimId).param("tx", released.transactionId()).update();
        return new Receipt(claimId, Status.EXPIRED_RELEASED, existing.reservationTx(), released.transactionId());
    }

    record Reconciliation(long openClaimsPesewas, long reservedLedgerPesewas) {
        boolean balanced() { return openClaimsPesewas == reservedLedgerPesewas; }
    }

    // A consistent snapshot across the claim and ledger modules.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Reconciliation reconcile(UUID merchantId) {
        Objects.requireNonNull(merchantId, "merchantId");
        long expected = db.sql("""
                SELECT COALESCE(SUM(i.amount_pesewas), 0)::bigint
                FROM ghana_card_claim_hold h
                JOIN ghana_card_claim_intent i ON i.id = h.claim_id
                LEFT JOIN ghana_card_claim_hold_release r ON r.claim_id = h.claim_id
                WHERE i.merchant_id = :merchant AND r.claim_id IS NULL
                """).param("merchant", merchantId).query(Long.class).single();
        long actual = ledger.rawBalance(Ledger.code("merchant", merchantId, HOLD_BUCKET, Ledger.GHS));
        return new Reconciliation(expected, actual);
    }

    private void lockClaim(UUID merchantId, UUID claimId) {
        Objects.requireNonNull(merchantId, "merchantId");
        Objects.requireNonNull(claimId, "claimId");
        if (db.sql("SELECT 1 FROM ghana_card_claim_intent WHERE id = :claim AND merchant_id = :merchant")
                .param("claim", claimId).param("merchant", merchantId).query(Integer.class).optional().isEmpty()) {
            throw ApiException.notFound("Unknown claim");
        }
        // Intent and accounting records stay append-only even for the Core database application role.
        db.sql("""
                SELECT 1 FROM pg_advisory_xact_lock(hashtextextended(
                    'elepay:ghana-card-claim:' || CAST(:claim AS text), 0))
                """).param("claim", claimId).query(Integer.class).single();
    }

    private boolean expired(UUID claimId) {
        return db.sql("SELECT expires_at <= clock_timestamp() FROM ghana_card_claim_intent WHERE id = :claim")
                .param("claim", claimId).query(Boolean.class).single();
    }

    private Receipt receipt(UUID claimId) {
        return db.sql("""
                SELECT h.reservation_tx, r.release_tx
                FROM ghana_card_claim_hold h
                LEFT JOIN ghana_card_claim_hold_release r ON r.claim_id = h.claim_id
                WHERE h.claim_id = :claim
                """).param("claim", claimId).query((rs, row) -> {
            UUID release = rs.getObject(2, UUID.class);
            return new Receipt(claimId, release == null ? Status.RESERVED : Status.EXPIRED_RELEASED,
                    rs.getObject(1, UUID.class), release);
        }).optional().orElse(null);
    }
}
