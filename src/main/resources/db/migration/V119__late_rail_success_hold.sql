-- A rail can report SUCCEEDED for a transaction ELEPAY already recorded as failed (a late or contradictory result).
-- The money did move, so the owner's released funds are moved to a hold (payouts) or the collected funds are kept
-- in suspense (charges). late_success_at records that this was done once, so a replayed callback or status query
-- changes nothing; the reported amount and reference are kept for the operations review.
ALTER TABLE rail_transaction
    ADD COLUMN late_success_at             timestamptz,
    ADD COLUMN late_success_amount         bigint,
    ADD COLUMN late_success_rail_reference text;

CREATE INDEX rail_transaction_late_success ON rail_transaction (late_success_at)
    WHERE late_success_at IS NOT NULL;

