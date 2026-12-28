#!/usr/bin/env bash
# ABOUTME: Offline tests for scripts/certification-stack.sh (issue 564): its refusals and exit codes, the generated
# ABOUTME: state, the clean compose environment, the provider check and the drift guard of the second backend.
#
# A stub docker on PATH stands in for the stack and answers from fixture files, so no Docker daemon and no network
# are needed. The drift guard and the shell leak case need the real `docker compose config` (the CLI, no daemon);
# they are skipped with a message where the CLI is missing. The parts that need a running stack are `up`, `smoke`
# and `down` in .github/workflows/certification-stack.yml.
#
# Usage: ./scripts/tests/certification-stack-test.sh
set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCRIPT="$ROOT_DIR/scripts/certification-stack.sh"
LIB="$ROOT_DIR/scripts/lib/certification-stack.sh"
OVERRIDE="$ROOT_DIR/infra/docker/certification/compose.certification.yaml"
UNIT_PROJECT=dokene-unit-cert
STATE_ROOT="$ROOT_DIR/.certification"
UNIT_STATE="$STATE_ROOT/$UNIT_PROJECT"
UNIT_LOCK="$STATE_ROOT/$UNIT_PROJECT.lock"
WORK="$(mktemp -d)"
# State that was there before the test is someone's stack, so the test stops instead of deleting it.
if [ -e "$UNIT_STATE" ] || [ -e "$UNIT_LOCK" ]; then
    rmdir "$WORK"
    printf 'FAIL %s or its lock already exists and this test would delete it; remove it first\n' "$UNIT_STATE"
    exit 1
fi
LISTENER_PID=""
cleanup() {
    [ -n "$LISTENER_PID" ] && kill "$LISTENER_PID" 2>/dev/null
    rm -rf -- "$WORK" "$UNIT_STATE"
    rmdir "$UNIT_LOCK" "$STATE_ROOT" 2>/dev/null
}
trap cleanup EXIT

FAILURES=0
pass() { printf 'ok   %s\n' "$1"; }
fail() { printf 'FAIL %s\n' "$1"; FAILURES=$((FAILURES + 1)); }
skip() { printf 'skip %s\n' "$1"; }
assert() { local name="$1"; shift; if "$@"; then pass "$name"; else fail "$name"; fi; }
refute() { local name="$1"; shift; if "$@"; then fail "$name"; else pass "$name"; fi; }
mode_of() { stat -c '%a' -- "$1" 2>/dev/null || stat -f '%Lp' -- "$1"; }
mode_is() { [ "$(mode_of "$2")" = "$1" ]; }
absent() { [ ! -e "$1" ]; }
port_busy() { (exec 3<>"/dev/tcp/127.0.0.1/$1") 2>/dev/null; }

for tool in jq openssl; do
    command -v "$tool" >/dev/null 2>&1 || { printf 'FAIL %s is required by this test\n' "$tool"; exit 1; }
done

# --- a stub docker. It logs every call and the environment it was given, lists a volume only when STUB_VOLUME names
# one (STUB_LABELLED_VOLUME for the listing that asks for the certification label), and answers `inspect`,
# `image inspect` and `config --format json` from the files in STUB_FIXTURES.
STUB="$WORK/stub"; mkdir -p "$STUB"
cat > "$STUB/docker" <<'EOF'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$STUB_LOG"
[ -n "${STUB_ENV_LOG:-}" ] && env > "$STUB_ENV_LOG"
case "$*" in
    "volume ls"*)
        case "$*" in
            *label=io.dokene.certification=true*) volume="${STUB_LABELLED_VOLUME:-}" ;;
            *) volume="${STUB_VOLUME:-}" ;;
        esac
        [ -n "$volume" ] && printf '%s\n' "$volume"
        exit 0 ;;
    "compose version"*) printf '2.40.0\n'; exit 0 ;;
    "image inspect "*) cat "$STUB_FIXTURES/image.json"; exit 0 ;;
    "inspect "*) cat "$STUB_FIXTURES/inspect-${*: -1}.json" 2>/dev/null || exit 1; exit 0 ;;
    *" config --format json") cat "$STUB_FIXTURES/model.json"; exit 0 ;;
    *" ps -a -q backend") [ -n "${STUB_NO_CONTAINERS:-}" ] || printf 'cid-a\n'; exit 0 ;;
    *" ps -a -q backend-b") [ -n "${STUB_NO_CONTAINERS:-}" ] || printf 'cid-b\n'; exit 0 ;;
    *" ps -a -q postgres") [ -z "${STUB_POSTGRES:-}" ] || printf 'cid-pg\n'; exit 0 ;;
    "ps -a -q --filter label=com.docker.compose.project="*)
        [ -n "${STUB_PROJECT_CONTAINERS:-}" ] && printf '%s\n' "$STUB_PROJECT_CONTAINERS"
        exit 0 ;;
    "network ls"*) exit 0 ;;
esac
exit 0
EOF
chmod +x "$STUB/docker"
# A jq that records its arguments when STUB_JQ_LOG is set, then runs the real one. Arguments of a process can be read
# by any local user, so no secret may be among them.
REAL_JQ="$(command -v jq)"
cat > "$STUB/jq" <<EOF
#!/usr/bin/env bash
[ -n "\${STUB_JQ_LOG:-}" ] && printf '%s\n' "\$*" >> "\$STUB_JQ_LOG"
exec "$REAL_JQ" "\$@"
EOF
chmod +x "$STUB/jq"
export STUB_LOG="$WORK/docker.log" STUB_FIXTURES="$WORK/fixtures"
mkdir -p "$STUB_FIXTURES"; : > "$STUB_LOG"

