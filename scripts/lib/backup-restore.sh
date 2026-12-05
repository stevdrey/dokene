# shellcheck shell=bash
# ABOUTME: Shared helpers for scripts/backup-restore.sh (issue 467): private files, checksums, compose calls for an
# ABOUTME: isolated restore project, the snapshot session of a backup and the catalog queries it seals.
#
# Source it from a script that has set BR_ROOT_DIR (the repository root). Nothing here prints a row, a key or a
# password: standard output carries ids, counts and JSON catalogs only, messages go to standard error.

BR_EXIT_USAGE=2      # configuration or usage
BR_EXIT_INVALID=3    # the backup is not valid
BR_EXIT_EXISTS=4     # the target already has a database volume
BR_EXIT_CHECK=5      # a check on the restored data failed
BR_EXIT_RESTORE=6    # pg_restore, the migrate job or the backend failed

BR_STATE_ROOT="$BR_ROOT_DIR/.restore"
BR_RESTORE_OVERRIDE="$BR_ROOT_DIR/infra/docker/restore/compose.restore.yaml"
BR_BACKUP_ID_PATTERN='^[0-9]{8}T[0-9]{6}Z-[0-9a-f]{7}$'
BR_EXCLUDED_TABLE='dokene.tenant_context_signing_keys'
# The label compose.restore.yaml puts on the database volume; teardown deletes no volume without it.
BR_RESTORE_LABEL='io.dokene.restore=true'
# Seconds one catalog query of the snapshot session may take before the backup gives up.
BR_QUERY_TIMEOUT=120

BR_TMP=""
BR_SNAP_PID=""
BR_SNAP_IN=""
BR_SNAP_OUT=""
BR_PARTIAL_FILES=()
BR_LOCK_DIR=""
BR_CLEANUP_PROJECTS=()

br_log() { printf '%s\n' "$*" >&2; }
br_die() { local code="$1"; shift; printf 'backup-restore: %s\n' "$*" >&2; exit "$code"; }

br_require_tools() {
    local tool
    for tool in "$@"; do
        command -v "$tool" >/dev/null 2>&1 || br_die "$BR_EXIT_USAGE" "$tool is required but was not found on PATH"
    done
}

# GNU stat first, then the BSD form macOS ships.
br_mode() { stat -c '%a' -- "$1" 2>/dev/null || stat -f '%Lp' -- "$1"; }
br_owner() { stat -c '%u' -- "$1" 2>/dev/null || stat -f '%u' -- "$1"; }
br_bytes() { wc -c < "$1" | tr -d ' '; }
# br_sha256 FILE: prints the checksum, and fails when the tool gave anything else, so an empty value is never recorded.
br_sha256() {
    local sum
    if command -v sha256sum >/dev/null 2>&1; then sum="$(sha256sum < "$1" | cut -d' ' -f1)"; else sum="$(shasum -a 256 < "$1" | cut -d' ' -f1)"; fi
    [[ "$sum" =~ ^[0-9a-f]{64}$ ]] || return 1
    printf '%s' "$sum"
}

