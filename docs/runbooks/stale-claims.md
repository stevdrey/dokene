# Runbook: stale claims

A claim is a short hold that one process takes on a piece of work so no other process does it at the same time. A claim goes stale when its holder is gone: the instance crashed, was killed, hung, or lost the database. Dokene has two kinds of claim, and they recover differently.

| Claim | Held on | Freed by | Design |
| --- | --- | --- | --- |
| Follow up work claim | A row of `follow_up_work_items` in state `CLAIMED` | Its lease running out (2 minutes by default), then the next claim takes it over | [ADR 0037](../adr/0037-durable-multi-instance-follow-up-work-claiming.md), [ADR 0039](../adr/0039-bounded-follow-up-retries-and-explicit-recovery.md) |
| Dispatch claim | A send attempt in outcome `STARTED`, its message in `SENDING` | Dispatch recovery, once the claim is older than the claim timeout (10 minutes by default) | [ADR 0028](../adr/0028-manual-dispatch-claim-and-last-moment-send-gate.md) |

Shared rules, roles and escalation are in [the index](README.md).

The one rule of this runbook: **a stale claim is never freed by hand in the database.** Both kinds free themselves on a timer, with one exception: the dispatch claim of a member who may no longer send, which an owner or admin settles with the resolution call (see [The sender may no longer send](#the-sender-may-no-longer-send)). What a human does otherwise is settle what the timer leaves behind, and for a dispatch claim that is always an [uncertain send](uncertain-sends.md).

## Detection

**Follow up work claims**

- Operations summary, section `backlog`, field `expiredClaims`: claimed work whose lease already ran out. The "Operación" tab says "…quedaron con una reserva vencida; el sistema puede volver a tomarlos". A count above zero that returns to zero within a few scheduler ticks is normal recovery. A count that stays means nothing is claiming, see [backlog growth](backlog-growth.md).
- Field `claimed` that never falls while `lastRun.state` is `STALE`: the holder is probably gone and the leases have not run out yet, or the scheduler is not running to take them over.
- Log: `Follow-up scheduler tick still running at shutdown; leaving its claims to lease expiry` when an instance was stopped mid tick. `Stale follow-up work claim rejected; … action=…` when a holder that lost its claim came back and tried to finish: the fence worked, nothing to do.
- Meter, exported where the [scrape is on](README.md#meters-and-alerts), with no alert of its own: `dokene.followup.backlog.items{state=EXPIRED_CLAIM}`.

**Dispatch claims**

- A message that stays in `SENDING`: `GET /api/messages?status=SENDING` (any role that can read messages). A send normally leaves `SENDING` within the send timeout of 10 seconds.
- Log: `Dispatch recovery run; expired=…, recovered=…` each time recovery found expired claims. `Expired claim recorded as unknown outcome` for each one it settled.
- Log lines that mean a claim was kept and will be tried again on the next run: `Expired claim not recovered; claim kept`, `Expired claim kept; authorizing membership no longer allows sending`, `Dispatch recovery run failed`.
- Log, at ERROR: `Send outcome not recorded; sending halted for the message`. The provider was called but the result could not be written. The claim stays until recovery turns it into an unknown outcome.
- There is no meter and no summary field for stale dispatch claims. That is a gap, recorded in [the tabletop record](../verification/issue-468-incident-tabletop.md).

## Roles

A stale claim with nothing else wrong is a SEV2, and one maintainer may hold both roles. A stale dispatch claim always ends as an uncertain send, where the decider decides the resolution.

Tenant roles: any role reads the summary and the lists. Follow up recovery needs `OWNER`, `ADMIN` or `OPERATOR`. Resolving a message needs `OWNER` or `ADMIN`.

## Containment

Nothing needs to be stopped: a stale claim blocks its own work and nothing else.

- Do not restart instances to "release" claims. A restart releases nothing, the timers do.
- Do not turn dispatch recovery off (`DOKENE_MESSAGING_RECOVERY_ENABLED`, on by default). Without it the stale dispatch claim of a member who may still send stays `STARTED`, and its message cannot be settled until recovery is on again. Only the claim of a member who may no longer send can be settled without it.
- Do not shorten the claim timeout during an incident. Startup fails unless it is at least the send timeout plus 1 minute, and a timeout close to that floor could declare a live send stale.
- If the holder died because the whole instance is unhealthy, fix that first. Recovery needs a running backend and a reachable database.

## Escalation

Tell the other maintainer the same day. It becomes a SEV1 when a stale dispatch claim belongs to a send that may have reached a customer and someone has since sent, or tried to send, the same message again.

## Recovery

### Follow up work claims

1. **Wait for the lease.** Once `lease_expires_at` has passed, the next claim takes the item over and the takeover uses up one attempt. With the scheduler on, that happens on a following tick. With the scheduler off nothing claims, and the item waits. That is safe.
2. **Read what the takeover left.** An item that expired on its last attempt ends `EXHAUSTED` with `lastFailure` `LEASE_EXPIRED`. An item whose dead holder had already begun its outside effect ends `EXHAUSTED` with `OUTCOME_UNKNOWN`, without a retry. Both show `outcomeUnknown` true in `GET /api/follow-up-work/recovery` and both keep the customer's slot, so no newer work is created for that customer until someone resolves them. In Phase 4 the work handler has no outside effect, so `OUTCOME_UNKNOWN` is not expected yet. If you see one, treat it as real.
3. **Check, then resolve.** For each such item, check whether a message went out for that customer: the customer's message list first, then the provider's records. Then `POST /api/follow-up-work/recovery/{candidateId}` with body `{"action":"RESOLVE"}` and header `If-Match: "<recoveryCount>"`. `RESOLVE` is the only recovery for an unknown outcome. It never sends, replays or touches a message. `REQUEUE` on such an item is refused with `409 OUTCOME_UNKNOWN`.
4. If the check found a message in `SENDING`, continue in [uncertain sends](uncertain-sends.md).

### Dispatch claims

1. **Wait for dispatch recovery.** It runs every minute on one instance at a time, and turns each `STARTED` claim older than the claim timeout into an unknown outcome. It never calls the provider and never sends.
2. **If the claim is kept**, read which log line says so:
   - `claim kept` or `run failed`: recovery could not write, most often because the database or the audit trail was unavailable. It tries again every minute. Fix the outage.
   - `authorizing membership no longer allows sending`: the member who sent was removed or lost the role. Recovery keeps this claim on every run, so an owner or admin of the tenant settles it, see [the next section](#the-sender-may-no-longer-send). Do not give the former member access back for this.
   - `message or customer not readable in the tenant`: the same, escalate.
3. **Settle the unknown outcome** with [uncertain sends](uncertain-sends.md). After recovery the message is still `SENDING`, now with `outcomeUnknown` true.

#### The sender may no longer send

One resolution call records the unknown outcome and then marks the message as failed, under the name of the person who makes it. It sends nothing and does not change the former member's access ([ADR 0028](../adr/0028-manual-dispatch-claim-and-last-moment-send-gate.md) §5).

1. **Check the provider's records first**, as in step 2 of [uncertain sends](uncertain-sends.md#2-check-the-providers-records). Do not skip this: the call works without it, and if the original result still arrives after the claim is settled, it is refused and any provider id in it is lost.
2. **Check the age.** `GET /api/messages/{messageId}`: the time the send started is `startedAt` of the entry in `attempts` whose `outcome` is `STARTED`. It must be older than the claim timeout, and never less than the send timeout plus 1 minute. The settings are `DOKENE_MESSAGING_RECOVERY_CLAIM_TIMEOUT` (default 10 minutes) and `DOKENE_MESSAGING_SEND_TIMEOUT` (default 10 seconds) in the backend's environment. A setting that is not there has its default.
3. **Resolve**, as an `OWNER` or `ADMIN` of the tenant, exactly as in step 3 of [uncertain sends](uncertain-sends.md#3-resolve-as-failed). The message moves to `FAILED` and its version goes up by 2. The log says `Stale claim settled for a sender who may no longer send; messageId=…`.
4. The customer is still held for one contact interval from the time the send started. What they get next is step 4 of [uncertain sends](uncertain-sends.md).

With recovery on, the log line `Expired claim kept; authorizing membership no longer allows sending` tells you that the sender may no longer send. With recovery off there is no such line, and the call itself is the test.

If the call is refused:

| Answer | Log line `Resolution refused; claim not eligible; … reason=` | What to do |
| --- | --- | --- |
| `409 INVALID_TRANSITION` | `CLAIM_TOO_RECENT` | The send may still be running. Wait until the claim is old enough, then repeat the call |
| `409 INVALID_TRANSITION` | `SENDER_STILL_AUTHORIZED` | The sender may send, so recovery settles this claim. Check that recovery is on and wait for its next run |
| `409 INVALID_TRANSITION` | `NO_OPEN_CLAIM` | The message is `SENDING` without a claim, which should not happen. Escalate to the other maintainer, and do not touch the row |
| `409 INVALID_TRANSITION` | no such line | The message is no longer `SENDING`. Read it again |
| `409 STALE_VERSION` | none | Recovery or another person settled the claim first. Read the message again |
| `503` | none | The database or the audit trail is unavailable. Nothing was written. Fix the outage, then repeat the call |

A refused call records nothing, so you can repeat it with the same `Idempotency-Key`, as long as the version and the body stay the same.

## Evidence

In addition to [the shared record](README.md):

| Item | Value |
| --- | --- |
| Which holder went away, when and why | instance or worker label, time |
| `expiredClaims` and `claimed` | at the start and after the leases ran out |
| Each exhausted item | `candidateId`, `lastFailure`, what the message check found, action, who, time |
| Each stale dispatch claim | `messageId`, time claimed, time recovery recorded it, or the log line that says it was kept and who settled it, when |
| Settings in effect | lease duration, claim timeout, whether recovery was on |
