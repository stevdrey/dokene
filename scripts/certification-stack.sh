#!/usr/bin/env bash
# ABOUTME: Starts, proves and removes the certification stack (issue 564): two backends on one database, two fixture
# ABOUTME: tenants and both offline provider doubles, in a compose project of its own with generated state.
# ==============================================================================
# certification-stack.sh - a throwaway stack with two backend instances (spec 0029)
#
# Usage:
#   ./scripts/certification-stack.sh up [--no-build]
#   ./scripts/certification-stack.sh smoke
#   ./scripts/certification-stack.sh status
#   ./scripts/certification-stack.sh stop a|b
#   ./scripts/certification-stack.sh kill a|b
#   ./scripts/certification-stack.sh start a|b
#   ./scripts/certification-stack.sh switches
#   ./scripts/certification-stack.sh logs [service|doubles]
#   ./scripts/certification-stack.sh down
#   ./scripts/certification-stack.sh help
#
# up        checks the tools and the host ports, generates every password and key under .certification/<project>/,
#           starts the stack, adds instance B's addresses to the Keycloak client, checks the fixed provider values,
#           seeds both tenants and writes their ids to .certification/<project>/ids.
# smoke     proves the stack: one PASS or FAIL line per check.
# status    prints ready or not ready, the health of each instance, the switches each one runs with and the host
#           port of the database.
# stop      stops one instance with a normal shutdown; kill ends it at once; start brings the same container back.
# switches  saves the CERT_ values given and recreates both backends with them. Sessions are lost.
# logs      container logs, or with `doubles` the request log of both provider doubles.
# down      removes the project's containers, network, volume and its .certification/<project>/ folder.
#
# Instance A answers on http://localhost:8080 and instance B on http://localhost:8082. The development stack must be
# down while this one runs, because the host ports are the same. Only the database host port can be moved.
#
# Environment (read by this script only; nothing is read from .env or .secrets):
#   DOKENE_CERT_PROJECT         compose project (default dokene-cert; must end in -cert)
#   DOKENE_CERT_WAIT_TIMEOUT    seconds to wait for health (default 240)
#   DOKENE_CERT_DB_PORT         host port of PostgreSQL, 1024 to 65535 (default 5432); read by `up` only and saved
#   CERT_SCHEDULER              true or false (default false): the follow up scheduler of both instances
#   CERT_SCHEDULER_INTERVAL     a duration such as 15s (default 15s)
#   CERT_OUTBOUND               true or false (default false): the global outbound switch of both instances
#   CERT_SEND_RATE              1 to 30 (default 30): sends per tenant per minute
# Only `up` and `switches` read the CERT_ variables; every other command uses the saved values.
#
# Exit codes: 0 done, 1 failed, 2 a refusal (bad name or value, busy port, stack not ready), 3 a provider value of a
# running backend differs from the fixed one, 4 the project already exists.
#
# Needs bash 4 or newer, Docker with Compose 2.24 or newer, curl, jq and openssl.
# ==============================================================================

set -uo pipefail
umask 077

# Before the library is read, so an old bash stops with a message that explains itself.
if [ "${BASH_VERSINFO[0]}" -lt 4 ]; then
    printf 'certification-stack: bash 4 or newer is required (this is bash %s)\n' "$BASH_VERSION" >&2
    exit 2
fi

CS_ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=scripts/lib/certification-stack.sh
. "$CS_ROOT_DIR/scripts/lib/certification-stack.sh"

usage() {
    awk '/^# ABOUTME:/ { next } NR > 1 && /^#/ { print; if (/^# =+$/ && ++rules == 2) exit } NR > 1 && !/^#/ { exit }' \
        "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
}

# select_project: sets CS_PROJECT and CS_STATE, or refuses a name this script may not touch.
select_project() {
    CS_PROJECT="${DOKENE_CERT_PROJECT:-dokene-cert}"
    cs_valid_project "$CS_PROJECT" \
        || cs_die "$CS_EXIT_USAGE" "the project name must match ^[a-z0-9][a-z0-9_-]*-cert\$"
    CS_STATE="$CS_STATE_ROOT/$CS_PROJECT"
}