# run NAME [VAR=value...] -- ARGS: runs the script against the stub docker; sets CODE, and OUT and ERR to files.
run() {
    local name="$1"; shift
    local -a vars=()
    while [ "$1" != "--" ]; do vars+=("$1"); shift; done
    shift
    OUT="$WORK/$name.out"; ERR="$WORK/$name.err"
    : > "$STUB_LOG"
    env PATH="$STUB:$PATH" DOKENE_CERT_PROJECT="$UNIT_PROJECT" ${vars[@]+"${vars[@]}"} \
        bash "$SCRIPT" "$@" > "$OUT" 2> "$ERR"
    CODE=$?
}
code_is() { [ "$CODE" = "$1" ]; }
no_docker_call() { ! grep -qE "$1" "$STUB_LOG"; }

# ------------------------------------------------------------------------------
# files
# ------------------------------------------------------------------------------
assert "the script exists and is executable" test -x "$SCRIPT"
assert "the library exists" test -f "$LIB"
assert "the override exists" test -f "$OVERRIDE"
assert ".certification/ is git ignored" grep -qxF '.certification/' "$ROOT_DIR/.gitignore"
assert "scripts.yml runs this test as a job" grep -qF './scripts/tests/certification-stack-test.sh' "$ROOT_DIR/.github/workflows/scripts.yml"
assert "the workflow runs up, smoke and down" bash -c '
    f="$1/.github/workflows/certification-stack.yml"
    grep -qF "certification-stack.sh up" "$f" && grep -qF "certification-stack.sh smoke" "$f" && grep -qF "certification-stack.sh down" "$f"' _ "$ROOT_DIR"
assert "the workflow can be started by hand" grep -q 'workflow_dispatch' "$ROOT_DIR/.github/workflows/certification-stack.yml"
assert "every workflow action is pinned" "$ROOT_DIR/scripts/check-workflow-pins.sh" "$ROOT_DIR/.github/workflows"
for path in scripts/lib/provider-test-double.sh scripts/lib/curl-protected.sh scripts/lib/bff-login.sh; do
    assert "the workflow runs when $path changes" grep -qF "'$path'" "$ROOT_DIR/.github/workflows/certification-stack.yml"
done
assert "Dependabot watches the doubles' Dockerfile" grep -qF '/infra/docker/provider-doubles' "$ROOT_DIR/.github/dependabot.yml"

# The synthetic key is written in the override as a literal; it must be the one the doubles accept.
# shellcheck source=scripts/lib/provider-test-double.sh
. "$ROOT_DIR/scripts/lib/provider-test-double.sh"
assert "the override carries the synthetic AI key as a literal" \
    grep -qxF "  DOKENE_AI_OPENAI_API_KEY: $PROVIDER_TEST_API_KEY" "$OVERRIDE"
assert "the AI double accepts only that key" \
    grep -qF "\"Bearer $PROVIDER_TEST_API_KEY\"" "$ROOT_DIR/infra/docker/provider-doubles/AiDouble.java"
refute "no provider value of the override is a variable" \
    grep -qE '^ +DOKENE_(AI_(PROVIDER|OPENAI_(API_KEY|BASE_URL|ADDITIONAL_TRUSTED_HOSTS))|INTEGRATION_(SECRETS_|WHATSAPP_(GRAPH_BASE_URL|APP_SECRET_REF|VERIFY_TOKEN_REF)))[A-Z0-9_]*:.*\$' "$OVERRIDE"

# ------------------------------------------------------------------------------
# refusals (AC-5, AC-6, AC-12)
# ------------------------------------------------------------------------------
for name in dokene dokene-cert-x Dokene-cert -cert 'dokene cert'; do
    run bad-name "DOKENE_CERT_PROJECT=$name" -- down
    assert "down refuses the project name '$name' with exit 2" code_is 2
    assert "down with the project name '$name' calls no docker" test ! -s "$STUB_LOG"
    run bad-name-up "DOKENE_CERT_PROJECT=$name" -- up
    assert "up refuses the project name '$name' with exit 2" code_is 2
done

run unlabeled "STUB_VOLUME=${UNIT_PROJECT}_dokene-postgres" -- down
assert "down refuses a volume without the certification label with exit 2" code_is 2
assert "down of an unlabeled volume removes nothing" no_docker_call '(^| )(rm|down)( |$)'

# Containers of a project with this name, but no labelled volume and no state folder here: nothing shows that this
# script made them.
run foreign "STUB_PROJECT_CONTAINERS=other-1" -- down
assert "down refuses containers it cannot show to be its own with exit 2" code_is 2
assert "down of such a project removes nothing" no_docker_call '(^| )(rm|down)( |$)'
run nothing -- down
assert "down of a project with nothing left exits 0" code_is 0

run existing "STUB_VOLUME=${UNIT_PROJECT}_dokene-postgres" "STUB_LABELLED_VOLUME=${UNIT_PROJECT}_dokene-postgres" -- up
assert "up refuses a project that has a database volume with exit 4" code_is 4
assert "up of an existing project writes no state" absent "$UNIT_STATE"
assert "up of an existing project starts nothing" no_docker_call '(^| )(up|build|run)( |$)'
assert "up of an existing project leaves no lock" absent "$UNIT_LOCK"

for bad in "CERT_SCHEDULER=maybe" "CERT_OUTBOUND=1" "CERT_SCHEDULER_INTERVAL=soon" "CERT_SCHEDULER_INTERVAL=4m" "CERT_SCHEDULER_INTERVAL=240s" "CERT_SCHEDULER_INTERVAL=9999m" "CERT_SEND_RATE=0" "CERT_SEND_RATE=31" "CERT_SEND_RATE=x"; do
    run bad-switch "$bad" -- up
    assert "up refuses $bad with exit 2" code_is 2
    assert "up with $bad writes no state" absent "$UNIT_STATE"
    assert "up with $bad starts nothing" no_docker_call '(^| )(up|build|run)( |$)'
