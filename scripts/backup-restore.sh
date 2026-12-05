#!/usr/bin/env bash
# ABOUTME: Makes an encrypted backup of the Dokene database and restores it into an isolated compose project that
# ABOUTME: shares no volume, network or host port with any other stack, then compares the restored row counts.
# ==============================================================================
# backup-restore.sh - back up the database and restore it into an isolated stack (issue 467)
#
# Usage:
#   ./scripts/backup-restore.sh backup [--project <name>]
#   ./scripts/backup-restore.sh restore --backup <backupId> --identity <private key file>
#   ./scripts/backup-restore.sh teardown [--project <name>]
#   ./scripts/backup-restore.sh rehearse
#   ./scripts/backup-restore.sh help
#
# backup    writes dokene-<backupId>.tar.age, .manifest.json and .ok into DOKENE_BACKUP_DIR and prints the backupId.
#           The archive is encrypted with age to every public key in DOKENE_BACKUP_RECIPIENTS_FILE.
# restore   puts the backup into the compose project DOKENE_RESTORE_PROJECT, with env and secret files generated
#           under .restore/<project>/, and compares every table's row count with the sealed manifest.
# teardown  removes a restore project (its containers, network, volume and .restore/<project>/).
# rehearse  proves the whole path on synthetic data in throwaway projects; this is what CI runs.
#
# Environment:
#   DOKENE_BACKUP_DIR              where backups are written and read (default ./.backups in this checkout)
#   DOKENE_BACKUP_RECIPIENTS_FILE  file of age public keys, one per line (required by backup)
#   DOKENE_BACKUP_MIN_RECIPIENTS   fewest recipients backup accepts (default 2)
#   DOKENE_RESTORE_PROJECT         compose project of the restore (default dokene-restore; must end in -restore)
#
# Exit codes: 0 done, 1 failed, 2 configuration or usage, 3 the backup is not valid, 4 the target already has a
# database volume, 5 a check on the restored data failed, 6 the restore target did not start or pg_restore failed.
#
# Needs bash 4 or newer, Docker with Compose 2.27.2 or newer, age, jq, tar, git and openssl.
# ==============================================================================

set -uo pipefail
umask 077

BR_ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BR_SELF="$BR_ROOT_DIR/scripts/backup-restore.sh"
# shellcheck source=scripts/lib/backup-restore.sh
. "$BR_ROOT_DIR/scripts/lib/backup-restore.sh"

usage() {
    awk '/^# ABOUTME:/ { next } NR > 1 && /^#/ { print; if (/^# =+$/ && ++rules == 2) exit } NR > 1 && !/^#/ { exit }' \
        "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
}

backup_dir() { printf '%s' "${DOKENE_BACKUP_DIR:-$BR_ROOT_DIR/.backups}"; }

# ------------------------------------------------------------------------------
# backup
# ------------------------------------------------------------------------------

# count_recipients FILE: prints the number of age public keys; fails on a line that is neither a key, a comment nor
# blank, so a typo cannot silently drop a recipient. Returns 2 for a key listed twice: the count would say two people
# can open the backup when one can.
count_recipients() {
    local line count=0
    local -A seen=()
    while IFS= read -r line || [ -n "$line" ]; do
        case "$line" in
            ''|'#'*) continue ;;
        esac
        [[ "$line" =~ ^age1[0-9a-z]+$ ]] || return 1
        [ -z "${seen[$line]:-}" ] || return 2
        seen[$line]=1
        count=$((count + 1))
    done < "$1"
    printf '%s' "$count"
}

