#!/usr/bin/env bash
# ABOUTME: Offline test of the issue 546 plan capture: the committed evidence is complete, damaged copies of it are
# ABOUTME: refused, and a capture whose tools answer nothing fails without replacing a finished file. Needs no Docker.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
evidence="$root/docs/verification/issue-546-evidence"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
failures=0
good="$evidence/above_cap-v55.txt"

ok() { echo "ok   $1"; }
bad() { echo "FAIL $1" >&2; failures=$((failures + 1)); }

accepts() {
  if "$evidence/check-capture.sh" "$2" 2> "$work/err"; then ok "$1"; else bad "$1: $(cat "$work/err")"; fi
}
# Refused for the reason expected, not for another one.
refuses() {
  if "$evidence/check-capture.sh" "$work/case.txt" 'above_cap at v55' 2> "$work/err"; then bad "$1: accepted"
  elif grep -q "above_cap at v55: $2" "$work/err"; then ok "$1"
  else bad "$1: $(cat "$work/err")"; fi
}
damage() { awk "$1" "$good" > "$work/case.txt"; if cmp -s "$good" "$work/case.txt"; then bad "case not damaged: $1"; fi; }

for file in "$evidence"/*_cap-v5?.txt; do accepts "committed $(basename "$file")" "$file"; done
sed -E 's/^(oldest_due_seconds +\| ).*/\1/' "$good" > "$work/case.txt"
accepts 'an age of null' "$work/case.txt"

: > "$work/case.txt"; refuses 'an empty file' '0 sections for answer'
damage '/^Result|^ / && plan {next} /^## EXPLAIN/ {plan = 1} {print}'; refuses 'headings with no plan' 'custom plan has 0 executed Result'
damage '/force_generic_plan/ {exit} {print}'; refuses 'no generic plan' '0 sections for generic plan'
damage '/force_generic_plan/ {late = 1} late && /InitPlan 7/ {exit} {print}'; refuses 'a truncated plan' 'generic plan ends at InitPlan 6'
damage '{gsub(/ \(actual time=[^)]*\)/, ""); print}'; refuses 'a plan that was not executed' 'custom plan has malformed statistics for Result'
damage '!/Buffers:/'; refuses 'a plan with no buffers' 'custom plan has 0 Buffers lines for Result'
damage '/^## Eleven/ {print; getline; sub(/ [0-9.]+$/, "")} {print}'; refuses 'ten timings' '10 timings'
damage '/^## Eleven/ {print; getline; next} {print}'; refuses 'no timings' '0 timings'
damage '/^## Eleven/ {print; getline; $3 = "NaN"} {print}'; refuses 'a timing that is not a number' 'timing 3 is not a number'
damage '/^## Eleven/ {print; getline; $3 = "-1.5"} {print}'; refuses 'a negative timing' 'timing 3 is not a number'
damage '!/^retry_due/'; refuses 'an answer with a missing total' 'answer has no single retry_due'
damage '/^claimed/ {sub(/[0-9]+$/, "")} {print}'; refuses 'an answer with an empty total' 'answer claimed is not a count'
damage '/^-\[ RECORD/ || /^[a-z_]+ +\| [0-9]+$/ {next} {print}'; refuses 'no answer' '0 answers'

damage '/force_generic_plan/ {late = 1} late && /InitPlan 7/ {last = 1} last && /->  Nested Loop/ {exit} {print}'
refuses 'a last part cut after its first node' 'generic plan InitPlan 7 has 0 children for Aggregate'
damage '/force_generic_plan/ {late = 1} late && /InitPlan 3/ {skip = 1} /InitPlan 4/ {skip = 0} skip && /->  Limit/ {cut = 1} skip && cut {next} {print}'
refuses 'a middle part cut after its first node' 'generic plan InitPlan 3 has 0 children for Aggregate'
damage '{gsub(/actual time=[^)]*/, "actual time=garbage"); print}'; refuses 'statistics that are not numbers' 'custom plan has malformed statistics for Result'
damage '/->  Seq Scan on tenants/ {sub(/rows=5000 loops=1\)$/, "rows=-1 loops=1)")} {print}'; refuses 'a negative row count' 'custom plan InitPlan 7 has malformed statistics for Seq Scan on tenants'
damage '/->  Seq Scan on tenants/ {sub(/loops=1\)$/, "loops=0)")} {print}'; refuses 'a node that never ran' 'custom plan InitPlan 7 has malformed statistics for Seq Scan on tenants'
damage '{sub(/Buffers: .*/, "Buffers: garbage"); print}'; refuses 'buffers that are not numbers' 'custom plan has malformed buffers'
damage '/->  Nested Loop/ {sub(/Nested Loop/, "Hash Join")} {print}'; refuses 'a node it does not know' 'custom plan InitPlan 7 has an unknown node: Hash Join'

