#!/usr/bin/env bash
# ABOUTME: Makes an encrypted backup of the Dokene database, restores it into an isolated compose project, proves the
# ABOUTME: data and tenant isolation survived, and lists the work a person must settle before sending goes back on.
# ==============================================================================
# backup-restore.sh - back up the database and restore it into an isolated stack (issue 467)
#
# Usage:
#   ./scripts/backup-restore.sh backup [--project <name>]
#   ./scripts/backup-restore.sh verify [--backup <backupId>] --identity <private key file>
#   ./scripts/backup-restore.sh restore --backup <backupId> --identity <private key file>
#   ./scripts/backup-restore.sh check [--project <name>] [--env-file <file> --secrets-dir <dir> [--compose-file <file>]...]
#   ./scripts/backup-restore.sh reconcile [--project <name>] [--env-file ... as for check] [--out <dir>]
#   ./scripts/backup-restore.sh promote --backup <backupId> --identity <private key file> --project <name>
#                                       --env-file <file> --secrets-dir <dir> --out <dir> [--compose-file <file>]...
#   ./scripts/backup-restore.sh teardown [--project <name>]
#   ./scripts/backup-restore.sh rehearse [--customers <n>] [--max-restore-seconds <s>]
#   ./scripts/backup-restore.sh help
#
# backup    writes dokene-<backupId>.tar.age, .manifest.json and .ok into DOKENE_BACKUP_DIR and prints the backupId.
#           The archive is encrypted with age to every public key in DOKENE_BACKUP_RECIPIENTS_FILE. Afterwards it
#           removes complete backups beyond the newest DOKENE_BACKUP_RETENTION_COUNT.
# verify    validates a backup (the newest complete one by default) without creating anything.
# restore   validates the backup, puts it into the compose project DOKENE_RESTORE_PROJECT with env and secret files
#           generated under .restore/<project>/, proves the row counts, the row level security state and the grants
#           against the sealed manifest, runs the migrate job, proves tenant isolation, prints the reconcile counts
#           and only then starts the backend, with the scheduler and every sending switch off.
# check     runs the catalog invariants and the tenant isolation probes again on a restored project.
# reconcile lists, per tenant id, the work that was in flight when the backup was taken: R1 claimed work, R2 work
#           with an unknown outcome, R3 messages being sent, R4 open messages. Counts are printed, ids go to
#           reconcile-ids.json (mode 600). It reads only.
# promote   makes a backup live in the named project, with the caller's real env file and secrets. It needs a passed
#           isolated restore of the same backup, refuses a project that has a volume or a container, and never
#           starts the backend. Two people run it, per docs/runbooks/backup-and-restore.md.
# teardown  removes a restore project (its containers, network, volume and .restore/<project>/).
# rehearse  proves the whole path on synthetic data in throwaway projects; this is what CI runs.
#
# Environment:
#   DOKENE_BACKUP_DIR                    where backups are written and read (default ./.backups in this checkout)
#   DOKENE_BACKUP_RECIPIENTS_FILE        file of age public keys, one per line (required by backup)
#   DOKENE_BACKUP_MIN_RECIPIENTS         fewest recipients backup accepts (default 2)
#   DOKENE_BACKUP_RETENTION_COUNT        complete backups to keep (default 14)
#   DOKENE_BACKUP_QUERY_TIMEOUT_SECONDS  seconds one query of the backup snapshot may take (default 120)
#   DOKENE_RESTORE_PROJECT               compose project of the restore (default dokene-restore; must end in -restore)
#
# Exit codes: 0 done, 1 failed, 2 configuration or usage, 3 the backup is not valid, 4 the target already exists,
# 5 a check on the restored data failed, 6 the target, pg_restore, the migrate job or the backend failed,
# 10 reconcile found items a person must settle.
#
# Needs bash 4 or newer, Docker with Compose 2.27.2 or newer, age, jq, tar, git and openssl.
# ==============================================================================

set -uo pipefail
umask 077

# Before the library is read: bash 3 cannot parse it, and would stop there with an error that explains nothing.
if [ "${BASH_VERSINFO[0]}" -lt 4 ]; then
    printf 'backup-restore: bash 4 or newer is required (this is bash %s)\n' "$BASH_VERSION" >&2
    exit 2
fi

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

# snapshot_failed MESSAGE: stops the backup; a query that ran past the timeout is reported as that, with the setting.
snapshot_failed() {
    if br_snapshot_timed_out; then
        br_die 1 "a query of the backup snapshot took longer than $BR_QUERY_TIMEOUT seconds; raise DOKENE_BACKUP_QUERY_TIMEOUT_SECONDS if the database needs longer"
    fi
    [ -s "$BR_TMP/snapshot.err" ] && tail -n 5 "$BR_TMP/snapshot.err" >&2
    br_die 1 "$1"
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
    local retention="${DOKENE_BACKUP_RETENTION_COUNT:-14}" timeout="${DOKENE_BACKUP_QUERY_TIMEOUT_SECONDS:-120}"
    dir="$(backup_dir)"
    [[ "$minimum" =~ ^[1-9][0-9]*$ ]] || br_die "$BR_EXIT_USAGE" "DOKENE_BACKUP_MIN_RECIPIENTS must be a whole number of at least 1"
    [[ "$retention" =~ ^[1-9][0-9]*$ ]] || br_die "$BR_EXIT_USAGE" "DOKENE_BACKUP_RETENTION_COUNT must be a whole number of at least 1"
    [[ "$timeout" =~ ^[1-9][0-9]*$ ]] || br_die "$BR_EXIT_USAGE" "DOKENE_BACKUP_QUERY_TIMEOUT_SECONDS must be a whole number of at least 1"
    BR_QUERY_TIMEOUT="$timeout"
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

    # One snapshot for everything: the counts, the catalogs and the dump (AC-5). The server cancels a query that
    # runs past the timeout, so a hung query cannot keep the snapshot open (AC-25).
    local snapshot flyway_version postgres_version
    br_snapshot_open "$project"
    br_snapshot_send 'BEGIN ISOLATION LEVEL REPEATABLE READ;' \
        && br_snapshot_send "SET LOCAL statement_timeout = '${timeout}s';" \
        || br_die 1 "could not open a database session"
    snapshot="$(br_snapshot_ask 'SELECT pg_export_snapshot();')" && [ -n "$snapshot" ] \
        || snapshot_failed "could not open a database session in the postgres container"
    br_snapshot_ask "$(br_sql_row_counts true)" > "$work/table-row-counts.json" \
        && br_snapshot_ask "$BR_SQL_RLS_TABLES" > "$work/rls-tables.json" \
        && br_snapshot_ask "$BR_SQL_RUNTIME_GRANTS" > "$work/runtime-grants.json" \
        && flyway_version="$(br_snapshot_ask "$BR_SQL_FLYWAY_VERSION")" \
        && postgres_version="$(br_snapshot_ask "$BR_SQL_SERVER_VERSION")" \
        || snapshot_failed "could not read the catalog in the backup snapshot"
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
        'exec pg_dump -U "$POSTGRES_USER" -d "$POSTGRES_DB" --format=custom --snapshot="$2" --exclude-table-data="$1" --lock-wait-timeout="$3"' \
        sh "$BR_EXCLUDED_TABLE" "$snapshot" "${timeout}s" < /dev/null > "$work/dump.pgc" \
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
    # Only reached when this run's own backup is complete; a failed prune does not undo it.
    br_prune_backups "$dir" "$retention" || br_log "retention: could not remove every old backup in $dir"
    printf '%s\n' "$backup_id"
}

# ------------------------------------------------------------------------------
# verify
# ------------------------------------------------------------------------------

cmd_verify() {
    local backup_id="" identity="" dir
    while [ $# -gt 0 ]; do
        case "$1" in
            --backup) [ $# -ge 2 ] || br_die "$BR_EXIT_USAGE" "--backup needs a value"; backup_id="$2"; shift 2 ;;
            --identity) [ $# -ge 2 ] || br_die "$BR_EXIT_USAGE" "--identity needs a value"; identity="$2"; shift 2 ;;
            *) br_die "$BR_EXIT_USAGE" "unknown option for verify: $1" ;;
        esac
    done
    dir="$(backup_dir)"
    [ -n "$identity" ] || br_die "$BR_EXIT_USAGE" "verify needs --identity <private key file>"
    [ -f "$identity" ] && [ -r "$identity" ] || br_die "$BR_EXIT_USAGE" "the identity file $identity cannot be read"
    br_require_tools docker age jq tar
    [ -e "$dir" ] || br_die "$BR_EXIT_USAGE" "DOKENE_BACKUP_DIR ($dir) does not exist"
    br_private_dir "$dir" || br_die "$BR_EXIT_USAGE" "DOKENE_BACKUP_DIR ($dir) must be a directory of your own with mode 700"
    if [ -z "$backup_id" ]; then
        backup_id="$(br_newest_backup "$dir")" || br_die "$BR_EXIT_INVALID" "there is no complete backup in $dir"
    fi
    [[ "$backup_id" =~ $BR_BACKUP_ID_PATTERN ]] || br_die "$BR_EXIT_USAGE" "$backup_id is not a backup id"

    # No lock, no target and nothing under .restore/: the dump only ever exists in the private temporary directory.
    br_private_tmp
    local work="$BR_TMP/verify"
    mkdir "$work" || br_die 1 "could not prepare the private temporary directory"
    printf 'backup %s\n' "$backup_id"
    BR_VALIDATE_TO_STDOUT=1
    br_validate_backup "$dir" "$backup_id" "$identity" "$work" || br_die "$BR_EXIT_INVALID" "$BR_VALIDATE_ERROR"
    br_log "backup $backup_id is valid"
}

