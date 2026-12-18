# Runbook: abuse and rate limits

Someone, or something, pushes a part of Dokene harder than it should: too many sends, too many refused requests, too many workspaces, a flood of webhooks, a burst of AI calls. Each of these runs into a limit that already contains it. This runbook tells you which limit answered, how to tell abuse from normal use that outgrew a limit, and what little there is to do by hand.

The design is in [ADR 0041](../adr/0041-shared-admission-budget.md) (send and candidate budget), [ADR 0032](../adr/0032-bounded-authorization-denial-audit.md) (denial audit), [ADR 0033](../adr/0033-stated-workspace-provisioning-policy.md) (workspaces), [ADR 0030](../adr/0030-verified-webhook-inbox-and-delivery-reconciliation.md) (webhooks) and [ADR 0035](../adr/0035-per-tenant-monthly-ai-token-budget.md) (AI tokens). Shared rules, roles and escalation are in [the index](README.md).

## The limits, and what each one answers

| What is limited | Default | What the caller sees | Setting |
| --- | --- | --- | --- |
| Sends per tenant per minute | 30 | `429 RATE_LIMITED`, `Retry-After` | `DOKENE_MESSAGING_SEND_RATE_PER_TENANT_PER_MINUTE` |
| Sends per tenant per rolling day | 500 | same | `DOKENE_ADMISSION_SEND_TENANT_PER_DAY` |
| Sends of all tenants per minute | 120 | same | `DOKENE_ADMISSION_SEND_GLOBAL_PER_MINUTE` |
| One tenant's share of the global minute | 25 percent, so 30 | same | `DOKENE_ADMISSION_SEND_TENANT_SHARE_PERCENT` |
| Pause after Meta throttled a tenant | 60 seconds | same | `DOKENE_ADMISSION_SEND_THROTTLE_PAUSE` |
| Follow up candidates per tenant per day | 200, and off unless `DOKENE_ADMISSION_CANDIDATES_ENABLED` is true | nothing, the scheduler records fewer | `DOKENE_ADMISSION_CANDIDATES_TENANT_PER_DAY` |
| Budget state that cannot be read | lock wait of 1 second | `429 RATE_LIMITED`: the budget answers no when it cannot count | `DOKENE_ADMISSION_LOCK_TIMEOUT` |
| Audit rows for refused access, per key and per identity | 10 and 60 per 15 minutes | the refusal itself is unchanged, only the audit rows are summarized | `dokene.audit.denial-limit.*` |
| Workspaces one identity may create | 3 | `403 WORKSPACE_QUOTA_EXCEEDED` | `DOKENE_PROVISIONING_MAX_WORKSPACES_PER_IDENTITY` |
| Webhook requests handled at once | 8, each up to 4 MiB | `503`, `Retry-After: 5`, before the body is read | `DOKENE_INTEGRATION_WHATSAPP_WEBHOOK_MAX_CONCURRENT_REQUESTS`, `…_MAX_BODY_BYTES` |
| AI calls per minute | 60 per tenant, 20 per member | `429`, `Retry-After`, empty body | `DOKENE_AI_RATE_LIMIT_*` |
| AI tokens per tenant per month | 2,000,000 | `AI_UNAVAILABLE` with `TOKEN_BUDGET_EXHAUSTED`, not retryable | `DOKENE_AI_TOKEN_BUDGET_MONTHLY_TOKENS` |
| Template refresh, ownership proof, phone mapping rejections | 30 and 20, 30 and 20, 10 and 5 per tenant and member per 15 minutes | `429` | see `application.yml` |
| Operations summary reads | 30 per member, 600 per tenant per minute | `429`, `Retry-After`, empty body | `DOKENE_OPERATIONS_SUMMARY_*` |

The tenant is never told which send limit refused it: every one answers the same `429 RATE_LIMITED`. The reason is in the log only.

The local compose stack raises the workspace limit to 1000 and allows everyone to create workspaces. That is for development. A real deployment must not copy those values.

## Detection

Nothing alerts on abuse today, and none of these limits appears in the operations summary. Detection is the log and reports from members who get a `429`.

**Log lines**

- `Admission denied; kind=…, reason=…, cause=…, suppressed=…`. At most one line per 10 seconds for each kind and reason, with `suppressed` counting the rest. The `reason` is one of `TENANT_MINUTE`, `TENANT_SHARE`, `TENANT_DAY`, `GLOBAL_MINUTE`, `TENANT_PAUSED`, `SWITCH_OFF`, `CANDIDATE_DAY`, `STATE_UNAVAILABLE`.
- `Admission throttle signal not recorded`. Meta throttled a tenant and the pause could not be written.
- `Authorization denial rows suppressed for this window`, at WARN. One identity or key was refused more often than the audit keeps row by row.
- `Denial audit tracker is full…`, at ERROR. More distinct keys than the tracker holds (50,000). Something is spraying refused requests from many identities.
- The edge access log (`docker compose logs frontend`) for request floods that the gateway refuses before the backend sees them. The gateway allows 16 requests in progress and 8 per client.

**Audit trail**

These rows are written, but nobody can read them in an incident today, see [the index](README.md). They are listed so that a later review knows what exists. During the incident, the log lines above are the evidence.

- `AUTHORIZATION_DENIED` rows, and `AUTHORIZATION_DENIALS_SUPPRESSED` rows with a `suppressed_count`: who was refused what, and how often.
- `AI_INVOCATION_OUTCOME` rows for AI calls that hit the token budget.
- Budget refusals of sends write no audit row. Only the log has them.