cmd_backup() {
    local project=""
    while [ $# -gt 0 ]; do
        case "$1" in
            --project) [ $# -ge 2 ] || br_die "$BR_EXIT_USAGE" "--project needs a value"; project="$2"; shift 2 ;;
            *) br_die "$BR_EXIT_USAGE" "unknown option for backup: $1" ;;
        esac
    done

    local dir recipients="${DOKENE_BACKUP_RECIPIENTS_FILE:-}" minimum="${DOKENE_BACKUP_MIN_RECIPIENTS:-2}" count
    dir="$(backup_dir)"
    [[ "$minimum" =~ ^[1-9][0-9]*$ ]] || br_die "$BR_EXIT_USAGE" "DOKENE_BACKUP_MIN_RECIPIENTS must be a whole number of at least 1"
    [ -n "$recipients" ] || br_die "$BR_EXIT_USAGE" "set DOKENE_BACKUP_RECIPIENTS_FILE to a file of age public keys"
    [ -f "$recipients" ] && [ -r "$recipients" ] || br_die "$BR_EXIT_USAGE" "the recipients file $recipients cannot be read"
    count="$(count_recipients "$recipients")"
    case $? in
        0) ;;
        2) br_die "$BR_EXIT_USAGE" "the recipients file $recipients lists the same key twice" ;;
        *) br_die "$BR_EXIT_USAGE" "the recipients file $recipients holds a line that is not an age public key" ;;
    esac
    [ "$count" -ge "$minimum" ] \
        || br_die "$BR_EXIT_USAGE" "the recipients file $recipients holds $count recipient(s); at least $minimum are required"
    br_require_tools docker age jq tar git
    if [ -e "$dir" ]; then
        br_private_dir "$dir" || br_die "$BR_EXIT_USAGE" "DOKENE_BACKUP_DIR ($dir) must be a directory of your own with mode 700"
    fi

    local git_sha stamp backup_id created_at
    git_sha="$(git -C "$BR_ROOT_DIR" rev-parse HEAD 2>/dev/null)"
    [[ "$git_sha" =~ ^[0-9a-f]{40}$ ]] || br_die "$BR_EXIT_USAGE" "could not read the commit of this checkout"
    stamp="$(date -u +%Y%m%dT%H%M%SZ)"
    backup_id="$stamp-${git_sha:0:7}"
    [[ "$backup_id" =~ $BR_BACKUP_ID_PATTERN ]] || br_die 1 "could not build a backup id from the clock"
    created_at="${stamp:0:4}-${stamp:4:2}-${stamp:6:2}T${stamp:9:2}:${stamp:11:2}:${stamp:13:2}Z"
    local archive="$dir/dokene-$backup_id.tar.age" sidecar="$dir/dokene-$backup_id.manifest.json" marker="$dir/dokene-$backup_id.ok"
    if [ -e "$archive" ] || [ -e "$sidecar" ] || [ -e "$marker" ]; then
        br_die "$BR_EXIT_USAGE" "a backup with id $backup_id already exists in $dir"
    fi

    br_private_tmp
    local work="$BR_TMP/backup"
    mkdir "$work" || br_die 1 "could not prepare the private temporary directory"

    # One snapshot for everything: the counts, the catalogs and the dump (AC-5).
    local snapshot flyway_version postgres_version
    br_snapshot_open "$project"
    br_snapshot_send 'BEGIN ISOLATION LEVEL REPEATABLE READ;' || br_die 1 "could not open a database session"
    snapshot="$(br_snapshot_ask 'SELECT pg_export_snapshot();')" && [ -n "$snapshot" ] \
        || br_die 1 "could not open a database session in the postgres container"
    br_snapshot_ask "$(br_sql_row_counts true)" > "$work/table-row-counts.json" \
        && br_snapshot_ask "$BR_SQL_RLS_TABLES" > "$work/rls-tables.json" \
        && br_snapshot_ask "$BR_SQL_RUNTIME_GRANTS" > "$work/runtime-grants.json" \
        && flyway_version="$(br_snapshot_ask "$BR_SQL_FLYWAY_VERSION")" \
        && postgres_version="$(br_snapshot_ask "$BR_SQL_SERVER_VERSION")" \
        || br_die 1 "could not read the catalog in the backup snapshot"
    [[ "$flyway_version" =~ ^[1-9][0-9]*$ ]] || br_die 1 "the database has no successful migration to record"
    jq -e 'type == "object"' "$work/table-row-counts.json" >/dev/null 2>&1 \
        && jq -e 'type == "array"' "$work/rls-tables.json" >/dev/null 2>&1 \
        && jq -e 'type == "array"' "$work/runtime-grants.json" >/dev/null 2>&1 \
        || br_die 1 "the catalog answers of the backup snapshot are not the expected JSON"

    if [ -n "${DOKENE_BACKUP_TEST_HOLD_FIFO:-}" ]; then
        # Test hook: lets a test write a row after the snapshot is exported and before pg_dump runs.
        br_log "holding before pg_dump until the test FIFO is written"
        read -r _ < "$DOKENE_BACKUP_TEST_HOLD_FIFO" || true
    fi

    # shellcheck disable=SC2016 # expanded by the shell in the container
    br_compose "$project" exec -T postgres sh -c \
        'exec pg_dump -U "$POSTGRES_USER" -d "$POSTGRES_DB" --format=custom --snapshot="$2" --exclude-table-data="$1"' \
        sh "$BR_EXCLUDED_TABLE" "$snapshot" < /dev/null > "$work/dump.pgc" \
        || br_die 1 "pg_dump failed"
    br_snapshot_close
    [ -s "$work/dump.pgc" ] || br_die 1 "pg_dump wrote an empty dump"

    local dump_sha archive_sha
    dump_sha="$(br_sha256 "$work/dump.pgc")" || br_die 1 "could not compute the checksum of the dump"
    jq -n --arg backupId "$backup_id" --arg gitSha "$git_sha" --argjson flywayVersion "$flyway_version" \
        --arg dumpSha256 "$dump_sha" --arg excluded "$BR_EXCLUDED_TABLE" \
        --slurpfile counts "$work/table-row-counts.json" --slurpfile rls "$work/rls-tables.json" \
        --slurpfile grants "$work/runtime-grants.json" \
        '{backupId: $backupId, gitSha: $gitSha, flywayVersion: $flywayVersion, dumpSha256: $dumpSha256,
          tableRowCounts: $counts[0], excludedTableData: [$excluded], rlsTables: $rls[0], runtimeGrants: $grants[0]}' \
        > "$work/sealed-manifest.json" || br_die 1 "could not write the sealed manifest"

    if [ ! -e "$dir" ]; then
        mkdir -p "$dir" && chmod 700 "$dir" || br_die 1 "could not create $dir"
    fi
    # The id is claimed by creating the archive file, so of two backups started in the same second only one goes
    # on, and the other stops before it owns any file to clean up.
    ( set -o noclobber; : > "$archive" ) 2>/dev/null \
        || br_die "$BR_EXIT_USAGE" "a backup with id $backup_id already exists in $dir"
    BR_PARTIAL_FILES=("$archive" "$sidecar" "$marker")
    # COPYFILE_DISABLE keeps macOS tar from adding its own metadata members.
    COPYFILE_DISABLE=1 tar -C "$work" -cf - dump.pgc sealed-manifest.json | age -R "$recipients" -o "$archive" \
        || br_die 1 "could not encrypt the archive"
    chmod 600 "$archive" || br_die 1 "could not set the archive mode"
    archive_sha="$(br_sha256 "$archive")" || br_die 1 "could not compute the checksum of the archive"
    jq -n --arg backupId "$backup_id" --arg createdAt "$created_at" --arg gitSha "$git_sha" \
        --argjson flywayVersion "$flyway_version" --arg postgresVersion "$postgres_version" \
        --argjson archiveBytes "$(br_bytes "$archive")" --arg archiveSha256 "$archive_sha" \
        --argjson recipientCount "$count" \
        '{formatVersion: 1, backupId: $backupId, createdAt: $createdAt, gitSha: $gitSha, flywayVersion: $flywayVersion,
          postgresVersion: $postgresVersion, archiveBytes: $archiveBytes, archiveSha256: $archiveSha256,
          recipientCount: $recipientCount}' \
        | br_write_private "$sidecar" 600 || br_die 1 "could not write the sidecar"
    # The marker is written last: a backup without it is incomplete and is never restored.
    : | br_write_private "$marker" 600 || br_die 1 "could not write the .ok marker"
    BR_PARTIAL_FILES=()
    br_log "backup $backup_id is complete in $dir"
    printf '%s\n' "$backup_id"
}

