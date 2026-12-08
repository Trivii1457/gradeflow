#!/usr/bin/env bash
# End-to-end smoke test: ./scripts/smoke.sh <baseUrl>   (needs bash, curl, jq)
# Reads TEACHER_SIGNUP_CODE from the environment. Prints OK and exits 0, or the failed step and exits 1.
# Secrets (tokens, passwords, the signup code) never reach the output: curl reads them from stdin, not argv.
set -u

BASE=${1:-}
[ -n "$BASE" ] || { echo "usage: $0 <baseUrl>" >&2; exit 2; }
BASE=${BASE%/}
[ -n "${TEACHER_SIGNUP_CODE:-}" ] || { echo "TEACHER_SIGNUP_CODE is not set" >&2; exit 2; }
for tool in curl jq; do command -v "$tool" >/dev/null || { echo "$tool is required" >&2; exit 2; }; done

TIMEOUT_GRADED=180
RUN="$(date +%s)-$RANDOM"
rand() { head -c 18 /dev/urandom | od -An -tx1 | tr -d ' \n'; }
j() { jq "$@" | tr -d '\r'; } # jq.exe on Windows emits CRLF

STATUS= BODY=
# call STEP METHOD PATH TOKEN [JSON]: sets STATUS and BODY; fails the run on a transport error.
call() {
  local step=$1 method=$2 path=$3 token=$4 data=${5:-} cfg resp
  cfg="url = \"$BASE$path\"
request = \"$method\"
header = \"Content-Type: application/json\"
header = \"Accept: application/json\""
  [ -z "$token" ] || cfg="$cfg
header = \"Authorization: Bearer $token\""
  if [ -n "$data" ]; then
    data=${data//\\/\\\\}; data=${data//\"/\\\"}
    cfg="$cfg
data = \"$data\""
  fi
  resp=$(printf '%s\n' "$cfg" | curl -sS -K - --max-time 30 --connect-timeout 10 -w '\n%{http_code}' 2>&1)
  STATUS=${resp##*$'\n'}
  BODY=${resp%$'\n'*}
  case $STATUS in [0-9][0-9][0-9]) ;; *) STATUS=000 ;; esac
  [ "$STATUS" != 000 ] || fail "$step" "no HTTP response (connection error or timeout)"
}

fail() {
  local detail=${2:-}
  [ -n "$detail" ] || detail=$(printf '%s' "$BODY" | j -r '.detail // .title // empty' 2>/dev/null | head -c 300)
  echo "FAIL: $1" >&2
  [ "$STATUS" = 000 ] || echo "  HTTP $STATUS" >&2
  [ -z "$detail" ] || echo "  detail: $detail" >&2
  exit 1
}

# expect STEP STATUS: the last call must have returned that status
expect() { [ "$STATUS" = "$2" ] || fail "$1 (expected HTTP $2)"; }
field() { printf '%s' "$BODY" | j -r "$1"; }
# check STEP JQ_FILTER: the last body must satisfy the filter (prints true)
check() { [ "$(printf '%s' "$BODY" | j -r "$2")" = true ] || fail "$1" "unexpected response content"; }

TEACHER_EMAIL="smoke-teacher-$RUN@example.com"; STUDENT_EMAIL="smoke-student-$RUN@example.com"
TEACHER_PASS=$(rand); STUDENT_PASS=$(rand)

echo "1/10 register teacher and student"
# secrets reach jq through its environment (env.X), never as arguments visible in the process list
call "register teacher" POST /api/v1/auth/register "" "$(E=$TEACHER_EMAIL P=$TEACHER_PASS C=$TEACHER_SIGNUP_CODE \
  jq -nc '{email:env.E,password:env.P,fullName:"Smoke Teacher",role:"TEACHER",teacherCode:env.C}')"
expect "register teacher" 201; TT=$(field .accessToken)
call "register student" POST /api/v1/auth/register "" "$(E=$STUDENT_EMAIL P=$STUDENT_PASS \
  jq -nc '{email:env.E,password:env.P,fullName:"Smoke Student",role:"STUDENT"}')"
expect "register student" 201; ST=$(field .accessToken)

echo "2/10 course and enrollment"
call "create course" POST /api/v1/courses "$TT" "$(N="smoke-$RUN" jq -nc '{name:env.N,description:"smoke test"}')"
expect "create course" 200; COURSE=$(field .id); INVITE=$(field .inviteCode)
call "join course" POST /api/v1/courses/join "$ST" "$(C=$INVITE jq -nc '{inviteCode:env.C}')"
expect "join course" 200

