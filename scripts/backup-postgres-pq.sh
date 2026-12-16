#!/usr/bin/env bash
set -euo pipefail
: "${PGHOST:?set the verified database host}"
: "${PGDATABASE:?set the database name}"
: "${PGUSER:?set a least-privilege backup user}"
: "${PGSSLROOTCERT:?set the trusted CA file}"
if [[ ! "$PGHOST" =~ ^[A-Za-z0-9][A-Za-z0-9.:-]*$ ]]; then
    echo 'PGHOST must name one TCP server; Unix sockets are refused' >&2
    exit 2
fi
if [[ ! "$PGDATABASE" =~ ^[A-Za-z0-9_]+$ ]]; then
    echo 'PGDATABASE must be a database name, not a connection string' >&2
    exit 2
fi
# Keep connection settings unambiguous; use PGPASSFILE or a separately mounted client identity.
unset PGSERVICE PGSERVICEFILE PGHOSTADDR
export PGSSLMODE=verify-full PGGSSENCMODE=disable
exec "$(dirname -- "$0")/seal-pq-backup.sh" "$@" -- pg_dump --no-password --format=custom
