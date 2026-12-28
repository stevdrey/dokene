# Runbook: backlog growth

Follow up work piles up and does not drain: the due count keeps rising, or the oldest due item keeps getting older. The design is in [ADR 0040](../adr/0040-recurring-follow-up-scheduler.md) (scheduler), [ADR 0037](../adr/0037-durable-multi-instance-follow-up-work-claiming.md) (claims), [ADR 0039](../adr/0039-bounded-follow-up-retries-and-explicit-recovery.md) (retries and recovery) and [ADR 0042](../adr/0042-operational-read-model.md) (the summary). Shared rules, roles and escalation are in [the index](README.md).

A backlog by itself harms nobody: in Phase 4 the scheduler never approves, creates or sends a message. A backlog is usually a SEV2. The risk is in the cure, so this runbook is mostly about finding the cause before touching anything.

## Detection

**The operations summary** (`GET /api/operations/summary`, any tenant role), section `backlog`:

| Field | Meaning | Worry when |
| --- | --- | --- |
| `due` | Work that could be claimed now | It rises across several reads |
| `oldestDueAgeSeconds` | Age of the oldest due item, `null` when nothing is due | It keeps growing past a few scheduler intervals (the interval is 1 minute by default) |
| `pending`, `claimed`, `retry` | Waiting, being worked, waiting for a retry | `retry` rising means work is failing, not just slow |
| `expiredClaims` | Claimed work whose lease ran out | Above zero for more than a few minutes, see [stale claims](stale-claims.md) |
| `exhausted` | Work that used up its attempts | Above zero: someone has to recover each one, see below |

Every count is `{count, capped}`. A capped count means "at least this many" (the cap is 1000 by default) and shows as "N+" on the "Operación" tab.

Section `lastRun`, field `state`:

| State | Meaning |
| --- | --- |
| `OK` | The last tick ran |
| `FAILED` | The last tick was recorded and did not run cleanly |
| `STALE` | No tick was recorded for longer than `DOKENE_OPERATIONS_LAST_RUN_STALE_AFTER` (5 minutes by default). `STALE` wins over `FAILED`. The tab shows "Sin actividad reciente" |
| `NEVER_RAN` | No tick was ever recorded |
| `DISABLED` | The instance that answered runs no scheduler stage. It replaces only `NEVER_RAN` and `STALE` |

A section that reads `{"availability":"UNAVAILABLE"}` (on the tab, "No disponible") could not be read. It is not zero and not healthy. Look for the log line `Operations summary section unavailable; section=…, exceptionClass=…`, or for `Provider health not readable; provider=…, errorType=…` when the section is `providerHealth`, and treat the database as the suspect.

**Log lines** (`./scripts/dev-env.sh logs backend`):

- `Follow-up scheduler enabled; workerId=…` at startup. If it is missing, the scheduler is off.
- `Follow-up scheduler tick; workerId=…, tenantsVisited=…, itemsClaimed=…, tenantsDeferred=…, tenantsNotAdmitted=…, failures=…, cutShort=…`. Logged only when a tick did something or was cut short.
- `Follow-up scheduler tick failed`, `Follow-up scheduler could not list tenants; tick skipped`, `Follow-up scheduler stage failed; continuing; stage=…`.
- `Follow-up work deferred while providers are unavailable`.
- `Follow-up work exhausted with its attempts spent`.
- `Scheduler run not recorded; outcome=…`. The tick ran but its record was not written, so `lastRun` may read `STALE` while work drains.

