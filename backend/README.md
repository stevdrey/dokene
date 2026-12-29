# Dokene Backend

Spring Boot modular monolith.

Planned domain/module boundaries:

- `identity` — authentication-facing identity model
- `tenant` — tenant context, membership, roles, permissions
- `customer` — customer profile and consent state
- `purchase` — purchase/history signals
- `followup` — scheduling and follow-up decision workflow
- `template` — message-template lifecycle and versions
- `messaging` — message state machine and outbound ports
- `ai` — provider abstraction and structured recommendations
- `integration` — external provider adapters
- `audit` — append-only security/business audit events
- `security` — policy enforcement and cross-cutting security controls

The domain core must not depend directly on concrete AI or messaging providers.

## Database migrations

Production schema changes live in `src/main/resources/db/migration` and are applied by Flyway. Use the immutable naming convention `V<version>__<snake_case_description>.sql`; never edit a migration that has been applied outside a disposable local database. Every migration must review object ownership, explicit runtime grants, and any required Row Level Security policy changes.

The `dokene_migration` role owns the `dokene` schema and applies DDL. The application connects as `dokene_runtime`, which has only the DML grants required by the current service and does not have `BYPASSRLS`. Set the following environment variables before starting the backend:

- `DOKENE_DB_URL`, `DOKENE_DB_USERNAME`, `DOKENE_DB_PASSWORD` for runtime traffic;
- `DOKENE_DB_MIGRATION_USERNAME`, `DOKENE_DB_MIGRATION_PASSWORD` for Flyway.
- `DOKENE_TENANT_CONTEXT_SIGNING_KEY`, a 64-character hexadecimal encoding of 32 random bytes. Generate it with `openssl rand -hex 32`; keep the value out of source control.
- `DOKENE_TENANT_CONTEXT_KEY_ID`, an identifier for the active signing key (defaults to `default`).
- `DOKENE_TENANT_CONTEXT_KEY_RETIREMENT_GRACE`, how long a superseded signing key keeps verifying after a key-id change (defaults to `1h`, range `0s` to `7d`; read by the migration job).

While the database is unreachable, requests wait at most `DOKENE_DB_CONNECTION_TIMEOUT_MS` (default `3000`) for a
pooled connection. Startup refuses less than `500`, because the stale-connection check is capped at half the wait.
Requests then answer an empty `503` with `Retry-After` (`DOKENE_DB_UNAVAILABLE_RETRY_AFTER`, default `5s`) instead
of a generic `500` (ADR 0029). The same session works again as soon as the database is back, without restarting the
backend.

A statement already in flight when the network path to the database goes silent is bounded by the driver socket
timeout `DOKENE_DB_SOCKET_TIMEOUT` (default `30s`), which is then also answered with `503`. The runtime pool's
server-side `statement_timeout` (`DOKENE_DB_STATEMENT_TIMEOUT`, default `25s`) must be shorter, and startup checks
that, so a statement or lock wait that is merely long is cancelled by PostgreSQL and is not reported as an outage.

## Backend for Frontend (BFF) OIDC authentication

Dokene implements the Backend for Frontend (BFF) security pattern for browser authentication, using Spring Security's
confidential OIDC authorization-code flow and server-side HTTP sessions. Provider tokens (access, refresh, ID) and the
client secret remain strictly server-side and are never exposed to browser storage, JavaScript memory, error responses,
or logs.