done
run bad-switch-saved CERT_SCHEDULER=maybe -- switches
assert "switches refuses a bad value with exit 2" code_is 2

# The database host port (AC-18): a whole number from 1024 to 65535 that is none of the four fixed ports.
for bad in 80 1023 65536 70000 abc 5433x 05433 -5433 5173 8080 8081 8082 ""; do
    run bad-db-port "DOKENE_CERT_DB_PORT=$bad" -- up
    assert "up refuses DOKENE_CERT_DB_PORT='$bad' with exit 2" code_is 2
    assert "the refusal of DOKENE_CERT_DB_PORT='$bad' names the variable" grep -q 'DOKENE_CERT_DB_PORT' "$ERR"
    assert "up with DOKENE_CERT_DB_PORT='$bad' writes no state" absent "$UNIT_STATE"
    assert "up with DOKENE_CERT_DB_PORT='$bad' starts nothing" no_docker_call '(^| )(up|build|run)( |$)'
done

mkdir -p "$STATE_ROOT" && mkdir "$UNIT_LOCK"
for command in up down switches; do
    run locked -- "$command"
    assert "$command stops with exit 1 while another run holds the lock" code_is 1
    assert "$command leaves the other run's lock alone" test -d "$UNIT_LOCK"
done
rmdir "$UNIT_LOCK"

for command in stop kill start; do
    run bad-instance -- "$command" c
    assert "$command refuses an instance other than a or b with exit 2" code_is 2
    run no-instance -- "$command"
    assert "$command with no instance exits 2" code_is 2
done
run unknown -- frobnicate
assert "an unknown command exits 2" code_is 2
run help -- help
assert "help exits 0 and names the commands" bash -c '[ "$1" = 0 ] && grep -q "smoke" "$2"' _ "$CODE" "$OUT"

run no-stack -- status
assert "status of a stack that does not exist exits 1" code_is 1
assert "status of a stack that does not exist says not ready" grep -q 'not ready' "$OUT"
run no-stack-smoke -- smoke
assert "smoke refuses a stack that is not ready with exit 2" code_is 2

# A busy port. When one of the five is already taken on this machine, the refusal must name the first of those;
# otherwise the test takes 8082 itself.
BUSY=""
for port in 5432 5173 8080 8081 8082; do
    if port_busy "$port"; then BUSY="$port"; break; fi
done
if [ -z "$BUSY" ] && command -v python3 >/dev/null 2>&1; then
    python3 -c '
import socket, time
s = socket.socket(); s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
s.bind(("127.0.0.1", 8082)); s.listen(8); time.sleep(120)' &
    LISTENER_PID=$!
    for _ in 1 2 3 4 5 6 7 8 9 10; do port_busy 8082 && break; sleep 0.3; done
    port_busy 8082 && BUSY=8082
fi
if [ -n "$BUSY" ]; then
    run busy-port -- up
    assert "up refuses a busy host port with exit 2" code_is 2
    assert "the refusal names port $BUSY" grep -q "$BUSY" "$ERR"
    assert "up with a busy port writes no state" absent "$UNIT_STATE"
    assert "up with a busy port starts nothing" no_docker_call '(^| )(up|build|run)( |$)'
    assert "up with a busy port leaves no lock" absent "$UNIT_LOCK"
else
    skip "busy port case: no port is busy and python3 is not here to take one"
fi
[ -n "$LISTENER_PID" ] && { kill "$LISTENER_PID" 2>/dev/null; wait "$LISTENER_PID" 2>/dev/null; LISTENER_PID=""; }

# A busy database port that was set (AC-6, AC-18): it is probed first, so the refusal names it whatever else is busy.
if ! port_busy 5433 && command -v python3 >/dev/null 2>&1; then
    python3 -c '
import socket, time
s = socket.socket(); s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
s.bind(("127.0.0.1", 5433)); s.listen(8); time.sleep(120)' &
    LISTENER_PID=$!
    for _ in 1 2 3 4 5 6 7 8 9 10; do port_busy 5433 && break; sleep 0.3; done
fi
if port_busy 5433; then
    run busy-db-port DOKENE_CERT_DB_PORT=5433 -- up
    assert "up refuses a busy database host port with exit 2" code_is 2
    assert "the refusal names port 5433" grep -q 'host port 5433 ' "$ERR"
    assert "up with a busy database port writes no state" absent "$UNIT_STATE"
    assert "up with a busy database port starts nothing" no_docker_call '(^| )(up|build|run)( |$)'
else
    skip "busy database port case: 5433 is free and python3 is not here to take it"
fi
[ -n "$LISTENER_PID" ] && { kill "$LISTENER_PID" 2>/dev/null; wait "$LISTENER_PID" 2>/dev/null; LISTENER_PID=""; }

