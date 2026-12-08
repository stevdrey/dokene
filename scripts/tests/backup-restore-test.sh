#!/usr/bin/env bash
# ABOUTME: Offline tests for scripts/backup-restore.sh (issue 467): refusals, the backup files, validation order,
# ABOUTME: retention, and the order and exit codes of restore, check, reconcile and promote against a stub docker.
#
# A stub docker on PATH stands in for the stack, so no Docker and no network are needed. The real `age`, `jq`, `tar`
# and `git` are used, with two key pairs made for this run only. The parts that need a database run in
# `scripts/backup-restore.sh rehearse`.
#
# Usage: ./scripts/tests/backup-restore-test.sh
set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCRIPT="$ROOT_DIR/scripts/backup-restore.sh"
LIB="$ROOT_DIR/scripts/lib/backup-restore.sh"
OVERRIDE="$ROOT_DIR/infra/docker/restore/compose.restore.yaml"
WORK="$(mktemp -d)"
WORKFLOW="$ROOT_DIR/.github/workflows/scripts.yml"
UNIT_PROJECT=dokene-unit-restore
UNIT_STATE="$ROOT_DIR/.restore/$UNIT_PROJECT"
UNIT_LOCK="$ROOT_DIR/.restore/$UNIT_PROJECT.lock"
PROMOTE_PROJECT=dokene-unit-promote
# The restore cases write real state under .restore/ for the unit project and delete it when the test ends. State
# that was there before the test is someone's restore, so the test stops instead of replacing and deleting it.
if [ -e "$UNIT_STATE" ] || [ -e "$UNIT_LOCK" ]; then
    rmdir "$WORK"
    printf 'FAIL %s or its lock already exists and this test would delete it; remove it first (teardown --project %s)\n' \
        "$UNIT_STATE" "$UNIT_PROJECT"
    exit 1
fi
RESTORE_ROOT_EXISTED=""; [ -e "$ROOT_DIR/.restore" ] && RESTORE_ROOT_EXISTED=1
trap 'rm -rf -- "$WORK" "$UNIT_STATE"; rmdir "$UNIT_LOCK" "$ROOT_DIR/.restore" 2>/dev/null' EXIT

FAILURES=0
pass() { printf 'ok   %s\n' "$1"; }
fail() { printf 'FAIL %s\n' "$1"; FAILURES=$((FAILURES + 1)); }
assert() { local name="$1"; shift; if "$@"; then pass "$name"; else fail "$name"; fi; }
refute() { local name="$1"; shift; if "$@"; then fail "$name"; else pass "$name"; fi; }
mode_of() { stat -c '%a' -- "$1" 2>/dev/null || stat -f '%Lp' -- "$1"; }
mode_is() { [ "$(mode_of "$2")" = "$1" ]; }
absent() { [ ! -e "$1" ]; }
has_marker() { compgen -G "$1/dokene-*.ok" > /dev/null; }
empty_dir() { [ -z "$(ls -A -- "$1")" ]; }
# override_resets SERVICE: the line after the service name in the override is the port reset.
override_resets() { awk -v s="  $1:" '$0 == s { getline; if ($0 == "    ports: !reset []") ok = 1 } END { exit !ok }' "$OVERRIDE"; }
sha_of() { if command -v sha256sum >/dev/null 2>&1; then sha256sum < "$1" | cut -d' ' -f1; else shasum -a 256 < "$1" | cut -d' ' -f1; fi; }

for tool in age age-keygen jq tar git; do
    command -v "$tool" >/dev/null 2>&1 || { printf 'FAIL %s is required by this test\n' "$tool"; exit 1; }
done

# --- a stub docker: answers the snapshot session one line per query, prints a synthetic dump, and lists a volume
# only when STUB_VOLUME names one (STUB_LABELLED_VOLUME for the listing that asks for the restore label). It answers
# the catalog, probe and reconcile queries of a restored database with a healthy two tenant answer. The other STUB_
# values make one call fail, or one answer wrong, the way a broken stack would.
STUB="$WORK/stub"; mkdir -p "$STUB"
cat > "$STUB/docker" <<'EOF'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$STUB_LOG"
TENANT_A=a0000000-0000-4000-8000-000000000001
TENANT_B=b0000000-0000-4000-8000-000000000002
case "$*" in
    "volume ls"*)
        [ -n "${STUB_VOLUME_FAIL:-}" ] && exit 1
        # Stands in for a restore that rewrites the isolated project's result while a promote is running.
        [ -n "${STUB_PROOF_SWAP:-}" ] && [ -e "${STUB_PROOF_SWAP%%:*}" ] && mv "${STUB_PROOF_SWAP%%:*}" "${STUB_PROOF_SWAP#*:}"
        case "$*" in
            *label=io.dokene.restore=true*) volume="${STUB_LABELLED_VOLUME:-}" ;;
            *) volume="${STUB_VOLUME:-}" ;;
        esac
        [ -n "$volume" ] && printf '%s\n' "$volume"
        exit 0 ;;
    "ps -a -q --filter label=com.docker.compose.project="*) [ -n "${STUB_CONTAINERS:-}" ] && printf 'c0ffee\n'; exit 0 ;;
    "wait "*) printf '%s\n' "${STUB_MIGRATE_EXIT:-0}"; exit 0 ;;
    *pg_dump*)
        [ -n "${STUB_FAIL_DUMP:-}" ] && exit 1
        [ -n "${STUB_EMPTY_DUMP:-}" ] && exit 0
        printf 'PGDMP synthetic dump %s\n' "$*"; exit 0 ;;
    *"pg_restore --list"*) cat > /dev/null; [ -n "${STUB_FAIL_LIST:-}" ] && exit 1; exit 0 ;;
    *pg_restore*)
        cat > /dev/null
        if [ -n "${STUB_FAIL_RESTORE:-}" ]; then
            printf 'pg_restore: error: COPY failed for table "customers"\nCONTEXT:  COPY customers, line 1: "Synthetic Row Content"\n' >&2
            exit 1
        fi
        exit 0 ;;
    *pg_isready*) [ -n "${STUB_POSTGRES_DOWN:-}" ] && exit 1; exit 0 ;;
    *" config --format json")
        if [ -n "${STUB_NO_KEY_ID:-}" ]; then printf '{"services": {"migrate": {"environment": {}}}}\n'
        else printf '{"services": {"migrate": {"environment": {"DOKENE_TENANT_CONTEXT_KEY_ID": "default"}}}}\n'; fi
        exit 0 ;;
    *" --no-deps backend") [ -n "${STUB_BACKEND_DOWN:-}" ] && exit 1; exit 0 ;;
    *" ps "*) [ -n "${STUB_POSTGRES_DOWN:-}" ] || printf 'c0ffee\n'; exit 0 ;;
    *psql*)
        runtime=""; context=""; tenant=""
        case "$*" in *dokene_runtime*) runtime=1 ;; esac
        case "$*" in *"tenant=$TENANT_A"*) tenant="$TENANT_A" ;; *"tenant=$TENANT_B"*) tenant="$TENANT_B" ;; esac
        while IFS= read -r line; do
            [ -n "${STUB_STDIN_LOG:-}" ] && printf '%s\n' "$line" >> "$STUB_STDIN_LOG"
            case "$line" in
                *pg_export_snapshot*) printf '00000004-0000002A-1\n' ;;
                *query_to_xml*)
                    [ -n "${STUB_SLOW_QUERY:-}" ] && sleep "$STUB_SLOW_QUERY"
                    if [ -n "${STUB_STATEMENT_TIMEOUT:-}" ]; then
                        printf 'ERROR:  canceling statement due to statement timeout\n' >&2
                        exit 1
                    fi
                    printf '{"dokene.customers": 6, "dokene.tenants": 2, "dokene.tenant_context_signing_keys": 0}\n' ;;
                *"max(version::int)"*) printf '%s\n' "${STUB_FLYWAY_VERSION:-54}" ;;
                *server_version*) printf '17.2\n' ;;
                *"'policyCount'"*) printf '[{"table": "dokene.customers", "forced": true, "enabled": true, "policyCount": 4}]\n' ;;
                *"'privilege', g.privilege"*) printf '[{"kind": "table", "column": null, "object": "dokene.customers", "privilege": "SELECT"}]\n' ;;
                *"'covered'"*)
                    if [ -n "${STUB_UNSHIELDED:-}" ]; then printf '{"covered": 3, "unshielded": ["dokene.customers"]}\n'
                    else printf '{"covered": 3, "unshielded": []}\n'; fi ;;
                *"p.proname = 'verification_signing_key'"*) printf '%s\n' "${STUB_KEY_FUNCTION:-1 0}" ;;
                *"status = 'ACTIVE') ||"*) printf '%s\n' "${STUB_ACTIVE_KEYS:-1 1}" ;;
                *"LIMIT 2"*) if [ -n "${STUB_ONE_TENANT:-}" ]; then printf '%s\n' "$TENANT_A"; else printf '%s %s\n' "$TENANT_A" "$TENANT_B"; fi ;;
                *"AS t, count"*) printf 'PROBE %s\n' "${tenant:-all}" ;;
                *"k.status = 'ACTIVE' AND k.key_id"*)
                    printf '{"payload": "tenant|default|%s|1999999999|0123456789abcdef0123456789abcdef", "signature": "%s"}\n' \
                        "$TENANT_A" "${STUB_SIGNATURE:-$(printf '%064d' 0)}" ;;
                *"SET LOCAL dokene.tenant_context ="*) context=1 ;;
                "PROBE all")
                    if [ -z "$runtime" ]; then printf '{"dokene.customers": 6}\n'
                    elif [ -n "$context" ]; then printf '{"dokene.customers": %s}\n' "${STUB_VISIBLE_WITH_CONTEXT:-3}"
                    elif [ -n "${STUB_EMPTY_PROBE_SET:-}" ]; then printf '{}\n'
                    else printf '{"dokene.customers": %s}\n' "${STUB_VISIBLE_WITHOUT_CONTEXT:-0}"; fi ;;
                "PROBE $TENANT_A") printf '{"dokene.customers": 3}\n' ;;
                "PROBE $TENANT_B") if [ -n "$runtime" ]; then printf '{"dokene.customers": %s}\n' "${STUB_VISIBLE_OF_OTHER_TENANT:-0}"; else printf '{"dokene.customers": 3}\n'; fi ;;
                *"'R1', (SELECT"*)
                    if [ -n "${STUB_RECONCILE_BROKEN:-}" ]; then
                        printf 'not a report\n'
                    elif [ -n "${STUB_NOTHING_IN_FLIGHT:-}" ]; then
                        printf '{"%s": {"R1": [], "R2": [], "R3": [], "R4": []}}\n' "$TENANT_A"
                    else
                        printf '{"%s": {"R1": ["e1"], "R2": [], "R3": ["m1", "m2"], "R4": []}, "%s": {"R1": [], "R2": [], "R3": [], "R4": ["m3"]}}\n' "$TENANT_A" "$TENANT_B"
                    fi ;;
                '\q') exit 0 ;;
            esac
        done
        exit 0 ;;
esac
exit 0
EOF
chmod +x "$STUB/docker"
export STUB_LOG="$WORK/docker.log"; : > "$STUB_LOG"

# Two key pairs for this run only.
age-keygen -o "$WORK/key1.txt" 2>/dev/null
age-keygen -o "$WORK/key2.txt" 2>/dev/null
{ age-keygen -y "$WORK/key1.txt"; age-keygen -y "$WORK/key2.txt"; } > "$WORK/recipients.txt"
age-keygen -y "$WORK/key1.txt" > "$WORK/one-recipient.txt"
{ printf '# the two maintainers\n\n'; cat "$WORK/recipients.txt"; } > "$WORK/commented-recipients.txt"
{ cat "$WORK/recipients.txt"; printf 'not-a-key\n'; } > "$WORK/bad-recipients.txt"
{ cat "$WORK/one-recipient.txt"; cat "$WORK/one-recipient.txt"; } > "$WORK/duplicate-recipients.txt"
# Passes the line check, then age refuses it: the way to make the encryption step fail.
{ cat "$WORK/recipients.txt"; printf 'age1zzzz\n'; } > "$WORK/invalid-recipients.txt"

