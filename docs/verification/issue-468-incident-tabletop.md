# Phase 4 B6: incident runbook tabletop (issue 468)

Record of the tabletop run of the incident runbooks under [`docs/runbooks/`](../runbooks/README.md), built in [#468](https://github.com/stevdrey/dokene/issues/468). Seven synthetic incidents, one for each runbook, were walked step by step.

**Tested text and code:** the runbooks on branch `feature/468-incident-response-runbooks`, against the backend, migrations and scripts of `main` @ `57cd66e`. That commit held lane A (A1 to A5) and B1 to B5, so it was the integrated commit at the time of the run, before the runbooks themselves were merged: B3 (the operations read model), B4 (the dashboard) and B5 (backup and restore) are all on it.

**Checked again on the integrated commit:** 2026-12-10, against `main` @ `245fa9d`, which holds the runbooks themselves (B6) on top of lane A and B1 to B5. See [the check against the integrated commit](#check-against-the-integrated-commit). The runbooks changed again after that, so the changed steps were walked on 2026-12-13 and 2026-12-14 against `main` @ `b12dab8`. See [the check of the later changes](#check-of-the-later-changes).

The rest of this record describes the run at `57cd66e` and still stands, with three exceptions that describe later work: the walk rows marked with a later commit, the G10 row of the gaps table, and the follow ups.

**Run:** 2026-12-08, on a developer workstation. Everything was offline and synthetic: no production data, no provider credentials, no live send.

**How each incident was walked.** Three checks for every step of every runbook:

1. **Source check.** Every endpoint, tenant role, setting, default, state name, log line, audit type and meter the step names was looked up in the source of `57cd66e` and corrected in the runbook where it differed.
2. **Staged proof.** The behavior the step relies on was run in an existing integration test that stages that incident against a real PostgreSQL (Testcontainers) and, where a provider is involved, a scripted provider or Graph stub. The twelve test classes below ran once for this record: 151 test cases, 0 failures, 0 errors, 0 skipped.
3. **Walk.** The step was read as the executor would act on it, asking: do I know what to type, do I have the role, how do I know it worked, what do I record.

**What this record does not prove.**

- It is a paper walk plus staged tests. No incident was staged on a running stack, because nothing can make the running stack's provider fail (gap G6) and no meter can be read from it (gap G1).
- The two maintainers have not yet walked it together as decider and executor. The walk here was done by one person at the keyboard. A first joint rehearsal is the recorded follow up.
- No times were measured, so nothing here says how long an incident takes.
- It proves the scenarios it lists. It does not claim that no other failure exists.

## Verdict

| Runbook | Synthetic incident | Walk | Staged proof |
| --- | --- | --- | --- |
| [Backlog growth](../runbooks/backlog-growth.md) | T1 | **PASS**, 1 gap | PASS |
| [Provider outage](../runbooks/provider-outage.md) | T2 | **PASS**, 2 gaps | PASS |
| [Abuse and rate limits](../runbooks/abuse.md) | T3 | **PASS**, 1 gap | PASS |
| [Kill switch use](../runbooks/kill-switch.md) | T4 | **PASS**, 2 gaps | PASS |
| [Stale claims](../runbooks/stale-claims.md) | T5 | **PASS**, 2 gaps | PASS |
| [Uncertain sends](../runbooks/uncertain-sends.md) | T6 | **PASS**, 2 gaps | PASS |
| [Restore incident](../runbooks/restore-incident.md) | T7 | **PASS**, 1 gap | PASS, in CI on `57cd66e` |

A walk passes when every step can be carried out with what exists at `57cd66e` and its result can be confirmed. A gap is something the walk found missing or awkward that the runbook works around and names. No gap blocks a runbook. The gaps are listed once, after the incidents.

The gap counts in the table are those of the walk at `57cd66e`. They leave out the two gaps that the review of PR #542 added afterwards: G9, which applies to every runbook that cites an audit row, and G10, which was open for uncertain sends until `b09bee5`. For the residual risks of issue #466, count from [the gaps table](#gaps-found), not from this one.

## Staged proof: the tests that ran

`./gradlew test` in `backend/`, limited to these classes, on `57cd66e` plus the runbook files (no backend file differs from `57cd66e`).

| Test class | Cases | Result |
| --- | --- | --- |
| `OperationsSummaryIntegrationTest` | 21 | PASS |
| `FollowUpDistributedSchedulerSafetyIntegrationTest` | 9 | PASS |
| `FollowUpWorkRecoveryIntegrationTest` | 28 | PASS |
| `FollowUpWorkLedgerMultiProcessIntegrationTest` | 2 | PASS |
| `DispatchRecoveryIntegrationTest` | 13 | PASS |
| `OutboundDispatchIntegrationTest` | 21 | PASS |
| `MessageResolutionIntegrationTest` | 7 | PASS |
| `WhatsAppWebhookIntegrationTest` | 13 | PASS |
| `ApprovedSendJourneyIntegrationTest` (with its nested `WhenProviderHealthIsOnlyObserved`) | 26 | PASS |
| `AdmissionBudgetContentionIntegrationTest` | 4 | PASS |
| `DenialAuditFloodSystemTest` | 3 | PASS |
| `OutboundKillSwitchIntegrationTest` (both nested classes) | 4 | PASS |
| **Total** | **151** | **PASS** |

The restore path was not run again here. Its proof is the `backup-restore-rehearsal` job of the `Script tests` workflow on `main` @ `57cd66e`, [run 48054845145](https://github.com/stevdrey/dokene/actions/runs/48054845145), conclusion success, and [the rehearsal record](issue-467-backup-restore-rehearsal.md).

## Check against the integrated commit

The issue asks that the runbooks be final against the integrated SHA. The first run used `57cd66e`, before the runbooks were merged. On 2026-12-10 the evidence was checked again on `main` @ `245fa9d`, the commit that merged the runbooks (PR #542).

**What changed on `main` between `57cd66e` and `245fa9d`, apart from the runbooks and this record.**

| Change | Does a runbook step depend on it |
| --- | --- |
| Embedded Tomcat 11.0.25 to 11.0.29 (PR #528) | No. No endpoint, status code or header a runbook names changed. Of the staged tests below, only `DenialAuditFloodSystemTest` (3 of the 151 cases) starts the embedded server. The other eleven classes use the mock web environment or none, so they do not run on Tomcat. The evidence for the rest is the full backend suite on `main` @ `71ba693`, [run 48487177220](https://github.com/stevdrey/dokene/actions/runs/48487177220), which passed with Tomcat 11.0.29 and includes the other classes that use a real port. `245fa9d` adds only files under `docs/` on top of `71ba693` |
| Backend image moved to the official fixed Temurin 27 images, a build guard added (it runs when the image is built, not when the backend starts), and the `-XX:-UseBASE64Intrinsics` flag removed from `compose.yaml` and the entrypoint (PR #543) | No. No runbook names the flag or the image. The settings the runbooks do name in `compose.yaml` are unchanged |
| One new architecture test, security records, the Gitleaks ignore list, a script test | No |

No file under `backend/src/main` changed: no Java source, no migration, no application setting. So every endpoint, role, setting, default, state name, log line, audit type and meter that the source check confirmed at `57cd66e` is the same at `245fa9d`.

**Staged proof, run again.** The same twelve test classes, `./gradlew test` in `backend/` on `245fa9d`: 151 test cases, 0 failures, 0 errors, 0 skipped. The count for each class is the same as in the table above.

**Restore path.** The `backup-restore-rehearsal` job of the `Script tests` workflow passed on `main` @ `245fa9d`, [run 48537305354](https://github.com/stevdrey/dokene/actions/runs/48537305354).

**Runbook text.** The text on `245fa9d` differs from the text first walked by the six corrections of the review of PR #542 (commits `90ffa3a` and `22f9730`). Each was checked against the source when it was made: the recovery send after an outage, the manual wait after an uncertain send, the acceptance step after a reactivation, the missing audit read path, the required `Idempotency-Key` on a resolution, and the restart with an extra compose file. For the last one, `docker compose config` confirmed that an override named in `COMPOSE_FILE` is applied; no restart through the script was run with it.

**Result.** The verdict table above holds on `245fa9d` for the steps that were walked at `57cd66e`. No new gap was found. The steps that the six corrections added were checked against the source but not walked in this check. The ones with a staged test are walked in [the check of the later changes](#check-of-the-later-changes).

**Not done in this check.** The seven walks were not read through again step by step, since neither the source nor the steps changed apart from the corrections above. No incident was staged on a running stack. The joint rehearsal is still owed, and is now part of the Phase 4 certification.

**After this check.** `main` moved to `b09bee5` on 2026-12-11 (PR #553, issue [#549](https://github.com/stevdrey/dokene/issues/549)). That commit changes the send gate and the [uncertain sends](../runbooks/uncertain-sends.md) runbook: the manual wait named above is replaced by a contact hold that the application enforces, and gap G10 is closed. The check in this section covers `245fa9d` only. The later changes are covered by the next section.

## Check of the later changes

Four pull requests that change a runbook were merged to `main` after `245fa9d`. The changed steps were walked in the same three ways as the first run: source check, staged proof, walk. The walk was done on 2026-12-13 against `9a9498a` and brought up to `main` @ `b12dab8` on 2026-12-14, after `main` had moved again. The steps that did not change were not walked again.

**What changed on `main` between `245fa9d` and `b12dab8`.**

| Change | Runbook text it changed | Walked in |
| --- | --- | --- |
| An uncertain send attempt starts a contact hold (PR #553, `b09bee5`, issue #549). `SendPolicyGate` also refuses while the customer has an attempt with an unknown outcome inside the interval | [Uncertain sends](../runbooks/uncertain-sends.md): the containment step and the two recovery steps on the wait, and one line of the evidence table | T6, four new rows |
| Meta error code 131056, the pair rate limit, no longer pauses the tenant or degrades provider health (PR #554, `176b0d3`, issue #497) | [Abuse](../runbooks/abuse.md): the `TENANT_PAUSED` row. [Provider outage](../runbooks/provider-outage.md): the two rows on what counts as success and as throttled | T2 and T3, one new row each |
| Operations module guards and scheduler shutdown (PR #548, `9a9498a`, issue #545). An unreadable provider health row is now logged once, by the health store | [Backlog growth](../runbooks/backlog-growth.md): the log line to look for when the `providerHealth` section is unavailable | T1, one new row |
| A capped signal on the platform backlog gauges, and migration V55, an index on open follow up work by state (PR #560, `e389dd1`, issue #546) | [Backlog growth](../runbooks/backlog-growth.md): one meter added to the list of meters | T1, one new row |
| `openai-java` 4.116.0 to 5.0.1 with its adapter (PR #555), the Keycloak image 26.8.2-3 to 26.8.2-4 (PR #558), frontend packages, GitHub Actions, security records | None. No runbook step names the AI provider library, the Keycloak image version or a frontend package | Not walked |

Nineteen files under `backend/src/main` changed. Apart from the behaviors in the table, the changes are the scheduler's shutdown handling and the level of one summary log line, and no runbook step names either. One migration was added, V55. It adds an index and changes no table, column or state that a runbook names. In `application.yml` only a comment changed. The backup and restore scripts are the ones checked at `245fa9d`.

**Corrections of the review of PR #542.** The four step recovery in the [kill switch](../runbooks/kill-switch.md) runbook for when provider health reads `UNAVAILABLE` now has four rows in T4. The manual wait after an uncertain send no longer exists: the contact hold replaced it, and T6 walks the hold. The other four corrections still rest on the source check made when they were written, with no walk row, because none of the staged classes covers them: the acceptance step after a reactivation, the missing audit read path (gap G9), the required `Idempotency-Key` on a resolution, and the restart with an extra compose file.

**Staged proof.** `./gradlew test` in `backend/`, limited to the classes below, on `b12dab8` plus this record (no other file differs from `b12dab8`): 173 test cases, 0 failures, 0 errors, 0 skipped.

| Test class | Cases | Result |
| --- | --- | --- |
| The twelve classes of the first run | 152 | PASS |
| `UncertainSendContactHoldIntegrationTest` | 9 | PASS |
| `OperationsPlatformMetersIntegrationTest` | 12 | PASS |
| **Total** | **173** | **PASS** |

The twelve classes have one case more than at `245fa9d`: `ApprovedSendJourneyIntegrationTest` went from 26 to 27 with `aPairRateLimitFailsThatMessageButStartsNoPauseAndKeepsTheProviderHealthy`. The count of every other class is the same. As before, only the 3 cases of `DenialAuditFloodSystemTest` start the embedded server. The full backend suite passed on `main` @ `7763247` in [run 49225351449](https://github.com/stevdrey/dokene/actions/runs/49225351449), and no file under `backend/` changed between `7763247` and `b12dab8`.

**Restore path.** The `backup-restore-rehearsal` job of the `Script tests` workflow passed on `main` @ `b12dab8`, [run 49231828543](https://github.com/stevdrey/dokene/actions/runs/49231828543), with migration V55 and the new Keycloak image. The same job failed on `e494725`, [run 49226097088](https://github.com/stevdrey/dokene/actions/runs/49226097088): one check failed, `the migrate job passed`, because the backend image could not be built: Maven Central answered `429` to a dependency download.

**Result.** T1, T2, T3, T4 and T6 pass with the new rows. G10 is closed, and the T6 walk confirms it. No new gap was found.

**Not done in this check.** T5 and T7 were not walked again: no step of the stale claims or restore incident runbook changed. No incident was staged on a running stack. The joint rehearsal is still owed. This check covers `b12dab8` only: a later change to a runbook needs its own walk of the changed steps.

## The synthetic incidents

### T1. Backlog growth

**Scenario.** Tenant A's owner reports that follow ups "are not moving". The "Operación" tab shows 240 due, the oldest 3 hours old, last run "Sin actividad reciente", provider "Desconocido".

| Step walked | Result | Staged by |
| --- | --- | --- |
| Read the summary, tell a capped count and an `UNAVAILABLE` section from zero | PASS | `aCountAboveTheCapReadsAsTheCapAndCapped`, the three `tableAndSection` cases, `aMemberSeesTheirOwnBacklogTheLastRunAndTheProviderHealth` |
| Read `lastRun.state`: `STALE` with the scheduler on means ticks stopped | PASS | `aScheduledTickIsRecordedAndShownAsTheLastRunState`, `aDisabledSchedulerIssuesNoStatementAndLeavesTheRowAlone` |
| Cause table: provider `UNKNOWN` claims one item per batch, `UNAVAILABLE` claims none and spends no attempt | PASS | `noAttemptIsSpentWhileProvidersAreUnavailable` |
| Cause table: work fails, backs off, exhausts | PASS | `transientFailuresAcrossInstancesBackOffAndExhaustAtTheAttemptLimit` |
| Recover exhausted work one by one, with `If-Match`, and read each `409` | PASS | `recoveryIsIdempotentVersionCheckedAndBounded`, `transientFailuresBackOffThenExhaustAndARequeueGivesAFreshBudget`, `aRequeueIsRefusedWhileTheCustomerHasNewerOpenWork` |
| Do not turn the scheduler on to clear a backlog | PASS as text: ADR 0040 keeps it off until certification | none needed |
| At `b12dab8`: an unreadable `providerHealth` section is found by the log line `Provider health not readable; provider=…, errorType=…` | PASS | `aSectionThatCannotBeReadInTimeIsUnavailableAndTheOthersAnswer`, the `providerHealth` case |
| At `b12dab8`: the meters list names `dokene.followup.backlog.capped{state}`, 1 when a platform total reached its cap of 100,000 by default | PASS as text: no meter can be read today (gap G1) | source check of `OperationsPlatformGauges` and `application.yml` (`DOKENE_OPERATIONS_METRICS_COUNT_CAP`, default `100000`), and `theApplicationsOwnGaugesReadThroughTheConfiguredCapAndTimeout` |

**Found in the walk.** The scenario has two causes at once (stopped ticks and a provider that never left `UNKNOWN`). The cause table handles that only if the reader goes through every row, which is why the runbook says to work through the rows in order and not stop at the first match. Gap G1: with no readable meter, the only trigger is a member's report or someone opening the tab.

### T2. Provider outage

**Scenario.** Meta answers `500` to three sends of two tenants inside one minute. The fourth send is refused. Forty minutes later Meta's status page reports recovery, and nobody has tried a send since.

| Step walked | Result | Staged by |
| --- | --- | --- |
| Three outage signals close the gate, the next send is refused with `503` and `Retry-After`, nothing is claimed or counted | PASS | `anOutageRefusesTheNextSendCleanlyAndOneProbeRecoversIt`, `aSendTheHealthGateRefusesCountsNothingAgainstTheBudget` |
| The sends that failed on the way down are found in `SENDING` and never sent again | PASS | `anUncertainProviderAnswerIsKeptUncertainAndNeverResent` |
| A failed probe starts a longer cool down | PASS | `aFailedProbeRefusesWithoutSendingAndStartsALongerCoolDown` |
| One send carries the probe and reopens the gate | PASS | `anOutageRefusesTheNextSendCleanlyAndOneProbeRecoversIt`, `aProbeAnsweredWithAClientErrorPassesAndTheSameRequestSends` |
| Throttling only degrades, and pauses that tenant only | PASS | `repeatedThrottlingOnlyDegradesAndAnotherTenantStillSends`, `aThrottledSendPausesThatTenantOnlyUntilThePauseEnds` |
| At `b12dab8`: Meta error code 131056, the pair rate limit, counts as success for provider health, also in a `429` | PASS | `aPairRateLimitFailsThatMessageButStartsNoPauseAndKeepsTheProviderHealthy` |
| A health row that cannot be read refuses the send | PASS | `anUnreadableHealthRowRefusesTheSendWithoutReachingMeta` |
| `observe`: never refuses, never probes, counts what `enforce` would decide | PASS | the three cases of `WhenProviderHealthIsOnlyObserved` |

**Found in the walk.** At `57cd66e` a `5xx` answer is an unknown outcome, not a failure, so each of the three sends that closed the gate is an uncertain send. That is why the runbook's containment sends the reader to the `SENDING` list before anything else. Gap G7: after forty quiet minutes the summary still reads "No disponible", because only a send reopens the gate. Gap G4: `observe` is not passed by `compose.yaml`, so the escape hatch needs an extra compose file at the worst moment.

### T3. Abuse and rate limits

**Scenario.** A member of tenant B, whose session a script is driving, requests customers of resources it may not touch a thousand times in ten minutes, then starts sending approved messages as fast as it can.

| Step walked | Result | Staged by |
| --- | --- | --- |
| A thousand refusals leave ten audit rows and one summary row | PASS | `oneThousandDeniedRequestsLeaveTenRowsAndOneSummaryOf990` |
| Sends stop at the tenant's minute and day limit, and at the global limit, across instances | PASS | the four cases of `AdmissionBudgetContentionIntegrationTest` |
| Budget state that cannot be read answers no | PASS | `unreadableBudgetStateRefusesTheSendAsRateLimitedWithoutCallingMeta` |
| At `b12dab8`: code 131056 fails that one message as rate limited and starts no `TENANT_PAUSED` pause, and the tenant's next send goes out | PASS | `aPairRateLimitFailsThatMessageButStartsNoPauseAndKeepsTheProviderHealthy` |
| The owner removes the member, and no send can follow | PASS | `aMembershipRevokedOrDemotedAfterTheRequestStartedCannotClaimTheSend`, `aRevocationDuringAnInFlightCallCannotRetractItButBlocksTheNextSend` |
| Tell abuse from a limit that is too small, using the reason in the log | PASS as text | none: the reason is a log field |

**Found in the walk.** The first draft allowed an AI token counter to be reset in the database. ADR 0035 leaves a reset out of scope, and it would break the rule that nothing is settled by a database write, so the runbook now says the counter starts again with the month and names the planned alternative. Gap G1: the reason for a `429` is only in the log, limited to one line per ten seconds.

### T4. Kill switch use

**Scenario.** Tenant C's owner reports that a customer received the same message twice. The cause is unknown. One more send of tenant C is in flight when the switch is flipped.

| Step walked | Result | Staged by |
| --- | --- | --- |
| Tenant switch off stops the next send at once, and another tenant still sends | PASS | `flippingOffStopsTheNextSendAtOnceAndFlippingBackOnRunsTheWholePolicyAgain`, `aTenantWithTheSwitchOffIsRefusedWhileAnotherWithItOnSends` |
| Global switch off refuses every tenant before anything else is read | PASS | `refusesEveryTenantBeforeReadingAnythingElseEvenWithTheTenantSwitchOn`, and security case P3-KILL-10 on the integrated stack in Phase 3 |
| The send in flight is not recalled, and is found in `SENDING` afterwards | PASS | `aRevocationDuringAnInFlightCallCannotRetractItButBlocksTheNextSend` |
| Refused messages stay `APPROVED` and nothing is sent when the switch goes on | PASS | `refusalsAfterApprovalReachMetaZeroTimes`, `flippingOffStopsTheNextSendAtOnceAndFlippingBackOnRunsTheWholePolicyAgain` |
| Confirm each flip: `GET` and the new `ETag` for the tenant switch, startup log line for the global one (the audit row is written but cannot be read, gap G9) | PASS | source check of `WhatsAppOutboundSafetyControl` and the wiki text |
| At `b12dab8`, recovery while provider health reads `UNAVAILABLE`: with a switch off the send is refused before the health gate, no probe runs and the state does not move | PASS | `aSendThatPolicyRefusesKeepsItsCodeRunsNoProbeAndTakesNoLease`, `refusesEveryTenantBeforeReadingAnythingElseEvenWithTheTenantSwitchOn` |
| At `b12dab8`, same recovery: the cool down is 5 minutes at most | PASS | source check of `ProviderHealthProperties` and `application.yml` (`cool-down-max`, default `5m`) |
| At `b12dab8`, same recovery: with sending on, one approved send carries the probe and the state leaves `UNAVAILABLE` | PASS | `anOutageRefusesTheNextSendCleanlyAndOneProbeRecoversIt` |
| At `b12dab8`, same recovery: a failed probe answers `503` with `Retry-After`, sends nothing and leaves the state `UNAVAILABLE` | PASS | `aFailedProbeRefusesWithoutSendingAndStartsALongerCoolDown` |

**Found in the walk.** With several instances, the global switch only holds once every instance has restarted, so the runbook says to flip the tenant switch first when seconds matter. Gap G3: the tenant switch has no toggle on the screen, and a maintainer without a role in tenant C cannot flip it at all, which leaves only the global switch. Gap G4 does not apply here: the global switch is the one setting `compose.yaml` passes.

### T5. Stale claims

**Scenario.** One of two backend instances is killed. It held four follow up work claims and one dispatch claim. The member who started that send is removed from the tenant five minutes later.

| Step walked | Result | Staged by |
| --- | --- | --- |
| The dead instance's work claims are taken over after the lease, and the old holder cannot write | PASS | `aCrashedProcessesClaimIsTakenOverByAnotherProcessAndItsOwnerIsStale`, `aStalledHolderWhoseLeaseExpiredCannotCommitOverTheInstanceThatTookOver` |
| A crash on the last attempt, or after an effect began, ends in recovery and is never retried | PASS | `aCrashedClaimIsTakenOverAndACrashOnTheLastAttemptNeedsRecovery`, `aHolderLostAfterBeginningAnEffectSendsItsItemToRecoveryNeverToAnotherInstance` |
| An unknown outcome holds the customer's slot until `RESOLVE`, and `REQUEUE` is refused | PASS | `anUnknownOutcomeHoldsTheCustomerUntilResolvedAndIsNeverRequeued` |
| Dispatch recovery turns the stale send claim into an unknown outcome without calling the provider | PASS | `aCrashAfterSubmissionBecomesAnUnknownOutcomeWithoutAnotherProviderCall`, `onlyOneInstanceRunsRecoveryAtATime` |
| The claim is kept when recovery cannot write | PASS | `anAuditOutageDuringRecoveryKeepsTheClaimForTheNextRun` |
| The claim is kept when the sending member was removed | PASS, with gap G5 | `aRevokedOrDemotedAuthorizingMembershipLeavesTheClaimUntouched` |

**Found in the walk.** This scenario found the one real hole. Gap G5: the claim of the removed member stays `STARTED`, and the message cannot be resolved, because a resolution needs the outcome to be recorded as unknown first. ADR 0028 says a person can still resolve such a message. At `57cd66e` they cannot. The runbook gives the way through that exists (give the same membership its role back, or reactivate it and have the former member accept the invitation again) and says to escalate when that is not possible. Gap G2: nothing shows a stale dispatch claim except the message list and the log.

### T6. Uncertain sends

**Scenario.** Two sends of tenant D go uncertain in one afternoon. For the first, Meta answered with a message id and the result could not be recorded. For the second, the call ran past the dispatch deadline and no id exists. A member asks whether to "just send them again".

| Step walked | Result | Staged by |
| --- | --- | --- |
| Both are `SENDING` with an unknown outcome, and neither can be sent again by the system or a member | PASS | `aProviderCallThatMissesTheDispatchDeadlineIsAnUnknownOutcome`, `anUnknownOutcomeIsKeptAndNeverResentAutomaticallyOrManually`, `anAuditOutageAfterTheCallKeepsTheClaimAndHaltsFurtherSends` |
| The first is settled by its delivery report, with no human step | PASS | `aReportArrivingBeforeTheProviderIdIsCommittedIsAppliedOnceItIs`, `liveShapedDeliveryAndReadCallbacksAdvanceTheSentMessageWithoutResending` |
| A report that matches nothing is parked, then dropped | PASS | `anotherTenantsProviderMessageIdIsParkedThenDroppedWithoutTouchingIt` |
| The second is resolved as `FAILED` by an owner or admin, with `If-Match`, and a repeat changes nothing | PASS | `anOwnerResolvesAnUnknownOutcomeAsFailedAndAReplayReturnsTheSameResult`, `anAdminMayResolve` |
| Operators and viewers cannot resolve | PASS | `operatorsAndViewersAreDeniedAndTheDenialIsAudited` |
| A report that arrives between the `GET` and the resolution makes the `ETag` stale | PASS | `anETagMadeStaleByADeliveryReportIsRefused` |
| A message with a known outcome cannot be resolved | PASS | `aMessageWhoseOutcomeIsKnownCannotBeResolvedAndIfMatchIsStrict` |
| At `b12dab8`: after the second send is resolved as `FAILED`, a new message to that customer is refused with `409 CONTACT_FREQUENCY_EXCEEDED` for one contact interval | PASS | `aSendToACustomerWithAnUncertainAttemptResolvedAsFailedWaitsOutTheInterval` |
| At `b12dab8`: a delivery report, failed or sent, does not shorten or move the hold | PASS | `aFailedDeliveryReportDoesNotLiftTheHold`, `aSentDeliveryReportDoesNotReplaceTheHoldWithItsOwnSentTime` |
| At `b12dab8`: the hold ends at `startedAt` of the attempt with outcome `OUTCOME_UNKNOWN` plus the contact interval, and `startedAt` is read under `attempts` in `GET /api/messages/{messageId}` | PASS | `anUncertainAttemptHoldsFromExactlyTheStartOfTheIntervalOnwards`, source check of `AttemptSummary` and `JdbcOutboundMessageRepository.uncertainAttemptToCustomerSince` |
| At `b12dab8`: the hold covers that customer of that tenant only, and only an unknown outcome starts one | PASS | `theHoldIsScopedToOneCustomerOfOneTenant`, `anAttemptWithAnyOtherOutcomeHoldsNothing` |

**Found in the walk.** The member's question is the whole incident, which is why the runbook's first containment step is "leave the message alone", with the reason. The two sends also need different handling from the first minute: without a stored id no report can ever match, and waiting only delays the check. Gap G2: nobody is told when a send goes uncertain. Gap G3: the screen says an administrator must resolve it and offers no way to do so.

### T7. Restore incident

**Scenario.** The database volume is lost at 14:00. The newest complete backup is from 02:00. Tenant E sent messages at 09:00 that were also created after 02:00.

| Step walked | Result | Staged by |
| --- | --- | --- |
| Sending off before anything else, and it holds on any start | PASS | `refusesEveryTenantBeforeReadingAnythingElseEvenWithTheTenantSwitchOn`, and the restore stack starts with sending off |
| Restore into the isolated project, check, reconcile, promote, restart in order | PASS | `rehearse`, 163 of 163 checks in [the rehearsal record](issue-467-backup-restore-rehearsal.md), and run 48054845145 on `57cd66e` |
| R1 to R4 are each settled by the runbook the wrapper points to | PASS | the T5 and T6 walks, on the same row states that `rehearsal.sql` plants |
| The 09:00 sends are not in the restored database, and their delivery reports are dropped as unmatched | PASS | `anotherTenantsProviderMessageIdIsParkedThenDroppedWithoutTouchingIt` for the drop, source check of `WebhookInboxProcessor` for the log line |
| An invalid backup stops the restore, and an older one is taken | PASS | the five corruption cases of `rehearse` |

**Found in the walk.** This answers the open question from spec 0026: ADR 0030 does have a signal for delivery reports that match no stored message, the log line `Webhook event unmatched after the park window` and the meter `dokene.webhook.dropped{reason=UNMATCHED_MESSAGE}`. It shows that a tenant sent in the lost window, never which message. The runbook uses it as a second sign beside the provider's own record, which stays the check that counts. Gap G1 applies: only the log line can be read today.

## Gaps found

G9 and G10, and the changes to G5 and G7, come from the review of pull request 542, not from the walk. Each was checked against the source before the runbooks were changed.

None of these blocks a runbook. Each runbook states the gap where it matters and works around it. They are candidates for follow up issues, and for the residual risks of the Phase 4 certification (issue #466).

| Gap | What is missing | Where it hurts | What the runbooks do instead |
| --- | --- | --- | --- |
| G1 | No metrics export path, so no meter can be read and no alert can exist (out of scope of ADR 0042) | Every runbook: detection waits for a person to look or a member to complain | Name the meters for later, and detect from the summary and the log |
| G2 | No meter, no summary field and no notice for uncertain sends or stale dispatch claims | Uncertain sends, stale claims | Check the `SENDING` list of every tenant after any outage, crash or restore |
| G3 | No screen for three recovery actions: follow up recovery, message resolution, the tenant kill switch. And no platform role, so a maintainer acts only as a member of the tenant | Kill switch, uncertain sends, stale claims, backlog | API calls in a tenant member's session, with the tenant's owner or admin running the step where the maintainers hold no role |
| G4 | `compose.yaml` passes few settings to the backend. The `observe` mode and the scheduler switches need an extra compose file, and a plain `up -d` drops it | Provider outage, backlog growth | The index explains how to set such a value and how not to lose it |
| G5 | **Closed on 2026-12-15 by issue [#550](https://github.com/stevdrey/dokene/issues/550).** A dispatch claim whose sending member was removed stayed `STARTED`, and the message could not be resolved until the outcome was recorded as unknown, which depended on the former member. An owner or admin of the tenant now settles such a claim with the resolution call, once it is old enough ([ADR 0028](../adr/0028-manual-dispatch-claim-and-last-moment-send-gate.md) §5) | Stale claims | Nothing by way of the former member any more: the runbook checks the provider's records and then resolves |
| G6 | Nothing makes the provider fail on a running stack, so no outage or timeout can be drilled live | Provider outage, uncertain sends | Staged integration tests stand in for a live drill |
| G7 | The health gate reopens only when a send is tried, so a quiet system reads `UNAVAILABLE` long after recovery | Provider outage | Watch Meta's status page, then let one due send carry the probe. With a kill switch off no send runs, so the state cannot change: the kill switch runbook turns sending on for one approved recovery send |
| G8 | No on call rota and no pager | Every SEV1 outside working hours | Stated in the index as a known gap |
| G9 | No way to read the audit trail: no audit route in the API and no screen (`AuditReader` is used in process only) | Every runbook that cites an audit row as proof | Name the row types for a later review, and take the response of the call, the resource read again and the log line as the proof |
| G10 | **Closed on 2026-12-11 by issue [#549](https://github.com/stevdrey/dokene/issues/549).** The contact interval counted only messages with a sent time, so after an uncertain send was resolved as `FAILED` a new message could go to the same customer at once. The send gate now also refuses while the customer has an attempt with an unknown outcome inside the interval ([ADR 0028](../adr/0028-manual-dispatch-claim-and-last-moment-send-gate.md) §3) | Uncertain sends | Nothing by hand any more: the application enforces the wait, and the runbook says when it ends |

One drift between documents and code was seen and is not a runbook matter: spec 0023 still says the health table is migration V47 and that the probe passes on `200`, while the code and ADR 0038 say V49 and any 2xx.

## Follow ups

- A first joint rehearsal by the two maintainers, as decider and executor, of T4 and T6 at least. Decided on PR #542: it is a requirement of the Phase 4 certification ([#466](https://github.com/stevdrey/dokene/issues/466)), with two tenants and a simulated provider.
- G5 is closed: a resolution settles a claim that recovery must leave, without restoring the former member (decided on PR #542, built in issue [#550](https://github.com/stevdrey/dokene/issues/550), ADR 0028 §5).
- G10 is closed: an uncertain attempt starts a contact hold without being recorded as delivered (decided on PR #542, built in issue [#549](https://github.com/stevdrey/dokene/issues/549), ADR 0028 §3). The manual wait is gone from the runbook.
- Decide G9: a read only way to inspect the audit trail for a tenant.
- Bring G1, G2 and G3 to the Phase 4 certification as residual risks.
