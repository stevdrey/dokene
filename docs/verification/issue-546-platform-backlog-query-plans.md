# Phase 4 B3: platform backlog query plans (issue 546)

Plans and timings of `dokene.count_follow_up_backlog` (V54), the read behind the platform backlog gauges of [ADR 0042](../adr/0042-operational-read-model.md), on a synthetic ledger. They led to one new index, in V55, whose [rollout](#rollout-of-v55) is below.

**Run:** 2026-12-12, on a developer workstation (AMD Ryzen 7 7730U, 16 threads, Fedora, Docker 29.10.2), with the PostgreSQL image pinned in `compose.yaml` (17.12) and its default planner and memory settings (`shared_buffers` 128 MB). The container had no network. All rows are generated; there is no real tenant, customer or credential in the data or the output.

## Dataset

5,000 `ACTIVE` and 100 `SUSPENDED` tenants, 300,000 customers and 1,200,000 `COMPLETED` items in both scenarios. History is loaded first and open work last, as in a live ledger. The cap is 100,000, the default.

| Total | `below_cap` | `above_cap` |
| --- | --- | --- |
| `pending` | 20,000 | 160,000, reads 100,000 |
| `due` | 18,750 | 165,000, reads 100,000 |
| `claimed` | 2,000 | 40,000 |
| `expired_claims` | 500 | 10,000 |
| `retry_due` | 5,000 | 60,000 |
| `exhausted` | 3,000 | 30,000 |

## Result

The function caches its plan per connection. PostgreSQL plans the first five calls with the real cap (custom plan) and may then switch to a generic plan that does not know it. A pooled connection reaches that sixth call, so both were captured.

Eleven calls on one connection after a server restart, without instrumentation, in milliseconds:

| Scenario | Schema | First call | Calls 2 to 5 | Calls 6 to 11 |
| --- | --- | --- | --- | --- |
| `below_cap` | V54 | 80 | 24 to 43 | 30 to 44 |
| `below_cap` | V55 | 58 | 30 to 33 | 26 to 30 |
| `above_cap` | V54 | 406 | 257 to 273 | 338 to 610 |
| `above_cap` | V55 | 130 | 75 to 110 | 72 to 107 |

What the plans show:

- **V54 alone was not bounded as designed.** No index tells `PENDING` from `RETRY_DUE`. Above the cap, the generic plan counts each of them with a sequential scan that discards 1,281,258 and 1,430,000 rows, most of them finished work. Finished items are never deleted, so this cost grows with the age of the ledger and would in time meet the 2 second `read-timeout`. The custom plan reads every open row of both states through a bitmap, which does not stop at the cap either.
- **V55 removed those scans here.** `ix_follow_up_work_items_open_state` is a partial index on `state` for the two open states. In both scenarios and under both plans, PostgreSQL chose an index only scan of it for both counts, and `PENDING` stopped at the cap. The index takes 1.5 MB for 220,000 open rows. It costs one more small index entry when an item enters or moves between these states.
- **The other four counts** are index only scans of existing partial indexes. `due` and `expired_claims` filter on the second column of an index that starts with the tenant, so a count below the cap walks all the open (or claimed) entries. Their cost follows open work, not history.
- **The oldest due age** is one index probe per `ACTIVE` tenant, as designed: 5,000 probes, 10,000 to 15,000 buffers. It is the largest share of the buffers after V55 and grows with the number of tenants.

## Limits

- One workstation, also in use for other work, with a warm file cache. Compare the plans and row counts first; timings vary between runs and do not forecast production.
- The table was vacuumed before the capture. Index only scans visit the heap for recently changed pages, so a busy ledger costs more until autovacuum runs.
- Tenants have a similar number of items each. A very uneven distribution was not measured.
- Only `PENDING` crosses the cap on its own. `RETRY_DUE` has 60,000 items in `above_cap`, so the record shows its index use but not its count stopping at the cap. The reverse distribution was not measured.
- An index does not force a plan. These are the plans PostgreSQL chose for this data, these statistics and these settings; others may lead it to another plan.

## Rollout of V55

Building the index takes a lock that conflicts with every write to `follow_up_work_items`. Two durations matter, and they are bounded differently:

- **Waiting for the lock.** An open transaction that wrote to the ledger holds the migration back, and new writers queue behind it. V55 sets `lock_timeout` to 5 seconds for its own transaction. Past that it fails with SQLSTATE `55P03` and leaves nothing behind: no index, no history row, schema still at V54.
- **Building the index.** This reads the whole ledger and has no time limit. Applying V55 took 281 ms with `below_cap` and 315 ms with `above_cap`, with a warm file cache and no other writer. That is an observation on one workstation, not a bound for production.

Turning the scheduler off is not enough, because an operator's requeue or resolve and work already in progress also write to the ledger. Use a maintenance window:

1. Stop every backend instance, not only the one that runs the scheduler (`docker compose stop backend` in Compose). `./scripts/dev-env.sh restart-backend` does not do this first: it runs the migration while the old backend may still be up.
2. Check, as the database administrator, that no writer is left. This has to return no row:

   ```sql
   SELECT pid, state, xact_start FROM pg_stat_activity WHERE datname = current_database() AND usename = 'dokene_runtime';
   ```

3. Run the migration job from the new release and check that it exits 0. In Compose, `docker compose run --build --rm --no-deps migrate` builds that image first; without `--build` an older local image would exit 0 and apply nothing.
4. Check the schema. This has to return `t`:

   ```sql
   SELECT indisvalid AND indisready FROM pg_index WHERE indexrelid = 'dokene.ix_follow_up_work_items_open_state'::regclass;
   ```

5. Start the new backend. It validates the migration history before it serves.

**Abort and retry.** If step 3 fails with `55P03`, find the session that holds the ledger with the query of step 2, without the `usename` condition. Let it finish or end it, then run step 3 again.

**Giving up.** V54 is the schema the previous release knows, so go back to that release, not forward. Do not use `docker compose up` or `run` for this: after step 3 the local image tag names the new release, so they would run the migration again, and the new backend refuses to start against V54.

1. Check that the schema is still at V54. This has to return `54`:

   ```sql
   SELECT version FROM dokene.flyway_schema_history WHERE success ORDER BY installed_rank DESC LIMIT 1;
   ```

2. Start the container stopped in step 1 of the window as it is, without creating it again: `docker start "$(docker compose ps --all --quiet backend)"`. If it is gone, check out the previous release and build it before starting anything.
3. Wait until `docker compose ps backend` reports it healthy, and only then resume service.

`OpenFollowUpWorkIndexMigrationIntegrationTest` proves the failure, what it leaves behind and the retry. That is evidence for the migration's guard, not a deployment rehearsal: the whole window was not rehearsed, and the build was not measured with other writers present. Before a rollout against real data, rehearse stopping, migrating, checking, restarting and giving up on a disposable environment of similar size, and record the lock wait and the build time separately.

## Evidence and reproduction

| | Committed plans and timings | Build times above |
| --- | --- | --- |
| Run | 2026-12-12 | 2026-12-12, a later run |
| Script and data | commit `1f6ec7d5779078e9b0219eef2fa601c6e9ed08bc` | commit `4ea58140e82e004e3cee865f0136782d4b9dd165` |
| `capture.sh` blob | `c27670c6d667e06fa6ade90fd4f90b7836001d3e` | `e490508405b68c97c63d43210afee49c0b652009` |
| `dataset.sql` blob | `fe1a0e1528e9fb3d13da9289bbe3a3e1ae8f527a` | the same |

Both ran before their commit existed, from a working tree with these two files. The output did not record its own source revision; the pairing comes from the Git objects. V55 had the same `CREATE INDEX` statement in both runs, without the `lock_timeout` that came later.

The image was `postgres:17-alpine@sha256:f9cf3e1f0066f0eb0c48707d864f0ac5941e9ff454a072077d97a4d278d07d73` on `linux/amd64`. To reproduce the committed figures, check out the commit in the table: the script takes the image and the migrations from its own checkout, and both can change later. From now on it writes its source revision, image and platform into each file.


Full output: [`below_cap-v54`](issue-546-evidence/below_cap-v54.txt), [`below_cap-v55`](issue-546-evidence/below_cap-v55.txt), [`above_cap-v54`](issue-546-evidence/above_cap-v54.txt), [`above_cap-v55`](issue-546-evidence/above_cap-v55.txt). The plans are those of the statement inside the function, logged by `auto_explain` while the runtime role called it with a signed capability.

```sh
./docs/verification/issue-546-evidence/capture.sh /path/to/output
```

It needs Docker, takes several minutes and removes its container. It refuses to write a file without one full answer, eleven timings and both executed plans, whole and with numeric statistics (`check-capture.sh`, which knows only the kinds of node these plans can have, tested offline by `scripts/tests/query-plan-capture-test.sh`). It loads [`dataset.sql`](issue-546-evidence/dataset.sql), captures at V54, applies V55 and captures the same rows again.