# ------------------------------------------------------------------------------
# restore
# ------------------------------------------------------------------------------

RESTORE_STEPS=()
RESTORE_STEP_STARTED=0
RESTORE_STATE=""
RESTORE_BACKUP_ID=""
RESTORE_PROJECT=""

step_start() { RESTORE_STEP_STARTED=$SECONDS; br_log "restore: $1"; }
step_record() {
    RESTORE_STEPS+=("$(jq -cn --arg name "$1" --arg result "$2" --argjson seconds "$((SECONDS - RESTORE_STEP_STARTED))" \
        '{name: $name, result: $result, seconds: $seconds}')")
}

# write_result STATUS FAILED_STEP: restore-result.json in the project's state directory.
write_result() {
    printf '%s\n' ${RESTORE_STEPS[@]+"${RESTORE_STEPS[@]}"} | jq -s --arg backupId "$RESTORE_BACKUP_ID" \
        --arg project "$RESTORE_PROJECT" --arg status "$1" --arg failedStep "$2" \
        --arg finishedAt "$(date -u +%Y-%m-%dT%H:%M:%SZ)" \
        '{backupId: $backupId, project: $project, status: $status,
          failedStep: (if $failedStep == "" then null else $failedStep end), finishedAt: $finishedAt, steps: .}' \
        | br_write_private "$RESTORE_STATE/restore-result.json" 600
}

# restore_fail CODE STEP MESSAGE: records the failing step, writes the result and stops.
restore_fail() {
    step_record "$2" FAIL
    write_result FAILED "$2"
    br_die "$1" "$3"
}

