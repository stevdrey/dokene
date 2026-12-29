#!/usr/bin/env bash
# ABOUTME: Offline self-test of the suite #149 problem body predicate (problem_exact): one valid INTERNAL_ERROR answer
# ABOUTME: and the negative controls a weaker check would let through. Needs only bash and jq; prints one line per case.
set -uo pipefail
_t=$(mktemp -d); export OUTD=$_t STUBDIR=$_t RESULTS=$_t/r.tsv; . "$(dirname "${BASH_SOURCE[0]}")/qa149.sh"
ok=0; bad=0
# expect <ok|reject> <what> <status> <content-type> <body>
expect() {
  CODE=$3; HDRS=$(printf 'HTTP/1.1 %s\r\nContent-Type: %s\r\n' "$3" "$4"); BODY=$5
  local r; r=$(problem_exact 500 "Internal Server Error" INTERNAL_ERROR); [ "$r" = ok ] && r=ok || r=reject
  if [ "$r" = "$1" ]; then ok=$((ok+1)); echo "ok    $2"; else bad=$((bad+1)); echo "WRONG $2 (expected $1, got $r)"; fi
}
P=application/problem+json; J=application/json
VALID='{"type":"about:blank","title":"Internal Server Error","status":500,"code":"INTERNAL_ERROR"}'
ID=00000000-0000-0000-0000-000000000123
expect ok     "the closed INTERNAL_ERROR problem" 500 $P "$VALID"
expect ok     "same, members reordered and a charset parameter" 500 "$P;charset=UTF-8" '{"code":"INTERNAL_ERROR","status":500,"title":"Internal Server Error","type":"about:blank"}'
expect reject "only a code, unknown value" 500 $P '{"code":"NOT_A_CLOSED_CODE"}'
expect reject "Spring default body plus a code (echoes the path)" 500 $P "{\"timestamp\":\"2026-10-28T00:00:00Z\",\"status\":500,\"error\":\"Internal Server Error\",\"path\":\"/api/messages/$ID/sends\",\"code\":\"INTERNAL_ERROR\"}"
expect reject "problem plus an identifier member" 500 $P "{\"type\":\"about:blank\",\"title\":\"Internal Server Error\",\"status\":500,\"code\":\"INTERNAL_ERROR\",\"messageId\":\"$ID\"}"
expect reject "problem plus a detail member" 500 $P '{"type":"about:blank","title":"Internal Server Error","status":500,"code":"INTERNAL_ERROR","detail":"x"}'
expect reject "title missing" 500 $P '{"type":"about:blank","status":500,"code":"INTERNAL_ERROR"}'
expect reject "type missing" 500 $P '{"title":"Internal Server Error","status":500,"code":"INTERNAL_ERROR"}'
expect reject "another closed code" 500 $P '{"type":"about:blank","title":"Internal Server Error","status":500,"code":"INVALID_INPUT"}'
expect reject "status member as a string" 500 $P '{"type":"about:blank","title":"Internal Server Error","status":"500","code":"INTERNAL_ERROR"}'
expect reject "status member disagrees with the HTTP status" 500 $P '{"type":"about:blank","title":"Internal Server Error","status":503,"code":"INTERNAL_ERROR"}'
expect reject "HTTP 503 with the 500 body" 503 $P "$VALID"
expect reject "HTTP 200 with the 500 body" 200 $P "$VALID"
expect reject "served as application/json" 500 $J "$VALID"
expect reject "not JSON" 500 $P '<html>Internal Server Error</html>'
expect reject "empty body" 500 $P ''
# qa_password: the three seeded users have their own generated password (issue 314); the users the harness creates
# share $PW. A seeded user whose variable is empty must stop the login and name the variable.
# same <what> <expected> <actual>
same() { if [ "$2" = "$3" ]; then ok=$((ok+1)); echo "ok    $1"; else bad=$((bad+1)); echo "WRONG $1 (expected '$2', got '$3')"; fi; }
PW=shared-value-12
export DOKENE_TEST_OWNER_PASSWORD=owner-value-12 DOKENE_TEST_OPERATOR_PASSWORD=operator-value DOKENE_TEST_VIEWER_PASSWORD=viewer-value-1
same "testuser logs in with the owner password" owner-value-12 "$(qa_password testuser 2>&1)"
same "testoperator logs in with the operator password" operator-value "$(qa_password testoperator 2>&1)"
same "testviewer logs in with the viewer password" viewer-value-1 "$(qa_password testviewer 2>&1)"
same "a fixture user the harness created logs in with the shared password" shared-value-12 "$(qa_password testadmin 2>&1)"
same "a throwaway user logs in with the shared password" shared-value-12 "$(qa_password qa149rev1234567 2>&1)"
DOKENE_TEST_OPERATOR_PASSWORD=
same "an empty seed password names its variable" "DOKENE_TEST_OPERATOR_PASSWORD is not set; run ./scripts/dev-env.sh up, which generates it in .env" "$(qa_password testoperator 2>&1)"
same "an empty seed password fails" "1" "$(qa_password testoperator >/dev/null 2>&1; echo $?)"
same "an empty seed password fails qa_login" "1" "$(BFF=http://127.0.0.1:9 qa_login testoperator >/dev/null 2>&1; echo $?)"
unset DOKENE_TEST_OWNER_PASSWORD
same "an unset seed password fails too" "1" "$(qa_password testuser >/dev/null 2>&1; echo $?)"
# ensure_active_member: since issue 317 a new membership is INVITED until its invitee accepts it. The HTTP helpers are
# replaced here, so the cases check which calls each starting state leads to, in order, with no stack.
ID_M=00000000-0000-0000-0000-000000000317; T_M=00000000-0000-0000-0000-0000000000aa
getj() { printf '%s' "$MEMBERS_JSON"; }
req() { # records "<user> <METHOD> <path>" and answers the success code of that route unless REFUSE matches the path
  printf '%s %s %s\n' "$1" "$3" "$4" >> "$_t/calls"
  case "$3 $4" in
    "POST /api/memberships") CODE=201;; "POST /api/memberships/"*/reactivation) CODE=200;;
    "PUT /api/memberships/"*/role) CODE=204;; "POST /api/tenants/"*/invitation/acceptance) CODE=200;; *) CODE=599;;
  esac
  case $4 in *"${REFUSE:-no route refused}"*) CODE=403;; esac
}
# member_case <what> <membership rows as JSON> <expected exit status> <expected calls, joined by "; ">
member_case() {
  MEMBERS_JSON=$2; : > "$_t/calls"; local rc
  ensure_active_member owner1 $T_M invitee1 $ID_M ADMIN >/dev/null 2>&1; rc=$?
  same "$1" "$3 | $4" "$rc | $(paste -sd';' "$_t/calls" | sed 's/;/; /g')"
}
row() { printf '[{"identityId":"%s","role":"%s","status":"%s"}]' $ID_M "$1" "$2"; }
INVITE="owner1 POST /api/memberships"; ACCEPT="invitee1 POST /api/tenants/$T_M/invitation/acceptance"
ROLE="owner1 PUT /api/memberships/$ID_M/role"; REACTIVATE="owner1 POST /api/memberships/$ID_M/reactivation"
member_case "no membership: the owner invites, the invitee accepts" '[]' 0 "$INVITE; $ACCEPT"
member_case "INVITED with the right role: the invitee accepts" "$(row ADMIN INVITED)" 0 "$ACCEPT"
member_case "INVITED with another role: role change, then accept" "$(row VIEWER INVITED)" 0 "$ROLE; $ACCEPT"
member_case "ACTIVE with the right role: no call" "$(row ADMIN ACTIVE)" 0 ""
member_case "ACTIVE with another role: role change only" "$(row OPERATOR ACTIVE)" 0 "$ROLE"
member_case "REVOKED: reactivation, then accept" "$(row ADMIN REVOKED)" 0 "$REACTIVATE; $ACCEPT"
member_case "SUSPENDED: fails with no call" "$(row ADMIN SUSPENDED)" 1 ""
REFUSE=/api/memberships member_case "a refused invitation fails before the accept" '[]' 1 "$INVITE"
REFUSE=/invitation/acceptance member_case "a refused acceptance fails" "$(row ADMIN INVITED)" 1 "$ACCEPT"
unset REFUSE
rm -rf "$_t"
echo "== selftest149.sh: ok=$ok wrong=$bad"; [ "$bad" = 0 ]
