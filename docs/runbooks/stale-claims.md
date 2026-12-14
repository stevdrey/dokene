# Runbook: stale claims

A claim is a short hold that one process takes on a piece of work so no other process does it at the same time. A claim goes stale when its holder is gone: the instance crashed, was killed, hung, or lost the database. Dokene has two kinds of claim, and they recover differently.

| Claim | Held on | Freed by | Design |
| --- | --- | --- | --- |
| Follow up work claim | A row of `follow_up_work_items` in state `CLAIMED` | Its lease running out (2 minutes by default), then the next claim takes it over | [ADR 0037](../adr/0037-durable-multi-instance-follow-up-work-claiming.md), [ADR 0039](../adr/0039-bounded-follow-up-retries-and-explicit-recovery.md) |
| Dispatch claim | A send attempt in outcome `STARTED`, its message in `SENDING` | Dispatch recovery, once the claim is older than the claim timeout (10 minutes by default) | [ADR 0028](../adr/0028-manual-dispatch-claim-and-last-moment-send-gate.md) |

Shared rules, roles and escalation are in [the index](README.md).

The one rule of this runbook: **a stale claim is never freed by hand.** Both kinds free themselves on a timer. What a human does is settle what the timer leaves behind, and for a dispatch claim that is always an [uncertain send](uncertain-sends.md).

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
- Do not turn dispatch recovery off (`DOKENE_MESSAGING_RECOVERY_ENABLED`, on by default). Without it a stale dispatch claim stays `STARTED` forever and its message can never be settled.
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
   - `authorizing membership no longer allows sending`: the member who sent was removed or lost the role. The claim stays `STARTED` on purpose, and the message cannot be resolved while it does: a resolution is refused with `INVALID_TRANSITION` until the outcome is recorded as unknown. The way through depends on what happened to the membership, and in both cases it must be the same membership, active and with a role that may send, when a recovery run comes by. If the member only lost the role, the tenant's owner gives it back (`PUT /api/memberships/{identityId}/role`) and the next run records the unknown outcome. If the membership was revoked, reactivating it is not enough: `POST /api/memberships/{identityId}/reactivation` puts it back to `INVITED`, and the former member must then accept the invitation again in their own session (`POST /api/tenants/{tenantId}/invitation/acceptance`, [ADR 0031](../adr/0031-membership-invitation-acceptance-and-audited-reactivation.md)). The claim stays kept until they do. Take the access away again once the outcome is recorded. A member who was removed and invited again as a new membership does not count. If the former member cannot or will not accept, or the membership cannot come back, there is no path through the application today, see the gap in [the tabletop record](../verification/issue-468-incident-tabletop.md). Escalate to the other maintainer, and do not touch the row.
   - `message or customer not readable in the tenant`: the same, escalate.
3. **Settle the unknown outcome** with [uncertain sends](uncertain-sends.md). After recovery the message is still `SENDING`, now with `outcomeUnknown` true.

## Evidence

In addition to [the shared record](README.md):

| Item | Value |
| --- | --- |
| Which holder went away, when and why | instance or worker label, time |
| `expiredClaims` and `claimed` | at the start and after the leases ran out |
| Each exhausted item | `candidateId`, `lastFailure`, what the message check found, action, who, time |
| Each stale dispatch claim | `messageId`, time claimed, time recovery recorded it, or the log line that says it was kept |
| Settings in effect | lease duration, claim timeout, whether recovery was on |
