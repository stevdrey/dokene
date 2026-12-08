# shellcheck shell=bash
# ABOUTME: Shared helpers for scripts/backup-restore.sh (issue 467): private files, checksums, compose calls, the
# ABOUTME: snapshot session of a backup, validation of a backup, and the catalog, isolation and reconcile queries.
#
# Source it from a script that has set BR_ROOT_DIR (the repository root). Nothing here prints a row, a key or a
# password: standard output carries ids, counts and JSON catalogs only, messages go to standard error.

BR_EXIT_USAGE=2      # configuration or usage
BR_EXIT_INVALID=3    # the backup is not valid
BR_EXIT_EXISTS=4     # the target already has a database volume
BR_EXIT_CHECK=5      # a check on the restored data failed
BR_EXIT_RESTORE=6    # pg_restore, the migrate job or the backend failed
BR_EXIT_ITEMS=10     # reconcile found items a person must settle

BR_STATE_ROOT="$BR_ROOT_DIR/.restore"
BR_RESTORE_OVERRIDE="$BR_ROOT_DIR/infra/docker/restore/compose.restore.yaml"
BR_BACKUP_ID_PATTERN='^[0-9]{8}T[0-9]{6}Z-[0-9a-f]{7}$'
BR_EXCLUDED_TABLE='dokene.tenant_context_signing_keys'
# The label compose.restore.yaml puts on the database volume; teardown deletes no volume without it.
BR_RESTORE_LABEL='io.dokene.restore=true'
# Seconds one catalog query of the snapshot session may take before the backup gives up; cmd_backup sets it from
# DOKENE_BACKUP_QUERY_TIMEOUT_SECONDS.
BR_QUERY_TIMEOUT=120
BR_RUNTIME_ROLE='dokene_runtime'
BR_MIGRATION_DIR="$BR_ROOT_DIR/backend/src/main/resources/db/migration"
# The steps of an isolated restore, in order. promote runs all but the last.
BR_RESTORE_STEP_NAMES='validate create-target pg-restore compare migrate invariants isolation reconcile backend'

BR_TMP=""
BR_SNAP_PID=""
BR_SNAP_IN=""
BR_SNAP_OUT=""
BR_PARTIAL_FILES=()
BR_LOCK_DIR=""
BR_CLEANUP_PROJECTS=()
BR_CLEANUP_VOLUMES=()
# A project run with a caller's env file (promote, and check or reconcile given --env-file); see br_compose.
BR_CALLER_PROJECT=""
BR_CALLER_ENV_FILE=""
BR_CALLER_SECRETS_DIR=""
BR_CALLER_COMPOSE_FILES=()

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
    local status=$? project volume
    trap - EXIT
    [ -n "$BR_SNAP_PID" ] && kill "$BR_SNAP_PID" 2>/dev/null
    [ "${#BR_PARTIAL_FILES[@]}" -gt 0 ] && rm -f -- "${BR_PARTIAL_FILES[@]}"
    # Also drops a state root that only ever held the lock, so a refused restore leaves nothing behind.
    [ -n "$BR_LOCK_DIR" ] && rmdir -- "$BR_LOCK_DIR" "$BR_STATE_ROOT" 2>/dev/null
    for project in ${BR_CLEANUP_PROJECTS[@]+"${BR_CLEANUP_PROJECTS[@]}"}; do
        br_teardown_project "$project" >/dev/null 2>&1
    done
    for volume in ${BR_CLEANUP_VOLUMES[@]+"${BR_CLEANUP_VOLUMES[@]}"}; do
        docker volume rm "$volume" >/dev/null 2>&1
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

# br_compose_caller ARGS...: a compose call for the project named in BR_CALLER_PROJECT, with the caller's own env file
# and secrets directory: compose.yaml, then each file of BR_CALLER_COMPOSE_FILES in the order given. The restore
# override is not added, so the real ports apply unless the caller passed it. The same variables are removed from the
# call's environment as for an isolated project.
br_compose_caller() {
    local name file
    local -a clean=() files=(-f "$BR_ROOT_DIR/compose.yaml")
    while IFS= read -r name; do
        clean+=(-u "$name")
    done < <(compgen -e | grep -E '^(DOKENE_|KC_|KEYCLOAK_|SPRING_|SERVER_|COMPOSE_)')
    for file in ${BR_CALLER_COMPOSE_FILES[@]+"${BR_CALLER_COMPOSE_FILES[@]}"}; do
        files+=(-f "$file")
    done
    env ${clean[@]+"${clean[@]}"} DOKENE_SECRETS_DIR="$BR_CALLER_SECRETS_DIR" \
        docker compose -p "$BR_CALLER_PROJECT" --env-file "$BR_CALLER_ENV_FILE" "${files[@]}" "$@"
}

