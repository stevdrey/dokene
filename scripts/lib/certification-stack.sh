# shellcheck shell=bash
# ABOUTME: Helpers for scripts/certification-stack.sh (issue 564): generated state, the clean compose wrapper, the
# ABOUTME: provider check, Keycloak admin calls, the seed of both tenants and the smoke checks. Synthetic data only.
#
# Source it from a script that has set CS_ROOT_DIR (the repository root). The commands set CS_PROJECT and CS_STATE.
# Nothing here prints a password, a token or a key: messages name variables, never their values.

CS_EXIT_USAGE=2      # a refusal: bad name, bad value, busy port, stack not ready
CS_EXIT_PROVIDER=3   # a provider value of a running backend differs from the fixed one
CS_EXIT_EXISTS=4     # the project already exists

CS_STATE_ROOT="$CS_ROOT_DIR/.certification"
CS_OVERRIDE="$CS_ROOT_DIR/infra/docker/certification/compose.certification.yaml"
CS_FIXTURES_DIR="$CS_ROOT_DIR/infra/docker/provider-doubles/fixtures"
# The label compose.certification.yaml puts on the database volume; `down` deletes no volume without it.
CS_LABEL='io.dokene.certification=true'
# The host ports that cannot be moved: the frontend, both instances and Keycloak. The database host port is CS_DB_PORT.
CS_FIXED_PORTS='5173 8080 8081 8082'
CS_DB_PORT=5432
CS_URL_A='http://localhost:8080'
CS_URL_B='http://localhost:8082'
CS_KEYCLOAK_URL='http://localhost:8081'

# Fixed synthetic fixture values (spec 0029, Value sourcing).
CS_TENANT_A_NAME='Cert Café Norte'
CS_TENANT_B_NAME='Cert Café Sur'
CS_PN_A=100000000000001; CS_WABA_A=200000000000001
CS_PN_B=100000000000002; CS_WABA_B=200000000000002
CS_TOKEN_REF_A=cert-token-a; CS_TOKEN_A=CERT-TOKEN-A-SYNTHETIC
CS_TOKEN_REF_B=cert-token-b; CS_TOKEN_B=CERT-TOKEN-B-SYNTHETIC
CS_TEMPLATE_NAME=cert_general_follow_up

CS_PROJECT=""
CS_STATE=""
CS_LOCK_DIR=""
CS_WORK=""
# Set while smoke has instance B stopped, so an interrupted run starts it again.
CS_RESTART_B=""

# PROVIDER_TEST_API_KEY and provider_test_url_ok.
# shellcheck source=scripts/lib/provider-test-double.sh
. "$CS_ROOT_DIR/scripts/lib/provider-test-double.sh"
# bff_login and header_value; also turns `curl` into the wrapper that keeps headers and URLs off its command line.
# shellcheck source=scripts/lib/bff-login.sh
. "$CS_ROOT_DIR/scripts/lib/bff-login.sh"

cs_log() { printf '%s\n' "$*" >&2; }
cs_die() { local code="$1"; shift; printf 'certification-stack: %s\n' "$*" >&2; exit "$code"; }

cs_require_tools() {
    local tool
    for tool in docker jq openssl; do
        command -v "$tool" >/dev/null 2>&1 || cs_die "$CS_EXIT_USAGE" "$tool is required but was not found on PATH"
    done
    curl_installed || cs_die "$CS_EXIT_USAGE" "curl is required but was not found on PATH"
}

cs_valid_project() { [[ "$1" =~ ^[a-z0-9][a-z0-9_-]*-cert$ ]]; }

# cs_write_private FILE MODE: writes standard input to FILE, which is never readable by others even for an instant.
cs_write_private() {
    local file="$1" mode="$2"
    local tmp="$file.tmp.$$"
    # Written beside the target and moved into place, so a failed write leaves the earlier file whole.
    ( umask 077; rm -f -- "$tmp" || exit; set -o noclobber; cat > "$tmp" ) && chmod "$mode" "$tmp" && mv -f -- "$tmp" "$file" \
        || { rm -f -- "$tmp"; return 1; }
}

cs_cleanup() {
    local status=$?
    trap - EXIT
    [ -n "$CS_RESTART_B" ] && cs_compose start backend-b >/dev/null 2>&1
    [ -n "$CS_WORK" ] && rm -rf -- "$CS_WORK"
    # Also drops a state root that only ever held the lock, so a refused run leaves nothing behind.
    [ -n "$CS_LOCK_DIR" ] && rmdir -- "$CS_LOCK_DIR" "$CS_STATE_ROOT" 2>/dev/null
    exit "$status"
}

cs_install_traps() {
    trap cs_cleanup EXIT
    trap 'exit 129' HUP
    trap 'exit 130' INT
    trap 'exit 143' TERM
}

# cs_work: creates the run's private temporary directory once. It holds cookie jars and response files.
cs_work() {
    [ -n "$CS_WORK" ] && return 0
    CS_WORK="$(umask 077 && mktemp -d "${TMPDIR:-/tmp}/dokene-cert.XXXXXXXX")" \
        || cs_die 1 "could not create a private temporary directory"
}

# cs_lock: makes this run the only up, switches or down of the project until it exits. Creating a directory either
# succeeds or fails as one step, which is what makes it a lock. Returns 2 when another run holds it.
cs_lock() {
    local lock="$CS_STATE_ROOT/$CS_PROJECT.lock"
    ( umask 077 && mkdir -p "$CS_STATE_ROOT" ) && chmod 700 "$CS_STATE_ROOT" || return 1
    mkdir "$lock" 2>/dev/null || return 2
    CS_LOCK_DIR="$lock"
}

# --- state

# cs_env_get STATE NAME: the value of NAME in the stack's env file.
cs_env_get() { sed -n "s/^$2=//p" "$1/stack.env" | head -n 1; }