take_lock() {
    cs_lock
    case $? in
        0) ;;
        2) cs_die 1 "another up, switches or down of $CS_PROJECT is running (lock $CS_STATE_ROOT/$CS_PROJECT.lock)" ;;
        *) cs_die 1 "could not create $CS_STATE_ROOT" ;;
    esac
}

require_stack() {
    [ -f "$CS_STATE/stack.env" ] || cs_die 1 "no stack named $CS_PROJECT; run 'up' first"
}

# instance_arg COMMAND [a|b]: sets INSTANCE_SERVICE.
instance_arg() {
    INSTANCE_SERVICE="$(cs_service "${2:-}")" || cs_die "$CS_EXIT_USAGE" "usage: $1 a|b"
}

# print_status: the state line and, per instance, its health and the switches its container really has.
print_status() {
    local instance service container env
    for instance in a b; do
        service="$(cs_service "$instance")"
        container="$(cs_container "$service")"
        env="$([ -n "$container" ] && docker inspect "$container" 2>/dev/null | jq -r '
            (.[0].Config.Env // [] | map(. as $e | ($e | index("=")) as $p | {key: $e[:$p], value: $e[$p + 1:]}) | from_entries) as $e
            | "scheduler=\($e.DOKENE_FOLLOW_UP_SCHEDULER_ENABLED // "?") interval=\($e.DOKENE_FOLLOW_UP_SCHEDULER_INTERVAL // "?") outbound=\($e.DOKENE_MESSAGING_OUTBOUND_ENABLED // "?") send-rate=\($e.DOKENE_MESSAGING_SEND_RATE_PER_TENANT_PER_MINUTE // "?")"' 2>/dev/null)"
        printf 'instance %s (%s, %s): %s %s\n' "$instance" "$service" "$(cs_url "$instance")" "$(cs_health "$service")" "${env:-}"
    done
    printf 'database: localhost:%s\n' "$(cs_db_port)"
}

cmd_up() {
    local build=1 port
    case "${1:-}" in
        "") ;;
        --no-build) build="" ;;
        *) cs_die "$CS_EXIT_USAGE" "usage: up [--no-build]" ;;
    esac
    select_project
    cs_read_switches || exit "$CS_EXIT_USAGE"
    cs_read_db_port || exit "$CS_EXIT_USAGE"
    cs_require_tools
    take_lock
    local found
    found="$(cs_volume_list)" || cs_die 1 "could not ask Docker whether the project $CS_PROJECT has a database volume"
    [ -z "$found" ] || cs_die "$CS_EXIT_EXISTS" "the project $CS_PROJECT already has a database volume; run 'down' first"
    [ ! -e "$CS_STATE" ] || cs_die "$CS_EXIT_EXISTS" "$CS_STATE is left from an earlier run; run 'down' first"
    for port in $(cs_host_ports); do
        cs_port_busy "$port" || continue
        [ "$port" = "$CS_DB_PORT" ] && cs_die "$CS_EXIT_USAGE" \
            "host port $port is already in use; stop what listens there, or set DOKENE_CERT_DB_PORT to publish PostgreSQL on a free port"
        cs_die "$CS_EXIT_USAGE" \
            "host port $port is already in use; stop what listens there (the development stack uses the same ports)"
    done

    cs_generate_state "$CS_STATE" && cs_save_switches "$CS_STATE" && cs_write_double_controls "$CS_STATE" \
        || cs_die 1 "could not write the state under $CS_STATE"
    cs_work

    if [ -n "$build" ]; then
        cs_compose build >&2 || cs_die 1 "the image build failed"
    fi
    # Everything but the frontend, which waits for instance A. Compose waits for the database, Keycloak, the bridge,
    # the migrate job and both doubles before it starts the backends.
    cs_compose up -d --no-build postgres keycloak oidc-bridge migrate messaging-double ai-double backend backend-b >&2 \
        || { cs_compose logs --no-color --tail 40 migrate >&2; cs_die 1 "the stack did not start; the containers are left for inspection"; }
    if ! cs_wait_healthy backend backend-b; then
        cs_report_failed_start
        exit 1
    fi
    cs_compose up -d --no-build --no-deps frontend >&2 || cs_die 1 "the frontend did not start"

    cs_provider_enforce
    cs_seed || cs_die 1 "the seed failed; the containers are left for inspection, run 'down' before the next 'up'"
    cs_provider_enforce

    printf 'ready\n'
    print_status
    printf 'ids: %s\n' "$CS_STATE/ids"
}

