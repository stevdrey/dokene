# Runbook: backup and restore

How to back up the Dokene database, prove a backup, restore it, and bring the application back without sending anything twice. The design is in [ADR 0043](../adr/0043-backup-and-restore-validation.md). Every command here is a subcommand of `scripts/backup-restore.sh`; run `./scripts/backup-restore.sh help` for the options.

There is no production deployment yet. The targets below are proposals, proven on synthetic data by the `backup-restore-rehearsal` job. Revisit the numbers when real data sizes exist.

## Targets

| Target | Proposal | What it means |
| --- | --- | --- |
| RPO | 24 hours | Up to one day of approvals, sends, audit rows and dispositions can be lost. One backup a night. |
| RTO | 4 hours | From the decision to restore until the application serves users again, with the scheduler and sending still off. |

Time budget for the 4 hours:

| Step | Budget |
| --- | --- |
| Decide, name the backup, bring the backup files and one private key to the host | 30 minutes |
| `verify` | 10 minutes |
| `restore` into the isolated project (validation, restore, migrate job, checks, reconcile, backend) | 45 minutes |
| Read the results back, review the reconcile report against the provider's records | 60 minutes |
| `promote` into the real project | 45 minutes |
| Start the backend with sending off, settle the reconcile items, restart in order | 50 minutes |

The machine steps are a small part of this on the synthetic load; see [the rehearsal record](../verification/issue-467-backup-restore-rehearsal.md) for measured times. `pg_dump` and `pg_restore` time grows with data size. When a rehearsal at real size no longer fits the budget, this approach must be replaced (point in time recovery is the recorded follow up).

## What the host needs

- bash 4 or newer. macOS ships bash 3, so install a newer one first.
- Docker with Compose 2.27.2 or newer.
- `age` (and `age-keygen` for `rehearse`), `jq`, `tar`, `git` and `openssl`.

The script names a missing tool and exits `2`.

## Settings

| Setting | Default | Meaning |
| --- | --- | --- |
| `DOKENE_BACKUP_DIR` | `./.backups` | Where backups are written and read. Must be a directory of your own with mode `700`. |
| `DOKENE_BACKUP_RECIPIENTS_FILE` | none, required by `backup` | A file of `age` public keys, one per line. |
| `DOKENE_BACKUP_MIN_RECIPIENTS` | `2` | Fewest recipients `backup` accepts. |
| `DOKENE_BACKUP_RETENTION_COUNT` | `14` | Complete backups to keep. |
| `DOKENE_BACKUP_QUERY_TIMEOUT_SECONDS` | `120` | How long one query of the backup's snapshot session may take, and how long `pg_dump` waits for a table lock. Raise it when a backup fails with a message that names this setting and the database is only large, not stuck. |
| `DOKENE_RESTORE_PROJECT` | `dokene-restore` | Compose project of the isolated restore. The name must end in `-restore`. |

## Storage and key custody

- **Where real backups live.** On storage that is encrypted at rest, is not the database host's own disk, and that only the backup job can write to. A backup is encrypted but not signed: the public keys are not secret, so whoever can write to the store could plant a forged backup, and a restore runs a dump's statements as a database superuser. Write protection of the store against everyone but the backup job is what guards against that. The scripts cannot enforce it.
- **Recipients.** Two recipients, one key pair for each of the two maintainers. Either private key alone decrypts a backup.
- **Private keys stay off the servers.** The backup host holds the public keys only and cannot read what it writes. A private key is brought to the restore host for the restore and removed afterwards.
- **What is in a backup.** Customer names, phone numbers, message bodies and the audit trail of every tenant. No signing key, no database password and no role password hash.
- **Retention.** `backup` keeps the newest 14 complete backups. Customer data that was deleted in the application stays in backups for up to 14 days.
- **Schedule.** Nothing schedules the nightly backup in the synthetic stack. A host schedule (for example a systemd timer or cron entry that runs `backup` once a night) is a deployment task.

## Taking a backup

```sh
export DOKENE_BACKUP_DIR=/path/to/backups
export DOKENE_BACKUP_RECIPIENTS_FILE=/path/to/recipients.txt
./scripts/backup-restore.sh backup
```

It prints the `backupId` and writes three files: `dokene-<backupId>.tar.age`, `dokene-<backupId>.manifest.json` and `dokene-<backupId>.ok`. A backup without its `.ok` file is incomplete and is never restored. The sidecar (`.manifest.json`) can be read without a key and shows how fresh the newest backup is.