# No cut gets through: after any line, and inside the last one.
total="$(wc -l < "$good")"; passed=''
for ((count = 0; count < total; count++)); do
  head -n "$count" "$good" > "$work/case.txt"
  if "$evidence/check-capture.sh" "$work/case.txt" 2> /dev/null; then passed="$passed $count"; fi
done
if [ -z "$passed" ]; then ok "a file cut after any of its first $((total - 1)) lines"; else bad "accepted when cut after line$passed"; fi
head -c "$(($(wc -c < "$good") - 3))" "$good" > "$work/case.txt"; refuses 'a cut inside the last line' 'the last line is cut'

# The whole script over a docker that succeeds and prints nothing: what a changed output format looks like to it.
mkdir "$work/bin" "$work/out"
cat > "$work/bin/docker" <<'STUB'
#!/usr/bin/env bash
case " $* " in *' -i '*) cat > /dev/null ;; esac
STUB
chmod +x "$work/bin/docker"
cp "$evidence/below_cap-v54.txt" "$work/out/"
if PATH="$work/bin:$PATH" "$evidence/capture.sh" "$work/out" < /dev/null > /dev/null 2> "$work/err"; then
  bad 'a capture with no output: exit 0'
elif ! grep -q 'Incomplete capture below_cap at v54' "$work/err"; then bad "a capture with no output: $(cat "$work/err")"
elif ! cmp -s "$evidence/below_cap-v54.txt" "$work/out/below_cap-v54.txt"; then bad 'a partial capture replaced a finished file'
elif [ "$(find "$work/out" -type f | wc -l)" -ne 1 ]; then bad 'a partial capture left a file'
else ok 'a capture with no output fails and keeps the finished file'; fi

# The same for plans that look whole until their last subtree: the tools answer like PostgreSQL, except for that.
mkdir "$work/replay"
sed -n '/^-\[ RECORD/,/^oldest_due/p' "$good" > "$work/replay/answer"
awk '/^## Eleven/ {getline; for (i = 1; i <= NF; i++) print "Time: " $i " ms"}' "$good" > "$work/replay/timings"
awk '/force_generic_plan/ {exit} plan {print} /force_custom_plan/ {plan = 1; print "NOTICE:  plan"}' "$good" > "$work/replay/plan"
cat > "$work/bin/docker" <<'STUB'
#!/usr/bin/env bash
case " $* " in
  *' -i '*)
    input="$(cat)"
    case "$input" in
      *auto_explain*) cat "$REPLAY/plan"; echo 'NOTICE:  outer statement' ;;
      *'\timing on'*) cat "$REPLAY/timings" ;;
      *count_follow_up_backlog\(:*) cat "$REPLAY/answer" ;;
    esac ;;
esac
STUB
replay() { REPLAY="$work/replay" PATH="$work/bin:$PATH" "$evidence/capture.sh" "$work/out" < /dev/null > /dev/null 2> "$work/err"; }
if replay && [ "$(find "$work/out" -type f | wc -l)" -eq 4 ]; then ok 'a replayed complete capture is written'
else bad "a replayed complete capture: $(cat "$work/err")"; fi
rm "$work/out"/*; cp "$evidence/below_cap-v54.txt" "$work/out/"
awk '/InitPlan 7/ {last = 1} last && /->  Nested Loop/ {exit} {print}' "$work/replay/plan" > "$work/replay/cut"
mv "$work/replay/cut" "$work/replay/plan"
if replay; then bad 'a capture with a cut plan: exit 0'
elif ! grep -q 'below_cap at v54: custom plan InitPlan 7 has 0 children for Aggregate' "$work/err"; then bad "a capture with a cut plan: $(cat "$work/err")"
elif ! cmp -s "$evidence/below_cap-v54.txt" "$work/out/below_cap-v54.txt" || [ "$(find "$work/out" -type f | wc -l)" -ne 1 ]; then
  bad 'a capture with a cut plan changed the output'
else ok 'a capture with a cut plan fails and keeps the finished file'; fi

if "$evidence/capture.sh" > /dev/null 2> "$work/err"; then bad 'no output directory: exit 0'
else ok 'no output directory is refused'; fi

[ "$failures" -eq 0 ] || { echo "$failures failed" >&2; exit 1; }
echo 'All passed'