cmd_smoke() {
    select_project
    cs_require_tools
    cs_ready_basic || cs_die "$CS_EXIT_USAGE" "the stack $CS_PROJECT is not ready; see 'status'"
    cs_provider_enforce
    cs_work
    cs_smoke
}

cmd_status() {
    select_project
    if [ ! -f "$CS_STATE/stack.env" ]; then
        printf 'not ready\nno stack named %s\n' "$CS_PROJECT"
        return 1
    fi
    cs_require_tools
    if cs_ready; then
        printf 'ready\n'; print_status
        return 0
    fi
    printf 'not ready\n'; print_status
    return 1
}

cmd_stop() {
    instance_arg stop "${1:-}"
    select_project; require_stack; cs_require_tools
    cs_compose stop "$INSTANCE_SERVICE" >&2 || cs_die 1 "$INSTANCE_SERVICE could not be stopped"
}

cmd_kill() {
    instance_arg kill "${1:-}"
    select_project; require_stack; cs_require_tools
    cs_compose kill "$INSTANCE_SERVICE" >&2 || cs_die 1 "$INSTANCE_SERVICE could not be killed"
}

cmd_start() {
    instance_arg start "${1:-}"
    select_project; require_stack; cs_require_tools
    # `start` brings the same container back; it never recreates one.
    cs_compose start "$INSTANCE_SERVICE" >&2 || cs_die 1 "$INSTANCE_SERVICE could not be started"
    if ! cs_wait_healthy "$INSTANCE_SERVICE"; then
        cs_report_failed_start
        exit 1
    fi
}

# switches_failed SCHEDULER INTERVAL OUTBOUND RATE: after a failed change, stops both backends, so the two never run
# with different switches, and saves the earlier values again, so a refused value does not stay saved.
switches_failed() {
    cs_compose stop backend backend-b >/dev/null 2>&1
    CS_SW_SCHEDULER="$1"; CS_SW_INTERVAL="$2"; CS_SW_OUTBOUND="$3"; CS_SW_RATE="$4"
    cs_save_switches "$CS_STATE" || cs_log "certification-stack: could not save the earlier switches again"
}

cmd_switches() {
    local before sw_scheduler sw_interval sw_outbound sw_rate
    select_project
    # A first read without the lock, so a bad value is refused with exit 2 even while another run holds the lock.
    cs_read_switches "$CS_STATE" || exit "$CS_EXIT_USAGE"
    take_lock
    require_stack
    cs_require_tools
    # The earlier values, read under the lock, in case the backends do not come back with the changed ones.
    before="$(unset CERT_SCHEDULER CERT_SCHEDULER_INTERVAL CERT_OUTBOUND CERT_SEND_RATE; cs_read_switches "$CS_STATE" \
        && printf '%s %s %s %s' "$CS_SW_SCHEDULER" "$CS_SW_INTERVAL" "$CS_SW_OUTBOUND" "$CS_SW_RATE")" \
        || cs_die 1 "could not read the saved switches"
    read -r sw_scheduler sw_interval sw_outbound sw_rate <<< "$before"
    cs_read_switches "$CS_STATE" || exit "$CS_EXIT_USAGE"
    cs_save_switches "$CS_STATE" || cs_die 1 "could not save the switches"
    # --no-deps: recreating keycloak loses the realm, and recreating oidc-bridge leaves both backends and both
    # doubles in a dead network.
    if ! cs_compose up -d --no-build --no-deps --force-recreate backend backend-b >&2; then
        switches_failed "$sw_scheduler" "$sw_interval" "$sw_outbound" "$sw_rate"
        cs_die 1 "the backends could not be recreated; both are stopped and the earlier switches are saved again"
    fi
    if ! cs_wait_healthy backend backend-b; then
        cs_report_failed_start
        switches_failed "$sw_scheduler" "$sw_interval" "$sw_outbound" "$sw_rate"
        cs_die 1 "both backends are stopped and the earlier switches are saved again; run 'switches' to start them"
    fi
    cs_provider_enforce
    print_status
}