# br_private_dir DIR: DIR is a directory of the caller's own that no other user can open.
br_private_dir() {
    [ -d "$1" ] && [ "$(br_owner "$1")" = "$(id -u)" ] && [ $(( 8#$(br_mode "$1") & 8#077 )) -eq 0 ]
}

# br_write_private FILE MODE: writes standard input to FILE, which is never readable by others even for an instant,
# and never writes through a file or link that appears at FILE while it runs (noclobber).
br_write_private() {
    local file="$1" mode="$2"
    ( umask 077; rm -f -- "$file" || exit; set -o noclobber; cat > "$file" ) && chmod "$mode" "$file"
}

# br_private_tmp: creates the run's private temporary directory once. A plain dump exists only inside it.
br_private_tmp() {
    [ -n "$BR_TMP" ] && return 0
    BR_TMP="$(umask 077 && mktemp -d "${TMPDIR:-/tmp}/dokene-backup.XXXXXXXX")" \
        || br_die 1 "could not create a private temporary directory"
}

# The script's one cleanup, for every exit path: the snapshot session, files of a backup that did not complete,
# rehearsal projects and the private temporary directory. It does not use scripts/lib/private-temp.sh, which refuses
# to share the exit traps.
br_cleanup() {
    local status=$? project
    trap - EXIT
    [ -n "$BR_SNAP_PID" ] && kill "$BR_SNAP_PID" 2>/dev/null
    [ "${#BR_PARTIAL_FILES[@]}" -gt 0 ] && rm -f -- "${BR_PARTIAL_FILES[@]}"
    # Also drops a state root that only ever held the lock, so a refused restore leaves nothing behind.
    [ -n "$BR_LOCK_DIR" ] && rmdir -- "$BR_LOCK_DIR" "$BR_STATE_ROOT" 2>/dev/null
    for project in ${BR_CLEANUP_PROJECTS[@]+"${BR_CLEANUP_PROJECTS[@]}"}; do
        br_teardown_project "$project" >/dev/null 2>&1
    done
    [ -n "$BR_TMP" ] && rm -rf -- "$BR_TMP"
    exit "$status"
}

br_install_traps() {
    trap br_cleanup EXIT
    trap 'exit 129' HUP
    trap 'exit 130' INT
    trap 'exit 143' TERM
    # Without this a write to a snapshot session that has died would end the script before the cleanup runs.
    trap 'exit 141' PIPE
}

# --- compose

br_valid_restore_project() { [[ "$1" =~ ^[a-z0-9][a-z0-9_-]*-restore$ ]]; }

# br_volume_list PROJECT [FILTER...]: prints the project's database volume if it exists and matches the filters;
# fails when Docker cannot be asked, which is not the same answer as "no volume".
br_volume_list() {
    local project="$1"
    shift
    docker volume ls -q --filter "name=^${project}_dokene-postgres\$" "$@" 2>/dev/null
}

br_volume_exists() {
    local found
    found="$(br_volume_list "$1")" || br_die 1 "could not ask Docker whether the project $1 has a database volume"
    [ -n "$found" ]
}

# br_compose_isolated PROJECT STATE_DIR ARGS...: a compose call for a project this script created. The env file and
# the secret files come from STATE_DIR only, and every variable compose.yaml could interpolate is removed from the
# call's environment first, so the caller's shell cannot leak a value in.
br_compose_isolated() {
    local project="$1" state="$2" name
    shift 2
    local -a clean=()
    while IFS= read -r name; do
        clean+=(-u "$name")
    done < <(compgen -e | grep -E '^(DOKENE_|KC_|KEYCLOAK_|SPRING_|SERVER_|COMPOSE_)')
    env ${clean[@]+"${clean[@]}"} DOKENE_SECRETS_DIR="$state/secrets" \
        docker compose -p "$project" --env-file "$state/restore.env" \
        -f "$BR_ROOT_DIR/compose.yaml" -f "$BR_RESTORE_OVERRIDE" "$@"
}

# br_compose PROJECT ARGS...: PROJECT is a project this script created (it has a state directory), another project
# name, or empty for the development project of this checkout, which reads .env the way dev-env.sh does.
br_compose() {
    local project="$1"
    shift
    if [ -n "$project" ] && [ -f "$BR_STATE_ROOT/$project/restore.env" ]; then
        br_compose_isolated "$project" "$BR_STATE_ROOT/$project" "$@"
    elif [ -n "$project" ]; then
        ( cd "$BR_ROOT_DIR" && docker compose -p "$project" "$@" )
    else
        ( cd "$BR_ROOT_DIR" && docker compose "$@" )
    fi
}

# br_generate_state DIR: the env file and the two secret files of one isolated project, every secret random. The
# database name and the key id are fixed. Secrets are written with shell builtins, never as a command argument.
br_generate_state() {
    local state="$1" bootstrap migration runtime signing_key keycloak client owner operator viewer
    ( umask 077 && mkdir -p "$state/secrets" ) || return 1
    chmod 700 "$state" "$state/secrets" || return 1
    bootstrap="$(openssl rand -hex 16)" && migration="$(openssl rand -hex 16)" && runtime="$(openssl rand -hex 16)" \
        && signing_key="$(openssl rand -hex 32)" && keycloak="$(openssl rand -hex 16)" && client="$(openssl rand -hex 16)" \
        && owner="$(openssl rand -hex 16)" && operator="$(openssl rand -hex 16)" && viewer="$(openssl rand -hex 16)" \
        || return 1
    {
        printf 'DOKENE_DB_NAME=dokene_restore\n'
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
    } | br_write_private "$state/restore.env" 600 || return 1
    # Mode 444 so the container user can read the mounted files; the mode 700 directory keeps other host users out.
    printf '%s' "$migration" | br_write_private "$state/secrets/DOKENE_DB_MIGRATION_PASSWORD" 444 || return 1
    printf '%s' "$signing_key" | br_write_private "$state/secrets/DOKENE_TENANT_CONTEXT_SIGNING_KEY" 444
}

# br_lock_project PROJECT: makes this run the only restore into PROJECT until it exits. Two restores that both saw
# "no volume" would otherwise replace each other's state and import into the same database. Creating a directory
# either succeeds or fails as one step, which is what makes it a lock. Returns 2 when another run holds it.
br_lock_project() {
    local lock="$BR_STATE_ROOT/$1.lock"
    ( umask 077 && mkdir -p "$BR_STATE_ROOT" ) && chmod 700 "$BR_STATE_ROOT" || return 1
    mkdir "$lock" 2>/dev/null || return 2
    BR_LOCK_DIR="$lock"
}

# br_new_state PROJECT: a fresh state directory under .restore/ for a project that has no volume.
br_new_state() {
    local state="$BR_STATE_ROOT/$1"
    ( umask 077 && mkdir -p "$BR_STATE_ROOT" ) && chmod 700 "$BR_STATE_ROOT" || return 1
    rm -rf -- "$state" && br_generate_state "$state"
}

# br_teardown_project PROJECT: removes the project's containers, network and volume, then its state directory. With
# no state directory left, placeholder values stand in, since `down` only needs compose.yaml to interpolate.
# Returns 2 and removes nothing when the project has a database volume this script did not make: the project name
# alone proves little, since a development stack in a directory named like a restore project gets the same name.
br_teardown_project() {
    local project="$1" state="$BR_STATE_ROOT/$1" found own
    found="$(br_volume_list "$project")" || return 1
    if [ -n "$found" ]; then
        own="$(br_volume_list "$project" --filter "label=$BR_RESTORE_LABEL")" || return 1
        [ -n "$own" ] || return 2
    fi
    if [ ! -f "$state/restore.env" ]; then
        br_private_tmp
        state="$BR_TMP/teardown-$project"
        br_generate_state "$state" || return 1
    fi
    br_compose_isolated "$project" "$state" down --volumes --remove-orphans || return 1
    rm -rf -- "${BR_STATE_ROOT:?}/$project" || return 1
    rmdir -- "$BR_STATE_ROOT" 2>/dev/null || true
}

# br_psql PROJECT [PSQL_ARGS...]: psql in the project's postgres container as the bootstrap role, over the Unix
# socket (no password anywhere). The database name and the role are the container's own POSTGRES_DB and POSTGRES_USER.
# SQL comes on standard input; output is unaligned tuples only.
br_psql() {
    local project="$1"
    shift
    # shellcheck disable=SC2016 # expanded by the shell in the container
    br_compose "$project" exec -T postgres \
        sh -c 'exec psql -X -q -A -t -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" "$@"' sh "$@"
}

# br_wait_postgres PROJECT: waits for the server that accepts TCP connections. During first start the image runs a
# temporary server on the Unix socket only, for the init scripts, and then restarts; that one must not be used.
# Gives up at once when the container is no longer running, since a server that died during init never answers.
br_wait_postgres() {
    local project="$1" attempt running
    for attempt in $(seq 1 90); do
        # shellcheck disable=SC2016
        if br_compose "$project" exec -T postgres \
            sh -c 'pg_isready -q -h 127.0.0.1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"' </dev/null >/dev/null 2>&1; then
            return 0
        fi
        running="$(br_compose "$project" ps --status running -q postgres 2>/dev/null)" && [ -z "$running" ] && return 1
        sleep 1
    done
    return 1
}

# br_postgres_image: the pinned PostgreSQL image, read from compose.yaml, the one file that holds its pin.
br_postgres_image() {
    awk '$1 == "postgres:" { in_service = 1; next }
         in_service && $1 == "image:" { print $2; exit }' "$BR_ROOT_DIR/compose.yaml"
}

# --- catalog queries (each is one statement that returns one line)

# br_sql_row_counts ZERO_EXCLUDED: count(*) of every ordinary table in schema dokene as one JSON object. With
# ZERO_EXCLUDED=true the signing key table is recorded as 0, because its rows are left out of the dump.
br_sql_row_counts() {
    cat <<SQL
SELECT coalesce(jsonb_object_agg(n.nspname || '.' || c.relname,
    CASE WHEN $1 AND n.nspname || '.' || c.relname = '$BR_EXCLUDED_TABLE' THEN 0
    ELSE (xpath('/row/c/text()', query_to_xml(format('SELECT count(*) AS c FROM %I.%I', n.nspname, c.relname),
        false, true, '')))[1]::text::bigint END), '{}'::jsonb)
FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
WHERE n.nspname = 'dokene' AND c.relkind = 'r';
SQL
}

BR_SQL_FLYWAY_VERSION="SELECT coalesce(max(version::int), 0) FROM dokene.flyway_schema_history WHERE success AND version ~ '^[0-9]+\$';"

BR_SQL_SERVER_VERSION="SELECT current_setting('server_version');"

BR_SQL_RLS_TABLES="
SELECT coalesce(jsonb_agg(jsonb_build_object('table', n.nspname || '.' || c.relname, 'enabled', c.relrowsecurity,
    'forced', c.relforcerowsecurity, 'policyCount', (SELECT count(*) FROM pg_policies p
        WHERE p.schemaname = n.nspname AND p.tablename = c.relname)) ORDER BY c.relname), '[]'::jsonb)
FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
WHERE n.nspname = 'dokene' AND c.relkind = 'r' AND c.relrowsecurity;"

BR_SQL_RUNTIME_GRANTS="
SELECT coalesce(jsonb_agg(jsonb_build_object('kind', g.kind, 'object', g.object, 'column', g.col,
    'privilege', g.privilege) ORDER BY g.kind, g.object, g.col, g.privilege), '[]'::jsonb)
FROM (
    SELECT 'table' AS kind, n.nspname || '.' || c.relname AS object, NULL::text AS col, a.privilege_type AS privilege
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace CROSS JOIN LATERAL aclexplode(c.relacl) a
    WHERE n.nspname = 'dokene' AND a.grantee = to_regrole('dokene_runtime')
    UNION ALL
    SELECT 'column', n.nspname || '.' || c.relname, t.attname::text, a.privilege_type
    FROM pg_attribute t JOIN pg_class c ON c.oid = t.attrelid JOIN pg_namespace n ON n.oid = c.relnamespace
        CROSS JOIN LATERAL aclexplode(t.attacl) a
    WHERE n.nspname = 'dokene' AND NOT t.attisdropped AND a.grantee = to_regrole('dokene_runtime')
    UNION ALL
    SELECT 'function', n.nspname || '.' || p.proname || '(' || pg_get_function_identity_arguments(p.oid) || ')',
        NULL::text, a.privilege_type
    FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace CROSS JOIN LATERAL aclexplode(p.proacl) a
    WHERE n.nspname = 'dokene' AND a.grantee = to_regrole('dokene_runtime')
) g;"

# --- the snapshot session of a backup

# br_snapshot_open PROJECT: one psql session kept open as a coprocess. Everything a backup reads about the database
# is read in this session's snapshot, and pg_dump is given the same snapshot.
br_snapshot_open() {
    local project="$1"
    coproc BR_COPROC { br_psql "$project"; }
    # Copies: bash unsets the coprocess variables when the process ends.
    BR_SNAP_PID="$BR_COPROC_PID"
    BR_SNAP_OUT="${BR_COPROC[0]}"
    BR_SNAP_IN="${BR_COPROC[1]}"
}

# br_snapshot_send SQL: sends one statement, flattened to one line, without waiting for an answer.
br_snapshot_send() {
    { printf '%s\n' "$(printf '%s' "$1" | tr '\n' ' ')" >&"$BR_SNAP_IN"; } 2>/dev/null
}

# br_snapshot_ask SQL: sends one statement and prints its one line answer; fails on a closed session or a timeout.
br_snapshot_ask() {
    local reply
    br_snapshot_send "$1" || return 1
    IFS= read -r -t "$BR_QUERY_TIMEOUT" reply <&"$BR_SNAP_OUT" 2>/dev/null || return 1
    printf '%s\n' "$reply"
}

br_snapshot_close() {
    local pid="$BR_SNAP_PID"
    [ -n "$pid" ] || return 0
    { printf 'COMMIT;\n\\q\n' >&"$BR_SNAP_IN"; } 2>/dev/null
    BR_SNAP_PID=""
    wait "$pid" 2>/dev/null
}