# cs_generate_state DIR: the env file, the two secret files, the empty tenant override and the doubles' folders of
# one stack, every secret random. Secrets are written with shell builtins, never as a command argument.
cs_generate_state() {
    local state="$1" bootstrap migration runtime signing_key keycloak client owner operator viewer owner_b operator_b
    ( umask 077 && mkdir -p "$state/secrets" "$state/doubles/messaging" "$state/doubles/ai" ) || return 1
    chmod 700 "$state" "$state/secrets" "$state/doubles" "$state/doubles/messaging" "$state/doubles/ai" || return 1
    bootstrap="$(openssl rand -hex 16)" && migration="$(openssl rand -hex 16)" && runtime="$(openssl rand -hex 16)" \
        && signing_key="$(openssl rand -hex 32)" && keycloak="$(openssl rand -hex 16)" && client="$(openssl rand -hex 16)" \
        && owner="$(openssl rand -hex 16)" && operator="$(openssl rand -hex 16)" && viewer="$(openssl rand -hex 16)" \
        && owner_b="$(openssl rand -hex 16)" && operator_b="$(openssl rand -hex 16)" \
        || return 1
    {
        printf 'DOKENE_DB_NAME=dokene_cert\n'
        # The name compose.yaml already reads for the published port; inside the stack the database stays postgres:5432.
        printf 'DOKENE_DB_HOST_PORT=%s\n' "$CS_DB_PORT"
        printf 'DOKENE_DB_BOOTSTRAP_USERNAME=dokene_admin\n'
        printf 'DOKENE_DB_BOOTSTRAP_PASSWORD=%s\n' "$bootstrap"
        printf 'DOKENE_DB_MIGRATION_PASSWORD=%s\n' "$migration"
        printf 'DOKENE_DB_RUNTIME_PASSWORD=%s\n' "$runtime"
        printf 'DOKENE_DB_PASSWORD=%s\n' "$runtime"
        printf 'DOKENE_TENANT_CONTEXT_KEY_ID=default\n'
        printf 'KC_BOOTSTRAP_ADMIN_USERNAME=admin\n'
        printf 'KC_BOOTSTRAP_ADMIN_PASSWORD=%s\n' "$keycloak"
        printf 'SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_DOKENE_CLIENT_SECRET=%s\n' "$client"
        printf 'DOKENE_TEST_OWNER_PASSWORD=%s\n' "$owner"
        printf 'DOKENE_TEST_OPERATOR_PASSWORD=%s\n' "$operator"
        printf 'DOKENE_TEST_VIEWER_PASSWORD=%s\n' "$viewer"
        printf 'CERT_B_OWNER_PASSWORD=%s\n' "$owner_b"
        printf 'CERT_B_OPERATOR_PASSWORD=%s\n' "$operator_b"
        printf 'CERT_STATE_DIR=%s\n' "$(cd "$state" && pwd)"
        printf 'CERT_UID=%s\n' "$(id -u)"
        printf 'CERT_GID=%s\n' "$(id -g)"
        printf 'CERT_SCHEDULER=false\n'
        printf 'CERT_SCHEDULER_INTERVAL=15s\n'
        printf 'CERT_OUTBOUND=false\n'
        printf 'CERT_SEND_RATE=30\n'
    } | cs_write_private "$state/stack.env" 600 || return 1
    # Mode 444 so the container user can read the mounted files; the mode 700 directory keeps other host users out.
    printf '%s' "$migration" | cs_write_private "$state/secrets/DOKENE_DB_MIGRATION_PASSWORD" 444 || return 1
    printf '%s' "$signing_key" | cs_write_private "$state/secrets/DOKENE_TENANT_CONTEXT_SIGNING_KEY" 444 || return 1
    printf 'services: {}\n' | cs_write_private "$state/compose.tenants.yaml" 600
}

# cs_write_double_controls STATE: the control files both doubles read. A file baked into the image at /stub would be
# hidden by the mount, so the AI answers are copied here.
cs_write_double_controls() {
    local messaging="$1/doubles/messaging" ai="$1/doubles/ai"
    printf '%s,%s' "$CS_PN_A" "$CS_PN_B" > "$messaging/phones.list" \
        && printf 'customer_name,message_body' > "$messaging/params" \
        && printf 'approved' > "$messaging/templates" \
        && printf 'A=%s\nB=%s\n' "$CS_TOKEN_A" "$CS_TOKEN_B" > "$messaging/tokens" \
        && cp "$CS_FIXTURES_DIR/rec.json" "$CS_FIXTURES_DIR/draft.json" "$ai/"
}

# cs_write_tenant_override STATE TENANT_A TENANT_B: the generated second override with the tenant scoped secret
# entries, which need ids that exist only after the seed. Both backends get the same entries.
cs_write_tenant_override() {
    local state="$1" a="$2" b="$3" service uuid='^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    [[ "$a" =~ $uuid ]] && [[ "$b" =~ $uuid ]] || return 1
    {
        printf '# Generated by scripts/certification-stack.sh. Every value is synthetic.\nservices:\n'
        for service in backend backend-b; do
            printf '  %s:\n    environment:\n' "$service"
            printf '      DOKENE_INTEGRATION_SECRETS_LOCAL_ENTRIES_2_SCOPE: tenant\n'
            printf '      DOKENE_INTEGRATION_SECRETS_LOCAL_ENTRIES_2_TENANT_ID: %s\n' "$a"
            printf '      DOKENE_INTEGRATION_SECRETS_LOCAL_ENTRIES_2_REF: %s\n' "$CS_TOKEN_REF_A"
            printf '      DOKENE_INTEGRATION_SECRETS_LOCAL_ENTRIES_2_PURPOSE: WHATSAPP_ACCESS_TOKEN\n'
            printf '      DOKENE_INTEGRATION_SECRETS_LOCAL_ENTRIES_2_VALUE: %s\n' "$CS_TOKEN_A"
            printf '      DOKENE_INTEGRATION_SECRETS_LOCAL_ENTRIES_3_SCOPE: tenant\n'
            printf '      DOKENE_INTEGRATION_SECRETS_LOCAL_ENTRIES_3_TENANT_ID: %s\n' "$b"
            printf '      DOKENE_INTEGRATION_SECRETS_LOCAL_ENTRIES_3_REF: %s\n' "$CS_TOKEN_REF_B"
            printf '      DOKENE_INTEGRATION_SECRETS_LOCAL_ENTRIES_3_PURPOSE: WHATSAPP_ACCESS_TOKEN\n'
            printf '      DOKENE_INTEGRATION_SECRETS_LOCAL_ENTRIES_3_VALUE: %s\n' "$CS_TOKEN_B"
        done
    } | cs_write_private "$state/compose.tenants.yaml" 600
}

# --- switches

