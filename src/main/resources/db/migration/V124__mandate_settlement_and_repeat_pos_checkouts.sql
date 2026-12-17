-- Mandate charges credit the merchant's pending balance; settlement now moves them to available after the
-- merchant's settlement delay, exactly once. Charges already collected are picked up by the next settlement run.
ALTER TABLE mandate_charge
    ADD COLUMN paid_at timestamptz,
    ADD COLUMN settlement_batch uuid REFERENCES settlement_batch(id);
UPDATE mandate_charge SET paid_at = created_at WHERE status = 'succeeded';
CREATE INDEX mandate_charge_unsettled_idx ON mandate_charge (paid_at)
    WHERE status = 'succeeded' AND settlement_batch IS NULL;

-- One bill may take several digital payments one after another, but only one may be open at a time.
DROP INDEX IF EXISTS pos_checkout_one_active;
CREATE UNIQUE INDEX pos_checkout_one_active
    ON pos_checkout_link (order_id, COALESCE(split_key, '')) WHERE status = 'open';

-- The ceiling is the console setting checkout.max_reserve_bps; the table only keeps the value a valid share.
ALTER TABLE marketplace_fee_schedule DROP CONSTRAINT IF EXISTS marketplace_fee_schedule_reserve_bps_check;
ALTER TABLE marketplace_fee_schedule ADD CONSTRAINT marketplace_fee_schedule_reserve_bps_check
    CHECK (reserve_bps BETWEEN 0 AND 10000);
ALTER TABLE marketplace_fee_rule DROP CONSTRAINT IF EXISTS marketplace_fee_rule_reserve_bps_check;
ALTER TABLE marketplace_fee_rule ADD CONSTRAINT marketplace_fee_rule_reserve_bps_check
    CHECK (reserve_bps BETWEEN 0 AND 10000);