**Alerts**, where the [scrape is on](README.md#meters-and-alerts): `DokeneSchedulerStale`, `DokeneSchedulerRunUnknown`, `DokeneOldestDueWorkTooOld` and `DokeneMetricsReadFailing`.

**Meters**, exported by the same scrape: `dokene.followup.backlog.items{state}`, `dokene.followup.backlog.capped{state}` (1 when that total reached its cap, 100,000 by default, and so means "at least this many"), `dokene.followup.backlog.oldest.due.age`, `dokene.followup.scheduler.last.ran.age`, `dokene.followup.scheduler.ticks{outcome}`, `dokene.followup.scheduler.ticks.cut.short`, `dokene.followup.scheduler.tick.tenants{result}`, `dokene.operations.run.record.failures`, `dokene.operations.metrics.read.failures{source}`. No meter carries a tenant id.

## Roles

One maintainer may hold both roles while this is a SEV2. Reading the summary needs any tenant role. Recovering exhausted work needs `OWNER`, `ADMIN` or `OPERATOR` in that tenant.

## Find the cause first

Work through these in order. Each is a way the code itself decides not to drain.

| Check | How | If so |
| --- | --- | --- |
| The scheduler is off | `lastRun.state` is `DISABLED` or `NEVER_RAN`, and no `Follow-up scheduler enabled` line at startup | This is the default. It stays off until the Phase 4 certification passed and an operator approved it ([ADR 0040](../adr/0040-recurring-follow-up-scheduler.md)). A backlog here is expected. Do not turn it on to clear a backlog |
| Processing is off beneath the master switch | The deployment sets `DOKENE_FOLLOW_UP_SCHEDULER_PROCESSING_ENABLED=false` | Intended. Generation still records candidates, so `pending` and `due` grow |
| The provider is not healthy | Section `providerHealth`, field `state` | `UNAVAILABLE` claims nothing. `DEGRADED` and `UNKNOWN` claim one item per batch, which is slow on purpose. Go to [provider outage](provider-outage.md). The seeded state is `UNKNOWN` until a first send signal arrives |
| Ticks stopped | `lastRun.state` is `STALE` with the scheduler on | The instance is down, hung or cannot reach the database. Check that the backend is running and read the log for `tick failed` or `could not list tenants` |
| Ticks fail | `lastRun.state` is `FAILED`, or `stage failed` lines | Read the exception next to the line. A database outage is the usual cause |
| Ticks are cut short | `cutShort=true` in tick lines | The tick ran out of `DOKENE_FOLLOW_UP_SCHEDULER_MAX_TICK_DURATION` (30 seconds). More work arrives than one tick handles, see capacity below |
| Tenants are deferred | `tenantsDeferred` above zero in tick lines | More tenants have work than `DOKENE_FOLLOW_UP_SCHEDULER_TENANTS_PER_TICK` (50). They are served in later ticks |
| Work fails and retries | `retry` and `exhausted` rise | Find the failure in the log. Retries back off from 1 minute up to 30 minutes, so a burst of failures drains slowly even after the cause is gone |
| Claims are stuck | `expiredClaims` stays above zero | [Stale claims](stale-claims.md) |

## Containment

Usually none is needed: a backlog sends nothing. Contain only when the backlog is a symptom of something harmful.

- If work is failing in a way that could cause an outside effect, stop processing: set `DOKENE_FOLLOW_UP_SCHEDULER_PROCESSING_ENABLED=false` (or the master switch `DOKENE_FOLLOW_UP_SCHEDULER_ENABLED=false`) and restart every instance. See [the index](README.md) for how to set a value that `compose.yaml` does not pass. A tick still running at shutdown leaves its claims to lease expiry.
- If a customer may have been messaged wrongly, this is a SEV1: [kill switch](kill-switch.md) first.

Do not requeue exhausted work to "get things moving" while the cause is still there. A requeue spends one of the item's three requeues and the work fails again.

## Escalation

Tell the other maintainer the same day. Raise to SEV1 if any exhausted item has an unknown outcome and a message may have gone out for it, then follow [uncertain sends](uncertain-sends.md). If the provider is the cause, the escalation of [provider outage](provider-outage.md) applies.

## Recovery

1. **Remove the cause** found above. For a provider outage, wait for the gate. For a stopped instance, restart it.
2. **Let it drain.** With the cause gone, due work is claimed on the next ticks, at most `DOKENE_FOLLOW_UP_SCHEDULER_WORK_BATCH_SIZE` (10) items per tenant per tick. Watch `due` fall and `oldestDueAgeSeconds` shrink over several reads.
3. **Recover exhausted work**, one item at a time, as a member of the tenant. There is no screen for this and no way to recover everything at once, by design.
   - List: `GET /api/follow-up-work/recovery?limit=50` (any tenant role). Each item has `candidateId`, `lastFailure`, `outcomeUnknown`, `attempts`, `recoveryCount`.
   - For an item with `outcomeUnknown` false: `POST /api/follow-up-work/recovery/{candidateId}` with body `{"action":"REQUEUE"}` and header `If-Match: "<recoveryCount>"`. It needs `OWNER`, `ADMIN` or `OPERATOR`.
   - For an item with `outcomeUnknown` true (`OUTCOME_UNKNOWN` or `LEASE_EXPIRED`): never requeue. Follow [stale claims](stale-claims.md), which ends in `{"action":"RESOLVE"}`.
   - A `409` names why nothing changed: `STALE_VERSION` (read the list again), `NOT_EXHAUSTED`, `OUTCOME_UNKNOWN` (requeue refused, resolve instead), `REQUEUE_LIMIT_REACHED` (three requeues spent, resolve it), `CUSTOMER_HAS_NEWER_WORK` (resolve it, the newer work stands).
   - Confirm each recovery by the log line `Follow-up work recovered; …` and by reading the recovery list again. Each one also writes an audit row, `FOLLOW_UP_WORK_REQUEUED` or `FOLLOW_UP_WORK_RESOLVED`, which nobody can read today, see [the index](README.md).
4. **Capacity.** If ticks are cut short or tenants deferred with nothing failing, the settings are too small for the load: interval, tenants per tick, batch size and tick duration (`DOKENE_FOLLOW_UP_SCHEDULER_*`). Changing one needs a restart of every instance, and `DOKENE_OPERATIONS_LAST_RUN_STALE_AFTER` must stay greater than the interval plus twice the tick duration or startup fails. Change one value, restart, watch several ticks.

Two things cannot be undone, so the decider makes these calls: turning processing on completes each due cycle for good in Phase 4 ([ADR 0040](../adr/0040-recurring-follow-up-scheduler.md)), and a `RESOLVE` closes an item for good.

## Evidence

In addition to [the shared record](README.md):

| Item | Value |
| --- | --- |
| `backlog` counts and `oldestDueAgeSeconds` | at the start, after the cause was removed, and at the end |
| `lastRun.state` and `providerHealth.state` | at the same three times |
| The cause, and the log line or setting that showed it | |
| Scheduler settings in effect | master switch, both stage switches, interval, batch size |
| Each recovered item | `candidateId`, action, `recoveryCount` before, who, time |
| Items left exhausted on purpose | `candidateId` and why |