# run NAME [VAR=value...] -- ARGS...: runs the script with the stub docker, a clean set of DOKENE_BACKUP_* and
# DOKENE_RESTORE_* values and its own TMPDIR; leaves STATUS, $WORK/NAME.out and $WORK/NAME.err.
run() {
    local name="$1"; shift
    local -a vars=()
    while [ "$1" != "--" ]; do vars+=("$1"); shift; done
    shift
    mkdir -p "$WORK/tmp-$name"
    env -u DOKENE_BACKUP_DIR -u DOKENE_BACKUP_RECIPIENTS_FILE -u DOKENE_BACKUP_MIN_RECIPIENTS \
        -u DOKENE_BACKUP_RETENTION_COUNT -u DOKENE_RESTORE_PROJECT -u DOKENE_BACKUP_TEST_HOLD_FIFO \
        -u DOKENE_BACKUP_QUERY_TIMEOUT_SECONDS \
        PATH="$STUB:$PATH" TMPDIR="$WORK/tmp-$name" "${vars[@]}" \
        "$SCRIPT" "$@" > "$WORK/$name.out" 2> "$WORK/$name.err"
    STATUS=$?
}

# --- static checks
assert "the script parses" bash -n "$SCRIPT"
assert "the library parses" bash -n "$LIB"
for file in "$SCRIPT" "$LIB" "$OVERRIDE"; do
    assert "${file#"$ROOT_DIR"/} starts with the two ABOUTME lines" test "$(sed -n '1,3p' "$file" | grep -c '^# ABOUTME: ')" = 2
done
assert "the script is executable" test -x "$SCRIPT"
for service in postgres keycloak oidc-bridge frontend; do
    assert "the override removes the published ports of $service" override_resets "$service"
done
for setting in DOKENE_FOLLOW_UP_SCHEDULER_ENABLED DOKENE_MESSAGING_OUTBOUND_ENABLED DOKENE_MESSAGING_RECOVERY_ENABLED \
               DOKENE_INTEGRATION_WHATSAPP_WEBHOOK_INBOX_ENABLED; do
    assert "the override fixes $setting to false" grep -qE "^      $setting: \"false\"\$" "$OVERRIDE"
done
# The development stack builds and runs the :local tags, from what may be another tree (issue 516).
for service in migrate backend; do
    assert "the override gives $service the restore image tag" test \
        "$(awk -v s="  $service:" '$0 == s { getline; print }' "$OVERRIDE")" = "    image: dokene-backend:restore"
done
assert "the override gives keycloak the restore image tag" grep -qx '    image: dokene-keycloak:restore' "$OVERRIDE"
refute "the override names no development image tag" grep -q ':local' <(grep -v '^#' "$OVERRIDE")
assert "the rehearsal job may run for 45 minutes" test \
    "$(awk '$1 == "backup-restore-rehearsal:" { found = 1 } found && $1 == "timeout-minutes:" { print $2; exit }' "$WORKFLOW")" = 45
for fixture in rehearsal.sql rehearsal-load.sql rehearsal-old-version.sql; do
    assert "the fixture $fixture starts with the two ABOUTME lines" test \
        "$(sed -n '1,2p' "$ROOT_DIR/scripts/tests/fixtures/backup-restore/$fixture" | grep -c '^-- ABOUTME: ')" = 2
done
assert "the override marks the database volume as made by the restore script" grep -qE '^      io\.dokene\.restore: "true"$' "$OVERRIDE"
assert "the override closes the project network to the outside" test \
    "$(awk '$0 == "networks:" { getline a; getline b; print a "|" b }' "$OVERRIDE")" = "  default:|    internal: true"
for path in 'backend/src/main/java/io/github/stevdrey/dokene/migration/**' \
            'backend/src/main/java/io/github/stevdrey/dokene/tenant/persistence/jpa/TenantContextSigningKeyCallback.java' \
            'backend/src/main/resources/application.yml' 'backend/src/main/resources/application-migration.yml' \
            'backend/build.gradle'; do
    assert "the workflow runs for a pull request and a push that change $path" test "$(grep -cF -- "- '$path'" "$WORKFLOW")" = 2
done
refute "the override reads nothing from the caller's environment" grep -q '\$' <(grep -v '^#' "$OVERRIDE")
assert ".backups/ is git ignored" git -C "$ROOT_DIR" check-ignore -q .backups/x
assert ".restore/ is git ignored" git -C "$ROOT_DIR" check-ignore -q .restore/x

# --- usage
run help -- help
assert "help exits 0" test "$STATUS" = 0
assert "help names every subcommand" test \
    "$(grep -oE '^  \./scripts/backup-restore\.sh (backup|verify|restore|check|reconcile|promote|teardown|rehearse)' "$WORK/help.out" | awk '{ print $2 }' | tr '\n' ' ')" = \
    "backup verify restore check reconcile promote teardown rehearse "
# macOS ships bash 3 as /bin/bash; where it does, the script must say so itself instead of failing on bash 4 syntax.
if [ "$(/bin/bash -c 'printf %s "${BASH_VERSINFO[0]}"' 2>/dev/null)" = 3 ]; then
    PATH="$STUB:$PATH" /bin/bash "$SCRIPT" help > "$WORK/bash3.out" 2> "$WORK/bash3.err"
    assert "bash 3 exits 2" test "$?" = 2
    assert "bash 3 is told that bash 4 or newer is required" grep -q 'bash 4 or newer is required' "$WORK/bash3.err"
    refute "bash 3 reports no other error" grep -qv 'bash 4 or newer is required' "$WORK/bash3.err"
fi
run unknown -- frobnicate
assert "an unknown subcommand exits 2" test "$STATUS" = 2
run backup-option -- backup --frobnicate
assert "an unknown backup option exits 2" test "$STATUS" = 2

# --- backup refusals write nothing
B="$WORK/refused-backups"
run no-recipients DOKENE_BACKUP_DIR="$B" -- backup
assert "backup without DOKENE_BACKUP_RECIPIENTS_FILE exits 2" test "$STATUS" = 2
run missing-recipients DOKENE_BACKUP_DIR="$B" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/nope.txt" -- backup
assert "backup with a missing recipients file exits 2" test "$STATUS" = 2
run one-recipient DOKENE_BACKUP_DIR="$B" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/one-recipient.txt" -- backup
assert "backup with one recipient exits 2" test "$STATUS" = 2
assert "the refusal names both counts" grep -q 'holds 1 .* at least 2' "$WORK/one-recipient.err"
run bad-recipients DOKENE_BACKUP_DIR="$B" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/bad-recipients.txt" -- backup
assert "backup with a line that is not a public key exits 2" test "$STATUS" = 2
run bad-minimum DOKENE_BACKUP_DIR="$B" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/recipients.txt" DOKENE_BACKUP_MIN_RECIPIENTS=0 -- backup
assert "backup with a minimum of 0 exits 2" test "$STATUS" = 2
run duplicate-recipients DOKENE_BACKUP_DIR="$B" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/duplicate-recipients.txt" -- backup
assert "backup with the same recipient twice exits 2" test "$STATUS" = 2
assert "the refusal says the key is listed twice" grep -q 'lists the same key twice' "$WORK/duplicate-recipients.err"
run bad-retention DOKENE_BACKUP_DIR="$B" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/recipients.txt" DOKENE_BACKUP_RETENTION_COUNT=0 -- backup
assert "backup with a retention count of 0 exits 2" test "$STATUS" = 2
run bad-retention-text DOKENE_BACKUP_DIR="$B" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/recipients.txt" DOKENE_BACKUP_RETENTION_COUNT=many -- backup
assert "backup with a retention count that is not a number exits 2" test "$STATUS" = 2
run bad-timeout DOKENE_BACKUP_DIR="$B" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/recipients.txt" DOKENE_BACKUP_QUERY_TIMEOUT_SECONDS=0 -- backup
assert "backup with a query timeout of 0 exits 2" test "$STATUS" = 2
assert "the refusal names the timeout setting" grep -q 'DOKENE_BACKUP_QUERY_TIMEOUT_SECONDS' "$WORK/bad-timeout.err"
assert "no refusal created the backup directory" absent "$B"
refute "no refusal reached docker" grep -q . "$STUB_LOG"
mkdir "$WORK/open-backups"; chmod 755 "$WORK/open-backups"
run open-dir DOKENE_BACKUP_DIR="$WORK/open-backups" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/recipients.txt" -- backup
assert "backup into a directory others can open exits 2" test "$STATUS" = 2
assert "backup into a directory others can open writes nothing" empty_dir "$WORK/open-backups"

# --- a backup: three files, private modes, exact fields
B="$WORK/backups"
run backup DOKENE_BACKUP_DIR="$B" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/commented-recipients.txt" -- backup
assert "backup exits 0" test "$STATUS" = 0
ID="$(cat "$WORK/backup.out")"
assert "backup prints only the backup id" grep -qxE '[0-9]{8}T[0-9]{6}Z-[0-9a-f]{7}' "$WORK/backup.out"
assert "the backup id ends with the short commit" test "${ID#*-}" = "$(git -C "$ROOT_DIR" rev-parse HEAD | cut -c1-7)"
assert "the backup directory has mode 700" mode_is 700 "$B"
assert "the backup is exactly three files" test "$(ls -A "$B" | sort | tr '\n' ' ')" = "dokene-$ID.manifest.json dokene-$ID.ok dokene-$ID.tar.age "
for suffix in tar.age manifest.json ok; do
    assert "dokene-<id>.$suffix has mode 600" mode_is 600 "$B/dokene-$ID.$suffix"
done
assert "the .ok marker is empty" test ! -s "$B/dokene-$ID.ok"
assert "the private temporary directory is removed" empty_dir "$WORK/tmp-backup"
SIDECAR="$B/dokene-$ID.manifest.json"
assert "the sidecar holds exactly the nine fields" test "$(jq -r 'keys | join(" ")' "$SIDECAR")" = \
    "archiveBytes archiveSha256 backupId createdAt flywayVersion formatVersion gitSha postgresVersion recipientCount"
assert "the sidecar values have the right types" jq -e '
    .formatVersion == 1 and .flywayVersion == 54 and .postgresVersion == "17.2" and .recipientCount == 2
    and (.createdAt | test("^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$"))
    and (.gitSha | test("^[0-9a-f]{40}$")) and (.archiveSha256 | test("^[0-9a-f]{64}$"))
    and (.archiveBytes | type) == "number"' "$SIDECAR" > /dev/null
assert "the sidecar backupId is the printed id" test "$(jq -r .backupId "$SIDECAR")" = "$ID"
assert "archiveSha256 is the archive's checksum" test "$(jq -r .archiveSha256 "$SIDECAR")" = "$(sha_of "$B/dokene-$ID.tar.age")"
assert "archiveBytes is the archive's size" test "$(jq -r .archiveBytes "$SIDECAR")" = "$(wc -c < "$B/dokene-$ID.tar.age" | tr -d ' ')"
refute "the sidecar holds no table name or count" grep -qE 'dokene\.|tableRowCounts|customers|tenants' "$SIDECAR"
refute "the archive is not readable without a key" grep -q 'PGDMP' "$B/dokene-$ID.tar.age"

for key in key1 key2; do
    mkdir "$WORK/open-$key"
    age -d -i "$WORK/$key.txt" "$B/dokene-$ID.tar.age" 2>/dev/null | tar -xf - -C "$WORK/open-$key" 2>/dev/null
    assert "$key alone decrypts the archive into the dump and the sealed manifest" \
        test "$(ls -A "$WORK/open-$key" | sort | tr '\n' ' ')" = "dump.pgc sealed-manifest.json "