cmd_restore() {
    local backup_id="" identity=""
    while [ $# -gt 0 ]; do
        case "$1" in
            --backup) [ $# -ge 2 ] || br_die "$BR_EXIT_USAGE" "--backup needs a value"; backup_id="$2"; shift 2 ;;
            --identity) [ $# -ge 2 ] || br_die "$BR_EXIT_USAGE" "--identity needs a value"; identity="$2"; shift 2 ;;
            *) br_die "$BR_EXIT_USAGE" "unknown option for restore: $1" ;;
        esac
    done
    local project="${DOKENE_RESTORE_PROJECT:-dokene-restore}" dir
    dir="$(backup_dir)"
    [ -n "$backup_id" ] || br_die "$BR_EXIT_USAGE" "restore needs --backup <backupId>"
    [ -n "$identity" ] || br_die "$BR_EXIT_USAGE" "restore needs --identity <private key file>"
    [[ "$backup_id" =~ $BR_BACKUP_ID_PATTERN ]] || br_die "$BR_EXIT_USAGE" "$backup_id is not a backup id"
    [ -f "$identity" ] && [ -r "$identity" ] || br_die "$BR_EXIT_USAGE" "the identity file $identity cannot be read"
    br_valid_restore_project "$project" \
        || br_die "$BR_EXIT_USAGE" "DOKENE_RESTORE_PROJECT ($project) must end in -restore"
    br_require_tools docker age jq tar openssl
    if [ -e "$dir" ]; then
        br_private_dir "$dir" || br_die "$BR_EXIT_USAGE" "DOKENE_BACKUP_DIR ($dir) must be a directory of your own with mode 700"
    fi

    br_lock_project "$project"
    case $? in
        0) ;;
        2) br_die 1 "another restore into $project is running; if none is, one was killed: remove $BR_STATE_ROOT/$project.lock" ;;
        *) br_die 1 "could not write $BR_STATE_ROOT" ;;
    esac

    # Checked before anything else touches the backup or the target (AC-7).
    br_volume_exists "$project" && br_die "$BR_EXIT_EXISTS" \
        "the project $project already has a database volume; run teardown --project $project first"

    RESTORE_PROJECT="$project"
    RESTORE_BACKUP_ID="$backup_id"
    RESTORE_STATE="$BR_STATE_ROOT/$project"
    br_new_state "$project" || br_die 1 "could not write $RESTORE_STATE"
    br_private_tmp
    local work="$BR_TMP/restore"
    mkdir "$work" || br_die 1 "could not prepare the private temporary directory"

    step_start validate
    local archive="$dir/dokene-$backup_id.tar.age"
    { [ -f "$dir/dokene-$backup_id.ok" ] && [ -f "$dir/dokene-$backup_id.manifest.json" ] && [ -f "$archive" ]; } \
        || restore_fail "$BR_EXIT_INVALID" validate "backup $backup_id is not complete in $dir"
    # Only the two expected members are taken out of the archive. What age says is shown: it tells a wrong key from
    # a damaged archive, and it never prints a key.
    age -d -i "$identity" "$archive" | tar -xf - -C "$work" dump.pgc sealed-manifest.json 2>/dev/null \
        || restore_fail "$BR_EXIT_INVALID" validate "backup $backup_id does not decrypt with the given identity, or is not a backup archive"
    jq -e '(.tableRowCounts | type) == "object" and (.tableRowCounts | length) > 0' "$work/sealed-manifest.json" >/dev/null 2>&1 \
        || restore_fail "$BR_EXIT_INVALID" validate "the sealed manifest of backup $backup_id cannot be read or holds no table counts"
    # The file name is not proof: an archive copied over another backup's name still carries its own sealed id.
    jq -e --arg id "$backup_id" '.backupId == $id' "$work/sealed-manifest.json" >/dev/null 2>&1 \
        || restore_fail "$BR_EXIT_INVALID" validate "the archive named $backup_id was sealed under another backup id"
    step_record validate PASS

    step_start create-target
    br_compose "$project" up -d --wait postgres >&2 && br_wait_postgres "$project" \
        || restore_fail "$BR_EXIT_RESTORE" create-target "the postgres container of $project did not start"
    step_record create-target PASS

    step_start pg-restore
    # The dump is streamed on standard input: the container's /tmp is too small to hold it. Owners and grants are
    # kept (no --no-owner, no --no-acl), since they are what make the forced policies work. A failed COPY quotes
    # the row it stopped at, so the messages go to a private file and never to the terminal or a captured log.
    local restore_messages="$RESTORE_STATE/pg-restore.err"
    # shellcheck disable=SC2016 # expanded by the shell in the container
    br_compose "$project" exec -T postgres sh -c \
        'exec pg_restore -U "$POSTGRES_USER" -d "$POSTGRES_DB" --exit-on-error' < "$work/dump.pgc" > "$restore_messages" 2>&1 \
        || restore_fail "$BR_EXIT_RESTORE" pg-restore \
            "pg_restore failed in $project; its messages are in $restore_messages, which may quote row content"
    rm -f -- "$restore_messages"
    step_record pg-restore PASS

    step_start compare
    local differences
    br_sql_row_counts false | br_psql "$project" > "$work/restored-row-counts.json" \
        || restore_fail "$BR_EXIT_CHECK" compare "could not count the restored rows"
    differences="$(jq -r --slurpfile restored "$work/restored-row-counts.json" '
        .tableRowCounts as $sealed | $restored[0] as $target
        | (($sealed | keys) + ($target | keys) | unique)[] | select($sealed[.] != $target[.])
        | "\(.): sealed \($sealed[.] // "no such table"), restored \($target[.] // "no such table")"' "$work/sealed-manifest.json")" \
        || restore_fail "$BR_EXIT_CHECK" compare "could not compare the row counts"
    if [ -n "$differences" ]; then
        br_log "$differences"
        restore_fail "$BR_EXIT_CHECK" compare "the restored row counts differ from the sealed manifest"
    fi
    step_record compare PASS

    write_result PASSED "" || br_die 1 "could not write the restore result"
    br_log "restore of $backup_id into $project passed; result in $RESTORE_STATE/restore-result.json"
}

# ------------------------------------------------------------------------------
# teardown
# ------------------------------------------------------------------------------

cmd_teardown() {
    local project="${DOKENE_RESTORE_PROJECT:-dokene-restore}"
    while [ $# -gt 0 ]; do
        case "$1" in
            --project) [ $# -ge 2 ] || br_die "$BR_EXIT_USAGE" "--project needs a value"; project="$2"; shift 2 ;;
            *) br_die "$BR_EXIT_USAGE" "unknown option for teardown: $1" ;;
        esac
    done
    br_valid_restore_project "$project" \
        || br_die "$BR_EXIT_USAGE" "teardown only removes a project whose name ends in -restore, not $project"
    br_require_tools docker openssl
    br_teardown_project "$project" >&2
    case $? in
        0) ;;
        2) br_die "$BR_EXIT_USAGE" "the database volume of $project was not made by this script (it has no $BR_RESTORE_LABEL label); nothing was removed" ;;
        *) br_die 1 "could not remove the project $project" ;;
    esac
    br_log "removed the project $project and its restore state"
}

