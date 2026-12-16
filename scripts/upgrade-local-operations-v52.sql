-- One-time upgrade for installations that applied the previous V52 only.
-- Back up the database and stop all old instances first. Run as the migration
-- owner in the application schema, then run the normal Flyway migration and
-- validation. New installations skip this file. Historical data stays intact.
DO $upgrade$
DECLARE
    applied integer;
BEGIN
    LOCK TABLE flyway_schema_history IN EXCLUSIVE MODE;
    SELECT checksum INTO STRICT applied FROM flyway_schema_history
        WHERE version = '52' AND type = 'SQL' AND success;
    IF applied = -469823016 THEN RETURN; END IF;
    IF applied <> -2082364507 OR applied IS NULL THEN
        RAISE EXCEPTION 'Unexpected V52 checksum. Review migration history before proceeding.';
    END IF;
    -- The original schema contains every field needed by local operations.
    PERFORM id, status FROM consumer_complaint LIMIT 0;
    PERFORM id, terminal_id, status FROM device_event LIMIT 0;
    PERFORM channel FROM wallet_operation LIMIT 0;
    PERFORM channel FROM checkout LIMIT 0;
    PERFORM city, region, country FROM pos_terminal LIMIT 0;
    UPDATE flyway_schema_history
       SET description = 'local operations', script = 'V52__local_operations.sql', checksum = -469823016
     WHERE version = '52' AND checksum = applied AND success AND type = 'SQL';
END
$upgrade$;
