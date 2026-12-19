# Certification stack

A throwaway stack for the Phase 4 certification (issue 466): two backend processes on one database, two fixture
tenants, and offline stand ins for the messaging provider and the AI provider (called doubles here). Design and
reasons: spec 0029, issue 564.

It runs in a compose project of its own (`dokene-cert`) with its own generated passwords and its own data. It reads
nothing from your `.env` or `.secrets`, and it never touches the development database. It uses the same host ports as
the development stack, so stop that one first (`./scripts/dev-env.sh down`).

All data is synthetic. No call can reach a real provider: see [No live provider call](#no-live-provider-call).

## Start

```sh
./scripts/certification-stack.sh up
```

`up` builds the images, generates the state under `.certification/dokene-cert/`, starts the stack, seeds both tenants
and ends with `ready`. It needs bash 4 or newer, Docker with Compose 2.24 or newer, curl, jq and openssl. Add
`--no-build` to use the images of an earlier run.

`up` refuses, and changes nothing, when:

| Case | Exit code |
| --- | --- |
| One of the host ports is in use: the database host port (`5432` unless you set it), `5173`, `8080`, `8081` or `8082` (the message names it) | `2` |
| A `CERT_` value or `DOKENE_CERT_DB_PORT` is not accepted (the message names the variable) | `2` |
| The project already has a database volume, or a state folder is left from an earlier run | `4` |
| Another `up`, `switches` or `down` of the project is running | `1` |

When a backend does not become healthy, `up` exits `1`, prints the last 40 log lines of that backend and leaves the
containers so you can look. Docker does not restart a backend that failed or was killed. Run `down` before the next
`up`.

## Reach each instance

| Instance | Service | Address | Scheduler worker id |
| --- | --- | --- | --- |
| A | `backend` | `http://localhost:8080` | `cert-a` |
| B | `backend-b` | `http://localhost:8082` | `cert-b` |

Every published port binds to `127.0.0.1`. Keycloak is on `http://localhost:8081`, the frontend on
`http://localhost:5173` (it talks to instance A), PostgreSQL on `localhost:5432` with database `dokene_cert`, unless
you [moved the database host port](#database-host-port).

The two backends are two processes that share one loopback and one `oidc-bridge` container. This is not two hosts:
if the bridge dies, both lose Keycloak together. Evidence that needs two network identities cannot come from here.

```sh
./scripts/certification-stack.sh status
```

`status` prints `ready` or `not ready`, the health of each instance, the switches each running container really
has, and a `database: localhost:<port>` line with the host port PostgreSQL is published on. A stack is ready when
both backends are healthy, the seed wrote the `ids` file and the provider check passes.

### Database host port

When another program already listens on `5432` (a PostgreSQL of your own, for example), give `up` another port:

```sh
DOKENE_CERT_DB_PORT=5433 ./scripts/certification-stack.sh up
```

The value must be a whole number from `1024` to `65535` and none of `5173`, `8080`, `8081`, `8082`. Only `up` reads
the variable. It saves the port in `stack.env` as `DOKENE_DB_HOST_PORT`, and every later command uses the saved
value, so you do not set it again and a later `switches` does not move the database. A `DOKENE_DB_HOST_PORT` in your
shell or `.env` is ignored. Nothing changes inside the stack: both backends and the `migrate` job still reach the
database at `postgres:5432`. The other four host ports cannot be moved, because the Keycloak client, the public
origin of each instance and the frontend are tied to them.

To reach the database from the host, read the port and the password from the state folder:

```sh
state=.certification/dokene-cert
PGPASSWORD="$(sed -n 's/^DOKENE_DB_BOOTSTRAP_PASSWORD=//p' "$state/stack.env")" \
    psql -h localhost -p "$(sed -n 's/^DOKENE_DB_HOST_PORT=//p' "$state/stack.env")" -U dokene_admin dokene_cert
```

## Tenants and users

| Tenant | User | Role |
| --- | --- | --- |
| A, `Cert Café Norte` | `testuser` | OWNER |
| A | `testoperator` | OPERATOR |
| A | `testviewer` | VIEWER |
| B, `Cert Café Sur` | `certowner-b` | OWNER |
| B | `certoperator-b` | OPERATOR |

No user is a member of both tenants, so evidence from this stack cannot be explained by one user who belongs to both.
Each tenant has a verified WhatsApp integration, its tenant outbound switch on, and an approved, sendable
`GENERAL_FOLLOW_UP` template mapping.

The tenant ids, identity ids and the synthetic Meta ids are in `.certification/dokene-cert/ids` (`A`, `B`,
`ID_A_OWNER`, `ID_A_OPERATOR`, `ID_A_VIEWER`, `ID_B_OWNER`, `ID_B_OPERATOR`, `PN_A`, `PN_B`, `WABA_A`, `WABA_B`). The
passwords are in `.certification/dokene-cert/stack.env` (mode `600`): `DOKENE_TEST_OWNER_PASSWORD`,
`DOKENE_TEST_OPERATOR_PASSWORD`, `DOKENE_TEST_VIEWER_PASSWORD`, `CERT_B_OWNER_PASSWORD` and
`CERT_B_OPERATOR_PASSWORD`.

## Log in on each instance

Sessions live in the memory of one backend. So:

- A login works on each instance through the real session flow, with a cookie jar of its own per instance.
- A cookie jar from instance A gets `401` on instance B, and the other way round. Log in on the instance you call.
- A browser is supported on instance A only. Both instances are `localhost`, and a browser does not keep cookies
  apart by port, so a second login would replace the first session.
- Keycloak's back channel logout reaches instance A only. A session on instance B ends by its own timeout or
  revalidation.
- A restart of a backend ends its sessions. Log in again.

With curl, use `bff_login` of `scripts/lib/bff-login.sh` and set `BFF_URL` to the instance:

```sh
. scripts/lib/bff-login.sh
state=.certification/dokene-cert
work="$(mktemp -d)"
sed -n 's/^CERT_B_OWNER_PASSWORD=//p' "$state/stack.env" | tr -d '\n' \
  | BFF_URL=http://localhost:8082 bff_login certowner-b "$work/jar-b" "$work"
curl -s -b "$work/jar-b" http://localhost:8082/api/session
```

## Stop, kill and start one instance

```sh
./scripts/certification-stack.sh stop b    # normal shutdown, it gets 45 seconds
./scripts/certification-stack.sh kill b    # ends it at once
./scripts/certification-stack.sh start b   # the same container comes back, then waits for health
```

The other instance keeps answering throughout. No command recreates `keycloak` or `oidc-bridge`.

Keycloak keeps its realm in memory. If Keycloak dies or is restarted, the tenant B users are gone and would come
back with new subject ids that no membership matches. One stack life is one `up`: run `down`, then `up`.

## Read the doubles' logs

```sh
./scripts/certification-stack.sh logs doubles
```

Both doubles run from one image, `dokene-provider-doubles:cert`, built from `infra/docker/provider-doubles/`. Each
writes one line per request to `requests.log` in its folder under `.certification/dokene-cert/doubles/` (`messaging`
and `ai`). Each line ends with `instance=a` or `instance=b`, taken from the port the request came in on:

| Double | Port for A | Port for B |
| --- | --- | --- |
| Messaging (Graph API) | `18080` | `18090` |
| AI (Responses API) | `18081` | `18091` |

The control files of the suite 149 and suite 121 stubs work here too: write them into the same folders (for example
`send`, `templates`, `phones`, `delay.ms` for messaging, and `rec.json`, `draft.json`, `fail` for AI). The messaging
double logs a tag for the token it saw (`A`, `B`, `other` or `none`), never the value. The AI double accepts only the
synthetic key.

Container logs: `./scripts/certification-stack.sh logs backend backend-b`.

## Change the switches

With no extra settings the follow up scheduler of each instance and the global outbound switch are off.

```sh
CERT_SCHEDULER=true ./scripts/certification-stack.sh switches
CERT_OUTBOUND=true CERT_SEND_RATE=2 ./scripts/certification-stack.sh switches
```

| Variable | Accepted | Default | Sets on both instances |
| --- | --- | --- | --- |
| `CERT_SCHEDULER` | `true`, `false` | `false` | the follow up scheduler and the candidate admission switch |
| `CERT_SCHEDULER_INTERVAL` | `1s` to `239s`, in seconds or minutes, such as `15s` or `1m` | `15s` | the scheduler interval |
| `CERT_OUTBOUND` | `true`, `false` | `false` | the global outbound switch |
| `CERT_SEND_RATE` | `1` to `30` | `30` | sends per tenant per minute |

Only `up` and `switches` read these variables. They check them, save them in `stack.env`, and every other command
uses the saved values, so the two instances can never run with different switches. A variable you leave out keeps
its saved value. `switches` recreates both backends, so sessions are lost. When the backends do not come back with
the changed values, `switches` stops both, saves the earlier values again and exits `1`; run `switches` once more to
start them.

Good to know:

- The scheduler never sends in Phase 4, so automatic sending stays off with `CERT_SCHEDULER=true`.
  `CERT_OUTBOUND=true` only lets a person's own send reach the messaging double.
- `CERT_SCHEDULER` governs the follow up scheduler only. The dispatch recovery and webhook inbox sweepers of each
  instance run as the application defaults say.
- The interval must stay under four minutes: the backend refuses to start when the interval plus twice the longest
  tick is not shorter than the stale limit of the last run (5 minutes by default). The script refuses `240s` and more
  with exit `2`.

## Smoke check

```sh
./scripts/certification-stack.sh smoke
```

It prints one `PASS` or `FAIL` line per check and exits `0` only when all pass: both instances answer, a customer
written through A is read through B, the session of A is refused on B, tenant B's owner cannot read tenant A's
customer, each double logged a request from each instance during the run, the fixed provider values hold, and A
keeps answering while B is stopped and B becomes healthy again. It refuses with exit `2` when the stack is not ready.

Each run asks each owner for one template approval refresh. Those calls are limited to 20 per member per 15 minutes,
so many smoke runs in a row (about ten, with your own calls on top) will meet `429`.

## Tear down

```sh
./scripts/certification-stack.sh down
```

`down` removes only this project's containers, network and volume, and its `.certification/dokene-cert/` folder. It
refuses a project name that does not end in `-cert`, and a volume that does not carry the label
`io.dokene.certification=true`. It also cleans up a stack whose state folder is gone or whose `up` failed early.
When a project has containers but neither that labelled volume nor a state folder in this checkout, nothing shows
that this script made them, so `down` removes nothing and exits `2`.

Another project name: set `DOKENE_CERT_PROJECT` (it must match `^[a-z0-9][a-z0-9_-]*-cert$`). The four fixed host ports
stay the same, so two certification stacks cannot run side by side.

Use one checkout at a time. The project name and the `:cert` image tags belong to the Docker daemon, not to a
checkout, and the lock lives in each checkout's own `.certification/` folder. Two checkouts that run `up` together
would overwrite each other's images, and `down` from one checkout removes the stack the other started.

## No live provider call

The rule that no provider call leaves the stack rests on fixed values plus a check, not on a closed network. The
network is open because both instances must be reachable from your machine. This residual risk is accepted (spec
0029).

- The provider settings of both backends are literals in `compose.certification.yaml`: the Graph base URL and the AI
  base URL point at loopback ports of the doubles, the AI key is the synthetic key of
  `scripts/lib/provider-test-double.sh`, and the secret source is `local` with synthetic entries only.
- Every compose call of the script removes each `DOKENE_`, `KC_`, `KEYCLOAK_`, `SPRING_`, `SERVER_`, `COMPOSE_` and
  `CERT_` variable of your shell first and passes the generated env file, so a real key in your shell or `.env`
  cannot reach a container.
- `up`, `switches` and `smoke` read the values from both running containers. If one differs or is blank (a blank
  Graph URL means the live Graph API), or a container carries an environment name the rendered compose model does
  not list, the script stops both backends and exits `3`.

Never start this override with a plain `docker compose`. Always go through the script.

## Files

| Path | Role |
| --- | --- |
| `infra/docker/certification/compose.certification.yaml` | The override, always used with `compose.yaml` |
| `infra/docker/provider-doubles/` | The doubles' image: `GraphDouble.java`, `AiDouble.java`, default AI answers |
| `scripts/certification-stack.sh`, `scripts/lib/certification-stack.sh` | The commands |
| `scripts/tests/certification-stack-test.sh` | Offline tests of the refusals, the state, the provider check and the drift guard |
| `.github/workflows/certification-stack.yml` | Runs `up`, `smoke`, `down` on a pull request that touches these files, and by hand |

The doubles are copies of the suite 149 and suite 121 evidence stubs. The evidence copies stay frozen as the record
of those suites; the copies here are maintained and will drift from them, by design.
