# Runbook: uncertain sends

An uncertain send is a WhatsApp message that Dokene handed to Meta, or tried to, without learning what happened. The customer may have received it or not. The design is in [ADR 0028](../adr/0028-manual-dispatch-claim-and-last-moment-send-gate.md) (the claim and the unknown outcome), [ADR 0027](../adr/0027-meta-whatsapp-send-adapter.md) (the adapter) and [ADR 0030](../adr/0030-verified-webhook-inbox-and-delivery-reconciliation.md) (delivery reports). Shared rules, roles and escalation are in [the index](README.md).

The rule of this runbook, from the security invariants: **an uncertain send is never retried.** Nothing in the application sends it again, and no person does either. It ends in one of two ways only: a delivery report from Meta says what happened, or a member resolves it as failed after checking the provider's records. A person can never declare it sent.

## How a send becomes uncertain

- The provider call ran past the dispatch deadline (`DOKENE_MESSAGING_SEND_TIMEOUT`, 10 seconds).
- The provider call raised an error, or Meta answered with a 5xx, a redirect or a status nobody expects.
- Meta answered 2xx without a usable message id.
- The process died between the claim and the answer. Dispatch recovery records the unknown outcome once the claim is older than the claim timeout (10 minutes), see [stale claims](stale-claims.md).

In every case the message stays in status `SENDING` with `outcomeUnknown` true, its attempt ends as `OUTCOME_UNKNOWN`, the timeline gets a `SEND_OUTCOME_UNKNOWN` event and the audit trail a `MESSAGE_SEND_OUTCOME_UNKNOWN` row. If Meta returned a message id before things went wrong, it is kept. That detail decides how the send can be settled, see recovery.

## Detection

- **The message list.** `GET /api/messages?status=SENDING` (any role that can read messages). A message that is `SENDING` with `outcomeUnknown` true is an uncertain send. The message detail in the application says "El proveedor no confirmó el envío. Un administrador debe resolverlo."
- **Log lines.**
  - `Provider send missed the dispatch deadline; outcome unknown`
  - `Provider send raised; outcome unknown`
  - `Send outcome recorded; … outcome=…, status=…`
  - `Expired claim recorded as unknown outcome`, from dispatch recovery
  - `Send outcome not recorded; sending halted for the message`, at ERROR: the call happened and its result could not be written
- **Not available.** No meter counts uncertain sends and the operations summary does not show them. Nobody is told when one appears: someone has to look at the list. These are gaps, recorded in [the tabletop record](../verification/issue-468-incident-tabletop.md). Until they are closed, check the `SENDING` list of every tenant after any provider outage, any backend crash and any restore.
- **Several at once** usually means a provider outage: go to [provider outage](provider-outage.md) as well.

## Roles

The decider decides each resolution, after hearing what the provider's records show. The executor does the checks and runs the steps.

Tenant roles: reading messages needs any role with message access. Resolving needs `OWNER` or `ADMIN` of that tenant (`INTEGRATION_MANAGE`). The application has no button for it, so the resolution is an API call made in that member's session.

## Severity

One uncertain send, noticed and left alone, is a SEV2. It is a SEV1 when anyone sent or tried to send the same content to the same customer again, when there are many across tenants, or when they follow a restore.

## Containment

1. **Leave the message alone.** Do not cancel it, do not create a new message with the same content for the same customer, and tell the tenant's members not to. A new message is a new send: the customer could get it twice.
2. The application already holds the line: an unknown outcome is kept and can be sent neither automatically nor by a member, and the uncertain attempt itself holds the customer: for one contact interval (24 hours by default) counted from the time of the attempt, a send of any new message to that customer is refused with `409 CONTACT_FREQUENCY_EXCEEDED` ([ADR 0028](../adr/0028-manual-dispatch-claim-and-last-moment-send-gate.md) §3). That holds whatever settles the message later.
3. If uncertain sends keep appearing, stop sending for that tenant, or for everyone, with the [kill switch](kill-switch.md). A switch does not recall a call already in flight. It stops the next ones.
4. Keep dispatch recovery and the webhook inbox on. Both are needed to settle what is open.

## Escalation

- Tell the other maintainer: at once for a SEV1, the same day for a SEV2.
- Tell the tenant's owner about each uncertain send of theirs: which message (by id and time), that the customer may or may not have received it, and that it must not be sent again until it is settled.
- If Meta's own records are needed and the tenant cannot read them, the tenant's owner asks Meta's business support.

## Recovery

### 1. Wait for a delivery report, when one can match

A delivery report settles an uncertain send by itself, with no human step: `sent`, `delivered`, `read` or `failed` moves the message to `SENT`, `DELIVERED`, `READ` or `FAILED`.

This only works when a provider message id was stored, because a report is matched to a message by that id. Read `providerMessageId` on the message detail:

- **An id is stored** (Meta answered, then something broke). Wait. A report that arrives before its message can be matched is parked and tried again for 15 minutes (`…_WEBHOOK_INBOX_PARK_WINDOW`). Meta retries callbacks for days. Give it at least an hour before going to step 2, longer if the incident included an outage of the webhook route.
- **No id is stored** (timeout, 5xx, crash before the answer). No report can ever match this message. Go to step 2 now.

A report that matches no stored message is dropped as unmatched after the park window. The log says `Webhook event unmatched after the park window; eventId=…, tenantId=…`, and the meter `dokene.webhook.dropped{reason=UNMATCHED_MESSAGE}` counts it (not readable today). Its provider id is cleared, so it cannot be tied back to a message afterwards. An unmatched report for a tenant that has an uncertain send without an id, at about the same time, is a strong sign that the send did go out.

### 2. Check the provider's records

With the tenant's owner or admin, look at what Meta has for that recipient and time: the conversation in WhatsApp Manager or the tenant's own WhatsApp Business inbox. Record only "found", "not found" or "cannot tell", with the time window checked.

### 3. Resolve as failed

When the decider is satisfied, an `OWNER` or `ADMIN` of the tenant resolves the message:

1. `GET /api/messages/{messageId}` and take the `ETag`, which is the message version.
2. `POST /api/messages/{messageId}/resolutions` with the headers `If-Match: "<version>"` and `Idempotency-Key: <key>`, and body `{"outcome":"FAILED","note":"<what the check found, no personal data>"}`. Both headers are required: without the key the call is refused with `INVALID_INPUT`. Choose a new key for this resolution, 1 to 128 characters of letters, digits, `.`, `_`, `:` or `-` (the incident id plus the message id works), and write it in the record. If the call has to be repeated, for example after a timeout, send the same key again so that it cannot resolve twice.
3. The message moves to `FAILED`. Confirm it by reading the message again and by the log line `Unknown send outcome resolved; messageId=…`. The audit trail also gets a `MESSAGE_SEND_RESOLVED` row, which nobody can read today, see [the index](README.md).

`FAILED` is the only outcome a person can declare. That is true even when the check in step 2 found that the customer did receive the message: resolve as failed and say so in the note. The status then means "Dokene never got a confirmation", not "the customer got nothing".

A `409 INVALID_TRANSITION` means the message is not an uncertain send right now: either a delivery report settled it in the meantime (read it again), or its claim is still `STARTED` and not ready to settle: it is too recent, or the member who sent may still send, so dispatch recovery records the outcome. The log line `Resolution refused; claim not eligible` gives the reason. For a claim whose sender may no longer send, this same call works once the claim is old enough ([stale claims](stale-claims.md#the-sender-may-no-longer-send)).

### 4. Decide what the customer gets next

Resolving sends nothing. Whether the customer gets a new message is a new decision by the tenant, through the normal submit and approve path:

- The check found the message was received: send nothing more.
- The check found nothing, or could not tell: the tenant may write a new message, and the application enforces the wait. A new message can be submitted and approved, but its send is refused with `409 CONTACT_FREQUENCY_EXCEEDED` until one contact interval has passed since the uncertain attempt. Resolving as failed does not shorten the hold, and neither does a delivery report. The refused message stays `APPROVED` and keeps the customer's one open slot until it is sent after the hold or cancelled.
- The hold ends at the time of the uncertain attempt plus the contact interval (`DOKENE_MESSAGING_MIN_CONTACT_INTERVAL`, 24 hours by default). The time of the attempt is `startedAt` of the attempt with outcome `OUTCOME_UNKNOWN`, under `attempts` in `GET /api/messages/{messageId}`. Nobody can lift the hold early. Tell the tenant's owner when it ends, and write it in the record. The refusal does not say whether a sent message or an uncertain attempt caused it: read the customer's message list to tell.

### 5. Follow up work that was waiting on the send

If exhausted follow up work with an unknown outcome exists for the same customer, resolve it too, see [stale claims](stale-claims.md). It holds the customer's slot until then.

## Evidence

In addition to [the shared record](README.md):

| Item | Value |
| --- | --- |
| Each uncertain send | `messageId`, tenant id, time of the attempt, how it became uncertain (log line) |
| Whether a provider message id was stored | yes or no, never the id's recipient |
| Delivery report | arrived and applied, or none after how long |
| Unmatched reports in the window | count and times from the log |
| Provider record check | who checked, time window, "found", "not found" or "cannot tell" |
| When the contact hold ends | time of the uncertain attempt plus the contact interval, and who in the tenant was told |
| Resolution | who resolved, time, the note, the message read again as `FAILED`, the log line |
| What the tenant decided for the customer | nothing more, or a new message with its id |
| Whether anything was sent twice | yes or no, and how you know |
