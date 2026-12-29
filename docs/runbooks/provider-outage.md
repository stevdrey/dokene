# Runbook: provider outage

Meta's WhatsApp API stops answering, answers with errors, or throttles. The provider health gate notices and stops sends before they become uncertain. The design is in [ADR 0038](../adr/0038-provider-health-gate.md), with the throttle pause in [ADR 0041](../adr/0041-shared-admission-budget.md). Shared rules, roles and escalation are in [the index](README.md).

The short version: **leave the gate alone and wait.** It closes by itself, it reopens by itself, and while it is closed every refused message stays `APPROVED`, untouched and safe to send later. The work in an outage is settling the sends that went uncertain before the gate closed.

A short section on OpenAI is at the end.

## How the gate works

One health state for Meta WhatsApp, shared by all tenants and all instances.

| What a send saw | Signal |
| --- | --- |
| 2xx, or a 4xx that is not throttling. Meta error code 131056, the pair rate limit, counts here | Success |
| HTTP 429, or Meta error code 4, 80007, 130429 or 131048 | Throttled |
| 3xx, 5xx, a read or connect timeout of the adapter, connection refused, TLS failure | Outage |
| A local cause before any connection, or the dispatch deadline cut the call short | None |

| State | Reached when | Effect on sends | Effect on follow up work |
| --- | --- | --- | --- |
| `HEALTHY` | 2 successes in a row | Allowed | Normal batches |
| `DEGRADED` | A throttled signal, or a passed probe after an outage | Allowed | One item per batch |
| `UNAVAILABLE` | 3 outage signals in a row, with no success between them, within 2 minutes | Refused with `503` during the cool down, then the next send carries a probe | Nothing is claimed |
| `UNKNOWN` | No signal yet (the seeded state), or none for 15 minutes | The next send carries a probe first | One item per batch |

Throttling alone never makes the provider `UNAVAILABLE`.

**Reopening.** There is no timer and no background job. After a cool down (30 seconds at first, doubling up to 5 minutes, reset only by `HEALTHY`), the next send request carries one read only probe: the first page of the tenant's own phone number list. Any 2xx or 4xx answer passes it. A probe that passes moves the state to `DEGRADED` and that same request goes on to send. A probe that fails starts a longer cool down. So the gate only reopens when someone tries to send. On a quiet system it can read `UNAVAILABLE` long after Meta has recovered.

## Detection

- **Operations summary**, section `providerHealth`: `state` and `stateChangedAt`. The "Operación" tab shows "Operativo", "Degradado", "No disponible" or "Desconocido". The cool down, the counters and the last signal time are withheld from the summary on purpose.
- **What members see.** A refused send answers `503` with problem code `PROVIDER_UNAVAILABLE` and a `Retry-After` header. The message stays `APPROVED`, with no attempt row and nothing counted against a budget.
- **Log lines.**
  - `Provider health changed; provider=…, from=…, to=…, event=…`, each change of state
  - `Provider send missed the dispatch deadline; outcome unknown` and `Provider send raised; outcome unknown`, the sends that went uncertain on the way down
  - `Provider health store failed; the send is refused`, the health row could not be read, which is a database problem and not Meta's
  - `Provider health signal not recorded`
  - `Follow-up work deferred while providers are unavailable`
