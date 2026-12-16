package com.elepay.rails;

import java.util.UUID;

/**
 * Published synchronously inside the transaction that records a terminal
 * rail status, so listeners' ledger postings commit atomically with it.
 */
public final class RailEvents {
    private RailEvents() {}

    public record Succeeded(UUID railTxId, String rail, String direction, String purpose, UUID purposeId,
                            long amount, long railFee) {}

    public record Failed(UUID railTxId, String rail, String direction, String purpose, UUID purposeId,
                         long amount, String reason) {}

    /** A previously succeeded payout or refund came back from the receiving network. */
    public record Returned(UUID railTxId, String rail, String direction, String purpose, UUID purposeId,
                           long amount, String reason) {}

    /**
     * A rail reported SUCCEEDED for a transaction already recorded as failed. Published once per rail
     * transaction (the first time), inside the transaction that records it, so owning modules can take back
     * funds a failure had released. The rail transaction itself stays {@code failed}.
     *
     * @param reportedAmount what the rail says moved; may differ from {@code amount} or be null
     */
    public record LateSucceeded(UUID railTxId, String rail, String direction, String purpose, UUID purposeId,
                                long amount, Long reportedAmount, String railReference) {}

    /** A rail reported SUCCEEDED with mismatched amount, currency, or missing rail reference. */
    public record Mismatch(UUID railTxId, String rail, String direction, String purpose, UUID purposeId,
                           long expectedAmount, Long reportedAmount, String reportedCurrency, String reason) {}
}