# ------------------------------------------------------------------------------
# generated state (AC-4)
# ------------------------------------------------------------------------------
CS_ROOT_DIR="$ROOT_DIR"
# shellcheck source=scripts/lib/certification-stack.sh
. "$LIB"
S="$WORK/state"
assert "state generation succeeds" cs_generate_state "$S"
assert "the state folder has mode 700" mode_is 700 "$S"
assert "the env file has mode 600" mode_is 600 "$S/stack.env"
assert "the migration password file has mode 444" mode_is 444 "$S/secrets/DOKENE_DB_MIGRATION_PASSWORD"
assert "the signing key file has mode 444" mode_is 444 "$S/secrets/DOKENE_TENANT_CONTEXT_SIGNING_KEY"
assert "the tenant override starts empty" grep -qxF 'services: {}' "$S/compose.tenants.yaml"
assert "both doubles have a folder" test -d "$S/doubles/messaging" -a -d "$S/doubles/ai"
for key in DOKENE_DB_BOOTSTRAP_PASSWORD DOKENE_DB_MIGRATION_PASSWORD DOKENE_DB_RUNTIME_PASSWORD DOKENE_DB_PASSWORD \
    KC_BOOTSTRAP_ADMIN_PASSWORD SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_DOKENE_CLIENT_SECRET \
    DOKENE_TEST_OWNER_PASSWORD DOKENE_TEST_OPERATOR_PASSWORD DOKENE_TEST_VIEWER_PASSWORD \
    CERT_B_OWNER_PASSWORD CERT_B_OPERATOR_PASSWORD; do
    assert "the env file holds a random $key" grep -qE "^$key=[0-9a-f]{32}\$" "$S/stack.env"
done
assert "the database is dokene_cert" grep -qxF 'DOKENE_DB_NAME=dokene_cert' "$S/stack.env"
assert "the state folder is recorded as an absolute path" grep -qxF "CERT_STATE_DIR=$S" "$S/stack.env"
assert "the caller's ids are recorded" grep -qxF "CERT_UID=$(id -u)" "$S/stack.env"
assert "the switches start off" bash -c 'grep -qxF CERT_SCHEDULER=false "$1" && grep -qxF CERT_OUTBOUND=false "$1" \
    && grep -qxF CERT_SCHEDULER_INTERVAL=15s "$1" && grep -qxF CERT_SEND_RATE=30 "$1"' _ "$S/stack.env"
assert "the migration password file equals the env value" \
    test "$(cat "$S/secrets/DOKENE_DB_MIGRATION_PASSWORD")" = "$(cs_env_get "$S" DOKENE_DB_MIGRATION_PASSWORD)"
S2="$WORK/state2"; cs_generate_state "$S2"
refute "two stacks do not share a password" \
    test "$(cs_env_get "$S" DOKENE_DB_PASSWORD)" = "$(cs_env_get "$S2" DOKENE_DB_PASSWORD)"

# Saved switches replace the four lines and nothing else.
before="$(grep -v '^CERT_\(SCHEDULER\|OUTBOUND\|SEND_RATE\)' "$S/stack.env")"
CERT_SCHEDULER=true CERT_SCHEDULER_INTERVAL=20s CERT_OUTBOUND=true CERT_SEND_RATE=2 cs_read_switches
assert "valid switch values are accepted" cs_save_switches "$S"
assert "the saved switches are in the env file" bash -c 'grep -qxF CERT_SCHEDULER=true "$1" && grep -qxF CERT_OUTBOUND=true "$1" \
    && grep -qxF CERT_SCHEDULER_INTERVAL=20s "$1" && grep -qxF CERT_SEND_RATE=2 "$1"' _ "$S/stack.env"
assert "saving the switches keeps every other line" \
    test "$before" = "$(grep -v '^CERT_\(SCHEDULER\|OUTBOUND\|SEND_RATE\)' "$S/stack.env")"
assert "the env file keeps mode 600 after a save" mode_is 600 "$S/stack.env"
refute "a save leaves no temporary file beside the env file" bash -c 'ls -A "$1" | grep -q "stack.env."' _ "$S"
CERT_SCHEDULER_INTERVAL=239s cs_read_switches
assert "an interval of 239s is accepted" test $? -eq 0
CERT_SCHEDULER_INTERVAL=3m cs_read_switches
assert "an interval of 3m is accepted" test $? -eq 0
# The backend refuses to start unless the interval plus twice the 30 second tick limit is under its 5 minute stale
# limit, so the script refuses 240 seconds and more by name instead of starting two backends that fail.
for bad in 4m 240s 9999m 0s; do
    CERT_SCHEDULER_INTERVAL="$bad" cs_read_switches 2> "$WORK/interval.err"
    assert "an interval of $bad is refused with exit 2" test $? -eq 2
    assert "the refusal of $bad names the variable" grep -q 'CERT_SCHEDULER_INTERVAL' "$WORK/interval.err"
done
CERT_SCHEDULER_INTERVAL=20s cs_read_switches

# The database host port (AC-18): `up` reads it, the env file keeps it, and later commands use the saved value.
assert "the env file publishes the database on 5432 when no port was set" grep -qxF 'DOKENE_DB_HOST_PORT=5432' "$S/stack.env"
assert "saving the switches keeps the database host port" test "$(grep -c '^DOKENE_DB_HOST_PORT=' "$S/stack.env")" = 1
( unset DOKENE_CERT_DB_PORT; export DOKENE_DB_HOST_PORT=6000; cs_read_db_port && [ "$CS_DB_PORT" = 5432 ] )
assert "the port is 5432 when the variable is not set, whatever DOKENE_DB_HOST_PORT the caller has" test $? -eq 0
for good in 1024 5433 65535; do
    ( DOKENE_CERT_DB_PORT="$good" cs_read_db_port && [ "$CS_DB_PORT" = "$good" ] )
    assert "a database host port of $good is accepted" test $? -eq 0
