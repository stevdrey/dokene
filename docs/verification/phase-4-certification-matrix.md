# Phase 4 certification matrix (issue 466)

**Status: prepared, not run.** This file is the list of checks for the joint exit gate of Phase 4 (epic [#457](https://github.com/stevdrey/dokene/issues/457), issue [#466](https://github.com/stevdrey/dokene/issues/466), lane C1). No row has been run yet. Three real stack rows are marked `BLOCKED` until the run drives them, see [the stack](#the-stack). The run fills in the candidate, the result column and the verdict.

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
| Candidate | `main` at `<sha>` |
| Date of the run | |
| Run by, and read by | |
| Stack | see [the stack](#the-stack) |
| Database | fresh, migrated from empty by the candidate |
| Providers | Meta double, OpenAI double |
| Backend suite | link to the run of `./gradlew check` on the candidate, with suite and test counts |
| Frontend suite | link to the run of `npm test` and `npm run build` on the candidate |
| Script tests | link to the `Script tests` workflow run on the candidate |
| Other checks | CodeQL, Security Scans, Workflow pins, Certification stack: links |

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

**Rows that wait on the integrated run.** P4-RATE-10, P4-REC-09 and P4-SEND-08 stay required. They are marked `BLOCKED` in the result column until the run drives them on this stack, on the candidate. Their evidence comes from both backends. The tests that run in one JVM are useful, but they do not replace it. The same holds for the harness limits of the A5 record: the rate limits of B2 and the composed scheduler have not been exercised across separate processes until these rows pass.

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
| P4-DASH-01 | A member reads their own tenant's backlog, last run and provider health | yes | Automated | `tenant/security/OperationsSummaryIntegrationTest.aMemberSeesTheirOwnBacklogTheLastRunAndTheProviderHealth` | |
| P4-DASH-02 | Rows of another tenant never change the summary | yes | Automated | `OperationsSummaryIntegrationTest.anotherTenantsRowsNeverChangeTheSummary` | |
| P4-DASH-03 | A caller who is not a member is refused before any query | yes | Automated | `OperationsSummaryIntegrationTest.aCallerWhoIsNotAMemberOfTheSelectedTenantIsRefusedBeforeAnyQuery` | |
| P4-DASH-04 | No identifier leaves the response, the run row or the logs | yes | Automated | `OperationsSummaryIntegrationTest.noIdentifierLeavesTheResponseTheRunRowOrTheLogs` | |
| P4-DASH-05 | The summary has its own call limit and answers `429` with `Retry-After` | yes | Automated | `operations/api/OperationsSummaryControllerTest.aCallOverTheBudgetGetsRetryAfterInWholeSecondsRoundedUp` | |
| P4-DASH-06 | Every meter carries only its listed tags | no | Automated | `operations/application/OperationsPlatformMetersIntegrationTest.everyMeterOfTheFeatureCarriesOnlyItsListedTagKeysAndValues` | |
| P4-DASH-07 | Nothing depends on the operations module, and it reads only through its ports | no | Automated | `architecture/ModuleDependencyArchitectureTest.operationsOnlyReadsThroughItsPortsAndNothingDependsOnIt` | |
| P4-DASH-08 | The "Operación" tab shows no identifier outside the contract, and handles `429` and a tenant switch | yes | Automated | `frontend/src/features/operations/__tests__/OperationsDashboard.test.tsx`, `frontend/src/App.operations.test.tsx` | |
| P4-DASH-09 | On the stack, each role of `TA` opens the tab and sees `TA` only. After the scheduler runs on `I1` and `I2`, the last run is fresh. Then it goes `STALE` and recovers, by the steps in [the stale scheduler check](#the-stale-scheduler-check) | yes | Real stack | screenshots and the summary JSON for `TA` and `TB`, read through each instance (the tab on `I1`, JSON with `curl` on `I2`), and the summary JSON at each step of the stale check | |
| P4-DASH-10 | On the stack, `OUT` and a member of `TB` cannot read the summary of `TA` | yes | Real stack | status codes and bodies | |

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
| P4-RATE-01 | A tenant far past its send limit leaves the other tenant's room untouched | yes | Automated | `admission/AdmissionBudgetIntegrationTest.aTenantAskingFarPastItsLimitLeavesTheOtherTenantsRoomUntouched` | |
| P4-RATE-02 | The global limit counts every tenant's admitted sends | yes | Automated | `AdmissionBudgetIntegrationTest.theGlobalLimitCountsEveryTenantsAdmittedSends` | |
| P4-RATE-03 | A send refused by a kill switch spends no budget and writes nothing | yes | Automated | `AdmissionBudgetIntegrationTest.theWiredBudgetDeniesASendWhileOutboundSendingIsSwitchedOffAndWritesNothing` | |
| P4-RATE-04 | Racing instances never record more candidates than the tenant's budget, and a noisy tenant spends only its own | yes | Automated | `tenant/security/FollowUpCandidateBudgetIntegrationTest.racingInstancesTogetherNeverRecordMoreThanTheTenantsBudget`, `.aNoisyTenantSpendsOnlyItsOwnBudget`, and `admission/AdmissionBudgetContentionIntegrationTest` | |
| P4-RATE-05 | A thousand refused requests leave ten audit rows and one summary row | yes | Automated | `tenant/security/DenialAuditFloodSystemTest.oneThousandDeniedRequestsLeaveTenRowsAndOneSummaryOf990` | |
| P4-RATE-06 | The workspace cap holds per identity and under concurrent requests | yes | Automated | `tenant/security/ProvisioningQuotaIntegrationTest.theCapIsPerIdentity`, `ProvisioningQuotaConcurrencyIntegrationTest.concurrentRequestsWithDistinctKeysNeverExceedTheCap` | |
| P4-RATE-07 | A tenant over its AI token budget makes no provider call, keeps the rule based workflow, and the budget is per tenant | yes | Automated | `tenant/security/AiTokenBudgetIntegrationTest.aTenantOverBudgetMakesNoProviderCallAndKeepsTheDeterministicWorkflow`, `.theBudgetIsIsolatedPerTenant` | |
| P4-RATE-08 | Webhook intake never holds more work than its bound, and an oversized body is refused unread | yes | Automated | `integration/whatsapp/webhook/verify/WebhookAdmissionTest.racingThreadsNeverHoldMoreThanTheBound`, `BoundedWebhookBodyReaderTest` | |
| P4-RATE-09 | The edge limits login attempts | no | CI job | `scripts/tests/nginx-login-rate-limit-smoke.sh`, job `nginx-headers` of `Frontend CI` | |
| P4-RATE-10 | On the stack, `TA` is driven past its send limit through `I1` and `I2` together. The limit holds across both instances, and `TB` can still send to the double | yes | Real stack | counts of admitted and refused sends per instance and tenant, and what the Meta double received from each instance (`instance=a`, `instance=b`). Driven with `CERT_OUTBOUND=true` and a low `CERT_SEND_RATE` | `BLOCKED` until the run |
| P4-RATE-11 | On the stack, a throttling answer from the Meta double pauses `TA` only, and health reads `DEGRADED` | no | Real stack | summary JSON for both tenants, and the refusal bodies | |
| P4-RATE-12 | Meta's pair rate limit (code 131056) fails only that message: no tenant pause, and health stays `HEALTHY` | yes | Automated | `tenant/security/ApprovedSendJourneyIntegrationTest.aPairRateLimitFailsThatMessageButStartsNoPauseAndKeepsTheProviderHealthy` | |

### 3. Recovery

| ID | Check | Req | Kind | Evidence | Result |
| --- | --- | --- | --- | --- | --- |
| P4-REC-01 | Two instances claiming at once never claim the same item | yes | Automated | `tenant/security/FollowUpWorkLedgerIntegrationTest.twoInstancesClaimingAtOnceNeverClaimTheSameItem`, `FollowUpWorkLedgerMultiProcessIntegrationTest.twoBackendProcessesClaimingAtOnceNeverClaimTheSameItem` | |
| P4-REC-02 | A crashed holder's item is claimed again after its lease, and the stale owner cannot commit | yes | Automated | `FollowUpWorkLedgerIntegrationTest.aCrashedInstancesItemIsClaimedAgainAfterItsLeaseAndTheStaleOwnerCannotCommit`, `FollowUpWorkLedgerMultiProcessIntegrationTest.aCrashedProcessesClaimIsTakenOverByAnotherProcessAndItsOwnerIsStale` | |
| P4-REC-03 | A crash on the last attempt needs recovery by a person | yes | Automated | `tenant/security/FollowUpWorkRecoveryIntegrationTest.aCrashedClaimIsTakenOverAndACrashOnTheLastAttemptNeedsRecovery` | |
| P4-REC-04 | An unknown outcome holds the customer until resolved and is never requeued | yes | Automated | `FollowUpWorkRecoveryIntegrationTest.anUnknownOutcomeHoldsTheCustomerUntilResolvedAndIsNeverRequeued`, `followup/api/FollowUpWorkRecoveryControllerTest.refusesToRequeueAnUnknownOutcome` | |
| P4-REC-05 | Recovery is per tenant and needs the follow up permissions | yes | Automated | `FollowUpWorkRecoveryIntegrationTest.recoveryIsTenantIsolatedAndNeedsTheFollowUpPermissions` | |
| P4-REC-06 | A crash after a send was handed to the provider becomes an unknown outcome, with no second provider call | yes | Automated | `tenant/security/DispatchRecoveryIntegrationTest.aCrashAfterSubmissionBecomesAnUnknownOutcomeWithoutAnotherProviderCall` | |
| P4-REC-07 | Only one instance runs dispatch recovery at a time | yes | Automated | `DispatchRecoveryIntegrationTest.onlyOneInstanceRunsRecoveryAtATime` | |
| P4-REC-08 | Retries back off and stop at the attempt limit | yes | Automated | `followup/application/FollowUpRetryPolicyTest`, `FollowUpWorkProcessorTest`, and the retry scenario of `FollowUpDistributedSchedulerSafetyIntegrationTest` | |
| P4-REC-09 | On the stack, `I1` is killed while it holds claims. `I2` takes them over after the lease, nothing is processed twice, and the summary shows the expired claims and then clears | yes | Real stack | ledger counts before and after, the log lines of both instances with their worker ids (`cert-a`, `cert-b`). `I1` is ended with `kill a` | `BLOCKED` until the run |
| P4-REC-10 | On the stack, an exhausted item of `TA` is recovered through the API by a member of `TA`, and a member of `TB` cannot see or touch it | yes | Real stack | request and response pairs, with ids only | |
| P4-REC-11 | An uncertain send holds new sends to that customer for one contact interval, also after it is resolved as failed, and only for that customer of that tenant | yes | Automated | `tenant/security/UncertainSendContactHoldIntegrationTest.aSendToACustomerWithAnUncertainAttemptResolvedAsFailedWaitsOutTheInterval`, `.theHoldIsScopedToOneCustomerOfOneTenant` | |

### 4. No automatic sending

| ID | Check | Req | Kind | Evidence | Result |
| --- | --- | --- | --- | --- | --- |
| P4-SEND-01 | The scheduler is off by default | yes | Automated | `tenant/security/FollowUpSchedulerIntegrationTest.theConfiguredSchedulerIsOffByDefault`, and `DOKENE_FOLLOW_UP_SCHEDULER_ENABLED:false` in `application.yml` | |
| P4-SEND-02 | Two instances ticking at once record and complete each cycle once, without sending | yes | Automated | `FollowUpSchedulerIntegrationTest.twoInstancesTickingAtOnceRecordAndCompleteEachCycleOnceWithoutSending` | |
| P4-SEND-03 | Across the whole scheduler flow, the messaging provider, the probe, the template gateway and the AI provider are never called, and no outbound message exists | yes | Automated | `tenant/security/FollowUpDistributedSchedulerSafetyIntegrationTest`, every scenario, with `contactPolicyChangesAfterGenerationNeverLeadToAMessageAndStopNewCycles` | |
| P4-SEND-04 | The processing switch records candidates and never enqueues them, and nothing is recorded while candidate admission is off | yes | Automated | `FollowUpSchedulerIntegrationTest.theProcessingKillSwitchRecordsCandidatesButNeverEnqueuesThem`, `FollowUpCandidateGenerationIntegrationTest.theProductionGeneratorRecordsNothingWhileCandidateAdmissionIsOff` | |
| P4-SEND-05 | The follow up module cannot import messaging, and provider health never reaches the send port | yes | Automated | `architecture/ModuleDependencyArchitectureTest.anIntentionalFollowUpToMessagingImportFailsTheRule`, `.providerHealthNeverReachesTheSendPortOrPostsToTheProvider` | |
| P4-SEND-06 | A message is sent once, only after explicit approval and a member's request, and a refusal after approval reaches Meta zero times | yes | Automated | `tenant/security/ApprovedSendJourneyIntegrationTest.anAiDraftIsSentOnceOnlyAfterExplicitApprovalAndTrackedToDelivery`, `.refusalsAfterApprovalReachMetaZeroTimes` | |
| P4-SEND-07 | An unknown outcome is kept and never sent again, by the system or by a person | yes | Automated | `tenant/security/OutboundDispatchIntegrationTest.anUnknownOutcomeIsKeptAndNeverResentAutomaticallyOrManually` | |
| P4-SEND-08 | On the stack, both schedulers run for at least ten ticks over due customers of `TA` and `TB`, with approved messages waiting. The Meta double receives zero send calls, and no message leaves `APPROVED` | yes | Real stack | the tick log lines of both instances, at least ten each (`cert-a`, `cert-b`), the double's request log counted by path and by instance, and the message list of both tenants before and after | `BLOCKED` until the run |
| P4-SEND-09 | On the stack, turning sending back on with a kill switch sends nothing by itself | yes | Real stack | the double's request log across the flip | |

### 5. Phase 1 to 3 regression

| ID | Check | Req | Kind | Evidence | Result |
| --- | --- | --- | --- | --- | --- |
| P4-REG-01 | The whole backend suite passes on the candidate | yes | Automated | `./gradlew check`, with suite and test counts. The A5 record counted 281 suites and 3925 tests, so a lower count needs a reason | |
| P4-REG-02 | The whole frontend suite passes and the build is clean | yes | Automated | `npm test` and `npm run build` in `frontend/` | |
| P4-REG-03 | The approved send journeys still hold | yes | Automated | `ApprovedSendJourneyIntegrationTest`, `EnglishTemplateSendJourneyIntegrationTest`, `Phase3UnexpectedFailureIntegrationTest` | |
| P4-REG-04 | The operator's follow up journey still holds | yes | Automated | `FollowUpOperatorJourneySystemTest`, and CI job `operator-journey-helpers` | |
| P4-REG-05 | Every script test job is green | yes | CI job | the ten jobs of `Script tests` | |
| P4-REG-06 | Static checks are green | yes | CI job | CodeQL (both languages), Gitleaks, Trivy, Workflow pins, image pins | |
| P4-REG-07 | On the stack, with the scheduler on in both instances, one operator of `TA` walks the Phase 1 to 3 path in the browser: follow up queue, AI draft, submit, approve, send to the double, delivery report, history | yes | Real stack | screenshots, and the state of the message at each step | |
| P4-REG-08 | On the stack, the Phase 3 role and tenant checks still refuse what they refused | no | Real stack | a sample of the kill switch and permission rows of `docs/verification/phase-3-security-cases.md`, chosen at the run and listed | |

### 6. Restore

| ID | Check | Req | Kind | Evidence | Result |
| --- | --- | --- | --- | --- | --- |
| P4-REST-01 | The offline test of the backup script passes | yes | CI job | `scripts/tests/backup-restore-test.sh`, job `backup-restore-rehearsal` | |
| P4-REST-02 | The rehearsal passes on the candidate: backup, restore into an isolated stack, validation, the corrupt backup cases | yes | CI job | `./scripts/backup-restore.sh rehearse`, same job, with the run link | |
| P4-REST-03 | The rehearsal passes with the large data set | no | Real stack | `./scripts/backup-restore.sh rehearse --customers 300000`, timing recorded against the 4 hour target | |
| P4-REST-04 | On the stack, a restore is done with work in flight in `TA` and `TB`. The restored stack comes up with the scheduler and sending off, the reconcile report lists the open items, and nothing is sent | yes | Real stack | the reconcile report (ids only), the double's request log | |
| P4-REST-05 | Each reconcile item of P4-REST-04 is settled by the R1 to R4 table of `docs/runbooks/backup-and-restore.md` before anything is switched on | yes | Rehearsal | the settled list, and the order of the switches | |

### 7. Incident rehearsal

The runbooks are in `docs/runbooks/`, on `main` since PR #542.

| ID | Check | Req | Kind | Evidence | Result |
| --- | --- | --- | --- | --- | --- |
| P4-INC-01 | The tabletop record covers all seven runbooks and names the candidate, or says why an older commit still stands | yes | Automated | `docs/verification/issue-468-incident-tabletop.md` and its named tests | |
| P4-INC-02 | Kill switch: decider and executor turn sending off for `TA`, then for everyone, then back on in the runbook's order. Nothing is sent by the flip | yes | Rehearsal | the runbook's evidence table, filled in | |
| P4-INC-03 | Uncertain sends: the Meta double is made to time out for one send of `TA`. The pair finds it, checks it, resolves it as failed, and records when the contact hold ends. A new approved message to that customer is then refused with `409 CONTACT_FREQUENCY_EXCEEDED`, and the double receives nothing | yes | Rehearsal | the runbook's evidence table, filled in | |
| P4-INC-04 | Provider outage: the Meta double answers with errors until health reads `UNAVAILABLE`, then recovers. One approved send carries the probe | yes | Rehearsal | summary JSON at each step, the refusal bodies | |
| P4-INC-05 | Stale claims and backlog growth: uses the state left by P4-REC-09 | no | Rehearsal | the runbooks' evidence tables | |
| P4-INC-06 | Abuse: uses the state left by P4-RATE-10 to tell abuse from a small limit | no | Rehearsal | the runbook's evidence table | |
| P4-INC-07 | Restore incident: P4-REST-04 and P4-REST-05, run as an incident with the two roles | yes | Rehearsal | the runbook's evidence table | |

## Residual risks known before the run

These are already known and do not depend on a result. The run confirms each one, or removes it.

| Risk | From | State |
| --- | --- | --- |
| No metrics export path, so no meter can be read and no alert exists | tabletop gap G1, ADR 0042 | open, issue #547, PR #562 in review |
| No signal for uncertain sends or stale dispatch claims except the message list and the log | tabletop gap G2 | open |
| No screen for follow up recovery, message resolution or the tenant kill switch, and no platform role | tabletop gap G3 | open |
| A kept dispatch claim of a removed member cannot be resolved, while ADR 0028 says it can | tabletop gap G5 | decided on PR #542: fix the product, issue #550, PR #563 in review |
| No way to read the audit trail in an incident | tabletop gap G9 | needs a decision |
| No on call rota and no pager | tabletop gap G8 | accepted for now |
| Backups are encrypted but not signed, and a real `promote` is proven only by the offline test | issue 467 record | open |
| The harness limits of the A5 record, for every row that stays in one JVM | issue 465 record | removed by the real stack rows, once they pass |
| The two backends of the stack are two processes on one loopback with one shared `oidc-bridge`, not two hosts | certification stack README | accepted for this run; no row needs two network identities |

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
| 1. Dashboards | | | | |
| 2. Rate limits and abuse controls | | | | |
| 3. Recovery | | | | |
| 4. No automatic sending | | | | |
| 5. Phase 1 to 3 regression | | | | |
| 6. Restore | | | | |
| 7. Incident rehearsal | | | | |

**Overall:** Phase 4 exits only when the last column is empty for every area. Otherwise the verdict is `FAIL` if any required row failed, and `BLOCKED` if none failed but a required row could not be driven.

## Findings (filled in by the run)

| Issue | Row | Severity | State |
| --- | --- | --- | --- |
