# Phase 4 A5: distributed scheduler safety and Phase 1–3 regression (issue 465)

Verification of the composed Phase 4 scheduling lane: candidate generation (A1, [ADR 0036](../adr/0036-deterministic-recurring-follow-up-candidates.md)), the work ledger (A2, [ADR 0037](../adr/0037-durable-multi-instance-follow-up-work-claiming.md)), retries and recovery (A3, [ADR 0039](../adr/0039-bounded-follow-up-retries-and-explicit-recovery.md)) and the scheduler (A4, [ADR 0040](../adr/0040-recurring-follow-up-scheduler.md)), with the provider health adapter (B1, [ADR 0038](../adr/0038-provider-health-gate.md), [#481](https://github.com/stevdrey/dokene/issues/481)) and the shared admission budget (B2, [ADR 0041](../adr/0041-shared-admission-budget.md), [#459](https://github.com/stevdrey/dokene/issues/459), wired into candidate generation by [#499](https://github.com/stevdrey/dokene/issues/499)). Part of epic [#457](https://github.com/stevdrey/dokene/issues/457). The integrated Phase 4 certification stays with [#466](https://github.com/stevdrey/dokene/issues/466).

**Tested product code:** `main` @ `2a90992d` (merge of PR #506). Since the previous candidate it adds three changes: the send-side admission wiring ([#496](https://github.com/stevdrey/dokene/issues/496), PR #501, `cfb8ff7c`), the test worker heap (PR #507, `df7446b1`) and the operations summary read model, which adds tick observers to the scheduler (PR #506, `2a90992d`). This change adds one test class and this report. It changes no production code, configuration, migration or dependency, so the product tree under test is the tree of `2a90992d`. Results on earlier candidates are kept under [Evidence history](#evidence-history); they are not results for this tree.

**Run:** 2026-12-01, on a developer workstation. OpenJDK 27.0.1.1 (the build's toolchain), Gradle Wrapper, Docker 29.10.1 with Testcontainers (the PostgreSQL image pinned in `compose.yaml`), Node for the frontend. Everything ran offline: AI provider `fake`, no Meta credentials, no network provider call. All data is synthetic: generated tenants, customers and phone numbers that never leave the test database.

This report proves the scenarios it lists. It does not claim that no other defect exists.

## Verdict

| Area | Result |
| --- | --- |
| Synthetic distributed harness (this issue) | **PASS**: 9 of 9 scenarios, in 3 consecutive runs |
| Real A1–A4 suites | **PASS** |
| Real B1 suites (provider health, adapter) | **PASS** |
| Real B2 admission budget and adapter | **PASS**: every harness generator counts candidates through `FollowUpCandidateBudgetAdapter` over `DefaultAdmissionBudget`, and the B2 suites pass |
| Phase 1–3 backend regression (`./gradlew check`) | **PASS**: see [Phase 1–3 regression](#phase-13-regression) |
| Frontend regression (`npm test`, `npm run build`) | **PASS**, reused: no file under `frontend/` changed between `9689b8c7` and `2a90992d` |

**Overall A5 verdict: PASS.** The real A1–A4, B1 and B2 code ran on `2a90992d`, together in the harness and in their own suites, with the Phase 1–3 regression.

## Synthetic harness

`backend/src/test/java/io/github/stevdrey/dokene/tenant/security/FollowUpDistributedSchedulerSafetyIntegrationTest.java`

Each coordinator in the harness is the real A1–A4 composition (`FollowUpCandidateGenerator`, `FollowUpWorkLedger`, `FollowUpWorkProcessor`, `FollowUpSchedulingCoordinator`) against PostgreSQL with forced RLS and the runtime role. Every generator counts its candidates through the application's real B2 adapter (`FollowUpCandidateBudgetAdapter` over `DefaultAdmissionBudget`), with `dokene.admission.candidates.enabled=true` and a tenant budget of 8 candidates a day. Each has its own worker id and injected clock, and stands for one backend instance. Two coordinators sharing the database stand for two instances.

Fixture ports are used only where the issue allows them:
- work handlers that stall, fail or begin an effect;
- `ClaimPacingFixture`, which grants a bounded number of claims per visit so a test can spread work over several ticks. It is not a B2 stand-in: production has no `FollowUpWorkAdmission` bean, because the shared budget is spent at generation ([ADR 0040](../adr/0040-recurring-follow-up-scheduler.md) decision 9, ADR 0041 amendment). Scenarios that do not need pacing use no claim admission at all, as production does;
- a `HEALTHY` provider health fixture, except where the real B1 adapter (`FollowUpProviderHealthAdapter`) is wired.

The harness never touches other tests' tenants: the tenant page comes from the real V51 finder, filtered to the test's own tenants.

**No provider calls.** The provider ports are Spring spies: `MessagingProvider`, `ProviderReachabilityProbe`, `TemplateProviderGateway`, `AiProvider` and `ProviderHealthRecorder`. After every scenario the harness checks:
- the first four were never called;
- no provider health signal was recorded (the store behind the recorder may serve the B1 adapter's reads);
- no outbound message exists for the test tenants.

The first run of the harness showed that this check does catch calls: it failed on the health store's reads before the check was narrowed to `record`.

| Issue requirement | Scenario (test method) | Result |
| --- | --- | --- |
| Two instances | `twoInstancesWithHandlersInFlightHandleEachCycleExactlyOnce`: two coordinators tick six times each, at once, over two tenants with six due customers each. Handlers renew their lease and take 15 ms, so claims overlap. The real B1 adapter reads a stored `HEALTHY` state, and the pacing fixture grants 3 claims per visit. Each of the 12 cycles was handled exactly once and completed on attempt 1. No tick claimed more than the fixture granted (3 per tenant, 2 tenants per tick), and some tick claimed more than 2. Only the adapter's `HEALTHY` read allows that: `UNKNOWN`, `DEGRADED` or a missing monitor caps every visit at one work claim. The fixture was asked only for the test tenants, always for the configured batch. The shared health row was not written, and no audit event was written by scheduling. | PASS |
| B2 budget across instances | `twoInstancesShareTheRealCandidateBudgetAndARefusedCycleStaysDueWithoutAnAttempt`: tenant A has 11 due customers and a daily budget of 8; tenant B has 2. Two instances with no claim admission (the production composition) tick four times each, at once. Together they record exactly 8 candidates for A and 2 for B, with 8 and 2 candidate admissions stored, so the noisy tenant leaves its neighbour's budget untouched. Every recorded cycle completes on attempt 1, no tick reports a failure, and the 3 refused cycles have no candidate, no work item and no attempt. Each candidate has exactly one work item with its id. After A's admissions age out of the day (simulated by deleting A's admission rows), one tick records exactly those 3 cycles, once, and charges exactly 3 new admissions for A while B stays at 2. A and B end with 11 and 2 completed work items, one per candidate, and each of A's 11 customers appears exactly once. A negative control that let the recovery tick admit without charging the budget failed on the admission count (expected 3, was 0). Both instances share the one budget bean of the JVM, so this proves the totals and the stored rows, not enforcement across processes. | PASS |
| Crash and lease expiry; fencing | `aStalledHolderWhoseLeaseExpiredCannotCommitOverTheInstanceThatTookOver`: instance A's handler stalls (a frozen pod). Instance B, past A's lease, takes the item over and completes it as attempt 2. When A wakes up and reports `Completed`, its outcome is fenced off: A's tick completes nothing, and the item stays as B completed it. | PASS |
| Crash after an effect began (no blind replay) | `aHolderLostAfterBeginningAnEffectSendsItsItemToRecoveryNeverToAnotherInstance`: A calls `beginEffect` and then stalls past its lease. B never runs its handler: its claim exhausts the item as `OUTCOME_UNKNOWN`. A's late `Completed` records nothing. Recovery lists it as an unknown outcome and refuses `REQUEUE`. The customer's newer cycle is recorded but not enqueued until a member's `RESOLVE`, after which it is processed once. | PASS |
| Retry exhaustion | `transientFailuresAcrossInstancesBackOffAndExhaustAtTheAttemptLimit`: transient failures alternate between two instances. Before the backoff ends the other instance claims nothing. The third attempt exhausts the item with `PROCESSING_ERROR`, and nothing claims it an hour later. Recovery lists it as a safe failure; a member's `REQUEUE` makes it claimable and the next tick completes it. The handler ran exactly 3 times before the requeue. | PASS |
| Timezone and DST | `twoInstancesStartEachCycleAtLocalMidnightUnderTheOffsetInForceAcrossFallBack`: tenant in `America/New_York`, 1-day cadence. One purchase is at 12:00 EDT on 2025-11-01 (due on the local 2025-11-02) and one at 11:00 EST on 2025-11-02 (due on the local 2025-11-03). Two instances alternate ticks at 03:59:59Z, 04:00Z, 05:30Z and 06:30Z (the repeated local hour) on 2025-11-02, and at 04:59:59Z and 05:00Z on 2025-11-03. The first cycle is recorded at 04:00Z (local midnight under -04:00). The second is recorded at 05:00Z (local midnight under -05:00), not at 04:00Z as a fixed -04:00 offset would do, and not at a UTC boundary. Each cycle is due and generated on its local date and is recorded and completed exactly once. The spring-forward case stays covered by `FollowUpCandidateGenerationIntegrationTest`. | PASS |
| Tenant scope | `ticksRunOnlyFromTrustedScopeAndSkipATenantSuspendedAfterThePageWasRead`: a tick started inside a tenant scope throws and writes nothing. A tenant suspended after its page was read is visited but gets no candidate, no item, no claim, no claim admission request and no B2 candidate admission. | PASS |
| Tenant isolation and RLS | `scheduledWorkStaysInsideItsTenantUnderForcedRowLevelSecurity`: after a tick over two tenants, tenant B's scope sees none of tenant A's candidates or items, at the service level and on a raw runtime-role connection, even when it asks for tenant A by id. A runtime connection without a tenant context sees none. The runtime role's `DELETE` on work items is refused with SQLSTATE `42501`. | PASS |
| Consent and do-not-contact | `contactPolicyChangesAfterGenerationNeverLeadToAMessageAndStopNewCycles`: consent is revoked for one customer and do-not-contact is set for another after their candidates were recorded. Processing still only records the cycles. The last-moment contact gate (`ContactPolicyService.evaluate`) refuses both customers, and no message exists. On their next cycle, only the customer who can still be contacted gets a candidate. | PASS |
| No provider calls on candidate generation | All scenarios, through the spies above. | PASS |

Stability: on `2a90992d` the class ran 3 times in a row with `--rerun`, each time 9 tests, 0 failures, 0 errors, 0 skipped (22.3 s, 24.6 s and 15.9 s).

Independent review (round 1) found no blocker. Two of its optional findings were fixed before publication:
- the two-instance scenario did not depend on the B1 `HEALTHY` read, because a single-claim fallback also drained the work. It now asserts the per-tick claim bounds above;
- the DST scenario could not tell the zone rules from a fixed -04:00 offset. It now records a cycle that starts after the transition.

### Limits of the harness

- Instances are coordinators in one JVM. Separate operating-system processes sharing one database are covered by the A2 suite `FollowUpWorkLedgerMultiProcessIntegrationTest`, which ran in the regression below. It works at the ledger level, not at the coordinator level.
- A crash is simulated by a holder that stalls past its lease, which is what a takeover sees after a real crash. A `kill -9` of a JVM in the middle of a coordinator tick is not exercised here. The A2 multi-process suite destroys a claiming process.
- Clocks are injected and kept consistent. Clock skew between instances, beyond what lease expiry tests imply, is not exercised. ADR 0037 decision 7 requires clocks to stay close.
- The harness exercises the B2 candidate budget's limit across instances and tenants, with both instances sharing one budget bean in one JVM; a budget that counted in memory would pass it too. `AdmissionBudgetContentionIntegrationTest` adds real PostgreSQL contention between separate connections and transactions, still in one JVM. Separate processes are covered only at the ledger level, by `FollowUpWorkLedgerMultiProcessIntegrationTest`. B2 and the composed scheduler have not been exercised across separate processes; [#466](https://github.com/stevdrey/dokene/issues/466) decides whether the integrated certification needs that.
- The budget's fail-closed answers (`SWITCH_OFF`, `STATE_UNAVAILABLE` on a lock timeout), its lock contention and its savepoint behaviour are proven by the B2 suites below, not re-proven here.
- The send side of the budget is wired since PR #501 (`admitSend` in the send claim, ADR 0041). The harness makes no send, so that path is covered by the Phase 3 send suites in the regression below, not by the harness.
- The harness calls `tick()` directly, which notifies no tick observer (ADR 0042, PR #506). The observers and the operations read model are covered by their own suites in the regression below.
- The record-only Phase 4 handler never calls `beginEffect`. The effect path is exercised only through a fixture handler.
- With the record-only handler, "no message" holds by construction. The consent scenario checks the last-moment contact gate by calling `ContactPolicyService.evaluate`, not through a send. The send-time gate itself is covered by the Phase 3 suites.

## Real A1–A4, B1 and B2 suites

All ran inside the `./gradlew check` below, on the same tree.

| Lane | Suites |
| --- | --- |
| A1 candidates | `FollowUpCandidateGenerationIntegrationTest`, `FollowUpCandidateGeneratorTest`, `JdbcFollowUpCandidateRepositoryOrderTest` |
| A2 ledger | `FollowUpWorkLedgerIntegrationTest`, `FollowUpWorkLedgerMultiProcessIntegrationTest` (separate JVM processes), `FollowUpWorkLedgerTest` |
| A3 retry and recovery | `FollowUpWorkRecoveryIntegrationTest`, `FollowUpWorkProcessorTest`, `FollowUpRetryPolicyTest` |
| A4 scheduler | `FollowUpSchedulerIntegrationTest`, `FollowUpSchedulingCoordinatorTest`, `FollowUpSchedulerPropertiesTest` |
| B1 provider health | `FollowUpProviderHealthIntegrationTest`, `FollowUpProviderHealthAdapterTest`, `DefaultProviderHealthGateTest`, `ProviderHealthPolicyTest`, `ProviderHealthPropertiesTest`, `ProviderHealthTelemetryTest` |
| B2 send side (PR #501) | `SendPolicyGateTest`, `ApprovedSendJourneyIntegrationTest`, `DispatchRecoveryIntegrationTest`, `MessageApiIntegrationTest`, `DatabaseOutageIntegrationTest` |
| Scheduler observers and operations read model (PR #506) | `FollowUpSchedulingCoordinatorTest`, `SchedulerRunRecorderTest`, `OperationsSummaryIntegrationTest`, `OperationsSummaryControllerTest` |
| B2 admission | `FollowUpCandidateBudgetIntegrationTest` (real budget under the generator and a production-composition tick), `AdmissionBudgetIntegrationTest`, `AdmissionBudgetContentionIntegrationTest`, `DefaultAdmissionBudgetTest`, `JdbcAdmissionStoreTest`, `AdmissionPolicyTest`, `AdmissionPropertiesTest`, `AdmissionTelemetryTest`, `OutboundSendSwitchTest` |

Open B1 follow-ups that this report does not cover: [#477](https://github.com/stevdrey/dokene/issues/477) (probe lease token precision) and [#478](https://github.com/stevdrey/dokene/issues/478) (non-200 2xx probe responses).

## Phase 1–3 regression

| Check | Kind | Result |
| --- | --- | --- |
| `cd backend && ./gradlew check` | automated | PASS: 281 suites, 3925 tests, 0 failures, 0 errors, 0 skipped (4 min 54 s) |
| `cd frontend && npm test` | automated, reused | PASS: 51 files, 1151 tests, run on `9689b8c7`. Reused because no file under `frontend/` changed between `9689b8c7` and `2a90992d` |
| `cd frontend && npm run build` | automated, reused | PASS, on `9689b8c7`, reused for the same reason |

The backend suite includes the Phase 1–3 journeys and security suites, for example `ApprovedSendJourneyIntegrationTest`, `DispatchRecoveryIntegrationTest`, `Phase3UnexpectedFailureIntegrationTest`, the tenant RLS suites and the authorization suites. The scheduler stayed disabled by default throughout (`FollowUpSchedulerIntegrationTest.theConfiguredSchedulerIsOffByDefault`).

Not run here (no change to their scope): the live Meta legs, live OpenAI and the browser journeys of the Phase 3 certification. They need credentials or a running stack and are out of this offline A5 scope; [#466](https://github.com/stevdrey/dokene/issues/466) decides what the integrated certification re-runs.

## Evidence history

Earlier results, kept as they were recorded. They describe earlier trees, not `2a90992d`.

| Product base | Candidate | Evidence | Verdict |
| --- | --- | --- | --- |
| `fd118c89` (A4 merged, no B2) | `990cccd6` | Harness 8/8 in 3 runs; `./gradlew check` 265 suites, 3698 tests, 0 failures; frontend 51 files, 1151 tests; independent rounds 1 and 2 | BLOCKED on B2 only |
| `9689b8c7` (B2 candidate adapter, PR #500) | `5afb3aca` (tree `ba903ad8`) | Harness 9/9 in 3 runs; `./gradlew check` 275 suites, 3834 tests, 0 failures; frontend 51 files, 1151 tests; independent round 3: harness with the A1–A4, B1 and B2 suites, 28 suites and 408 tests, 0 failures | PASS |

## Residual risks

- **The scheduler stays disabled** until the integrated certification ([#466](https://github.com/stevdrey/dokene/issues/466)) passes and an operator approves it (ADR 0040, Enabling). Generation also records nothing until `dokene.admission.candidates.enabled` is turned on.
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
