# Runbooks

What to do when Dokene misbehaves. Each runbook covers one kind of incident and has the same six parts: detection, roles, containment, escalation, evidence and recovery. This page holds the rules they share, so the runbooks do not repeat them.

There is no production deployment yet. Roles, severities and the escalation path below are proposals for a team of two maintainers, walked on synthetic incidents in [the tabletop record](../verification/issue-468-incident-tabletop.md). Revisit them when a real deployment and a real on call arrangement exist.

## The runbooks

| Incident | Runbook | First move |
| --- | --- | --- |
| Follow up work piles up and does not drain | [Backlog growth](backlog-growth.md) | Read the operations summary, do not requeue anything yet |
| Meta stops answering, or answers with errors | [Provider outage](provider-outage.md) | Leave the health gate in `enforce`, wait for it |
| Someone floods a limit, or a limit is hit in normal use | [Abuse and rate limits](abuse.md) | Find which limit answered, the limits already contain it |
| Sending must stop now | [Kill switch use](kill-switch.md) | Tenant switch first, global switch for everything |
| Work or a send is held by a process that is gone | [Stale claims](stale-claims.md) | Wait for the lease or the claim timeout, nothing is freed by hand |
| A send whose outcome nobody knows | [Uncertain sends](uncertain-sends.md) | Check the provider's records, never send again |
| The database is lost or damaged | [Restore incident](restore-incident.md) | Global switch off, then the [backup and restore runbook](backup-and-restore.md) |

## Rules that hold in every incident

1. **Never send a message again because its outcome is unknown.** An uncertain send is settled by a delivery report or by a member who resolves it as failed after checking the provider's records. Nothing retries it, and no runbook step does either.
2. **Never settle anything by writing to the database.** Every recovery goes through the application, as a member of the affected tenant, so the audit trail holds. The runtime database role cannot even read tenant rows without a signed tenant context.
3. **Stopping sending is always allowed and never needs a second opinion.** Either maintainer may turn a kill switch off alone. Turning sending back on needs the decider.
4. **A count that cannot be read is not zero.** A section of the operations summary that reads `UNAVAILABLE` tells you nothing about the backlog or the provider. Treat it as unknown.
5. **Keep customer data out of tickets and chats.** Record ids, counts, states and times. Never paste message bodies, phone numbers, names or tokens.

## Roles

Two roles, filled by the two maintainers, as in the [backup and restore runbook](backup-and-restore.md).

- **The decider** makes the calls: which severity, whether to flip a switch, whether an uncertain send is resolved as failed, when sending goes back on. The decider signs the evidence record.
- **The executor** runs the steps, reads results back to the decider and writes the evidence record as the incident goes.

Whoever notices the incident is the executor until the two agree otherwise. In a SEV2 one maintainer may hold both roles. In a SEV1, and in any restore, the roles are two different people.

Neither role is a role inside the application. There is no platform role: a maintainer sees and settles a tenant's items only as a member of that tenant with the right tenant role (`OWNER`, `ADMIN`, `OPERATOR` or `VIEWER`). Where a step needs a tenant role the maintainers do not hold, the tenant's owner or admin runs that step and the executor guides them. Each runbook names the tenant role every step needs.

## Severity

| Severity | When | Who |
| --- | --- | --- |
| SEV1 | A customer may have received, or may still receive, a wrong or repeated message. Or tenant data is at risk: lost, damaged, or possibly visible to another tenant. | Both maintainers at once. The global outbound switch goes off first ([kill switch](kill-switch.md)), then the incident's own runbook. |
| SEV2 | Everything else: work is slow, a provider is down and the gate is holding, a limit is refusing requests, a claim is waiting for its lease. | One maintainer handles it and tells the other the same day. |

When in doubt between the two, it is a SEV1. A SEV2 becomes a SEV1 the moment a rule above was broken or may have been.

## Escalation

1. **To the other maintainer.** At once for a SEV1, the same day for a SEV2. There is no on call rota and no pager. That is a known gap: an incident outside working hours waits until someone looks.
2. **To the tenant's owner.** Tell the owner of each affected tenant when their sending was stopped by a kill switch, when a send of theirs was resolved as failed, or when their data was restored from a backup. Say what happened, what they should check, and what they must not do (send the same message again).
3. **To Meta.** For a provider problem that the gate does not recover from, check Meta's status page and open a case with Meta's business support from the tenant's Meta business account. Only the account's owner can do that, so this goes through the tenant's owner.

## Where to look