# cs_read_switches [STATE]: reads CERT_SCHEDULER, CERT_SCHEDULER_INTERVAL, CERT_OUTBOUND and CERT_SEND_RATE from the
# caller's environment into CS_SW_*. A variable that is not set keeps the value saved in STATE, or the default when
# there is none. Returns 2 and names the variable on a value outside the accepted ones.
cs_read_switches() {
    local state="${1:-}" saved
    CS_SW_SCHEDULER=false; CS_SW_INTERVAL=15s; CS_SW_OUTBOUND=false; CS_SW_RATE=30
    if [ -n "$state" ] && [ -f "$state/stack.env" ]; then
        saved="$(cs_env_get "$state" CERT_SCHEDULER)"; [ -n "$saved" ] && CS_SW_SCHEDULER="$saved"
        saved="$(cs_env_get "$state" CERT_SCHEDULER_INTERVAL)"; [ -n "$saved" ] && CS_SW_INTERVAL="$saved"
        saved="$(cs_env_get "$state" CERT_OUTBOUND)"; [ -n "$saved" ] && CS_SW_OUTBOUND="$saved"
        saved="$(cs_env_get "$state" CERT_SEND_RATE)"; [ -n "$saved" ] && CS_SW_RATE="$saved"
    fi
    CS_SW_SCHEDULER="${CERT_SCHEDULER-$CS_SW_SCHEDULER}"
    CS_SW_INTERVAL="${CERT_SCHEDULER_INTERVAL-$CS_SW_INTERVAL}"
    CS_SW_OUTBOUND="${CERT_OUTBOUND-$CS_SW_OUTBOUND}"
    CS_SW_RATE="${CERT_SEND_RATE-$CS_SW_RATE}"
    [[ "$CS_SW_SCHEDULER" =~ ^(true|false)$ ]] || { cs_log "certification-stack: CERT_SCHEDULER must be true or false"; return 2; }
    [[ "$CS_SW_OUTBOUND" =~ ^(true|false)$ ]] || { cs_log "certification-stack: CERT_OUTBOUND must be true or false"; return 2; }
    # Under 240 seconds: the backend refuses to start unless the interval plus twice its 30 second tick limit is
    # under its 5 minute stale limit.
    local seconds=0
    if [[ "$CS_SW_INTERVAL" =~ ^([1-9][0-9]{0,3})(s|m)$ ]]; then
        seconds="${BASH_REMATCH[1]}"; [ "${BASH_REMATCH[2]}" = m ] && seconds=$((seconds * 60))
    fi
    [ "$seconds" -ge 1 ] && [ "$seconds" -lt 240 ] \
        || { cs_log "certification-stack: CERT_SCHEDULER_INTERVAL must be a duration from 1s to 239s, such as 15s or 1m"; return 2; }
    [[ "$CS_SW_RATE" =~ ^[1-9][0-9]?$ ]] && [ "$CS_SW_RATE" -le 30 ] \
        || { cs_log "certification-stack: CERT_SEND_RATE must be a whole number from 1 to 30"; return 2; }
}

# cs_save_switches STATE: writes CS_SW_* into the env file and keeps every other line.
cs_save_switches() {
    local state="$1" kept
    kept="$(grep -vE '^CERT_(SCHEDULER|SCHEDULER_INTERVAL|OUTBOUND|SEND_RATE)=' "$state/stack.env")" || return 1
    {
        printf '%s\n' "$kept"
        printf 'CERT_SCHEDULER=%s\n' "$CS_SW_SCHEDULER"
        printf 'CERT_SCHEDULER_INTERVAL=%s\n' "$CS_SW_INTERVAL"
        printf 'CERT_OUTBOUND=%s\n' "$CS_SW_OUTBOUND"
        printf 'CERT_SEND_RATE=%s\n' "$CS_SW_RATE"
    } | cs_write_private "$state/stack.env" 600
}

# --- database host port

# cs_read_db_port: reads DOKENE_CERT_DB_PORT from the caller's environment into CS_DB_PORT, 5432 when it is not set.
# Returns 2 and names the variable on anything but a whole number from 1024 to 65535 that is not a fixed port.
cs_read_db_port() {
    local port="${DOKENE_CERT_DB_PORT-5432}" fixed
    if [[ "$port" =~ ^[1-9][0-9]{3,4}$ ]] && [ "$port" -ge 1024 ] && [ "$port" -le 65535 ]; then
        for fixed in $CS_FIXED_PORTS; do
            [ "$port" = "$fixed" ] || continue
            cs_log "certification-stack: DOKENE_CERT_DB_PORT must not be $fixed, which this stack publishes for another service"
            return 2
        done
        CS_DB_PORT="$port"
        return 0
    fi
    cs_log "certification-stack: DOKENE_CERT_DB_PORT must be a whole number from 1024 to 65535"
    return 2
}

# cs_host_ports: every host port `up` probes before it starts anything, the database host port first.
cs_host_ports() { printf '%s %s' "$CS_DB_PORT" "$CS_FIXED_PORTS"; }

# cs_saved_db_port STATE: the database host port `up` saved. A state folder made before the port could be set has no
# such line, and that stack publishes 5432.
cs_saved_db_port() {
    local saved
    saved="$(cs_env_get "$1" DOKENE_DB_HOST_PORT)"
    printf '%s' "${saved:-5432}"
}

# cs_db_port: the host port PostgreSQL is published on. The running container is asked first; the saved value
# answers while there is no such container or it publishes nothing.
cs_db_port() {
    local container port=""
    container="$(cs_container postgres)"
    [ -n "$container" ] && port="$(docker inspect "$container" 2>/dev/null \
        | jq -r '.[0].NetworkSettings.Ports["5432/tcp"][0].HostPort // empty' 2>/dev/null)"
    [[ "$port" =~ ^[0-9]+$ ]] || port="$(cs_saved_db_port "$CS_STATE")"
    printf '%s' "$port"
}

# --- compose and docker

# cs_compose ARGS...: the one compose call of this script. It always names the project, the generated env file and
# all three files, so no call can drop an override and recreate a backend without it. Every variable compose could
# interpolate is removed from the call's environment first, so the caller's shell cannot leak a value in; `.env` is
# never read, because the env file is given.
cs_compose() {
    local name
    local -a clean=()
    while IFS= read -r name; do
        clean+=(-u "$name")
    done < <(compgen -e | grep -E '^(DOKENE_|KC_|KEYCLOAK_|SPRING_|SERVER_|COMPOSE_|CERT_)')
    env ${clean[@]+"${clean[@]}"} DOKENE_SECRETS_DIR="$CS_STATE/secrets" \
        docker compose -p "$CS_PROJECT" --env-file "$CS_STATE/stack.env" \
        -f "$CS_ROOT_DIR/compose.yaml" -f "$CS_OVERRIDE" -f "$CS_STATE/compose.tenants.yaml" "$@"
}

