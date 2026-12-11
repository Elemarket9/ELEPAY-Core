-- Flyway afterMigrate callback: least-privilege ownership and grants (audit finding 6.1).
--
-- Runs after every `migrate`, so tables added by future migrations are covered automatically.
-- It does nothing unless the session setting elepay.least_privilege is 'true': the one-shot migrate runner
-- sets it with a Flyway init SQL. Any other Flyway run (sandbox, dev, tests, tools) leaves databases as before.
-- A session setting is used rather than a Flyway placeholder so Flyway runs that know nothing about it still work.
--
-- When enabled it requires the roles created by deploy/postgres/init/10-elepay-roles.sh and:
--   1. hands ownership of the public schema and every ELEPAY table, sequence and function to elepay_owner
--      (event-trigger functions and extension members stay with the superuser that created them);
--   2. gives elepay_app SELECT, INSERT, UPDATE on operational tables, DELETE only on the tables the
--      application actually deletes from, and SELECT, INSERT only on the immutable ledger and audit tables;
--   3. makes the three maintenance functions the app calls SECURITY DEFINER, so the app can prune and create
--      partitions without DDL or DELETE rights of its own.
-- Everything runs in one DO block, so the grants change atomically.
DO $elepay_least_privilege$
DECLARE
    r          record;
    t          text;
    immutable  text[] := ARRAY[
        'ledger_move', 'ledger_operation', 'journal_transaction', 'journal_entry', 'audit_log',
        'audit_checkpoint', 'integrity_key', 'ghana_card_claim_intent',
        'ghana_card_claim_hold', 'ghana_card_claim_hold_release'];
    -- Every table the application issues DELETE against (grep "DELETE FROM" in src/main/java).
    deletable  text[] := ARRAY[
        'custodian_daily_outflow', 'distributed_lock', 'loan_repayment_schedule', 'marketplace_fee_rule',
        'merchant_delegation', 'merchant_kill_switch', 'merchant_member', 'payout_global_velocity_window',
        'platform_seller_payout_policy', 'pos_cart_held', 'pos_eod_reconciliation_line', 'pos_order_split',
        'request_nonce', 'restaurant_kds_action', 'restaurant_station_route', 'ussd_session'];
    -- Managed only by SECURITY DEFINER ledger triggers (V89); the app gets no direct access.
    no_access  text[] := ARRAY['journal_tx_in_progress'];
    maintenance text[] := ARRAY[
        'ensure_monthly_partitions(integer)',
        'prune_idempotent_requests(integer, integer)',
        'archive_published_outbox_events(integer, integer)'];
