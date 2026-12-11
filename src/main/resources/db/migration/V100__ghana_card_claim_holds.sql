-- Held claim funds are segregated from ordinary payout and checkout reservations.
ALTER TABLE ledger_account DROP CONSTRAINT ledger_account_bucket_check;
ALTER TABLE ledger_account ADD CONSTRAINT ledger_account_bucket_check CHECK (bucket IN (
    'available', 'pending', 'reserved', 'clearing', 'revenue', 'suspense', 'refunds_in_flight', 'disputes',
    'rail_fees', 'fx_clearing', 'fx_in_flight', 'deferred_revenue', 'revenue_earned',
    'operating', 'holding', 'rewards', 'cross_cell_in_transit', 'claim_reserved'
));

CREATE TABLE ghana_card_claim_hold (
    claim_id UUID PRIMARY KEY REFERENCES ghana_card_claim_intent(id),
    reservation_tx UUID NOT NULL UNIQUE REFERENCES journal_transaction(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp()
);

CREATE TABLE ghana_card_claim_hold_release (
    claim_id UUID PRIMARY KEY REFERENCES ghana_card_claim_hold(claim_id),
    release_tx UUID NOT NULL UNIQUE REFERENCES journal_transaction(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp()
);