# cs_volume_list [FILTER...]: prints the project's database volume if it exists and matches the filters; fails when
# Docker cannot be asked, which is not the same answer as "no volume".
cs_volume_list() {
    docker volume ls -q --filter "name=^${CS_PROJECT}_dokene-postgres\$" "$@" 2>/dev/null
}

cs_port_busy() { (exec 3<>"/dev/tcp/127.0.0.1/$1") 2>/dev/null; }

# cs_service a|b: the compose service of an instance.
cs_service() {
    case "$1" in
        a) printf 'backend' ;;
        b) printf 'backend-b' ;;
        *) return 1 ;;
    esac
}

cs_url() {
    case "$1" in
        a) printf '%s' "$CS_URL_A" ;;
        b) printf '%s' "$CS_URL_B" ;;
        *) return 1 ;;
    esac
}

cs_container() { cs_compose ps -a -q "$1" 2>/dev/null | head -n 1; }

# cs_health SERVICE: healthy, starting, unhealthy, stopped (the container is not running) or missing.
cs_health() {
    local container state
    container="$(cs_container "$1")"
    [ -n "$container" ] || { printf 'missing'; return 0; }
    state="$(docker inspect "$container" 2>/dev/null \
        | jq -r '.[0].State | if .Status != "running" then "stopped" else (.Health.Status // "starting") end' 2>/dev/null)"
    printf '%s' "${state:-missing}"
}

# cs_wait_healthy SERVICE...: waits until every service is healthy. Stops at once when one is no longer running or
# was marked unhealthy, since Docker does not restart it. CS_FAILED_SERVICE names the one that failed.
cs_wait_healthy() {
    local timeout="${DOKENE_CERT_WAIT_TIMEOUT:-240}" deadline service health pending
    [[ "$timeout" =~ ^[1-9][0-9]*$ ]] || timeout=240
    deadline=$((SECONDS + timeout))
    CS_FAILED_SERVICE=""
    while :; do
        pending=""
        for service in "$@"; do
            health="$(cs_health "$service")"
            case "$health" in
                healthy) ;;
                starting) pending="$service" ;;
                *) CS_FAILED_SERVICE="$service"; return 1 ;;
            esac
        done
        [ -z "$pending" ] && return 0
        if [ "$SECONDS" -ge "$deadline" ]; then CS_FAILED_SERVICE="$pending"; return 1; fi
        sleep 2
    done
}

# cs_report_failed_start: the last 40 log lines of the backend that did not become healthy. The containers stay.
cs_report_failed_start() {
    cs_log "certification-stack: $CS_FAILED_SERVICE did not become healthy; its last 40 log lines follow."
    cs_log "The containers are left for inspection. Run 'down' before the next 'up'."
    cs_compose logs --no-color --tail 40 "$CS_FAILED_SERVICE" >&2
}

# --- the provider check (AC-9)

