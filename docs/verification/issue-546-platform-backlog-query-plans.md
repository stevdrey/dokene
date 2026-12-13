# Phase 4 B3: platform backlog query plans (issue 546)

Plans and timings of `dokene.count_follow_up_backlog` (V54), the read behind the platform backlog gauges of [ADR 0042](../adr/0042-operational-read-model.md), on a synthetic ledger. They led to one new index, in V55.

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
- **V55 fixes it.** `ix_follow_up_work_items_open_state` is a partial index on `state` for the two open states. Both counts become index only scans under both plans, and `PENDING` stops at the cap. The index takes 1.5 MB for 220,000 open rows. It costs one more small index entry when an item enters or moves between these states.
- **Building the index** took 281 ms with `below_cap` and 315 ms with `above_cap`, in a later run of the same script on the same workstation, with a warm file cache and no other writers. The time includes starting `psql`. The build reads the whole ledger and blocks writes to it until it ends, so apply V55 with the scheduler off.
- **The other four counts** are index only scans of existing partial indexes. `due` and `expired_claims` filter on the second column of an index that starts with the tenant, so a count below the cap walks all the open (or claimed) entries. Their cost follows open work, not history.
- **The oldest due age** is one index probe per `ACTIVE` tenant, as designed: 5,000 probes, 10,000 to 15,000 buffers. It is the largest share of the buffers after V55 and grows with the number of tenants.

## Limits

- One workstation, also in use for other work, with a warm file cache. Compare the plans and row counts first; timings vary between runs and do not forecast production.
- The table was vacuumed before the capture. Index only scans visit the heap for recently changed pages, so a busy ledger costs more until autovacuum runs.
- Tenants have a similar number of items each. A very uneven distribution was not measured.

## Evidence and reproduction

Full output: [`below_cap-v54`](issue-546-evidence/below_cap-v54.txt), [`below_cap-v55`](issue-546-evidence/below_cap-v55.txt), [`above_cap-v54`](issue-546-evidence/above_cap-v54.txt), [`above_cap-v55`](issue-546-evidence/above_cap-v55.txt). The plans are those of the statement inside the function, logged by `auto_explain` while the runtime role called it with a signed capability.

```sh
./docs/verification/issue-546-evidence/capture.sh /path/to/output
```

It needs Docker, takes several minutes and removes its container. It loads [`dataset.sql`](issue-546-evidence/dataset.sql), captures at V54, applies V55 and captures the same rows again.
