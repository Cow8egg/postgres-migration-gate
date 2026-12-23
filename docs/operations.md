# Operating the gate

## Scope and entry points

All commands run from the project root. `./run help` lists the interface. Success is exit 0. Usage errors in the wrapper return 2. Treat every nonzero exit, timeout or missing result as a blocked release. A successful drill proves only the fixed workload and the tested candidate. The controlled direct-replacement failure runs in its own schema, separate from the candidate.

| Command | Purpose |
| --- | --- |
| `./run demo` | Run the bundled expansion and the control workloads. |
| `./run check FILE.sql` | Replace V2 only in the temporary jar. Print the candidate digest. |
| `./run test` | Compile with all warnings fatal, check JavaDoc and run both unit suites. |
| `./run kind` | Create, populate and delete a private one-node cluster. |
| `./run clean RUN` | Resume cleanup from the printed run name. Missing state is a no-op. |
| `./run image pg-gate:review` | Build and retain a local image for inspection. Remove this explicit tag with `docker image rm pg-gate:review`. |

### Bridge contract

Start from [V2](../sql/V2__bridge.sql). Supply a repository-relative regular UTF-8 SQL file up to 64 KiB with no symbolic links. Keep it synthetic. Its content becomes a Docker build input and can persist in build cache. Review SQL before execution. The gate is unsuitable for hostile SQL.

[V1](../sql/V1__ledger.sql) seeds 257 fixed EUR accounts. Only updates to existing accounts are modeled. Amounts have two decimal places. One API receives a whole-cent delta and binds a BigDecimal with scale two. The other binds a signed integer. Both return cents.

The expansion must introduce nullable bigint `cents`, retain `amount`, allow each role to update only its own column, and synchronize both write directions, including negative values. Unfilled rows reject v2 writes. The backfill and [V3 cleanup](../sql/V3__contract.sql) expect the named constraint `consistent`, trigger `synchronize` and function `synchronize_amount()`. Flyway runs against isolated schemas with a two-second lock budget. A different business schema needs corresponding API, oracle, backfill and cleanup changes.

The synthetic transport uses GET `/account/{id}` and empty-body POST `/account/{id}/{operation}/{signedCents}`. IDs range from 0 to 256, operation numbers from 1 to 99999999, deltas from −100000 to 100000. A unique receipt and the update commit together. Duplicate operations return 409. Malformed requests return 400. SQL failures carry only SQLSTATE. Every HTTP 200 write is independently appended with its original operation, target account and delta. The oracle checks every receipt in both directions and recomputes balances from seed arithmetic. Timeouts fail the run without retries. The memory-only oracle cannot resolve a lost response after a commit or survive loss of the entire process.

### Backfill and rollback

1. Commit 16 rows, lock the next 16 without committing and start a v1 refund on account 16. Verify PostgreSQL reports the backfill as its blocker before terminating that backend. The first chunk survives. The interrupted chunk rolls back and the refund changes −84 to −91 cents.
2. Resume with `FOR UPDATE SKIP LOCKED` while v1 traffic continues. Each batch recomputes cents from the locked row. The null predicate is the durable work queue. A zero-size batch alone cannot prove completion because another transaction may hold a skipped row. Check for remaining nulls and validate the cross-column constraint.
3. Exercise both applications, reject a duplicate operation, then hold a v2 write and send new traffic only to v1. One entire v1 lane must finish before the v2 lock is released. Compare all receipts and both representations.
4. Attempt cleanup with an active writer, with login still available, with a pre-existing session after NOLOGIN, and with an unexpired rollback deadline. Each must fail. A separate lab administrator advances the deadline instead of waiting an hour. Only that administrator can write the approval table. V3 requires non-null cents and removes the bridge and old column. The harness briefly reopens v1 login solely to prove the old SQL fails, then disables it again.

The model assumes one dedicated login per version and no inherited roles. Inventory all clients, scheduled jobs and connection pools before adapting this sequence. A database role cannot discover a forgotten client using a shared identity. After V3, use a reviewed forward repair to recreate and repopulate the legacy representation before routing v1 traffic.

## Isolation and cleanup

The lab administrator, migration owner and two service logins are separate PostgreSQL roles. The harness creates all four in a disposable instance, so the single process and container remain a shared trust boundary. Only the test controller holds administrative access for fault injection, approval and independent verification. Passwords are random per run. Initdb receives a private temporary file, removed after startup. Database files and logs live on memory-backed storage. No ports are published. The Docker run uses no network, a read-only root filesystem, a process limit and no Linux capabilities.

The optional [Job](../lab/job.yaml) runs non-root with no mounted service account token. It binds only to loopback. kind requires a privileged Docker node on a trusted host. The wrapper uses a unique cluster name, a private kubeconfig and node identity checks. It does not install an egress enforcement plugin. Run only trusted bundled code there. Docker cache, downloaded images, kind's shared network and `build/lib` can remain after a run. Do not prune shared resources. Remove `build/lib` when no runs are active to discard cached jars.

A lost Docker daemon can prevent cleanup. Restore it and repeat the printed recovery command. If the cluster identity differs, inspect the named node and state directory privately. Never switch to a default cluster to finish cleanup. If a hard kill interrupts cluster creation before its identity is recorded, verify the specific node label before removing a leftover cluster. Treat temporary kubeconfigs as credentials.

## Reproducibility and CI

Jars are pinned by version and SHA-256 in [dependencies.lock](../dependencies.lock). Runtime dependencies were resolved from Flyway's PostgreSQL module and pgJDBC. JUnit stays outside the image. Base images use verified multi-platform digests. Alpine security upgrades follow the package channel at build time, so separate cold builds can differ. The warm path uses cached layers. Docker build context consists only of the application, locked runtime jars and [startup script](../lab/entry).

[GitHub Actions](../.github/workflows/verify.yml) and [GitLab CI](../.gitlab-ci.yml) use [the same integration check](../ci/test.sh). Use a disposable Linux amd64 VM executor tagged `isolated-linux-amd64` for GitLab with the README prerequisites and Git. Do not attach deployment credentials, a persistent Docker socket or privileged shared runners. [Release checks](../ci/audit.sh) examine configuration and dependency advisories. [The secret guard](../ci/guard.sh) requires a full clone. Run it after builds and include any extra output directories as arguments. Inspect the built image separately before distribution.