cmd_logs() {
    select_project; require_stack
    if [ "${1:-}" = doubles ]; then
        local kind
        for kind in messaging ai; do
            printf '== %s double: %s\n' "$kind" "$CS_STATE/doubles/$kind/requests.log"
            cat "$CS_STATE/doubles/$kind/requests.log" 2>/dev/null
        done
        return 0
    fi
    cs_require_tools
    cs_compose logs --no-color "$@"
}

cmd_down() {
    local found own containers networks
    select_project
    cs_require_tools
    take_lock
    found="$(cs_volume_list)" || cs_die 1 "could not ask Docker whether the project $CS_PROJECT has a database volume"
    if [ -n "$found" ]; then
        own="$(cs_volume_list --filter "label=$CS_LABEL")" || cs_die 1 "could not ask Docker for the volume's label"
        [ -n "$own" ] || cs_die "$CS_EXIT_USAGE" \
            "the volume $found does not carry the label $CS_LABEL, so this script did not make it; nothing was removed"
    fi
    # By the compose project label, so a stack whose state folder is gone, or whose `up` failed before a volume
    # existed, is removed too.
    containers="$(docker ps -a -q --filter "label=com.docker.compose.project=$CS_PROJECT")" \
        || cs_die 1 "could not list the containers of $CS_PROJECT"
    # The labelled volume or the state folder of this checkout shows that this script made the project. With
    # neither, the containers may belong to another compose project that happens to have this name.
    if [ -n "$containers" ] && [ -z "$found" ] && [ ! -f "$CS_STATE/stack.env" ]; then
        cs_die "$CS_EXIT_USAGE" "the project $CS_PROJECT has containers, but no volume with the label $CS_LABEL and no state folder $CS_STATE, so nothing shows that this script made them; nothing was removed"
    fi
    if [ -n "$containers" ]; then
        # shellcheck disable=SC2086
        docker rm -f -v $containers >/dev/null || cs_die 1 "could not remove the containers of $CS_PROJECT"
    fi
    networks="$(docker network ls -q --filter "label=com.docker.compose.project=$CS_PROJECT")" \
        || cs_die 1 "could not list the networks of $CS_PROJECT"
    if [ -n "$networks" ]; then
        # shellcheck disable=SC2086
        docker network rm $networks >/dev/null || cs_die 1 "could not remove the network of $CS_PROJECT"
    fi
    if [ -n "$found" ]; then
        docker volume rm "$found" >/dev/null || cs_die 1 "could not remove the volume $found"
    fi
    rm -rf -- "${CS_STATE_ROOT:?}/$CS_PROJECT" || cs_die 1 "could not remove $CS_STATE"
    printf 'removed %s\n' "$CS_PROJECT"
}

command="${1:-help}"
[ "$#" -gt 0 ] && shift
cs_install_traps

case "$command" in
    up)       cmd_up "$@" ;;
    smoke)    cmd_smoke "$@" ;;
    status)   cmd_status "$@" ;;
    stop)     cmd_stop "$@" ;;
    kill)     cmd_kill "$@" ;;
    start)    cmd_start "$@" ;;
    switches) cmd_switches "$@" ;;
    logs)     cmd_logs "$@" ;;
    down)     cmd_down "$@" ;;
    help | -h | --help) usage ;;
    *) usage >&2; exit "$CS_EXIT_USAGE" ;;
esac
