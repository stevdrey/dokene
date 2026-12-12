# ADR 0042: Operational Read Model for the Follow-Up Scheduler

## Status

Accepted. Issue: [#502](https://github.com/stevdrey/dokene/issues/502), slice A of [#462](https://github.com/stevdrey/dokene/issues/462) (B3), part of epic [#457](https://github.com/stevdrey/dokene/issues/457). This decision delivers the tenant summary route and the scheduler run row. The platform meters are slice B, issue [#503](https://github.com/stevdrey/dokene/issues/503).

## Context

Nobody can see how the follow-up scheduler ([ADR 0040](0040-recurring-follow-up-scheduler.md)) is doing without reading logs or the database. An operator cannot tell "nothing to do" from "nothing is running", and the tick summary is only a log line. ADR 0040 left bounded counts by state, the last run outcome and metrics to B3.

Three things make this more than a few queries. The scheduler and the provider health row ([ADR 0038](0038-provider-health-gate.md)) are shared by all tenants, so whatever a tenant is shown of them must not reveal other tenants' traffic. A dashboard left open must not load the database. And the scheduler must keep running whatever happens to the code that observes it.

## Decision

1. **One read only module.** A new top level package `operations` joins small read ports into one tenant route. It depends only on `tenant`, `database`, `ratelimit`, `http`, `messaging.domain`, the one port `messaging.application.ProviderHealthReader`, and these classes of `followup.application` with their nested types: the read ports `FollowUpBacklogReader` and `FollowUpPlatformBacklogReader`, the observer port `FollowUpTickObserver` with the tick summary `FollowUpSchedulingCoordinator.TickSummary`, and the settings `FollowUpSchedulerProperties` (narrowed in issue 545). It never reaches the work ledger repository, the send port or a dispatch class, and no other module depends on it. Two ArchUnit rules with a negative proof enforce this.
2. **One route.** `GET /api/operations/summary` requires `FOLLOWUP_READ`, which all four roles hold; the permission matrix of [ADR 0023](0023-phase-3-outbound-messaging-contracts.md) does not change. It takes no input and answers three sections, `backlog`, `lastRun` and `providerHealth`, each with `availability` (`AVAILABLE` or `UNAVAILABLE`), under `Cache-Control: no-store`. A successful read writes no audit entry, like the other read routes.
3. **The follow-up module owns the counts.** `FollowUpBacklogReader` in `followup.application` returns six counts for one tenant, measured against the database clock of the one statement that reads them:

   | Count | Rows of `follow_up_work_items` |
   | --- | --- |
   | `pending` | `state = 'PENDING'` |
   | `due` | `state IN ('PENDING','RETRY_DUE') AND available_at <= now` |
   | `claimed` | `state = 'CLAIMED'` |
   | `expiredClaims` | `state = 'CLAIMED' AND lease_expires_at < now` |
   | `retry` | `state = 'RETRY_DUE'` |
   | `exhausted` | `state = 'EXHAUSTED' AND collapsed_into IS NULL`, the rows the recovery list shows |

   Each count is `{count, capped}`. The query stops at `count-cap + 1` rows per count, so a count above the cap reads as the cap with `capped: true`. `oldestDueAgeSeconds` is the age of the oldest due row in whole seconds, or `null` when nothing is due. Every count carries an explicit `tenant_id` predicate and also runs under row level security. The existing partial indexes serve the counts; there is no new index.
4. **One platform row for the last run.** V53 adds `dokene.scheduler_runs` with one seeded row: `last_outcome` (`RAN`, `TENANTS_UNAVAILABLE` or `FAILED`), `last_recorded_at`, `last_ran_at` and `last_cut_short`. It has no tenant id and no counts, so nothing in it reflects one tenant's work. The runtime role may only read and update it. Last writer wins across instances.
5. **The scheduler reports through its own port.** `FollowUpTickObserver` in `followup.application` has `onTick(summary)` and `onTickFailed()`. `FollowUpSchedulingCoordinator.scheduledTick()` calls every observer after the tick returns, or after a tick failure it survives. A fatal virtual machine error rethrows and notifies nobody; the row then reads stale. Direct calls to `tick()` notify nobody. A scheduled tick takes one stop generation and makes one attempt at the tick lock: a refused attempt runs no tick and answers `OVERLAPPING`, and an admitted tick holds the lock until its observers return, so stopping waits for their writes too, up to `shutdown-timeout` (issue 545). Before each observer the coordinator checks whether a stop has begun since the generation was taken; if so no further observer is told, which covers a tick that ends during shutdown, a stop that times out while an earlier observer runs, and a tick that outlives a stop followed by a restart. The row of such a tick reads stale, like any other tick cut off by a shutdown, and the tick meters do not count it. Shutdown stays bounded, so this narrows the race without removing it: an observer already running when the wait times out is not interrupted, and its write may meet a closing datasource. The run row observer then counts the failed write in `dokene.operations.run.record.failures` and logs one warning with closed values. This residual risk is accepted; it needs a run row write that outlasts `shutdown-timeout`.
6. **An observer can never fail or cancel a tick.** Each observer catches its own failures. The coordinator also wraps each observer call and logs only the exception class, under the same rule as the tick itself: only a virtual machine error other than a stack overflow escapes. The run row observer writes only for `RAN`, `TENANTS_UNAVAILABLE` and a failed tick, so a disabled, stopped or overlapping scheduler issues no statement. The write is one `UPDATE` in its own transaction with `lock_timeout` and `statement_timeout` set to `read-timeout`. A write that fails, times out or finds no row is counted in `dokene.operations.run.record.failures` and logged with closed values.
7. **`lastRun.state` is decided on the server** from the row, in this order: `NEVER_RAN` when nothing was recorded; `STALE` when the database clock is more than `last-run-stale-after` past `last_recorded_at`; `OK` when the outcome is `RAN`; otherwise `FAILED`. `DISABLED` replaces `NEVER_RAN` and `STALE` only when the serving instance has neither generation nor processing active. A fresh row written by another instance is reported as it is. The section returns the state and nothing else.
8. **What a tenant may see of shared state.** The provider's effective `state` and `stateChangedAt` (whole seconds), and the scheduler's `lastRun.state`. Withheld: the time of the last provider signal, because it moves whenever any tenant sends; the cool down, counters and probe lease; every run time; and the cut short flag, because a tick is cut short by all tenants' work together. Every number in the response is the caller's own.
9. **Each section is read on its own.** `OperationsSummaryService` is not transactional. Each section runs in its own read only transaction whose first statement sets `statement_timeout` to `read-timeout`. A section whose read fails or times out answers exactly `{"availability":"UNAVAILABLE"}`; the others answer and the status stays `200`. Unknown is never shown as zero or healthy. `dokene.operations.summary.sections` counts reads by `section` and `availability`.
10. **Bounded calls.** After the permission check the route admits the call through an `ActorCallBudget` keyed by tenant and identity (`actor-calls-per-minute`, default 30, with a high `tenant-calls-per-minute` safety ceiling). A refused call answers `429` with `Retry-After`, an empty body and no statement, and increments `dokene.operations.summary.refusals`. The budget is in memory per instance.
11. **Empty error bodies.** `401`, `403`, `429` and `500` carry no body. A tenant selection that the tenant filter refuses (no `X-Tenant-Id`, a malformed one, or no membership) is answered by the module's own `TenantSelectionRejectionResponder`, which writes the status and commits the response, so the container's error page is never written. Any other failure inside a filter, which no controller advice sees, is answered on the error dispatch by `Phase3ErrorPageFilter`: operations paths are in a path list of their own whose `500` is written with nothing in it, not the Phase 3 problem body.
12. **Validated settings.** `dokene.operations` is bound and range checked at startup. A second startup check refuses a `read-timeout` that is not shorter than `dokene.datasource.statement-timeout`, and, on an instance where the scheduler is active, a `last-run-stale-after` that is not greater than the scheduler `interval` plus twice `max-tick-duration` (a tick can overrun its deadline by the tenant in progress).
13. **The platform view is meters only.** There is no platform role, no platform route and no exposed actuator endpoint. Slice B adds tick meters and capped platform backlog gauges.

## Platform backlog function

Added with the platform meters (issue [#503](https://github.com/stevdrey/dokene/issues/503)).

1. **One privileged read.** V54 adds `dokene.count_follow_up_backlog(capability_payload, capability_signature, max_count)`, a `SECURITY DEFINER` function, so it can count past row level security. It is the only path by which the module reads work items of more than one tenant. The public role has no right to run it; the runtime role does.
2. **Its own capability.** It returns no row unless it is given a signed maintenance capability for task `00000000-0000-0000-0000-000000000005` (`MaintenanceTask.OPERATIONS_BACKLOG`). A capability for another task, a tenant context, a bad signature or a `max_count` below 1 gets no row. `JdbcFollowUpPlatformBacklogReader` treats no row as a failed read, never as a backlog of zero.
3. **Totals and one age only.** The answer is one row: `pending`, `due`, `claimed`, `expired_claims`, `retry_due`, `exhausted` and `oldest_due_seconds`. There is no tenant id and no value per tenant. The six totals use the predicates of decision 3 without the tenant filter, and a test proves the totals equal the sum of what each tenant is shown.
4. **Bounded cost.** Each total stops counting at `LEAST(max_count, 100000)` rows; `max_count` comes from `dokene.operations.metrics.count-cap`. The oldest due age is the smallest of one probe of `ix_follow_up_work_items_available` per `ACTIVE` tenant, so its cost follows the number of tenants and not the number of rows.
5. **Gauges read lazily and rarely.** `dokene.followup.backlog.items` (by `state`), `dokene.followup.backlog.oldest.due.age` and `dokene.followup.scheduler.last.ran.age` are bound by `OperationsPlatformGauges`. A source is read only when something reads the registry, at most once per `dokene.operations.metrics.refresh` per instance, in a read only transaction whose first statement sets `statement_timeout` to `read-timeout`, with no tenant context. After a failed read the last value stands for one more period, then the gauge has no value (NaN) until a read works. Each failed read increments `dokene.operations.metrics.read.failures` by `source` (`BACKLOG` or `RUN`).
6. **Tick meters.** `OperationsTelemetry` is a second tick observer. Every scheduled tick that ends before a stop begins increments `dokene.followup.scheduler.ticks` by `outcome` (a tick that threw counts as `FAILED`), `dokene.followup.scheduler.ticks.cut.short`, `dokene.followup.scheduler.tick.items` by `kind` and `dokene.followup.scheduler.tick.tenants` by `result`, by the counts of the tick summary. A tick that ends once a stop has begun is not counted (decision 5, issue 545). It catches its own failures, as decision 6 requires.
7. **Closed tags.** Every meter of the module carries only tag keys and values from closed sets. A test scans the whole registry for meters named `dokene.operations.*` or `dokene.followup.*` and fails on any other name, key or value. No meter carries a tenant id, a worker id or free text.
8. **No tenant sees these numbers.** The tenant route never runs the function and never reads the gauges. The last ran age is a run time, which decision 8 withholds from tenants; it exists as a meter only.

## Consequences

- The dashboard (B4) gets one call with closed values and can show unknown, stale and failed states without rules of its own. It cannot show "last ran 4 minutes ago", because the tenant response carries the state only.
- Query cost per call is fixed by the caps and the timeout, and the call rate by the budget. The real ceiling is the limit times the number of instances.
- A count above the cap reads as "1000+", so a very large backlog is not sized exactly from this route.
- The run row is one row. It does not say which instance ran, and a healthy instance hides a broken one.
- `STALE` wins over `FAILED`, so an old failure reads as stale. `NEVER_RAN` also covers a scheduler whose run row write has failed since the first start; the failure counter shows that, the tenant state does not.
- On an instance whose scheduler is on, a platform where nobody runs the scheduler reads `NEVER_RAN` or `STALE`, not `DISABLED`.
- The coordinator has one more collaborator. Its ten argument constructor stays, for callers that observe nothing.
- V53 is additive. Rolling back to a release without the module leaves the row unused.
- V54 is additive too. It is one more `SECURITY DEFINER` function to keep reviewed, with a task id of its own.
- The platform meters are only useful once a scrape or push path exists, which this decision does not build. Until then nothing reads the registry, so the platform count never runs.
- The platform count runs at most once per refresh per instance. The totals are capped scans and the age is one index probe per active tenant, so its cost grows with the number of tenants.

## Out of scope

- A metrics export path (a scrape endpoint or a push), which is its own security decision.
- A platform identity or a platform diagnostics route.
- The tenant send pause and the admission decisions counter of [ADR 0041](0041-shared-admission-budget.md). Neither is in the HTTP read model; the counter stays a meter.