To check a backup without restoring it:

```sh
./scripts/backup-restore.sh verify --identity /path/to/private-key.txt
```

`verify` validates the newest complete backup (or `--backup <backupId>`), creates nothing and exits `3` when the backup is not valid.

## Restoring

### The two role rule

Two people restore, never one.

- **The decider** decides that a restore is needed, and names the backup by its `backupId`.
- **The executor** runs the commands and reads the `check` and `reconcile` results back to the decider.

Both names go in the evidence record. `promote` is only run after the decider has heard the results of the isolated restore.

### 1. Restore into the isolated project

```sh
./scripts/backup-restore.sh restore --backup <backupId> --identity /path/to/private-key.txt
```

This validates the backup before anything is created, restores it into the compose project `dokene-restore` (no host port, a closed network, generated passwords and signing key), compares the restored row counts, row level security state and runtime grants with what the backup sealed, runs the migrate job, proves tenant isolation, prints the reconcile counts and only then starts a backend there with the scheduler, outbound sending, dispatch recovery and the webhook inbox off.

The result is in `.restore/dokene-restore/restore-result.json`. Exit codes: `3` the backup is not valid, `4` the project already has a database volume (run `teardown` first), `5` a check failed, `6` the target, `pg_restore`, the migrate job or the backend failed. On anything but `0`, stop: do not promote this backup. Pick an older backup and start again.

The checks and the report can be run again at any time:

```sh
./scripts/backup-restore.sh check
./scripts/backup-restore.sh reconcile
```

### 2. Read back and decide

The executor reads to the decider: the `status` and the nine `steps` of `restore-result.json`, and the reconcile counts. The decider settles on going ahead, or on another backup.

### 3. Promote into the real project

```sh
./scripts/backup-restore.sh promote --backup <backupId> --identity /path/to/private-key.txt \
    --project <real project> --env-file /path/to/real.env --secrets-dir /path/to/real-secrets \
    --out /path/to/promote-evidence
```

- `promote` has no defaults for the project, the env file, the secrets directory or `--out`.
- It refuses unless the isolated restore of the same backup passed all nine steps and validated the very same archive, and unless the real project has no database volume and no container. Removing a broken volume or a leftover container of the real project is a decision for the two of you, done by hand; `promote` never deletes anything.
- **The signing key.** The backup holds no signing key. Give `promote` the real signing key file together with the current key id (`DOKENE_TENANT_CONTEXT_KEY_ID`). Never reuse a retired key id: the restored database no longer remembers which ids were retired.
- **Never pass `--compose-file` in a real promote** when the file sets the restore label or closes the network. `--compose-file infra/docker/restore/compose.restore.yaml` is for the rehearsal only. On a real project it would mark the live volume as one that `teardown` may delete, and cut the application off from its provider.
- `promote` prints the compose files it uses. With no `--compose-file` that is `compose.yaml` alone, so the real ports apply.
- It never starts the backend. Its result and reconcile files are in `--out`.

### 4. Settle what was in flight

`reconcile` lists four categories per tenant id. Counts are printed; the ids are in `reconcile-ids.json` (mode `600`). Every item is settled through the application, as a member of that tenant, so the audit trail holds. Nothing is settled by writing to the database.

