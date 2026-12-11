package com.elepay.payout.claim;

import com.elepay.common.ApiException;
import com.elepay.merchant.MerchantAccess;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Internal persistence for unfunded domestic GHS claims. No HTTP entry point or ledger access.
 * Future callers must supply an already authorized merchant and an identity-service HMAC tag,
 * never a raw or unkeyed Ghana Card identifier. Call at the read-committed transaction boundary.
 * This store verifies merchant status, not the caller’s authorization to act as that merchant.
 */
@Repository
class ClaimIntentStore {
    private final JdbcClient db;
    private final MerchantAccess merchantAccess;

    ClaimIntentStore(JdbcClient db, MerchantAccess merchantAccess) {
        this.db = db;
        this.merchantAccess = merchantAccess;
    }

    record Receipt(UUID claimId, long amountPesewas, OffsetDateTime expiresAt) {}

    private record Stored(Receipt receipt, int keyVersion, byte[] tag) {}

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Receipt create(UUID merchantId, UUID clientReference, int keyVersion, byte[] recipientTag,
                          long amountPesewas, OffsetDateTime expiresAt) {
        Objects.requireNonNull(merchantId, "merchantId");
        Objects.requireNonNull(clientReference, "clientReference");
        Objects.requireNonNull(expiresAt, "expiresAt");
        if (keyVersion <= 0 || recipientTag == null || recipientTag.length != 32 || amountPesewas <= 0
                || expiresAt.getNano() % 1_000 != 0) {
            throw ApiException.badRequest("invalid_claim_intent", "Invalid protected claim terms");
        }
        byte[] tag = recipientTag.clone();
        OffsetDateTime expiry = expiresAt.withOffsetSameInstant(ZoneOffset.UTC);
        if (merchantAccess.lockIfActive(merchantId)) {
            var inserted = db.sql("""
                    INSERT INTO ghana_card_claim_intent
                        (id, merchant_id, client_reference, identity_key_version, recipient_tag, amount_pesewas, expires_at)
                    SELECT :id, :merchant, :reference, :keyVersion, :tag, :amount, :expiry
                    WHERE :expiry > statement_timestamp()
                    ON CONFLICT (merchant_id, client_reference) DO NOTHING
                    RETURNING id, amount_pesewas, expires_at
                    """)
                    .param("id", UUID.randomUUID()).param("merchant", merchantId).param("reference", clientReference)
                    .param("keyVersion", keyVersion).param("tag", tag).param("amount", amountPesewas).param("expiry", expiry)
                    .query((rs, row) -> new Receipt(rs.getObject(1, UUID.class), rs.getLong(2),
                            rs.getObject(3, OffsetDateTime.class))).optional();
            if (inserted.isPresent()) return inserted.get();
        }

        // A separate read-committed statement can see a concurrent winner after the unique index wait.
        // Exact replays still return the original reference after expiry or merchant suspension.
        var stored = db.sql("""
                SELECT id, amount_pesewas, expires_at, identity_key_version, recipient_tag
                FROM ghana_card_claim_intent
                WHERE merchant_id = :merchant AND client_reference = :reference
                """)
                .param("merchant", merchantId).param("reference", clientReference)
                .query((rs, row) -> new Stored(new Receipt(rs.getObject(1, UUID.class), rs.getLong(2),
                        rs.getObject(3, OffsetDateTime.class)), rs.getInt(4), rs.getBytes(5)))
                .optional()
                .orElseThrow(() -> ApiException.conflict("claim_not_admitted",
                        "A new claim requires an active merchant and a future expiry"));
        if (stored.keyVersion() != keyVersion || stored.receipt().amountPesewas() != amountPesewas
                || !stored.receipt().expiresAt().isEqual(expiry) || !MessageDigest.isEqual(stored.tag(), tag)) {
            throw ApiException.conflict("claim_reference_conflict", "Claim reference is already bound to different terms");
        }
        return stored.receipt();
    }
}