- **The operations summary.** `GET /api/operations/summary`, or the "Operación" tab of the application. Every tenant role can read it. It shows one tenant's follow up backlog, the scheduler's last run and the provider health. The tab does not refresh by itself, use "Actualizar". The summary allows 30 calls per member per minute, then answers `429`.
- **The backend log.** `./scripts/dev-env.sh logs backend`, or `docker compose logs backend`. Every line carries a `[correlationId]`. The runbooks quote the log lines to search for.
- **The audit trail.** Kill switch flips, recoveries and resolutions each write an audit row attributed to the member who made the change. Nobody can read those rows in an incident today: the API has no audit route, the application has no audit screen, and the runtime database role cannot read tenant rows without a signed tenant context. The runbooks name the row types so that a later review knows what to expect. As proof of an action, record what you can read: the response of the call, the same resource read again, and the log line the runbook quotes.
- **Meters and alerts.** The scheduler, backlog and provider health meters can be scraped and have alert rules, see [below](#meters-and-alerts). The scrape is off by default, and then detection is the summary, the log and what users report. The other meters the runbooks name (admission, audit, AI, webhook, provisioning) are not exported ([ADR 0044](../adr/0044-operations-metrics-export.md)).

## Meters and alerts

To turn the scrape on, set these on every backend instance and restart it:

| Setting | Value |
| --- | --- |
| `DOKENE_OPERATIONS_METRICS_EXPORT_ENABLED` | `true` |
| `DOKENE_OPERATIONS_METRICS_EXPORT_TOKEN` | At least 32 letters, digits or `-._~+/`, for example from `openssl rand -hex 32`. Mount it as a file of that name under `/run/secrets/dokene` |
| `DOKENE_OPERATIONS_METRICS_EXPORT_ADDRESS` | `127.0.0.1` by default. Set another only on a private network the scraper shares: the listener speaks plain HTTP |
| `DOKENE_OPERATIONS_METRICS_EXPORT_PORT` | `9464` by default, never the application port |

Then point Prometheus at it. The rules expect the job name `dokene`:

```yaml
rule_files: [dokene-alerts.yml]   # infra/monitoring/dokene-alerts.yml
scrape_configs:
  - job_name: dokene
    metrics_path: /actuator/prometheus
    authorization:
      credentials_file: /run/secrets/dokene-scrape-token
    static_configs:
      - targets: ["backend.internal:9464"]
```

In Prometheus a meter's dots become underscores, with the unit and `_total` for counters at the end: `dokene.followup.backlog.oldest.due.age` is `dokene_followup_backlog_oldest_due_age_seconds`.

| Alert | Go to |
| --- | --- |
| `DokeneMetricsMissing` | Check that the backend runs and that the scraper has the token (`401` means it does not). If the scrape answers `200` without `dokene_` series, compare the running version with the rules file. Until it clears, no other alert can fire |
| `DokeneSchedulerStale`, `DokeneSchedulerRunUnknown`, `DokeneOldestDueWorkTooOld` | [Backlog growth](backlog-growth.md) |
| `DokeneMetricsReadFailing` | [Backlog growth](backlog-growth.md), with the database as the suspect. The gauges are unknown, not zero |
| `DokeneProviderUnhealthy`, `DokeneProviderHealthUnknown` | [Provider outage](provider-outage.md). `UNKNOWN` is normal while nobody sends |

The age limits come from `DOKENE_OPERATIONS_LAST_RUN_STALE_AFTER` and `DOKENE_OPERATIONS_METRICS_OLDEST_DUE_AGE_LIMIT`. Change the setting, not the rule. After changing a rule, run its tests from the repository root (Docker, no network):

```bash
docker run --rm --network none --entrypoint promtool --security-opt label=disable -v "$PWD/infra/monitoring:/rules:ro" prom/prometheus@sha256:a6f2ddb4d32d78318cb4b13444db5bc15121785be19b74599ae1067a9a20761c test rules /rules/tests/dokene-alerts-test.yml
```

Do not set `management.metrics.tags` or `management.metrics.enable`: startup fails with them while the scrape is on.

## Changing a deployment setting

Most switches and limits are read once at startup, so a change needs a restart of every backend instance. Two things to know before you change one under compose:

- `compose.yaml` passes only a few settings to the backend. Of those in these runbooks, only `DOKENE_MESSAGING_OUTBOUND_ENABLED` is passed, so a value in the env file works for it alone. For any other setting, add a compose file that sets it under `environment` of the `backend` service and pass it with `-f` after `compose.yaml`.
- A plain `docker compose up -d backend` without that `-f` drops the extra file's settings. Recreate the backend with the same list of files every time.

How to restart depends on whether you use an extra compose file:

- **Default files only** (the env file is enough, as for `DOKENE_MESSAGING_OUTBOUND_ENABLED`): `./scripts/dev-env.sh restart-backend`.
- **With an extra compose file:** `docker compose -f compose.yaml -f <your file> up -d backend`. The script takes no compose file arguments and runs plain `docker compose`, so on its own it recreates the backend from the default files and the extra file's settings are lost. To use the script anyway, export the same list first, for example `export COMPOSE_FILE=compose.yaml:<your file>` (paths from the repository root, or absolute), and keep it exported for every later restart.

After the restart, confirm that the setting took effect, by the startup log line the runbook quotes or by `docker compose exec backend printenv <SETTING_NAME>` (name the one setting, a bare `env` prints secrets). A restart makes the gateway answer `502` for a few seconds. Meta retries a callback that fails, so delivery reports are not lost.

## Evidence for every incident

Start the record when the incident starts, not after.

| Item | Value |
| --- | --- |
| Date, time noticed, and how it was noticed | |
| Decider and executor | names |
| Severity, and each time it changed | |
| Commit the backend was running | |
| Affected tenant ids | ids only |
| What the operations summary showed | the three sections, with the time read |
| Log lines that matter | with their `correlationId` |
| Each action taken | time, who, and the proof you can read: the response of the call, the resource read again, or the log line |
| What was compared against the provider's records | recipient count and time window, no personal data |
| Who was told | other maintainer, tenant owners, Meta, with times |
| Time the incident ended, and what state was left | open items by id |

Each runbook adds the items of its own incident. Keep the record with the incident's ticket. After a SEV1, write a postmortem.
