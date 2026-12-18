package com.elepay.rails;

import java.time.OffsetDateTime;

/**
 * An approved GHS inbound collection adapter, not an issuer in ELEPAY. Implementations must
 * use the stable ELEPAY reference as the partner idempotency key and preserve it for queries
 * and callbacks. They must authenticate each report, distinguish account assignment from
 * a completed bank credit, and echo the original assignment and unique bank credit IDs.
 * No new accounts may be issued after the requested expiry.
 */
public interface TemporaryBankAccountRail extends PaymentRail {
    record AccountRequest(String reference, long amount, String currency, OffsetDateTime expiresAt) {}

    record Assignment(String id, String bankName, String accountName, String accountNumber, OffsetDateTime expiresAt,
                      TransferQr qr) {
        public Assignment(String id, String bankName, String accountName, String accountNumber, OffsetDateTime expiresAt) {
            this(id, bankName, accountName, accountNumber, expiresAt, null);
        }
    }

    /**
     * Optional payment QR obtained from the issuer as part of this exact assignment; callers must
     * never manufacture one. The approved adapter must verify the issuer's binding of the encoded
     * payment recipient to the assigned account, amount, currency and expiry before forwarding it.
     * Generic EMV tags do not prove who receives the payment.
     */
    record TransferQr(String assignmentId, String accountNumber, long amount, String currency,
                      OffsetDateTime expiresAt, String payload) {}

    record Credit(String assignmentId, OffsetDateTime creditedAt) {}

    /** A verified partner assertion that this reference has never issued, or closed without any credits. */
    record NoCredit(String assignmentId) {}

    Result provisionTemporaryAccount(AccountRequest request);

    @Override
    default boolean supports(String direction, String channel, String network) {
        return "charge".equals(direction) && "bank".equals(channel);
    }

    @Override
    default Result charge(Charge charge) {
        return Result.unavailable("Use the temporary bank account checkout flow");
    }

    @Override
    default Result payout(Payout payout) {
        return Result.unavailable("This inbound rail does not send payouts");
    }

    @Override
    default Result refund(Refund refund) {
        return Result.unavailable("Bank transfer returns require reviewed reconciliation");
    }
}