| Category | What it is | How it is settled |
| --- | --- | --- |
| R1 | Follow up work that a worker had claimed | The claiming process no longer exists. Leave it: with the scheduler on again, the claim's lease expires and the work is claimed again or exhausted as `LEASE_EXPIRED`, which then appears in the recovery list. If the work may already have caused a message, treat it as R2. |
| R2 | Exhausted follow up work with an unknown outcome (`OUTCOME_UNKNOWN` or `LEASE_EXPIRED`) | Check whether a message went out for that customer (the message list, then the provider's records). Then `POST /api/follow-up-work/recovery/{candidateId}` with `{"action":"RESOLVE"}` and an `If-Match` header that carries the item's recovery count in double quotes (the item's `recoveryCount` from `GET /api/follow-up-work/recovery`, for example `If-Match: "0"`). `RESOLVE` is the only recovery for an unknown outcome; it never sends. |
| R3 | Messages in `SENDING` | The send may or may not have reached the provider. Check the provider's records for the recipient and time. Once the backend runs, dispatch recovery marks a send whose claim expired as an unknown outcome ([ADR 0028](../adr/0028-manual-dispatch-claim-and-last-moment-send-gate.md)); then resolve the message with `POST /api/messages/{messageId}/resolutions`. If the member who sent was removed or lost the role, recovery leaves the claim and that same call settles it ([stale claims](stale-claims.md#the-sender-may-no-longer-send)). Never send it again without that check. |
| R4 | Open messages (`PENDING_APPROVAL`, `APPROVED`, `QUEUED`) | Any of these may have been approved, sent or cancelled in the lost window. Check the provider's records for each `APPROVED` and `QUEUED` one. Cancel what was already sent or is no longer wanted with `POST /api/messages/{messageId}/cancellations`; leave the rest for normal handling. |

The report cannot see a send that happened in the lost window for a message that was also created in that window: that message is not in the restored database at all. Compare the provider's own record of sent messages for the lost window with the restored message list before turning sending on.

The decider signs off on the leftovers in the evidence record. No script flag does this.

### 5. Restart, in this order

1. Start the stack with the scheduler and outbound sending off. Set `DOKENE_MESSAGING_OUTBOUND_ENABLED=false` in the env file; it is also the default. The scheduler needs no setting here: `compose.yaml` does not pass `DOKENE_FOLLOW_UP_SCHEDULER_ENABLED` to the backend, so a value in the env file has no effect and the application's default, off, applies. Start without any compose file of your own that sets it. Dispatch recovery and the webhook inbox are on by default (`DOKENE_MESSAGING_RECOVERY_ENABLED`, `DOKENE_INTEGRATION_WHATSAPP_WEBHOOK_INBOX_ENABLED`); leave recovery on, since settling R3 relies on it. Confirm login and that tenants see their own data.
2. Settle R2, R3 and R4 as above.
3. Turn the scheduler on and watch one tick. A tick causes no outside effect by itself. With `compose.yaml` alone there is no way to do this: add a compose file that sets `DOKENE_FOLLOW_UP_SCHEDULER_ENABLED: "true"` under `environment` of the `backend` service, pass it with `-f` after `compose.yaml`, and recreate the backend.
4. Turn outbound sending on last (`DOKENE_MESSAGING_OUTBOUND_ENABLED=true` in the env file, then recreate the backend). It is the only step that can reach a customer.

### 6. Clean up

```sh
./scripts/backup-restore.sh teardown
```

This removes the isolated project and `.restore/dokene-restore/`. Remove the private key from the host. Keep the files in the `--out` directory of `promote` with the evidence record, then delete `reconcile-ids.json` once every item is settled.

## When something is left behind

- **A lock from a killed run.** `restore`, `promote` and `teardown` hold `.restore/<project>.lock` while they run. A killed run leaves it, and the next run stops with exit `1` and names it. Make sure no run is still going (`docker ps`, `ps`), then `rmdir .restore/<project>.lock`.
- **`pg-restore.err`.** When `pg_restore` fails, what it printed is kept in `pg-restore.err` in the project's state directory (or in `--out` for `promote`), mode `600`. It may quote customer rows. Read it on the host, do not paste it into a ticket or a chat, and delete it once read.
- **A restore project that will not go away.** `teardown` refuses a volume that does not carry the `io.dokene.restore=true` label. That volume was not made by this script; find out whose it is before touching it.

## Evidence to record

For every restore, real or rehearsed, record:

| Item | Value |
| --- | --- |
| Date and reason | |
| Decider and executor | two names |
| `backupId`, and its `createdAt` from the sidecar | |
| Commit of the checkout that ran the restore | |
| Isolated restore | `status` and the nine step results from `restore-result.json` |
| `check` | each line |
| `reconcile` | the counts per tenant id and category |
| Sign off on leftovers | the decider's name and time, and how each category was settled |
| `promote` | `status` and the step results from `--out` |
| Restart | time the backend started, time the scheduler went on, time sending went on |
| Lost window | from the backup's `createdAt` to the failure, and what was compared against the provider's records |

## Rehearsal

```sh
./scripts/backup-restore.sh rehearse [--customers <n>] [--max-restore-seconds <s>]
```

It proves the whole path on synthetic data in throwaway projects, including five corruption cases, both version cases and `promote`, prints a timing table and removes everything it made. CI runs it in the `backup-restore-rehearsal` job of `.github/workflows/scripts.yml`.