BEGIN
    IF coalesce(current_setting('elepay.least_privilege', true), '') <> 'true' THEN
        RETURN;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'elepay_owner')
       OR NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'elepay_app') THEN
        RAISE EXCEPTION 'elepay.least_privilege is enabled but roles elepay_owner/elepay_app are missing; '
            'run deploy/postgres/init/10-elepay-roles.sh first';
    END IF;
    IF (SELECT rolsuper FROM pg_roles WHERE rolname = 'elepay_app') THEN
        RAISE EXCEPTION 'elepay_app must not be a superuser';
    END IF;

    -- 1. Ownership --------------------------------------------------------------------------------
    EXECUTE 'ALTER SCHEMA public OWNER TO elepay_owner';

    FOR r IN
        SELECT c.relname, c.relkind
        FROM pg_class c
        JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public'
          AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
          AND c.relowner <> 'elepay_owner'::regrole
          AND NOT EXISTS (SELECT 1 FROM pg_depend d
                          WHERE d.classid = 'pg_class'::regclass AND d.objid = c.oid AND d.deptype = 'e')
    LOOP
        EXECUTE format('ALTER %s public.%I OWNER TO elepay_owner',
                       CASE r.relkind WHEN 'v' THEN 'VIEW'
                                      WHEN 'm' THEN 'MATERIALIZED VIEW'
                                      WHEN 'f' THEN 'FOREIGN TABLE'
                                      ELSE 'TABLE' END,
                       r.relname);
    END LOOP;

    -- Sequences owned by a column moved with their table above; the rest are moved here.
    FOR r IN
        SELECT c.relname
        FROM pg_class c
        JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public'
          AND c.relkind = 'S'
          AND c.relowner <> 'elepay_owner'::regrole
          AND NOT EXISTS (SELECT 1 FROM pg_depend d
                          WHERE d.classid = 'pg_class'::regclass AND d.objid = c.oid
                            AND d.deptype IN ('a', 'i', 'e'))
    LOOP
        EXECUTE format('ALTER SEQUENCE public.%I OWNER TO elepay_owner', r.relname);
    END LOOP;

    FOR r IN
        SELECT p.oid::regprocedure AS signature
        FROM pg_proc p
        JOIN pg_namespace n ON n.oid = p.pronamespace
        WHERE n.nspname = 'public'
          AND p.prokind IN ('f', 'p')
          AND p.prorettype <> 'event_trigger'::regtype
          AND p.proowner <> 'elepay_owner'::regrole
          AND NOT EXISTS (SELECT 1 FROM pg_depend d
                          WHERE d.classid = 'pg_proc'::regclass AND d.objid = p.oid AND d.deptype = 'e')
    LOOP
        EXECUTE format('ALTER ROUTINE %s OWNER TO elepay_owner', r.signature);
    END LOOP;

    -- 2. Table privileges for elepay_app (reset, then grant) -------------------------------------------
    EXECUTE 'REVOKE ALL ON ALL TABLES IN SCHEMA public FROM elepay_app';
    EXECUTE 'GRANT SELECT, INSERT, UPDATE ON ALL TABLES IN SCHEMA public TO elepay_app';

    FOREACH t IN ARRAY deletable LOOP
        IF to_regclass('public.' || quote_ident(t)) IS NOT NULL THEN
            EXECUTE format('GRANT DELETE ON public.%I TO elepay_app', t);
        END IF;
    END LOOP;

    -- Immutable ledger and audit tables, including every partition: SELECT and INSERT only.
    FOREACH t IN ARRAY immutable LOOP
        IF to_regclass('public.' || quote_ident(t)) IS NOT NULL THEN
            -- pg_partition_tree() returns no rows for a plain table, so include the table itself.
            FOR r IN SELECT ('public.' || quote_ident(t))::regclass AS rel
                     UNION
                     SELECT relid::regclass FROM pg_partition_tree(('public.' || quote_ident(t))::regclass) LOOP
                EXECUTE format('REVOKE UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON %s FROM elepay_app', r.rel);
                EXECUTE format('GRANT SELECT, INSERT ON %s TO elepay_app', r.rel);
            END LOOP;
        END IF;
    END LOOP;

    FOREACH t IN ARRAY no_access LOOP
        IF to_regclass('public.' || quote_ident(t)) IS NOT NULL THEN
            EXECUTE format('REVOKE ALL ON public.%I FROM elepay_app', t);
        END IF;
    END LOOP;

    -- Flyway history: read-only, so the app can run `validate` at boot (elepay.flyway.mode=validate).
    IF to_regclass('public.flyway_schema_history') IS NOT NULL THEN
        EXECUTE 'REVOKE ALL ON public.flyway_schema_history FROM elepay_app';
        EXECUTE 'GRANT SELECT ON public.flyway_schema_history TO elepay_app';
    END IF;

    -- 3. Sequences and functions ----------------------------------------------------------------------
    EXECUTE 'REVOKE ALL ON ALL SEQUENCES IN SCHEMA public FROM elepay_app';
    EXECUTE 'GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO elepay_app';

    FOREACH t IN ARRAY maintenance LOOP
        IF to_regprocedure('public.' || t) IS NOT NULL THEN
            EXECUTE format('ALTER FUNCTION public.%s SECURITY DEFINER SET search_path = public, pg_temp', t);
            EXECUTE format('REVOKE ALL ON FUNCTION public.%s FROM PUBLIC', t);
            EXECUTE format('GRANT EXECUTE ON FUNCTION public.%s TO elepay_app', t);
        END IF;
    END LOOP;
END
$elepay_least_privilege$;