done
SEALED="$WORK/open-key1/sealed-manifest.json"
assert "the sealed manifest holds exactly the eight fields" test "$(jq -r 'keys | join(" ")' "$SEALED")" = \
    "backupId dumpSha256 excludedTableData flywayVersion gitSha rlsTables runtimeGrants tableRowCounts"
assert "the sealed backupId, gitSha and flywayVersion equal the sidecar's" test \
    "$(jq -c '[.backupId, .gitSha, .flywayVersion]' "$SEALED")" = "$(jq -c '[.backupId, .gitSha, .flywayVersion]' "$SIDECAR")"
assert "dumpSha256 is the dump's checksum" test "$(jq -r .dumpSha256 "$SEALED")" = "$(sha_of "$WORK/open-key1/dump.pgc")"
assert "the sealed manifest carries the counts, the RLS list and the grants it was given" jq -e '
    .tableRowCounts["dokene.customers"] == 6 and .excludedTableData == ["dokene.tenant_context_signing_keys"]
    and .rlsTables[0].policyCount == 4 and .runtimeGrants[0].privilege == "SELECT"' "$SEALED" > /dev/null
assert "the dump is taken in custom format from the exported snapshot, without signing key rows" grep -qE \
    'pg_dump .*--format=custom --snapshot=.* --exclude-table-data=.* --lock-wait-timeout=.* sh dokene\.tenant_context_signing_keys 00000004-0000002A-1 120s$' "$STUB_LOG"
refute "no key or recipient reaches a docker argument" grep -qE 'age1|AGE-SECRET-KEY' "$STUB_LOG"

# --- a snapshot query that runs past the timeout fails the backup and leaves no file (AC-25)
run slow-query DOKENE_BACKUP_DIR="$WORK/backups-slow" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/recipients.txt" \
    DOKENE_BACKUP_QUERY_TIMEOUT_SECONDS=1 STUB_SLOW_QUERY=9 -- backup
assert "a snapshot answer that comes after the timeout exits 1" test "$STATUS" = 1
assert "the failure names the timeout and its setting" grep -q 'longer than 1 seconds.*DOKENE_BACKUP_QUERY_TIMEOUT_SECONDS' "$WORK/slow-query.err"
assert "a timed out backup leaves no file and no directory" absent "$WORK/backups-slow"
assert "a timed out backup prints no backup id" test ! -s "$WORK/slow-query.out"
# The path that fires first on a real server: it cancels the statement, which ends the session.
run cancelled-query DOKENE_BACKUP_DIR="$WORK/backups-cancelled" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/recipients.txt" \
    DOKENE_BACKUP_QUERY_TIMEOUT_SECONDS=7 STUB_STATEMENT_TIMEOUT=1 -- backup
assert "a snapshot query the server cancelled at the timeout exits 1" test "$STATUS" = 1
assert "the failure names the timeout and its setting" grep -q 'longer than 7 seconds.*DOKENE_BACKUP_QUERY_TIMEOUT_SECONDS' "$WORK/cancelled-query.err"
assert "a cancelled backup leaves no file and no directory" absent "$WORK/backups-cancelled"
: > "$STUB_LOG"
run timeout-set DOKENE_BACKUP_DIR="$WORK/backups-timeout" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/recipients.txt" \
    DOKENE_BACKUP_QUERY_TIMEOUT_SECONDS=45 -- backup
assert "a backup with a query timeout of 45 exits 0" test "$STATUS" = 0
assert "pg_dump waits for a lock no longer than the timeout" grep -qE 'pg_dump .* 45s$' "$STUB_LOG"

# --- retention (AC-19): the newest complete backups stay, old incomplete sets go, nothing else is touched
R="$WORK/backups-retention"; mkdir "$R"; chmod 700 "$R"
for n in 01 02 03 04 05 06 07 08 09 10 11 12 13 14 15; do
    for suffix in tar.age manifest.json ok; do : > "$R/dokene-200001${n}T000000Z-abcdef0.$suffix"; done
done
: > "$R/dokene-20000120T000000Z-abcdef0.tar.age"; : > "$R/dokene-20000120T000000Z-abcdef0.manifest.json"
touch -t 200001200000 "$R/dokene-20000120T000000Z-abcdef0.tar.age" "$R/dokene-20000120T000000Z-abcdef0.manifest.json"
: > "$R/dokene-20000121T000000Z-abcdef0.tar.age"
: > "$R/notes.txt"; : > "$R/dokene-notes.ok"; : > "$R/dokene-20000101T000000Z-abcdef0.tar.age.bak"
touch -t 200001010000 "$R/notes.txt" "$R/dokene-notes.ok" "$R/dokene-20000101T000000Z-abcdef0.tar.age.bak"
run retention DOKENE_BACKUP_DIR="$R" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/recipients.txt" -- backup
assert "a backup into a directory with 15 complete backups exits 0" test "$STATUS" = 0
assert "14 complete backups are kept, the new one among them" test "$(ls "$R" | grep -c '\.ok$')" = 15 # 14 and dokene-notes.ok
assert "the new backup is kept" test -f "$R/dokene-$(cat "$WORK/retention.out").ok"
assert "the two oldest complete backups are gone, all three files each" test \
    "$(ls "$R" | grep -cE '^dokene-2000010[12]T000000Z-abcdef0\.(tar\.age|manifest\.json|ok)$')" = 0
assert "the third oldest complete backup stays" test -f "$R/dokene-20000103T000000Z-abcdef0.tar.age"
assert "an incomplete set older than 24 hours is gone" test \
    ! -e "$R/dokene-20000120T000000Z-abcdef0.tar.age" -a ! -e "$R/dokene-20000120T000000Z-abcdef0.manifest.json"
assert "an incomplete set written just now stays" test -f "$R/dokene-20000121T000000Z-abcdef0.tar.age"
assert "files that are not backup files stay, however old" test \
    -f "$R/notes.txt" -a -f "$R/dokene-notes.ok" -a -f "$R/dokene-20000101T000000Z-abcdef0.tar.age.bak"
R2="$WORK/backups-retention-failed"; mkdir "$R2"; chmod 700 "$R2"
for n in 01 02 03; do
    for suffix in tar.age manifest.json ok; do : > "$R2/dokene-200001${n}T000000Z-abcdef0.$suffix"; done
done
run retention-failed DOKENE_BACKUP_DIR="$R2" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/recipients.txt" DOKENE_BACKUP_RETENTION_COUNT=1 STUB_FAIL_DUMP=1 -- backup
refute "a failed backup with a retention count of 1 does not exit 0" test "$STATUS" = 0
assert "a backup that did not complete removes no older backup" test "$(ls "$R2" | wc -l | tr -d ' ')" = 9
run retention-one DOKENE_BACKUP_DIR="$R2" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/recipients.txt" DOKENE_BACKUP_RETENTION_COUNT=1 -- backup
assert "with a retention count of 1 only the new backup stays" test \
    "$(ls "$R2" | tr '\n' ' ')" = "dokene-$(cat "$WORK/retention-one.out").manifest.json dokene-$(cat "$WORK/retention-one.out").ok dokene-$(cat "$WORK/retention-one.out").tar.age "

# --- one recipient is accepted only when the minimum says so
run min-one DOKENE_BACKUP_DIR="$WORK/backups-one" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/one-recipient.txt" DOKENE_BACKUP_MIN_RECIPIENTS=1 -- backup
assert "one recipient is accepted with a minimum of 1" test "$STATUS" = 0
assert "recipientCount is 1" test "$(jq -r .recipientCount "$WORK/backups-one/dokene-$(cat "$WORK/min-one.out").manifest.json")" = 1

# --- a failed dump leaves no file and no marker
run failed-dump DOKENE_BACKUP_DIR="$WORK/backups-failed" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/recipients.txt" STUB_FAIL_DUMP=1 -- backup
refute "a failed dump does not exit 0" test "$STATUS" = 0
assert "a failed dump leaves no backup file and no directory" absent "$WORK/backups-failed"
assert "a failed dump prints no backup id" test ! -s "$WORK/failed-dump.out"
assert "a failed dump removes the private temporary directory" empty_dir "$WORK/tmp-failed-dump"

# --- a failed encryption leaves no file and no marker
run failed-age DOKENE_BACKUP_DIR="$WORK/backups-age" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/invalid-recipients.txt" -- backup
refute "a failed encryption does not exit 0" test "$STATUS" = 0
assert "a failed encryption reached the encryption step" grep -q 'could not encrypt the archive' "$WORK/failed-age.err"
assert "a failed encryption leaves no archive, sidecar or marker" empty_dir "$WORK/backups-age"
assert "a failed encryption prints no backup id" test ! -s "$WORK/failed-age.out"
assert "a failed encryption removes the private temporary directory" empty_dir "$WORK/tmp-failed-age"

# --- a checksum tool that fails is not recorded as an empty checksum
mkdir "$WORK/broken-sha"
printf '#!/usr/bin/env bash\nexit 1\n' > "$WORK/broken-sha/sha256sum"; chmod +x "$WORK/broken-sha/sha256sum"
run failed-sha PATH="$WORK/broken-sha:$STUB:$PATH" DOKENE_BACKUP_DIR="$WORK/backups-sha" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/recipients.txt" -- backup
refute "a failed checksum does not exit 0" test "$STATUS" = 0
refute "a failed checksum leaves no complete backup" has_marker "$WORK/backups-sha"

# --- an existing backup id is not overwritten
ID_FILES="$(ls -A "$B" | wc -l | tr -d ' ')"
mkdir "$WORK/clock"
printf '#!/usr/bin/env bash\nprintf "%%s\\n" "%s"\n' "${ID%%-*}" > "$WORK/clock/date"; chmod +x "$WORK/clock/date"
run same-id PATH="$WORK/clock:$STUB:$PATH" DOKENE_BACKUP_DIR="$B" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/recipients.txt" -- backup
assert "a backup id that already exists exits 2" test "$STATUS" = 2
assert "a backup id that already exists leaves the files as they were" test "$(ls -A "$B" | wc -l | tr -d ' ')" = "$ID_FILES"

# --- restore refusals
run restore-no-backup -- restore --identity "$WORK/key1.txt"
assert "restore without --backup exits 2" test "$STATUS" = 2
run restore-no-identity -- restore --backup "$ID"
assert "restore without --identity exits 2" test "$STATUS" = 2
run restore-bad-id -- restore --backup "../$ID" --identity "$WORK/key1.txt"
assert "restore with a malformed backup id exits 2" test "$STATUS" = 2
run restore-missing-identity -- restore --backup "$ID" --identity "$WORK/nope.txt"
assert "restore with a missing identity file exits 2" test "$STATUS" = 2
run restore-bad-project DOKENE_RESTORE_PROJECT=dokene -- restore --backup "$ID" --identity "$WORK/key1.txt"
assert "restore into a project not ending in -restore exits 2" test "$STATUS" = 2
: > "$STUB_LOG"
run restore-existing DOKENE_BACKUP_DIR="$B" DOKENE_RESTORE_PROJECT=dokene-unit-restore STUB_VOLUME=dokene-unit-restore_dokene-postgres \
    -- restore --backup "$ID" --identity "$WORK/key1.txt"
assert "restore into a project that has a database volume exits 4" test "$STATUS" = 4
assert "the existing volume refusal creates no restore state" absent "$ROOT_DIR/.restore/dokene-unit-restore"
refute "the existing volume refusal starts nothing" grep -q 'compose' "$STUB_LOG"

run restore-open-dir DOKENE_BACKUP_DIR="$WORK/open-backups" -- restore --backup "$ID" --identity "$WORK/key1.txt"
assert "restore from a directory others can open exits 2" test "$STATUS" = 2
: > "$STUB_LOG"
run restore-blind DOKENE_BACKUP_DIR="$B" DOKENE_RESTORE_PROJECT="$UNIT_PROJECT" STUB_VOLUME_FAIL=1 -- restore --backup "$ID" --identity "$WORK/key1.txt"
assert "restore exits 1 when Docker cannot list the volumes" test "$STATUS" = 1
assert "a volume listing that fails creates no restore state" absent "$UNIT_STATE"
refute "a volume listing that fails starts nothing" grep -q 'compose' "$STUB_LOG"