**Meters**. The [scrape](README.md#meters-and-alerts) exports only `dokene.operations.summary.refusals`; nothing can read the others today: `dokene.admission.decisions{kind,outcome,reason}`, `dokene.admission.store.failures{operation}`, `dokene.audit.denials.suppressed{reason,cause}`, `dokene.audit.denials.summaries{result}`, `dokene.audit.denials.tracked.keys`, `dokene.provisioning.refused{reason}`, `dokene.webhook.overloaded`, `dokene.webhook.rejected{reason}`, `dokene.webhook.dropped{reason}`, `dokene.ai.gate.rejections{operation,reason}`, `dokene.ai.tokens`.

## Abuse, or a limit that is too small?

| Sign | Reads as |
| --- | --- |
| One tenant hits `TENANT_MINUTE` or `TENANT_DAY` during a campaign its owner can explain | Normal use at the limit. Not an incident. Raise the limit only as a planned change |
| `GLOBAL_MINUTE` while no single tenant is at its own limit | The platform outgrew the global cap. Planned change |
| `TENANT_PAUSED` | Meta throttled that tenant. See [provider outage](provider-outage.md). Code 131056, the limit for one sender and recipient pair, starts no pause (issue #497) |
| `STATE_UNAVAILABLE` | Not abuse. The budget tables could not be read or locked. Database problem |
| Many `AUTHORIZATION_DENIED` rows for one identity across resources it has no business with | Probing. Abuse |
| `Denial audit tracker is full` | Refused requests from very many identities. Abuse, or a broken client in a loop |
| One identity at the workspace quota within minutes of signing up | Abuse, or a script |
| Webhook `503` answers with signature rejections | Someone other than Meta is posting to the webhook route |
| Webhook `503` answers with valid signatures | Meta is delivering a burst. It retries. Not abuse |
| A tenant's AI tokens gone in days, with calls from one member | A script driving the assistant, or a compromised session |

## Roles

Normal use at a limit is not an incident. Abuse is a SEV2 while the limits hold. It is a SEV1 when the abuse came from inside a tenant with a valid session and could have sent messages, or when any tenant's data may have been read by someone who should not have.

## Containment

The limits contain by themselves. Add to them only as far as the case needs.

1. **Do not raise a limit to make a `429` go away** during an incident. Every limit here is read at startup, and a change needs a restart of every instance. While instances restart one by one, the loosest value in effect wins.
2. **A member or session is the source.** The tenant's owner removes the member or lowers the role. Submit, approve, reject, cancel and send each read the membership again as it is at that moment, so none of those can happen after the change. For a session that may be stolen, the identity provider's own session revocation applies.
3. **A tenant is the source, and sends are the risk.** Turn that tenant's switch off, or the global switch if no maintainer holds a role there: [kill switch](kill-switch.md).
4. **A network address is the source.** Block it at the gateway or in front of it. The application has no block list.
5. **A webhook flood with bad signatures.** The route already refuses each one, and overload is refused before a byte is read. Block the source in front of the gateway. Do not turn the webhook inbox off: real delivery reports would stop being applied.
6. **An AI token budget is spent.** The assistant stops for that tenant until the next UTC month. That is the containment. Nothing else stops, and no message depends on the assistant.

There is no way to clear a tenant's send pause, no API and no screen. It ends by time, and a new throttle signal moves the end, it never stacks. Do not write to the pause table.

## Escalation

- The other maintainer: the same day, at once for a SEV1.
- The tenant's owner when the source is inside their tenant: which member, what was seen (counts and times), and what you ask of them.
- When data may have been read across tenants, this is a security incident. Sending goes off first, both maintainers are in, and the threat model and security invariants in `docs/security/` are the reference for what should have held.

## Recovery

1. **Confirm the source stopped**: the `Admission denied` and `suppressed` lines end, and the `suppressed` counters stop growing.
2. **Counters clear by themselves.** The minute and day send budgets are rolling windows. The denial audit window is 15 minutes. A workspace quota does not clear: workspaces created by abuse are removed by a decision of the maintainers.
3. **An AI token counter** only ever goes up inside the application: no member can see or change it, there is no API for it, and a trigger refuses any decrease by the runtime role. It starts again with the next UTC month. Lowering one before the month ends would be a database write under the migration role, which rule 2 of [the index](README.md) forbids in an incident. If a tenant must have the assistant back sooner, the planned way is to raise `DOKENE_AI_TOKEN_BUDGET_MONTHLY_TOKENS`, which applies to every tenant and needs a restart. Compare with the provider's own usage report first.
4. **Changing a limit for good** is a planned change after the incident, not part of it: change the setting, restart every instance, and remember that a per day value below the per minute value stops startup.
5. **Review what the source could reach.** For abuse from inside a tenant: the backend log for the incident window, and the tenant's message list for sends that member should not have made. The member's audit rows exist but cannot be read today. A send that should not have happened is a SEV1 and the tenant's owner decides what the customer is told.

## Evidence

In addition to [the shared record](README.md):

| Item | Value |
| --- | --- |
| Which limit answered | reason from the log, and how often (`suppressed` counts) |
| Source | tenant id, membership id or network address, never a name or phone number |
| Abuse or normal use, and why you think so | |
| Log lines and messages reviewed | which lines, counts, time window |
| Containment taken | what, who, time, and its proof |
| Any setting changed | old value, new value, restart time of each instance |
| AI token budget | tenant id, tokens spent against the limit, and the provider usage it was compared with |
| What the source reached | sends made, data read, or nothing |
