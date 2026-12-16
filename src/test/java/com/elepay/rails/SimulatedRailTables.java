package com.elepay.rails;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Creates the simulators' scratch tables, which exist only where the simulators do. */
@Component
@Profile({"dev", "test", "sandbox"})
class SimulatedRailTables {
    SimulatedRailTables(JdbcClient db) {
        // Serialised: CREATE TABLE IF NOT EXISTS can still collide when two contexts start together.
        db.sql("""
                DO $$ BEGIN
                    PERFORM pg_advisory_xact_lock(hashtext('elepay-simulated-rail-tables'));
                    CREATE TABLE IF NOT EXISTS simulated_rail_txn (
                        reference text PRIMARY KEY, direction text NOT NULL, amount bigint NOT NULL, msisdn text,
                        outcome text NOT NULL, status text NOT NULL, created_at timestamptz NOT NULL DEFAULT now());
                    CREATE TABLE IF NOT EXISTS simulated_fx_partner (
                        reference text PRIMARY KEY, quote_ref text NOT NULL, status text NOT NULL,
                        created_at timestamptz NOT NULL DEFAULT now());
                END $$""").update();
    }
}
