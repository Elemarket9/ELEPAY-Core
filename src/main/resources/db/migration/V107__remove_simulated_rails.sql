-- The simulated networks live only in the test suite, so production keeps nothing that belongs to them.

-- 'sandbox' was seeded as the backup route for every network. No live adapter has that name.
UPDATE rail_route_config SET secondary_rail = NULL WHERE secondary_rail = 'sandbox';
UPDATE rail_route_config SET enabled = false WHERE primary_rail = 'sandbox';
ALTER TABLE rail_route_config ADD CONSTRAINT rail_route_config_live_rails
    CHECK ((primary_rail <> 'sandbox' OR NOT enabled) AND (secondary_rail IS NULL OR secondary_rail <> 'sandbox'));

-- Scratch state of the simulators. The test suite creates its own copies.
DROP TABLE IF EXISTS simulated_rail_txn;
DROP TABLE IF EXISTS simulated_fx_partner;

-- The unused system:clearing:sandbox accounts stay: the ledger never deletes an account. RealMoneyCheck
-- refuses to start production if anything was ever posted to them.