# ------------------------------------------------------------------------------
# restore and promote
# ------------------------------------------------------------------------------

RESTORE_STEPS=()
RESTORE_STEP_STARTED=0
# Where the result files of this run go: the project's state directory for restore, --out for promote.
RESTORE_STATE=""
RESTORE_BACKUP_ID=""
RESTORE_PROJECT=""
# The subcommand whose steps these are, for the step lines: restore or promote.
RESTORE_COMMAND=restore

step_start() { RESTORE_STEP_STARTED=$SECONDS; br_log "$RESTORE_COMMAND: $1"; }
step_record() {
    RESTORE_STEPS+=("$(jq -cn --arg name "$1" --arg result "$2" --argjson seconds "$((SECONDS - RESTORE_STEP_STARTED))" \
        '{name: $name, result: $result, seconds: $seconds}')")
}

# write_result STATUS FAILED_STEP: restore-result.json, with the two checksums validation verified (null when it did
# not get that far). promote compares them with its own, so an archive swapped under the same id is refused.
write_result() {
    printf '%s\n' ${RESTORE_STEPS[@]+"${RESTORE_STEPS[@]}"} | jq -s --arg backupId "$RESTORE_BACKUP_ID" \
        --arg project "$RESTORE_PROJECT" --arg status "$1" --arg failedStep "$2" \
        --arg archiveSha256 "$BR_VALIDATED_ARCHIVE_SHA" --arg dumpSha256 "$BR_VALIDATED_DUMP_SHA" \
        --arg finishedAt "$(date -u +%Y-%m-%dT%H:%M:%SZ)" \
        '{backupId: $backupId, project: $project,
          archiveSha256: (if $archiveSha256 == "" then null else $archiveSha256 end),
          dumpSha256: (if $dumpSha256 == "" then null else $dumpSha256 end), status: $status,
          failedStep: (if $failedStep == "" then null else $failedStep end), finishedAt: $finishedAt, steps: .}' \
        | br_write_private "$RESTORE_STATE/restore-result.json" 600
}

# restore_fail CODE STEP MESSAGE: records the failing step, writes the result and stops.
restore_fail() {
    step_record "$2" FAIL
    write_result FAILED "$2"
    br_die "$1" "$3"
}

# take_lock PROJECT WHAT: stops with exit 1 when another run holds the project.
take_lock() {
    br_lock_project "$1"
    case $? in
        0) ;;
        2) br_die 1 "another restore, promote or teardown of $1 is running, so this $2 did not start; if none is, one was killed: remove $BR_STATE_ROOT/$1.lock" ;;
        *) br_die 1 "could not write $BR_STATE_ROOT" ;;
    esac
}

# run_restore DIR BACKUP_ID IDENTITY MODE [PROOF_FILE]: the steps of a restore into RESTORE_PROJECT, which holds no
# database volume yet. MODE is `isolated` (ends by starting the backend with the four switches off) or `promote`
# (never starts a backend; PROOF_FILE is the result of the isolated restore the backup must have passed).
run_restore() {
    local dir="$1" backup_id="$2" identity="$3" mode="$4" proof="${5:-}" project="$RESTORE_PROJECT"
    br_private_tmp
    local work="$BR_TMP/restore"
    mkdir "$work" || br_die 1 "could not prepare the private temporary directory"

    # Finished before any container, network or volume of the target exists (AC-10).
    step_start validate
    br_validate_backup "$dir" "$backup_id" "$identity" "$work" \
        || restore_fail "$BR_EXIT_INVALID" validate "$BR_VALIDATE_ERROR"
    if [ "$mode" = promote ]; then
        jq -e --arg archive "$BR_VALIDATED_ARCHIVE_SHA" --arg dump "$BR_VALIDATED_DUMP_SHA" \
            '.archiveSha256 == $archive and .dumpSha256 == $dump' "$proof" >/dev/null 2>&1 \
            || restore_fail "$BR_EXIT_USAGE" validate \
                "backup $backup_id is not the archive the isolated restore validated; restore it into the isolated project again"
    fi
    step_record validate PASS

    step_start create-target
    br_compose "$project" up -d --wait postgres >&2 && br_wait_postgres "$project" \
        || restore_fail "$BR_EXIT_RESTORE" create-target "the postgres container of $project did not start"
    step_record create-target PASS

    step_start pg-restore
    # The dump is streamed on standard input: the container's /tmp is too small to hold it. Owners and grants are
    # kept (no --no-owner, no --no-acl), since they are what make the forced policies work. One transaction, so a
    # restore that fails part way leaves no dokene tables (AC-13). A failed COPY quotes the row it stopped at, so the
    # messages go to a private file and never to the terminal or a captured log.
    local restore_messages="$RESTORE_STATE/pg-restore.err"
    : | br_write_private "$restore_messages" 600 || restore_fail 1 pg-restore "could not write $restore_messages"
    # shellcheck disable=SC2016 # expanded by the shell in the container
    br_compose "$project" exec -T postgres sh -c \
        'exec pg_restore -U "$POSTGRES_USER" -d "$POSTGRES_DB" --single-transaction --exit-on-error' < "$work/dump.pgc" >> "$restore_messages" 2>&1 \
        || restore_fail "$BR_EXIT_RESTORE" pg-restore \
            "pg_restore failed in $project; its messages are in $restore_messages, which may quote row content"
    rm -f -- "$restore_messages"
    step_record pg-restore PASS

    # Before the migrate job, which may rightly change rows, grants and policies: the restored database must be what
    # the backup sealed (AC-8, and phase 1 of AC-14).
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
    printf '%s\n' "$BR_SQL_RLS_TABLES" | br_psql "$project" > "$work/restored-rls-tables.json" \
        && printf '%s\n' "$BR_SQL_RUNTIME_GRANTS" | br_psql "$project" > "$work/restored-runtime-grants.json" \
        || restore_fail "$BR_EXIT_CHECK" compare "could not read the restored catalog"
    differences="$(jq -r --slurpfile restored "$work/restored-rls-tables.json" '
        (.rlsTables // [] | map({key: .table, value: {enabled, forced, policyCount}}) | from_entries) as $sealed
        | ($restored[0] | map({key: .table, value: {enabled, forced, policyCount}}) | from_entries) as $target
        | (($sealed | keys) + ($target | keys) | unique)[] | select($sealed[.] != $target[.])
        | "\(.): row level security differs, sealed \($sealed[.] // "none" | tojson), restored \($target[.] // "none" | tojson)"' \
        "$work/sealed-manifest.json")" || restore_fail "$BR_EXIT_CHECK" compare "could not compare the row level security state"
    if [ -n "$differences" ]; then
        br_log "$differences"
        restore_fail "$BR_EXIT_CHECK" compare "the restored row level security state differs from the sealed manifest"
    fi
    differences="$(jq -r --slurpfile restored "$work/restored-runtime-grants.json" '
        (.runtimeGrants // []) as $sealed | $restored[0] as $target
        | (($sealed - $target)[] | "sealed but not restored: \(.kind) \(.object) \(.column // "") \(.privilege)"),
          (($target - $sealed)[] | "restored but not sealed: \(.kind) \(.object) \(.column // "") \(.privilege)")' \
        "$work/sealed-manifest.json")" || restore_fail "$BR_EXIT_CHECK" compare "could not compare the runtime grants"
    if [ -n "$differences" ]; then
        br_log "$differences"
        restore_fail "$BR_EXIT_CHECK" compare "the restored grants of $BR_RUNTIME_ROLE differ from the sealed manifest"
    fi
    step_record compare PASS

    step_start migrate
    br_migrate "$project" || restore_fail "$BR_EXIT_RESTORE" migrate "the migrate job of $project failed"
    step_record migrate PASS

    step_start invariants
    local key_id
    key_id="$(br_key_id "$project")" || restore_fail "$BR_EXIT_CHECK" invariants "could not read the key id of $project from compose"
    br_check_invariants "$project" "$key_id" >&2 \
        || restore_fail "$BR_EXIT_CHECK" invariants "the restored database of $project fails a catalog invariant"
    step_record invariants PASS

    step_start isolation
    br_check_isolation "$project" "$key_id" "$work" >&2 \
        || restore_fail "$BR_EXIT_CHECK" isolation "the restored database of $project fails a tenant isolation probe"
    step_record isolation PASS

    # Read before any backend runs against the restored data. Items left do not fail the restore: a person settles
    # them before the scheduler and outbound sending go back on.
    step_start reconcile
    br_reconcile "$project" "$RESTORE_STATE"
    case $? in
        0) step_record reconcile PASS ;;
        "$BR_EXIT_ITEMS")
            step_record reconcile ITEMS
            br_log "reconcile: items remain; their ids are in $RESTORE_STATE/reconcile-ids.json" ;;
        *) restore_fail 1 reconcile "could not write the reconcile report of $project" ;;
    esac

    if [ "$mode" = isolated ]; then
        # --no-deps keeps the migrate job from running a second time; keycloak comes up through the bridge.
        step_start backend
        br_compose "$project" up -d --build --wait oidc-bridge >&2 \
            && br_compose "$project" up -d --wait --no-deps backend >&2 \
            || restore_fail "$BR_EXIT_RESTORE" backend "the backend of $project did not become healthy"
        step_record backend PASS
    fi

    write_result PASSED "" || br_die 1 "could not write the restore result"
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

    take_lock "$project" restore

    # Checked before anything else touches the backup or the target (AC-7).
    br_volume_exists "$project" && br_die "$BR_EXIT_EXISTS" \
        "the project $project already has a database volume; run teardown --project $project first"

    RESTORE_PROJECT="$project"
    RESTORE_BACKUP_ID="$backup_id"
    RESTORE_STATE="$BR_STATE_ROOT/$project"
    br_new_state "$project" || br_die 1 "could not write $RESTORE_STATE"
    run_restore "$dir" "$backup_id" "$identity" isolated
    br_log "restore of $backup_id into $project passed; result in $RESTORE_STATE/restore-result.json"
}

