# Phase 4 B6: incident runbook tabletop (issue 468)

Record of the tabletop run of the incident runbooks under [`docs/runbooks/`](../runbooks/README.md), built in [#468](https://github.com/stevdrey/dokene/issues/468). Seven synthetic incidents, one for each runbook, were walked step by step.

**Tested text and code:** the runbooks on branch `feature/468-incident-response-runbooks`, against the backend, migrations and scripts of `main` @ `57cd66e`. That commit holds lane A (A1 to A5) and B1 to B5, so it is the integrated SHA the issue asks for: B3 (the operations read model), B4 (the dashboard) and B5 (backup and restore) are all on it.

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
| G10 | **Closed on 2026-12-10 by issue [#549](https://github.com/stevdrey/dokene/issues/549).** The contact interval counted only messages with a sent time, so after an uncertain send was resolved as `FAILED` a new message could go to the same customer at once. The send gate now also refuses while the customer has an attempt with an unknown outcome inside the interval ([ADR 0028](../adr/0028-manual-dispatch-claim-and-last-moment-send-gate.md) §3) | Uncertain sends | Nothing by hand any more: the application enforces the wait, and the runbook says when it ends |

One drift between documents and code was seen and is not a runbook matter: spec 0023 still says the health table is migration V47 and that the probe passes on `200`, while the code and ADR 0038 say V49 and any 2xx.

## Follow ups

- A first joint rehearsal by the two maintainers, as decider and executor, of T4 and T6 at least.
- G5 is closed: a resolution settles a claim that recovery must leave, without restoring the former member (decided on PR #542, built in issue [#550](https://github.com/stevdrey/dokene/issues/550), ADR 0028 §5).
- G10 is closed: an uncertain attempt starts a contact hold without being recorded as delivered (decided on PR #542, built in issue [#549](https://github.com/stevdrey/dokene/issues/549), ADR 0028 §3). The manual wait is gone from the runbook.
- Decide G9: a read only way to inspect the audit trail for a tenant.
- Bring G1, G2 and G3 to the Phase 4 certification as residual risks.
