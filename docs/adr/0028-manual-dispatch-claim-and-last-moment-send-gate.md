# ADR 0028: Manual Dispatch Claim and Last-Moment Send Gate

## Status

Accepted. Implements `POST /api/messages/{messageId}/sends` as frozen by [ADR 0023](0023-phase-3-outbound-messaging-contracts.md) §3.1, §4.2 to §4.4 and [ADR 0024](0024-phase-3-messaging-contract-freeze.md) §2 and §5. Issue: [#138](https://github.com/stevdrey/dokene/issues/138), part of epic [#130](https://github.com/stevdrey/dokene/issues/130). Delivered in two pull requests. The first adds the claim, the gate, the synchronous dispatch and migration V25. The second adds the bounded recovery processor described in §5 and migration V26.

Amended in place on 2026-12-10 ([#549](https://github.com/stevdrey/dokene/issues/549)): a send attempt whose outcome is unknown holds its customer for one contact interval, counted from the attempt (§2 step 5 and §3). Nothing is stored for it and no contract changes.

Amended in place on 2026-12-15 ([#550](https://github.com/stevdrey/dokene/issues/550)): an owner or admin can settle the stale claim of a member who may no longer send, with the existing resolution call (§4, §5 and §6). Before this, §5 said a person could resolve such a message, but the code refused it. No state, transition, route, error code, column or table is added.

Live sending is off by default. The global kill switch `dokene.messaging.outbound.enabled` and the per tenant switch are configurable and off unless set ([#144](https://github.com/stevdrey/dokene/issues/144), spec 0008). [#218](https://github.com/stevdrey/dokene/issues/218) added the provider template component-schema verification that had to precede it: the registry now records `APPROVED` only when the template's parameter schema matches the mapping, together with its verified parameter format (ADR 0025 §2a).

## Context

An approved message has to reach the provider at most once per human send command. Every policy that can change after approval has to be re-checked immediately before the call: kill switches, the integration, consent, do-not-contact, archive, cadence, the template mapping and the sending identity. The provider call cannot be rolled back, and Meta offers no client idempotency token (ADR 0027). So the application has to make the decision to call durable before calling, and has to keep an ambiguous result ambiguous rather than guess.

## Decision

### 1. The STARTED attempt row is the durable intent and claim

The route has no request body. Any payload, even `{}`, is refused with `400 INVALID_INPUT` before anything happens, so a client can never believe that conditions it sent were applied.

No separate outbox table. One transaction, under the customer lock and then the message lock, does all of the following:

- takes the `(tenant, SEND, key)` idempotency lock;
- checks the `If-Match` version;
- runs the full send policy (§2);
- applies T6 (`APPROVED → QUEUED`, `SEND_REQUESTED`, audited `MESSAGE_SEND_REQUESTED`) and T7 (`QUEUED → SENDING`, `SEND_ATTEMPT_STARTED`);
- inserts the `outbound_send_attempts` row in `STARTED`;
- records the idempotency key with the attempt id as its child record.

The attempt row carries the authorizing membership and actor, the message's `send_key` and the attempt number. That makes it the authorized dispatch intent. Its commit is the claim.

Duplicate suppression is layered:

| Case | What stops the second send |
| --- | --- |
| Same key, concurrently or later | The advisory lock serializes the requests. The second one replays the current representation (`200`) without calling the provider. A different message or version under the same key is `409 IDEMPOTENCY_KEY_REUSED`. |
| Different keys, concurrently | The customer lock and the version-predicated update. The loser sees `STALE_VERSION` or `INVALID_TRANSITION` and makes no call. |
| Any writer that bypasses the checks above | The partial unique index `one_started_attempt_per_message` (V25). It allows at most one `STARTED` attempt per message, and a violation surfaces as `INVALID_TRANSITION`. |
| A later request while a claim is open | T6 requires `APPROVED`. A message that is `SENDING`, whether its outcome is pending or unknown, cannot be sent again (ADR 0023 §4.2). |

### 2. Last-moment gate

`SendPolicyGate` runs inside the claim transaction, under both locks, immediately before T6. The provider call follows that commit with no further decision in between. Checks run in ADR 0023 §4.3 order and fail closed:

1. The trusted tenant context and `MESSAGE_SEND`, including resource access to the customer. The request context was resolved before the claim, and authorization trusts its cached role. So the claim re-reads the membership under the customer lock through `CurrentMembershipAuthorizer` (`tenant`), which re-resolves the member with `TenantContextResolver`. Submit, approve, reject and cancel (T1 to T5) use the same check under their customer lock, so a revocation or demotion committed before any of these commands stops it. It refuses with `FORBIDDEN` if the membership is no longer active, is no longer the same membership (a member who was removed and re-invited does not count; a membership reactivated and accepted again under [ADR 0031](0031-membership-invitation-acceptance-and-audited-reactivation.md) keeps its id and does count, see its §5), or its role no longer holds `MESSAGE_SEND`. Each such refusal is audited as `AUTHORIZATION_DENIED` (`MESSAGE_SEND`, reason `INACTIVE_MEMBERSHIP` or `INSUFFICIENT_PERMISSION`) through the authorization audit listener. That record commits on its own, even though the claim rolls back (ADR 0023 §4.5). The fresh context then authorizes and attributes the rest of the claim, and it is the context the provider call runs under.
2. `OutboundSafetyControl.evaluate`: the global switch, the tenant switch, then an enabled, ownership-verified integration. This yields the current sender.
3. The message is `APPROVED`, and its approval bound a fingerprint.
4. The contact still belongs to the customer. The customer is active, has no do-not-contact flag, has WhatsApp consent granted for that contact, is `DUE` or `OVERDUE`, and the body still passes `DraftSafetyValidator`. These are the T1/T2 guards, now in `MessageSendGuards` and shared by all three steps. Rendering the template in the binding step also applies those safety rules to the parameter values and the rendered body (ADR 0025, issue 326 addendum).
5. The documented abuse bounds (ADR 0024 §5), configured under `dokene.messaging`:
   - `CONTACT_FREQUENCY_EXCEEDED` when another message to the same customer has `sent_at` within `min-contact-interval` (default 24h), or when the customer has a send attempt with outcome `OUTCOME_UNKNOWN` whose `started_at` is within that interval (the contact hold, §3; amended 2026-12-10, #549). The `sent_at` check runs first and the attempts are read only when it finds nothing. Both comparisons include the boundary, and an interval of zero turns both off;
   - `RATE_LIMITED` (`429`) when the tenant has started `send-rate-per-tenant-per-minute` attempts (default 30) in the last minute, counted under a per-tenant advisory lock so concurrent sends cannot all pass the count. This bound is checked last (`SendPolicyGate.requireRateBudget`), after every other step, just before the claim writes. The claim takes the lock only then and reads the clock after taking it, so the lock covers only the count and the inserts, never the rest of the policy. A claim that waited behind another one counts the window, and dates its attempt (`started_at`), from when it actually holds the budget. The response carries `Retry-After`: the whole seconds, rounded up, until the oldest counted attempt leaves the window. **Superseded by [ADR 0041](0041-shared-admission-budget.md) (issue 496):** this count, its advisory lock and the `send-rate-per-tenant-per-minute` setting are gone. The same last step now asks the shared admission budget (`SendPolicyGate.requireSendBudget`, which calls `AdmissionBudget.admitSend`), and every denial of that budget is this same `429 RATE_LIMITED` with `Retry-After`.
6. `ApprovalBindingAssembler.bind`. It re-resolves the template through `TemplateMappingResolver` (`Resolved` only: enabled, provider-approved with a matching parameter schema for the current mapping version and business account, not older than `dokene.template.approval-max-age`), together with its verified parameter format. It re-renders the parameters, validates them with `TemplateParameterValues.validate` and reads the current consent revision.
7. Step 5b: the stored approval fingerprint must cover that binding, otherwise `APPROVAL_INVALIDATED`. A later mapping edit, disable, rejection, expiry, credential rotation or consent re-grant therefore voids the approval.
8. `attemptCount < max-send-attempts` (default 3), otherwise `SEND_ATTEMPTS_EXHAUSTED`.

The gate returns the `OutboundSendCommand` built from the binding that matched: exactly the bound parameter format, names and values, the message's `send_key` and the bound `SenderRevision`. Any refusal rolls the whole transaction back: no state change, attempt row, idempotency key or send audit row is written, and **zero provider calls** are made.

### 3. Provider call and outcome

The call runs outside any transaction, so no connection or row lock is held across the network. A port result maps through the aggregate (ADR 0027):

- `Accepted` → `SENT`, with the cadence touch;
- `RejectedPermanently` → `FAILED`;
- `FailedTransiently` → back to `APPROVED`, or `FAILED` at the attempt cap;
- `OutcomeUnknown` → stays `SENDING` with `outcomeUnknown`.

The call runs under a dispatch deadline, `dokene.messaging.send-timeout` (default 10s, ADR 0023 §7), that covers the adapter's preparation, secret resolution and HTTP exchange. The call runs on a virtual thread that binds the member's context explicitly. If it misses the deadline, it is interrupted and the result is `OutcomeUnknown(empty)`. A late answer is ignored, never recorded as success, because the send may still have landed. An exception, an `Error` or a `null` that escapes the port despite its contract is also treated as `OutcomeUnknown(empty)`, immediately, because the failure point is unknown. If the operator's request thread is interrupted while it waits, the outcome is still recorded as unknown first, and the interrupt is restored only after that, because the pool and JDBC refuse an interrupted thread. The Graph adapter's own timeout must be strictly shorter than `send-timeout`, and `DispatchDeadlineCheck` fails startup otherwise, so a slow but definitive Meta answer is read rather than cut off as unknown. A second transaction then takes the customer lock and then the message lock, applies T8 to T11, completes the attempt row and records `MESSAGE_SENT`, `MESSAGE_SEND_FAILED` or `MESSAGE_SEND_OUTCOME_UNKNOWN`.

**Contact hold after an unknown outcome (amended 2026-12-10, #549).** A message whose outcome is unknown may have reached the customer, but it has no `sent_at`, and it gets none when a person resolves it as `FAILED` (T12) or a delivery report says `FAILED`. So the gate also reads the attempt rows: an `OUTCOME_UNKNOWN` attempt holds its customer for one `min-contact-interval` counted from the attempt's `started_at`, and a send of any message to that customer in that tenant is refused with `CONTACT_FREQUENCY_EXCEEDED` (§2 step 5). The hold applies whatever settles the uncertain message afterwards (T12, or a delivery report of any status), and nobody can lift it early. The attempt is not recorded as delivered: `sent_at` stays null, and no state, transition, column or table is added. The hold is derived from `outbound_send_attempts` joined to `outbound_messages` on `(tenant_id, message_id)` (`OutboundMessageRepository.uncertainAttemptToCustomerSince`); it rests on `updateAttempt` changing a row only while it is `STARTED`, so a row that became `OUTCOME_UNKNOWN` never changes again. No other attempt outcome starts a hold. A message refused by the hold stays `APPROVED` at the same version, writes no attempt row and calls no provider, exactly as one refused by the `sent_at` rule. The refusal does not say which of the two rules caused it.

A transiently failed message is back in `APPROVED`. Only a new operator command with a new key sends it again, and that command passes the whole gate again. Nothing retries automatically.

### 4. When the outcome cannot be recorded

If the outcome transaction fails, for example during an audit outage (`AuditPersistenceException`, `503`), it rolls back. The committed claim survives: the message stays `SENDING`, the attempt stays `STARTED`, and the error is logged with ids only. This is the intended halt:

- the application never assumes a rollback undid the send;
- it never resends;
- it never reports success or failure it did not record.

Further sends of that message are refused. The recovery processor (§5) turns an expired claim into an unknown outcome, and a human resolves it as `FAILED` (T12) after checking the provider side. When recovery must keep the claim because its member may no longer send, that same resolution call records the unknown outcome first (§5, amended 2026-12-15, #550).

### 5. Recovery processor (second PR of #138)

`DispatchRecoveryProcessor` turns abandoned claims into unknown outcomes. It is bounded and scheduled (`@Scheduled` fixed delay; scheduling is enabled application wide on `DokeneApplication`, and `enabled` is the only switch for this job) and is configured under `dokene.messaging.recovery`: `enabled` (default `true`), `claim-timeout` (default 10m), `batch-size` (default 50, at most 500) and `interval` (default 1m). When recovery is enabled, startup fails unless `claim-timeout` is at least the dispatch deadline `dokene.messaging.send-timeout` (§3) plus one minute. A claim's start time is stamped before its commit and before the provider call, and the inline outcome is recorded after the deadline, so a claim only just older than the deadline may still guard a call in flight.

**Finding claims.** The processor starts without any tenant scope and refuses to run inside one. Migration V26 adds `dokene.find_expired_dispatch_claims(started_before, after_attempt_id, max_rows)`, a `SECURITY DEFINER` function in the style of `dokene.resolve_verified_whatsapp_tenant`. It returns only `(tenant_id, message_id, attempt_id)` of `STARTED` attempts that began before the cutoff, ordered by attempt id after the cursor, capped at 500 rows. Each run continues after the last attempt id the previous run saw and wraps around when a page comes back short. The order is not oldest first, because a claim the processor must leave alone stays `STARTED`. An oldest-first page would return such claims on every run, and enough of them would starve every newer claim. With the cursor, every expired claim is reached within a few runs. Only one application instance runs recovery at a time: each run holds a session advisory lock on one dedicated connection, and an instance that cannot take it skips the run. That keeps instances from resolving and locking the same claims. Each instance keeps its own cursor in memory, and the row locks below still serialize the transitions if two runs ever overlap. `EXECUTE` is granted to `dokene_runtime` only. The cutoff is `clock − claim-timeout`, computed in the application, so the timeout lives in one place. Since issue 313 (audit L4, migration V35) the function also takes a signed `maintenance` capability for the dispatch-recovery task as its first two arguments and returns nothing without one (the V26 signature remains as a no-op), and it clamps the cutoff to at most one minute before the database clock. Enabled recovery already requires `claim-timeout ≥ send-timeout + 1 minute`, so the floor never hides an expired claim; it keeps claims still in flight out of the result whatever cutoff a caller passes.

**Handling each claim.**

1. Under `callWithTenantId`, it re-reads the message's `STARTED` attempt and checks that it is still older than the cutoff.
2. It re-validates the authorizing membership from the attempt row with `CurrentMembershipAuthorizer.currentMember`, which shares the membership lookup that step 4 uses but does not audit. The member is resolved by `TenantContextResolver`, the same path a request uses, so the membership and the tenant must be active. The resolved membership must also be the one the attempt names, so a member who was removed and re-invited does not count (a reactivated membership keeps its id, ADR 0031 §5), and its role must still hold `MESSAGE_SEND`.
3. It rebuilds that member's `TenantContext` and binds a fresh audit correlation id.
4. In one transaction, under the customer lock and then the message lock, it:
   - re-reads the membership through `CurrentMembershipAuthorizer` (same membership, `MESSAGE_SEND`, access to the customer), as the inline claim does. A revocation or demotion committed after step 2 therefore stops the recovery, and the denial is audited. Step 2 alone checks without auditing, so a claim that stays blocked does not write a denial row on every run;
   - re-checks that the message is still `SENDING` without an unknown outcome and that the same attempt is still `STARTED`;
   - applies `completeAttempt(OutcomeUnknown(empty))` (T11), completes the attempt row as `OUTCOME_UNKNOWN`, appends the `SEND_OUTCOME_UNKNOWN` event and audits `MESSAGE_SEND_OUTCOME_UNKNOWN`.

The processor never calls `MessagingProvider`, so a crash between the claim and the outcome record can never cause a duplicate. The claim stays in place, and only ids are logged, when:

- the membership is no longer valid;
- the membership was revoked or demoted after step 2, or access to the customer was lost;
- the message or customer can no longer be read in the tenant;
- the transaction fails, for example during an audit outage.

The next run tries again. In the first two cases it keeps failing for as long as the member may not send, so a person settles the claim instead, as follows.

**Settling the claim of a member who may no longer send (amended 2026-12-15, #550).** An owner or admin of the tenant (`INTEGRATION_MANAGE`), after checking the provider side, calls `POST /api/messages/{messageId}/resolutions` with the message's current version. Under the customer lock and then the message lock, and after the acting member is re-read, the claim is eligible only when all of these hold:

- the message is `SENDING` without an unknown outcome and has a `STARTED` attempt;
- the attempt's `started_at` is older than the larger of `claim-timeout` and `send-timeout` plus one minute. The second value is a floor: startup checks `claim-timeout` against it only while recovery is enabled, and a younger claim may still guard a call in flight;
- the sender check of step 2 refuses the member who sent: a lost role, a revoked membership, a reactivated one that is not accepted yet, a removed owner, or a different membership. Recovery and the resolution share this check (`DispatchClaims`), so they cannot disagree.

The call then applies T11 and T12 in one transaction, at one time read from the clock. The version advances by two, the attempt ends as `OUTCOME_UNKNOWN` (so the contact hold of §3 applies), and the message ends `FAILED`. The provider is not called, nothing is sent again, and the former member's access does not change. If any write fails, both steps roll back and the claim stays.

Any other claim is refused with `INVALID_TRANSITION` and nothing is written. The log names the reason with ids only: `NO_OPEN_CLAIM`, `CLAIM_TOO_RECENT` or `SENDER_STILL_AUTHORIZED`. A claim whose member may still send is always left to recovery, so while recovery is disabled such a claim stays open.

**Concurrency.** Two processors, or a processor and a late inline outcome, may select the same claim. Whichever takes the locks second sees the claim already completed and does nothing, so exactly one transition is recorded. A resolution takes the same locks and carries the message version its caller read: if recovery or another resolution completes the claim first, it is refused with `STALE_VERSION`, and if it goes first, recovery finds the claim completed (amended 2026-12-15, #550). Startup enforces `claim-timeout` ≥ `send-timeout` + 1m (10s by default; the default `claim-timeout` is 10m). A shorter timeout would let recovery record an unknown outcome while the inline call is still running; the inline record then fails with `INVALID_TRANSITION` and the message stays `SENDING` with an unknown outcome. That is safe, but it is a worse result.

Recurring candidate generation remains Phase 4.

### 6. Attribution and context

The send runs in the member's own request context (ADR 0024 §4). Every audit row of the send is attributed to that member, who authorized it, including the system-driven T8 to T11 rows; `ck_audit_attribution` needs no change. The provider adapter reads that same context. No new trusted context type is introduced in this PR. The recovery processor reuses the authorizing member's identity as described in §5, instead of the membership-less worker context ADR 0024 §4 reserves for Phase 4.

One case differs (amended 2026-12-15, #550): when an owner or admin settles the claim of a member who may no longer send, both audit rows, `MESSAGE_SEND_OUTCOME_UNKNOWN` and `MESSAGE_SEND_RESOLVED`, are attributed to the person who settled it. The attempt row still names the member who sent.

## Consequences

- **Race semantics.** A kill switch, disable, consent revocation or membership change that commits before the claim transaction locks the customer prevents the send. One that commits after the claim cannot retract a call already in flight. It only stops later attempts. The same holds for a provider-side change after acceptance.
- **Not exactly-once delivery.** Application duplicate suppression guarantees at most one provider call per message attempt and no automatic resend. It is not proof of external exactly-once delivery: a call that timed out may still have been delivered, which is why the outcome stays unknown instead of being retried, and why that attempt holds the customer for one contact interval (§3, amended 2026-12-10, #549).
- **Synchronous latency.** The operator's request waits for one provider call, bounded by the adapter deadline (ADR 0027).
- `OutboundMessageTestDriver` remains for tests that need to reach specific states. Production sends go only through `OutboundDispatchService`.