- **Meta's own status page**, to tell a Meta outage from a problem between Dokene and Meta.
- **Alerts**, where the [scrape is on](README.md#meters-and-alerts): `DokeneProviderUnhealthy`, and `DokeneProviderHealthUnknown`, which is normal while nobody sends.
- **Meters**, exported by the same scrape: `dokene.messaging.provider.health.state`, `.signals{kind}`, `.transitions{from,to}`, `.decisions{mode,decision}`, `.refusals{reason}`, `.probes{result}`, `.store.failures{operation}`.

`Retry-After` tells you why a send was refused: the time left in the cool down, the time left on another request's probe, a new cool down after a failed probe, 1 second when the tenant has no usable credential, or 5 seconds when the health row could not be read.

## Roles

A provider outage with the gate holding is a SEV2. One maintainer may hold both roles. It becomes a SEV1 when sends went uncertain in numbers, or when someone proposes to bypass the gate.

Tenant roles: any role reads the summary. Settling uncertain sends needs `OWNER` or `ADMIN` of each tenant.

## Containment

1. **Keep the gate in `enforce`**, which is the default. It is doing the containing.
2. **Do not ask members to keep trying.** Each try during the cool down is refused at once and harms nothing, but the first try after it carries the probe, and a send that passes a probe against a provider that is only half recovered can become uncertain.
3. **Find the sends that went uncertain** before the gate closed. It takes 3 outage signals to close it, so up to a few sends per outage end with an unknown outcome, more if several instances were sending at once. `GET /api/messages?status=SENDING` in each tenant that was sending. Settle them with [uncertain sends](uncertain-sends.md). Never send them again.
4. **If Meta is answering wrongly, not just failing**, for example accepting messages that never arrive, the gate cannot see it. Stop sending with the [kill switch](kill-switch.md).

### The `observe` switch

`DOKENE_MESSAGING_PROVIDER_HEALTH_MODE=observe` turns the refusal off. In `observe` the gate still tracks the state and counts what `enforce` would have decided, but it never refuses and never probes, and a health row that cannot be read lets the send go on.

It is the escape hatch for one case: the gate itself is wrong. That means it reads `UNAVAILABLE` while Meta is demonstrably fine and probes keep failing for a reason of our own, or the health row cannot be read and that alone blocks every send.

- It is a deployment setting only. No tenant, API or request can set it. `compose.yaml` does not pass it to the backend, so it needs an extra compose file, see [the index](README.md), and a restart of every instance.
- It is the decider's call, with the other maintainer told first. Record the reason and the time.
- Never use it during a real outage. Every send then reaches a failing provider and becomes an uncertain send that a person must settle one by one.
- Go back to `enforce` as soon as the reason is gone, with another restart.

## Escalation

- Tell the other maintainer the same day, at once if `observe` or a kill switch is on the table.
- Tell the owners of tenants with uncertain sends, as [uncertain sends](uncertain-sends.md) says.
- When Meta's status page shows nothing and the outage is for one tenant only, the tenant's owner opens a case with Meta's business support. Check the tenant's credential first: a revoked or expired token gives 4xx answers, which the gate counts as success, so the state stays `HEALTHY` while every send of that tenant fails.

## Recovery

1. **Wait for Meta.** Watch its status page, not the summary: the summary cannot improve until a send is tried.
2. **Let one send carry the probe.** When Meta reports recovery, ask one member to send one approved message that is due anyway. If the probe passes, the state moves to `DEGRADED` and the send goes on. If it is refused again, wait for the new `Retry-After` and do not hammer.
3. **Watch it reach `HEALTHY`**: 2 successes in a row. Until then follow up work is claimed one item per batch, so a backlog built up during the outage drains slowly at first. That is intended, see [backlog growth](backlog-growth.md).
4. **Messages refused during the outage** are still `APPROVED`. Members send them in the normal way. Approvals, contact intervals and budgets all still apply, nothing is sent automatically.
5. **Settle every uncertain send** from the start of the outage.
6. **Throttling** leaves a separate mark: each throttled answer pauses that tenant's sends for 60 seconds (`429 RATE_LIMITED`). A pause ends by time only, see [abuse and rate limits](abuse.md).
7. If `observe` was used, confirm the mode is back to `enforce` after the restart.

There is no way to set or reset the health state by hand, no API and no screen. Do not write to the health row.

## Evidence

In addition to [the shared record](README.md):

| Item | Value |
| --- | --- |
| Each `Provider health changed` line | time, from, to, event |
| What Meta's status page said | with times |
| Sends refused with `503` | count, from the log or from members |
| Sends that went uncertain | `messageId` each, and how each was settled |
| `observe` | whether it was used, who decided, why, the time on and the time off |
| The probe that reopened the gate | time, and the state after |
| Time to `HEALTHY` | |

## OpenAI

The AI assistant has no health gate and no circuit breaker. When OpenAI fails, each call ends as `AI_UNAVAILABLE` with reason `TIMEOUT`, `THROTTLED` or `UNAVAILABLE`, and the member can try again. Nothing is sent to a customer by the assistant in any case, so an OpenAI outage is a SEV2 that needs no containment.

- Detection: members report that suggestions and drafts fail. The audit trail has an `AI_INVOCATION_OUTCOME` row per call, which nobody can read today, see [the index](README.md). Meters `dokene.ai.attempts`, `dokene.ai.outcomes` and `dokene.ai.retries` (not readable today).
- If it must be switched off: a blank `DOKENE_AI_PROVIDER` disables the assistant, with a restart.
- `TOKEN_BUDGET_EXHAUSTED` is not an outage. It is the tenant's monthly token budget, see [abuse and rate limits](abuse.md).
