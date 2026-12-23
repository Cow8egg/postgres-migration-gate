# What failed and what recovered

A successful DDL statement can still strand a client. In the direct control, a transaction retained an AccessShareLock. The conversion needed AccessExclusiveLock, so PostgreSQL canceled it at the 300 ms lock budget. Releasing the reader made the conversion succeed. The next old-client read and write both referenced a missing column, SQLSTATE 42703.

```text
BLOCK ALTER TABLE TYPE + RENAME amount: SELECT holds AccessShareLock, SQLSTATE 55P03 after 302 ms
direct GET+POST v1=503/42703 v2=ok
direct acknowledgements=1 missing=0 balances=257 divergence=0
```

The same conversion supplied as the expansion itself via `./run check examples/too-early.sql` exited 1. The integration check asserts both lines below so an unrelated failure cannot satisfy the negative test.

```text
expanded GET+POST v1=503/42703 v2=ok
FAIL IllegalStateException compatibility changed
```

The checked-in expansion recovered after backend termination. At rollback, 186 acknowledged writes reconciled against both representations. The additional 61 v2 commits brought the final total to 247.

```text
expanded GET+POST v1=ok v2=409/pending
KILL backfill: 16 committed, 16 interrupted, blocked v1 refund committed
backfilled GET+POST v1=ok v2=ok
BLOCK cleanup P0101 legacy writer
ROLLBACK v2 -> v1: v1 served traffic before final v2 commit
ledger acknowledgements=186 missing=0 balances=257 divergence=0
BLOCK cleanup P0101 legacy writer
BLOCK cleanup P0101 legacy writer
BLOCK cleanup P0102 rollback window
contracted GET+POST v1=503/42703 v2=ok
ledger acknowledgements=247 missing=0 balances=257 divergence=0
```

## Measurements

Local ARM64 Linux containers, Docker 29, Java 21, PostgreSQL 17 and Flyway 13.15.0. Each row represents one run. The kind Job used Kubernetes 1.37. The same 242 writes and 240 follow-up reads ran through four lanes in the baseline and migration scenarios. The baseline uses only v1. The migration adds five successful zero-delta writes on the compatibility probe account. The oracle includes those writes, and the latency series excludes them.

| Command and phase | p95 ms | p99 ms | Longest write ms | Missing | Divergence |
| --- | ---: | ---: | ---: | ---: | ---: |
| `./run demo` baseline | 61.841 | 86.951 | 91.766 | 0 | 0 |
| Docker migration | 49.877 | 51.533 | 1378.095 | 0 | 0 |
| `./run check sql/V2__bridge.sql` baseline | 62.510 | 69.619 | 79.142 | 0 | 0 |
| Selected bridge | 67.598 | 100.708 | 1497.177 | 0 | 0 |
| `./run kind` baseline | 77.577 | 102.766 | 150.895 | 0 | 0 |
| Kubernetes migration | 93.881 | 133.880 | 1942.046 | 0 | 0 |

Latency uses monotonic elapsed time from HTTP send through response consumption, including a new JDBC connection per request. Percentiles use nearest rank. The rollback drill deliberately holds a v2 write until a full v1 lane completes. The maximum includes that induced wait. A small fixture, in-memory database files, baseline-first warmup and shared CPU make throughput and percentile comparisons descriptive only. No downtime guarantee follows.

One `./run demo` from a new directory with spaces took **19.0 s** through cleanup, including jar retrieval and compilation with Docker layers cached. The selected bridge took 18.7 s inside the lab wrapper. The disposable kind path took 64.2 s inside the wrapper. Neither wrapper time includes jar retrieval or compilation. A separate local `bash ci/test.sh` run from a clean directory passed in 39.4 s. Interrupting a live Docker run with SIGINT returned 130. The container, run-specific image tag and private state directory were all absent, and repeating scoped cleanup succeeded.

## Regression controls

Isolated copies were changed one fault at a time during development. All ten runs exited nonzero. After strengthening login retirement, the login and session checks were each challenged separately. The unchanged drill passed again in Docker and kind.

| Deliberate change | Observed rejection |
| --- | --- |
| Use a 20 ms lock budget | Lock timing outside bounds |
| Omit the receipt on account 0 | Acknowledged write missing |
| Convert refunds to positive amounts | 65 baseline divergences |
| Leave cents null after the racing refund | Unexpected rollback extent |
| Skip resumed batches | Backfill incomplete |
| Grant v2 unrestricted column updates | Write privileges too broad |
| Ignore legacy write privilege in the original retirement check | Wrong denial code P0102 |
| Ignore enabled v1 login | Wrong denial code P0102 |
| Ignore the surviving v1 session | Wrong denial code P0102 |
| Remove deadline enforcement | Premature contract migration |

Five [JUnit tests](../tests/gate/OracleTest.java) and six [Python tests](../lab/test_lab.py) ran locally. The [full exercise](../src/gate/Main.java) uses actual database locks, HTTP calls and Flyway migrations. The optional cloud probe's SQL ran on local PostgreSQL with a restricted login, including rollback verification. Transport tests use mocks. No managed database, workload federation, hosted CI or real cloud authorization result is inferred from those runs.
