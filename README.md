# PostgreSQL Migration Gate

A database migration can pass CI and still break the old app during a rolling release. This gate runs both versions under traffic, checks for lost writes and shows when rollback stops being safe.

In a local PostgreSQL 17 run, an in-place conversion hit a **302 ms lock timeout**. Retrying after the reader left succeeded, then the old application returned HTTP 503. With the staged migration, all **247 acknowledged writes** reconciled across 257 balances, including a refund blocked behind a terminated backfill.

| Schema | v1 decimal | v2 cents | Release decision |
| --- | --- | --- | --- |
| Original | OK | 503 | Keep v1 |
| Converted in place | 503 | OK | Reject during rollout |
| Expanded, untouched row | OK | 409 | Finish backfill |
| Backfilled, synchronized | OK | OK | Roll forward or back |
| Old column removed | 503 | OK | Keep v2 |

## Run the drill

Use Bash, JDK 21, Python 3.10+, curl, shasum and a local Linux Docker engine with BuildKit, two CPUs and at least 2 GiB free. First use fetches [checksum-locked jars](dependencies.lock), digest-pinned images and Alpine security updates. The simulation runs on loopback with Docker networking disabled. No cloud account, service port or host mount is required.

```sh
./run demo
```

The expected failure probes print `BLOCK`. A successful run ends with these lines and removes the lab.

```text
ledger acknowledgements=247 missing=0 balances=257 divergence=0
ledger writes=242 latency_us p95=67598 p99=100708 max=1497177
PASS clean rollback before contract; v1 blocked afterward
```

Timings vary. The [measured comparison](docs/evidence.md) explains the 1.50-second stall and the five compatibility probes excluded from latency measurements.

## Try a migration

Use `./run check sql/V2__bridge.sql` to test a trusted expansion against the same clients, backfill and cleanup rules. Try `./run check examples/too-early.sql` to reproduce a **nonzero** exit when the candidate removes the old column. The gate checks this specific EUR schema contract. It never deploys to an external database.

```text
                         +--> HTTP v1 -- decimal --+
four traffic lanes ------+                         +--> PostgreSQL <-- Flyway
         |               +--> HTTP v2 -- cents ----+         |
         +-- successful writes --> append-only oracle <--- receipts + balances
```

Both versions update one column each. A database trigger updates the other representation in the same transaction. An application-only dual write would leave unchanged v1 processes writing just the decimal amount. Restoring a pre-release backup would discard new payments and refunds. The gate instead proves that the old client can resume traffic while the final v2 transaction drains.

**Rollback boundary.** Both clients work after backfill. Retiring v1 disables its login and writes. Those restrictions are reversible while the bridge exists. Once Flyway V3 drops the decimal column, routing back to v1 alone cannot work.

## Tests and recovery

- `./run test` runs compiler checks, JavaDoc, JUnit and offline Python tests. `bash ci/test.sh` adds the full Docker drill and an intentionally bad candidate in both CI systems.
- `./run kind` runs the same container as a restricted Kubernetes Job in a new disposable cluster. Install kind 0.33, kubectl 1.38 and Docker 28+ for this path.
- If a run stops abruptly, retry the printed `./run clean RUN` command with the same Docker engine. A checksum error calls for removing only the affected jar from `build/lib` and retrying. For slow or failed Jobs, check the Docker memory budget and image cache before increasing any timeout.

[Operator guide and trust boundaries](docs/operations.md) · [Failure trace and measurements](docs/evidence.md) · [Optional Cloud SQL and Azure probes](docs/cloud.md)