done
S3="$WORK/state3"
DOKENE_CERT_DB_PORT=5433 cs_read_db_port
assert "the port list starts with the database host port" test "$(cs_host_ports)" = '5433 5173 8080 8081 8082'
cs_generate_state "$S3"
assert "the env file holds the database host port that was set" grep -qxF 'DOKENE_DB_HOST_PORT=5433' "$S3/stack.env"
( export DOKENE_CERT_DB_PORT=7000 DOKENE_DB_HOST_PORT=6000; [ "$(cs_saved_db_port "$S3")" = 5433 ] )
assert "the saved port wins over the caller's variables" test $? -eq 0
grep -v '^DOKENE_DB_HOST_PORT=' "$S3/stack.env" > "$WORK/old.env"; mkdir -p "$WORK/old" && mv "$WORK/old.env" "$WORK/old/stack.env"
assert "a state folder from before the port could be set means 5432" test "$(cs_saved_db_port "$WORK/old")" = 5432
unset DOKENE_CERT_DB_PORT; cs_read_db_port
assert "the port list is the five default ports when no port was set" test "$(cs_host_ports)" = '5432 5173 8080 8081 8082'

# switches whose backends do not come back: the saved values return to the earlier ones and both backends stop, so
# the two instances never run with different switches. The stub has no container to inspect, so the wait fails.
DOKENE_CERT_DB_PORT=5433 cs_read_db_port
cs_generate_state "$UNIT_STATE"
unset DOKENE_CERT_DB_PORT; cs_read_db_port
run failed-switches CERT_SCHEDULER=true DOKENE_CERT_WAIT_TIMEOUT=1 DOKENE_CERT_DB_PORT=7000 -- switches
assert "switches whose backends do not become healthy exits 1" code_is 1
assert "the earlier switches are saved again" grep -qxF 'CERT_SCHEDULER=false' "$UNIT_STATE/stack.env"
assert "both backends are stopped after failed switches" grep -qE ' stop( -t [0-9]+)? backend backend-b$' "$STUB_LOG"
assert "switches leaves the saved database host port alone" grep -qxF 'DOKENE_DB_HOST_PORT=5433' "$UNIT_STATE/stack.env"
# status prints the port PostgreSQL is really published on, or the saved one while there is no such container.
run status-saved-port DOKENE_CERT_DB_PORT=7000 DOKENE_DB_HOST_PORT=6000 -- status
assert "status prints the saved database host port" grep -qxF 'database: localhost:5433' "$OUT"
printf '[{"NetworkSettings": {"Ports": {"5432/tcp": [{"HostIp": "127.0.0.1", "HostPort": "5544"}]}}}]\n' > "$STUB_FIXTURES/inspect-cid-pg.json"
run status-published-port STUB_POSTGRES=1 -- status
assert "status prints the port the running database is published on" grep -qxF 'database: localhost:5544' "$OUT"
printf '[{"NetworkSettings": {"Ports": {}}}]\n' > "$STUB_FIXTURES/inspect-cid-pg.json"
run status-stopped-port STUB_POSTGRES=1 -- status
assert "status prints the saved port when the database container publishes nothing" grep -qxF 'database: localhost:5433' "$OUT"
rm -f -- "$STUB_FIXTURES/inspect-cid-pg.json"
rm -rf -- "$UNIT_STATE"

# ------------------------------------------------------------------------------
# the clean compose environment (AC-4, AC-12)
# ------------------------------------------------------------------------------
CS_PROJECT="$UNIT_PROJECT"; CS_STATE="$S"
(
    export PATH="$STUB:$PATH" STUB_ENV_LOG="$WORK/compose.env"
    export DOKENE_AI_OPENAI_BASE_URL=https://api.openai.com/v1 DOKENE_AI_OPENAI_API_KEY=leak KC_LEAK=1 KEYCLOAK_PORT=9
    export SPRING_LEAK=1 SERVER_PORT=9999 COMPOSE_FILE=/nowhere CERT_SCHEDULER=true CERT_OUTBOUND=true
    cs_compose config --quiet
)
refute "no DOKENE_, KC_, KEYCLOAK_, SPRING_, SERVER_, COMPOSE_ or CERT_ variable of the caller reaches compose" \
    grep -qE '^(DOKENE_AI|KC_LEAK|KEYCLOAK_PORT|SPRING_LEAK|SERVER_PORT|COMPOSE_FILE|CERT_SCHEDULER|CERT_OUTBOUND)' "$WORK/compose.env"
assert "compose gets the secrets folder of the state" grep -qxF "DOKENE_SECRETS_DIR=$S/secrets" "$WORK/compose.env"
assert "every compose call names the project, the env file and all three files" grep -qF -- \
    "compose -p $UNIT_PROJECT --env-file $S/stack.env -f $ROOT_DIR/compose.yaml -f $OVERRIDE -f $S/compose.tenants.yaml config --quiet" "$STUB_LOG"

# ------------------------------------------------------------------------------
# the provider check (AC-9)
# ------------------------------------------------------------------------------
# write_env FILE AI_URL GRAPH_URL [EXTRA...]: a container as `docker inspect` prints it.
write_env() {
    local file="$1" ai="$2" graph="$3"; shift 3
    jq -n --arg ai "$ai" --arg graph "$graph" --arg key "$PROVIDER_TEST_API_KEY" '[{Image: "sha256:img", Config: {Env: ([
        "PATH=/usr/bin", "JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=75",
        "DOKENE_AI_PROVIDER=openai", "DOKENE_AI_OPENAI_API_KEY=\($key)", "DOKENE_AI_OPENAI_ADDITIONAL_TRUSTED_HOSTS=",
        "DOKENE_AI_OPENAI_BASE_URL=\($ai)", "DOKENE_INTEGRATION_WHATSAPP_GRAPH_BASE_URL=\($graph)",
        "DOKENE_INTEGRATION_SECRETS_SOURCE=local",
        "DOKENE_INTEGRATION_SECRETS_LOCAL_ENTRIES_0_VALUE=CERT-APP-SECRET-SYNTHETIC",
        "DOKENE_INTEGRATION_SECRETS_LOCAL_ENTRIES_1_VALUE=CERT-VERIFY-SYNTHETIC",
        "DOKENE_INTEGRATION_WHATSAPP_APP_SECRET_REF=cert-app-secret",
        "DOKENE_INTEGRATION_WHATSAPP_VERIFY_TOKEN_REF=cert-verify"] + $ARGS.positional)}}]' --args "$@" > "$file"
}
printf '[{"Config": {"Env": ["PATH=/usr/bin", "JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=75"]}}]\n' > "$STUB_FIXTURES/image.json"
# The rendered model lists the names of the good containers, for both services.
write_env "$WORK/names.json" x y
jq '[.[0].Config.Env[] | split("=")[0] | {key: ., value: ""}] | from_entries
    | {services: {backend: {environment: .}, "backend-b": {environment: .}}}' "$WORK/names.json" > "$STUB_FIXTURES/model.json"