# --- one restore at a time per project
mkdir -p "$UNIT_LOCK"
: > "$STUB_LOG"
run restore-busy DOKENE_BACKUP_DIR="$B" DOKENE_RESTORE_PROJECT="$UNIT_PROJECT" -- restore --backup "$ID" --identity "$WORK/key1.txt"
assert "restore exits 1 while another restore holds the project" test "$STATUS" = 1
assert "the refusal says another restore is running" grep -q 'another restore' "$WORK/restore-busy.err"
refute "a restore that found the project held asks Docker nothing" grep -q . "$STUB_LOG"
assert "a restore that found the project held creates no restore state" absent "$UNIT_STATE"
assert "a restore that found the project held leaves the other restore's lock" test -d "$UNIT_LOCK"
rmdir "$UNIT_LOCK"

# --- restore validation; the stub stands in for the target, so a valid backup goes all the way through
# unit_restore NAME [VAR=value...] -- ARGS...: a restore from $B into the unit project.
unit_restore() { local name="$1"; shift; run "$name" DOKENE_BACKUP_DIR="$B" DOKENE_RESTORE_PROJECT="$UNIT_PROJECT" "$@"; }
result_is() { jq -e --arg status "$1" --arg step "$2" '.status == $status and (.failedStep // "") == $step' "$UNIT_STATE/restore-result.json" > /dev/null; }
# forge ID FILTER: a complete backup ID in $B, made of the real dump and the sealed manifest changed by the jq FILTER.
forge() {
    local id="$1" filter="$2" dir="$WORK/forge-$1"
    mkdir "$dir" && cp "$WORK/open-key1/dump.pgc" "$dir/dump.pgc" \
        && jq --arg id "$id" "$filter" "$SEALED" > "$dir/sealed-manifest.json" \
        && COPYFILE_DISABLE=1 tar -C "$dir" -cf - dump.pgc sealed-manifest.json | age -R "$WORK/recipients.txt" -o "$B/dokene-$id.tar.age" \
        && jq --arg id "$id" --arg sha "$(sha_of "$B/dokene-$id.tar.age")" '.backupId = $id | .archiveSha256 = $sha' "$SIDECAR" \
            > "$B/dokene-$id.manifest.json" && : > "$B/dokene-$id.ok"
}
SHORT="${ID#*-}"

unit_restore restore-ok -- restore --backup "$ID" --identity "$WORK/key1.txt"
assert "restore of a complete backup exits 0" test "$STATUS" = 0
assert "restore of a complete backup records PASSED" result_is PASSED ""
assert "a restore that passed keeps no pg_restore messages" absent "$UNIT_STATE/pg-restore.err"
assert "a restore that ended releases the project" absent "$UNIT_LOCK"
assert "the result lists the nine steps in order, with the reconcile items noted" test \
    "$(jq -r '[.steps[] | "\(.name)=\(.result)"] | join(" ")' "$UNIT_STATE/restore-result.json")" = \
    "validate=PASS create-target=PASS pg-restore=PASS compare=PASS migrate=PASS invariants=PASS isolation=PASS reconcile=ITEMS backend=PASS"
assert "the result records the archive and dump checksums that were validated" jq -e --arg archive "$(sha_of "$B/dokene-$ID.tar.age")" \
    --arg dump "$(sha_of "$WORK/open-key1/dump.pgc")" '.archiveSha256 == $archive and .dumpSha256 == $dump' "$UNIT_STATE/restore-result.json" > /dev/null
assert "pg_restore runs in one transaction and stops at the first error" grep -q 'pg_restore -U .* --single-transaction --exit-on-error' "$STUB_LOG"
assert "the dump is listed in a container with no network before any target exists" test \
    "$(grep -nE 'run --rm --network none -i postgres:.* pg_restore --list$| up -d --wait postgres$' "$STUB_LOG" | tail -n 2 | sed 's/.* //' | tr '\n' ' ')" = "--list postgres "
assert "the backend is started without its dependencies, after the bridge" test \
    "$(grep -E ' up -d ' "$STUB_LOG" | tail -n 3 | sed -E 's/.* up -d //' | tr '\n' '|')" = "--build migrate|--build --wait oidc-bridge|--wait --no-deps backend|"
refute "restore never starts the frontend" grep -q 'frontend' "$STUB_LOG"
assert "restore prints the reconcile counts per tenant id and category, and nothing else" test "$(tr '\n' '|' < "$WORK/restore-ok.out")" = \
    "a0000000-0000-4000-8000-000000000001 R1 1|a0000000-0000-4000-8000-000000000001 R2 0|a0000000-0000-4000-8000-000000000001 R3 2|a0000000-0000-4000-8000-000000000001 R4 0|b0000000-0000-4000-8000-000000000002 R1 0|b0000000-0000-4000-8000-000000000002 R2 0|b0000000-0000-4000-8000-000000000002 R3 0|b0000000-0000-4000-8000-000000000002 R4 1|"
assert "the reconcile id file has mode 600" mode_is 600 "$UNIT_STATE/reconcile-ids.json"
assert "the reconcile id file holds the ids per tenant and category" jq -e \
    '."a0000000-0000-4000-8000-000000000001".R3 == ["m1", "m2"] and ."b0000000-0000-4000-8000-000000000002".R4 == ["m3"]' "$UNIT_STATE/reconcile-ids.json" > /dev/null
assert "every compose call of the restore uses the restore override" test \
    "$(grep -c ' compose ' "$STUB_LOG")" = "$(grep -c " compose -p $UNIT_PROJECT .* -f $ROOT_DIR/compose.yaml -f $OVERRIDE " "$STUB_LOG")"

# --- verify: the same validation, nothing created (AC-10)
: > "$STUB_LOG"
run verify DOKENE_BACKUP_DIR="$B" -- verify --backup "$ID" --identity "$WORK/key1.txt"
assert "verify of a complete backup exits 0" test "$STATUS" = 0
assert "verify prints the backup and the nine validation steps in order" test "$(tr '\n' ' ' < "$WORK/verify.out")" = \
    "backup $ID PASS files PASS archive-checksum PASS decrypt PASS sealed-manifest PASS backup-id PASS sealed-values PASS dump-checksum PASS dump-list PASS version "
refute "verify asks compose nothing and lists no volume" grep -qE 'compose|volume' "$STUB_LOG"
assert "verify takes no lock" absent "$UNIT_LOCK"
assert "verify removes its private temporary directory" empty_dir "$WORK/tmp-verify"
run verify-no-identity DOKENE_BACKUP_DIR="$B" -- verify
assert "verify without --identity exits 2" test "$STATUS" = 2
run verify-stranger DOKENE_BACKUP_DIR="$B" -- verify --backup "$ID" --identity "$WORK/one-recipient.txt"
assert "verify with a file that is not an identity exits 3" test "$STATUS" = 3
assert "verify stops at the first failing step" test "$(tail -n 1 "$WORK/verify-stranger.out")" = "FAIL decrypt"
mkdir "$WORK/backups-empty"; chmod 700 "$WORK/backups-empty"
run verify-empty DOKENE_BACKUP_DIR="$WORK/backups-empty" -- verify --identity "$WORK/key1.txt"
assert "verify with no complete backup exits 3" test "$STATUS" = 3

# --- check and reconcile on the restored project (AC-14, AC-15, AC-17)
unit() { local name="$1"; shift; run "$name" DOKENE_RESTORE_PROJECT="$UNIT_PROJECT" "$@"; }
unit check -- check
assert "check on a restored project exits 0" test "$STATUS" = 0
assert "check skips the counts and passes the invariants and both probes" test "$(tr '\n' '|' < "$WORK/check.out")" = \
    "SKIPPED row-counts|PASS rls-forced|PASS signing-key-function|PASS signing-key-row|PASS no-context|PASS tenant-pair|"
unit check-unshielded STUB_UNSHIELDED=1 -- check
assert "check exits 5 when a tenant table is not forced with a policy" test "$STATUS" = 5
assert "check names the failing invariant" grep -qx 'FAIL rls-forced' "$WORK/check-unshielded.out"
assert "check names the table" grep -q 'dokene.customers' "$WORK/check-unshielded.err"
unit check-key-function STUB_KEY_FUNCTION="1 1" -- check
assert "check exits 5 when the runtime role may run the signing key function" test "$STATUS" = 5
assert "check names the key function invariant" grep -qx 'FAIL signing-key-function' "$WORK/check-key-function.out"
unit check-two-keys STUB_ACTIVE_KEYS="2 1" -- check
assert "check exits 5 with two ACTIVE signing key rows" test "$STATUS" = 5
unit check-leak STUB_VISIBLE_WITHOUT_CONTEXT=2 -- check
assert "check exits 5 when rows are visible with no tenant context" test "$STATUS" = 5
assert "check names the no context probe" grep -qx 'FAIL no-context' "$WORK/check-leak.out"
unit check-cross STUB_VISIBLE_OF_OTHER_TENANT=1 -- check
assert "check exits 5 when tenant A can read a row of tenant B" test "$STATUS" = 5
assert "check names the tenant pair probe" grep -qx 'FAIL tenant-pair' "$WORK/check-cross.out"
unit check-one-tenant STUB_ONE_TENANT=1 -- check
assert "check with one tenant exits 0" test "$STATUS" = 0
assert "check with one tenant skips the pair probe and still runs the no context probe" test \
    "$(tail -n 2 "$WORK/check-one-tenant.out" | tr '\n' '|')" = "PASS no-context|SKIPPED tenant-pair|"
: > "$STUB_LOG"
unit check-signature -- check
refute "the signed tenant context never reaches a docker argument" grep -qE 'tenant\|default\||0{64}' "$STUB_LOG"
run check-unknown -- check --project dokene-unknown-restore
assert "check of a project with no restore state and no env file exits 2" test "$STATUS" = 2
run check-no-secrets -- check --project dokene-unknown-restore --env-file "$UNIT_STATE/restore.env"
assert "check with --env-file and no --secrets-dir exits 2" test "$STATUS" = 2
: > "$STUB_LOG"
run check-caller -- check --project dokene-live --env-file "$UNIT_STATE/restore.env" --secrets-dir "$UNIT_STATE/secrets"
assert "check with the caller's env file exits 0" test "$STATUS" = 0
assert "check with the caller's env file uses it, and compose.yaml alone" test \
    "$(grep -c ' compose ' "$STUB_LOG")" = "$(grep -c " compose -p dokene-live --env-file $UNIT_STATE/restore.env -f $ROOT_DIR/compose.yaml [a-z]" "$STUB_LOG")"

mkdir "$WORK/reconcile-out"; chmod 700 "$WORK/reconcile-out"
unit reconcile -- reconcile --out "$WORK/reconcile-out"
assert "reconcile exits 10 when items remain" test "$STATUS" = 10
assert "reconcile prints one line per tenant and category, zeros included" test "$(wc -l < "$WORK/reconcile.out" | tr -d ' ')" = 8
assert "reconcile writes the id file to --out with mode 600" mode_is 600 "$WORK/reconcile-out/reconcile-ids.json"
assert "reconcile reads inside a read only transaction" grep -q 'BEGIN READ ONLY' "$LIB"
unit reconcile-clean STUB_NOTHING_IN_FLIGHT=1 -- reconcile
assert "reconcile exits 0 when nothing remains" test "$STATUS" = 0
assert "reconcile still prints the zero counts" test "$(tr '\n' '|' < "$WORK/reconcile-clean.out")" = \
    "a0000000-0000-4000-8000-000000000001 R1 0|a0000000-0000-4000-8000-000000000001 R2 0|a0000000-0000-4000-8000-000000000001 R3 0|a0000000-0000-4000-8000-000000000001 R4 0|"
