# Runbook: kill switch use

How to stop outbound WhatsApp sending, for one tenant or for everyone, and how to turn it back on. The design is in [ADR 0028](../adr/0028-manual-dispatch-claim-and-last-moment-send-gate.md) and spec 0008. The reference text for the two switches is in [the wiki](../wiki/Messaging-and-Integrations.md), under "Disabling and re enabling outbound sending". Shared rules, roles and escalation are in [the index](README.md).

Stopping is safe and either maintainer may do it alone. A refused message stays `APPROVED` with no attempt, so nothing is lost by stopping. Turning sending back on is the decider's call.

## The switches

| Switch | Where it lives | Stops | Takes effect | Who can flip it |
| --- | --- | --- | --- | --- |
| Tenant switch | `outbound_enabled` on the tenant's WhatsApp integration | Sends of one tenant | On the next request | An `OWNER` or `ADMIN` of that tenant, through the API |
| Global switch | `DOKENE_MESSAGING_OUTBOUND_ENABLED` | Sends of every tenant | On the next backend start | Whoever operates the deployment |

Both are off unless someone turned them on. The gate checks the global switch, then the tenant switch, then the integration, and stops at the first that refuses. All three answer `409`: `OUTBOUND_DISABLED_GLOBALLY`, `OUTBOUND_DISABLED_FOR_TENANT`, `INTEGRATION_DISABLED`. A kill switch wins over the rate limits and over the provider health gate: both of those are checked later.

Nothing inside the application can turn the global switch on: no route, no tenant setting, no header.

**What a switch does not do.**

- It does not recall a provider call already in flight. A flip that commits after a send was claimed stops later sends only. Check for uncertain sends after every flip, see below.
- It does not touch inbound webhooks. Delivery reports for messages already sent are still recorded.
- It does not stop the follow up scheduler. In Phase 4 the scheduler sends nothing. Its own switches are in [backlog growth](backlog-growth.md).
- It does not stop the AI assistant, which never sends to a customer.

## Detection: when to reach for it

There is no alert that says "use the kill switch". It is the first move whenever sending itself is the danger:

- A customer received, or may receive, a wrong or repeated message.
- Messages go to the wrong recipients, or with the wrong content.
- Uncertain sends keep appearing ([uncertain sends](uncertain-sends.md)).
- Meta accepts messages wrongly or a credential may be exposed.
- A restore is about to start or has just finished ([restore incident](restore-incident.md)).
- Tenant data may be visible to another tenant.

If you are asking yourself whether to flip it, flip it. That is a SEV1 by definition.

## Roles

Either maintainer flips a switch off alone and tells the other at once. The decider decides when it goes back on, and the executor confirms each step by reading it back.

The tenant switch needs `OWNER` or `ADMIN` of that tenant (`INTEGRATION_MANAGE`). If no maintainer holds that role there, use the global switch, which needs no tenant role, and tell the tenant's owner.

## Containment: turning sending off

### One tenant

The application shows the switch as a badge only. There is no toggle on the screen, so the flip is an API call in the member's session.

1. `GET /api/integrations/whatsapp` and take the `ETag`.
2. `PUT /api/integrations/whatsapp/outbound` with header `If-Match: "<version>"` and body `{"enabled":false}`.
3. Confirm: `GET` again shows `outboundEnabled` false and a new `ETag`. Record the `ETag` before and after, with the time. That is the proof you can collect. The flip also writes one `OUTBOUND_KILL_SWITCH_CHANGED` audit row attributed to the member (a flip to the value it already had writes none), but nobody can read the audit trail today, see [the index](README.md), and the tenant switch writes no log line.

A `409 STALE_VERSION` means the integration changed since the `GET`. Read it again and repeat.

### Everyone