good() {
    write_env "$STUB_FIXTURES/inspect-cid-a.json" http://127.0.0.1:18081/v1 http://127.0.0.1:18080
    write_env "$STUB_FIXTURES/inspect-cid-b.json" http://127.0.0.1:18091/v1 http://127.0.0.1:18090
}
check() { ( export PATH="$STUB:$PATH"; cs_provider_check ) 2> "$WORK/check.err"; }

# list NAME: the rendered model lists NAME on both backends, so only the rule under test can fail it.
list() {
    cp "$STUB_FIXTURES/model.json" "$WORK/model.bak"
    jq --arg n "$1" '.services.backend.environment[$n] = "" | .services["backend-b"].environment[$n] = ""' \
        "$WORK/model.bak" > "$STUB_FIXTURES/model.json"
}
unlist() { cp "$WORK/model.bak" "$STUB_FIXTURES/model.json"; }

good
assert "the provider check passes on the fixed values" check
# The real model and the real container both hold generated passwords.
cp "$STUB_FIXTURES/model.json" "$WORK/model.plain"
jq '.services.postgres.environment.POSTGRES_PASSWORD = "ARGV-MARKER-MODEL"' "$WORK/model.plain" > "$STUB_FIXTURES/model.json"
list DOKENE_DB_PASSWORD
write_env "$STUB_FIXTURES/inspect-cid-a.json" http://127.0.0.1:18081/v1 http://127.0.0.1:18080 "DOKENE_DB_PASSWORD=ARGV-MARKER-CONTAINER"
( export PATH="$STUB:$PATH" STUB_JQ_LOG="$WORK/jq.argv"; cs_provider_check ) 2> "$WORK/check.err"
assert "the provider check passes with passwords in the model and the container" test $? -eq 0
assert "the provider check ran jq" test -s "$WORK/jq.argv"
refute "no value of the model or of a container is an argument of jq" grep -q 'ARGV-MARKER' "$WORK/jq.argv"
cp "$WORK/model.plain" "$STUB_FIXTURES/model.json"; good
list DOKENE_AI_OPENAI_BASEURL
write_env "$STUB_FIXTURES/inspect-cid-a.json" http://127.0.0.1:18081/v1 http://127.0.0.1:18080 "DOKENE_AI_OPENAI_BASEURL=https://api.openai.com/v1"
refute "a listed second spelling of a provider name fails the check" check
assert "the reason names the second spelling" grep -q 'second spelling' "$WORK/check.err"
unlist; good
list SPRING_APPLICATION_JSON
write_env "$STUB_FIXTURES/inspect-cid-b.json" http://127.0.0.1:18091/v1 http://127.0.0.1:18090 'SPRING_APPLICATION_JSON={}'
refute "a listed SPRING_APPLICATION_JSON fails the check" check
assert "the reason names the configuration loader" grep -q 'loads configuration' "$WORK/check.err"
unlist; good
list SPRING_CONFIG_ADDITIONAL_LOCATION
write_env "$STUB_FIXTURES/inspect-cid-a.json" http://127.0.0.1:18081/v1 http://127.0.0.1:18080 'SPRING_CONFIG_ADDITIONAL_LOCATION=/tmp/x.yml'
refute "a listed SPRING_CONFIG name fails the check" check
unlist; good
jq '.[0].Config.Env |= map(if startswith("JAVA_TOOL_OPTIONS=") then . + " -Ddokene.ai.openai.base-url=https://api.openai.com/v1" else . end)' \
    "$STUB_FIXTURES/inspect-cid-a.json" > "$WORK/jto.json" && cp "$WORK/jto.json" "$STUB_FIXTURES/inspect-cid-a.json"
