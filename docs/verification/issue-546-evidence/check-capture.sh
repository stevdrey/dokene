#!/usr/bin/env bash
# ABOUTME: Checks that one evidence file of capture.sh is complete (issue 546): one answer, eleven timings and both
# ABOUTME: executed plans, down to the last line. Names what is wrong and exits 1, so a partial capture never passes.
set -euo pipefail

# Knows only the plans this function can have here, and refuses any node it does not know. It is no general parser:
#  - each node has numeric cost, time, rows and loops, and one numeric Buffers line, which is the last line of a node;
#  - each node has the children its type needs, so a plan cut after any line is either short of a child or of Buffers.
file="${1:?Usage: check-capture.sh <evidence file> [label]}"
label="${2:-$(basename "$file" .txt)}"
if [ -n "$(tail -c 1 "$file")" ]; then
  echo "Incomplete capture $label: the last line is cut" >&2
  exit 1
fi
awk -v label="$label" '
  function fail(reason) { printf "Incomplete capture %s: %s\n", label, reason > "/dev/stderr"; failed = 1 }
  function number(text) { return text ~ /^[0-9]+(\.[0-9]+)?$/ }
  function children_of(type) {
    if (type ~ /^(Aggregate|Limit|Bitmap Heap Scan on .+)$/) return 1
    if (type == "Nested Loop") return 2
    if (type ~ /^(Seq Scan on|Index Scan using|Index Only Scan using|Bitmap Index Scan on) .+$/) return 0
    return -1
  }
  function where() { return section (part ? " InitPlan " part : "") }
  # Closes the open nodes from the deepest up to the given depth.
  function close_nodes(to) {
    for (; depth > to; depth--) {
      if (buffers[depth] != 1) fail(where() " has " buffers[depth] + 0 " Buffers lines for " type[depth] ", expected 1")
      if (children[depth] != children_of(type[depth]))
        fail(where() " has " children[depth] + 0 " children for " type[depth] ", expected " children_of(type[depth]))
    }
  }
  function end_part() {
    close_nodes(0)
    if (part && roots != 1) fail(where() " has " roots + 0 " plans, expected 1")
    roots = 0
  }
  function end_plan() {
    if (section !~ /plan$/) return
    end_part()
    if (results != 1) fail(section " has " results + 0 " executed Result lines, expected 1")
    if (result_buffers != 1) fail(section " has " result_buffers + 0 " Buffers lines for Result, expected 1")
    if (part != 7) fail(section " ends at InitPlan " part + 0 ", expected 7")
  }
  # "(cost=a..b rows=n width=n) (actual time=a..b rows=n loops=n)" to the end of the line.
  function executed(text,   times) {
    if (text !~ /  \(cost=[0-9.]+\.\.[0-9.]+ rows=[0-9]+ width=[0-9]+\) \(actual time=[0-9]+\.[0-9]+\.\.[0-9]+\.[0-9]+ rows=[0-9]+(\.[0-9]+)? loops=[1-9][0-9]*\)$/) return 0
    sub(/.*\(actual time=/, "", text); sub(/ .*/, "", text)
    split(text, times, /\.\./)
    return times[1] + 0 <= times[2] + 0
  }
  /^## / {
    end_plan()
    section = /^## Answer/ ? "answer" : /^## Eleven calls/ ? "timings" : /force_custom_plan/ ? "custom plan" \
      : /force_generic_plan/ ? "generic plan" : "other"
    seen[section]++
    part = results = result_buffers = roots = depth = 0
    next
  }
  section == "answer" && /RECORD/ { records++ }
  section == "answer" && / \| / {
    split($0, cell, "|"); gsub(/ /, "", cell[1]); gsub(/ /, "", cell[2])
    named[cell[1]]++
    # The age is null when nothing is due.
    if (cell[2] !~ /^[0-9]+$/ && !(cell[1] == "oldest_due_seconds" && cell[2] == "")) fail("answer " cell[1] " is not a count")
  }
  section == "timings" && NF {
    lines++; values = NF
    for (i = 1; i <= NF; i++) if (!number($i)) fail("timing " i " is not a number")
  }
  section !~ /plan$/ { next }
  /^Result / { if (executed($0)) results++; else fail(section " has malformed statistics for Result"); next }
  /^  InitPlan / {
    end_part()
    if ($0 !~ /^  InitPlan [0-9]+$/ || $2 != part + 1) fail(section " jumps to InitPlan " $2)
    part = $2
    next
  }
  /->/ {
    indent = index($0, "->") - 1
    level = (indent - 4) / 6 + 1
    name = substr($0, indent + 5); sub(/  \(cost=.*/, "", name)
    if (substr($0, 1, indent) !~ /^ *$/ || level < 1 || level != int(level) || level > depth + 1) {
      fail(where() " has a node out of place: " name); next
    }
    close_nodes(level - 1)
    if (level == 1) roots++; else children[level - 1]++
    if (children_of(name) < 0) fail(where() " has an unknown node: " name)
    if (!executed($0)) fail(where() " has malformed statistics for " name)
    depth = level; type[depth] = name; buffers[depth] = children[depth] = 0
    next
  }
  /Buffers:/ {
    if ($0 !~ /^ +Buffers: shared( (hit|read|dirtied|written)=[0-9]+)+$/) fail(where() " has malformed buffers")
    if (depth) buffers[depth]++; else result_buffers++
  }
  END {
    end_plan()
    count = split("answer,timings,custom plan,generic plan", needed, ",")
    for (i = 1; i <= count; i++) if (seen[needed[i]] != 1) fail(seen[needed[i]] + 0 " sections for " needed[i] ", expected 1")
    if (records != 1) fail(records + 0 " answers, expected 1")
    count = split("pending,due,claimed,expired_claims,retry_due,exhausted,oldest_due_seconds", columns, ",")
    for (i = 1; i <= count; i++) if (named[columns[i]] != 1) fail("answer has no single " columns[i])
    if (lines != 1 || values != 11) fail(values + 0 " timings on " lines + 0 " lines, expected 11 on 1")
    exit failed
  }' "$file"
