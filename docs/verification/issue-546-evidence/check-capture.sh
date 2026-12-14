#!/usr/bin/env bash
# ABOUTME: Checks that one evidence file of capture.sh is complete (issue 546): one answer, eleven timings and both
# ABOUTME: plans with their execution statistics. Names what is missing and exits 1, so a partial capture never passes.
set -euo pipefail

file="${1:?Usage: check-capture.sh <evidence file> [label]}"
awk -v label="${2:-$(basename "$file" .txt)}" '
  function fail(reason) { printf "Incomplete capture %s: %s\n", label, reason > "/dev/stderr"; failed = 1 }
  function number(text) { return text ~ /^[0-9]+(\.[0-9]+)?$/ }
  # A part is one of the seven subqueries of the function, and must report what it did and what it read.
  function end_part() {
    if (part && !(part_ran && part_buffers)) fail(section " has no statistics for InitPlan " part)
  }
  function end_plan() {
    if (section !~ /plan$/) return
    end_part()
    if (results != 1) fail(section " has " results + 0 " executed Result lines, expected 1")
    if (!result_buffers) fail(section " has no buffers")
    if (part != 7) fail(section " ends at InitPlan " part + 0 ", expected 7")
  }
  /^## / {
    end_plan()
    section = /^## Answer/ ? "answer" : /^## Eleven calls/ ? "timings" : /force_custom_plan/ ? "custom plan" \
      : /force_generic_plan/ ? "generic plan" : "other"
    seen[section]++
    part = part_ran = part_buffers = results = result_buffers = 0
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
  section ~ /plan$/ && /^Result .*\(actual time=/ { results++ }
  section ~ /plan$/ && /^  Buffers: / { result_buffers = 1 }
  section ~ /plan$/ && /^  InitPlan [0-9]+$/ {
    end_part()
    if ($2 != part + 1) fail(section " jumps to InitPlan " $2)
    part = $2; part_ran = part_buffers = 0
  }
  part && /\(actual time=/ { part_ran = 1 }
  part && /^ +Buffers: / { part_buffers = 1 }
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