echo "3/10 assignment, test cases and rubric"
call "create assignment" POST "/api/v1/courses/$COURSE/assignments" "$TT" \
  '{"title":"Double it","description":"Print twice the input","language":"PYTHON","testsWeight":70}'
expect "create assignment" 200; ASG=$(field .id)
call "set test cases" PUT "/api/v1/assignments/$ASG/test-cases" "$TT" \
  '[{"name":"visible","stdin":"3\n","expectedOutput":"6\n","hidden":false},{"name":"secret","stdin":"21\n","expectedOutput":"42\n","hidden":true}]'
expect "set test cases" 200
call "set rubric" PUT "/api/v1/assignments/$ASG/rubric" "$TT" \
  '[{"name":"Clarity","description":"Readable code","maxScore":5},{"name":"Structure","description":"Uses a class","maxScore":5}]'
expect "set rubric" 200

echo "4/10 submit two files"
FILES='{"files":[{"path":"main.py","content":"from doubler import Doubler\nprint(Doubler().apply(int(input())))\n"},{"path":"doubler.py","content":"class Doubler:\n    def apply(self, n):\n        return n * 2\n"}]}'
call "submit" POST "/api/v1/assignments/$ASG/submissions" "$ST" "$FILES"
expect "submit" 202; SUB=$(field .submissionId)

echo "5/10 second submission while the first is in progress"
call "second submit" POST "/api/v1/assignments/$ASG/submissions" "$ST" "$FILES"
if [ "$STATUS" = 202 ]; then
  # accepted: legitimate only if the first one already finished (a fast worker)
  SECOND=$(field .submissionId)
  call "read first submission" GET "/api/v1/submissions/$SUB" "$ST"
  expect "read first submission" 200
  [ "$(field .status)" = GRADED ] || fail "second submit accepted while the first is not GRADED (one-in-progress rule broken)" "first status $(field .status)"
  echo "WARNING: the first submission was already GRADED, so the one-in-progress rule (409) could not be checked" >&2
else
  expect "second submit (one-in-progress rule)" 409
fi

echo "6/10 wait for GRADED (up to ${TIMEOUT_GRADED}s)"
deadline=$((SECONDS + TIMEOUT_GRADED)); state=
while :; do
  call "poll submission" GET "/api/v1/submissions/$SUB" "$ST"
  expect "poll submission" 200
  state=$(field .status)
  case $state in
    GRADED) break ;;
    FAILED) fail "submission ended FAILED (check the worker logs and the dead-letter queue)" "status FAILED" ;;
  esac
  [ $SECONDS -lt $deadline ] || fail "timeout after ${TIMEOUT_GRADED}s, last status $state (is app-worker running?)" "status $state"
  sleep 3
done

echo "7/10 student report"
call "student report" GET "/api/v1/submissions/$SUB/report" "$ST"
expect "student report" 200
# all cases pass, so the tests part is worth 5 x 0.70 = 3.50 and the AI rubric can only add to it
check "report: finalScore must be between 3.5 and 5" '.finalScore >= 3.5 and .finalScore <= 5'
check "report: both cases must pass" '.tests.total == 2 and .tests.passed == 2 and (.tests.cases | length) == 2'
check "report: rubric must list both criteria" '(.rubric | length) == 2'
check "report: a hidden case must show only name, hidden and passed to the student" \
  '[.tests.cases[] | select(.hidden)] | length == 1 and all(keys == ["hidden","name","passed"])'
check "report: the visible case must show its details" \
  '[.tests.cases[] | select(.hidden | not)] | length == 1 and all(has("stdin") and has("expectedOutput") and has("stdout"))'
SCORE=$(field .finalScore)

echo "8/10 teacher report"
call "teacher report" GET "/api/v1/submissions/$SUB/report" "$TT"
expect "teacher report" 200
check "report: the teacher must see the hidden case details" \
  '[.tests.cases[] | select(.hidden)] | length == 1 and all(.stdin == "21\n" and .expectedOutput == "42\n")'

echo "9/10 list shows the final score"
for who in "$TT" "$ST"; do
  call "list submissions" GET "/api/v1/assignments/$ASG/submissions" "$who"
  expect "list submissions" 200
  [ "$(field "[.items[] | select(.submissionId == \"$SUB\" and .status == \"GRADED\" and .finalScore == $SCORE)] | length")" = 1 ] \
    || fail "list: the entry must be GRADED with finalScore $SCORE" "unexpected response content"
done

echo "10/10 done"
echo OK
