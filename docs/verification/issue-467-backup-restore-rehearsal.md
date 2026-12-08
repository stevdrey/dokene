# Phase 4 B5: backup and restore rehearsal (issue 467)

Record of the rehearsal of the backup and restore path of [ADR 0043](../adr/0043-backup-and-restore-validation.md), built in [#509](https://github.com/stevdrey/dokene/issues/509) (slice A) and [#517](https://github.com/stevdrey/dokene/issues/517) (slice B). The procedure it proves is in [the runbook](../runbooks/backup-and-restore.md).

**Tested code:** the working tree of `feature/517-backup-restore-validation-and-restart`, on top of `main` @ `b906ac2`. The scripts under test are `scripts/backup-restore.sh` and `scripts/lib/backup-restore.sh`; the backend and migrations are those of `b906ac2` (newest migration `V54`).

**Run:** 2026-12-05, on a developer workstation (macOS, Apple silicon). Docker 29.7.2 with Compose 5.4.0, `age` v1.3.2, bash 5.3, the PostgreSQL image pinned in `compose.yaml`. Everything ran offline on synthetic data: no production data, no provider credentials, no live send. On this machine the rehearsal runs from a copy of the tree in which `infra/docker/postgres/init/01-create-database-roles.sh` is executable, because of how Docker Desktop mounts a mode `0644` script; the Linux runner needs no such step.

This record proves the scenarios it lists. It does not claim that no other defect exists.

## Verdict

| Area | Result |
| --- | --- |
| Offline test (`./scripts/tests/backup-restore-test.sh`, stub Docker) | **PASS**: all tests passed |
| Rehearsal at the default size (`rehearse`, 200 customers per tenant) | **PASS**: 163 of 163 checks |
| Sized rehearsal (`rehearse --customers 300000`) | **PASS**: 163 of 163 checks |
| Time bound, validation to check | **PASS**: 10 seconds and 77 seconds against a limit of 900 |
| CI job `backup-restore-rehearsal` on the pull request | not run yet: the branch is not pushed |

## What the rehearsal proves

Each line is one or more `ok` lines of `rehearse`; a `FAIL` line fails the run.

| Scenario | Outcome |
| --- | --- |
| Backup: three files, private modes, one snapshot for counts and dump, no signing key rows, either recipient key decrypts | PASS |
| `verify`: nine validation steps on the newest backup, nothing created | PASS |
| Isolated restore: all nine steps, own labeled volume, closed network, no host port, generated secrets | PASS |
| Phase 1: restored row counts, row level security state and runtime grants equal the sealed manifest | PASS |
| Phase 2 and probes: every tenant table forced with a policy, key function not executable by the runtime role, one `ACTIVE` key; no row without a tenant context, tenant A sees its own rows and none of tenant B | PASS |
| A table whose row level security is no longer forced fails `check` with exit `5` | PASS |
| `reconcile`: exactly the planted counts per tenant id and category, exit `10`, ids in a mode `600` file, work items and messages unchanged, no body, phone number or name in any output | PASS |
| Backend: healthy inside the closed network, the four switches `false` on the running container, restore image tags, migrate job ran once | PASS |
| `promote`: refused without `--out`, without a passed isolated restore, with a four step result, with another archive checksum, and into a project that has a volume; then passes into a third project with the restore override, with no backend started | PASS |
| `teardown`: refused while the lock is held, refused for a volume without the label, removes a target that has no state directory | PASS |
| Corruption: truncated archive, one flipped byte (caught by `age`), wrong identity and wrong dump checksum exit `3` and leave no volume; wrong sealed counts exit `5` at `compare` with no migrate job and no backend | PASS |
| Version rule: a backup two migrations old restores and is migrated forward to `V54`; a backup one version above the checkout is refused with exit `3` by `restore` and by `verify` | PASS |
| Hygiene: no volume, container, restore state, lock or plain dump left; `git status` unchanged; no private key in any output | PASS |

## Timing

Seconds are whole seconds. Bytes are the plain dump. A megabyte is 1,000,000 bytes. The bound is the sum of the steps `validate` through `isolation` of the main isolated restore, which also holds `create-target` and `compare`.

Default size, 200 customers per tenant (about 400 customers, 800 purchases and 400 messages):

| Step | Seconds | Bytes | MB/s |
| --- | --- | --- | --- |
| backup | 1 | 418,161 | 0.4 |
| validation | 0 | 418,097 | n/a |
| restore | 0 | 418,097 | n/a |
| migrate | 2 | n/a | n/a |
| check | 1 | n/a | n/a |
| reconcile | 0 | n/a | n/a |
| validation to check | 10 | | limit 900 |

Sized run, 300,000 customers per tenant (600,000 customers, 1,200,000 purchases and 600,000 messages):

| Step | Seconds | Bytes | MB/s |
| --- | --- | --- | --- |
| backup | 14 | 223,653,010 | 15.9 |
| validation | 1 | 223,652,921 | n/a |
| restore | 64 | 223,652,921 | 3.4 |
| migrate | 3 | n/a | n/a |
| check | 2 | n/a | n/a |
| reconcile | 0 | n/a | n/a |
| validation to check | 77 | | limit 900 |

Reading the numbers:

- `backup` and `restore` are the steps that grow with data. At this size a restore runs at about 3.4 MB of dump per second on this workstation, so the machine steps of a restore of this size take a little over a minute of the 4 hour RTO.
- `validation`, `migrate`, `check` and `reconcile` stayed under 10 seconds even at this size, so their whole second values are coarse. AC-20 asks for 10 seconds of the backup and restore rows only, which this run meets (14 and 64). The migrate job has nothing to apply when the backup is at the checkout's version, and the checks count rows over indexes.
- These are throughput figures for synthetic rows on one machine, not a forecast for production.

## Residual risks

- Backups are encrypted but not signed; a planted backup is stopped by store permissions only.
- The reconcile report cannot see a send made in the lost window for a message created in that window.
- The rehearsal's `promote` runs with the restore override. A real `promote`, with real ports and no override, is proven only by the offline test's compose call assertions.
- A `pg_restore` that fails part way is covered by the `--single-transaction --exit-on-error` flags, asserted offline; the rehearsal has no case that makes `pg_restore` itself fail in a real database.
- The job does not run on pull requests that change backend code outside the migrate job's files.

## Reproduce

```sh
./scripts/tests/backup-restore-test.sh
./scripts/backup-restore.sh rehearse
./scripts/backup-restore.sh rehearse --customers 300000
```

The sized run took about nine minutes here, most of it loading the synthetic rows and the two version cases.