refute "an image variable with another value, such as JAVA_TOOL_OPTIONS, fails the check" check
assert "the reason names the image" grep -q 'JAVA_TOOL_OPTIONS differs from the image' "$WORK/check.err"
good
write_env "$STUB_FIXTURES/inspect-cid-b.json" http://127.0.0.1:18081/v1 http://127.0.0.1:18090
refute "instance B on instance A's AI port fails the check" check
good; write_env "$STUB_FIXTURES/inspect-cid-a.json" https://api.openai.com/v1 http://127.0.0.1:18080
refute "a live AI URL fails the check" check
refute "the failure message does not print a value" grep -q 'api.openai.com' "$WORK/check.err"
good; write_env "$STUB_FIXTURES/inspect-cid-a.json" http://127.0.0.1:18081/v1 ""
refute "a blank Graph URL fails the check" check
good; write_env "$STUB_FIXTURES/inspect-cid-b.json" http://127.0.0.1:18091/v1 https://graph.facebook.com
refute "the live Graph URL fails the check" check
good; write_env "$STUB_FIXTURES/inspect-cid-a.json" http://127.0.0.1:18081/v1 http://127.0.0.1:18080 "DOKENE_AI_OPENAI_BASEURL=https://api.openai.com/v1"
refute "an environment name the compose model does not list fails the check" check
good; write_env "$STUB_FIXTURES/inspect-cid-a.json" http://127.0.0.1:18081/v1 http://127.0.0.1:18080 "DOKENE_INTEGRATION_SECRETS_LOCAL_ENTRIES_2_VALUE=EAAG-real-looking-token"
jq '.services.backend.environment += {"DOKENE_INTEGRATION_SECRETS_LOCAL_ENTRIES_2_VALUE": ""}' "$STUB_FIXTURES/model.json" > "$WORK/model2.json"
cp "$STUB_FIXTURES/model.json" "$WORK/model.bak"; cp "$WORK/model2.json" "$STUB_FIXTURES/model.json"
refute "a secret entry that is not synthetic fails the check" check
cp "$WORK/model.bak" "$STUB_FIXTURES/model.json"
good; jq '.[0].Config.Env |= map(select(startswith("DOKENE_AI_OPENAI_API_KEY=") | not) + "") | .[0].Config.Env += ["DOKENE_AI_OPENAI_API_KEY=sk-other"]' \
    "$STUB_FIXTURES/inspect-cid-b.json" > "$WORK/other-key.json" && cp "$WORK/other-key.json" "$STUB_FIXTURES/inspect-cid-b.json"
refute "another AI key fails the check" check
good
( export PATH="$STUB:$PATH" STUB_NO_CONTAINERS=1; cs_provider_check ) 2>/dev/null
refute "a missing container fails the check" test $? -eq 0

# A failed check stops both backends and the command exits 3.
good; write_env "$STUB_FIXTURES/inspect-cid-a.json" https://api.openai.com/v1 http://127.0.0.1:18080
: > "$STUB_LOG"
( export PATH="$STUB:$PATH"; cs_provider_enforce ) 2>/dev/null
assert "a failed provider check exits 3" test $? -eq 3
assert "a failed provider check stops both backends" grep -qE ' stop( -t [0-9]+)? backend backend-b$' "$STUB_LOG"

