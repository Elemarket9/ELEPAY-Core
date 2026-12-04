# PostgreSQL roles for production

Audit finding 6.1: the application used to connect as the PostgreSQL bootstrap superuser. A superuser can run `SET session_replication_role = replica` and so bypass every append-only and double-entry trigger. Production now uses three roles plus the bootstrap superuser:

| Role | Login | Used by | Privileges |
| --- | --- | --- | --- |
| bootstrap (`ELEPAY_DB_SUPERUSER`, default `postgres`) | yes | nobody (break-glass) | superuser |
| `elepay_owner` | no | owns the `public` schema and every ELEPAY table, sequence and function | owner |
| `elepay_migrator` | yes | the one-shot `elepay-migrate` service only | superuser¹ |
| `elepay_app` | yes | the long-running app | `SELECT, INSERT` on `ledger_move`, `ledger_operation`, `journal_transaction`, `journal_entry`, `audit_log`, `audit_checkpoint`, `integrity_key` (and their partitions); `SELECT, INSERT, UPDATE` on operational tables; `DELETE` only on the 16 tables the code deletes from; `SELECT` on `flyway_schema_history`; `EXECUTE` on the three maintenance functions; member of `pg_monitor` |

¹ Migrations V49, V74 and V89 create `EVENT TRIGGER`s, which PostgreSQL allows only for superusers. Its password goes only to the migration job, never to the app.

- `init/10-elepay-roles.sh` creates the roles and sets their passwords. It is idempotent, and re-running it rotates passwords.
- `src/main/resources/db/migration/afterMigrate.sql` runs after every migration. It hands ownership to `elepay_owner` and re-applies `elepay_app`'s grants, so new tables are covered automatically. It only acts when the session setting `elepay.least_privilege` is `true`, which the migrate job (and prod config) set; any other Flyway run is unaffected.
- At boot, `ProductionSafetyCheck` refuses to start if the app's role is a superuser, has `CREATEROLE` or `BYPASSRLS`, owns any table, or is a member of `elepay_owner`.

## New deployment

Set the variables below and run `docker compose -f deploy/docker-compose.prod.yml up -d`. The init script runs on the empty volume, `elepay-migrate` applies the migrations, and then `elepay` starts as `elepay_app`.

| Variable | Purpose |
| --- | --- |
You choose all of these passwords yourself; nothing generates them for you. Use a different password for each
role. The setup script refuses `ELEPAY_DB_PASSWORD` and `ELEPAY_FLYWAY_PASSWORD` if they are shorter than 24
characters. Symbols are fine; if one contains `$`, quote it in your `.env` file or shell (`'...'`).

| `ELEPAY_DB_SUPERUSER_PASSWORD` | bootstrap superuser password (new) |
| `ELEPAY_DB_SUPERUSER` | bootstrap superuser name, default `postgres` (new, optional) |
| `ELEPAY_FLYWAY_PASSWORD` | `elepay_migrator` password, 24+ characters (new) |
| `ELEPAY_DB_PASSWORD` | now the `elepay_app` password, 24+ characters |
| `ELEPAY_DB_USER` | no longer read by the compose file: the app always uses `elepay_app` |

## Existing deployment (data volume already initialised)

The init script does not run again on an existing volume, so run it by hand once. Do this in a maintenance window.

```bash
cd deploy
# 1. Keep your current superuser as the bootstrap account: it is the old ELEPAY_DB_USER / ELEPAY_DB_PASSWORD.
export ELEPAY_DB_SUPERUSER="$OLD_ELEPAY_DB_USER" ELEPAY_DB_SUPERUSER_PASSWORD="$OLD_ELEPAY_DB_PASSWORD"
# Your own passwords, 24+ characters each (or generate them, e.g. `openssl rand -base64 33`).
export ELEPAY_DB_PASSWORD='your-own-app-password-24+chars' ELEPAY_FLYWAY_PASSWORD='your-own-migrator-password-24+chars'

# 2. Create the roles in the running database.
docker compose -f docker-compose.prod.yml exec -T \
  -e POSTGRES_USER="$ELEPAY_DB_SUPERUSER" \
  -e ELEPAY_APP_DB_PASSWORD="$ELEPAY_DB_PASSWORD" -e ELEPAY_FLYWAY_PASSWORD="$ELEPAY_FLYWAY_PASSWORD" \
  postgres bash -s < postgres/init/10-elepay-roles.sh

# 3. Hand over ownership and apply grants (the afterMigrate callback runs even with no pending migrations).
docker compose -f docker-compose.prod.yml run --rm elepay-migrate

# 4. Restart the app as elepay_app.
docker compose -f docker-compose.prod.yml up -d elepay
```

To check the result, `SELECT rolsuper FROM pg_roles WHERE rolname = 'elepay_app'` should return `f`, and the app log should show no `Unsafe production configuration` error.

## Forwarded headers (finding 6.3)

`server.tomcat.remoteip.internal-proxies` defaults to `ELEPAY_TRUSTED_PROXIES`, which Tomcat 11 reads as a CIDR list. Set `ELEPAY_TRUSTED_PROXIES` to the nginx edge's address as the app sees it, with single hosts written as `/32`. With nginx on the same host proxying to `127.0.0.1:8080`, that is the `edge_egress` gateway (`172.30.240.1/32` by default). Docker's userland proxy settings can change the observed peer, so confirm it from the app's access log on first deploy. Set `ELEPAY_TOMCAT_INTERNAL_PROXIES` only to override it. Boot fails if the value is blank, Tomcat's default, or broader than the trusted list.