# cs_provider_check: reads the provider settings from both running backend containers and fails unless each holds
# exactly the fixed values of compose.certification.yaml. It also fails when a container carries an environment name
# that neither its image nor the rendered compose model lists, a second spelling of a provider name, or a setting
# that loads configuration. A blank Graph URL means the live Graph API, so blank fails too. Reasons go to standard
# error and name variables only.
cs_provider_check() {
    local model service container inspect image reasons reason failed=0 spec
    model="$(cs_compose config --format json 2>/dev/null)" && [ -n "$model" ] \
        || { cs_log "certification-stack: provider check: the compose model could not be rendered"; return 1; }
    for spec in "backend http://127.0.0.1:18081/v1 http://127.0.0.1:18080" \
                "backend-b http://127.0.0.1:18091/v1 http://127.0.0.1:18090"; do
        # shellcheck disable=SC2086
        set -- $spec
        service="$1"
        container="$(cs_container "$service")"
        [ -n "$container" ] || { cs_log "certification-stack: provider check: $service has no container"; failed=1; continue; }
        inspect="$(docker inspect "$container" 2>/dev/null)" && [ -n "$inspect" ] \
            || { cs_log "certification-stack: provider check: $service could not be inspected"; failed=1; continue; }
        image="$(docker image inspect "$(printf '%s' "$inspect" | jq -r '.[0].Image')" 2>/dev/null)" && [ -n "$image" ] \
            || { cs_log "certification-stack: provider check: the image of $service could not be inspected"; failed=1; continue; }
        provider_test_url_ok "$2" && provider_test_url_ok "$3" || { failed=1; continue; }
        # The three documents hold generated passwords, so they reach jq through file descriptors and never as
        # arguments, which any local user could read (issue 327). printf is a shell builtin.
        reasons="$(jq -rn --slurpfile container <(printf '%s' "$inspect") --slurpfile image <(printf '%s' "$image") \
            --slurpfile model <(printf '%s' "$model") \
            --arg service "$service" --arg ai "$2" --arg graph "$3" --arg key "$PROVIDER_TEST_API_KEY" '
            def pairs: map(. as $e | ($e | index("=")) as $p | {key: $e[:$p], value: $e[$p + 1:]}) | from_entries;
            def norm: ascii_upcase | gsub("[^A-Z0-9]"; "");
            ($container[0][0].Config.Env // [] | pairs) as $env
            | ($image[0][0].Config.Env // [] | pairs) as $base
            | ($model[0].services[$service].environment // {}) as $listed
            | {
                DOKENE_AI_PROVIDER: "openai",
                DOKENE_AI_OPENAI_API_KEY: $key,
                DOKENE_AI_OPENAI_ADDITIONAL_TRUSTED_HOSTS: "",
                DOKENE_AI_OPENAI_BASE_URL: $ai,
                DOKENE_INTEGRATION_WHATSAPP_GRAPH_BASE_URL: $graph,
                DOKENE_INTEGRATION_SECRETS_SOURCE: "local",
                DOKENE_INTEGRATION_WHATSAPP_APP_SECRET_REF: "cert-app-secret",
                DOKENE_INTEGRATION_WHATSAPP_VERIFY_TOKEN_REF: "cert-verify"
              } as $fixed
            | ($fixed | keys | map(norm)) as $fixed_norms
            | [
                ($fixed | to_entries[] | select($env[.key] != .value) | "\(.key) is not the fixed value"),
                ($env | keys[] | . as $k | select(($base | has($k)) or ($listed | has($k)) | not)
                    | "\(.) is not listed by the compose model"),
                ($env | keys[] | . as $k | select(($fixed | has($k) | not) and (norm as $n | $fixed_norms | index($n) != null))
                    | "\(.) is a second spelling of a provider setting"),
                ($env | keys[] | select(norm | test("^(SPRINGAPPLICATIONJSON|SPRINGCONFIG)"))
                    | "\(.) loads configuration"),
                ($base | to_entries[] | .key as $k | select($env | has($k)) | select($env[$k] != .value)
                    | "\(.key) differs from the image"),
                ($env | to_entries[] | select(.key | test("^DOKENE_INTEGRATION_SECRETS_LOCAL_ENTRIES_[0-9]+_VALUE$"))
                    | select(.value | test("^CERT-[A-Z-]+-SYNTHETIC$") | not) | "\(.key) is not a synthetic value")
              ] | .[]' 2>/dev/null)" || reasons="the environment of the container could not be read"
        if [ -n "$reasons" ]; then
            failed=1
            while IFS= read -r reason; do cs_log "certification-stack: provider check: $service: $reason"; done <<< "$reasons"
        fi
    done
    return "$failed"
}

# cs_provider_enforce: runs the check; on a failure stops both backends before any provider call and exits 3.
cs_provider_enforce() {
    cs_provider_check && return 0
    cs_log "certification-stack: a provider value differs from the fixed one; stopping both backends."
    cs_compose stop backend backend-b >/dev/null 2>&1
    exit "$CS_EXIT_PROVIDER"
}

# cs_ready_basic: both backends healthy and the seed finished. cs_ready adds the provider check; it is the one
# meaning of "ready" that status and smoke share.
cs_ready_basic() {
    [ -n "$CS_STATE" ] && [ -f "$CS_STATE/stack.env" ] && [ -f "$CS_STATE/ids" ] \
        && [ "$(cs_health backend)" = healthy ] && [ "$(cs_health backend-b)" = healthy ]
}
cs_ready() { cs_ready_basic && cs_provider_check 2>/dev/null; }

# --- sessions and API calls

# cs_password USER: the generated password of a fixture user.
cs_password() {
    case "$1" in
        testuser) cs_env_get "$CS_STATE" DOKENE_TEST_OWNER_PASSWORD ;;
        testoperator) cs_env_get "$CS_STATE" DOKENE_TEST_OPERATOR_PASSWORD ;;
        testviewer) cs_env_get "$CS_STATE" DOKENE_TEST_VIEWER_PASSWORD ;;
        certowner-b) cs_env_get "$CS_STATE" CERT_B_OWNER_PASSWORD ;;
        certoperator-b) cs_env_get "$CS_STATE" CERT_B_OPERATOR_PASSWORD ;;
        *) return 1 ;;
    esac
}

cs_jar() { printf '%s/jar-%s-%s' "$CS_WORK" "$1" "$2"; }

# cs_login INSTANCE USER: a fresh session through the real login flow, in a cookie jar of that instance and user.
cs_login() {
    local instance="$1" user="$2" jar password
    jar="$(cs_jar "$instance" "$user")"
    rm -f -- "$jar"
    password="$(cs_password "$user")" && [ -n "$password" ] || { cs_log "certification-stack: no password for $user"; return 1; }
    # printf is a builtin, so the password reaches curl on standard input and never an argument list.
    printf '%s' "$password" | BFF_URL="$(cs_url "$instance")" bff_login "$user" "$jar" "$CS_WORK" >/dev/null
}

# cs_api INSTANCE USER TENANT|- METHOD PATH JSON|- [curl args]: one call with the user's session, its CSRF token and
# the tenant header. Sets CS_CODE, CS_BODY and CS_ETAG. "-" means no tenant header or no body.
cs_api() {
    local instance="$1" user="$2" tenant="$3" method="$4" path="$5" body="$6" url jar token
    shift 6
    local -a args=()
    url="$(cs_url "$instance")"; jar="$(cs_jar "$instance" "$user")"
    token="$(curl -s -b "$jar" -c "$jar" "$url/api/session" </dev/null | jq -r '.csrfToken // empty' 2>/dev/null)"
    [ -n "$token" ] && args+=(-H "X-CSRF-TOKEN: $token")
    [ "$tenant" != "-" ] && args+=(-H "X-Tenant-Id: $tenant")
    if [ "$body" != "-" ]; then
        printf '%s' "$body" > "$CS_WORK/request.json"
        args+=(-H 'Content-Type: application/json' --data-binary "@$CS_WORK/request.json")
    fi
    : > "$CS_WORK/headers"; : > "$CS_WORK/response"
    CS_CODE="$(curl -s -b "$jar" -c "$jar" -D "$CS_WORK/headers" -o "$CS_WORK/response" -w '%{http_code}' \
        -X "$method" "$url$path" ${args[@]+"${args[@]}"} "$@" </dev/null)" || CS_CODE=000
    CS_BODY="$(cat "$CS_WORK/response")"
    CS_ETAG="$(header_value etag "$CS_WORK/headers")"
}

# cs_expect WHAT CODE...: fails the seed with the call's status when CS_CODE is none of the codes. A response body is
# not printed: it could hold a session value.
cs_expect() {
    local what="$1" code
    shift
    for code in "$@"; do [ "$CS_CODE" = "$code" ] && return 0; done
    cs_log "certification-stack: $what answered HTTP $CS_CODE, expected $*"
    return 1
}

cs_field() { printf '%s' "$CS_BODY" | jq -r "$1 // empty" 2>/dev/null; }

# cs_anonymous_code URL: the status of a call with no cookie.
cs_anonymous_code() { curl -s -o /dev/null -w '%{http_code}' "$1/api/session" </dev/null 2>/dev/null || printf '000'; }

# --- Keycloak (admin API on the published loopback port)