# ------------------------------------------------------------------------------
# rehearse
# ------------------------------------------------------------------------------

REHEARSE_FAILURES=0
rh_pass() { printf 'ok   %s\n' "$1"; }
rh_fail() { printf 'FAIL %s\n' "$1"; REHEARSE_FAILURES=$((REHEARSE_FAILURES + 1)); }
rh_check() { local name="$1"; shift; if "$@" > /dev/null; then rh_pass "$name"; else rh_fail "$name"; fi; }
rh_refute() { local name="$1"; shift; if "$@" > /dev/null; then rh_fail "$name"; else rh_pass "$name"; fi; }
# rh_must: a step the rest depends on; the rehearsal stops when it fails.
rh_must() {
    local name="$1"; shift
    if "$@" > /dev/null; then rh_pass "$name"; else rh_fail "$name"; printf 'rehearsal stopped: %d check(s) failed\n' "$REHEARSE_FAILURES"; exit 1; fi
}

# rh_self NAME ARGS...: runs this script as a new process, the way a person would, with its own temporary directory.
# Leaves RH_STATUS and the output in $RH_DIR/NAME.out and NAME.err; the last error lines are shown on a failure.
rh_self() {
    local name="$1"; shift
    TMPDIR="$RH_DIR/child-tmp" "$BR_SELF" "$@" > "$RH_DIR/$name.out" 2> "$RH_DIR/$name.err"
    RH_STATUS=$?
}
rh_status_is() { [ "$RH_STATUS" = "$1" ] || { tail -n 15 "$RH_DIR/$2.err" >&2; return 1; }; }
# rh_restore_passed NAME: like rh_status_is 0, and shows what pg_restore said, which restore keeps in a private file.
# Only the rehearsal may print it: its rows are synthetic.
rh_restore_passed() {
    rh_status_is 0 "$1" && return 0
    [ -f "$BR_STATE_ROOT/$DOKENE_RESTORE_PROJECT/pg-restore.err" ] \
        && tail -n 15 "$BR_STATE_ROOT/$DOKENE_RESTORE_PROJECT/pg-restore.err" >&2
    return 1
}
# rh_start_postgres PROJECT: starts the database and, when it does not come up, prints its log before the cleanup
# removes the container and the log with it.
rh_start_postgres() {
    br_compose "$1" up -d --wait postgres >&2 && br_wait_postgres "$1" && return 0
    br_compose "$1" logs --no-color --tail 50 postgres >&2
    return 1
}
rh_count() { printf '%s\n' "SELECT count(*) FROM $2;" | br_psql "$1"; }
rh_mode_is() { [ "$(br_mode "$2")" = "$1" ]; }
rh_empty_dir() { [ -z "$(ls -A -- "$1")" ]; }

# rh_migrate PROJECT: runs the one-shot migrate job, built from this checkout, and waits for it to exit 0.
rh_migrate() {
    local project="$1" container code
    br_compose "$project" up -d --build migrate >&2 || return 1
    container="$(br_compose "$project" ps -a -q migrate)" && [ -n "$container" ] || return 1
    code="$(docker wait "$container")" || return 1
    [ "$code" = 0 ] || { br_compose "$project" logs --no-color --tail 40 migrate >&2; return 1; }
}