chmod 755 "$WORK/reconcile-out"
unit reconcile-open-out -- reconcile --out "$WORK/reconcile-out"
assert "reconcile into a directory others can open exits 2" test "$STATUS" = 2
unit check-out -- check --out "$WORK/reconcile-out"
assert "check does not take --out" test "$STATUS" = 2

# --- promote (AC-23); the unit project holds a passed isolated restore of $ID at this point
P_OUT="$WORK/promote-out"
promote() { local name="$1"; shift; run "$name" DOKENE_BACKUP_DIR="$B" DOKENE_RESTORE_PROJECT="$UNIT_PROJECT" "$@"; }
P_ARGS=(--backup "$ID" --identity "$WORK/key1.txt" --project "$PROMOTE_PROJECT" --env-file "$UNIT_STATE/restore.env" --secrets-dir "$UNIT_STATE/secrets" --out "$P_OUT")
for missing in --backup --identity --project --env-file --secrets-dir --out; do
    args=(); skip=""
    for arg in "${P_ARGS[@]}"; do
        if [ -n "$skip" ]; then skip=""; continue; fi
        if [ "$arg" = "$missing" ]; then skip=1; continue; fi
        args+=("$arg")
    done
    : > "$STUB_LOG"
    promote promote-missing -- promote "${args[@]}"
    assert "promote without $missing exits 2" test "$STATUS" = 2
    refute "promote without $missing asks Docker nothing" grep -q . "$STUB_LOG"
done
assert "no refused promote created --out" absent "$P_OUT"
promote promote-bad-compose -- promote "${P_ARGS[@]}" --compose-file "$WORK/nope.yaml"
assert "promote with a compose file that cannot be read exits 2" test "$STATUS" = 2
cp "$UNIT_STATE/restore-result.json" "$WORK/proof.json"
replace_proof() { ( umask 077; jq "$1" "$WORK/proof.json" > "$UNIT_STATE/restore-result.json.new" ) && mv "$UNIT_STATE/restore-result.json.new" "$UNIT_STATE/restore-result.json"; }
: > "$STUB_LOG"
replace_proof '.steps |= .[0:4]'
promote promote-four-steps -- promote "${P_ARGS[@]}"
assert "promote with a four step result of the isolated restore exits 2" test "$STATUS" = 2
replace_proof '.status = "FAILED"'
promote promote-failed-proof -- promote "${P_ARGS[@]}"
assert "promote with a FAILED isolated restore exits 2" test "$STATUS" = 2
replace_proof '.backupId = "19700101T000000Z-0000000"'
promote promote-other-backup -- promote "${P_ARGS[@]}"
assert "promote with an isolated restore of another backup exits 2" test "$STATUS" = 2
replace_proof '(.steps[] | select(.name == "isolation") | .result) = "SKIPPED"'
promote promote-skipped-step -- promote "${P_ARGS[@]}"
assert "promote with a step that did not pass exits 2" test "$STATUS" = 2
refute "a promote refused for its proof asks Docker nothing" grep -q . "$STUB_LOG"
assert "a promote refused for its proof takes no lock" absent "$ROOT_DIR/.restore/$PROMOTE_PROJECT.lock"
replace_proof '.archiveSha256 = ("0" * 64)'
: > "$STUB_LOG"
promote promote-swapped -- promote "${P_ARGS[@]}"
assert "promote of an archive the isolated restore did not validate exits 2" test "$STATUS" = 2
refute "promote of a swapped archive creates no target" grep -q ' up ' "$STUB_LOG"
replace_proof '.'
: > "$STUB_LOG"
promote promote-volume STUB_VOLUME="${PROMOTE_PROJECT}_dokene-postgres" -- promote "${P_ARGS[@]}"
assert "promote into a project that has a database volume exits 4" test "$STATUS" = 4
promote promote-containers STUB_CONTAINERS=1 -- promote "${P_ARGS[@]}"
assert "promote into a project that has a container exits 4" test "$STATUS" = 4
refute "a promote refused for its target starts nothing" grep -q ' up ' "$STUB_LOG"
mkdir -p "$ROOT_DIR/.restore/$PROMOTE_PROJECT.lock"
promote promote-busy -- promote "${P_ARGS[@]}"
assert "promote exits 1 while another run holds the project" test "$STATUS" = 1
rmdir "$ROOT_DIR/.restore/$PROMOTE_PROJECT.lock"
mkdir "$WORK/open-out"; chmod 755 "$WORK/open-out"
promote promote-open-out -- promote --backup "$ID" --identity "$WORK/key1.txt" --project "$PROMOTE_PROJECT" \
    --env-file "$UNIT_STATE/restore.env" --secrets-dir "$UNIT_STATE/secrets" --out "$WORK/open-out"
assert "promote with an --out others can open exits 2" test "$STATUS" = 2
# The state directory of the isolated project holds the proof under the name promote writes its own result to.
promote promote-out-is-proof -- promote --backup "$ID" --identity "$WORK/key1.txt" --project "$PROMOTE_PROJECT" \
    --env-file "$UNIT_STATE/restore.env" --secrets-dir "$UNIT_STATE/secrets" --out "$UNIT_STATE/../$UNIT_PROJECT"
assert "promote with the isolated project's state directory as --out exits 2" test "$STATUS" = 2
assert "the refusal says --out would replace the isolated result" grep -q 'would replace the result of the isolated restore' "$WORK/promote-out-is-proof.err"
assert "the refused promote leaves the isolated result as it was" cmp -s "$WORK/proof.json" "$UNIT_STATE/restore-result.json"

: > "$STUB_LOG"
promote promote-ok -- promote "${P_ARGS[@]}"
assert "promote of a backup with a passed isolated restore exits 0" test "$STATUS" = 0
assert "promote names its steps as promote steps" grep -qx 'promote: validate' "$WORK/promote-ok.err"
refute "promote names no step as a restore step" grep -q '^restore: ' "$WORK/promote-ok.err"
assert "promote creates --out with mode 700 and writes the result and the reconcile ids with mode 600" test \
    "$(mode_of "$P_OUT") $(mode_of "$P_OUT/restore-result.json") $(mode_of "$P_OUT/reconcile-ids.json")" = "700 600 600"
assert "promote records every step but the backend" test \
    "$(jq -r '.status + " " + .project + " " + ([.steps[].name] | join(" "))' "$P_OUT/restore-result.json")" = \
    "PASSED $PROMOTE_PROJECT validate create-target pg-restore compare migrate invariants isolation reconcile"
assert "promote prints the compose files it uses" grep -qxF "compose files: $ROOT_DIR/compose.yaml" "$WORK/promote-ok.out"
refute "promote never starts the backend, the bridge or keycloak" grep -qE ' up .*(backend|oidc-bridge|keycloak)' "$STUB_LOG"
refute "promote never removes a container, a network or a volume" grep -qE ' (down|rm|kill|stop)( |$)|volume rm|network rm' "$STUB_LOG"
refute "promote without --compose-file does not use the restore override" grep -qF "$OVERRIDE" "$STUB_LOG"
assert "every compose call of promote uses the caller's env file" test \
    "$(grep -c ' compose ' "$STUB_LOG")" = "$(grep -c " compose -p $PROMOTE_PROJECT --env-file $UNIT_STATE/restore.env -f $ROOT_DIR/compose.yaml [a-z]" "$STUB_LOG")"
assert "promote writes no state under .restore for its target" absent "$ROOT_DIR/.restore/$PROMOTE_PROJECT"
assert "a promote that ended releases the project" absent "$ROOT_DIR/.restore/$PROMOTE_PROJECT.lock"
# The proof is read once: a result rewritten after promote accepted it is not read again for the checksums.
( umask 077; jq '.status = "FAILED" | .archiveSha256 = ("0" * 64)' "$WORK/proof.json" > "$UNIT_STATE/restore-result.json.swap" )
promote promote-proof-rewritten STUB_PROOF_SWAP="$UNIT_STATE/restore-result.json.swap:$UNIT_STATE/restore-result.json" -- promote \
    --backup "$ID" --identity "$WORK/key1.txt" --project "$PROMOTE_PROJECT" --env-file "$UNIT_STATE/restore.env" \
    --secrets-dir "$UNIT_STATE/secrets" --out "$WORK/promote-out-rewritten"
assert "the isolated result was rewritten while promote ran" test "$(jq -r .status "$UNIT_STATE/restore-result.json")" = FAILED
assert "promote judges the proof it accepted, not a result rewritten under it" test "$STATUS" = 0
replace_proof '.'
: > "$STUB_LOG"
promote promote-override -- promote --backup "$ID" --identity "$WORK/key1.txt" --project "$PROMOTE_PROJECT" \
    --env-file "$UNIT_STATE/restore.env" --secrets-dir "$UNIT_STATE/secrets" --out "$WORK/promote-out-2" \
    --compose-file "$OVERRIDE" --compose-file "$WORKFLOW"
assert "promote with two compose files exits 0" test "$STATUS" = 0
assert "promote uses the compose files in the order given, after compose.yaml" grep -q \
    " -f $ROOT_DIR/compose.yaml -f $OVERRIDE -f $WORKFLOW up -d --wait postgres\$" "$STUB_LOG"

NO_MARKER="19700101T000001Z-$SHORT"
cp "$B/dokene-$ID.tar.age" "$B/dokene-$NO_MARKER.tar.age"
jq --arg id "$NO_MARKER" '.backupId = $id' "$SIDECAR" > "$B/dokene-$NO_MARKER.manifest.json"
: > "$STUB_LOG"
unit_restore restore-no-marker -- restore --backup "$NO_MARKER" --identity "$WORK/key1.txt"
assert "restore of a backup without its .ok marker exits 3" test "$STATUS" = 3
assert "restore of a backup without its .ok marker records FAILED at validate" result_is FAILED validate
refute "restore of a backup without its .ok marker starts nothing" grep -q 'compose' "$STUB_LOG"

SWAPPED="19700101T000002Z-$SHORT"
cp "$B/dokene-$ID.tar.age" "$B/dokene-$SWAPPED.tar.age"
jq --arg id "$SWAPPED" '.backupId = $id' "$SIDECAR" > "$B/dokene-$SWAPPED.manifest.json"
: > "$B/dokene-$SWAPPED.ok"
: > "$STUB_LOG"
unit_restore restore-swapped -- restore --backup "$SWAPPED" --identity "$WORK/key1.txt"
assert "restore of an archive sealed under another backup id exits 3" test "$STATUS" = 3
assert "the refusal says the archive belongs to another backup id" grep -q 'sealed under another backup id' "$WORK/restore-swapped.err"
refute "restore of an archive sealed under another backup id starts nothing" grep -q 'compose' "$STUB_LOG"

NO_COUNTS="19700101T000003Z-$SHORT"
forge "$NO_COUNTS" '.backupId = $id | .tableRowCounts = {}'
unit_restore restore-no-counts -- restore --backup "$NO_COUNTS" --identity "$WORK/key1.txt"
assert "restore of a sealed manifest without table counts exits 3" test "$STATUS" = 3

FEWER_TABLES="19700101T000004Z-$SHORT"
forge "$FEWER_TABLES" '.backupId = $id | del(.tableRowCounts["dokene.tenants"])'
unit_restore restore-fewer-tables -- restore --backup "$FEWER_TABLES" --identity "$WORK/key1.txt"
assert "restore exits 5 when the target holds a table the sealed manifest lacks" test "$STATUS" = 5
assert "the error names the table the sealed manifest lacks" grep -qx 'dokene\.tenants: sealed no such table, restored 2' "$WORK/restore-fewer-tables.err"