1. Set `DOKENE_MESSAGING_OUTBOUND_ENABLED=false` in the env file. This is one of the few settings `compose.yaml` passes to the backend, so the env file is enough.
2. Restart every backend instance: `./scripts/dev-env.sh restart-backend`. If the deployment runs with an extra compose file, restart the way [the index](README.md#changing-a-deployment-setting) describes, or the script drops that file's settings.
3. Confirm in the startup log of each instance exactly one line: `Outbound messaging global switch enabled=false`.

The global switch only takes effect when an instance restarts. Until every instance has restarted, an instance that has not can still send. When seconds matter and you hold the tenant role, flip the tenant switch first, since it acts on the next request, and then restart with the global switch off.

A value that is not a boolean stops startup with an error that names the property. If the backend does not come up after the change, read the log before anything else.

### After any flip

- Look for sends that were already in flight: `GET /api/messages?status=SENDING` in each affected tenant. Each one is settled with [uncertain sends](uncertain-sends.md) or, if its claim is still open, [stale claims](stale-claims.md).
- If a send is refused with `500` and nothing was sent, the tenant's integration row could not be read. That is the gate failing closed. Treat the database as the suspect.

## Escalation

- The other maintainer, at once.
- The owner of each tenant whose sending was stopped: that it was stopped, why in one sentence, that approved messages are kept and nothing needs to be approved again, and that they will be told before it goes back on.
- If a credential may be exposed: the tenant's owner rotates the Meta token and the app secret. Record that it happened, never the value.

## Recovery: turning sending back on

The decider goes through this list first. Sending stays off until every line is true.

- The cause is understood and fixed, or it is certain that it cannot recur with sending on.
- No message is in `SENDING` in any affected tenant, or each one is recorded as an open item with an owner.
- If the provider health reads `UNAVAILABLE`: Meta reports recovery, and the decider has approved the one recovery send described below. The state cannot change while sending is off, so do not wait for it.
- After a restore: the reconcile items are settled, as the [backup and restore runbook](backup-and-restore.md) says.
- The tenant's owner was told.

Then, in this order:

1. **Global switch**, if it was turned off: `DOKENE_MESSAGING_OUTBOUND_ENABLED=true`, restart every instance, confirm `Outbound messaging global switch enabled=true` in each startup log.
2. **Tenant switch**, one tenant at a time: `GET` for the `ETag`, then `PUT /api/integrations/whatsapp/outbound` with `{"enabled":true}`, then confirm by `GET` and the new `ETag`, as when turning it off. A tenant whose switch was off before the incident stays off.
3. **Watch the first send** of each tenant end as `SENT`, or a delivery report arrive, before calling the incident over.

**When the provider health reads `UNAVAILABLE`.** Only a send can move that state: the next send after the cool down carries the probe ([provider outage](provider-outage.md)). The switches are checked before the health gate, and the probe does not run for a tenant whose switch is off. So while sending is off, nothing changes the state, however long Meta has been fine. The way back is one controlled attempt:

1. Check Meta's status page. The cool down is 5 minutes at most, so it is over by the time you get here.
2. Turn sending on for as few tenants as you can, one if possible.
3. Ask one member to send one approved message that is due anyway. That send carries the probe.
4. Read `providerHealth` in the operations summary. `DEGRADED` or `HEALTHY` means the probe passed and the message went on to Meta: go on with the other tenants. A `503` means the probe failed, nothing was sent and the state is still `UNAVAILABLE`: the decider chooses between waiting for the `Retry-After` and turning sending off again.

A send that passes the probe against a provider that is only half recovered can still end uncertain. Check that one message before the next tenant.

Messages that were refused while the switch was off are still `APPROVED`. Members send them in the normal way. Nothing is sent automatically when a switch goes on.

Turning the global switch on restarts the backend, so the gateway answers `502` for a few seconds. Meta retries a callback that fails.

## Evidence

In addition to [the shared record](README.md):

| Item | Value |
| --- | --- |
| Why sending was stopped | one sentence |
| Which switch, for which tenants | tenant ids |
| Time off, and who | with the `GET` answer and the `ETag` before and after for a tenant switch, or the startup log line of each instance for the global switch |
| Messages in `SENDING` right after the flip | `messageId` each, and how each was settled |
| The decider's list before turning on | each line, true or the open item |
| Time on, and who | same proof as for off |
| First send after | `messageId` and its final status |
| Tenant owners told | at off and at on, with times |
