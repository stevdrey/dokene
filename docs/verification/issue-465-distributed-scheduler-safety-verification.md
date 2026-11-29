# Phase 4 A5: distributed scheduler safety and Phase 1–3 regression (issue 465)

Verification of the composed Phase 4 scheduling lane: candidate generation (A1, [ADR 0036](../adr/0036-deterministic-recurring-follow-up-candidates.md)), the work ledger (A2, [ADR 0037](../adr/0037-durable-multi-instance-follow-up-work-claiming.md)), retries and recovery (A3, [ADR 0039](../adr/0039-bounded-follow-up-retries-and-explicit-recovery.md)) and the scheduler (A4, [ADR 0040](../adr/0040-recurring-follow-up-scheduler.md)), with the provider health adapter (B1, [ADR 0038](../adr/0038-provider-health-gate.md), [#481](https://github.com/stevdrey/dokene/issues/481)). Part of epic [#457](https://github.com/stevdrey/dokene/issues/457). The integrated Phase 4 certification stays with [#466](https://github.com/stevdrey/dokene/issues/466).

**Tested product code:** `main` @ `fd118c89` (merge of PR #479, A4). This change adds one test class and this report. It changes no production code, configuration, migration or dependency, so the product tree under test is the tree of `fd118c89`.

**Run:** 2026-11-28, on a developer workstation. OpenJDK 27.0.1.1 (the build's toolchain), Gradle Wrapper, Docker 29.10.1 with Testcontainers (the PostgreSQL image pinned in `compose.yaml`), Node for the frontend. Everything ran offline: AI provider `fake`, no Meta credentials, no network provider call. All data is synthetic: generated tenants, customers and phone numbers that never leave the test database.

This report proves the scenarios it lists. It does not claim that no other defect exists.

## Verdict

| Area | Result |
| --- | --- |
| Synthetic distributed harness (this issue) | **PASS**: 8 of 8 scenarios, in 3 consecutive runs |
| Real A1–A4 suites | **PASS** |
| Real B1 suites (provider health, adapter) | **PASS** |
| Real B2 admission adapter | **BLOCKED**: not implemented yet ([#459](https://github.com/stevdrey/dokene/issues/459) open). Covered only by a fixture, which certifies nothing about B2 |
| Phase 1–3 backend regression (`./gradlew check`) | **PASS**: see [Phase 1–3 regression](#phase-13-regression) |
| Frontend regression (`npm test`, `npm run build`) | **PASS** |

**Overall A5 verdict: BLOCKED on B2.** The issue requires the real B2 adapter to run before acceptance, and it does not exist yet. Everything that exists today passed. When B2 merges, the remaining step is: re-run the harness and the suites listed below on the new `main`, with the B2 adapter wired in place of `BudgetFixture`, and record the SHA here.

## Synthetic harness

`backend/src/test/java/io/github/stevdrey/dokene/tenant/security/FollowUpDistributedSchedulerSafetyIntegrationTest.java`

Each coordinator in the harness is the real A1–A4 composition (`FollowUpCandidateGenerator`, `FollowUpWorkLedger`, `FollowUpWorkProcessor`, `FollowUpSchedulingCoordinator`) against PostgreSQL with forced RLS and the runtime role. Each has its own worker id and injected clock, and stands for one backend instance. Two coordinators sharing the database stand for two instances.

Fixture ports are used only where the issue allows them:
- work handlers that stall, fail or begin an effect;
- `BudgetFixture`, a B2 stand-in that grants a bounded number of items and records what it was asked;
- a `HEALTHY` provider health fixture, except where the real B1 adapter (`FollowUpProviderHealthAdapter`) is wired.

The harness never touches other tests' tenants: the tenant page comes from the real V51 finder, filtered to the test's own tenants.

**No provider calls.** The provider ports are Spring spies: `MessagingProvider`, `ProviderReachabilityProbe`, `TemplateProviderGateway`, `AiProvider` and `ProviderHealthRecorder`. After every scenario the harness checks:
- the first four were never called;
- no provider health signal was recorded (the store behind the recorder may serve the B1 adapter's reads);
- no outbound message exists for the test tenants.

The first run of the harness showed that this check does catch calls: it failed on the health store's reads before the check was narrowed to `record`.

| Issue requirement | Scenario (test method) | Result |
| --- | --- | --- |
| Two instances | `twoInstancesWithHandlersInFlightHandleEachCycleExactlyOnce`: two coordinators tick six times each, at once, over two tenants with six due customers each. Handlers renew their lease and take 15 ms, so claims overlap. The real B1 adapter reads a stored `HEALTHY` state, and the B2 fixture grants 3 items per visit. Each of the 12 cycles was handled exactly once and completed on attempt 1. No tick claimed more than the fixture granted (3 per tenant, 2 tenants per tick), and some tick claimed more than 2. Only the adapter's `HEALTHY` read allows that: `UNKNOWN`, `DEGRADED` or a missing monitor caps every visit at one work claim. The fixture was asked only for the test tenants, always for the configured batch. The shared health row was not written, and no audit event was written by scheduling. | PASS |
| Crash and lease expiry; fencing | `aStalledHolderWhoseLeaseExpiredCannotCommitOverTheInstanceThatTookOver`: instance A's handler stalls (a frozen pod). Instance B, past A's lease, takes the item over and completes it as attempt 2. When A wakes up and reports `Completed`, its outcome is fenced off: A's tick completes nothing, and the item stays as B completed it. | PASS |
| Crash after an effect began (no blind replay) | `aHolderLostAfterBeginningAnEffectSendsItsItemToRecoveryNeverToAnotherInstance`: A calls `beginEffect` and then stalls past its lease. B never runs its handler: its claim exhausts the item as `OUTCOME_UNKNOWN`. A's late `Completed` records nothing. Recovery lists it as an unknown outcome and refuses `REQUEUE`. The customer's newer cycle is recorded but not enqueued until a member's `RESOLVE`, after which it is processed once. | PASS |
| Retry exhaustion | `transientFailuresAcrossInstancesBackOffAndExhaustAtTheAttemptLimit`: transient failures alternate between two instances. Before the backoff ends the other instance claims nothing. The third attempt exhausts the item with `PROCESSING_ERROR`, and nothing claims it an hour later. Recovery lists it as a safe failure; a member's `REQUEUE` makes it claimable and the next tick completes it. The handler ran exactly 3 times before the requeue. | PASS |
| Timezone and DST | `twoInstancesStartEachCycleAtLocalMidnightUnderTheOffsetInForceAcrossFallBack`: tenant in `America/New_York`, 1-day cadence. One purchase is at 12:00 EDT on 2025-11-01 (due on the local 2025-11-02) and one at 11:00 EST on 2025-11-02 (due on the local 2025-11-03). Two instances alternate ticks at 03:59:59Z, 04:00Z, 05:30Z and 06:30Z (the repeated local hour) on 2025-11-02, and at 04:59:59Z and 05:00Z on 2025-11-03. The first cycle is recorded at 04:00Z (local midnight under -04:00). The second is recorded at 05:00Z (local midnight under -05:00), not at 04:00Z as a fixed -04:00 offset would do, and not at a UTC boundary. Each cycle is due and generated on its local date and is recorded and completed exactly once. The spring-forward case stays covered by `FollowUpCandidateGenerationIntegrationTest`. | PASS |
| Tenant scope | `ticksRunOnlyFromTrustedScopeAndSkipATenantSuspendedAfterThePageWasRead`: a tick started inside a tenant scope throws and writes nothing. A tenant suspended after its page was read is visited but gets no candidate, no item, no claim and no budget request. | PASS |
| Tenant isolation and RLS | `scheduledWorkStaysInsideItsTenantUnderForcedRowLevelSecurity`: after a tick over two tenants, tenant B's scope sees none of tenant A's candidates or items, at the service level and on a raw runtime-role connection, even when it asks for tenant A by id. A runtime connection without a tenant context sees none. The runtime role's `DELETE` on work items is refused with SQLSTATE `42501`. | PASS |
| Consent and do-not-contact | `contactPolicyChangesAfterGenerationNeverLeadToAMessageAndStopNewCycles`: consent is revoked for one customer and do-not-contact is set for another after their candidates were recorded. Processing still only records the cycles. The last-moment contact gate (`ContactPolicyService.evaluate`) refuses both customers, and no message exists. On their next cycle, only the customer who can still be contacted gets a candidate. | PASS |
| No provider calls on candidate generation | All scenarios, through the spies above. | PASS |

Stability: after the review changes below, the class ran 3 times in a row with `--rerun`, each time 8 tests, 0 failures, 0 errors, 0 skipped (16.2 s, 17.8 s and 18.7 s).

Independent review (round 1) found no blocker. Two of its optional findings were fixed before publication:
- the two-instance scenario did not depend on the B1 `HEALTHY` read, because a single-claim fallback also drained the work. It now asserts the per-tick claim bounds above;
- the DST scenario could not tell the zone rules from a fixed -04:00 offset. It now records a cycle that starts after the transition.

### Limits of the harness

- Instances are coordinators in one JVM. Separate operating-system processes sharing one database are covered by the A2 suite `FollowUpWorkLedgerMultiProcessIntegrationTest`, which ran in the regression below. It works at the ledger level, not at the coordinator level.
- A crash is simulated by a holder that stalls past its lease, which is what a takeover sees after a real crash. A `kill -9` of a JVM in the middle of a coordinator tick is not exercised here. The A2 multi-process suite destroys a claiming process.
- Clocks are injected and kept consistent. Clock skew between instances, beyond what lease expiry tests imply, is not exercised. ADR 0037 decision 7 requires clocks to stay close.
- B2 is a fixture. Atomic distributed budget enforcement, noisy tenants and fail-closed behaviour of the real adapter are B2's own acceptance ([#459](https://github.com/stevdrey/dokene/issues/459)), to be re-run here when it lands.
- The record-only Phase 4 handler never calls `beginEffect`. The effect path is exercised only through a fixture handler.
- With the record-only handler, "no message" holds by construction. The consent scenario checks the last-moment contact gate by calling `ContactPolicyService.evaluate`, not through a send. The send-time gate itself is covered by the Phase 3 suites.

## Real A1–A4 and B1 suites

All ran inside the `./gradlew check` below, on the same tree.

| Lane | Suites |
| --- | --- |
| A1 candidates | `FollowUpCandidateGenerationIntegrationTest`, `FollowUpCandidateGeneratorTest`, `JdbcFollowUpCandidateRepositoryOrderTest` |
| A2 ledger | `FollowUpWorkLedgerIntegrationTest`, `FollowUpWorkLedgerMultiProcessIntegrationTest` (separate JVM processes), `FollowUpWorkLedgerTest` |
| A3 retry and recovery | `FollowUpWorkRecoveryIntegrationTest`, `FollowUpWorkProcessorTest`, `FollowUpRetryPolicyTest` |
| A4 scheduler | `FollowUpSchedulerIntegrationTest`, `FollowUpSchedulingCoordinatorTest`, `FollowUpSchedulerPropertiesTest` |
| B1 provider health | `FollowUpProviderHealthIntegrationTest`, `FollowUpProviderHealthAdapterTest`, `DefaultProviderHealthGateTest`, `ProviderHealthPolicyTest`, `ProviderHealthPropertiesTest`, `ProviderHealthTelemetryTest` |
| B2 admission | none: no adapter exists. **BLOCKED** |

Open B1 follow-ups that this report does not cover: [#477](https://github.com/stevdrey/dokene/issues/477) (probe lease token precision) and [#478](https://github.com/stevdrey/dokene/issues/478) (non-200 2xx probe responses).

## Phase 1–3 regression

| Check | Kind | Result |
| --- | --- | --- |
| `cd backend && ./gradlew check` | automated | PASS: 265 suites, 3698 tests, 0 failures, 0 errors, 0 skipped (4 min 45 s) |
| `cd frontend && npm test` | automated | PASS: 51 files, 1151 tests |
| `cd frontend && npm run build` | automated | PASS |

The backend suite includes the Phase 1–3 journeys and security suites, for example `ApprovedSendJourneyIntegrationTest`, `DispatchRecoveryIntegrationTest`, `Phase3UnexpectedFailureIntegrationTest`, the tenant RLS suites and the authorization suites. The scheduler stayed disabled by default throughout (`FollowUpSchedulerIntegrationTest.theConfiguredSchedulerIsOffByDefault`).

Not run here (no change to their scope): the live Meta legs, live OpenAI and the browser journeys of the Phase 3 certification. They need credentials or a running stack and are out of this offline A5 scope; [#466](https://github.com/stevdrey/dokene/issues/466) decides what the integrated certification re-runs.

## Residual risks

- **B2 is missing.** Until its adapter exists, the coordinator admits the configured batch (ADR 0040 decision 9). The scheduler must stay disabled (ADR 0040, Enabling).
- **Enabling processing cannot be undone for the ledger**, because the record-only handler settles every cycle it claims (ADR 0040, Enabling). This is unchanged and is an operator decision, not a defect.
- **The limits of the harness** listed above.

## Reproduce

```bash
cd backend
./gradlew test --tests '*FollowUpDistributedSchedulerSafetyIntegrationTest'
./gradlew check
cd ../frontend
npm test
npm run build
```

Docker must be available for Testcontainers. No credential, network provider or running stack is needed.