age-keygen -o "$WORK/stranger.txt" 2>/dev/null
unit_restore restore-stranger -- restore --backup "$ID" --identity "$WORK/stranger.txt"
assert "restore with a key that is not a recipient exits 3" test "$STATUS" = 3
assert "restore with a key that is not a recipient shows the reason age gives" grep -q 'no identity matched' "$WORK/restore-stranger.err"

# --- the validation order (AC-10, AC-11): each case fails at its own step, before any target exists
validation_refused() { # NAME MESSAGE
    assert "$1: restore exits 3" test "$STATUS" = 3
    assert "$1: the reason is given" grep -q "$2" "$WORK/$1.err"
    assert "$1: the result is FAILED at validate" result_is FAILED validate
    refute "$1: no target is created" grep -q ' up ' "$STUB_LOG"
}
BAD_SUM="19700101T000010Z-$SHORT"
forge "$BAD_SUM" '.backupId = $id'
jq '.archiveSha256 = ("0" * 64)' "$B/dokene-$BAD_SUM.manifest.json" > "$WORK/sidecar.tmp" && mv "$WORK/sidecar.tmp" "$B/dokene-$BAD_SUM.manifest.json"
: > "$STUB_LOG"
unit_restore restore-bad-sum -- restore --backup "$BAD_SUM" --identity "$WORK/key1.txt"
validation_refused restore-bad-sum 'does not match the checksum in its sidecar'
refute "restore-bad-sum: a wrong archive checksum is caught before decryption" grep -q 'validate: PASS decrypt' "$WORK/restore-bad-sum.err"

OTHER_SHA="19700101T000011Z-$SHORT"
forge "$OTHER_SHA" '.backupId = $id | .gitSha = ("f" * 40)'
: > "$STUB_LOG"
unit_restore restore-other-sha -- restore --backup "$OTHER_SHA" --identity "$WORK/key1.txt"
validation_refused restore-other-sha 'sealed commit or migration version .* differs from its sidecar'

OTHER_VERSION="19700101T000012Z-$SHORT"
forge "$OTHER_VERSION" '.backupId = $id | .flywayVersion = 53'
: > "$STUB_LOG"
unit_restore restore-other-version -- restore --backup "$OTHER_VERSION" --identity "$WORK/key1.txt"
validation_refused restore-other-version 'sealed commit or migration version .* differs from its sidecar'

BAD_DUMP="19700101T000013Z-$SHORT"
forge "$BAD_DUMP" '.backupId = $id | .dumpSha256 = ("0" * 64)'
: > "$STUB_LOG"
unit_restore restore-bad-dump -- restore --backup "$BAD_DUMP" --identity "$WORK/key1.txt"
validation_refused restore-bad-dump 'does not match the checksum in its sealed manifest'
refute "restore-bad-dump: a wrong dump checksum is caught before the dump is listed" grep -q 'pg_restore --list' "$STUB_LOG"

: > "$STUB_LOG"
unit_restore restore-bad-list STUB_FAIL_LIST=1 -- restore --backup "$ID" --identity "$WORK/key1.txt"
validation_refused restore-bad-list 'pg_restore cannot read the dump'

CODE_VERSION="$(ls "$ROOT_DIR/backend/src/main/resources/db/migration" | sed -n 's/^V\([0-9][0-9]*\)__.*/\1/p' | sort -n | tail -n 1)"
NEWER="19700101T000014Z-$SHORT"
forge "$NEWER" ".backupId = \$id | .flywayVersion = $((CODE_VERSION + 1))"
jq ".flywayVersion = $((CODE_VERSION + 1))" "$B/dokene-$NEWER.manifest.json" > "$WORK/sidecar.tmp" && mv "$WORK/sidecar.tmp" "$B/dokene-$NEWER.manifest.json"
: > "$STUB_LOG"
unit_restore restore-newer -- restore --backup "$NEWER" --identity "$WORK/key1.txt"
validation_refused restore-newer "is at migration version $((CODE_VERSION + 1)), newer than version $CODE_VERSION of this checkout"
FRACTION="19700101T000041Z-$SHORT"
forge "$FRACTION" '.backupId = $id | .flywayVersion = 53.5'
jq '.flywayVersion = 53.5' "$B/dokene-$FRACTION.manifest.json" > "$WORK/sidecar.tmp" && mv "$WORK/sidecar.tmp" "$B/dokene-$FRACTION.manifest.json"
: > "$STUB_LOG"
unit_restore restore-fraction -- restore --backup "$FRACTION" --identity "$WORK/key1.txt"
validation_refused restore-fraction 'migration version 53.5 of backup .* is not a whole number'
refute "restore-fraction: a version that is not a whole number is not called newer" grep -q 'newer than' "$WORK/restore-fraction.err"
OLDER="19700101T000015Z-$SHORT"
forge "$OLDER" '.backupId = $id | .flywayVersion = 1'
jq '.flywayVersion = 1' "$B/dokene-$OLDER.manifest.json" > "$WORK/sidecar.tmp" && mv "$WORK/sidecar.tmp" "$B/dokene-$OLDER.manifest.json"
unit_restore restore-older -- restore --backup "$OLDER" --identity "$WORK/key1.txt"
assert "a backup at an older migration version restores" test "$STATUS" = 0

# --- phase 1 (AC-14): the restored row level security state and grants must be what the backup sealed
OTHER_RLS="19700101T000016Z-$SHORT"
forge "$OTHER_RLS" '.backupId = $id | .rlsTables[0].forced = false'
: > "$STUB_LOG"
unit_restore restore-other-rls -- restore --backup "$OTHER_RLS" --identity "$WORK/key1.txt"
assert "restore exits 5 when the restored row level security state differs from the sealed one" test "$STATUS" = 5
assert "the difference names the table" grep -q '^dokene.customers: row level security differs' "$WORK/restore-other-rls.err"
assert "a row level security difference is recorded as FAILED at compare" result_is FAILED compare
refute "a row level security difference stops the restore before the migrate job" grep -q 'migrate' "$STUB_LOG"
OTHER_GRANTS="19700101T000017Z-$SHORT"
forge "$OTHER_GRANTS" '.backupId = $id | .runtimeGrants += [{"kind": "table", "object": "dokene.tenants", "column": null, "privilege": "DELETE"}]'
unit_restore restore-other-grants -- restore --backup "$OTHER_GRANTS" --identity "$WORK/key1.txt"
assert "restore exits 5 when a sealed grant of the runtime role was not restored" test "$STATUS" = 5
assert "the difference names the grant" grep -q '^sealed but not restored: table dokene.tenants  DELETE' "$WORK/restore-other-grants.err"

# --- the later steps: each failure has its exit code and stops the restore there
: > "$STUB_LOG"
unit_restore restore-migrate-failed STUB_MIGRATE_EXIT=1 -- restore --backup "$ID" --identity "$WORK/key1.txt"
assert "restore exits 6 when the migrate job fails" test "$STATUS" = 6
assert "a failed migrate job is recorded as FAILED at migrate" result_is FAILED migrate
refute "a failed migrate job starts no backend" grep -qE 'oidc-bridge|--no-deps backend' "$STUB_LOG"
: > "$STUB_LOG"
unit_restore restore-unshielded STUB_UNSHIELDED=1 -- restore --backup "$ID" --identity "$WORK/key1.txt"
assert "restore exits 5 when a catalog invariant fails after the migrate job" test "$STATUS" = 5
assert "a failed invariant is recorded as FAILED at invariants" result_is FAILED invariants
refute "a failed invariant starts no backend" grep -qE 'oidc-bridge|--no-deps backend' "$STUB_LOG"
: > "$STUB_LOG"
unit_restore restore-leak STUB_VISIBLE_OF_OTHER_TENANT=1 -- restore --backup "$ID" --identity "$WORK/key1.txt"
assert "restore exits 5 when a tenant isolation probe fails" test "$STATUS" = 5
assert "a failed probe is recorded as FAILED at isolation" result_is FAILED isolation
refute "a failed probe starts no backend" grep -qE 'oidc-bridge|--no-deps backend' "$STUB_LOG"
assert "a failed probe writes no reconcile report" absent "$UNIT_STATE/reconcile-ids.json"
unit_restore restore-backend-down STUB_BACKEND_DOWN=1 -- restore --backup "$ID" --identity "$WORK/key1.txt"
assert "restore exits 6 when the backend does not become healthy" test "$STATUS" = 6
assert "a backend that is not healthy is recorded as FAILED at backend" result_is FAILED backend
assert "the reconcile report was written before the backend was started" test -f "$UNIT_STATE/reconcile-ids.json"
unit_restore restore-clean STUB_NOTHING_IN_FLIGHT=1 -- restore --backup "$ID" --identity "$WORK/key1.txt"
assert "restore with nothing in flight exits 0 and records reconcile as PASS" jq -e \
    '.status == "PASSED" and (.steps[] | select(.name == "reconcile") | .result) == "PASS"' "$UNIT_STATE/restore-result.json" > /dev/null

unit_restore restore-failed STUB_FAIL_RESTORE=1 -- restore --backup "$ID" --identity "$WORK/key1.txt"
assert "restore exits 6 when pg_restore fails" test "$STATUS" = 6
refute "a failed pg_restore prints no row content" grep -q 'Synthetic Row Content' "$WORK/restore-failed.err" "$WORK/restore-failed.out"
assert "a failed pg_restore keeps its messages in a file of the restore state" grep -q 'Synthetic Row Content' "$UNIT_STATE/pg-restore.err"
assert "the pg_restore messages file has mode 600" mode_is 600 "$UNIT_STATE/pg-restore.err"
assert "the error names the pg_restore messages file" grep -qF "$UNIT_STATE/pg-restore.err" "$WORK/restore-failed.err"

: > "$STUB_LOG"
unit_restore restore-down STUB_POSTGRES_DOWN=1 -- restore --backup "$ID" --identity "$WORK/key1.txt"
assert "restore exits 6 when the postgres container is not running" test "$STATUS" = 6
assert "restore records FAILED at create-target when the postgres container is not running" result_is FAILED create-target
assert "restore stops waiting once the postgres container is gone" test "$(grep -c 'pg_isready' "$STUB_LOG")" = 1
refute "no restore output printed a private key" grep -qs 'AGE-SECRET-KEY' "$WORK"/restore-*.out "$WORK"/restore-*.err

# ==============================================================================
# Added by /test for slice B (issue 517). Each case names the acceptance criterion it covers.
# ==============================================================================

# --- library helpers, called directly (the security sensitive ones)
lib() { ( BR_ROOT_DIR="$ROOT_DIR"; . "$LIB"; "$@" ); }
for name in dokene-restore a_b-restore 9x-restore; do
    assert "AC-7: $name is accepted as a restore project name" lib br_valid_restore_project "$name"
done
for name in '' -restore Dokene-restore dokene-restore-x dokene dokene_restore 'x;y-restore' 'x y-restore' '../x-restore'; do
    refute "AC-7: '$name' is refused as a restore project name" lib br_valid_restore_project "$name"
done
mkdir "$WORK/private-700" "$WORK/private-750" "$WORK/private-701"
chmod 700 "$WORK/private-700"; chmod 750 "$WORK/private-750"; chmod 701 "$WORK/private-701"
assert "AC-1: a mode 700 directory of the caller is private" lib br_private_dir "$WORK/private-700"
refute "AC-1: a directory the group can read is not private" lib br_private_dir "$WORK/private-750"
refute "AC-1: a directory others can enter is not private" lib br_private_dir "$WORK/private-701"
refute "AC-1: a file is not a private directory" lib br_private_dir "$WORK/key1.txt"
refute "AC-1: a path that does not exist is not a private directory" lib br_private_dir "$WORK/nope"
# A link planted where a private file is about to be written must not send the content to the link's target.
printf 'untouched\n' > "$WORK/link-target"; ln -s "$WORK/link-target" "$WORK/link"
printf 'secret\n' | lib br_write_private "$WORK/link" 600
assert "AC-1: a private write replaces a planted link, it does not write through it" test \
    "$(cat "$WORK/link-target") $(cat "$WORK/link")" = "untouched secret"
