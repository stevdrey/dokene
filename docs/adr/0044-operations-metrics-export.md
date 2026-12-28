# ADR 0044: Export Path and Alerts for the Operations Meters

## Status

Accepted. Issue: [#547](https://github.com/stevdrey/dokene/issues/547), part of [#462](https://github.com/stevdrey/dokene/issues/462) (B3). Closes the export question that [ADR 0042](0042-operational-read-model.md) and [ADR 0019](0019-ai-failure-handling-telemetry-and-audit.md) left open.

## Context

The scheduler, backlog and provider health meters exist, but nothing outside the process can read them, so nobody is told about a stalled scheduler or a growing backlog. Whoever reads them learns platform totals, which no tenant may see. The application port is the tenant facing surface, and its security chain knows tenant members only: there is no platform identity.

## Decision

1. **Pull, with Prometheus.** A scraper reads `GET /actuator/prometheus`. A push over OTLP was rejected: it adds an outbound destination and its credential to a process that holds tenant data, needs a collector before anything works, and a push that stops looks like silence, while a failed scrape is itself a signal (`up == 0`). The gauges are also built to be read on demand (ADR 0042).
2. **One switch, off by default.** `dokene.operations.metrics.export.enabled` is the only way to turn the export on. `MetricsExportEnvironment` turns it into every `management.*` setting the listener needs, above every other source, so a deployment cannot end up with the endpoint on and one protection missing. With the switch off it pins the Prometheus registry and the `prometheus` and `metrics` endpoints off in the same way, so `management.*` overrides cannot serve the meters on the application port either. Other actuator endpoints stay closed by `application.yml` only, as before.
3. **A port of its own.** The listener uses `export.port` (default `9464`) and `export.address` (default `127.0.0.1`; a blank value means loopback too). Startup fails when the port equals `server.port`. The nginx edge does not route to it and `compose.yaml` does not publish it.
4. **A bearer token.** Startup fails without `export.token` of at least 32 characters from the bearer token alphabet (letters, digits, `-._~+/`, with `=` at the end). A `${` or `#{` in it is refused without printing the value. The application keeps its SHA-256 digest only, compares in constant time and never prints it. Mount it as a file under `/run/secrets/dokene`.
5. **One chain owns the whole port.** A security chain ordered before every other matches each request of the management port by the server that received it, not by path or header. It lets through one method and path with the token. Without the token every `GET` answers `401` (a method that changes state answers `403`, since CSRF protection stays on), and with it any other path or method answers `403`, both with an empty body. A request the container or the HTTP firewall refuses first (a malformed path, `TRACE`) gets their own `400` or `405`, which holds no meter. It reads no session, so a signed in tenant member has no more access than an anonymous caller. The login and webhook routes do not answer there.
6. **A closed list of meters.** `ExportedMeters` names each exported meter with every tag key and value it may carry. A meter that is not listed, or that carries another tag or value, is not registered for export. The list is `dokene.followup.*`, `dokene.operations.*` and `dokene.messaging.provider.health.*`, 22 meters. The JVM, HTTP, datasource, AI, audit, admission and webhook meters stay inside; exporting one needs an entry in the list and a review of its tags. A global tag added through `management.metrics.tags` would make every meter unlisted, and `management.metrics.enable` could switch them off, so startup fails when either is set while the export is on: add such labels in the scraper.
7. **Limits travel with the values.** `dokene.operations.alert.threshold` publishes `last-run-stale-after` (`signal=LAST_RAN_AGE`) and the new `dokene.operations.metrics.oldest-due-age-limit` (`signal=OLDEST_DUE_AGE`, default `1h`, 1 minute to 7 days). `dokene.followup.scheduler.active` (by `stage`) says which stages of the scheduler the instance runs. `dokene.followup.scheduler.run.expected` turns `1` once an instance that runs it has been up for the scheduler interval, twice its longest tick and one gauge refresh, so a scheduler that was just started does not alert on its old run. The alert rules compare each instance with its own gauges, so a changed setting changes the alert and no number is written twice.
8. **Seven alert rules** in `infra/monitoring/dokene-alerts.yml`:

   | Alert | Fires when |
   | --- | --- |
   | `DokeneMetricsMissing` | the scrape fails, the target is gone, or the scrape answers without the meters |
   | `DokeneSchedulerStale` | an instance expects a scheduler run and the last one is older than its limit |
   | `DokeneSchedulerRunUnknown` | a scheduler run is expected and there is no readable last run |
   | `DokeneOldestDueWorkTooOld` | an instance has processing on and the oldest due item is older than its limit |
   | `DokeneMetricsReadFailing` | an instance failed three or more gauge reads of one source in an hour |
   | `DokeneProviderUnhealthy` | the provider is `DEGRADED` or `UNAVAILABLE` |
   | `DokeneProviderHealthUnknown` | the provider is `UNKNOWN` or cannot be read |

   Together the last two cover every state that is not `HEALTHY`. They are separate because `UNKNOWN` is also how a provider reads while nobody sends ([ADR 0038](0038-provider-health-gate.md)), so that rule has severity `info`.
9. **One scrape is not one snapshot.** ADR 0042 asked whether a consumer needs an atomic read of a total and its capped flag. No rule here combines them, so no atomic read is added. A dashboard that shows both has to allow for the difference.
10. **The runbooks name the alerts.** Each rule carries its runbook, and the runbook's detection section names the alert.

## Residual risks

- The listener speaks plain HTTP. On any address other than loopback, the token and the totals cross the network in clear text, so it must be a private network that only the scraper reaches. A TLS proxy in front is the deployment's task.
- The token is a shared secret with no expiry and no attempt limit. Its length makes guessing impractical; changing it needs a restart.
- Whoever holds the token learns platform totals. On a platform with one active tenant they are that tenant's numbers. They are counts, ages and closed states, never an identifier.
- The two scheduler rules and the backlog rule are silent where no instance reports the stage they watch as on, which includes one switched off by mistake.
- An instance that restarts again and again before its first run is due never expects a run, so the two scheduler rules stay silent for it.
- `scheduler_runs` is one row, so a healthy instance hides a stalled one (ADR 0042).
- The rules only notify when a deployment runs Prometheus with a receiver. Neither is part of this repository.

## Consequences

- Reading the registry now runs the platform count, at most once per `dokene.operations.metrics.refresh` per instance, as ADR 0042 bounded it. A refused request runs no read.
- `micrometer-registry-prometheus` and its `io.prometheus` libraries are new runtime dependencies.
- While the export is on, unlisted meters are not recorded at all, since Prometheus is then the only registry.

## Out of scope

A platform diagnostics route, a platform admin role, a Prometheus or Alertmanager deployment, and the export of any other meter.
