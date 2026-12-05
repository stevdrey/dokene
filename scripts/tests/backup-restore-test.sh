#!/usr/bin/env bash
# ABOUTME: Offline tests for scripts/backup-restore.sh (issue 467): refusals, the three backup files and their modes,
# ABOUTME: the sidecar and sealed manifest fields, and that each recipient key alone decrypts the archive.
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
# only when STUB_VOLUME names one (STUB_LABELLED_VOLUME for the listing that asks for the restore label). The other
# STUB_ values make one call fail the way a broken stack would.
STUB="$WORK/stub"; mkdir -p "$STUB"
cat > "$STUB/docker" <<'EOF'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$STUB_LOG"
case "$*" in
    "volume ls"*)
        [ -n "${STUB_VOLUME_FAIL:-}" ] && exit 1
        case "$*" in
            *label=io.dokene.restore=true*) volume="${STUB_LABELLED_VOLUME:-}" ;;
            *) volume="${STUB_VOLUME:-}" ;;
        esac
        [ -n "$volume" ] && printf '%s\n' "$volume"
        exit 0 ;;
    *pg_dump*)
        [ -n "${STUB_FAIL_DUMP:-}" ] && exit 1
        printf 'PGDMP synthetic dump %s\n' "$*"; exit 0 ;;
    *pg_restore*)
        cat > /dev/null
        if [ -n "${STUB_FAIL_RESTORE:-}" ]; then
            printf 'pg_restore: error: COPY failed for table "customers"\nCONTEXT:  COPY customers, line 1: "Synthetic Row Content"\n' >&2
            exit 1
        fi
        exit 0 ;;
    *pg_isready*) [ -n "${STUB_POSTGRES_DOWN:-}" ] && exit 1; exit 0 ;;
    *" ps "*) [ -n "${STUB_POSTGRES_DOWN:-}" ] || printf 'c0ffee\n'; exit 0 ;;
    *psql*)
        while IFS= read -r line; do
            case "$line" in
                *pg_export_snapshot*) printf '00000004-0000002A-1\n' ;;
                *query_to_xml*) printf '{"dokene.customers": 6, "dokene.tenants": 2, "dokene.tenant_context_signing_keys": 0}\n' ;;
                *flyway_schema_history*) printf '54\n' ;;
                *server_version*) printf '17.2\n' ;;
                *relrowsecurity*) printf '[{"table": "dokene.customers", "forced": true, "enabled": true, "policyCount": 4}]\n' ;;
                *aclexplode*) printf '[{"kind": "table", "column": null, "object": "dokene.customers", "privilege": "SELECT"}]\n' ;;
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
assert "help names every subcommand" test "$(grep -cE '^  \./scripts/backup-restore\.sh (backup|restore|teardown|rehearse)' "$WORK/help.out")" = 4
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
    'pg_dump .*--format=custom --snapshot=.* --exclude-table-data=.* sh dokene\.tenant_context_signing_keys 00000004-0000002A-1$' "$STUB_LOG"
refute "no key or recipient reaches a docker argument" grep -qE 'age1|AGE-SECRET-KEY' "$STUB_LOG"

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
        && jq --arg id "$id" '.backupId = $id' "$SIDECAR" > "$B/dokene-$id.manifest.json" && : > "$B/dokene-$id.ok"
}
SHORT="${ID#*-}"

unit_restore restore-ok -- restore --backup "$ID" --identity "$WORK/key1.txt"
assert "restore of a complete backup exits 0" test "$STATUS" = 0
assert "restore of a complete backup records PASSED" result_is PASSED ""
assert "a restore that passed keeps no pg_restore messages" absent "$UNIT_STATE/pg-restore.err"
assert "a restore that ended releases the project" absent "$UNIT_LOCK"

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

# --- teardown only removes a volume this script made
: > "$STUB_LOG"
run teardown-foreign STUB_VOLUME="${UNIT_PROJECT}_dokene-postgres" -- teardown --project "$UNIT_PROJECT"
assert "teardown of a volume without the restore label exits 2" test "$STATUS" = 2
refute "teardown of a volume without the restore label removes nothing" grep -q 'down' "$STUB_LOG"
assert "teardown of a volume without the restore label keeps the restore state" test -d "$UNIT_STATE"
run teardown-own STUB_VOLUME="${UNIT_PROJECT}_dokene-postgres" STUB_LABELLED_VOLUME="${UNIT_PROJECT}_dokene-postgres" -- teardown --project "$UNIT_PROJECT"
assert "teardown of a volume with the restore label exits 0" test "$STATUS" = 0
assert "teardown of a volume with the restore label removes the project and its volume" grep -q -- "-p $UNIT_PROJECT .* down --volumes --remove-orphans\$" "$STUB_LOG"
assert "teardown removes the restore state" absent "$UNIT_STATE"
[ -n "$RESTORE_ROOT_EXISTED" ] || assert "teardown leaves no empty .restore directory" absent "$ROOT_DIR/.restore"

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