refute "AC-1: the privately written file is no longer a link" test -L "$WORK/link"
assert "AC-1: the privately written file has the mode asked for" mode_is 600 "$WORK/link"

# --- option parsing: a missing value and an unknown option are usage errors that reach nothing
: > "$STUB_LOG"
for case in "backup --project" "verify --identity" "restore --backup" "promote --out" "check --env-file" \
            "reconcile --out" "teardown --project" "rehearse --customers" "rehearse --max-restore-seconds" \
            "verify --frobnicate" "restore --frobnicate" "promote --frobnicate" "reconcile --frobnicate" \
            "teardown --frobnicate" "rehearse --frobnicate" "rehearse --customers 0" "rehearse --customers many" \
            "rehearse --max-restore-seconds 0"; do
    # shellcheck disable=SC2086 # the case is split into arguments on purpose
    run usage-case -- $case
    assert "'$case' exits 2" test "$STATUS" = 2
done
refute "no usage error reached docker" grep -q . "$STUB_LOG"
run no-subcommand --
assert "no subcommand prints the help and exits 0" test "$STATUS:$(grep -c 'backup-restore.sh rehearse' "$WORK/no-subcommand.out")" = "0:1"

# --- backup: where the project name goes, and catalog answers that must stop it
: > "$STUB_LOG"
run backup-project DOKENE_BACKUP_DIR="$WORK/backups-project" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/recipients.txt" -- backup --project dokene-other
assert "AC-2: backup --project exits 0" test "$STATUS" = 0
assert "AC-2: backup --project reads that compose project, and no other" test \
    "$(grep -c 'compose ' "$STUB_LOG")" = "$(grep -c '^compose -p dokene-other exec -T postgres ' "$STUB_LOG")"
: > "$STUB_LOG"
run backup-default DOKENE_BACKUP_DIR="$WORK/backups-default" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/recipients.txt" -- backup
assert "AC-2: backup without --project names no compose project" test \
    "$(grep -c 'compose ' "$STUB_LOG")" = "$(grep -c '^compose exec -T postgres ' "$STUB_LOG")"
printf '%s\n%s' "$(sed -n 1p "$WORK/recipients.txt")" "$(sed -n 2p "$WORK/recipients.txt")" > "$WORK/no-newline-recipients.txt"
run no-newline DOKENE_BACKUP_DIR="$WORK/backups-no-newline" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/no-newline-recipients.txt" -- backup
assert "AC-3: a last recipient line without a newline is still counted" test \
    "$STATUS:$(jq -r .recipientCount "$WORK/backups-no-newline/dokene-$(cat "$WORK/no-newline.out").manifest.json" 2>/dev/null)" = "0:2"
run no-migration DOKENE_BACKUP_DIR="$WORK/backups-no-migration" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/recipients.txt" STUB_FLYWAY_VERSION=0 -- backup
assert "AC-4: a database with no successful migration exits 1" test "$STATUS" = 1
assert "AC-4: the failure says there is no migration to record" grep -q 'no successful migration' "$WORK/no-migration.err"
assert "AC-4: a database with no successful migration leaves no file and no directory" absent "$WORK/backups-no-migration"
run empty-dump DOKENE_BACKUP_DIR="$WORK/backups-empty-dump" DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/recipients.txt" STUB_EMPTY_DUMP=1 -- backup
assert "AC-1: an empty dump exits 1" test "$STATUS" = 1
assert "AC-1: an empty dump leaves no file and no directory" absent "$WORK/backups-empty-dump"
assert "AC-1: an empty dump prints no backup id" test ! -s "$WORK/empty-dump.out"

# --- backup interrupted while the plain dump is about to be written: nothing is left behind
mkfifo "$WORK/hold"
exec 9<> "$WORK/hold" # held open, so the script's own open of the FIFO does not wait for a writer
mkdir -p "$WORK/tmp-interrupted"
env -u DOKENE_BACKUP_MIN_RECIPIENTS -u DOKENE_BACKUP_RETENTION_COUNT -u DOKENE_BACKUP_QUERY_TIMEOUT_SECONDS \
    PATH="$STUB:$PATH" TMPDIR="$WORK/tmp-interrupted" DOKENE_BACKUP_DIR="$WORK/backups-interrupted" \
    DOKENE_BACKUP_RECIPIENTS_FILE="$WORK/recipients.txt" DOKENE_BACKUP_TEST_HOLD_FIFO="$WORK/hold" \
    "$SCRIPT" backup > "$WORK/interrupted.out" 2> "$WORK/interrupted.err" &
INTERRUPTED_PID=$!
for _ in $(seq 1 100); do
    grep -q 'holding before pg_dump' "$WORK/interrupted.err" 2>/dev/null && break
    sleep 0.1
done
assert "the backup reached the hold before pg_dump" grep -q 'holding before pg_dump' "$WORK/interrupted.err"
kill -TERM "$INTERRUPTED_PID" 2>/dev/null
wait "$INTERRUPTED_PID" 2>/dev/null; STATUS=$?
exec 9>&-
assert "AC-1: a backup ended by TERM exits 143" test "$STATUS" = 143
assert "AC-1: an interrupted backup removes its private temporary directory" empty_dir "$WORK/tmp-interrupted"
assert "AC-1: an interrupted backup leaves no file and no directory" absent "$WORK/backups-interrupted"
assert "AC-1: an interrupted backup prints no backup id" test ! -s "$WORK/interrupted.out"

# --- verify: which backup it picks, and what it refuses (AC-10)
NEWER_NO_MARKER="29990101T000000Z-$SHORT"
cp "$B/dokene-$ID.tar.age" "$B/dokene-$NEWER_NO_MARKER.tar.age"; cp "$SIDECAR" "$B/dokene-$NEWER_NO_MARKER.manifest.json"
: > "$B/dokene-zzzz.ok"
run verify-newest DOKENE_BACKUP_DIR="$B" -- verify --identity "$WORK/key1.txt"
assert "AC-10: verify without --backup exits 0" test "$STATUS" = 0
assert "AC-10: verify without --backup picks the newest complete backup, not a newer set without its marker" test \
    "$(sed -n 1p "$WORK/verify-newest.out")" = "backup $ID"
rm -f -- "$B/dokene-$NEWER_NO_MARKER.tar.age" "$B/dokene-$NEWER_NO_MARKER.manifest.json" "$B/dokene-zzzz.ok"
run verify-no-dir DOKENE_BACKUP_DIR="$WORK/nope" -- verify --identity "$WORK/key1.txt"
assert "AC-10: verify with a backup directory that does not exist exits 2" test "$STATUS" = 2
refute "AC-10: verify does not create the backup directory" test -e "$WORK/nope"
run verify-open-dir DOKENE_BACKUP_DIR="$WORK/open-backups" -- verify --identity "$WORK/key1.txt"
assert "AC-10: verify of a directory others can open exits 2" test "$STATUS" = 2
run verify-bad-id DOKENE_BACKUP_DIR="$B" -- verify --backup "../$ID" --identity "$WORK/key1.txt"
assert "AC-10: verify with a malformed backup id exits 2" test "$STATUS" = 2
run verify-missing-identity DOKENE_BACKUP_DIR="$B" -- verify --backup "$ID" --identity "$WORK/nope.txt"
assert "AC-10: verify with a missing identity file exits 2" test "$STATUS" = 2
: > "$STUB_LOG"
run verify-bad-sum DOKENE_BACKUP_DIR="$B" -- verify --backup "$BAD_SUM" --identity "$WORK/key1.txt"
assert "AC-10: verify of an archive with a wrong checksum exits 3 at that step" test \
    "$STATUS:$(tail -n 1 "$WORK/verify-bad-sum.out")" = "3:FAIL archive-checksum"
assert "AC-10: a failed verify leaves nothing under .restore for the target and takes no lock" test \
    ! -e "$UNIT_LOCK" -a "$(find "$UNIT_STATE" -newer "$WORK/verify-bad-sum.out" 2>/dev/null | wc -l | tr -d ' ')" = 0
refute "AC-10: no verify output printed a private key" grep -qs 'AGE-SECRET-KEY' "$WORK"/verify*.out "$WORK"/verify*.err

# --- compare (AC-8, AC-12, AC-14): a count that differs, and a grant the backup never sealed
WRONG_COUNT="19700101T000020Z-$SHORT"
forge "$WRONG_COUNT" '.backupId = $id | .tableRowCounts["dokene.customers"] = 7'
: > "$STUB_LOG"
unit_restore restore-wrong-count -- restore --backup "$WRONG_COUNT" --identity "$WORK/key1.txt"
assert "AC-8: restore exits 5 when a restored row count differs from the sealed one" test "$STATUS" = 5
assert "AC-8: the error names the table and both counts" grep -qx 'dokene\.customers: sealed 7, restored 6' "$WORK/restore-wrong-count.err"
assert "AC-12: a row count difference is recorded as FAILED at compare" result_is FAILED compare
refute "AC-12: a row count difference stops the restore before the migrate job and the backend" grep -qE 'migrate|backend' "$STUB_LOG"
refute "AC-12: a row count difference removes nothing, so the target can be inspected" grep -qE ' down( |$)|volume rm' "$STUB_LOG"
EXTRA_GRANT="19700101T000021Z-$SHORT"
forge "$EXTRA_GRANT" '.backupId = $id | .runtimeGrants = []'
unit_restore restore-extra-grant -- restore --backup "$EXTRA_GRANT" --identity "$WORK/key1.txt"
assert "AC-14: restore exits 5 when the runtime role holds a grant the backup did not seal" test "$STATUS" = 5
assert "AC-14: the difference names the grant that was not sealed" grep -q '^restored but not sealed: table dokene.customers  SELECT' "$WORK/restore-extra-grant.err"
NO_RLS="19700101T000022Z-$SHORT"
forge "$NO_RLS" '.backupId = $id | .rlsTables = []'
unit_restore restore-no-rls -- restore --backup "$NO_RLS" --identity "$WORK/key1.txt"
assert "AC-14: restore exits 5 when a restored table has row level security the backup did not seal" test "$STATUS" = 5
assert "AC-14: the difference says the sealed side had none" grep -q '^dokene.customers: row level security differs, sealed "none"' "$WORK/restore-no-rls.err"

# --- invariants and probes (AC-14, AC-15): answers that must not pass
unit_restore restore-ok-again -- restore --backup "$ID" --identity "$WORK/key1.txt"
assert "a restore after the failed ones passes again" test "$STATUS" = 0
unit check-no-function STUB_KEY_FUNCTION="0 0" -- check
assert "AC-14: check exits 5 when the signing key function does not exist" test \
    "$STATUS:$(grep -c '^FAIL signing-key-function$' "$WORK/check-no-function.out")" = "5:1"
unit check-other-key-id STUB_ACTIVE_KEYS="1 0" -- check
assert "AC-14: check exits 5 when the one ACTIVE key row carries another key id" test \
    "$STATUS:$(grep -c '^FAIL signing-key-row$' "$WORK/check-other-key-id.out")" = "5:1"
unit check-no-key STUB_ACTIVE_KEYS="0 0" -- check
assert "AC-14: check exits 5 when there is no ACTIVE key row" test "$STATUS" = 5
unit check-no-key-id STUB_NO_KEY_ID=1 -- check
assert "AC-15: check exits 5 when compose gives no key id" test "$STATUS" = 5
assert "AC-15: check without a key id runs no invariant and no probe" test "$(tr '\n' '|' < "$WORK/check-no-key-id.out")" = "SKIPPED row-counts|"
unit check-empty-probe STUB_EMPTY_PROBE_SET=1 -- check
assert "AC-15: check exits 5 when the probe set is empty, so nothing was proven" test \
    "$STATUS:$(grep -c '^FAIL no-context$' "$WORK/check-empty-probe.out")" = "5:1"