# br_compose PROJECT ARGS...: PROJECT is the project given with a caller's env file, a project this script created (it
# has a state directory), another project name, or empty for the development project of this checkout, which reads
# .env the way dev-env.sh does.
br_compose() {
    local project="$1"
    shift
    if [ -n "$project" ] && [ "$project" = "$BR_CALLER_PROJECT" ]; then
        br_compose_caller "$@"
    elif [ -n "$project" ] && [ -f "$BR_STATE_ROOT/$project/restore.env" ]; then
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

# br_lock_project PROJECT: makes this run the only restore, promote or teardown of PROJECT until it exits. Two restores that both saw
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

# br_psql_runtime PROJECT: the same, as the runtime role, which row level security applies to. The socket trusts local
# connections, so no password is needed; the role's default database does not exist, so the name is always given.
br_psql_runtime() {
    local project="$1"
    shift
    # shellcheck disable=SC2016 # expanded by the shell in the container
    br_compose "$project" exec -T postgres \
        sh -c 'exec psql -X -q -A -t -v ON_ERROR_STOP=1 -U "$1" -d "$POSTGRES_DB"' sh "$BR_RUNTIME_ROLE"
}

# br_key_id PROJECT: the key id compose gives the migrate job. An env file may leave it out, and compose.yaml then
# defaults it, so the effective value is asked of compose and no env file is parsed here.
br_key_id() {
    br_compose "$1" config --format json 2>/dev/null | jq -er '.services.migrate.environment.DOKENE_TENANT_CONTEXT_KEY_ID'
}

# br_migrate PROJECT: runs the one-shot migrate job, built from this checkout, and waits for it to
# exit 0. Its log holds migration names and no row content.
br_migrate() {
    local project="$1" container code
    br_compose "$project" up -d --build migrate >&2 || return 1
    container="$(br_compose "$project" ps -a -q migrate)" && [ -n "$container" ] || return 1
    code="$(docker wait "$container")" || return 1
    [ "$code" = 0 ] || { br_compose "$project" logs --no-color --tail 40 migrate >&2; return 1; }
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
    # What psql says goes to a private file, so a cancelled statement can be told from any other failure.
    coproc BR_COPROC { br_psql "$project" 2> "$BR_TMP/snapshot.err"; }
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
# The server cancels a statement at BR_QUERY_TIMEOUT (statement_timeout, set by the caller); the read waits five
# seconds longer as a backstop for a session that stopped answering at all.
br_snapshot_ask() {
    local reply status
    br_snapshot_send "$1" || return 1
    IFS= read -r -t "$((BR_QUERY_TIMEOUT + 5))" reply <&"$BR_SNAP_OUT" 2>/dev/null
    status=$?
    if [ "$status" -gt 128 ]; then
        # A file, not a variable: the answer is usually read inside a command substitution.
        : > "$BR_TMP/snapshot.timeout"
        return 1
    fi
    [ "$status" -eq 0 ] || return 1
    printf '%s\n' "$reply"
}

# br_snapshot_timed_out: the last failed answer was a query that ran past the timeout, either cut off by the read or
# cancelled by the server, which ends the session.
br_snapshot_timed_out() {
    [ -e "$BR_TMP/snapshot.timeout" ] || grep -q 'statement timeout' "$BR_TMP/snapshot.err" 2>/dev/null
}

br_snapshot_close() {
    local pid="$BR_SNAP_PID"
    [ -n "$pid" ] || return 0
    { printf 'COMMIT;\n\\q\n' >&"$BR_SNAP_IN"; } 2>/dev/null
    BR_SNAP_PID=""
    wait "$pid" 2>/dev/null
}

# --- validation of a backup (AC-10, AC-11); needs no target and creates none

BR_VALIDATE_ERROR=""
BR_VALIDATED_ARCHIVE_SHA=""
BR_VALIDATED_DUMP_SHA=""
# Set by verify, whose output is the list of steps; restore and promote log the steps instead.
BR_VALIDATE_TO_STDOUT=""

br_validate_step() {
    if [ -n "$BR_VALIDATE_TO_STDOUT" ]; then printf '%s %s\n' "$2" "$1"; else br_log "validate: $2 $1"; fi
}
br_validate_fail() { BR_VALIDATE_ERROR="$2"; br_validate_step "$1" FAIL; return 1; }

# br_code_flyway_version: the highest migration version in this checkout, compared as integers.
br_code_flyway_version() {
    # shellcheck disable=SC2012 # migration file names hold no odd characters
    ls "$BR_MIGRATION_DIR" 2>/dev/null | sed -n 's/^V\([0-9][0-9]*\)__.*/\1/p' | sort -n | tail -n 1
}

# br_newest_backup DIR: the id of the newest complete backup. An id starts with its UTC time, so text order is age.
br_newest_backup() {
    local marker id newest=""
    for marker in "$1"/dokene-*.ok; do
        [ -f "$marker" ] || continue
        id="${marker##*/dokene-}"; id="${id%.ok}"
        [[ "$id" =~ $BR_BACKUP_ID_PATTERN ]] || continue
        [[ "$id" > "$newest" ]] && newest="$id"
    done
    [ -n "$newest" ] && printf '%s' "$newest"
}

# br_validate_backup DIR BACKUP_ID IDENTITY WORK: the checks of AC-10 in their order, stopping at the first failure
# with the reason in BR_VALIDATE_ERROR. On success WORK holds dump.pgc and sealed-manifest.json, and the two checksums
# that were verified are in BR_VALIDATED_ARCHIVE_SHA and BR_VALIDATED_DUMP_SHA.
br_validate_backup() {
    local dir="$1" id="$2" identity="$3" work="$4"
    local archive="$dir/dokene-$id.tar.age" sidecar="$dir/dokene-$id.manifest.json" sealed="$work/sealed-manifest.json"
    local expected actual image sealed_version code_version
    BR_VALIDATE_ERROR=""; BR_VALIDATED_ARCHIVE_SHA=""; BR_VALIDATED_DUMP_SHA=""

    { [ -f "$dir/dokene-$id.ok" ] && [ -f "$sidecar" ] && [ -f "$archive" ]; } \
        || { br_validate_fail files "backup $id is not complete in $dir"; return 1; }
    br_validate_step files PASS

    expected="$(jq -r '.archiveSha256 // empty' "$sidecar" 2>/dev/null)" && [[ "$expected" =~ ^[0-9a-f]{64}$ ]] \
        || { br_validate_fail archive-checksum "the sidecar of backup $id cannot be read or holds no archive checksum"; return 1; }
    actual="$(br_sha256 "$archive")" \
        || { br_validate_fail archive-checksum "could not compute the checksum of the archive of backup $id"; return 1; }
    [ "$actual" = "$expected" ] \
        || { br_validate_fail archive-checksum "the archive of backup $id does not match the checksum in its sidecar"; return 1; }
    BR_VALIDATED_ARCHIVE_SHA="$actual"
    br_validate_step archive-checksum PASS

    # Only the two expected members are taken out of the archive. What age says is shown: it tells a wrong key from
    # a damaged archive, and it never prints a key.
    age -d -i "$identity" "$archive" | tar -xf - -C "$work" dump.pgc sealed-manifest.json 2>/dev/null \
        || { br_validate_fail decrypt "backup $id does not decrypt with the given identity, or is not a backup archive"; return 1; }
    br_validate_step decrypt PASS

    jq -e '(.tableRowCounts | type) == "object" and (.tableRowCounts | length) > 0' "$sealed" >/dev/null 2>&1 \
        || { br_validate_fail sealed-manifest "the sealed manifest of backup $id cannot be read or holds no table counts"; return 1; }
    br_validate_step sealed-manifest PASS

    # The file name is not proof: an archive copied over another backup's name still carries its own sealed id.
    jq -e --arg id "$id" '.backupId == $id' "$sealed" >/dev/null 2>&1 \
        || { br_validate_fail backup-id "the archive named $id was sealed under another backup id"; return 1; }
    jq -e --arg id "$id" '.backupId == $id' "$sidecar" >/dev/null 2>&1 \
        || { br_validate_fail backup-id "the sidecar named $id was written for another backup id"; return 1; }
    br_validate_step backup-id PASS

    jq -e --slurpfile sidecar "$sidecar" '.gitSha == $sidecar[0].gitSha and .flywayVersion == $sidecar[0].flywayVersion
        and (.flywayVersion | type) == "number"' "$sealed" >/dev/null 2>&1 \
        || { br_validate_fail sealed-values "the sealed commit or migration version of backup $id differs from its sidecar"; return 1; }
    br_validate_step sealed-values PASS

    expected="$(jq -r '.dumpSha256 // empty' "$sealed")"
    actual="$(br_sha256 "$work/dump.pgc")" \
        || { br_validate_fail dump-checksum "could not compute the checksum of the dump of backup $id"; return 1; }
    [ "$actual" = "$expected" ] \
        || { br_validate_fail dump-checksum "the dump of backup $id does not match the checksum in its sealed manifest"; return 1; }
    BR_VALIDATED_DUMP_SHA="$actual"
    br_validate_step dump-checksum PASS

    # Read in a container with no network, so no target exists yet and the host needs no PostgreSQL tools.
    image="$(br_postgres_image)" && [ -n "$image" ] \
        && docker run --rm --network none -i "$image" pg_restore --list < "$work/dump.pgc" >/dev/null 2>&1 \
        || { br_validate_fail dump-list "pg_restore cannot read the dump of backup $id"; return 1; }
    br_validate_step dump-list PASS

    sealed_version="$(jq -r '.flywayVersion' "$sealed")"
    code_version="$(br_code_flyway_version)"
    [[ "$code_version" =~ ^[0-9]+$ ]] \
        || { br_validate_fail version "could not read the newest migration version of this checkout"; return 1; }
    [[ "$sealed_version" =~ ^[0-9]+$ ]] \
        || { br_validate_fail version "the migration version $sealed_version of backup $id is not a whole number"; return 1; }
    [ "$sealed_version" -le "$code_version" ] \
        || { br_validate_fail version "backup $id is at migration version $sealed_version, newer than version $code_version of this checkout"; return 1; }
    br_validate_step version PASS
}

# --- retention (AC-19)

# br_prune_backups DIR KEEP: removes complete backups beyond the newest KEEP, and files of incomplete sets older than
# 24 hours. Only files with one of the three backup names are ever removed.
br_prune_backups() {
    local dir="$1" keep="$2" marker id file name
    local -a complete=()
    for marker in "$dir"/dokene-*.ok; do
        [ -f "$marker" ] || continue
        id="${marker##*/dokene-}"; id="${id%.ok}"
        [[ "$id" =~ $BR_BACKUP_ID_PATTERN ]] && complete+=("$id")
    done
    if [ "${#complete[@]}" -gt "$keep" ]; then
        # Ids are written by the glob in text order, oldest first.
        for id in "${complete[@]:0:$((${#complete[@]} - keep))}"; do
            # The marker goes first, so a prune that is cut short leaves an incomplete set, never a restorable half.
            rm -f -- "$dir/dokene-$id.ok" "$dir/dokene-$id.manifest.json" "$dir/dokene-$id.tar.age" || return 1
            br_log "retention: removed backup $id"
        done
    fi
    while IFS= read -r file; do
        name="${file##*/}"
        [[ "$name" =~ ^dokene-([0-9]{8}T[0-9]{6}Z-[0-9a-f]{7})\.(tar\.age|manifest\.json)$ ]] || continue
        id="${BASH_REMATCH[1]}"
        [ -e "$dir/dokene-$id.ok" ] && continue
        rm -f -- "$file" || return 1
        br_log "retention: removed $name of an incomplete backup"
    done < <(find "$dir" -maxdepth 1 -type f -name 'dokene-*' -mmin +1440 2>/dev/null)
    return 0
}

# --- checks on a restored database (AC-14, AC-15). Each prints one line per check: PASS, FAIL or SKIPPED and a name.

br_check_line() { printf '%s %s\n' "$1" "$2"; }

# Tables that must be shielded and are not: every table with a tenant_id column, and dokene.tenants, needs row level
# security enabled and forced with at least one policy. `covered` proves the list was not empty.
BR_SQL_UNSHIELDED_TABLES="
SELECT jsonb_build_object('covered', count(*), 'unshielded', coalesce(jsonb_agg(t.name ORDER BY t.name) FILTER (WHERE NOT t.shielded), '[]'::jsonb))
FROM (
    SELECT n.nspname || '.' || c.relname AS name,
        c.relrowsecurity AND c.relforcerowsecurity AND EXISTS (SELECT 1 FROM pg_policies p
            WHERE p.schemaname = n.nspname AND p.tablename = c.relname) AS shielded
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'dokene' AND c.relkind = 'r'
        AND (c.relname = 'tenants' OR EXISTS (SELECT 1 FROM pg_attribute a
            WHERE a.attrelid = c.oid AND a.attname = 'tenant_id' AND NOT a.attisdropped))
) t;"

# How many functions named dokene.verification_signing_key exist, and how many the runtime role or PUBLIC may run.
BR_SQL_KEY_FUNCTION="
SELECT count(*) || ' ' || count(*) FILTER (WHERE has_function_privilege('$BR_RUNTIME_ROLE', p.oid, 'EXECUTE')
    OR has_function_privilege('public', p.oid, 'EXECUTE'))
FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
WHERE n.nspname = 'dokene' AND p.proname = 'verification_signing_key';"

# ACTIVE signing key rows, and how many of them carry the configured key id (psql variable key_id).
BR_SQL_ACTIVE_KEYS="
SELECT count(*) FILTER (WHERE status = 'ACTIVE') || ' ' || count(*) FILTER (WHERE status = 'ACTIVE' AND key_id = :'key_id')
FROM $BR_EXCLUDED_TABLE;"

# br_check_invariants PROJECT KEY_ID: the fixed invariants every restored and migrated database must meet (phase 2).
br_check_invariants() {
    local project="$1" key_id="$2" answer failed=0
    answer="$(printf '%s\n' "$BR_SQL_UNSHIELDED_TABLES" | br_psql "$project")" \
        && jq -e '.covered > 0 and .unshielded == []' <<< "$answer" >/dev/null 2>&1
    if [ $? -eq 0 ]; then
        br_check_line PASS rls-forced
    else
        br_check_line FAIL rls-forced; failed=1
        jq -r '.unshielded[]? | "  not enabled and forced with a policy: \(.)"' <<< "$answer" >&2 2>/dev/null
    fi
    answer="$(printf '%s\n' "$BR_SQL_KEY_FUNCTION" | br_psql "$project")"
    if [[ "$answer" =~ ^[1-9][0-9]*\ 0$ ]]; then br_check_line PASS signing-key-function; else br_check_line FAIL signing-key-function; failed=1; fi
    answer="$(printf '%s\n' "$BR_SQL_ACTIVE_KEYS" | br_psql "$project" -v "key_id=$key_id")"
    if [ "$answer" = "1 1" ]; then br_check_line PASS signing-key-row; else br_check_line FAIL signing-key-row; failed=1; fi
    return "$failed"
}

# Writes the probe statement for the probe set: every forced table on which the runtime role holds SELECT. The
# statement counts the rows of each table, filtered to the tenant in the psql variable `tenant` unless it is empty,
# and answers with one JSON object. The tenant column is `id` for dokene.tenants and `tenant_id` everywhere else.
# Names are quoted by the server.
BR_SQL_PROBE_STATEMENT="
SELECT coalesce('SELECT coalesce(jsonb_object_agg(t, c), ''{}''::jsonb) FROM (' || string_agg(format(
    'SELECT %L::text AS t, count(*) AS c FROM %I.%I%s', n.nspname || '.' || c.relname, n.nspname, c.relname,
    CASE WHEN :'tenant' = '' THEN '' ELSE format(' WHERE %I = %L::uuid',
        CASE WHEN n.nspname = 'dokene' AND c.relname = 'tenants' THEN 'id' ELSE 'tenant_id' END, :'tenant') END),
    ' UNION ALL ' ORDER BY n.nspname, c.relname) || ') q;', 'SELECT ''{}''::jsonb;')
FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
WHERE c.relkind = 'r' AND c.relforcerowsecurity AND has_table_privilege('$BR_RUNTIME_ROLE', c.oid, 'SELECT');"

BR_SQL_TWO_TENANTS="SELECT coalesce(string_agg(id::text, ' ' ORDER BY id), '') FROM (SELECT id FROM dokene.tenants ORDER BY id LIMIT 2) t;"

# A verified tenant context for the tenant in the psql variable `tenant`, signed in this bootstrap session with the
# ACTIVE key of key id `key_id`. Only the payload and the signature leave the session, never the key.
BR_SQL_TENANT_CONTEXT="
SELECT jsonb_build_object('payload', p.payload,
    'signature', encode(dokene.hmac(convert_to(p.payload, 'UTF8'), k.signing_key, 'sha256'), 'hex'))
FROM $BR_EXCLUDED_TABLE k,
    LATERAL (SELECT 'tenant|' || k.key_id || '|' || :'tenant' || '|'
        || (extract(epoch FROM statement_timestamp())::bigint + 60)::text || '|'
        || replace(gen_random_uuid()::text, '-', '') AS payload) p
WHERE k.status = 'ACTIVE' AND k.key_id = :'key_id';"

# br_check_isolation PROJECT KEY_ID WORK: behavior probes as the runtime role. With no tenant context every table of
# the probe set shows zero rows. With tenant A's verified context each table shows exactly tenant A's rows, and a
# query for tenant B shows none. WORK is a private directory for the probe statements.
br_check_isolation() {
    local project="$1" key_id="$2" work="$3" failed=0 tenants tenant_a tenant_b context payload signature
    local visible expected foreign
    printf '%s\n' "$BR_SQL_PROBE_STATEMENT" | br_psql "$project" -v tenant= > "$work/probe-all.sql" \
        && visible="$(br_psql_runtime "$project" < "$work/probe-all.sql" 2>/dev/null)" \
        && jq -e 'length > 0 and all(.[]; . == 0)' <<< "$visible" >/dev/null 2>&1
    if [ $? -eq 0 ]; then
        br_check_line PASS no-context
    else
        br_check_line FAIL no-context; failed=1
        jq -r 'to_entries[] | select(.value != 0) | "  visible with no tenant context: \(.key) (\(.value) rows)"' <<< "${visible:-{\}}" >&2 2>/dev/null
    fi

    tenants="$(printf '%s\n' "$BR_SQL_TWO_TENANTS" | br_psql "$project")" || { br_check_line FAIL tenant-pair; return 1; }
    read -r tenant_a tenant_b <<< "$tenants"
    if [ -z "$tenant_b" ]; then
        br_check_line SKIPPED tenant-pair
        return "$failed"
    fi
    context="$(printf '%s\n' "$BR_SQL_TENANT_CONTEXT" | br_psql "$project" -v "tenant=$tenant_a" -v "key_id=$key_id")" \
        && payload="$(jq -er .payload <<< "$context")" && signature="$(jq -er .signature <<< "$context")" \
        && [[ "$payload" =~ ^tenant\|[0-9a-zA-Z_-]{1,32}\|[0-9a-f-]{36}\|[0-9]{10}\|[0-9a-f]{32}$ ]] \
        && [[ "$signature" =~ ^[0-9a-f]{64}$ ]] \
        && printf '%s\n' "$BR_SQL_PROBE_STATEMENT" | br_psql "$project" -v "tenant=$tenant_a" > "$work/probe-a.sql" \
        && printf '%s\n' "$BR_SQL_PROBE_STATEMENT" | br_psql "$project" -v "tenant=$tenant_b" > "$work/probe-b.sql" \
        && expected="$(br_psql "$project" < "$work/probe-a.sql")" \
        || { br_check_line FAIL tenant-pair; return 1; }
    # The two values were checked against their patterns above, so they are safe inside the statements. They travel
    # on standard input, never on a command line.
    {
        printf "BEGIN READ ONLY;\nSET LOCAL dokene.tenant_context = '%s';\nSET LOCAL dokene.tenant_context_signature = '%s';\n" "$payload" "$signature"
        cat "$work/probe-all.sql" "$work/probe-b.sql"
        printf 'COMMIT;\n'
    } > "$work/probe-session.sql"
    {
        IFS= read -r visible && IFS= read -r foreign
    } < <(br_psql_runtime "$project" < "$work/probe-session.sql" 2>/dev/null)
    if jq -en --argjson visible "${visible:-null}" --argjson expected "${expected:-null}" --argjson foreign "${foreign:-null}" \
        '($visible | type) == "object" and ($visible | length) > 0 and $visible == $expected
         and ($foreign | type) == "object" and all($foreign[]; . == 0)' >/dev/null 2>&1; then
        br_check_line PASS tenant-pair
    else
        br_check_line FAIL tenant-pair; failed=1
        jq -rn --argjson visible "${visible:-{\}}" --argjson expected "${expected:-{\}}" --argjson foreign "${foreign:-{\}}" '
            (($expected | keys)[] | select($visible[.] != $expected[.])
                | "  \(.): tenant A has \($expected[.]) rows, its context shows \($visible[.] // "none")"),
            ($foreign | to_entries[] | select(.value != 0) | "  \(.key): \(.value) rows of tenant B are visible to tenant A")' >&2 2>/dev/null
    fi
    return "$failed"
}

# --- reconcile (AC-17): what was in flight when the backup was taken

# One JSON object, every tenant present: R1 claimed work, R2 work with an unknown outcome, R3 messages being sent,
# R4 open messages. The R2 predicate is the one in the index uq_follow_up_work_items_open_customer.
BR_SQL_RECONCILE="
BEGIN READ ONLY;
SELECT coalesce(jsonb_object_agg(t.id::text, jsonb_build_object(
    'R1', (SELECT coalesce(jsonb_agg(w.candidate_id ORDER BY w.candidate_id), '[]'::jsonb) FROM dokene.follow_up_work_items w
        WHERE w.tenant_id = t.id AND w.state = 'CLAIMED'),
    'R2', (SELECT coalesce(jsonb_agg(w.candidate_id ORDER BY w.candidate_id), '[]'::jsonb) FROM dokene.follow_up_work_items w
        WHERE w.tenant_id = t.id AND w.state = 'EXHAUSTED' AND w.last_failure IN ('OUTCOME_UNKNOWN', 'LEASE_EXPIRED')),
    'R3', (SELECT coalesce(jsonb_agg(m.id ORDER BY m.id), '[]'::jsonb) FROM dokene.outbound_messages m
        WHERE m.tenant_id = t.id AND m.status = 'SENDING'),
    'R4', (SELECT coalesce(jsonb_agg(m.id ORDER BY m.id), '[]'::jsonb) FROM dokene.outbound_messages m
        WHERE m.tenant_id = t.id AND m.status IN ('PENDING_APPROVAL', 'APPROVED', 'QUEUED')))), '{}'::jsonb)
FROM dokene.tenants t;
COMMIT;"

# br_reconcile PROJECT OUT_DIR: writes OUT_DIR/reconcile-ids.json (mode 600) and prints one line per tenant and
# category, `<tenantId> R<n> <count>`, zeros included. Returns 0 when nothing remains, BR_EXIT_ITEMS when an item
# does, 1 when the report could not be made. It writes nothing to the database and prints no row content.
br_reconcile() {
    local project="$1" out="$2" report
    report="$(printf '%s\n' "$BR_SQL_RECONCILE" | br_psql "$project")" \
        && jq -e 'type == "object"' <<< "$report" >/dev/null 2>&1 || return 1
    jq . <<< "$report" | br_write_private "$out/reconcile-ids.json" 600 || return 1
    jq -r 'to_entries | sort_by(.key)[] | .key as $tenant | ("R1", "R2", "R3", "R4") as $category
        | "\($tenant) \($category) \(.value[$category] | length)"' <<< "$report" || return 1
    jq -e '[.[][] | length] | add // 0 | . == 0' <<< "$report" >/dev/null && return 0
    return "$BR_EXIT_ITEMS"
}
