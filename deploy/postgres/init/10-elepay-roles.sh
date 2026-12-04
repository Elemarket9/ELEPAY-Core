#!/usr/bin/env bash
# ELEPAY least-privilege PostgreSQL roles (audit finding 6.1).
#
# Runs automatically from /docker-entrypoint-initdb.d/ the first time the postgres container starts with an
# empty data volume. It is idempotent, so it can also be run by hand against an EXISTING database (see
# deploy/postgres/README.md) and re-run to rotate passwords.
#
# Roles:
#   elepay_owner     NOLOGIN. Owns the public schema and every ELEPAY table, sequence and function.
#                    Ownership is handed over by the Flyway afterMigrate callback after each migration run.
#   elepay_migrator  LOGIN. Runs Flyway, only from the one-shot `elepay-migrate` service. It must be a
#                    superuser because migrations V49, V74 and V89 create EVENT TRIGGERs, which PostgreSQL
#                    reserves to superusers. Its password is never given to the long-running app container.
#   elepay_app       LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS NOREPLICATION. The runtime role.
#                    Table grants are applied by the afterMigrate callback (SELECT/INSERT only on the
#                    immutable ledger and audit tables). Member of pg_monitor so replication health checks
#                    can read pg_stat_replication.
#
# Required environment (passed to the postgres service in deploy/docker-compose.prod.yml):
#   POSTGRES_USER, POSTGRES_DB        set by the official image
#   ELEPAY_APP_DB_PASSWORD            password for elepay_app
#   ELEPAY_FLYWAY_PASSWORD            password for elepay_migrator
set -euo pipefail

: "${POSTGRES_DB:?POSTGRES_DB is required}"
: "${ELEPAY_APP_DB_PASSWORD:?ELEPAY_APP_DB_PASSWORD is required}"
: "${ELEPAY_FLYWAY_PASSWORD:?ELEPAY_FLYWAY_PASSWORD is required}"

if [ "${#ELEPAY_APP_DB_PASSWORD}" -lt 24 ] || [ "${#ELEPAY_FLYWAY_PASSWORD}" -lt 24 ]; then
  echo "ELEPAY_APP_DB_PASSWORD and ELEPAY_FLYWAY_PASSWORD must each be at least 24 characters" >&2
  exit 1
fi

psql -v ON_ERROR_STOP=1 \
     --username "${POSTGRES_USER:-postgres}" \
     --dbname "$POSTGRES_DB" \
     --set app_password="$ELEPAY_APP_DB_PASSWORD" \
     --set migrator_password="$ELEPAY_FLYWAY_PASSWORD" \
     --set db_name="$POSTGRES_DB" <<'SQL'
-- Create the roles if they are missing, then (re)assert their attributes and passwords.
SELECT 'CREATE ROLE elepay_owner NOLOGIN'
 WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'elepay_owner') \gexec
SELECT 'CREATE ROLE elepay_migrator LOGIN'
 WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'elepay_migrator') \gexec
SELECT 'CREATE ROLE elepay_app LOGIN'
 WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'elepay_app') \gexec

ALTER ROLE elepay_owner NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
ALTER ROLE elepay_migrator LOGIN SUPERUSER NOREPLICATION;
ALTER ROLE elepay_app LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS INHERIT
    CONNECTION LIMIT 200;
SELECT format('ALTER ROLE elepay_migrator PASSWORD %L', :'migrator_password') \gexec
SELECT format('ALTER ROLE elepay_app PASSWORD %L', :'app_password') \gexec

-- elepay_app must never hold, or be able to assume, the owner role.
SELECT 'REVOKE elepay_owner FROM elepay_app'
 WHERE pg_has_role('elepay_app', 'elepay_owner', 'MEMBER') \gexec
GRANT pg_monitor TO elepay_app;

-- Database and schema level privileges.
SELECT format('REVOKE CREATE, TEMPORARY ON DATABASE %I FROM PUBLIC', :'db_name') \gexec
SELECT format('GRANT CONNECT, TEMPORARY ON DATABASE %I TO elepay_app', :'db_name') \gexec
SELECT format('GRANT CONNECT, TEMPORARY, CREATE ON DATABASE %I TO elepay_migrator', :'db_name') \gexec
ALTER SCHEMA public OWNER TO elepay_owner;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO elepay_app;
SQL

echo "ELEPAY roles ready: elepay_owner (NOLOGIN), elepay_migrator (Flyway only), elepay_app (runtime)"