unit check-hidden STUB_VISIBLE_WITH_CONTEXT=2 -- check
assert "AC-15: check exits 5 when tenant A's context shows fewer rows than tenant A has" test \
    "$STATUS:$(grep -c '^FAIL tenant-pair$' "$WORK/check-hidden.out")" = "5:1"
assert "AC-15: the error names the table and both counts" grep -qx '  dokene\.customers: tenant A has 3 rows, its context shows 2' "$WORK/check-hidden.err"
# A signature that is not 64 hex characters is never placed inside a statement.
export STUB_STDIN_LOG="$WORK/psql-stdin.log"; : > "$STUB_STDIN_LOG"
unit check-bad-signature STUB_SIGNATURE="00'; SELECT pg_sleep(600); --" -- check
assert "AC-15: check exits 5 when the signed context is not well formed" test \
    "$STATUS:$(grep -c '^FAIL tenant-pair$' "$WORK/check-bad-signature.out")" = "5:1"
refute "AC-15: a signature that is not well formed never reaches a database session" grep -q 'pg_sleep' "$STUB_STDIN_LOG"
: > "$STUB_STDIN_LOG"
unit check-logged -- check
assert "AC-15: the tenant probes run inside a read only transaction" grep -qx 'BEGIN READ ONLY;' "$STUB_STDIN_LOG"
unset STUB_STDIN_LOG
refute "AC-15: no check output holds a signature or a signed payload" grep -qsE 'tenant\|default\||0{64}' "$WORK"/check*.out "$WORK"/check*.err

# --- reconcile (AC-17): a report that cannot be made is a failure, never "nothing remains"
unit reconcile-broken STUB_RECONCILE_BROKEN=1 -- reconcile --out "$WORK/reconcile-broken-out"
assert "AC-17: reconcile exits 1 when the report is not the expected JSON" test "$STATUS" = 1
assert "AC-17: a reconcile that failed prints no count" test ! -s "$WORK/reconcile-broken.out"
assert "AC-17: a reconcile that failed writes no id file" absent "$WORK/reconcile-broken-out/reconcile-ids.json"
unit reconcile-new-out -- reconcile --out "$WORK/reconcile-new-out"
assert "AC-17: reconcile creates --out with mode 700" test "$STATUS:$(mode_of "$WORK/reconcile-new-out")" = "10:700"
unit reconcile-default-out -- reconcile
assert "AC-17: reconcile without --out writes the id file into the project's restore state" test \
    "$STATUS:$(mode_of "$UNIT_STATE/reconcile-ids.json")" = "10:600"
refute "AC-17: no reconcile output names a category the spec does not have" grep -qsvE '^[0-9a-f-]{36} R[1-4] [0-9]+$' "$WORK"/reconcile*.out
: > "$STUB_LOG"
unit_restore restore-reconcile-broken STUB_RECONCILE_BROKEN=1 -- restore --backup "$ID" --identity "$WORK/key1.txt"
assert "AC-16: restore exits 1 when the reconcile report cannot be made" test "$STATUS" = 1
assert "AC-16: a reconcile report that cannot be made is recorded as FAILED at reconcile" result_is FAILED reconcile
refute "AC-16: no backend starts without a reconcile report" grep -qE 'oidc-bridge|--no-deps backend' "$STUB_LOG"
: > "$STUB_LOG"
unit_restore restore-no-key-id STUB_NO_KEY_ID=1 -- restore --backup "$ID" --identity "$WORK/key1.txt"
assert "AC-14: restore exits 5 when compose gives no key id" test "$STATUS" = 5
assert "AC-14: a missing key id is recorded as FAILED at invariants" result_is FAILED invariants
refute "AC-16: no backend starts when the key id is missing" grep -qE 'oidc-bridge|--no-deps backend' "$STUB_LOG"

# --- promote (AC-23): refusals the first block does not reach, and a failure part way
cp "$WORK/proof.json" "$UNIT_STATE/restore-result.json"
: > "$STUB_LOG"
run promote-no-proof DOKENE_BACKUP_DIR="$B" DOKENE_RESTORE_PROJECT=dokene-never-restore -- promote "${P_ARGS[@]}"
assert "AC-23: promote exits 2 when the isolated project holds no result" test "$STATUS" = 2
assert "AC-23: the refusal names the restore to run first" grep -q "run restore --backup $ID first" "$WORK/promote-no-proof.err"
run promote-bad-restore-project DOKENE_BACKUP_DIR="$B" DOKENE_RESTORE_PROJECT=dokene -- promote "${P_ARGS[@]}"
assert "AC-23: promote exits 2 when DOKENE_RESTORE_PROJECT does not end in -restore" test "$STATUS" = 2
promote promote-odd-project -- promote --backup "$ID" --identity "$WORK/key1.txt" --project 'Live;x' \
    --env-file "$UNIT_STATE/restore.env" --secrets-dir "$UNIT_STATE/secrets" --out "$P_OUT-odd"
assert "AC-23: promote exits 2 for a project name that is not a compose project name" test "$STATUS" = 2
promote promote-no-env -- promote --backup "$ID" --identity "$WORK/key1.txt" --project "$PROMOTE_PROJECT" \
    --env-file "$WORK/nope.env" --secrets-dir "$UNIT_STATE/secrets" --out "$P_OUT-odd"
assert "AC-23: promote exits 2 when the env file cannot be read" test "$STATUS" = 2
promote promote-no-secrets -- promote --backup "$ID" --identity "$WORK/key1.txt" --project "$PROMOTE_PROJECT" \
    --env-file "$UNIT_STATE/restore.env" --secrets-dir "$WORK/nope-secrets" --out "$P_OUT-odd"
assert "AC-23: promote exits 2 when the secrets directory cannot be read" test "$STATUS" = 2
replace_proof '.steps |= (.[0:2] + [.[3], .[2]] + .[4:])'
promote promote-reordered -- promote "${P_ARGS[@]}" --out "$P_OUT-odd"
assert "AC-23: promote exits 2 when the isolated result lists its steps in another order" test "$STATUS" = 2
replace_proof '.'
refute "AC-23: none of these refusals reached docker" grep -q . "$STUB_LOG"
assert "AC-23: none of these refusals created --out or took the lock" test \
    ! -e "$P_OUT-odd" -a ! -e "$ROOT_DIR/.restore/$PROMOTE_PROJECT.lock"
: > "$STUB_LOG"
promote promote-blind STUB_VOLUME_FAIL=1 -- promote "${P_ARGS[@]}" --out "$P_OUT-odd"
assert "AC-23: promote exits 1 when Docker cannot list the volumes" test "$STATUS" = 1
refute "AC-23: a promote that could not list the volumes creates no target" grep -q ' up ' "$STUB_LOG"
: > "$STUB_LOG"
promote promote-failed STUB_FAIL_RESTORE=1 -- promote "${P_ARGS[@]}" --out "$WORK/promote-out-failed"
assert "AC-23: promote exits 6 when pg_restore fails" test "$STATUS" = 6
assert "AC-23: a failed promote records FAILED at pg-restore in --out" jq -e \
    '.status == "FAILED" and .failedStep == "pg-restore"' "$WORK/promote-out-failed/restore-result.json" > /dev/null
assert "AC-13: a failed promote keeps the pg_restore messages in --out with mode 600" mode_is 600 "$WORK/promote-out-failed/pg-restore.err"
refute "AC-13: a failed promote prints no row content" grep -q 'Synthetic Row Content' "$WORK/promote-failed.err" "$WORK/promote-failed.out"
refute "AC-23: a failed promote removes nothing and starts no backend" grep -qE ' (down|rm|kill|stop)( |$)|volume rm|backend' "$STUB_LOG"
assert "AC-23: a failed promote leaves the isolated result as it was" cmp -s "$WORK/proof.json" "$UNIT_STATE/restore-result.json"
assert "AC-23: a failed promote releases the project" absent "$ROOT_DIR/.restore/$PROMOTE_PROJECT.lock"

# --- teardown waits for no one: it stops while a restore or promote holds the project (AC-7)
mkdir -p "$UNIT_LOCK"
: > "$STUB_LOG"
run teardown-busy -- teardown --project "$UNIT_PROJECT"
assert "teardown exits 1 while another run holds the project" test "$STATUS" = 1
refute "a teardown that found the project held asks Docker nothing" grep -q . "$STUB_LOG"
assert "a teardown that found the project held keeps the restore state" test -d "$UNIT_STATE"
assert "a teardown that found the project held leaves the other run's lock" test -d "$UNIT_LOCK"
rmdir "$UNIT_LOCK"

# --- teardown only removes a volume this script made
: > "$STUB_LOG"
run teardown-foreign STUB_VOLUME="${UNIT_PROJECT}_dokene-postgres" -- teardown --project "$UNIT_PROJECT"
assert "teardown of a volume without the restore label exits 2" test "$STATUS" = 2
refute "teardown of a volume without the restore label removes nothing" grep -q 'down' "$STUB_LOG"
assert "teardown of a volume without the restore label keeps the restore state" test -d "$UNIT_STATE"
: > "$STUB_LOG"
run teardown-blind STUB_VOLUME_FAIL=1 -- teardown --project "$UNIT_PROJECT"
assert "AC-7: teardown exits 1 when Docker cannot list the volumes" test "$STATUS" = 1
refute "AC-7: a teardown that could not list the volumes removes nothing" grep -q 'down' "$STUB_LOG"
assert "AC-7: a teardown that could not list the volumes keeps the restore state and releases the project" test \
    -d "$UNIT_STATE" -a ! -e "$UNIT_LOCK"
run teardown-own STUB_VOLUME="${UNIT_PROJECT}_dokene-postgres" STUB_LABELLED_VOLUME="${UNIT_PROJECT}_dokene-postgres" -- teardown --project "$UNIT_PROJECT"
assert "teardown of a volume with the restore label exits 0" test "$STATUS" = 0
assert "teardown of a volume with the restore label removes the project and its volume" grep -q -- "-p $UNIT_PROJECT .* down --volumes --remove-orphans\$" "$STUB_LOG"
assert "teardown removes the restore state" absent "$UNIT_STATE"
assert "a teardown that ended releases the project" absent "$UNIT_LOCK"
[ -n "$RESTORE_ROOT_EXISTED" ] || assert "teardown leaves no empty .restore directory" absent "$ROOT_DIR/.restore"
# What a killed restore leaves: containers and a network, but no volume and no state directory.
: > "$STUB_LOG"
run teardown-leftovers -- teardown --project "$UNIT_PROJECT"
assert "AC-7: teardown of a project with no volume and no restore state exits 0" test "$STATUS" = 0
assert "AC-7: it still removes the project's containers and network" grep -q -- "-p $UNIT_PROJECT .* down --volumes --remove-orphans\$" "$STUB_LOG"
assert "AC-7: it uses placeholder values from its private temporary directory, not from .restore" test \
    "$(grep -c -- "--env-file $WORK/tmp-teardown-leftovers/" "$STUB_LOG")" = 1
assert "AC-7: it leaves no restore state, no lock and no temporary file" test \
    ! -e "$UNIT_STATE" -a ! -e "$UNIT_LOCK" -a -z "$(ls -A "$WORK/tmp-teardown-leftovers")"

# --- teardown refusals
: > "$STUB_LOG"
run teardown-dev -- teardown --project dokene
assert "teardown of a project not ending in -restore exits 2" test "$STATUS" = 2
run teardown-env DOKENE_RESTORE_PROJECT=dokene -- teardown
assert "teardown with DOKENE_RESTORE_PROJECT not ending in -restore exits 2" test "$STATUS" = 2
run teardown-odd -- teardown --project 'x;y-restore'
assert "teardown of a project name with odd characters exits 2" test "$STATUS" = 2
refute "no refused teardown reached docker" grep -q . "$STUB_LOG"

if [ "$FAILURES" -gt 0 ]; then
    printf '%d test(s) failed\n' "$FAILURES"
    exit 1
fi
printf 'all tests passed\n'