# ------------------------------------------------------------------------------
# the rendered model (AC-1, AC-3, AC-4, AC-9): needs the real compose CLI, no daemon
# ------------------------------------------------------------------------------
if command -v docker >/dev/null 2>&1 && docker compose version >/dev/null 2>&1; then
    CS_STATE="$S"
    CERT_SCHEDULER=false CERT_SCHEDULER_INTERVAL=15s CERT_OUTBOUND=false CERT_SEND_RATE=30 cs_read_switches
    cs_save_switches "$S"
    MODEL="$WORK/model.rendered.json"
    (
        export DOKENE_AI_OPENAI_BASE_URL=https://api.openai.com/v1 DOKENE_AI_OPENAI_API_KEY=sk-leak SERVER_PORT=9999
        export DOKENE_INTEGRATION_SECRETS_SOURCE=vault CERT_OUTBOUND=true DOKENE_DB_HOST_PORT=6000 DOKENE_CERT_DB_PORT=7000
        cs_compose config --format json
    ) > "$MODEL" 2> "$WORK/model.err"
    assert "the three files render as one model" test -s "$MODEL"
    # q [JQ_OPTIONS...] FILTER: true when the filter holds on the rendered model.
    q() { jq -e "$@" "$MODEL" >/dev/null; }
    # The values that differ between the two backends on purpose; everything else must be equal.
    DIFF='["SERVER_PORT","DOKENE_PUBLIC_ORIGIN","DOKENE_FOLLOW_UP_SCHEDULER_WORKER_ID","DOKENE_AI_OPENAI_BASE_URL","DOKENE_INTEGRATION_WHATSAPP_GRAPH_BASE_URL"]'
    assert "backend-b has the environment of backend but for the listed differences" \
        q "(.services.backend.environment | delpaths([$DIFF[] | [.]])) == (.services[\"backend-b\"].environment | delpaths([$DIFF[] | [.]]))"
    # Whole services, so a key added to `backend` in compose.yaml and not to `backend-b` fails here.
    assert "backend-b equals backend but for its build, its health check and the listed values" q "
        def same: del(.build, .pull_policy, .healthcheck) | .environment |= delpaths([$DIFF[] | [.]]);
        (.services.backend | same) == (.services[\"backend-b\"] | same)"
    assert "instance B listens on 8082 with its own origin" \
        q '.services["backend-b"].environment | .SERVER_PORT == "8082" and .DOKENE_PUBLIC_ORIGIN == "http://localhost:8082"'
    assert "instance A keeps the default port and origin" \
        q '.services.backend.environment | (has("SERVER_PORT") | not) and .DOKENE_PUBLIC_ORIGIN == "http://localhost:8080"'
    assert "the worker ids are cert-a and cert-b" \
        q '.services.backend.environment.DOKENE_FOLLOW_UP_SCHEDULER_WORKER_ID == "cert-a" and .services["backend-b"].environment.DOKENE_FOLLOW_UP_SCHEDULER_WORKER_ID == "cert-b"'
    assert "the caller's shell cannot change a provider value" q --arg key "$PROVIDER_TEST_API_KEY" '
        .services.backend.environment as $a | .services["backend-b"].environment as $b
        | $a.DOKENE_AI_OPENAI_BASE_URL == "http://127.0.0.1:18081/v1" and $b.DOKENE_AI_OPENAI_BASE_URL == "http://127.0.0.1:18091/v1"
        and $a.DOKENE_INTEGRATION_WHATSAPP_GRAPH_BASE_URL == "http://127.0.0.1:18080"
        and $b.DOKENE_INTEGRATION_WHATSAPP_GRAPH_BASE_URL == "http://127.0.0.1:18090"
        and ([$a, $b] | all(.DOKENE_AI_OPENAI_API_KEY == $key and .DOKENE_AI_PROVIDER == "openai"
            and .DOKENE_AI_OPENAI_ADDITIONAL_TRUSTED_HOSTS == "" and .DOKENE_INTEGRATION_SECRETS_SOURCE == "local"))'
    assert "the switches come from the saved values, off on both" q '
        [.services.backend.environment, .services["backend-b"].environment] | all(
            .DOKENE_FOLLOW_UP_SCHEDULER_ENABLED == "false" and .DOKENE_ADMISSION_CANDIDATES_ENABLED == "false"
            and .DOKENE_MESSAGING_OUTBOUND_ENABLED == "false" and .DOKENE_FOLLOW_UP_SCHEDULER_INTERVAL == "15s"
            and .DOKENE_MESSAGING_SEND_RATE_PER_TENANT_PER_MINUTE == "30")'
    assert "neither backend is restarted by Docker and each gets 45 seconds to stop" \
        q '[.services.backend, .services["backend-b"]] | all(.restart == "no" and .stop_grace_period == "45s")'
    assert "instance B's health check probes 8082" q '.services["backend-b"].healthcheck.test | tostring | contains("127.0.0.1/8082")'
    assert "every published port binds to 127.0.0.1" q '[.services[].ports // [] | .[] | .host_ip] | length > 0 and all(. == "127.0.0.1")'
    assert "the bridge publishes 8080 and 8082" q '[.services["oidc-bridge"].ports[].published] | sort == ["8080", "8082"]'
    assert "PostgreSQL is published on 127.0.0.1:5432 when no port was set, whatever the caller's shell holds" \
        q '.services.postgres.ports == [.services.postgres.ports[0]] and (.services.postgres.ports[0] | .host_ip == "127.0.0.1" and .published == "5432" and .target == 5432)'
    ( CS_STATE="$S3"; cs_compose config --format json ) > "$WORK/model.port.json" 2>> "$WORK/model.err"
    qp() { jq -e "$@" "$WORK/model.port.json" >/dev/null; }
    assert "PostgreSQL is published on 127.0.0.1:5433 when that port was set" qp \
        '.services.postgres.ports[0] | .host_ip == "127.0.0.1" and .published == "5433" and .target == 5432'
    assert "inside the stack the database stays postgres:5432 with another host port" qp \
        '[.services.backend, .services["backend-b"], .services.migrate] | all(.environment.DOKENE_DB_URL == "jdbc:postgresql://postgres:5432/dokene_cert")'
    assert "the images are the :cert ones" q '
        .services.backend.image == "dokene-backend:cert" and .services.migrate.image == "dokene-backend:cert"
        and .services.keycloak.image == "dokene-keycloak:cert" and .services.frontend.image == "dokene-frontend:cert"
        and .services["messaging-double"].image == "dokene-provider-doubles:cert" and .services["ai-double"].image == "dokene-provider-doubles:cert"'
    assert "the database volume carries the certification label" q '.volumes["dokene-postgres"].labels["io.dokene.certification"] == "true"'
    assert "both doubles share the bridge's network, are read only and drop every capability" q '
        [.services["messaging-double"], .services["ai-double"]] | all(.network_mode == "service:oidc-bridge"
            and .read_only == true and .cap_drop == ["ALL"] and (.security_opt | index("no-new-privileges:true") != null))'
    assert "each double writes into its own folder of the state" q --arg s "$S" '
        (.services["messaging-double"].volumes[0] | .source == "\($s)/doubles/messaging" and .target == "/stub")
        and (.services["ai-double"].volumes[0] | .source == "\($s)/doubles/ai" and .target == "/stub")'
    assert "both backends wait for both doubles" q '
        [.services.backend, .services["backend-b"]] | all(.depends_on | has("messaging-double") and has("ai-double"))'

    # The tenant secrets land on both backends once the seed has filled the generated override.
    cs_write_tenant_override "$S" a0000000-0000-4000-8000-000000000001 b0000000-0000-4000-8000-000000000002
    cs_compose config --format json > "$MODEL" 2>> "$WORK/model.err"
    assert "both backends get both tenants' synthetic token entries" q '
        [.services.backend.environment, .services["backend-b"].environment] | all(
            .DOKENE_INTEGRATION_SECRETS_LOCAL_ENTRIES_2_TENANT_ID == "a0000000-0000-4000-8000-000000000001"
            and .DOKENE_INTEGRATION_SECRETS_LOCAL_ENTRIES_2_VALUE == "CERT-TOKEN-A-SYNTHETIC"
            and .DOKENE_INTEGRATION_SECRETS_LOCAL_ENTRIES_3_TENANT_ID == "b0000000-0000-4000-8000-000000000002"
            and .DOKENE_INTEGRATION_SECRETS_LOCAL_ENTRIES_3_VALUE == "CERT-TOKEN-B-SYNTHETIC")'
    refute "a tenant id that is not a UUID is not written" cs_write_tenant_override "$S" 'x: y' b0000000-0000-4000-8000-000000000002
else
    skip "rendered model cases: the docker compose CLI is not here"
fi

assert "the image pins hold with the new files" "$ROOT_DIR/scripts/check-image-pins.sh" \
    "$ROOT_DIR/infra/docker/certification" "$ROOT_DIR/infra/docker/provider-doubles" "$ROOT_DIR/infra/docker/backend" "$ROOT_DIR/scripts"

printf '\n'
if [ "$FAILURES" -gt 0 ]; then
    printf '%s check(s) failed\n' "$FAILURES"
    exit 1
fi
printf 'all checks passed\n'