# absolute_path PATH: PATH as an absolute path, since compose is not always run from the caller's directory.
absolute_path() {
    case "$1" in
        /*) printf '%s' "$1" ;;
        *) printf '%s/%s' "$PWD" "$1" ;;
    esac
}

# use_caller_env PROJECT ENV_FILE SECRETS_DIR [COMPOSE_FILE...]: every later compose call for PROJECT uses the
# caller's own env file, secrets and compose files. Refuses what cannot be read.
use_caller_env() {
    local project="$1" env_file="$2" secrets_dir="$3" file
    shift 3
    [[ "$project" =~ ^[a-z0-9][a-z0-9_-]*$ ]] || br_die "$BR_EXIT_USAGE" "$project is not a compose project name"
    [ -f "$env_file" ] && [ -r "$env_file" ] || br_die "$BR_EXIT_USAGE" "the env file $env_file cannot be read"
    [ -n "$secrets_dir" ] || br_die "$BR_EXIT_USAGE" "--env-file needs --secrets-dir <directory> with it"
    [ -d "$secrets_dir" ] && [ -r "$secrets_dir" ] || br_die "$BR_EXIT_USAGE" "the secrets directory $secrets_dir cannot be read"
    BR_CALLER_COMPOSE_FILES=()
    for file in "$@"; do
        [ -f "$file" ] && [ -r "$file" ] || br_die "$BR_EXIT_USAGE" "the compose file $file cannot be read"
        BR_CALLER_COMPOSE_FILES+=("$(absolute_path "$file")")
    done
    BR_CALLER_PROJECT="$project"
    BR_CALLER_ENV_FILE="$(absolute_path "$env_file")"
    BR_CALLER_SECRETS_DIR="$(absolute_path "$secrets_dir")"
}

# proof_passed FILE BACKUP_ID: FILE is the result of an isolated restore of BACKUP_ID that passed every one of the
# nine steps. The step list is the substance: a result written before the checks existed has four steps.
proof_passed() {
    # shellcheck disable=SC2086 # the step names are split into arguments on purpose
    jq -e --arg id "$2" '$ARGS.positional as $names
        | .status == "PASSED" and .backupId == $id and ([.steps[].name] == $names)
          and all(.steps[]; .result == "PASS" or (.name == "reconcile" and .result == "ITEMS"))' \
        "$1" --args $BR_RESTORE_STEP_NAMES >/dev/null 2>&1
}

cmd_promote() {
    local backup_id="" identity="" project="" env_file="" secrets_dir="" out=""
    local -a compose_files=()
    while [ $# -gt 0 ]; do
        case "$1" in
            --backup|--identity|--project|--env-file|--secrets-dir|--out|--compose-file)
                [ $# -ge 2 ] || br_die "$BR_EXIT_USAGE" "$1 needs a value" ;;&
            --backup) backup_id="$2"; shift 2 ;;
            --identity) identity="$2"; shift 2 ;;
            --project) project="$2"; shift 2 ;;
            --env-file) env_file="$2"; shift 2 ;;
            --secrets-dir) secrets_dir="$2"; shift 2 ;;
            --out) out="$2"; shift 2 ;;
            --compose-file) compose_files+=("$2"); shift 2 ;;
            *) br_die "$BR_EXIT_USAGE" "unknown option for promote: $1" ;;
        esac
    done
    local restore_project="${DOKENE_RESTORE_PROJECT:-dokene-restore}" dir option
    dir="$(backup_dir)"
    # No defaults: a typo must not land a database in a project nobody named.
    for option in backup:"$backup_id" identity:"$identity" project:"$project" env-file:"$env_file" secrets-dir:"$secrets_dir" out:"$out"; do
        [ -n "${option#*:}" ] || br_die "$BR_EXIT_USAGE" "promote needs --${option%%:*}"
    done
    [[ "$backup_id" =~ $BR_BACKUP_ID_PATTERN ]] || br_die "$BR_EXIT_USAGE" "$backup_id is not a backup id"
    [ -f "$identity" ] && [ -r "$identity" ] || br_die "$BR_EXIT_USAGE" "the identity file $identity cannot be read"
    br_valid_restore_project "$restore_project" \
        || br_die "$BR_EXIT_USAGE" "DOKENE_RESTORE_PROJECT ($restore_project) must end in -restore"
    use_caller_env "$project" "$env_file" "$secrets_dir" ${compose_files[@]+"${compose_files[@]}"}
    br_require_tools docker age jq tar
    if [ -e "$dir" ]; then
        br_private_dir "$dir" || br_die "$BR_EXIT_USAGE" "DOKENE_BACKUP_DIR ($dir) must be a directory of your own with mode 700"
    fi
    if [ -e "$out" ]; then
        br_private_dir "$out" || br_die "$BR_EXIT_USAGE" "--out ($out) must be a directory of your own with mode 700"
        # Both results are named restore-result.json, and the one there is the proof this promote needs.
        [ "$out" -ef "$BR_STATE_ROOT/$restore_project" ] && br_die "$BR_EXIT_USAGE" \
            "--out ($out) is the state directory of $restore_project; promote would replace the result of the isolated restore there"
    fi

    # Read once, into a private copy: a restore of the isolated project may rewrite its result while this runs, and
    # the checksums compared later must come from the same result that was judged here.
    local result="$BR_STATE_ROOT/$restore_project/restore-result.json" proof
    br_private_tmp
    proof="$BR_TMP/proof.json"
    cp -- "$result" "$proof" 2>/dev/null && proof_passed "$proof" "$backup_id" || br_die "$BR_EXIT_USAGE" \
        "backup $backup_id has no passed isolated restore in $restore_project ($result); run restore --backup $backup_id first"

    take_lock "$project" promote
    local containers
    br_volume_exists "$project" && br_die "$BR_EXIT_EXISTS" "the project $project already has a database volume; promote never replaces one"
    containers="$(docker ps -a -q --filter "label=com.docker.compose.project=$project" 2>/dev/null)" \
        || br_die 1 "could not ask Docker whether the project $project has containers"
    # A leftover backend container would reconnect to the new database with the real sending settings.
    [ -z "$containers" ] || br_die "$BR_EXIT_EXISTS" "the project $project already has containers; remove them before promote"

    if [ ! -e "$out" ]; then
        ( umask 077 && mkdir -p "$out" ) && chmod 700 "$out" || br_die 1 "could not create $out"
    fi
    out="$(absolute_path "$out")"
    local -a used=("$BR_ROOT_DIR/compose.yaml" ${BR_CALLER_COMPOSE_FILES[@]+"${BR_CALLER_COMPOSE_FILES[@]}"})
    printf 'compose files: %s\n' "${used[*]}"

    RESTORE_PROJECT="$project"
    RESTORE_BACKUP_ID="$backup_id"
    RESTORE_STATE="$out"
    RESTORE_COMMAND=promote
    run_restore "$dir" "$backup_id" "$identity" promote "$proof"
    br_log "promote of $backup_id into $project passed; the backend was not started; result in $out/restore-result.json"
}

# ------------------------------------------------------------------------------
# check and reconcile
# ------------------------------------------------------------------------------

TARGET_PROJECT=""
TARGET_OUT=""

# parse_target COMMAND ARGS...: the options check and reconcile share. A project this script restored is found by its
# state directory; any other project needs the caller's env file and secrets directory.
parse_target() {
    local command="$1" env_file="" secrets_dir=""
    local -a compose_files=()
    shift
    TARGET_PROJECT="${DOKENE_RESTORE_PROJECT:-dokene-restore}"
    TARGET_OUT=""
    while [ $# -gt 0 ]; do
        case "$1" in
            --project|--env-file|--secrets-dir|--compose-file|--out)
                [ $# -ge 2 ] || br_die "$BR_EXIT_USAGE" "$1 needs a value" ;;&
            --project) TARGET_PROJECT="$2"; shift 2 ;;
            --env-file) env_file="$2"; shift 2 ;;
            --secrets-dir) secrets_dir="$2"; shift 2 ;;
            --compose-file) compose_files+=("$2"); shift 2 ;;
            --out) [ "$command" = reconcile ] || br_die "$BR_EXIT_USAGE" "unknown option for $command: $1"; TARGET_OUT="$2"; shift 2 ;;
            *) br_die "$BR_EXIT_USAGE" "unknown option for $command: $1" ;;
        esac
    done
    if [ -n "$env_file" ]; then
        use_caller_env "$TARGET_PROJECT" "$env_file" "$secrets_dir" ${compose_files[@]+"${compose_files[@]}"}
    else
        [ -z "$secrets_dir" ] && [ "${#compose_files[@]}" -eq 0 ] \
            || br_die "$BR_EXIT_USAGE" "--secrets-dir and --compose-file are only used together with --env-file"
        [[ "$TARGET_PROJECT" =~ ^[a-z0-9][a-z0-9_-]*$ ]] || br_die "$BR_EXIT_USAGE" "$TARGET_PROJECT is not a compose project name"
        [ -f "$BR_STATE_ROOT/$TARGET_PROJECT/restore.env" ] || br_die "$BR_EXIT_USAGE" \
            "the project $TARGET_PROJECT has no restore state in $BR_STATE_ROOT; give --env-file and --secrets-dir"
    fi
    br_require_tools docker jq
}

cmd_check() {
    parse_target check "$@"
    local project="$TARGET_PROJECT" key_id failed=0
    br_private_tmp
    # The counts were compared inside restore, before the migrate job; it and the backend may have changed rows since.
    br_check_line SKIPPED row-counts
    if key_id="$(br_key_id "$project")"; then
        br_check_invariants "$project" "$key_id" || failed=1
        br_check_isolation "$project" "$key_id" "$BR_TMP" || failed=1
    else
        br_log "could not read the key id of $project from compose"
        failed=1
    fi
    [ "$failed" -eq 0 ] || br_die "$BR_EXIT_CHECK" "a check on the project $project failed"
}

cmd_reconcile() {
    parse_target reconcile "$@"
    local project="$TARGET_PROJECT" out="${TARGET_OUT:-$BR_STATE_ROOT/$TARGET_PROJECT}"
    if [ -e "$out" ]; then
        br_private_dir "$out" || br_die "$BR_EXIT_USAGE" "--out ($out) must be a directory of your own with mode 700"
    else
        ( umask 077 && mkdir -p "$out" ) && chmod 700 "$out" || br_die 1 "could not create $out"
    fi
    br_reconcile "$project" "$out"
    case $? in
        0) br_log "reconcile: nothing remains in $project" ;;
        "$BR_EXIT_ITEMS")
            br_log "reconcile: items remain in $project; their ids are in $out/reconcile-ids.json"
            exit "$BR_EXIT_ITEMS" ;;
        *) br_die 1 "could not write the reconcile report of $project" ;;
    esac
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
    # The same lock as restore and promote, so a target is never deleted under a running restore.
    take_lock "$project" teardown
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

# rh_backend_logs PROJECT: the last lines of the backend, keycloak and bridge logs, for a start that failed. Only the
# rehearsal prints them: its data is synthetic.
rh_backend_logs() { br_compose "$1" logs --no-color --tail 40 keycloak oidc-bridge backend >&2; }
# rh_container PROJECT SERVICE: the id of the service's container, running or not.
rh_container() { docker ps -a -q --filter "label=com.docker.compose.project=$1" --filter "label=com.docker.compose.service=$2"; }
# rh_result_failed_at STEP: the target's result file records FAILED at STEP.
rh_result_failed_at() {
    jq -e --arg step "$1" '.status == "FAILED" and .failedStep == $step' "$BR_STATE_ROOT/$DOKENE_RESTORE_PROJECT/restore-result.json"
}
# rh_reissue SOURCE_ID NEW_ID ARCHIVE: a complete backup NEW_ID whose archive is the file ARCHIVE and whose sidecar is
# SOURCE_ID's, rewritten to match that file. The sealed manifest inside is whatever ARCHIVE carries.
rh_reissue() {
    cp "$3" "$DOKENE_BACKUP_DIR/dokene-$2.tar.age" \
        && jq --arg id "$2" --arg sha "$(br_sha256 "$3")" --argjson bytes "$(br_bytes "$3")" \
            '.backupId = $id | .archiveSha256 = $sha | .archiveBytes = $bytes' "$DOKENE_BACKUP_DIR/dokene-$1.manifest.json" \
            > "$DOKENE_BACKUP_DIR/dokene-$2.manifest.json" \
        && : > "$DOKENE_BACKUP_DIR/dokene-$2.ok"
}
# rh_seal DIR ARCHIVE: seals DIR/dump.pgc and DIR/sealed-manifest.json to the rehearsal recipients.
rh_seal() {
    COPYFILE_DISABLE=1 tar -C "$1" -cf - dump.pgc sealed-manifest.json | age -R "$DOKENE_BACKUP_RECIPIENTS_FILE" -o "$2"
}
# rh_rate BYTES SECONDS: megabytes (1,000,000 bytes) per second with one decimal; n/a under one second.
rh_rate() {
    [ "$2" -ge 1 ] || { printf 'n/a'; return; }
    local tenths=$(( $1 * 10 / ($2 * 1000000) ))
    printf '%d.%d' "$((tenths / 10))" "$((tenths % 10))"
}
# rh_step_seconds RESULT_FILE NAMES: the seconds of the named steps together.
rh_step_seconds() { jq -r --arg names "$2" '[.steps[] | select(.name as $n | $names | split(" ") | index($n)) | .seconds] | add // 0' "$1"; }
# rh_in_flight PROJECT: one checksum over every work item and message, to show that reconcile changed none.
rh_in_flight() {
    printf '%s\n' "SELECT (SELECT md5(string_agg(w::text, '' ORDER BY candidate_id)) FROM dokene.follow_up_work_items w)
        || (SELECT md5(string_agg(m::text, '' ORDER BY id)) FROM dokene.outbound_messages m);" | br_psql "$1"
}

cmd_rehearse() {
    local customers=200 max_restore_seconds=900
    while [ $# -gt 0 ]; do
        case "$1" in
            --customers) [ $# -ge 2 ] || br_die "$BR_EXIT_USAGE" "--customers needs a value"; customers="$2"; shift 2 ;;
            --max-restore-seconds) [ $# -ge 2 ] || br_die "$BR_EXIT_USAGE" "--max-restore-seconds needs a value"; max_restore_seconds="$2"; shift 2 ;;
            *) br_die "$BR_EXIT_USAGE" "unknown option for rehearse: $1" ;;
        esac
    done
    [[ "$customers" =~ ^[1-9][0-9]*$ ]] || br_die "$BR_EXIT_USAGE" "--customers must be a whole number of at least 1"
    [[ "$max_restore_seconds" =~ ^[1-9][0-9]*$ ]] || br_die "$BR_EXIT_USAGE" "--max-restore-seconds must be a whole number of at least 1"
    br_require_tools docker age age-keygen jq tar git openssl
    local source_project=dokene-rehearsal-restore target_project=dokene-restore promote_project=dokene-promote-restore
    local old_project=dokene-rehearsal-old-restore foreign_project=dokene-foreign-restore project
    for project in "$source_project" "$target_project" "$promote_project" "$old_project" "$foreign_project"; do
        if br_volume_exists "$project" || [ -e "$BR_STATE_ROOT/$project" ] || [ -e "$BR_STATE_ROOT/$project.lock" ]; then
            br_die 1 "the project $project already exists and rehearse would remove it; run teardown --project $project first"
        fi
    done
    local fixtures="$BR_ROOT_DIR/scripts/tests/fixtures/backup-restore" fixture
    for fixture in rehearsal.sql rehearsal-load.sql rehearsal-old-version.sql; do
        [ -f "$fixtures/$fixture" ] || br_die 1 "the rehearsal fixture $fixtures/$fixture is missing"
    done
    local code_version
    code_version="$(br_code_flyway_version)"
    [[ "$code_version" =~ ^[0-9]+$ ]] && [ "$code_version" -ge 3 ] || br_die 1 "could not read the newest migration version of this checkout"

    br_private_tmp
    RH_DIR="$BR_TMP"
    mkdir "$RH_DIR/child-tmp" || br_die 1 "could not prepare the private temporary directory"
    BR_CLEANUP_PROJECTS=("$source_project" "$target_project" "$promote_project" "$old_project")
    local git_before
    git_before="$(git -C "$BR_ROOT_DIR" status --porcelain)"

    # Two throwaway key pairs: the rehearsal never uses a real recipient.
    age-keygen -o "$RH_DIR/key1.txt" 2>/dev/null && age-keygen -o "$RH_DIR/key2.txt" 2>/dev/null \
        && { age-keygen -y "$RH_DIR/key1.txt"; age-keygen -y "$RH_DIR/key2.txt"; } > "$RH_DIR/recipients.txt" \
        || br_die 1 "could not make the rehearsal key pairs"
    export DOKENE_BACKUP_DIR="$RH_DIR/backups" DOKENE_BACKUP_RECIPIENTS_FILE="$RH_DIR/recipients.txt"
    export DOKENE_RESTORE_PROJECT="$target_project"
    unset DOKENE_BACKUP_MIN_RECIPIENTS DOKENE_BACKUP_RETENTION_COUNT DOKENE_BACKUP_TEST_HOLD_FIFO DOKENE_BACKUP_QUERY_TIMEOUT_SECONDS

    # --- the source: a migrated database with the fixture and the sized load
    rh_must "source: state generated" br_new_state "$source_project"
    rh_check "source: env file has mode 600 in a mode 700 directory" test \
        "$(br_mode "$BR_STATE_ROOT/$source_project") $(br_mode "$BR_STATE_ROOT/$source_project/restore.env")" = "700 600"
    rh_must "source: postgres is up" rh_start_postgres "$source_project"
    rh_must "source: the migrate job passed" br_migrate "$source_project"
    rh_check "source: the migrate job ran the restore image, not the development one" test \
        "$(docker inspect --format '{{.Config.Image}}' "$(rh_container "$source_project" migrate)")" = dokene-backend:restore
    br_psql "$source_project" < "$fixtures/rehearsal.sql" > /dev/null
    rh_must "source: the fixture loaded" test "$?" = 0
    br_psql "$source_project" -v "customers=$customers" < "$fixtures/rehearsal-load.sql" > /dev/null
    rh_must "source: the load of $customers customers per tenant loaded" test "$?" = 0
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

    # --- a second backup with no hold, which is the one the timing table reports (AC-20). An id holds the second it
    # was made in, so this one must not start in the same second as the first.
    sleep 1
    local backup_started=$SECONDS backup_seconds timed_id timed_bytes
    rh_self backup-timed backup --project "$source_project"
    backup_seconds=$((SECONDS - backup_started))
    rh_must "backup: a second backup, taken without the hold, exits 0" rh_status_is 0 backup-timed
    timed_id="$(cat "$RH_DIR/backup-timed.out")"
    timed_bytes="$(age -d -i "$RH_DIR/key1.txt" "$DOKENE_BACKUP_DIR/dokene-$timed_id.tar.age" 2>/dev/null | tar -xOf - dump.pgc 2>/dev/null | wc -c | tr -d ' ')"
    rh_check "backup: the two backups have different ids" test "$timed_id" != "$backup_id"

    # --- what is inside (AC-2, AC-3, AC-4)
    mkdir "$RH_DIR/opened"
    age -d -i "$RH_DIR/key2.txt" "$archive" 2>/dev/null | tar -xf - -C "$RH_DIR/opened" dump.pgc sealed-manifest.json 2>/dev/null
    rh_must "archive: the second recipient's key alone decrypts it" test -s "$RH_DIR/opened/dump.pgc" -a -s "$RH_DIR/opened/sealed-manifest.json"
    local postgres_image dump_bytes
    dump_bytes="$(br_bytes "$RH_DIR/opened/dump.pgc")"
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
        "$(jq -r .flywayVersion "$DOKENE_BACKUP_DIR/dokene-$backup_id.manifest.json")" = "$code_version"

    # --- verify: the same validation, and nothing is created (AC-10)
    rh_self verify verify --identity "$RH_DIR/key1.txt"
    rh_check "verify: exits 0 for the newest complete backup" rh_status_is 0 verify
    rh_check "verify: picked the newest backup and passed the nine validation steps" test \
        "$(tr '\n' ' ' < "$RH_DIR/verify.out")" = \
        "backup $timed_id PASS files PASS archive-checksum PASS decrypt PASS sealed-manifest PASS backup-id PASS sealed-values PASS dump-checksum PASS dump-list PASS version "
    rh_refute "verify: created no target volume" br_volume_exists "$target_project"
    rh_check "verify: wrote nothing under .restore for the target" test ! -e "$BR_STATE_ROOT/$target_project" -a ! -e "$BR_STATE_ROOT/$target_project.lock"
    rh_check "verify: no plain dump is left on disk" rh_empty_dir "$RH_DIR/child-tmp"

    # --- restore into the isolated project (AC-6, AC-8, AC-10, AC-13 to AC-18)
    rh_self restore restore --backup "$backup_id" --identity "$RH_DIR/key1.txt"
    rh_restore_passed restore 2> /dev/null || rh_backend_logs "$target_project"
    rh_must "restore: exits 0" rh_restore_passed restore
    local target_state="$BR_STATE_ROOT/$target_project"
    cp "$target_state/restore-result.json" "$RH_DIR/main-result.json"
    rh_check "restore: the result is PASSED for this backup, with all nine steps" jq -e --arg id "$backup_id" --arg p "$target_project" \
        '.status == "PASSED" and .backupId == $id and .project == $p and .failedStep == null
         and ([.steps[] | "\(.name)=\(.result)"] == ["validate=PASS", "create-target=PASS", "pg-restore=PASS", "compare=PASS",
              "migrate=PASS", "invariants=PASS", "isolation=PASS", "reconcile=ITEMS", "backend=PASS"])' \
        "$target_state/restore-result.json"
    rh_check "restore: the result records the checksums validation verified" jq -e \
        --arg archive "$(br_sha256 "$archive")" --arg dump "$(br_sha256 "$RH_DIR/opened/dump.pgc")" \
        '.archiveSha256 == $archive and .dumpSha256 == $dump' "$target_state/restore-result.json"
    rh_check "restore: state directory 700, env, result and reconcile ids 600, secrets 444" test \
        "$(br_mode "$target_state") $(br_mode "$target_state/restore.env") $(br_mode "$target_state/restore-result.json") $(br_mode "$target_state/reconcile-ids.json") $(br_mode "$target_state/secrets/DOKENE_DB_MIGRATION_PASSWORD") $(br_mode "$target_state/secrets/DOKENE_TENANT_CONTEXT_SIGNING_KEY")" \
        = "700 600 600 600 444 444"
    rh_check "restore: the target has its own volume" br_volume_exists "$target_project"
    rh_check "restore: the target volume carries the restore label" test -n \
        "$(br_volume_list "$target_project" --filter "label=$BR_RESTORE_LABEL")"
    rh_check "restore: the target network is closed to the outside" test \
        "$(docker network inspect --format '{{.Internal}}' "${target_project}_default")" = true
    rh_refute "restore: the target publishes no host port" grep -q -- '->' \
        <(docker ps -a --filter "label=com.docker.compose.project=$target_project" --format '{{.Ports}}')
    rh_check "restore: the target holds the snapshot's customers, not the later row" test \
        "$(rh_count "$target_project" dokene.customers)" = "$customers_at_snapshot"
    rh_check "restore: the migrate job provisioned exactly one signing key in the target" test "$(rh_count "$target_project" "$BR_EXCLUDED_TABLE")" = 1
    rh_check "restore: the source and the target use different secrets" test \
        "$(br_sha256 "$BR_STATE_ROOT/$source_project/restore.env")" != "$(br_sha256 "$target_state/restore.env")"
    rh_check "restore: no plain dump is left on disk" rh_empty_dir "$RH_DIR/child-tmp"
    rh_check "restore: a passed restore keeps no pg_restore messages" test ! -e "$target_state/pg-restore.err"

    # --- the backend runs, with every sending switch off, on the restore image (AC-16, AC-24)
    local backend_container setting
    backend_container="$(rh_container "$target_project" backend)"
    rh_check "backend: reports healthy" test "$(docker inspect --format '{{.State.Health.Status}}' "$backend_container")" = healthy
    # Only the four names are read: the container's environment also holds generated passwords.
    for setting in DOKENE_FOLLOW_UP_SCHEDULER_ENABLED DOKENE_MESSAGING_OUTBOUND_ENABLED DOKENE_MESSAGING_RECOVERY_ENABLED \
                   DOKENE_INTEGRATION_WHATSAPP_WEBHOOK_INBOX_ENABLED; do
        rh_check "backend: $setting is false on the running container" grep -qx "$setting=false" \
            <(docker inspect --format '{{range .Config.Env}}{{println .}}{{end}}' "$backend_container")
    done
    rh_check "backend: runs the restore image" test "$(docker inspect --format '{{.Config.Image}}' "$backend_container")" = dokene-backend:restore
    rh_check "migrate: the target's job ran the restore image" test \
        "$(docker inspect --format '{{.Config.Image}}' "$(rh_container "$target_project" migrate)")" = dokene-backend:restore
    rh_check "migrate: the job ran once and exited 0" test \
        "$(docker inspect --format '{{.State.ExitCode}} {{.RestartCount}}' "$(rh_container "$target_project" migrate)")" = "0 0"
    rh_check "keycloak: runs the restore image" test \
        "$(docker inspect --format '{{.Config.Image}}' "$(rh_container "$target_project" keycloak)")" = dokene-keycloak:restore
    rh_check "frontend: was never started" test -z "$(rh_container "$target_project" frontend)"

    # --- reconcile reported the planted work before the backend started (AC-17, AC-18)
    local tenant_a=a0000000-0000-4000-8000-000000000001 tenant_b=b0000000-0000-4000-8000-000000000002 planted
    planted="$tenant_a R1 1|$tenant_a R2 2|$tenant_a R3 1|$tenant_a R4 2|$tenant_b R1 1|$tenant_b R2 0|$tenant_b R3 1|$tenant_b R4 1|"
    rh_check "reconcile: restore printed exactly the planted counts" test "$(tr '\n' '|' < "$RH_DIR/restore.out")" = "$planted"
    rh_check "reconcile: the id file lists the planted ids per tenant and category" jq -e --arg a "$tenant_a" --arg b "$tenant_b" '
        (keys == [$a, $b]) and .[$a].R1 == ["e0000000-0000-4000-8000-0000000000a1"]
        and .[$a].R2 == ["e0000000-0000-4000-8000-0000000000a2", "e0000000-0000-4000-8000-0000000000a3"]
        and .[$a].R3 == ["90000000-0000-4000-8000-0000000000a1"]
        and .[$a].R4 == ["90000000-0000-4000-8000-0000000000a2", "90000000-0000-4000-8000-0000000000a3"]
        and .[$b].R1 == ["e0000000-0000-4000-8000-0000000000b1"] and .[$b].R2 == []
        and .[$b].R3 == ["90000000-0000-4000-8000-0000000000b2"] and .[$b].R4 == ["90000000-0000-4000-8000-0000000000b1"]' \
        "$target_state/reconcile-ids.json"
    local in_flight_before
    in_flight_before="$(rh_in_flight "$target_project")"
    mkdir "$RH_DIR/reconcile-out"
    rh_self reconcile reconcile --out "$RH_DIR/reconcile-out"
    rh_check "reconcile: run again from a new process, exits 10" rh_status_is 10 reconcile
    rh_check "reconcile: prints the planted counts again" test "$(tr '\n' '|' < "$RH_DIR/reconcile.out")" = "$planted"
    rh_check "reconcile: --out receives the id file with mode 600" rh_mode_is 600 "$RH_DIR/reconcile-out/reconcile-ids.json"
    rh_check "reconcile: left the work items and messages as they were" test -n "$in_flight_before" -a \
        "$in_flight_before" = "$(rh_in_flight "$target_project")"
    rh_refute "reconcile: no output holds a body, a phone number or a name" grep -qE 'Synthetic|\+1202555' \
        "$RH_DIR/restore.out" "$RH_DIR/restore.err" "$RH_DIR/reconcile.out" "$RH_DIR/reconcile.err" "$target_state/reconcile-ids.json"

    # --- check, from a new process (AC-14, AC-15)
    local checks_passed="SKIPPED row-counts|PASS rls-forced|PASS signing-key-function|PASS signing-key-row|PASS no-context|PASS tenant-pair|"
    rh_self check check
    rh_check "check: exits 0 on the restored project" rh_status_is 0 check
    rh_check "check: skips the counts and passes the invariants and both probes" test "$(tr '\n' '|' < "$RH_DIR/check.out")" = "$checks_passed"
    printf '%s\n' 'ALTER TABLE dokene.customers NO FORCE ROW LEVEL SECURITY;' | br_psql "$target_project" > /dev/null
    rh_self check-unforced check
    rh_check "check: a table whose row level security is no longer forced exits 5" rh_status_is 5 check-unforced
    rh_check "check: the failure is the catalog invariant" grep -qx 'FAIL rls-forced' "$RH_DIR/check-unforced.out"
    printf '%s\n' 'ALTER TABLE dokene.customers FORCE ROW LEVEL SECURITY;' | br_psql "$target_project" > /dev/null
    rh_self check-forced-again check
    rh_check "check: passes again once the table is forced" rh_status_is 0 check-forced-again

    # --- an existing target is refused and left alone (AC-7)
    local result_before
    result_before="$(br_sha256 "$target_state/restore-result.json")"
    rh_self restore-again restore --backup "$backup_id" --identity "$RH_DIR/key1.txt"
    rh_check "restore: a second restore into the same project exits 4" rh_status_is 4 restore-again
    rh_check "restore: the refused restore changed nothing" test "$(br_sha256 "$target_state/restore-result.json")" = "$result_before"

    # --- promote (AC-23): refused without the proof, then into a third throwaway project with the restore override
    local promote_state="$RH_DIR/promote-state" promote_out="$RH_DIR/promote-out"
    rh_must "promote: env file and secrets generated for the run" br_generate_state "$promote_state"
    local -a promote_args=(--identity "$RH_DIR/key1.txt" --project "$promote_project" --env-file "$promote_state/restore.env"
        --secrets-dir "$promote_state/secrets" --out "$promote_out" --compose-file "$BR_RESTORE_OVERRIDE")
    rh_self promote-no-out promote --backup "$backup_id" --identity "$RH_DIR/key1.txt" --project "$promote_project" \
        --env-file "$promote_state/restore.env" --secrets-dir "$promote_state/secrets"
    rh_check "promote: without --out exits 2" rh_status_is 2 promote-no-out
    rh_self promote-other promote --backup "$timed_id" "${promote_args[@]}"
    rh_check "promote: a backup with no passed isolated restore exits 2" rh_status_is 2 promote-other
    cp "$target_state/restore-result.json" "$RH_DIR/proof.json"
    jq '.steps |= .[0:4]' "$RH_DIR/proof.json" | br_write_private "$target_state/restore-result.json" 600
    rh_self promote-four-steps promote --backup "$backup_id" "${promote_args[@]}"
    rh_check "promote: a result with only four steps exits 2" rh_status_is 2 promote-four-steps
    jq '.archiveSha256 = ("0" * 64)' "$RH_DIR/proof.json" | br_write_private "$target_state/restore-result.json" 600
    rh_self promote-swapped promote --backup "$backup_id" "${promote_args[@]}"
    rh_check "promote: an archive other than the one the isolated restore validated exits 2" rh_status_is 2 promote-swapped
    rh_refute "promote: no refusal created the target volume" br_volume_exists "$promote_project"
    br_write_private "$target_state/restore-result.json" 600 < "$RH_DIR/proof.json"
    rh_self promote-existing promote --backup "$backup_id" --identity "$RH_DIR/key1.txt" --project "$source_project" \
        --env-file "$promote_state/restore.env" --secrets-dir "$promote_state/secrets" --out "$promote_out"
    rh_check "promote: a project that already has a database volume exits 4" rh_status_is 4 promote-existing
    rh_check "promote: the refused project is untouched" test "$(rh_count "$source_project" dokene.tenants)" = 2
    # The refused runs left result files in --out; the passing run starts from an empty one.
    rm -rf -- "$promote_out"

    rh_self promote promote --backup "$backup_id" "${promote_args[@]}"
    if [ "$RH_STATUS" != 0 ] && [ -f "$promote_out/pg-restore.err" ]; then tail -n 15 "$promote_out/pg-restore.err" >&2; fi
    rh_must "promote: exits 0" rh_status_is 0 promote
    rh_check "promote: prints the compose files it uses" grep -qxF \
        "compose files: $BR_ROOT_DIR/compose.yaml $BR_RESTORE_OVERRIDE" "$RH_DIR/promote.out"
    rh_check "promote: the result is PASSED with every step but the backend" jq -e --arg id "$backup_id" --arg p "$promote_project" \
        '.status == "PASSED" and .backupId == $id and .project == $p
         and ([.steps[] | "\(.name)=\(.result)"] == ["validate=PASS", "create-target=PASS", "pg-restore=PASS", "compare=PASS",
              "migrate=PASS", "invariants=PASS", "isolation=PASS", "reconcile=ITEMS"])' "$promote_out/restore-result.json"
    rh_check "promote: --out is private, with the result and the reconcile ids" test \
        "$(br_mode "$promote_out") $(br_mode "$promote_out/restore-result.json") $(br_mode "$promote_out/reconcile-ids.json")" = "700 600 600"
    rh_check "promote: printed the planted reconcile counts" test "$(grep -v '^compose files: ' "$RH_DIR/promote.out" | tr '\n' '|')" = "$planted"
    rh_check "promote: never started a backend" test -z "$(rh_container "$promote_project" backend)$(rh_container "$promote_project" oidc-bridge)"
    rh_check "promote: with the override the target volume carries the restore label" test -n \
        "$(br_volume_list "$promote_project" --filter "label=$BR_RESTORE_LABEL")"
    rh_refute "promote: with the override the target publishes no host port" grep -q -- '->' \
        <(docker ps -a --filter "label=com.docker.compose.project=$promote_project" --format '{{.Ports}}')
    rh_check "promote: wrote no state under .restore for its target" test ! -e "$BR_STATE_ROOT/$promote_project"
    rh_self check-promoted check --project "$promote_project" --env-file "$promote_state/restore.env" \
        --secrets-dir "$promote_state/secrets" --compose-file "$BR_RESTORE_OVERRIDE"
    rh_check "promote: check on the promoted project, with the caller's env file, exits 0" rh_status_is 0 check-promoted
    rh_check "promote: check passes the same invariants and probes there" test "$(tr '\n' '|' < "$RH_DIR/check-promoted.out")" = "$checks_passed"
    rh_self teardown-promoted teardown --project "$promote_project"
    rh_check "promote: teardown removes the target, which has no state directory" rh_status_is 0 teardown-promoted
    rh_refute "promote: the target volume is gone" br_volume_exists "$promote_project"

    # --- teardown, from a new process (AC-6, AC-7)
    mkdir "$BR_STATE_ROOT/$target_project.lock"
    rh_self teardown-locked teardown
    rh_check "teardown: exits 1 while a restore holds the project" test "$RH_STATUS" = 1
    rh_check "teardown: a held project keeps its volume" br_volume_exists "$target_project"
    rmdir "$BR_STATE_ROOT/$target_project.lock"
    rh_self teardown teardown
    rh_check "teardown: exits 0" rh_status_is 0 teardown
    rh_refute "teardown: the target volume is gone" br_volume_exists "$target_project"
    rh_check "teardown: the target state directory is gone" test ! -e "$target_state"
    rh_check "teardown: the source project is untouched" test "$(rh_count "$source_project" dokene.tenants)" = 2

    # --- a volume this script did not make is not removed, whatever the project is called
    BR_CLEANUP_VOLUMES=("${foreign_project}_dokene-postgres")
    docker volume create "${foreign_project}_dokene-postgres" > /dev/null
    rh_check "teardown: a volume without the restore label was prepared" br_volume_exists "$foreign_project"
    rh_self teardown-foreign teardown --project "$foreign_project"
    rh_check "teardown: a volume without the restore label exits 2" rh_status_is 2 teardown-foreign
    rh_check "teardown: a volume without the restore label is still there" br_volume_exists "$foreign_project"
    docker volume rm "${foreign_project}_dokene-postgres" > /dev/null
    rh_refute "teardown: the prepared volume is removed again" br_volume_exists "$foreign_project"
    BR_CLEANUP_VOLUMES=()

    # --- the five corruption cases, each with no target present (AC-10, AC-12)
    local short="${backup_id#*-}" case_id
    # 1. a truncated archive fails at the checksum
    case_id="19700101T000001Z-$short"
    head -c "$(( $(br_bytes "$archive") / 2 ))" "$archive" > "$RH_DIR/truncated.age" \
        && rh_reissue "$backup_id" "$case_id" "$archive" && cp "$RH_DIR/truncated.age" "$DOKENE_BACKUP_DIR/dokene-$case_id.tar.age"
    rh_must "truncated: a backup with half its archive was prepared" test "$?" = 0
    rh_self restore-truncated restore --backup "$case_id" --identity "$RH_DIR/key1.txt"
    rh_check "truncated: restore exits 3" rh_status_is 3 restore-truncated
    rh_check "truncated: it fails at the checksum" grep -q 'does not match the checksum in its sidecar' "$RH_DIR/restore-truncated.err"
    rh_check "truncated: the result is FAILED at validate" rh_result_failed_at validate
    rh_refute "truncated: no volume is left" br_volume_exists "$target_project"

    # 2. one flipped byte, with a sidecar that matches the damaged file, so only age's own integrity check can catch it
    case_id="19700101T000002Z-$short"
    local flip_at flipped_byte
    flip_at=$(( $(br_bytes "$archive") - 64 ))
    flipped_byte="$(od -An -tu1 -j "$flip_at" -N 1 "$archive" | tr -d ' ')"
    cp "$archive" "$RH_DIR/flipped.age" \
        && printf "\\$(printf '%03o' "$(( flipped_byte ^ 1 ))")" | dd of="$RH_DIR/flipped.age" bs=1 seek="$flip_at" conv=notrunc 2>/dev/null \
        && rh_reissue "$backup_id" "$case_id" "$RH_DIR/flipped.age"
    rh_must "flipped byte: a backup with one changed byte and a matching sidecar was prepared" test "$?" = 0
    rh_check "flipped byte: the archive has the size of the original" test "$(br_bytes "$RH_DIR/flipped.age")" = "$(br_bytes "$archive")"
    rh_refute "flipped byte: the archive is not the original" cmp -s "$RH_DIR/flipped.age" "$archive"
    rh_self restore-flipped restore --backup "$case_id" --identity "$RH_DIR/key1.txt"
    rh_check "flipped byte: restore exits 3" rh_status_is 3 restore-flipped
    rh_check "flipped byte: it passed the checksum and failed at decryption" grep -q 'does not decrypt with the given identity' "$RH_DIR/restore-flipped.err"
    rh_check "flipped byte: age reports that the payload does not authenticate" grep -qi 'age: error.*authenticate' "$RH_DIR/restore-flipped.err"
    rh_check "flipped byte: the result is FAILED at validate" rh_result_failed_at validate
    rh_refute "flipped byte: no volume is left" br_volume_exists "$target_project"

    # 3. a wrong identity
    age-keygen -o "$RH_DIR/stranger.txt" 2>/dev/null
    rh_self restore-stranger restore --backup "$backup_id" --identity "$RH_DIR/stranger.txt"
    rh_check "wrong identity: restore exits 3" rh_status_is 3 restore-stranger
    rh_check "wrong identity: the result is FAILED at validate" rh_result_failed_at validate
    rh_refute "wrong identity: no volume is left" br_volume_exists "$target_project"

    # 4. a dump that does not match the checksum in its sealed manifest
    case_id="19700101T000004Z-$short"
    mkdir "$RH_DIR/wrong-dump" && cp "$RH_DIR/opened/dump.pgc" "$RH_DIR/wrong-dump/dump.pgc" \
        && jq --arg id "$case_id" '.backupId = $id | .dumpSha256 = ("0" * 64)' "$RH_DIR/opened/sealed-manifest.json" > "$RH_DIR/wrong-dump/sealed-manifest.json" \
        && rh_seal "$RH_DIR/wrong-dump" "$RH_DIR/wrong-dump.age" && rh_reissue "$backup_id" "$case_id" "$RH_DIR/wrong-dump.age"
    rh_must "dump checksum: a backup whose dump does not match its sealed checksum was prepared" test "$?" = 0
    rh_self restore-wrong-dump restore --backup "$case_id" --identity "$RH_DIR/key1.txt"
    rh_check "dump checksum: restore exits 3" rh_status_is 3 restore-wrong-dump
    rh_check "dump checksum: it fails at the dump checksum" grep -q 'does not match the checksum in its sealed manifest' "$RH_DIR/restore-wrong-dump.err"
    rh_check "dump checksum: the result is FAILED at validate" rh_result_failed_at validate
    rh_refute "dump checksum: no volume is left" br_volume_exists "$target_project"

    # 5. a sealed manifest whose counts do not match the dump passes validation and fails the comparison (AC-8)
    local forged_id="19700101T000005Z-$short"
    mkdir "$RH_DIR/wrong-counts" && cp "$RH_DIR/opened/dump.pgc" "$RH_DIR/wrong-counts/dump.pgc" \
        && jq --arg id "$forged_id" '.backupId = $id | .tableRowCounts["dokene.customers"] += 1' \
            "$RH_DIR/opened/sealed-manifest.json" > "$RH_DIR/wrong-counts/sealed-manifest.json" \
        && rh_seal "$RH_DIR/wrong-counts" "$RH_DIR/wrong-counts.age" && rh_reissue "$backup_id" "$forged_id" "$RH_DIR/wrong-counts.age"
    rh_must "mismatch: a backup with one wrong count was prepared" test "$?" = 0
    rh_self restore-mismatch restore --backup "$forged_id" --identity "$RH_DIR/key1.txt"
    rh_check "mismatch: restore exits 5" rh_status_is 5 restore-mismatch
    rh_check "mismatch: the error names the table and both counts" grep -qE \
        "^dokene\.customers: sealed $((customers_at_snapshot + 1)), restored $customers_at_snapshot\$" "$RH_DIR/restore-mismatch.err"
    rh_check "mismatch: the result is FAILED at compare" rh_result_failed_at compare
    rh_check "mismatch: the migrate job never ran and no backend started" test -z \
        "$(rh_container "$target_project" migrate)$(rh_container "$target_project" backend)"
    rh_self teardown-target teardown --project "$target_project"
    rh_check "teardown: the target is removed after a failed restore" rh_status_is 0 teardown-target

    # --- the version rule (AC-11): a source two migrations behind, since a migrated database cannot go back
    local old_version=$((code_version - 2)) old_id newer_id
    rh_must "old source: state generated" br_new_state "$old_project"
    rh_must "old source: postgres is up" rh_start_postgres "$old_project"
    # Passed with `run -e`: the isolated compose call unsets every inherited SPRING_ variable.
    br_compose "$old_project" run --rm --build -e "SPRING_FLYWAY_TARGET=$old_version" migrate > "$RH_DIR/old-migrate.log" 2>&1 \
        || { tail -n 30 "$RH_DIR/old-migrate.log" >&2; false; }
    rh_must "old source: the migrate job stopped at version $old_version" test "$?" = 0
    br_psql "$old_project" < "$fixtures/rehearsal-old-version.sql" > /dev/null
    rh_must "old source: the reduced fixture loaded" test "$?" = 0
    rh_self backup-old backup --project "$old_project"
    rh_must "old source: backup exits 0" rh_status_is 0 backup-old
    old_id="$(cat "$RH_DIR/backup-old.out")"
    rh_check "old source: the backup is sealed at version $old_version" test \
        "$(jq -r .flywayVersion "$DOKENE_BACKUP_DIR/dokene-$old_id.manifest.json")" = "$old_version"
    rh_self restore-old restore --backup "$old_id" --identity "$RH_DIR/key1.txt"
    rh_restore_passed restore-old 2> /dev/null || rh_backend_logs "$target_project"
    rh_check "older version: restore exits 0" rh_restore_passed restore-old
    rh_check "older version: the migrate job brought the target to version $code_version" test \
        "$(printf '%s\n' "$BR_SQL_FLYWAY_VERSION" | br_psql "$target_project")" = "$code_version"
    rh_check "older version: every step passed, with nothing to reconcile" jq -e \
        '.status == "PASSED" and ([.steps[].result] == ["PASS", "PASS", "PASS", "PASS", "PASS", "PASS", "PASS", "PASS", "PASS"])' \
        "$target_state/restore-result.json"
    rh_self teardown-old-target teardown --project "$target_project"
    rh_check "older version: the target is removed" rh_status_is 0 teardown-old-target

    printf '%s\n' "INSERT INTO dokene.flyway_schema_history (installed_rank, version, description, type, script, checksum, installed_by, execution_time, success)
        SELECT max(installed_rank) + 1, '$((code_version + 1))', 'synthetic newer version', 'SQL', 'V$((code_version + 1))__synthetic_newer_version.sql', 0, current_user, 0, TRUE
        FROM dokene.flyway_schema_history;" | br_psql "$old_project" > /dev/null
    rh_must "newer version: a migration row above this checkout was planted in the old source" test "$?" = 0
    sleep 1
    rh_self backup-newer backup --project "$old_project"
    rh_must "newer version: backup exits 0" rh_status_is 0 backup-newer
    newer_id="$(cat "$RH_DIR/backup-newer.out")"
    rh_self restore-newer restore --backup "$newer_id" --identity "$RH_DIR/key1.txt"
    rh_check "newer version: restore exits 3" rh_status_is 3 restore-newer
    rh_check "newer version: the message names both versions" grep -q \
        "is at migration version $((code_version + 1)), newer than version $code_version of this checkout" "$RH_DIR/restore-newer.err"
    rh_check "newer version: the result is FAILED at validate" rh_result_failed_at validate
    rh_refute "newer version: no volume is left" br_volume_exists "$target_project"
    rh_self verify-newer verify --backup "$newer_id" --identity "$RH_DIR/key1.txt"
    rh_check "newer version: verify exits 3 too" rh_status_is 3 verify-newer

    # --- clean up and prove nothing is left behind (AC-22)
    for project in "$target_project" "$source_project" "$old_project"; do
        rh_self "teardown-final-$project" teardown --project "$project"
        rh_check "teardown: $project is removed" rh_status_is 0 "teardown-final-$project"
    done
    for project in "$source_project" "$target_project" "$promote_project" "$old_project"; do
        rh_refute "hygiene: $project has no volume left" br_volume_exists "$project"
        rh_check "hygiene: $project has no container left" test -z \
            "$(docker ps -a -q --filter "label=com.docker.compose.project=$project")"
        rh_check "hygiene: $project has no restore state or lock left" test ! -e "$BR_STATE_ROOT/$project" -a ! -e "$BR_STATE_ROOT/$project.lock"
    done
    rh_check "hygiene: no plain dump is left by any subcommand" rh_empty_dir "$RH_DIR/child-tmp"
    rh_check "hygiene: git status is unchanged" test "$(git -C "$BR_ROOT_DIR" status --porcelain)" = "$git_before"
    rh_refute "hygiene: no output printed a private key" grep -rqs 'AGE-SECRET-KEY' "$RH_DIR"/*.out "$RH_DIR"/*.err

    # --- timing (AC-20): the main isolated restore, and the backup taken without the hold
    local result="$RH_DIR/main-result.json" validate_s restore_s migrate_s check_s reconcile_s bound_s
    validate_s="$(rh_step_seconds "$result" validate)"
    restore_s="$(rh_step_seconds "$result" pg-restore)"
    migrate_s="$(rh_step_seconds "$result" migrate)"
    check_s="$(rh_step_seconds "$result" 'invariants isolation')"
    reconcile_s="$(rh_step_seconds "$result" reconcile)"
    bound_s="$(rh_step_seconds "$result" 'validate create-target pg-restore compare migrate invariants isolation')"
    printf '\ntiming, with %s customers per tenant\n' "$customers"
    printf '%-12s %8s %12s %8s\n' step seconds bytes MB/s
    printf '%-12s %8s %12s %8s\n' backup "$backup_seconds" "$timed_bytes" "$(rh_rate "$timed_bytes" "$backup_seconds")"
    printf '%-12s %8s %12s %8s\n' validation "$validate_s" "$dump_bytes" n/a
    printf '%-12s %8s %12s %8s\n' restore "$restore_s" "$dump_bytes" "$(rh_rate "$dump_bytes" "$restore_s")"
    printf '%-12s %8s %12s %8s\n' migrate "$migrate_s" n/a n/a
    printf '%-12s %8s %12s %8s\n' check "$check_s" n/a n/a
    printf '%-12s %8s %12s %8s\n' reconcile "$reconcile_s" n/a n/a
    printf 'validation to check: %s seconds (limit %s)\n\n' "$bound_s" "$max_restore_seconds"
    rh_check "timing: validation to check took no longer than $max_restore_seconds seconds" test "$bound_s" -le "$max_restore_seconds"

    if [ "$REHEARSE_FAILURES" -gt 0 ]; then
        printf 'rehearsal failed: %d check(s) failed\n' "$REHEARSE_FAILURES"
        exit 1
    fi
    printf 'rehearsal passed\n'
}

# ------------------------------------------------------------------------------
# Entry point
# ------------------------------------------------------------------------------
command="${1:-help}"
[ $# -gt 0 ] && shift
br_install_traps
case "$command" in
    backup)    cmd_backup "$@" ;;
    verify)    cmd_verify "$@" ;;
    restore)   cmd_restore "$@" ;;
    check)     cmd_check "$@" ;;
    reconcile) cmd_reconcile "$@" ;;
    promote)   cmd_promote "$@" ;;
    teardown)  cmd_teardown "$@" ;;
    rehearse)  cmd_rehearse "$@" ;;
    help|-h|--help) usage ;;
    *) printf 'backup-restore: unknown subcommand: %s\n' "$command" >&2; usage >&2; exit "$BR_EXIT_USAGE" ;;
esac