# cs_kc_token: a fresh admin token. They are short lived, so every step asks for its own. The admin password reaches
# curl on standard input.
cs_kc_token() {
    printf '%s' "$(cs_env_get "$CS_STATE" KC_BOOTSTRAP_ADMIN_PASSWORD)" \
        | curl -s -d grant_type=password -d client_id=admin-cli -d username=admin --data-urlencode "password@-" \
            "$CS_KEYCLOAK_URL/realms/master/protocol/openid-connect/token" \
        | jq -r '.access_token // empty' 2>/dev/null
}

# cs_kc_add_instance_b: appends instance B's redirect address, web origin and post logout address to client
# dokene-bff and writes the full client back. What is already there is kept and not repeated.
cs_kc_add_instance_b() {
    local token client id updated code
    token="$(cs_kc_token)" && [ -n "$token" ] || { cs_log "certification-stack: Keycloak admin login failed"; return 1; }
    client="$(curl -s -H "Authorization: Bearer $token" "$CS_KEYCLOAK_URL/admin/realms/dokene/clients?clientId=dokene-bff" </dev/null)"
    id="$(printf '%s' "$client" | jq -r '.[0].id // empty' 2>/dev/null)"
    [ -n "$id" ] || { cs_log "certification-stack: client dokene-bff was not found in Keycloak"; return 1; }
    updated="$(printf '%s' "$client" | jq -c --arg redirect "$CS_URL_B/login/oauth2/code/dokene" --arg origin "$CS_URL_B" \
        --arg logout "$CS_URL_B/" '.[0]
        | .redirectUris = ((.redirectUris // []) + [$redirect] | unique)
        | .webOrigins = ((.webOrigins // []) + [$origin] | unique)
        | .attributes["post.logout.redirect.uris"] = ((.attributes["post.logout.redirect.uris"] // "")
            | split("##") | map(select(. != "")) | if index($logout) then . else . + [$logout] end | join("##"))')" \
        && [ -n "$updated" ] || return 1
    # The client holds its secret, so it reaches curl on standard input.
    code="$(printf '%s' "$updated" | curl -s -o /dev/null -w '%{http_code}' -X PUT -H "Authorization: Bearer $token" \
        -H 'Content-Type: application/json' "$CS_KEYCLOAK_URL/admin/realms/dokene/clients/$id" --data-binary @-)"
    [ "$code" = 204 ] || { cs_log "certification-stack: writing client dokene-bff answered HTTP $code"; return 1; }
}

# cs_kc_user USERNAME FIRST LAST: creates a realm user with its generated password, unless it exists. The password
# reaches jq through its environment and curl on standard input, the token reaches curl as a header.
cs_kc_user() {
    local token existing code
    token="$(cs_kc_token)" && [ -n "$token" ] || { cs_log "certification-stack: Keycloak admin login failed"; return 1; }
    existing="$(curl -s -H "Authorization: Bearer $token" "$CS_KEYCLOAK_URL/admin/realms/dokene/users?username=$1&exact=true" </dev/null \
        | jq 'length' 2>/dev/null)"
    [ "$existing" = 0 ] || { [ "$existing" = 1 ] && return 0; cs_log "certification-stack: Keycloak could not list user $1"; return 1; }
    code="$(CS_USER_PASSWORD="$(cs_password "$1")" jq -nc --arg u "$1" --arg f "$2" --arg l "$3" \
        '{username: $u, email: ($u + "@dokene.local"), firstName: $f, lastName: $l, enabled: true, emailVerified: true,
          credentials: [{type: "password", value: $ENV.CS_USER_PASSWORD, temporary: false}]}' \
        | curl -s -o /dev/null -w '%{http_code}' -X POST -H "Authorization: Bearer $token" -H 'Content-Type: application/json' \
            "$CS_KEYCLOAK_URL/admin/realms/dokene/users" --data-binary @-)"
    [ "$code" = 201 ] || { cs_log "certification-stack: creating Keycloak user $1 answered HTTP $code"; return 1; }
}

# --- the seed (all calls through instance A)

# cs_seed_tenant OWNER NAME KEY: creates the workspace and sets CS_TENANT_ID.
cs_seed_tenant() {
    cs_api a "$1" - POST /api/tenants "$(jq -nc --arg n "$2" --arg k "$3" '{displayName: $n, idempotencyKey: $k}')"
    cs_expect "creating tenant $3" 200 201 || return 1
    CS_TENANT_ID="$(cs_field .tenantId)"
    [ -n "$CS_TENANT_ID" ]
}

# cs_seed_member OWNER TENANT INVITEE ROLE: invites INVITEE and accepts with the invitee's own session, since a
# membership grants nothing until its invitee accepts it.
cs_seed_member() {
    local identity
    cs_api a "$3" - GET /api/session -
    identity="$(cs_field .identityId)"
    [ -n "$identity" ] || { cs_log "certification-stack: $3 has no identity"; return 1; }
    cs_api a "$1" "$2" POST /api/memberships "$(jq -nc --arg i "$identity" --arg r "$4" '{identityId: $i, role: $r}')"
    cs_expect "inviting $3 as $4" 201 || return 1
    cs_api a "$3" - POST "/api/tenants/$2/invitation/acceptance" -
    cs_expect "accepting the invitation of $3" 200
}

# cs_seed_integration OWNER TENANT PHONE_NUMBER_ID BUSINESS_ACCOUNT_ID SECRET_REF: writes the WhatsApp integration,
# proves ownership against the messaging double and turns the tenant outbound switch on.
cs_seed_integration() {
    cs_api a "$1" "$2" PUT /api/integrations/whatsapp "$(jq -nc --arg p "$3" --arg w "$4" --arg r "$5" \
        '{phoneNumberId: $p, businessAccountId: $w, displayPhoneNumber: "+50600000000", enabled: true, secretRef: $r}')" \
        -H 'If-None-Match: *'
    cs_expect "writing the integration of tenant $2" 200 201 || return 1
    cs_api a "$1" "$2" POST /api/integrations/whatsapp/ownership-verifications - -H "If-Match: $CS_ETAG"
    cs_expect "the ownership proof of tenant $2" 200 || return 1
    [ "$(cs_field .webhookVerified)" = true ] || { cs_log "certification-stack: tenant $2 is not verified after the proof"; return 1; }
    cs_api a "$1" "$2" PUT /api/integrations/whatsapp/outbound '{"enabled":true}' -H "If-Match: $CS_ETAG"
    cs_expect "the tenant outbound switch of tenant $2" 200 || return 1
    [ "$(cs_field .outboundEnabled)" = true ] || { cs_log "certification-stack: tenant $2 outbound is not on"; return 1; }
}

# cs_seed_template OWNER TENANT: maps GENERAL_FOLLOW_UP and refreshes its approval against the messaging double.
cs_seed_template() {
    cs_api a "$1" "$2" PUT /api/templates/GENERAL_FOLLOW_UP "$(jq -nc --arg n "$CS_TEMPLATE_NAME" \
        '{providerTemplateName: $n, language: "es", parameterNames: ["customer_name", "message_body"], enabled: true}')" \
        -H 'If-None-Match: *'
    cs_expect "mapping the template of tenant $2" 200 201 || return 1
    cs_api a "$1" "$2" POST /api/templates/GENERAL_FOLLOW_UP/approval-refresh - -H "If-Match: $CS_ETAG"
    cs_expect "the approval refresh of tenant $2" 200 || return 1
    [ "$(cs_field .sendable)" = true ] || { cs_log "certification-stack: the template of tenant $2 is not sendable"; return 1; }
}

cs_identity() { cs_api a "$1" - GET /api/session -; cs_field .identityId; }

# cs_seed: steps 2 to 7 of the seed order in spec 0029. Step 1, the doubles' control files, is written before the
# stack starts.
cs_seed() {
    local user tenant_a tenant_b
    cs_log "certification-stack: Keycloak: instance B addresses and the two tenant B users"
    cs_kc_add_instance_b || return 1
    cs_kc_user certowner-b Cert OwnerSur || return 1
    cs_kc_user certoperator-b Cert OperatorSur || return 1

    cs_log "certification-stack: first login of the five users"
    for user in testuser testoperator testviewer certowner-b certoperator-b; do
        cs_login a "$user" || return 1
    done

    cs_log "certification-stack: tenants and memberships"
    cs_seed_tenant testuser "$CS_TENANT_A_NAME" cert-tenant-a || return 1; tenant_a="$CS_TENANT_ID"
    cs_seed_tenant certowner-b "$CS_TENANT_B_NAME" cert-tenant-b || return 1; tenant_b="$CS_TENANT_ID"
    cs_seed_member testuser "$tenant_a" testoperator OPERATOR || return 1
    cs_seed_member testuser "$tenant_a" testviewer VIEWER || return 1
    cs_seed_member certowner-b "$tenant_b" certoperator-b OPERATOR || return 1

    cs_log "certification-stack: both backends again, now with the tenant secrets"
    cs_write_tenant_override "$CS_STATE" "$tenant_a" "$tenant_b" || return 1
    cs_compose up -d --no-build --no-deps backend backend-b >&2 || return 1
    cs_wait_healthy backend backend-b || { cs_report_failed_start; return 1; }
    cs_provider_enforce
    # Sessions live in memory, so the restart ended them.
    cs_login a testuser || return 1
    cs_login a certowner-b || return 1

    cs_log "certification-stack: integrations and templates"
    cs_seed_integration testuser "$tenant_a" "$CS_PN_A" "$CS_WABA_A" "$CS_TOKEN_REF_A" || return 1
    cs_seed_integration certowner-b "$tenant_b" "$CS_PN_B" "$CS_WABA_B" "$CS_TOKEN_REF_B" || return 1
    cs_seed_template testuser "$tenant_a" || return 1
    cs_seed_template certowner-b "$tenant_b" || return 1

    # The other three sessions ended with the restart too; their identity ids are read with fresh ones.
    for user in testoperator testviewer certoperator-b; do cs_login a "$user" || return 1; done
    # smoke sources this file, so every id is checked as a UUID before it is written.
    local key id uuid='^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    local -a identities=()
    for user in "ID_A_OWNER testuser" "ID_A_OPERATOR testoperator" "ID_A_VIEWER testviewer" \
                "ID_B_OWNER certowner-b" "ID_B_OPERATOR certoperator-b"; do
        key="${user%% *}"
        id="$(cs_identity "${user#* }")"
        [[ "$id" =~ $uuid ]] || { cs_log "certification-stack: the identity id of ${user#* } could not be read"; return 1; }
        identities+=("$key=$id")
    done
    {
        printf 'A=%s\nB=%s\n' "$tenant_a" "$tenant_b"
        printf '%s\n' "${identities[@]}"
        printf 'PN_A=%s\nPN_B=%s\nWABA_A=%s\nWABA_B=%s\n' "$CS_PN_A" "$CS_PN_B" "$CS_WABA_A" "$CS_WABA_B"
    } | cs_write_private "$CS_STATE/ids" 600
}

# --- smoke (AC-14)

CS_SMOKE_FAILURES=0
cs_pass() { printf 'PASS %s\n' "$1"; }
cs_fail() { printf 'FAIL %s\n' "$1"; CS_SMOKE_FAILURES=$((CS_SMOKE_FAILURES + 1)); }
# cs_check WHAT EXPECTED ACTUAL
cs_check() { if [ "$2" = "$3" ]; then cs_pass "$1"; else cs_fail "$1 (expected $2, got $3)"; fi; }

cs_random_phone() { printf '+5699%07d' $(( (RANDOM * 32768 + RANDOM) % 10000000 )); }
cs_days_ago() { date -u -v-"$1"d +%FT%TZ 2>/dev/null || date -u -d "$1 days ago" +%FT%TZ; }

# cs_double_lines KIND INSTANCE: the number of requests the double logged for that instance so far.
cs_double_lines() {
    local log="$CS_STATE/doubles/$1/requests.log"
    [ -f "$log" ] || { printf '0'; return 0; }
    grep -c "instance=$2\$" "$log" || true
}

# cs_smoke_customer INSTANCE USER TENANT NAME: creates a customer with a phone number and sets CS_CUSTOMER_ID. The
# region validator rejects a few generated numbers, so one refusal gets a second number.
cs_smoke_customer() {
    local attempt
    for attempt in 1 2; do
        cs_api "$1" "$2" "$3" POST /api/customers "$(jq -nc --arg n "$4" --arg p "$(cs_random_phone)" \
            '{displayName: $n, phones: [{number: $p, region: "CL", primary: true}]}')"
        [ "$CS_CODE" = 400 ] || break
    done
    [ "$CS_CODE" = 201 ] || return 1
    CS_CUSTOMER_ID="$(cs_field .id)"
    [ -n "$CS_CUSTOMER_ID" ]
}

# cs_smoke_make_due INSTANCE USER TENANT CUSTOMER: WhatsApp consent and one old purchase, since the provider is only
# asked about a due or overdue customer. 400 days is older than any cadence; a refused date falls back to newer ones.
cs_smoke_make_due() {
    local contact version days
    cs_api "$1" "$2" "$3" GET "/api/customers/$4" -; contact="$(cs_field '.phones[0].id')"
    cs_api "$1" "$2" "$3" GET "/api/customers/$4/contact-policy" -; version="$(cs_field .version)"
    cs_api "$1" "$2" "$3" PUT "/api/customers/$4/contacts/$contact/consents/WHATSAPP" \
        '{"status":"GRANTED","source":"CUSTOMER_VERBAL"}' -H "If-Match: \"$version\""
    [ "$CS_CODE" = 200 ] || return 1
    for days in 400 180 90 45; do
        cs_api "$1" "$2" "$3" POST "/api/customers/$4/purchases" \
            "$(jq -nc --arg at "$(cs_days_ago "$days")" '{purchasedAt: $at, description: "Compra de prueba"}')" \
            -H "Idempotency-Key: cert-smoke-$RANDOM$RANDOM"
        [ "$CS_CODE" = 201 ] && return 0
    done
    return 1
}

# cs_smoke_provider_calls INSTANCE USER TENANT CUSTOMER: one request to each double from this instance, counted by
# the lines its log gained during this run.
cs_smoke_provider_calls() {
    local instance="$1" user="$2" tenant="$3" customer="$4" before version
    before="$(cs_double_lines messaging "$instance")"
    cs_api "$instance" "$user" "$tenant" GET /api/templates -
    version="$(cs_field '.items[] | select(.templateIntent == "GENERAL_FOLLOW_UP") | .version')"
    cs_api "$instance" "$user" "$tenant" POST /api/templates/GENERAL_FOLLOW_UP/approval-refresh - -H "If-Match: \"$version\""
    if [ "$(cs_double_lines messaging "$instance")" -gt "$before" ]; then
        cs_pass "the messaging double logged a request from instance $instance"
    else
        cs_fail "the messaging double logged no request from instance $instance (approval refresh answered HTTP $CS_CODE)"
    fi

    before="$(cs_double_lines ai "$instance")"
    if ! cs_smoke_make_due "$instance" "$user" "$tenant" "$customer"; then
        cs_fail "the AI double logged no request from instance $instance (the customer could not be made due, HTTP $CS_CODE)"
        return 0
    fi
    cs_api "$instance" "$user" "$tenant" GET "/api/customers/$customer/follow-up-policy" -
    cs_api "$instance" "$user" "$tenant" POST "/api/customers/$customer/recommendation" - -H "If-Match: $CS_ETAG"
    if [ "$(cs_double_lines ai "$instance")" -gt "$before" ]; then
        cs_pass "the AI double logged a request from instance $instance"
    else
        cs_fail "the AI double logged no request from instance $instance: the recommendation did not come from the provider (HTTP $CS_CODE, status $(cs_field .status), reason $(cs_field '.unavailableReason // .rejectionReason // .refusalReason'))"
    fi
}

# cs_smoke: the checks of AC-14, one PASS or FAIL line each. Returns 0 only when all pass.
cs_smoke() {
    local name customer_a
    name="Smoke $(date -u +%Y%m%dT%H%M%SZ)"
    # shellcheck source=/dev/null
    . "$CS_STATE/ids"

    cs_check "instance A answers on $CS_URL_A" 401 "$(cs_anonymous_code "$CS_URL_A")"
    cs_check "instance B answers on $CS_URL_B" 401 "$(cs_anonymous_code "$CS_URL_B")"
    cs_pass "both backends hold the fixed provider values"

    if ! { cs_login a testuser && cs_login b testuser && cs_login b certowner-b; }; then
        cs_fail "login through the real session flow on both instances"
        return 1
    fi
    cs_pass "login through the real session flow on both instances"

    if cs_smoke_customer a testuser "$A" "$name"; then
        customer_a="$CS_CUSTOMER_ID"
        cs_api b testuser "$A" GET "/api/customers/$customer_a" -
        cs_check "a customer written through A is read through B" "200 $name" "$CS_CODE $(cs_field .displayName)"
    else
        cs_fail "a customer written through A is read through B (creating it answered HTTP $CS_CODE)"
        return 1
    fi

    # A read only copy, so instance B's answer cannot change the jar of instance A.
    cp "$(cs_jar a testuser)" "$CS_WORK/jar-a-on-b"
    cs_check "the session of A is refused on B" 401 \
        "$(curl -s -o /dev/null -w '%{http_code}' -b "$CS_WORK/jar-a-on-b" "$CS_URL_B/api/session" </dev/null)"

    cs_api b certowner-b "$B" GET "/api/customers/$customer_a" -
    cs_check "tenant B's owner does not find tenant A's customer in tenant B" 404 "$CS_CODE"
    cs_api b certowner-b "$A" GET "/api/customers/$customer_a" -
    cs_check "tenant B's owner is refused when selecting tenant A" 403 "$CS_CODE"

    cs_smoke_provider_calls a testuser "$A" "$customer_a"
    if cs_smoke_customer b certowner-b "$B" "$name"; then
        cs_smoke_provider_calls b certowner-b "$B" "$CS_CUSTOMER_ID"
    else
        cs_fail "the doubles logged a request from instance b (creating the customer answered HTTP $CS_CODE)"
    fi

    CS_RESTART_B=1
    if cs_compose stop backend-b >/dev/null 2>&1; then
        cs_check "A keeps answering while B is stopped" "401 stopped" "$(cs_anonymous_code "$CS_URL_A") $(cs_health backend-b)"
    else
        cs_fail "A keeps answering while B is stopped (B could not be stopped)"
    fi
    if cs_compose start backend-b >/dev/null 2>&1 && cs_wait_healthy backend-b; then
        cs_pass "B becomes healthy again"
    else
        cs_fail "B becomes healthy again"
    fi
    CS_RESTART_B=""

    [ "$CS_SMOKE_FAILURES" -eq 0 ]
}
