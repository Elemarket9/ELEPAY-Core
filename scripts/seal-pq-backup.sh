#!/usr/bin/env bash
# Stream a backup into an age hybrid envelope. No plaintext temporary file.
set -euo pipefail
umask 077

if [[ $# -lt 3 || $2 != -- ]]; then
    echo 'Usage: seal-pq-backup.sh OUTPUT.age -- backup-command [arguments...]' >&2
    exit 2
fi
output=$1
shift 2
case "$output" in *.age) ;; *) echo 'Output must end in .age' >&2; exit 2;; esac
recipient=${ELEPAY_BACKUP_PQ_RECIPIENT:?configure an age hybrid public recipient}
if [[ ! "$recipient" =~ ^age1pq1[0-9a-z]+$ ]]; then
    echo 'A native hybrid age recipient is required; classical recipients are refused' >&2
    exit 2
fi

# The staging file contains ciphertext only. A failed producer never publishes an incomplete backup.
tmp=$(mktemp -- "$(dirname -- "$output")/.elepay-age.XXXXXXXX")
trap 'rm -f -- "$tmp"' EXIT
"$@" | age --encrypt --recipient "$recipient" --output "$tmp"
# Atomic no-overwrite publication on the same filesystem. Keep previous recovery points untouched.
ln -T -- "$tmp" "$output"
