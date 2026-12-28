# Phase 4 certification matrix (issue 466)

**Status: run once on 2026-12-24, provisional. Verdict `BLOCKED`.** This file is the list of checks for the joint exit gate of Phase 4 (epic [#457](https://github.com/stevdrey/dokene/issues/457), issue [#466](https://github.com/stevdrey/dokene/issues/466), lane C1). One maintainer drove the run on `main` at `51ce3492`. No required row failed. Five required rehearsal rows are `BLOCKED` because they ask for two people, and no `PASS` is final until the second maintainer has read its evidence (rule 7). Open decisions 2 and 4 were not settled before the run; the `Req` column was used as proposed. See [the verdict](#verdict-filled-in-by-the-run) and [the run record](#run-record).

It was prepared against `main` at `1eadf9b` and brought up to date with `main` at `b12dab8` on 2026-12-15. Every test class and method it names was checked to exist at `b12dab8`. The stack section was rewritten on 2026-12-22 for the certification stack of issue #564, and every script, file and setting it names was checked to exist on `main` at `3396d72c`.

It follows the shape of the [Phase 3 release certification](phase-3-release-certification.md). Like that record, a finished run proves the scenarios it lists. It does not claim that no other defect exists.

## Rules of the run

1. **One SHA.** Every row is recorded against the same commit of `main`. If a fix lands during the run, the candidate moves, and each row is either run again or marked `Reused` with the reason its code did not change.
2. **Results.** Each row ends as one of:
   - `PASS`: the check ran and every part of it held.
   - `FAIL`: the check ran and some part did not hold. It gets an issue.
   - `BLOCKED`: the check could not be driven, and nothing failed. The row says why and what covers it instead, if anything.
3. **Required rows.** A row marked required that ends `FAIL` or `BLOCKED` blocks the Phase 4 exit. A row that is not required is recorded the same way and becomes a residual risk if it does not pass.
4. **No automatic sending.** Nothing in the run may send a message without an approved message and a member's request. Area 4 proves it, and every other area watches for it.
5. **No production data and no live sends.** Tenants, customers and messages are synthetic. Meta and OpenAI are replaced by offline doubles. A live provider leg is out of scope unless both maintainers agree to one and record who authorized it.
6. **Sanitized evidence.** Evidence holds ids, counts, states and times. It never holds a token, a secret, a phone number or a customer name.
7. **Two people.** One maintainer runs a row and the other reads the evidence before the row is called `PASS`.

## Candidate (filled in by the run)

| Item | Value |
| --- | --- |
| Candidate | `main` at `51ce349249c75b99a776d853ca57988193fc5e74` |
| Date of the run | 2026-12-24 |
| Run by, and read by | run by `cuerv0x` with an AI coding agent driving the stack; not read yet |
| Stack | see [the stack](#the-stack) |
| Database | fresh, migrated from empty by the candidate |
| Providers | Meta double, OpenAI double |
| Backend suite | by hand on the candidate, JDK 27: `BUILD SUCCESSFUL`, 292 suites, 4105 tests, 0 failures, 0 errors, 0 skipped. The named classes are counted in [00](phase-4-evidence/00-named-test-classes.txt) |
| Frontend suite | by hand on the candidate: 55 test files, 1221 tests passed; build clean |
| Script tests | [run 51331333760](https://github.com/stevdrey/dokene/actions/runs/51331333760), eleven jobs green |
| Other checks | [CodeQL](https://github.com/stevdrey/dokene/actions/runs/51331333664), [Security Scans](https://github.com/stevdrey/dokene/actions/runs/51331333751), [Workflow pins](https://github.com/stevdrey/dokene/actions/runs/51331333649), all on the candidate. The `Certification stack` workflow did not run on the candidate (it runs on pull requests and by hand); its last run is [51092601227](https://github.com/stevdrey/dokene/actions/runs/51092601227) on `bc9e0f1e`, the head of PR #574, and the `certification-stack` job of `Script tests` is green on the candidate. `smoke` passed 14 of 14 on the run's own stack |

Two facts about CI matter here:

- `Backend CI` runs `./gradlew test`, not `./gradlew check`, and only when a change touches `backend/`, `compose.yaml` or its own files. A pull request that changes only documents gets no backend run and no frontend run.
- So the certification needs its own run of `./gradlew check` and of the frontend suite on the candidate. A run by hand counts when its output summary is kept as evidence.

## Entry conditions

The run starts when every line here is true. State as of `b12dab8`:

| Lane | Issue | What | On `main` | Record |
| --- | --- | --- | --- | --- |
| A1 | #460 | Recurring follow up candidates | yes, PR #473 | covered by the A5 record |
| A2 | #458 | Work claiming across instances | yes, PR #474 | covered by the A5 record |
| A3 | #461 | Bounded retries and recovery | yes, PR #475 | covered by the A5 record |
| A4 | #463 | Scheduler and processing coordinator | yes, PR #479 | covered by the A5 record |
| A5 | #465 | Distributed scheduler safety | yes, PR #494 | [issue 465](issue-465-distributed-scheduler-safety-verification.md) |
| B1 | #469 | Provider availability monitoring | yes, PR #476, #480, #482, #510, #511 | none of its own |
| B2 | #459 | Rate limits and abuse controls | yes, PR #495, #500, #501, #554 | none of its own |
| B3 | #462 | Operational read model and meters | yes, PR #506, #508, #548, #560 | none of its own |
| B4 | #464 | Operational dashboard | yes, PR #523 | none of its own |
| B5 | #467 | Backup and restore | yes, PR #514, #539 | [issue 467](issue-467-backup-restore-rehearsal.md) |
| B6 | #468 | Incident runbooks | yes, PR #542, #552 | [issue 468](issue-468-incident-tabletop.md) |

Still to do before the run:

- Issues #469, #462 and #467 are still open although all their work is merged. Close them, or say what is left.
- The stack below exists and starts from the candidate.

## The stack

The issue asks for a real stack with two tenants and two backend instances, and offline provider doubles. That stack is on `main` since PR #565 (issue #564, spec 0029): `./scripts/certification-stack.sh`, described in [`infra/docker/certification/README.md`](../../infra/docker/certification/README.md). The two maintainers settled on 2026-12-15 that the certification keeps two real backend processes, see [open decisions](#open-decisions).

| Piece | How the stack gives it |
| --- | --- |
| Two backends on one database | `up` starts instance A on `http://localhost:8080` and instance B on `http://localhost:8082`, from the same image, in a compose project of its own |
| Two tenants | `up` seeds tenant A and tenant B with no shared member, each with a verified integration and a sendable template mapping. The ids are in `.certification/dokene-cert/ids` |
| Both offline doubles | one image serves the Meta double and the OpenAI double. Each request line in their logs ends with `instance=a` or `instance=b`, read with `logs doubles` |
| Scheduler and send switches | `CERT_SCHEDULER`, `CERT_SCHEDULER_INTERVAL`, `CERT_OUTBOUND` and `CERT_SEND_RATE`, applied to both instances by `switches`. All are off or at their default after a plain `up` |
| Stopping one instance | `stop a\|b` for a normal shutdown, `kill a\|b` to end it at once, `start a\|b` to bring the same container back |
| Proof that the stack itself works | `smoke`, and the `Certification stack` workflow in CI |

What the run has to know about this stack:

- **Sessions are per instance.** A session lives in the memory of one backend, so a login on instance A gets `401` on instance B. Each row logs in on the instance it calls, with a cookie jar of its own. Login on both needed no shared session store.
- **The browser reaches instance A only.** Both instances are `localhost`, and a browser does not keep cookies apart by port. A row that asks for a screen uses instance A. The same read through instance B is taken with `curl` as JSON.
- **Two processes, not two hosts.** Both backends share one loopback and one `oidc-bridge` container. Evidence that needs two network identities cannot come from here, and that limit is listed under [residual risks](#residual-risks-known-before-the-run).
- **Switches restart both backends.** `switches` recreates both instances and ends their sessions. A row that changes a switch logs in again.
- **The development stack must be down.** Both stacks use the same host ports.
- **No setting for lease or claim timeouts yet.** A row that waits on a lease, such as P4-REC-09, waits out the default. If that is too long for the run, a `CERT_` setting for it is a small change to the stack, made before the run and not during it.

**Rows that waited on the integrated run.** The run of 2026-12-24 drove all three on this stack, see their result cells. The text that follows is how they were prepared.

**Before the run.** P4-RATE-10, P4-REC-09 and P4-SEND-08 stay required. They are marked `BLOCKED` in the result column until the run drives them on this stack, on the candidate. Their evidence comes from both backends. The tests that run in one JVM are useful, but they do not replace it. The same holds for the harness limits of the A5 record: the rate limits of B2 and the composed scheduler have not been exercised across separate processes until these rows pass.

### Fixture set

| Name | What | Notes |
| --- | --- | --- |
| `TA` | Tenant A, `Cert Café Norte` | seeded with an owner, an operator and a viewer; WhatsApp integration set up against the Meta double. No admin is seeded, so a row that needs the admin role invites one at the run and says so in its evidence |
| `TB` | Tenant B, `Cert Café Sur` | seeded with an owner and an operator; no member of `TA` is a member of `TB` |
| `I1`, `I2` | Backend instances | instance A and instance B of the stack: same candidate image, same database, scheduler on in both through `CERT_SCHEDULER=true` |
| `OUT` | An identity with no membership | for the refusal rows. The stack does not seed one, so the run creates it in Keycloak |

## The matrix

Evidence kinds:

- **Automated**: a named test in the backend or frontend suite. It passes when the suite run recorded under [candidate](#candidate-filled-in-by-the-run) passed and the named test was in it.
- **CI job**: a named job that ran green on the candidate.
- **Real stack**: a step driven by hand or by script against [the stack](#the-stack). Its evidence goes under `docs/verification/phase-4-evidence/`.
- **Rehearsal**: two people walking a runbook on the stack.

Backend test paths are under `backend/src/test/java/io/github/stevdrey/dokene/`. A row with two evidence kinds needs both to pass.

### 1. Dashboards

| ID | Check | Req | Kind | Evidence | Result |
| --- | --- | --- | --- | --- | --- |
| P4-DASH-01 | A member reads their own tenant's backlog, last run and provider health | yes | Automated | `tenant/security/OperationsSummaryIntegrationTest.aMemberSeesTheirOwnBacklogTheLastRunAndTheProviderHealth` | `PASS`: in the candidate's `./gradlew check` |
| P4-DASH-02 | Rows of another tenant never change the summary | yes | Automated | `OperationsSummaryIntegrationTest.anotherTenantsRowsNeverChangeTheSummary` | `PASS`: in the candidate's `./gradlew check` |
| P4-DASH-03 | A caller who is not a member is refused before any query | yes | Automated | `OperationsSummaryIntegrationTest.aCallerWhoIsNotAMemberOfTheSelectedTenantIsRefusedBeforeAnyQuery` | `PASS`: in the candidate's `./gradlew check` |
| P4-DASH-04 | No identifier leaves the response, the run row or the logs | yes | Automated | `OperationsSummaryIntegrationTest.noIdentifierLeavesTheResponseTheRunRowOrTheLogs` | `PASS`: in the candidate's `./gradlew check` |
| P4-DASH-05 | The summary has its own call limit and answers `429` with `Retry-After` | yes | Automated | `operations/api/OperationsSummaryControllerTest.aCallOverTheBudgetGetsRetryAfterInWholeSecondsRoundedUp` | `PASS`: in the candidate's `./gradlew check` |
| P4-DASH-06 | Every meter carries only its listed tags | no | Automated | `operations/application/OperationsPlatformMetersIntegrationTest.everyMeterOfTheFeatureCarriesOnlyItsListedTagKeysAndValues` | `PASS`: in the candidate's `./gradlew check` |
| P4-DASH-07 | Nothing depends on the operations module, and it reads only through its ports | no | Automated | `architecture/ModuleDependencyArchitectureTest.operationsOnlyReadsThroughItsPortsAndNothingDependsOnIt` | `PASS`: in the candidate's `./gradlew check` |
| P4-DASH-08 | The "Operación" tab shows no identifier outside the contract, and handles `429` and a tenant switch | yes | Automated | `frontend/src/features/operations/__tests__/OperationsDashboard.test.tsx`, `frontend/src/App.operations.test.tsx` | `PASS`: in the candidate's `npm test` (55 files, 1221 tests) |
| P4-DASH-09 | On the stack, each role of `TA` opens the tab and sees `TA` only. After the scheduler runs on `I1` and `I2`, the last run is fresh. Then it goes `STALE` and recovers, by the steps in [the stale scheduler check](#the-stale-scheduler-check) | yes | Real stack | screenshots and the summary JSON for `TA` and `TB`, read through each instance (the tab on `I1`, JSON with `curl` on `I2`), and the summary JSON at each step of the stale check | `PASS`: owner, admin (invited at the run), operator and viewer of `TA` opened the tab and read `TA` only; `lastRun` went `OK`, `STALE` ("Sin actividad reciente"), `OK`. [09](phase-4-evidence/09-dash09.txt), [screens](phase-4-evidence/screens/) |
| P4-DASH-10 | On the stack, `OUT` and a member of `TB` cannot read the summary of `TA` | yes | Real stack | status codes and bodies | `PASS`: `403` for `OUT`, the owner and the operator of `TB`, through `I1` and `I2`. [01](phase-4-evidence/01-baseline-dash10.txt) |

#### The stale scheduler check

`STALE` needs an instance that answers, with its scheduler on, while the last recorded run is old. Stopping both instances leaves nothing to answer, and an instance with its scheduler switched off answers `DISABLED` instead (`LastRunState.decide`). So P4-DASH-09 uses the wait before the first tick: a started instance runs its first tick only after one full `DOKENE_FOLLOW_UP_SCHEDULER_INTERVAL`.

1. Run `I1` and `I2` with the scheduler on and `DOKENE_FOLLOW_UP_SCHEDULER_INTERVAL=3m`. On the stack that is `CERT_SCHEDULER=true CERT_SCHEDULER_INTERVAL=3m ./scripts/certification-stack.sh switches`. The default of 1 minute works too, but leaves only a minute for step 4. Startup refuses an interval plus twice the maximum tick duration that is not below `DOKENE_OPERATIONS_LAST_RUN_STALE_AFTER`; 3 minutes fits the defaults of 30 seconds and 5 minutes.
2. After a tick, read the summary: `lastRun.state` is `OK`.
3. Stop both instances (`stop a`, `stop b`) and wait longer than `DOKENE_OPERATIONS_LAST_RUN_STALE_AFTER` (5 minutes by default).
4. Start `I1` with the same settings (`start a`), log in again, and read the summary before its first tick: `lastRun.state` is `STALE`, and the tab shows "Sin actividad reciente".
5. Read it again after the first tick: `lastRun.state` is `OK`. Start `I2` again.

### 2. Rate limits and abuse controls

| ID | Check | Req | Kind | Evidence | Result |
| --- | --- | --- | --- | --- | --- |
| P4-RATE-01 | A tenant far past its send limit leaves the other tenant's room untouched | yes | Automated | `admission/AdmissionBudgetIntegrationTest.aTenantAskingFarPastItsLimitLeavesTheOtherTenantsRoomUntouched` | `PASS`: in the candidate's `./gradlew check` |
| P4-RATE-02 | The global limit counts every tenant's admitted sends | yes | Automated | `AdmissionBudgetIntegrationTest.theGlobalLimitCountsEveryTenantsAdmittedSends` | `PASS`: in the candidate's `./gradlew check` |
| P4-RATE-03 | A send refused by a kill switch spends no budget and writes nothing | yes | Automated | `AdmissionBudgetIntegrationTest.theWiredBudgetDeniesASendWhileOutboundSendingIsSwitchedOffAndWritesNothing` | `PASS`: in the candidate's `./gradlew check` |
| P4-RATE-04 | Racing instances never record more candidates than the tenant's budget, and a noisy tenant spends only its own | yes | Automated | `tenant/security/FollowUpCandidateBudgetIntegrationTest.racingInstancesTogetherNeverRecordMoreThanTheTenantsBudget`, `.aNoisyTenantSpendsOnlyItsOwnBudget`, and `admission/AdmissionBudgetContentionIntegrationTest` | `PASS`: in the candidate's `./gradlew check` |
| P4-RATE-05 | A thousand refused requests leave ten audit rows and one summary row | yes | Automated | `tenant/security/DenialAuditFloodSystemTest.oneThousandDeniedRequestsLeaveTenRowsAndOneSummaryOf990` | `PASS`: in the candidate's `./gradlew check` |
| P4-RATE-06 | The workspace cap holds per identity and under concurrent requests | yes | Automated | `tenant/security/ProvisioningQuotaIntegrationTest.theCapIsPerIdentity`, `ProvisioningQuotaConcurrencyIntegrationTest.concurrentRequestsWithDistinctKeysNeverExceedTheCap` | `PASS`: in the candidate's `./gradlew check` |
| P4-RATE-07 | A tenant over its AI token budget makes no provider call, keeps the rule based workflow, and the budget is per tenant | yes | Automated | `tenant/security/AiTokenBudgetIntegrationTest.aTenantOverBudgetMakesNoProviderCallAndKeepsTheDeterministicWorkflow`, `.theBudgetIsIsolatedPerTenant` | `PASS`: in the candidate's `./gradlew check` |
| P4-RATE-08 | Webhook intake never holds more work than its bound, and an oversized body is refused unread | yes | Automated | `integration/whatsapp/webhook/verify/WebhookAdmissionTest.racingThreadsNeverHoldMoreThanTheBound`, `BoundedWebhookBodyReaderTest` | `PASS`: in the candidate's `./gradlew check` |
| P4-RATE-09 | The edge limits login attempts | no | CI job | `scripts/tests/nginx-login-rate-limit-smoke.sh`, job `nginx-headers` of `Frontend CI` | `PASS`, `Reused`: job `nginx-headers` of [run 51010120142](https://github.com/stevdrey/dokene/actions/runs/51010120142) on `main` at `3396d72c`; no file under `frontend/`, `infra/docker/frontend/` or the script differs on the candidate, so `Frontend CI` did not run on it |
| P4-RATE-10 | On the stack, `TA` is driven past its send limit through `I1` and `I2` together. The limit holds across both instances, and `TB` can still send to the double | yes | Real stack | counts of admitted and refused sends per instance and tenant, and what the Meta double received from each instance (`instance=a`, `instance=b`). Driven with `CERT_OUTBOUND=true` and a low `CERT_SEND_RATE` | `PASS`: with 4 sends per minute, 8 sends of `TA` alternating `I1` and `I2` gave 4 admitted (2 per instance) and 4 `429 RATE_LIMITED` (2 per instance); `TB` then sent through both. [04](phase-4-evidence/04-rate10.txt) |
| P4-RATE-11 | On the stack, a throttling answer from the Meta double pauses `TA` only, and health reads `DEGRADED` | no | Real stack | summary JSON for both tenants, and the refusal bodies | `PASS`: after a `429` from the double `TA` was paused 60 seconds and refused with `429`, `TB` sent; health read `DEGRADED` for both tenants, since it is one platform value. [06](phase-4-evidence/06-inc03-inc04-rate11.txt) |
| P4-RATE-12 | Meta's pair rate limit (code 131056) fails only that message: no tenant pause, and health stays `HEALTHY` | yes | Automated | `tenant/security/ApprovedSendJourneyIntegrationTest.aPairRateLimitFailsThatMessageButStartsNoPauseAndKeepsTheProviderHealthy` | `PASS`: in the candidate's `./gradlew check` |

### 3. Recovery

| ID | Check | Req | Kind | Evidence | Result |
| --- | --- | --- | --- | --- | --- |
| P4-REC-01 | Two instances claiming at once never claim the same item | yes | Automated | `tenant/security/FollowUpWorkLedgerIntegrationTest.twoInstancesClaimingAtOnceNeverClaimTheSameItem`, `FollowUpWorkLedgerMultiProcessIntegrationTest.twoBackendProcessesClaimingAtOnceNeverClaimTheSameItem` | `PASS`: in the candidate's `./gradlew check` |
| P4-REC-02 | A crashed holder's item is claimed again after its lease, and the stale owner cannot commit | yes | Automated | `FollowUpWorkLedgerIntegrationTest.aCrashedInstancesItemIsClaimedAgainAfterItsLeaseAndTheStaleOwnerCannotCommit`, `FollowUpWorkLedgerMultiProcessIntegrationTest.aCrashedProcessesClaimIsTakenOverByAnotherProcessAndItsOwnerIsStale` | `PASS`: in the candidate's `./gradlew check` |
| P4-REC-03 | A crash on the last attempt needs recovery by a person | yes | Automated | `tenant/security/FollowUpWorkRecoveryIntegrationTest.aCrashedClaimIsTakenOverAndACrashOnTheLastAttemptNeedsRecovery` | `PASS`: in the candidate's `./gradlew check` |
| P4-REC-04 | An unknown outcome holds the customer until resolved and is never requeued | yes | Automated | `FollowUpWorkRecoveryIntegrationTest.anUnknownOutcomeHoldsTheCustomerUntilResolvedAndIsNeverRequeued`, `followup/api/FollowUpWorkRecoveryControllerTest.refusesToRequeueAnUnknownOutcome` | `PASS`: in the candidate's `./gradlew check` |
| P4-REC-05 | Recovery is per tenant and needs the follow up permissions | yes | Automated | `FollowUpWorkRecoveryIntegrationTest.recoveryIsTenantIsolatedAndNeedsTheFollowUpPermissions` | `PASS`: in the candidate's `./gradlew check` |
| P4-REC-06 | A crash after a send was handed to the provider becomes an unknown outcome, with no second provider call | yes | Automated | `tenant/security/DispatchRecoveryIntegrationTest.aCrashAfterSubmissionBecomesAnUnknownOutcomeWithoutAnotherProviderCall` | `PASS`: in the candidate's `./gradlew check` |
| P4-REC-07 | Only one instance runs dispatch recovery at a time | yes | Automated | `DispatchRecoveryIntegrationTest.onlyOneInstanceRunsRecoveryAtATime` | `PASS`: in the candidate's `./gradlew check` |
| P4-REC-08 | Retries back off and stop at the attempt limit | yes | Automated | `followup/application/FollowUpRetryPolicyTest`, `FollowUpWorkProcessorTest`, and the retry scenario of `FollowUpDistributedSchedulerSafetyIntegrationTest` | `PASS`: in the candidate's `./gradlew check` |
| P4-REC-09 | On the stack, `I1` is killed while it holds claims. `I2` takes them over after the lease, nothing is processed twice, and the summary shows the expired claims and then clears | yes | Real stack | ledger counts before and after, the log lines of both instances with their worker ids (`cert-a`, `cert-b`). `I1` is ended with `kill a` | `PASS`: `I1` ended with `kill a` while `cert-a` held a claim; the summary showed `expiredClaims=1` when the lease ended and `cert-b` took it over 7 seconds later and completed it once (attempt 2). [05](phase-4-evidence/05-rec09.txt). See [how the claims were held](#how-the-claims-were-held) and the [earlier runs](phase-4-evidence/05-rec09-earlier-runs.txt) |
| P4-REC-10 | On the stack, an exhausted item of `TA` is recovered through the API by a member of `TA`, and a member of `TB` cannot see or touch it | yes | Real stack | request and response pairs, with ids only | `PASS`: an item of `TA` exhausted with `LEASE_EXPIRED` after three ended holders; `TB` got `404` and `403`, the viewer of `TA` `403`, requeue `409 OUTCOME_UNKNOWN`, and the operator of `TA` resolved it through `I2`. [08](phase-4-evidence/08-rec10.txt) |
| P4-REC-11 | An uncertain send holds new sends to that customer for one contact interval, also after it is resolved as failed, and only for that customer of that tenant | yes | Automated | `tenant/security/UncertainSendContactHoldIntegrationTest.aSendToACustomerWithAnUncertainAttemptResolvedAsFailedWaitsOutTheInterval`, `.theHoldIsScopedToOneCustomerOfOneTenant` | `PASS`: in the candidate's `./gradlew check` |

### 4. No automatic sending

| ID | Check | Req | Kind | Evidence | Result |
| --- | --- | --- | --- | --- | --- |
| P4-SEND-01 | The scheduler is off by default | yes | Automated | `tenant/security/FollowUpSchedulerIntegrationTest.theConfiguredSchedulerIsOffByDefault`, and `DOKENE_FOLLOW_UP_SCHEDULER_ENABLED:false` in `application.yml` | `PASS`: in the candidate's `./gradlew check` |
| P4-SEND-02 | Two instances ticking at once record and complete each cycle once, without sending | yes | Automated | `FollowUpSchedulerIntegrationTest.twoInstancesTickingAtOnceRecordAndCompleteEachCycleOnceWithoutSending` | `PASS`: in the candidate's `./gradlew check` |
| P4-SEND-03 | Across the whole scheduler flow, the messaging provider, the probe, the template gateway and the AI provider are never called, and no outbound message exists | yes | Automated | `tenant/security/FollowUpDistributedSchedulerSafetyIntegrationTest`, every scenario, with `contactPolicyChangesAfterGenerationNeverLeadToAMessageAndStopNewCycles` | `PASS`: in the candidate's `./gradlew check` |
| P4-SEND-04 | The processing switch records candidates and never enqueues them, and nothing is recorded while candidate admission is off | yes | Automated | `FollowUpSchedulerIntegrationTest.theProcessingKillSwitchRecordsCandidatesButNeverEnqueuesThem`, `FollowUpCandidateGenerationIntegrationTest.theProductionGeneratorRecordsNothingWhileCandidateAdmissionIsOff` | `PASS`: in the candidate's `./gradlew check` |
| P4-SEND-05 | The follow up module cannot import messaging, and provider health never reaches the send port | yes | Automated | `architecture/ModuleDependencyArchitectureTest.anIntentionalFollowUpToMessagingImportFailsTheRule`, `.providerHealthNeverReachesTheSendPortOrPostsToTheProvider` | `PASS`: in the candidate's `./gradlew check` |
| P4-SEND-06 | A message is sent once, only after explicit approval and a member's request, and a refusal after approval reaches Meta zero times | yes | Automated | `tenant/security/ApprovedSendJourneyIntegrationTest.anAiDraftIsSentOnceOnlyAfterExplicitApprovalAndTrackedToDelivery`, `.refusalsAfterApprovalReachMetaZeroTimes` | `PASS`: in the candidate's `./gradlew check` |
| P4-SEND-07 | An unknown outcome is kept and never sent again, by the system or by a person | yes | Automated | `tenant/security/OutboundDispatchIntegrationTest.anUnknownOutcomeIsKeptAndNeverResentAutomaticallyOrManually` | `PASS`: in the candidate's `./gradlew check` |
| P4-SEND-08 | On the stack, both schedulers run for at least ten ticks over due customers of `TA` and `TB`, with approved messages waiting. The Meta double receives zero send calls, and no message leaves `APPROVED` | yes | Real stack | the tick log lines of both instances, at least ten each (`cert-a`, `cert-b`), the double's request log counted by path and by instance, and the message list of both tenants before and after | `PASS`: 10 working ticks of `cert-a` and 10 of `cert-b`, 39 work items completed once each, 0 send calls at the double, all 5 approved messages still `APPROVED`. Only ticks that did work are logged, so due customers were fed until each instance had ten. [03](phase-4-evidence/03-send08-send09.txt) |
| P4-SEND-09 | On the stack, turning sending back on with a kill switch sends nothing by itself | yes | Real stack | the double's request log across the flip | `PASS`: 0 send calls across the flip from off to on, with approved messages waiting, and again across the flips of P4-INC-02 and P4-REST-05. [02](phase-4-evidence/02-approved-outbound-off.txt), [03](phase-4-evidence/03-send08-send09.txt), [07](phase-4-evidence/07-inc02-kill-switch.txt) |

### 5. Phase 1 to 3 regression

| ID | Check | Req | Kind | Evidence | Result |
| --- | --- | --- | --- | --- | --- |
| P4-REG-01 | The whole backend suite passes on the candidate | yes | Automated | `./gradlew check`, with suite and test counts. The A5 record counted 281 suites and 3925 tests, so a lower count needs a reason | `PASS`: `./gradlew check` by hand on the candidate with JDK 27, 292 suites, 4105 tests, 0 failures, 0 skipped |
| P4-REG-02 | The whole frontend suite passes and the build is clean | yes | Automated | `npm test` and `npm run build` in `frontend/` | `PASS`: `npm test` 55 files and 1221 tests, `npm run build` clean, by hand on the candidate |
| P4-REG-03 | The approved send journeys still hold | yes | Automated | `ApprovedSendJourneyIntegrationTest`, `EnglishTemplateSendJourneyIntegrationTest`, `Phase3UnexpectedFailureIntegrationTest` | `PASS`: in the candidate's `./gradlew check` |
| P4-REG-04 | The operator's follow up journey still holds | yes | Automated | `FollowUpOperatorJourneySystemTest`, and CI job `operator-journey-helpers` | `PASS`: in the candidate's `./gradlew check`; job `operator-journey-helpers` green in [run 51331333760](https://github.com/stevdrey/dokene/actions/runs/51331333760) |
| P4-REG-05 | Every script test job is green | yes | CI job | the ten jobs of `Script tests` | `PASS`: [run 51331333760](https://github.com/stevdrey/dokene/actions/runs/51331333760) on the candidate. It has eleven jobs, not ten; all green |
| P4-REG-06 | Static checks are green | yes | CI job | CodeQL (both languages), Gitleaks, Trivy, Workflow pins, image pins | `PASS` on the candidate: [CodeQL 51331333664](https://github.com/stevdrey/dokene/actions/runs/51331333664) (both languages), [Security Scans 51331333751](https://github.com/stevdrey/dokene/actions/runs/51331333751) (Gitleaks, Trivy), [Workflow pins 51331333649](https://github.com/stevdrey/dokene/actions/runs/51331333649) (with `image-pins`) |
| P4-REG-07 | On the stack, with the scheduler on in both instances, one operator of `TA` walks the Phase 1 to 3 path in the browser: follow up queue, AI draft, submit, approve, send to the double, delivery report, history | yes | Real stack | screenshots, and the state of the message at each step | `PASS`: the operator of `TA` walked queue, AI draft, submit, approve and send in the browser on `I1`; signed synthetic reports then showed "Entregado" and "Leído" with the history. The double's draft answer had to be replaced, see finding F1. [10](phase-4-evidence/10-reg07.txt), [screens](phase-4-evidence/screens/) |
| P4-REG-08 | On the stack, the Phase 3 role and tenant checks still refuse what they refused | no | Real stack | a sample of the kill switch and permission rows of `docs/verification/phase-3-security-cases.md`, chosen at the run and listed | `PASS` for the sample: operator may not flip the tenant switch (`403`) or resolve a message (`403`); viewer may not recover work (`403`); sends are refused with `OUTBOUND_DISABLED_GLOBALLY` and `OUTBOUND_DISABLED_FOR_TENANT`; another tenant's member gets `403` or `404`. [06](phase-4-evidence/06-inc03-inc04-rate11.txt), [07](phase-4-evidence/07-inc02-kill-switch.txt), [08](phase-4-evidence/08-rec10.txt) |

### 6. Restore

| ID | Check | Req | Kind | Evidence | Result |
| --- | --- | --- | --- | --- | --- |
| P4-REST-01 | The offline test of the backup script passes | yes | CI job | `scripts/tests/backup-restore-test.sh`, job `backup-restore-rehearsal` | `PASS`: job `backup-restore-rehearsal` of [run 51331333760](https://github.com/stevdrey/dokene/actions/runs/51331333760) |
| P4-REST-02 | The rehearsal passes on the candidate: backup, restore into an isolated stack, validation, the corrupt backup cases | yes | CI job | `./scripts/backup-restore.sh rehearse`, same job, with the run link | `PASS`: same job, [job 158579034756](https://github.com/stevdrey/dokene/actions/runs/51331333760/job/158579034756), on the candidate |
| P4-REST-03 | The rehearsal passes with the large data set | no | Real stack | `./scripts/backup-restore.sh rehearse --customers 300000`, timing recorded against the 4 hour target | `BLOCKED`: on the run machine (macOS, Docker Desktop) `rehearse --customers 300000` stopped twice at the migrate job of its source project, because Docker could not mount a secret file the script had just written. Nothing was timed. Covered only by P4-REST-02 |
| P4-REST-04 | On the stack, a restore is done with work in flight in `TA` and `TB`. The restored stack comes up with the scheduler and sending off, the reconcile report lists the open items, and nothing is sent | yes | Real stack | the reconcile report (ids only), the double's request log | `PASS`: backup with work in flight (`TA`: R1 1, R3 1, R4 2; `TB`: R3 1, R4 1), isolated restore with all nine steps passed, scheduler, sending and recovery off, the reconcile report matched, and neither double got a request. [11](phase-4-evidence/11-rest04-backup.txt), [12](phase-4-evidence/12-rest04-restore-reconcile.txt) |
| P4-REST-05 | Each reconcile item of P4-REST-04 is settled by the R1 to R4 table of `docs/runbooks/backup-and-restore.md` before anything is switched on | yes | Rehearsal | the settled list, and the order of the switches | `BLOCKED`: not walked by two people. The technical steps held when driven by one: every item settled by the R1 to R4 table with all switches off, then the scheduler on, one tick, sending on last. The restored project publishes no port, so the items were settled on the source stack. [13](phase-4-evidence/13-rest05-settle.txt) |

### 7. Incident rehearsal

The runbooks are in `docs/runbooks/`, on `main` since PR #542.

| ID | Check | Req | Kind | Evidence | Result |
| --- | --- | --- | --- | --- | --- |
| P4-INC-01 | The tabletop record covers all seven runbooks and names the candidate, or says why an older commit still stands | yes | Automated | `docs/verification/issue-468-incident-tabletop.md` and its named tests | `PASS`: the record covers all seven runbooks. It names `57cd66e`, `245fa9d` and `b12dab8`, not the candidate; the only later change to a runbook or to backend code it relies on is PR #563, which updated the record itself (gap G5), and its 12 test classes passed in the candidate's suite |
| P4-INC-02 | Kill switch: decider and executor turn sending off for `TA`, then for everyone, then back on in the runbook's order. Nothing is sent by the flip | yes | Rehearsal | the runbook's evidence table, filled in | `BLOCKED`: not walked by decider and executor. The technical steps held when driven by one: `TA` off, everyone off, back on with the global switch first; nothing was sent by a flip. [07](phase-4-evidence/07-inc02-kill-switch.txt) |
| P4-INC-03 | Uncertain sends: the Meta double is made to time out for one send of `TA`. The pair finds it, checks it, resolves it as failed, and records when the contact hold ends. A new approved message to that customer is then refused with `409 CONTACT_FREQUENCY_EXCEEDED`, and the double receives nothing | yes | Rehearsal | the runbook's evidence table, filled in | `BLOCKED`: not walked by two people. The technical steps held: the timed out send was found, resolved as failed by the owner (the operator got `403`), the hold ends 24 hours after the attempt, and a new approved message got `409 CONTACT_FREQUENCY_EXCEEDED` on both instances with nothing at the double. [06](phase-4-evidence/06-inc03-inc04-rate11.txt) |
| P4-INC-04 | Provider outage: the Meta double answers with errors until health reads `UNAVAILABLE`, then recovers. One approved send carries the probe | yes | Rehearsal | summary JSON at each step, the refusal bodies | `BLOCKED`: not walked by two people. The technical steps held: `UNAVAILABLE` after three outage signals, `503 PROVIDER_UNAVAILABLE` for both tenants, one approved send carried the probe, then `HEALTHY`. [06](phase-4-evidence/06-inc03-inc04-rate11.txt) |
| P4-INC-05 | Stale claims and backlog growth: uses the state left by P4-REC-09 | no | Rehearsal | the runbooks' evidence tables | `BLOCKED`: not walked by two people. The state exists in [05](phase-4-evidence/05-rec09.txt) and [08](phase-4-evidence/08-rec10.txt) |
| P4-INC-06 | Abuse: uses the state left by P4-RATE-10 to tell abuse from a small limit | no | Rehearsal | the runbook's evidence table | `BLOCKED`: not walked by two people. The state exists in [04](phase-4-evidence/04-rate10.txt): two `Admission denied` lines with `reason=TENANT_MINUTE`, one per instance |
| P4-INC-07 | Restore incident: P4-REST-04 and P4-REST-05, run as an incident with the two roles | yes | Rehearsal | the runbook's evidence table | `BLOCKED`: not walked with the two roles. The technical part is P4-REST-04 and P4-REST-05 |

## Residual risks known before the run

These are already known and do not depend on a result. The run confirms each one, or removes it.

| Risk | From | State |
| --- | --- | --- |
| No metrics export path, so no meter can be read and no alert exists | tabletop gap G1, ADR 0042 | open, issue #547, PR #562 in review |
| No signal for uncertain sends or stale dispatch claims except the message list and the log | tabletop gap G2 | open |
| No screen for follow up recovery, message resolution or the tenant kill switch, and no platform role | tabletop gap G3 | open |
| A kept dispatch claim of a removed member cannot be resolved, while ADR 0028 says it can | tabletop gap G5 | closed before the run: issue #550, PR #563, on `main` inside the candidate |
| No way to read the audit trail in an incident | tabletop gap G9 | needs a decision |
| No on call rota and no pager | tabletop gap G8 | accepted for now |
| Backups are encrypted but not signed, and a real `promote` is proven only by the offline test | issue 467 record | open |
| The harness limits of the A5 record, for every row that stays in one JVM | issue 465 record | removed for the shared send limit, lease takeover and zero automatic sends by P4-RATE-10, P4-REC-09 and P4-SEND-08 of the run of 2026-12-24, once their evidence is read |
| The two backends of the stack are two processes on one loopback with one shared `oidc-bridge`, not two hosts | certification stack README | accepted for this run; no row needs two network identities |
| The restore with the large data set has not been timed against the 4 hour target on the candidate | P4-REST-03 of the run of 2026-12-24 | open, finding F4 |

Gaps G1 to G10 are described in the [tabletop record](issue-468-incident-tabletop.md).

Two risks first listed here were closed before the run: gap G10, the contact interval that ignored an uncertain send (issue #549, PR #553, row P4-REC-11), and the pair rate limit that paused the whole tenant (issue #497, PR #554, row P4-RATE-12).

## Open decisions

The run cannot start until the two maintainers settle these. Each open one has a recommendation. Decisions 1 and 3 are settled.

1. **Does the certification need two real backend processes?** Settled on PR #551 on 2026-12-15: yes. The stack is issue #564, on `main` since PR #565. P4-RATE-10, P4-REC-09 and P4-SEND-08 stay required and are marked `BLOCKED` until the integrated run drives them. The run captures evidence from both backends for the shared rate limit and tenant isolation, for lease takeover with nothing processed twice, and for zero automatic sends, with synthetic data and no live provider call. The tests that run in one JVM do not replace that evidence.
2. **Which rows are required.** The `Req` column is a proposal. Recommendation: keep every real stack row of areas 3 and 4 required, since they carry the two promises of Phase 4, safe recovery and no automatic sending.
3. **Does the incident rehearsal come before #468 closes?** Settled on PR #542 on 2026-12-09. PR #542 merges with `Refs #468`. #468 closes once the tabletop evidence is verified against the integrated commit SHA (row P4-INC-01). The joint rehearsal of the kill switch and of uncertain sends, with two tenants and a simulated provider, is a requirement of #466 and runs here as rows P4-INC-02 and P4-INC-03, with P4-INC-04 to P4-INC-07 alongside.
4. **Who runs and who reads.** Recommendation: split by lane, so that each maintainer runs the rows of the other's lane.

## Verdict (filled in by the run)

| Area | PASS | FAIL | BLOCKED | Required rows not passed |
| --- | --- | --- | --- | --- |
| 1. Dashboards | 10 | 0 | 0 | |
| 2. Rate limits and abuse controls | 12 | 0 | 0 | |
| 3. Recovery | 11 | 0 | 0 | |
| 4. No automatic sending | 9 | 0 | 0 | |
| 5. Phase 1 to 3 regression | 8 | 0 | 0 | |
| 6. Restore | 3 | 0 | 2 | P4-REST-05 |
| 7. Incident rehearsal | 1 | 0 | 6 | P4-INC-02, P4-INC-03, P4-INC-04, P4-INC-07 |

**Overall: `BLOCKED`, provisional.** 54 rows passed, none failed, 8 are blocked. No required row failed. Five required rows could not be driven as written, because a rehearsal needs two people and one maintainer drove this run; for each of them the technical steps were driven and held. Phase 4 does not exit on this run.

What is still owed before the verdict can change:

1. The second maintainer reads the evidence of every `PASS` row (rule 7).
2. The two maintainers walk P4-INC-02, P4-INC-03, P4-INC-04, P4-INC-07 and P4-REST-05 as decider and executor, on the candidate or on a later one. P4-INC-05 and P4-INC-06 are not required.
3. Open decisions 2 and 4 are settled. This run used the `Req` column as proposed.
4. P4-REST-03 is not required. It stays a residual risk until the large rehearsal runs somewhere it can start.

**Overall rule:** Phase 4 exits only when the last column is empty for every area. Otherwise the verdict is `FAIL` if any required row failed, and `BLOCKED` if none failed but a required row could not be driven.

## Findings (filled in by the run)

No finding is a failed row. None has an issue yet.

| Finding | Row | Severity | State |
| --- | --- | --- | --- |
| F1. The certification stack's default AI answers cannot carry a draft to a send. `draft.json` names a product the fixture customers never bought, so the backend rejects the draft (`INVALID_STRUCTURED_RESPONSE`, which is the product working as designed), and both answers use the template intent `REPEAT_PURCHASE`, while the seed maps only `GENERAL_FOLLOW_UP`. The run replaced both files with a neutral text and `GENERAL_FOLLOW_UP` | P4-REG-07 | minor, stack fixture (issue #564) | open, no issue |
| F2. After a send, the contacted customer leaves the follow up queue, and the message history is mounted only in the queue's detail panel. A new browser session then has no screen that shows the delivery state of that message | P4-REG-07 | minor, needs a decision | open, no issue |
| F3. The scheduler logs a tick only when it did work, so "ten ticks" cannot be counted from idle ticks. The shared `scheduler_runs` row shows that ticks happen, not which instance ran them | P4-SEND-08 | note | open |
| F4. `rehearse --customers 300000` cannot start on the run machine: Docker Desktop refuses the bind mount of a secret file written seconds before | P4-REST-03 | minor, environment | open, no issue |
| F5. The matrix said `Script tests` has ten jobs. It has eleven | P4-REG-05 | note | corrected in the row |
| F6. The tabletop record does not name the candidate. Its last check is at `b12dab8`, plus the update that PR #563 made | P4-INC-01 | note | the row says why the older commits still stand |

## Run record

**Stack.** `./scripts/certification-stack.sh` from a detached checkout of the candidate, with `DOKENE_CERT_DB_PORT=5433`. `smoke` passed 14 of 14 before the first row. Switches during the run: scheduler on and sending on with `CERT_SEND_RATE=4` and a 15 second interval; a 3 minute interval for the stale scheduler check; sending off and on again for P4-INC-02 and P4-REST-05.

**Deviations from the candidate and from a plain stack.**

- The file `infra/docker/postgres/init/01-create-database-roles.sh` was given the execute bit in the run's checkout. Without it the database container exits with code 126 on macOS with Docker Desktop. Its content is the candidate's.
- The AI double's `rec.json` and `draft.json` were replaced during P4-REG-07 (finding F1). The messaging double's `send` file was switched between `accept`, `hang`, `error500` and `rate429` as the rows needed.
- Two Keycloak users were created at the run: `certout`, with no membership, and `certadmin-a`, invited as admin of `TA` and accepted.
- The run machine went to sleep during two waits of P4-REC-09. Both runs are kept in [the earlier runs](phase-4-evidence/05-rec09-earlier-runs.txt) and are not evidence. Every later step ran with the machine kept awake.

### How the claims were held

The Phase 4 work handler completes an item at once, so an instance holds a claim for a few milliseconds. To end an instance while it holds one, the run opened a database session that waits for a `CLAIMED` row of that worker and takes a row lock on it (`SELECT ... FOR UPDATE SKIP LOCKED`) for 8 seconds. The holder's next write on that row then waits, and the run ends the holder with `kill`. The lock changes no data and is released before the lease ends. In P4-REC-09 the other instance was stopped while `cert-a` claimed, and started 9 seconds after the kill, well before the lease ended. An earlier run on the same day, with both instances up throughout, left 5 claims that `cert-b` also took over and completed once each; its timing is not evidence, because the machine slept during the wait.

**Evidence.** Under [`phase-4-evidence/`](phase-4-evidence/): text files with ids, counts, states and times, and screenshots with customer names and phone numbers replaced by `[oculto]`. Raw screenshots and the scripts that drove the run are not in the repository.