Configure one provider with standard Spring Boot properties; the `.env.example` uses the registration ID `dokene`.
At minimum set the client ID, client secret, scopes including `openid`, the provider issuer URI, and
`DOKENE_PUBLIC_ORIGIN` (`dokene.security.public-origin`): the origin the provider sends the browser back to, for
example `http://localhost:8080` locally. Do not set a redirect URI; the backend derives it from the origin and refuses
to start on any other value (issue #318, [ADR 0007](../docs/adr/0007-oidc-server-side-session.md)).
Register `<DOKENE_PUBLIC_ORIGIN>/login/oauth2/code/dokene` as the provider callback and initiate login at
`/oauth2/authorization/dokene`. The origin must be `https://<host>[:<port>]`, or `http://` on `localhost`, `127.0.0.1`
or `[::1]`, with no path and no trailing slash; an `https` origin also turns on HSTS for every response. No `Host` or
forwarded header changes the callback, the logout return address or HSTS. A successful callback redirects to the frontend application root (`/` by default in same-origin deployments, or configurable via `DOKENE_POST_LOGIN_REDIRECT_URL` / `dokene.security.post-login-redirect-url`), where the SPA bootstraps and queries `GET /api/session` to obtain authenticated session state.

The callback validates authorization state and the provider's OIDC response through Spring Security. A valid
issuer and subject are atomically mapped to a stable internal `IdentityId`; email and provider role claims are
never used for account linking or tenant authorization.

Session lifecycle, cookie attributes, and security controls:

- `SessionCreationPolicy.IF_REQUIRED` creates sessions only when needed.
- Session fixation protection rotates the session identifier immediately upon authentication (`changeSessionId`),
  rendering pre-authentication session identifiers invalid.
- `server.servlet.session.timeout` defaults to 30 minutes. Expired and invalid sessions fail closed, returning `401 Unauthorized`
  for `/api/**` endpoints without redirect loops.
- Cookies are `HttpOnly`, `Secure` (with `DOKENE_SESSION_COOKIE_SECURE=false` permitted only for local plain HTTP),
- `server.forward-headers-strategy` defaults to `none` (`SERVER_FORWARD_HEADERS_STRATEGY=none`) to avoid trusting
  unverified client proxy headers. When deployed behind a trusted reverse proxy or load balancer with TLS offloading,
  set `SERVER_FORWARD_HEADERS_STRATEGY=framework`. The edge proxy must sanitize/overwrite incoming `X-Forwarded-*` headers.
  Only `none` and `framework` start; `native`, and an empty value, stop startup. Under `framework` the headers decide
  the client address and the request's own scheme, never an OAuth redirect address or HSTS. Do not expose the backend
  port beyond the edge: a direct caller skips the edge's header rules and its login start limit.

Frontend contract:

- `GET /api/session` returns `{ "authenticated": true, "identityId": "...", "csrfToken": "..." }`. Unauthenticated or
  expired requests return `401 Unauthorized`.
- Send the `csrfToken` as `X-CSRF-TOKEN` on all state-changing requests (POST, PUT, DELETE, PATCH).
- `POST /logout` requires `X-CSRF-TOKEN`, invalidates the server session, clears security context, deletes `JSESSIONID`,
  and returns `204 No Content` for local session logout.
- `POST /logout?provider=true` requires `X-CSRF-TOKEN`, invalidates the local session, deletes `JSESSIONID`, and
  redirects (`302 Found`) to the provider's `end_session_endpoint` with `id_token_hint` (held server-side) and
  `post_logout_redirect_uri=<DOKENE_PUBLIC_ORIGIN>/` for Single Sign-Out (SSO).
- CORS rejects cross-origin credentialed traffic by default. `DOKENE_CORS_ALLOWED_ORIGINS` may contain a
  comma-separated exact allowlist (for example `http://localhost:5173` locally); wildcard origins are rejected.
  Same-origin deployment is the preferred production topology.

## Workspace provisioning and tenant selection

Once authenticated, operators use global endpoints under `/api/tenants` to manage and select workspaces:

- `GET /api/tenants` lists all active workspaces where the operator has an active membership. Inactive or
  suspended workspaces and non-active memberships are excluded server-side.
- `POST /api/tenants` provisions a new workspace and initial `OWNER` membership atomically. Provisioning requires an
  idempotency key passed in the `Idempotency-Key` header or `idempotencyKey` body field, plus `displayName`. Replaying
  with the same key and name returns `200 OK` with the existing workspace; conflicting payloads return `409 Conflict`.
  When both key fields are supplied, they must match after canonical normalization or the request returns `400 Bad Request`.
- `GET /api/tenants/{tenantId}` verifies and returns workspace details for an authorized tenant.

Workspace provisioning is disabled by default and runs in one of three modes
([ADR 0033](../docs/adr/0033-stated-workspace-provisioning-policy.md)). The backend logs the mode once at startup.

| Mode | Settings | Who may provision |
| :--- | :--- | :--- |
| `disabled` (default) | `DOKENE_PROVISIONING_ENABLED=false` | Nobody. `POST /api/tenants` answers `403`. |
| `allowlist` | `DOKENE_PROVISIONING_ENABLED=true` and `DOKENE_PROVISIONING_ALLOWED_IDENTITIES` (comma-separated internal identity UUIDs) | Only the listed identities. |
| `open` | `DOKENE_PROVISIONING_ENABLED=true` and `DOKENE_PROVISIONING_ALLOW_ALL_IDENTITIES=true` | Every signed-in identity. Logged at `WARN`. Meant for local development. |

An empty allowlist does not mean everyone. With provisioning enabled, the backend refuses to start unless exactly one
policy is stated: an allowlist or the open setting, never both and never neither. A malformed allowlist entry stops
startup in every mode. `DOKENE_PROVISIONING_MAX_WORKSPACES_PER_IDENTITY` (default `3`, range 1 to 10000) is the
lifetime cap of workspaces an identity may provision; a value out of range stops startup. Workspaces joined by
invitation do not count. A request that would create a workspace beyond the cap is refused; a replay of an existing
idempotency key is never capped and still answers `200` or `409`
([ADR 0033 §6](../docs/adr/0033-stated-workspace-provisioning-policy.md#6-the-cap-per-identity-is-enforced)).

A refused request answers `403` with content type `application/problem+json` and the body
`{"type":"about:blank","title":"Forbidden","status":403,"code":"<code>"}`, where `code` is
`PROVISIONING_NOT_PERMITTED` (the policy refused the identity) or `WORKSPACE_QUOTA_EXCEEDED` (the identity reached
the cap). Either refusal writes at most one `AUTHORIZATION_DENIED` audit row, under the identity's denial budget of
[ADR 0032](../docs/adr/0032-bounded-authorization-denial-audit.md), and only after any provisioning transaction has
ended. The counter `dokene.provisioning.refused` counts refusals by `reason` (`policy` or `quota`).

Local values: `compose.yaml` runs the stack in open mode with a cap of 1000, and `.env.example` lists the same values.
Upgrade note: a backend run on the host through `scripts/dev-env.sh` reads `.env` directly, so an older `.env` with
`DOKENE_PROVISIONING_ENABLED=true` must gain `DOKENE_PROVISIONING_ALLOW_ALL_IDENTITIES=true` (or an allowlist), or
that backend stops at startup. The same holds for any deployment that enabled provisioning with an empty allowlist.

Tenant-scoped API operations nominate a workspace using `X-Tenant-Id: <tenant-id>`. Missing, inactive, or unauthorized
selections fail closed with `403 Forbidden` and record an audit denial.

## Customer API

All `/api/customers` requests are tenant-scoped and require `X-Tenant-Id`. State-changing requests also require
the session CSRF token. Customer payloads contain `displayName`, optional `notes`, and one to ten phone entries
shaped as `{ "number": "8888 7777", "region": "CR", "primary": true }`; exactly one must be primary. Input is
validated with its explicit two-letter country region and responses contain only normalized E.164 values.

Every `If-Match` in the API (customers, contact policies, purchases, follow-ups, messages, templates and
integrations) is parsed by the shared `http.StrictRequests` helper: it must be exactly one strong canonical numeric ETag
such as `"3"`. Unquoted (`3`), zero-padded (`"03"`), signed (`"+3"`), weak (`W/"3"`), list and `*` values are
`400`, as ADR 0023 §4.1 requires.

- `POST /api/customers` creates a profile, returns `201`, and sets `ETag: "<version>"`.
- `GET /api/customers/{customerId}` returns an authorized active or archived profile with `ETag: "<version>"`.
- `PUT /api/customers/{customerId}` replaces the profile and phones; requires the current version via `If-Match: "<version>"` or JSON body `version`, and returns `200` with `ETag: "<version>"`.
- `DELETE /api/customers/{customerId}` archives the profile and requires `If-Match: "<version>"`; it returns `204`.
- `GET /api/customers` accepts `status=ACTIVE|ARCHIVED|ALL`, `name`, the paired `phone` and `region` parameters,
  opaque `cursor`, and `limit` from 1 to 100. Status defaults to `ACTIVE` and limit defaults to 50.

Duplicate phones within a tenant, including phones on archived profiles, and stale versions return an empty
`409 Conflict`. Invalid input returns `400`, unavailable resources return `404`, and authorization failures return
`403`, without exposing customer content.

Phone responses include a stable `id` used by the WhatsApp consent API. The contact-policy and profile versions are
logically independent, but adding, removing, or replacing a stable phone identity advances the policy version because
the identity set is part of the policy representation. Profile-only and primary-flag changes over the same identities
do not advance it. The contact-policy version is returned as an ETag:

- `GET /api/customers/{customerId}/contact-policy` returns current do-not-contact and consent state. Missing evidence
  is reported as `UNKNOWN`.
- `PUT /api/customers/{customerId}/contacts/{contactId}/consents/WHATSAPP` accepts `GRANTED` or `REVOKED` plus
  `CUSTOMER_VERBAL`, `CUSTOMER_WRITTEN`, or `OPERATOR_CORRECTION`, and requires the policy `If-Match`.
- `PUT /api/customers/{customerId}/do-not-contact` accepts `enabled` plus a source and requires the policy `If-Match`.
- `GET /api/customers/{customerId}/contact-eligibility?channel=WHATSAPP&contactId=...` returns deterministic reasons.
- `GET /api/customers/{customerId}/contact-policy/history` returns privacy-safe append-only evidence using an opaque
  cursor and a limit from 1 to 100.

Do-not-contact overrides consent. Clearing it does not manufacture a grant, and replacing a phone creates a new
contact identity with unknown consent. These APIs record customer intent but do not make legal-compliance claims or
authorize outbound messaging. See [ADR 0010](../docs/adr/0010-contact-consent-and-do-not-contact.md).

## Purchase API

Purchase history lives under `/api/customers/{customerId}/purchases` and requires the trusted tenant context. A
purchase request contains an ISO-8601 UTC `purchasedAt` instant and a required `description` of at most 500
characters. Future instants are rejected and stored timestamps use microsecond precision.

- `POST /api/customers/{customerId}/purchases` requires `Idempotency-Key`, returns `201` for a new record and `200`
  for an exact replay. Reusing a key with different normalized content returns `409`.
- `GET /api/customers/{customerId}/purchases` lists history in descending purchase-time order, accepts optional
  `status=VALID|VOID`, an opaque `cursor`, and `limit` from 1 to 100.
- `GET /api/customers/{customerId}/purchases/last` returns the latest valid purchase or `204` when none exists.
- `GET` and `PUT /api/customers/{customerId}/purchases/{purchaseId}` inspect or correct a purchase. Correction
  requires the current `If-Match` version.
- `DELETE /api/customers/{customerId}/purchases/{purchaseId}` irreversibly voids rather than deletes and requires
  `If-Match`.
- `GET /api/customers/{customerId}/purchases/{purchaseId}/history` returns bounded append-only revision snapshots.

Last purchase is derived from valid history, including backdated inserts, corrected timestamps, and voids. Tenant
and customer identity cannot be reassigned. See [ADR 0011](../docs/adr/0011-purchase-history-and-last-purchase.md).

## Follow-up queue and dispositions

The `followup` module evaluates the current customer, WhatsApp consent, latest valid purchase, tenant policy,
customer policy, manual follow-up, and dismissal state with an injected clock. Tenant policies have a 30-day/UTC
initial value and may define an IANA time zone; customer cadence overrides tenant cadence. Timing precedence is
active snooze, explicit next date, latest anchor (last manual follow-up, last dismissal, or last purchase) plus
cadence. A customer without a timing anchor is not eligible.

Results are provider-neutral and report `INELIGIBLE`, `NOT_YET_DUE`, `DUE`, or `OVERDUE`, closed reason codes, the
timing source and relevant calendar context. Archive, do-not-contact and missing granted consent always win.
The due follow-up queue is derived dynamically from current state, supporting cursor pagination and status filtering.
Dispositions (snooze, dismiss, manual follow-up) provide the state-transition contract for operator workflows;
this module adds no scheduler, messaging dispatch, or AI drafting. See
[ADR 0012](../docs/adr/0012-deterministic-follow-up-eligibility.md) and
[ADR 0013](../docs/adr/0013-due-follow-up-queue-and-operator-dispositions.md).

- `GET` and `PUT /api/follow-up-policy` read or configure the tenant cadence and IANA time zone. `GET` requires
  `FOLLOWUP_READ`; `PUT` requires `TENANT_UPDATE` (OWNER/ADMIN only), since it changes the due classification of every
  customer in the workspace. OPERATOR and VIEWER receive `403` on `PUT`.
- `GET` and `PUT /api/customers/{customerId}/follow-up-policy` read or configure a customer cadence/date override.
- `GET /api/customers/{customerId}/follow-up-eligibility` returns the typed current decision.
- `GET /api/follow-up-queue` returns a cursor-paginated list of due and overdue follow-ups with customer context.
- `POST /api/customers/{customerId}/manual-follow-ups` records manual completion (with optional notes) and advances cadence.
- `POST /api/customers/{customerId}/follow-up-dismissals` dismisses current cycle (with optional notes) and advances cadence.
- `PUT /api/customers/{customerId}/follow-up-snooze` postpones eligibility to the supplied local date.

## AI failure handling, telemetry and audit

AI recommendations and drafts are advisory and optional; the follow-up queue and manual dispositions never depend on
the provider ([ADR 0019](../docs/adr/0019-ai-failure-handling-telemetry-and-audit.md)).

- `POST /api/customers/{customerId}/recommendation` and `.../draft` return `AI_UNAVAILABLE` (HTTP 200) with a closed
  `unavailableReason` and a `retryable` hint when the provider cannot help; the deterministic `evaluation` is always
  included. Unexpected failures return an empty `500`/`503` body.
- `dokene.ai.retry.max-attempts` (`DOKENE_AI_RETRY_MAX_ATTEMPTS`, default `2`, max `3`, `1` disables),
  `initial-backoff`, `max-backoff` (both at most 30s) and `min-attempt-budget` bound retries of `TIMEOUT`, `THROTTLED` and
  `UNAVAILABLE`; on `THROTTLED` the provider's `Retry-After` is honored. Authorization is re-validated before every retry.
  The requested timeout is the total deadline; `dokene.ai.openai.max-retries` must stay `0`.
- Metrics are registered under `dokene.ai.*` (`attempts` per provider attempt, `outcomes` once per AI invocation, tagged with operation, provider, model and outcome) with a closed tag set (no tenant/customer/actor/correlation tags).
  Actuator provides the Micrometer registry: `management.endpoints.access.default=none` and no endpoint or exporter is
  exposed. The one exception is the optional scrape of the operations meters, off by default, on its own port and behind
  a token (`dokene.operations.metrics.export`, [ADR 0044](../docs/adr/0044-operations-metrics-export.md)). It does not
  include the `dokene.ai.*` meters.
- Every terminal invocation writes one `AI_INVOCATION_OUTCOME` audit event (Flyway `V13`, tightened by `V14` and `V15`) with enumerated operation,
  outcome and detail only; never prompts, notes, phone numbers or generated text.
- Each request has a server-generated correlation id in the log MDC, the `X-Request-Id` response header and the
  provider `X-Client-Request-Id` header. Inbound `X-Request-Id` is ignored. CORS exposes `X-Request-Id` to browsers.

## AI evaluation harness

Synthetic, versioned evaluation of recommendations and drafts ([ADR 0021](../docs/adr/0021-ai-evaluation-harness-and-quality-baseline.md)).

- `./gradlew test --tests '*ai.eval*'` runs the deterministic evaluation (scripted provider, real services, Action Gate and PostgreSQL via Testcontainers). It needs no API key and is part of the normal `./gradlew test`.
- `./gradlew aiEvalLive` runs the **opt-in** live evaluation. It is skipped unless `DOKENE_AI_EVAL_LIVE=true` and `DOKENE_AI_OPENAI_API_KEY` are set, spends provider tokens and sends only synthetic data. Optional: `DOKENE_AI_EVAL_PROMPT_POLICY`, `DOKENE_AI_EVAL_REPORT_NAME`, `DOKENE_AI_EVAL_PRICE_INPUT_PER_MTOK`, `DOKENE_AI_EVAL_PRICE_OUTPUT_PER_MTOK`, `DOKENE_AI_EVAL_MIN_SUCCESS_RATIO` (default `0.5`, per operation) and `DOKENE_AI_EVAL_FAMILY_COVERAGE` (`warn` by default: scenario families that reached the provider without any delivered output are printed as `[ai-eval]` console lines and marked `INCOMPLETE` in the report; `fail` also fails the run).
- `./gradlew aiEvalCompare -Pbaseline=<report.json> -Pcandidate=<report.json>` compares two reports and exits non-zero on a hard-invariant regression.
- Reports are written to `build/reports/ai-eval/` (`.json` and `.md`). See `docs/verification/issue-98-ai-evaluation-verification.md` for the procedure, rubric and known limitations.

Flyway does not baseline a non-empty schema, validates applied migrations, and has clean disabled. The migration callback provisions the active signing key into a migration-owned database table via parameterized JDBC binding, and Migration V3 installs the verifier that makes signed, 60-second tenant capabilities authoritative for RLS; the runtime role cannot read the stored key. A startup failure on an unexpected schema must be investigated rather than bypassed.

## Static analysis (advisory)

`node scripts/java-quality.mjs --base origin/main`, from the repository root, reports PMD findings and duplicated code
related to the current change. Findings never fail it; a missing or partial report does. Rules, baseline and limits are
in the [pilot record](../docs/verification/issue-530-pmd-cpd-pilot.md). Our own PMD rule, for private static helpers of
services, is in `src/pmdRules` and described in [its record](../docs/verification/issue-531-static-helper-rule.md).