cmd_rehearse() {
    [ $# -eq 0 ] || br_die "$BR_EXIT_USAGE" "unknown option for rehearse: $1"
    br_require_tools docker age age-keygen jq tar git openssl
    local source_project=dokene-rehearsal-restore target_project=dokene-restore project
    for project in "$source_project" "$target_project"; do
        if br_volume_exists "$project" || [ -e "$BR_STATE_ROOT/$project" ]; then
            br_die 1 "the project $project already exists and rehearse would remove it; run teardown --project $project first"
        fi
    done
    local fixture="$BR_ROOT_DIR/scripts/tests/fixtures/backup-restore/rehearsal.sql"
    [ -f "$fixture" ] || br_die 1 "the rehearsal fixture $fixture is missing"

    br_private_tmp
    RH_DIR="$BR_TMP"
    mkdir "$RH_DIR/child-tmp" || br_die 1 "could not prepare the private temporary directory"
    BR_CLEANUP_PROJECTS=("$source_project" "$target_project")
    local git_before
    git_before="$(git -C "$BR_ROOT_DIR" status --porcelain)"

    # Two throwaway key pairs: the rehearsal never uses a real recipient.
    age-keygen -o "$RH_DIR/key1.txt" 2>/dev/null && age-keygen -o "$RH_DIR/key2.txt" 2>/dev/null \
        && { age-keygen -y "$RH_DIR/key1.txt"; age-keygen -y "$RH_DIR/key2.txt"; } > "$RH_DIR/recipients.txt" \
        || br_die 1 "could not make the rehearsal key pairs"
    export DOKENE_BACKUP_DIR="$RH_DIR/backups" DOKENE_BACKUP_RECIPIENTS_FILE="$RH_DIR/recipients.txt"
    export DOKENE_RESTORE_PROJECT="$target_project"
    unset DOKENE_BACKUP_MIN_RECIPIENTS DOKENE_BACKUP_RETENTION_COUNT DOKENE_BACKUP_TEST_HOLD_FIFO

    # --- the source: a migrated database with the fixture
    rh_must "source: state generated" br_new_state "$source_project"
    rh_check "source: env file has mode 600 in a mode 700 directory" test \
        "$(br_mode "$BR_STATE_ROOT/$source_project") $(br_mode "$BR_STATE_ROOT/$source_project/restore.env")" = "700 600"
    rh_must "source: postgres is up" rh_start_postgres "$source_project"
    rh_must "source: the migrate job passed" rh_migrate "$source_project"
    br_psql "$source_project" < "$fixture" > /dev/null
    rh_must "source: the fixture loaded" test "$?" = 0
    rh_check "source: the fixture has two tenants" test "$(rh_count "$source_project" dokene.tenants)" = 2
    rh_check "source: the migrate job provisioned a signing key" test "$(rh_count "$source_project" "$BR_EXCLUDED_TABLE")" -ge 1
    local customers_at_snapshot
    customers_at_snapshot="$(rh_count "$source_project" dokene.customers)"

    # --- backup, with one row written after the snapshot is exported and before pg_dump runs (AC-5)
    mkfifo "$RH_DIR/hold" || br_die 1 "could not make the hold FIFO"
    DOKENE_BACKUP_TEST_HOLD_FIFO="$RH_DIR/hold" TMPDIR="$RH_DIR/child-tmp" "$BR_SELF" backup --project "$source_project" \
        > "$RH_DIR/backup.out" 2> "$RH_DIR/backup.err" &
    local backup_pid=$! waited=0
    until grep -q 'holding before pg_dump' "$RH_DIR/backup.err" 2>/dev/null; do
        kill -0 "$backup_pid" 2>/dev/null || break
        [ "$waited" -lt 600 ] || break
        sleep 0.2; waited=$((waited + 1))
    done
    printf '%s\n' "INSERT INTO dokene.customers (id, tenant_id, display_name, status, created_at, updated_at)
        VALUES ('c0000000-0000-4000-8000-0000000000ff', 'a0000000-0000-4000-8000-000000000001',
                'Synthetic Customer Written During Backup', 'ACTIVE', now(), now());" | br_psql "$source_project" > /dev/null
    rh_check "backup: a row was written while the backup held its snapshot" test \
        "$(rh_count "$source_project" dokene.customers)" = "$((customers_at_snapshot + 1))"
    # Opened for reading and writing so this never blocks, even if the backup already ended.
    exec 9<> "$RH_DIR/hold" && printf 'go\n' >&9
    wait "$backup_pid"; RH_STATUS=$?
    exec 9>&-
    rh_must "backup: exits 0" rh_status_is 0 backup
    local backup_id archive
    backup_id="$(cat "$RH_DIR/backup.out")"
    archive="$DOKENE_BACKUP_DIR/dokene-$backup_id.tar.age"
    rh_must "backup: prints a backup id" grep -qE "$BR_BACKUP_ID_PATTERN" "$RH_DIR/backup.out"
    rh_check "backup: exactly three files" test "$(ls -A "$DOKENE_BACKUP_DIR" | sort | tr '\n' ' ')" = \
        "dokene-$backup_id.manifest.json dokene-$backup_id.ok dokene-$backup_id.tar.age "
    rh_check "backup: the directory has mode 700" rh_mode_is 700 "$DOKENE_BACKUP_DIR"
    rh_check "backup: the files have mode 600" test \
        "$(br_mode "$archive") $(br_mode "$DOKENE_BACKUP_DIR/dokene-$backup_id.manifest.json") $(br_mode "$DOKENE_BACKUP_DIR/dokene-$backup_id.ok")" = "600 600 600"
    rh_check "backup: no plain dump is left on disk" rh_empty_dir "$RH_DIR/child-tmp"

    # --- what is inside (AC-2, AC-3, AC-4)
    mkdir "$RH_DIR/opened"
    age -d -i "$RH_DIR/key2.txt" "$archive" 2>/dev/null | tar -xf - -C "$RH_DIR/opened" dump.pgc sealed-manifest.json 2>/dev/null
    rh_must "archive: the second recipient's key alone decrypts it" test -s "$RH_DIR/opened/dump.pgc" -a -s "$RH_DIR/opened/sealed-manifest.json"
    local postgres_image
    postgres_image="$(br_postgres_image)"
    docker run --rm --network none -i "$postgres_image" pg_restore --list < "$RH_DIR/opened/dump.pgc" > "$RH_DIR/dump-list.txt" 2> "$RH_DIR/dump-list.err"
    rh_must "dump: pg_restore --list reads it" test "$?" = 0
    rh_check "dump: holds the signing key table definition" grep -qE ' TABLE dokene tenant_context_signing_keys ' "$RH_DIR/dump-list.txt"
    rh_refute "dump: holds no signing key rows" grep -qE ' TABLE DATA dokene tenant_context_signing_keys ' "$RH_DIR/dump-list.txt"
    rh_check "dump: holds customer rows" grep -qE ' TABLE DATA dokene customers ' "$RH_DIR/dump-list.txt"
    rh_check "sealed manifest: the signing key table is recorded as 0" jq -e --arg t "$BR_EXCLUDED_TABLE" \
        '.tableRowCounts[$t] == 0 and .excludedTableData == [$t]' "$RH_DIR/opened/sealed-manifest.json"
    rh_check "sealed manifest: the customer count is the snapshot's, without the later row" jq -e --argjson n "$customers_at_snapshot" \
        '.tableRowCounts["dokene.customers"] == $n' "$RH_DIR/opened/sealed-manifest.json"
    rh_check "sealed manifest: lists forced row level security and the runtime grants" jq -e '
        (.rlsTables | map(select(.table == "dokene.customers" and .enabled and .forced and .policyCount > 0)) | length) == 1
        and (.runtimeGrants | map(select(.kind == "table" and .object == "dokene.customers" and .privilege == "SELECT")) | length) == 1
        and (.runtimeGrants | map(select(.kind == "function")) | length) > 0' "$RH_DIR/opened/sealed-manifest.json"
    rh_check "sidecar: flywayVersion is the newest migration in this checkout" test \
        "$(jq -r .flywayVersion "$DOKENE_BACKUP_DIR/dokene-$backup_id.manifest.json")" = \
        "$(ls "$BR_ROOT_DIR/backend/src/main/resources/db/migration" | sed -n 's/^V\([0-9][0-9]*\)__.*/\1/p' | sort -n | tail -n 1)"

    # --- restore into the isolated project (AC-6, AC-8)
    rh_self restore restore --backup "$backup_id" --identity "$RH_DIR/key1.txt"
    rh_must "restore: exits 0" rh_restore_passed restore
    local target_state="$BR_STATE_ROOT/$target_project"
    rh_check "restore: the result is PASSED for this backup" jq -e --arg id "$backup_id" --arg p "$target_project" \
        '.status == "PASSED" and .backupId == $id and .project == $p and .failedStep == null
         and ([.steps[] | "\(.name)=\(.result)"] == ["validate=PASS", "create-target=PASS", "pg-restore=PASS", "compare=PASS"])' \
        "$target_state/restore-result.json"
    rh_check "restore: state directory 700, env and result 600, secrets 444" test \
        "$(br_mode "$target_state") $(br_mode "$target_state/restore.env") $(br_mode "$target_state/restore-result.json") $(br_mode "$target_state/secrets/DOKENE_DB_MIGRATION_PASSWORD") $(br_mode "$target_state/secrets/DOKENE_TENANT_CONTEXT_SIGNING_KEY")" \
        = "700 600 600 444 444"
    rh_check "restore: the target has its own volume" br_volume_exists "$target_project"
    rh_check "restore: the target volume carries the restore label" test -n \
        "$(br_volume_list "$target_project" --filter "label=$BR_RESTORE_LABEL")"
    rh_check "restore: the target network is closed to the outside" test \
        "$(docker network inspect --format '{{.Internal}}' "${target_project}_default")" = true
    rh_refute "restore: the target publishes no host port" grep -q -- '->' \
        <(docker ps -a --filter "label=com.docker.compose.project=$target_project" --format '{{.Ports}}')
    rh_check "restore: the target holds the snapshot's customers, not the later row" test \
        "$(rh_count "$target_project" dokene.customers)" = "$customers_at_snapshot"
    rh_check "restore: the target holds no signing key row" test "$(rh_count "$target_project" "$BR_EXCLUDED_TABLE")" = 0
    rh_check "restore: the source and the target use different secrets" test \
        "$(br_sha256 "$BR_STATE_ROOT/$source_project/restore.env")" != "$(br_sha256 "$target_state/restore.env")"
    rh_check "restore: no plain dump is left on disk" rh_empty_dir "$RH_DIR/child-tmp"

    # --- an existing target is refused and left alone (AC-7)
    local result_before
    result_before="$(br_sha256 "$target_state/restore-result.json")"
    rh_self restore-again restore --backup "$backup_id" --identity "$RH_DIR/key1.txt"
    rh_check "restore: a second restore into the same project exits 4" rh_status_is 4 restore-again
    rh_check "restore: the refused restore changed nothing" test "$(br_sha256 "$target_state/restore-result.json")" = "$result_before"

    # --- teardown, from a new process (AC-6, AC-7)
    rh_self teardown teardown
    rh_check "teardown: exits 0" rh_status_is 0 teardown
    rh_refute "teardown: the target volume is gone" br_volume_exists "$target_project"
    rh_check "teardown: the target state directory is gone" test ! -e "$target_state"
    rh_check "teardown: the source project is untouched" test "$(rh_count "$source_project" dokene.tenants)" = 2

    # --- a volume this script did not make is not removed, whatever the project is called
    local foreign_project=dokene-foreign-restore
    docker volume create "${foreign_project}_dokene-postgres" > /dev/null
    rh_check "teardown: a volume without the restore label was prepared" br_volume_exists "$foreign_project"
    rh_self teardown-foreign teardown --project "$foreign_project"
    rh_check "teardown: a volume without the restore label exits 2" rh_status_is 2 teardown-foreign
    rh_check "teardown: a volume without the restore label is still there" br_volume_exists "$foreign_project"
    docker volume rm "${foreign_project}_dokene-postgres" > /dev/null
    rh_refute "teardown: the prepared volume is removed again" br_volume_exists "$foreign_project"

    # --- a wrong identity fails validation and creates no target
    age-keygen -o "$RH_DIR/stranger.txt" 2>/dev/null
    rh_self restore-stranger restore --backup "$backup_id" --identity "$RH_DIR/stranger.txt"
    rh_check "restore: a key that is not a recipient exits 3" rh_status_is 3 restore-stranger
    rh_refute "restore: a failed validation leaves no volume" br_volume_exists "$target_project"
    rh_check "restore: a failed validation records FAILED at validate" jq -e '.status == "FAILED" and .failedStep == "validate"' \
        "$target_state/restore-result.json"

    # --- a sealed manifest whose counts do not match the dump fails the comparison (AC-8)
    local forged_id="19700101T000000Z-${backup_id#*-}"
    local forged_archive="$DOKENE_BACKUP_DIR/dokene-$forged_id.tar.age"
    jq --arg id "$forged_id" '.backupId = $id | .tableRowCounts["dokene.customers"] += 1' \
            "$RH_DIR/opened/sealed-manifest.json" > "$RH_DIR/opened/forged.json" \
        && mv "$RH_DIR/opened/forged.json" "$RH_DIR/opened/sealed-manifest.json" \
        && COPYFILE_DISABLE=1 tar -C "$RH_DIR/opened" -cf - dump.pgc sealed-manifest.json \
            | age -R "$DOKENE_BACKUP_RECIPIENTS_FILE" -o "$forged_archive" \
        && jq --arg id "$forged_id" --arg sha "$(br_sha256 "$forged_archive")" --argjson bytes "$(br_bytes "$forged_archive")" \
            '.backupId = $id | .archiveSha256 = $sha | .archiveBytes = $bytes' "$DOKENE_BACKUP_DIR/dokene-$backup_id.manifest.json" \
            > "$DOKENE_BACKUP_DIR/dokene-$forged_id.manifest.json" \
        && : > "$DOKENE_BACKUP_DIR/dokene-$forged_id.ok"
    rh_must "mismatch: a backup with one wrong count was prepared" test "$?" = 0
    rh_self restore-mismatch restore --backup "$forged_id" --identity "$RH_DIR/key1.txt"
    rh_check "mismatch: restore exits 5" rh_status_is 5 restore-mismatch
    rh_check "mismatch: the error names the table and both counts" grep -qE \
        "^dokene\.customers: sealed $((customers_at_snapshot + 1)), restored $customers_at_snapshot\$" "$RH_DIR/restore-mismatch.err"
    rh_check "mismatch: the result is FAILED at compare" jq -e '.status == "FAILED" and .failedStep == "compare"' \
        "$target_state/restore-result.json"

    # --- clean up and prove nothing is left behind (AC-22)
    rh_self teardown-target teardown --project "$target_project"
    rh_check "teardown: the target is removed after a failed restore" rh_status_is 0 teardown-target
    rh_self teardown-source teardown --project "$source_project"
    rh_check "teardown: the source is removed" rh_status_is 0 teardown-source
    for project in "$source_project" "$target_project"; do
        rh_refute "hygiene: $project has no volume left" br_volume_exists "$project"
        rh_check "hygiene: $project has no container left" test -z \
            "$(docker ps -a -q --filter "label=com.docker.compose.project=$project")"
    done
    rh_check "hygiene: no restore state is left" test ! -e "$BR_STATE_ROOT/$source_project" -a ! -e "$BR_STATE_ROOT/$target_project"
    rh_check "hygiene: no plain dump is left by any subcommand" rh_empty_dir "$RH_DIR/child-tmp"
    rh_check "hygiene: git status is unchanged" test "$(git -C "$BR_ROOT_DIR" status --porcelain)" = "$git_before"
    rh_refute "hygiene: no output printed a private key" grep -rqs 'AGE-SECRET-KEY' "$RH_DIR"/*.out "$RH_DIR"/*.err

    if [ "$REHEARSE_FAILURES" -gt 0 ]; then
        printf 'rehearsal failed: %d check(s) failed\n' "$REHEARSE_FAILURES"
        exit 1
    fi
    printf 'rehearsal passed\n'
}

# ------------------------------------------------------------------------------
# Entry point
# ------------------------------------------------------------------------------
[ "${BASH_VERSINFO[0]}" -ge 4 ] || br_die "$BR_EXIT_USAGE" "bash 4 or newer is required (this is bash $BASH_VERSION)"
command="${1:-help}"
[ $# -gt 0 ] && shift
br_install_traps
case "$command" in
    backup)   cmd_backup "$@" ;;
    restore)  cmd_restore "$@" ;;
    teardown) cmd_teardown "$@" ;;
    rehearse) cmd_rehearse "$@" ;;
    help|-h|--help) usage ;;
    *) printf 'backup-restore: unknown subcommand: %s\n' "$command" >&2; usage >&2; exit "$BR_EXIT_USAGE" ;;
esac
