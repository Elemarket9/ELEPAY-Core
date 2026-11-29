# KDS + POS launch audit probes

Black-box probes run against a live ELEPAY server (sandbox or staging), using only the public HTTP API.
Standard library only. Each run creates fresh merchants, so it is safe to repeat.

| Script | What it attacks | Pass criteria |
|---|---|---|
| `authz_probe.py ../../docs/openapi.json` | Every `/v1/pos`, `/v1/restaurant`, `/v1/inventory` route with merchant A's real IDs, called as another merchant's owner, anonymously, and as A's own paired kitchen tablet | 0 findings: no 2xx outside the kitchen allowlist, no 5xx |
| `authz_probe.py ../../docs/openapi.json nulls` | The same routes as the rightful owner, with optional fields sent as `null` (as the apps do) | 0 findings: no 5xx |
| `money_probe.py` | Price tampering, fractional/negative quantities, negative tip/tax/discount, manager discount limits, overflow amounts, concurrent and partial payment races, idempotency reuse, paid/voided order mutations, cash without an open shift | all checks pass |
| `kds_probe.py` | Concurrent Send-to-Kitchen, simultaneous bumps from two tablets, firing a voided order, void cancelling tickets, sync cursor edge cases, 60-item tickets, stale bumps, signed-request replay, revoked tablets | all checks pass |

```bash
# from this directory, with a sandbox server on :8080 (see the repo README)
ELEPAY_URL=http://127.0.0.1:8080 python3 authz_probe.py ../../docs/openapi.json
ELEPAY_URL=http://127.0.0.1:8080 python3 authz_probe.py ../../docs/openapi.json nulls
ELEPAY_URL=http://127.0.0.1:8080 python3 money_probe.py
ELEPAY_URL=http://127.0.0.1:8080 python3 kds_probe.py
```

The authorization probe sends a few hundred deliberately forbidden requests, which the abuse penalty box will ban.
For a local run, start the server with `ELEPAY_ABUSE_EXEMPT_ADDRESSES=127.0.0.1`. Never set that in production.
The probes need the sandbox `/dev/token` endpoint, so they do not run against production.
Results are written to `target/`.
