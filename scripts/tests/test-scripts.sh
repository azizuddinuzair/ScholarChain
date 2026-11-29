#!/usr/bin/env bash
# File-wide SC2329 ("function never invoked"): every t_* case runs by name through run_case, and the
# aws, terraform, curl and *_stub functions shadow commands that the sourced libraries call.
# shellcheck disable=SC2329
# scripts/tests/test-scripts.sh -- offline tests of the script helpers. Owner: infra-engineer.
#
# Covers the Phase 14 retrieval repair, step 5 changes:
#   archive-evidence  the CloudWatch query list (scripts/lib/evidence-metrics.sh) builds under
#                     set -u ("p: unbound variable" before) with the exact SEARCH expressions
#   cleanup           NoSuchBucket counts as empty; the window 1 retry case; the logs bucket is
#                     emptied after the destroy plan and right before the apply; task definition
#                     revisions by exact family and verified; ECR destroyed or remaining; the
#                     guidance when Terraform outputs are missing (scripts/lib/cleanup-lib.sh)
#   smoke-test        the known-answer, graph-probe and job-poll checks (scripts/lib/smoke-lib.sh),
#                     and dry runs of smoke-test.sh and cleanup.sh --list
# Every AWS CLI and Terraform call is a shell function stub; nothing remote is called, no token is
# needed, and nothing is written outside one mktemp folder (removed at exit). The dry runs set
# their own stubs: sc_enable_dry_run makes any direct aws, curl or terraform call fail loudly.
#
# Usage: bash scripts/tests/test-scripts.sh
# Prints "[test-scripts] PASS: <case>" or "FAIL: <case>" per case and a total; exit 0 only when
# every case passes. Step markers: "[test-scripts] STEP NN:".

set -Eeuo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
# shellcheck source=scripts/lib/common.sh
source "${ROOT}/scripts/lib/common.sh"
# shellcheck source=scripts/lib/evidence-metrics.sh
source "${ROOT}/scripts/lib/evidence-metrics.sh"
# shellcheck source=scripts/lib/cleanup-lib.sh
source "${ROOT}/scripts/lib/cleanup-lib.sh"
# shellcheck source=scripts/lib/smoke-lib.sh
source "${ROOT}/scripts/lib/smoke-lib.sh"
sc_init "test-scripts"
# The cases run in subshells and report their own failures; the ERR trap would only add noise.
trap - ERR

# Guards: a case that forgets its stub fails here instead of reaching a real binary.
cl_tf() {
  printf 'test guard: a case called Terraform without a stub: %s\n' "$*" >&2
  return 99
}
aws_q() {
  printf 'test guard: a case called the AWS CLI without a stub: %s\n' "$*" >&2
  return 99
}
aws() { aws_q "$@"; }
terraform() { cl_tf 0 "$@"; }
curl() {
  printf 'test guard: curl called\n' >&2
  return 99
}

TMP_ROOT="$(mktemp -d)"
[[ -n $TMP_ROOT && -d $TMP_ROOT ]] || sc_die 4 "mktemp -d failed"
cleanup_tmp() { [[ $TMP_ROOT == /* && -d $TMP_ROOT ]] && rm -rf -- "$TMP_ROOT"; }
trap cleanup_tmp EXIT

PASSED=0
FAILED=0
FAILED_NAMES=()
CL_RETRY_DELAY=0
WIRE="${ROOT}/modules/core/src/test/resources/wire"
BENCH="${ROOT}/modules/rag/src/test/resources/benchmark/benchmark-v1.json"

fail() {
  printf '    assertion failed: %s\n' "$*" >&2
  exit 1
}
assert_eq() { [[ $1 == "$2" ]] || fail "${3:-values differ}: expected [$1], got [$2]"; }
assert_contains() { [[ $2 == *"$1"* ]] || fail "${3:-text missing}: [$1] not in [${2:0:600}]"; }
assert_not_contains() { [[ $2 != *"$1"* ]] || fail "${3:-unexpected text}: [$1] found"; }

# run_case NAME FUNCTION -- runs FUNCTION in a subshell with its own scratch folder as WORK.
run_case() {
  local name=$1 fn=$2 dir rc=0
  dir="$(mktemp -d "${TMP_ROOT}/case.XXXXXX")"
  # The subshell isolates the case; WORK, CASE_DIR and the region are set only for the call.
  (WORK="$dir" CASE_DIR="$dir" SC_AWS_REGION="test-region-1" "$fn") >"${dir}/out.log" 2>&1 || rc=$?
  if ((rc == 0)); then
    PASSED=$((PASSED + 1))
    sc_log "PASS: ${name}"
  else
    FAILED=$((FAILED + 1))
    FAILED_NAMES+=("$name")
    sc_err "FAIL: ${name} (exit ${rc}); output:"
    sed 's/^/    | /' "${dir}/out.log" >&2
  fi
}

# ---- archive-evidence ---------------------------------------------------------------------------

t_metric_queries_build_under_set_u() {
  set -u
  local q
  q="$(sc_metric_queries my-cluster my-queue my-dlq scholarchain-course)" || fail "sc_metric_queries failed"
  assert_eq 14 "$(jq 'length' <<<"$q")" "query count"
  assert_eq 14 "$(jq '[.[].Id] | unique | length' <<<"$q")" "unique Ids"
  assert_eq "SEARCH('{AWS/ApplicationELB,LoadBalancer} MetricName=\"RequestCount\" scholarchain-course', 'Sum', 60)" \
    "$(jq -r '.[] | select(.Id == "albreq") | .Expression' <<<"$q")" "albreq expression"
  assert_eq "SEARCH('{AWS/ApplicationELB,LoadBalancer} MetricName=\"HTTPCode_Target_5XX_Count\" scholarchain-course', 'Sum', 60)" \
    "$(jq -r '.[] | select(.Id == "alb5xx") | .Expression' <<<"$q")" "alb5xx expression"
  assert_eq "SEARCH('{AWS/ApplicationELB,LoadBalancer} MetricName=\"TargetResponseTime\" scholarchain-course', 'p95', 60)" \
    "$(jq -r '.[] | select(.Id == "albp95") | .Expression' <<<"$q")" "albp95 expression"
  assert_eq my-dlq "$(jq -r '.[] | select(.Id == "dlqdepth") | .MetricStat.Metric.Dimensions[0].Value' <<<"$q")" "DLQ dimension"
  assert_eq my-cluster "$(jq -r '.[] | select(.Id == "cpujw") | .MetricStat.Metric.Dimensions[0].Value' <<<"$q")" "cluster dimension"
}

t_metric_queries_dry_run_placeholder() {
  set -u
  local q
  q="$(sc_metric_queries '<cluster>' '<jobs queue>' '<dead-letter queue>' '<name prefix>')" || fail "placeholders refused"
  assert_contains "<name prefix>', 'Sum', 60)" "$(jq -r '.[] | select(.Id == "albreq") | .Expression' <<<"$q")"
}

t_metric_queries_refuse_quote() {
  local rc=0
  sc_metric_queries c q d "bad'prefix" >/dev/null 2>&1 || rc=$?
  assert_eq 2 "$rc" "quote in prefix"
}

t_archive_has_no_inline_search_program() {
  # The defect: a single-quoted jq program containing SEARCH(' in archive-evidence.sh.
  local n
  n="$(grep -c "SEARCH('" "${ROOT}/scripts/archive-evidence.sh" || true)"
  assert_eq 0 "$n" "inline SEARCH(' left in archive-evidence.sh"
  # shellcheck disable=SC2016 # a literal regular expression for the call text; no shell expansion wanted
  grep -q 'sc_metric_queries "\$CLUSTER" "\$QUEUE" "\$DLQ" "\$PREFIX"' "${ROOT}/scripts/archive-evidence.sh" ||
    fail "archive-evidence.sh does not call sc_metric_queries"
}

# ---- cleanup ------------------------------------------------------------------------------------

# Stub of aws_q for the S3 cases. Buckets: gone-* answer NoSuchBucket; deny-* answer AccessDenied;
# full-* hold two versions until one delete-objects call; anything else is empty. Every call is
# appended to ${CASE_DIR}/calls.
s3_stub() {
  aws_q() {
    printf '%s\n' "$*" >>"${CASE_DIR}/calls"
    local op=$2 b=""
    local -a a=("$@")
    local i
    for ((i = 0; i < ${#a[@]}; i++)); do [[ ${a[i]} == --bucket ]] && b=${a[i + 1]}; done
    case $b in
      gone-*)
        printf 'An error occurred (NoSuchBucket) when calling the %s operation: The specified bucket does not exist\n' "$op" >&2
        return 254
        ;;
      deny-*)
        printf 'An error occurred (AccessDenied) when calling the %s operation: Access Denied for 123456789012\n' "$op" >&2
        return 254
        ;;
    esac
    case $op in
      list-object-versions)
        if [[ $b == full-* && ! -f ${CASE_DIR}/deleted-${b} ]]; then
          printf '{"Versions":[{"Key":"a","VersionId":"v1"},{"Key":"b","VersionId":"v2"}],"DeleteMarkers":[]}'
        else
          printf '{}'
        fi
        ;;
      delete-objects)
        : >"${CASE_DIR}/deleted-${b}"
        printf '{}'
        ;;
    esac
  }
}

t_cleanup_nosuchbucket_is_empty() {
  s3_stub
  local rc=0 out
  out="$(cl_empty_bucket gone-data 2>&1)" || rc=$?
  assert_eq 0 "$rc" "gone bucket return code"
  assert_contains "no longer exists (NoSuchBucket)" "$out"
  assert_eq 1 "$(grep -c . "${CASE_DIR}/calls")" "one list call, no retry, no delete"
}

t_cleanup_empties_full_bucket() {
  s3_stub
  local rc=0
  cl_empty_bucket full-logs >/dev/null 2>&1 || rc=$?
  assert_eq 0 "$rc" "full bucket return code"
  assert_eq 1 "$(grep -c 'delete-objects' "${CASE_DIR}/calls")" "delete calls"
  assert_eq 2 "$(jq '.Objects | length' "${WORK}/delete-full-logs.json")" "objects in the delete request"
  assert_eq true "$(jq '.Quiet' "${WORK}/delete-full-logs.json")" "quiet delete"
}

t_cleanup_other_errors_still_fail() {
  s3_stub
  local rc=0 out
  out="$(cl_empty_bucket deny-rag 2>&1)" || rc=$?
  assert_eq 6 "$rc" "AccessDenied return code"
  assert_eq 3 "$(grep -c 'list-object-versions' "${CASE_DIR}/calls")" "three attempts"
  assert_contains "AccessDenied" "$out"
  assert_not_contains "123456789012" "$out" "account ID masked"
}

t_cleanup_window1_retry_case() {
  # Window 1: attempt 1 removed data, rag and evidence; the logs bucket got new log objects.
  s3_stub
  local rc=0
  cl_empty_buckets gone-data gone-rag gone-evidence full-logs >/dev/null 2>&1 || rc=$?
  assert_eq 0 "$rc" "retry emptying with destroyed buckets"
  [[ -f ${CASE_DIR}/deleted-full-logs ]] || fail "the logs bucket was not emptied"
}

t_cleanup_logs_bucket_emptied_before_apply() {
  # In destroy_once the logs bucket is emptied after the plan and immediately before the apply.
  local f="${ROOT}/scripts/cleanup.sh" body plan empty apply
  body="$(awk '/^destroy_once\(\) \{/ { f = 1 } f { print NR ": " $0 } f && /^\}/ { exit }' "$f")"
  [[ -n $body ]] || fail "destroy_once not found"
  # The three patterns below are literal regular expressions for lines of cleanup.sh; no shell expansion wanted.
  # shellcheck disable=SC2016
  plan="$(grep -m1 '"\${planc\[@\]}" 2>&1 | tee' <<<"$body" | cut -d: -f1)"
  # shellcheck disable=SC2016
  empty="$(grep -m1 'cl_empty_bucket "\$LOGS_BUCKET" || rc' <<<"$body" | cut -d: -f1)"
  # shellcheck disable=SC2016
  apply="$(grep -m1 '"\${applyc\[@\]}" 2>&1 | tee' <<<"$body" | cut -d: -f1)"
  [[ -n $plan && -n $empty && -n $apply ]] || fail "plan, logs emptying or apply line not found (plan=${plan} empty=${empty} apply=${apply})"
  ((plan < empty && empty < apply)) || fail "order is plan ${plan}, empty ${empty}, apply ${apply}"
  grep -q '^DESTROY_ATTEMPTS=3$' "$f" || fail "DESTROY_ATTEMPTS is not 3"
  grep -q 'empty_all' <<<"$(awk '/^while \(\(rc != 0 && attempt < DESTROY_ATTEMPTS\)\); do/,/^done/' "$f")" ||
    fail "the retry loop does not empty the buckets again"
}

# Stub of aws_q for the ECS and ECR cases; state in files under CASE_DIR.
ecs_stub() {
  aws_q() {
    printf '%s\n' "$*" >>"${CASE_DIR}/calls"
    local svc=$1 op=$2
    local -a a=("$@")
    local i fp="" status="" td="" repo=""
    for ((i = 0; i < ${#a[@]}; i++)); do
      case ${a[i]} in
        --family-prefix) fp=${a[i + 1]} ;;
        --status) status=${a[i + 1]} ;;
        --task-definition) td=${a[i + 1]} ;;
        --repository-names) repo=${a[i + 1]} ;;
      esac
    done
    case "${svc} ${op}" in
      "ecs list-task-definitions")
        jq -n --arg fp "$fp" --arg st "$status" --rawfile act "${CASE_DIR}/active" '
          ($act | split("\n") | map(select(length > 0))) as $active |
          {taskDefinitionArns: [(if $st == "ACTIVE" then $active else ["p-api:1", "p-worker:2"] - $active end)[] |
            select(startswith($fp)) | "arn:aws:ecs:test-region-1:123456789012:task-definition/" + .]}'
        ;;
      "ecs deregister-task-definition")
        if [[ -f ${CASE_DIR}/sticky && $td == "$(cat "${CASE_DIR}/sticky")" ]]; then
          printf 'An error occurred (ServerException)\n' >&2
          return 254
        fi
        grep -vxF "$td" "${CASE_DIR}/active" >"${CASE_DIR}/active.new" || true
        mv "${CASE_DIR}/active.new" "${CASE_DIR}/active"
        printf 'INACTIVE'
        ;;
      "ecr describe-repositories")
        if [[ $repo == p/gone-* ]]; then
          printf 'An error occurred (RepositoryNotFoundException) when calling the DescribeRepositories operation\n' >&2
          return 254
        fi
        printf '%s' "$repo"
        ;;
    esac
  }
}

t_cleanup_exact_family_selection() {
  ecs_stub
  printf 'p-api:1\np-api:2\np-api-extra:7\nother-api:3\n' >"${CASE_DIR}/active"
  local out
  out="$(cl_family_revisions ACTIVE p p-api)" || fail "list failed"
  assert_eq $'p-api:1\np-api:2' "$out" "only the exact family"
  out="$(cl_family_revisions ACTIVE p)" || fail "fallback list failed"
  assert_eq $'p-api:1\np-api:2\np-api-extra:7' "$out" "fallback: prefix p- only"
}

t_cleanup_deregister_and_verify() {
  ecs_stub
  printf 'p-api:1\np-api:2\np-worker:5\np-api-extra:7\n' >"${CASE_DIR}/active"
  local rc=0
  cl_deregister_active p p-api p-worker >/dev/null 2>&1 || rc=$?
  assert_eq 0 "$rc" "deregistration return code"
  assert_eq "p-api-extra:7" "$(cat "${CASE_DIR}/active")" "a family outside the list is untouched"
  assert_eq 3 "$(grep -c 'deregister-task-definition' "${CASE_DIR}/calls")" "deregister calls"
}

t_cleanup_deregister_reports_leftovers() {
  ecs_stub
  printf 'p-api:1\np-api:2\n' >"${CASE_DIR}/active"
  printf 'p-api:2' >"${CASE_DIR}/sticky"
  local rc=0 out
  out="$(cl_deregister_active p p-api 2>&1)" || rc=$?
  assert_eq 6 "$rc" "a revision still ACTIVE"
  assert_contains "ACTIVE task definition revisions remain" "$out"
  assert_contains "p-api:2" "$out"
}

t_cleanup_ecr_status() {
  ecs_stub
  cl_ecr_status p/gone-query-api p/job-worker p/gone-evidence-graph-api >"${CASE_DIR}/ecr.log" 2>&1
  assert_eq 2 "$CL_ECR_DESTROYED" "destroyed count"
  assert_eq 1 "$CL_ECR_REMAINING" "remaining count"
  assert_eq "p/job-worker" "${CL_ECR_REMAINING_NAMES[*]}" "remaining name"
  assert_contains "ECR repository p/gone-query-api: destroyed (RepositoryNotFoundException)" "$(cat "${CASE_DIR}/ecr.log")"
  assert_contains "ECR repository p/job-worker: STILL EXISTS" "$(cat "${CASE_DIR}/ecr.log")"
}

t_cleanup_missing_outputs_guidance() {
  cl_tf() {
    shift
    case "$*" in
      *"state list"*) printf 'module.data.aws_s3_bucket.this["logs"]\nmodule.network.aws_vpc.this\n' ;;
      *"show -json"*)
        printf '%s' '{"values":{"root_module":{"child_modules":[{"resources":[
          {"mode":"managed","type":"aws_s3_bucket","address":"module.data.aws_s3_bucket.this[\"logs\"]",
           "values":{"bucket":"scholarchain-course-logs-x","tags_all":{"Project":"scholarchain","Environment":"course"}}},
          {"mode":"managed","type":"aws_vpc","address":"module.network.aws_vpc.this","values":{"tags_all":{}}}]}]}}}'
        ;;
      *) return 1 ;;
    esac
  }
  local out
  out="$(cl_remaining_guidance "Terraform outputs are missing for course." "${ROOT}/infra/terraform/environments/course" course "" \
    infra/terraform/environments/course/course.tfvars "${CASE_DIR}/remaining.txt" 2>&1)" || fail "guidance failed"
  assert_contains "Terraform outputs are missing for course." "$out"
  assert_contains "The state still lists 2 resource address(es)" "$out"
  assert_contains 'module.data.aws_s3_bucket.this["logs"]' "$out"
  assert_contains "s3api list-object-versions --bucket scholarchain-course-logs-x" "$out"
  assert_contains "terraform -chdir=infra/terraform/environments/course plan -destroy" "$out"
  assert_contains "ecs list-task-definitions --family-prefix scholarchain-course-" "$out"
  assert_contains "aws --region <region>" "$out" "region placeholder without outputs"
  assert_eq 2 "$(grep -c . "${CASE_DIR}/remaining.txt")" "remaining-state file"
}

t_cleanup_empty_state_guidance() {
  cl_tf() {
    shift
    [[ $* == *"state list"* ]] && return 0
    return 1
  }
  local out
  out="$(cl_remaining_guidance "Terraform outputs are missing for course." /nowhere course test-region-1 v.tfvars \
    "${CASE_DIR}/remaining.txt" 2>&1)" || fail "guidance failed"
  assert_contains "The state lists no resource" "$out"
  assert_contains "ecs deregister-task-definition" "$out"
  assert_contains "ssm delete-parameters --names <the window's SSM parameter names>" "$out"
}

# ---- smoke-test ---------------------------------------------------------------------------------

t_smoke_answer_verdicts() {
  local v rc
  v="$(sm_answer_verdict "${WIRE}/query-answer-v1.json")" || fail "a verified answer was rejected: ${v}"
  assert_eq "ANSWERED sc:evidence:87ab0694edb676916e6a74c716221deaf95b91cd7c1ce0f05491ab39fe86997b" "$v"
  rc=0
  v="$(sm_answer_verdict "${WIRE}/answer-response-v2-retrieval-stage-unavailable.json")" || rc=$?
  assert_eq 1 "$rc" "stage failure accepted"
  assert_eq "ABSTAINED RETRIEVAL_STAGE_UNAVAILABLE" "$v"
  rc=0
  v="$(sm_answer_verdict "${WIRE}/api-error-v1.json")" || rc=$?
  assert_eq "1 NOT_ANSWER" "${rc} ${v}" "api error body"
  # Window 1 shape: 200, abstained with EMPTY_EVIDENCE.
  jq '.answer.abstained = true | .answer.abstentionReasons = ["EMPTY_EVIDENCE"] | .answer.verifiedClaims = []' \
    "${WIRE}/query-answer-v1.json" >"${CASE_DIR}/empty.json"
  rc=0
  v="$(sm_answer_verdict "${CASE_DIR}/empty.json")" || rc=$?
  assert_eq "1 ABSTAINED EMPTY_EVIDENCE" "${rc} ${v}" "EMPTY_EVIDENCE"
  # An evidence ID only on a removed claim is not enough.
  jq '.answer.verifiedClaims = []' "${WIRE}/query-answer-v1.json" >"${CASE_DIR}/removed-only.json"
  rc=0
  v="$(sm_answer_verdict "${CASE_DIR}/removed-only.json")" || rc=$?
  assert_eq "1 NO_EVIDENCE" "${rc} ${v}" "removed-claim evidence only"
  printf 'not json' >"${CASE_DIR}/bad.json"
  rc=0
  v="$(sm_answer_verdict "${CASE_DIR}/bad.json")" || rc=$?
  assert_eq "1 NOT_ANSWER" "${rc} ${v}" "not JSON"
}

t_smoke_probe_verdicts() {
  local v rc
  jq -n '{researcherId: "orcid:0000-0002-6900-0557", windowId: "all-years", allOk: true,
    results: [range(10) | {name: "T\(.)", ok: true, rows: 1, latencyMs: 5, errorClass: null}]}' >"${CASE_DIR}/ok.json"
  v="$(sm_probe_verdict "${CASE_DIR}/ok.json")" || fail "healthy probe rejected: ${v}"
  assert_eq "OK 10 reads" "$v"
  jq '.allOk = false | .results[7] = {name: "T7_TOP_RESEARCHERS", ok: false, rows: 0, latencyMs: 5000, errorClass: "TIMEOUT"}
      | .results[5] = {name: "T5_PATH", ok: false, rows: 0, latencyMs: 0, errorClass: "NO_INPUT"}' \
    "${CASE_DIR}/ok.json" >"${CASE_DIR}/bad.json"
  rc=0
  v="$(sm_probe_verdict "${CASE_DIR}/bad.json")" || rc=$?
  assert_eq "1 FAILED T5_PATH:NO_INPUT T7_TOP_RESEARCHERS:TIMEOUT" "${rc} ${v}"
  jq '.allOk = false' "${CASE_DIR}/ok.json" >"${CASE_DIR}/allok-false.json"
  rc=0
  v="$(sm_probe_verdict "${CASE_DIR}/allok-false.json")" || rc=$?
  assert_eq "1 FAILED allOk=false" "${rc} ${v}"
  jq '.results = []' "${CASE_DIR}/ok.json" >"${CASE_DIR}/none.json"
  rc=0
  v="$(sm_probe_verdict "${CASE_DIR}/none.json")" || rc=$?
  assert_eq "1 NOT_PROBE" "${rc} ${v}"
}

t_smoke_job_poll_states() {
  printf '{"schemaVersion":"api-error-v1","error":"JOB_NOT_FINISHED","message":"the job has not finished; retry later","traceId":"t","retryable":true}' >"${CASE_DIR}/wait.json"
  printf '{"schemaVersion":"api-error-v1","error":"INCOMPATIBLE_STATE","message":"the job failed with DOWNSTREAM_FAILURE; GET the job for its error and trace ID","traceId":"t","retryable":false}' >"${CASE_DIR}/failed.json"
  assert_eq DONE "$(sm_job_poll_state 200 "${WIRE}/query-answer-v1.json")"
  assert_eq WAIT "$(sm_job_poll_state 409 "${CASE_DIR}/wait.json")"
  assert_eq "FAILED the job failed with DOWNSTREAM_FAILURE; GET the job for its error and trace ID" \
    "$(sm_job_poll_state 409 "${CASE_DIR}/failed.json")"
  assert_eq WAIT "$(sm_job_poll_state 503 "${CASE_DIR}/wait.json")"
  assert_eq "STOP 401 unknown" "$(sm_job_poll_state 401 /dev/null)"
}

t_smoke_known_answer_questions() {
  local out rc
  out="$(sm_known_answer "$BENCH" t01-team-azzopardi)" || fail "t01 refused"
  assert_eq $'orcid:0000-0002-6900-0557\tall-years' "$out" "t01 probe researcher and window"
  out="$(sm_known_answer "$BENCH" b01-breadth-all-years)" || fail "b01 refused"
  assert_eq $'orcid:0000-0002-9514-4992\tall-years' "$out" "b01: first ranked researcher"
  for q in a01-ambiguous-chen-sun f01-not-found-name p03-path-not-connected no-such-question; do
    rc=0
    sm_known_answer "$BENCH" "$q" >/dev/null 2>&1 || rc=$?
    assert_eq 2 "$rc" "${q} must be refused"
  done
}

t_smoke_dry_run() {
  # A sentinel stands in for the token; the dry run must never print it.
  local sentinel="sentinel-not-a-token-0f3c"
  export SCHOLARCHAIN_API_TOKEN="$sentinel"
  local out rc=0
  out="$(bash "${ROOT}/scripts/smoke-test.sh" --dry-run 2>&1)" || rc=$?
  assert_eq 0 "$rc" "dry run exit code"
  assert_contains "/v1/query/graph-probe?researcherId=orcid%3A0000-0002-6900-0557&windowId=all-years" "$out"
  assert_not_contains "/v1/admin" "$out" "the removed probe path is still called"
  assert_contains "fail on any abstention" "$out"
  assert_contains "409 INCOMPATIBLE_STATE (job failed)" "$out"
  assert_contains "RESULT: DRY RUN" "$out"
  assert_not_contains "$sentinel" "$out" "token value printed"
  unset SCHOLARCHAIN_API_TOKEN
  rc=0
  out="$(bash "${ROOT}/scripts/smoke-test.sh" --dry-run --question-id a01-ambiguous-chen-sun 2>&1)" || rc=$?
  assert_eq 2 "$rc" "an abstention question is refused"
  assert_contains "not a known-answer question (ambiguous)" "$out"
}

t_smoke_path_body_has_max_depth() {
  unset SCHOLARCHAIN_API_TOKEN
  local body
  body="$(jq -c --arg id p01-path-kerr-camps '
    .requests[] | select(.queryId == $id) | (if .maxDepth then {retrieval: {maxPathDepth: .maxDepth}} else {} end)' \
    "${ROOT}/modules/rag/src/test/resources/benchmark/benchmark-v1-requests.json")"
  assert_eq '{"retrieval":{"maxPathDepth":6}}' "$body"
  grep -q '(if .maxDepth then {retrieval: {maxPathDepth: .maxDepth}} else {} end)' "${ROOT}/scripts/smoke-test.sh" ||
    fail "smoke-test.sh does not carry maxDepth"
}

t_cleanup_list_dry_run() {
  local out rc=0
  out="$(bash "${ROOT}/scripts/cleanup.sh" --list --dry-run 2>&1)" || rc=$?
  assert_eq 0 "$rc" "cleanup --list --dry-run exit code"
  assert_contains "terraform -chdir=infra/terraform/environments/course state list" "$out"
  assert_contains "RESULT: DRY RUN (nothing was listed)" "$out"
}

sc_step "archive-evidence: CloudWatch metric queries"
run_case "metric queries build under set -u with exact SEARCH expressions" t_metric_queries_build_under_set_u
run_case "metric queries accept dry-run placeholders" t_metric_queries_dry_run_placeholder
run_case "metric queries refuse a quote in the prefix" t_metric_queries_refuse_quote
run_case "archive-evidence.sh has no inline SEARCH program" t_archive_has_no_inline_search_program

sc_step "cleanup: buckets, destroy order, task definitions, ECR, guidance"
run_case "NoSuchBucket counts as empty" t_cleanup_nosuchbucket_is_empty
run_case "a full bucket is emptied" t_cleanup_empties_full_bucket
run_case "other S3 errors still fail (masked)" t_cleanup_other_errors_still_fail
run_case "window 1 retry: destroyed buckets skipped, logs emptied" t_cleanup_window1_retry_case
run_case "logs bucket emptied after the plan and before the apply" t_cleanup_logs_bucket_emptied_before_apply
run_case "task definition revisions by exact family" t_cleanup_exact_family_selection
run_case "deregistration verified, other families untouched" t_cleanup_deregister_and_verify
run_case "a revision left ACTIVE fails with its name" t_cleanup_deregister_reports_leftovers
run_case "ECR repositories reported destroyed or remaining" t_cleanup_ecr_status
run_case "missing outputs: state addresses and manual commands" t_cleanup_missing_outputs_guidance
run_case "missing outputs with an empty state" t_cleanup_empty_state_guidance
run_case "cleanup --list --dry-run" t_cleanup_list_dry_run

sc_step "smoke-test: known answer, graph probe, job polling"
run_case "answer verdicts (abstentions fail)" t_smoke_answer_verdicts
run_case "graph probe verdicts (any ok=false fails)" t_smoke_probe_verdicts
run_case "job poll states (failed job stops)" t_smoke_job_poll_states
run_case "known-answer question selection" t_smoke_known_answer_questions
run_case "path request carries maxDepth" t_smoke_path_body_has_max_depth
run_case "smoke-test.sh --dry-run" t_smoke_dry_run

sc_step "result"
sc_log "passed ${PASSED}, failed ${FAILED}"
if ((FAILED > 0)); then
  printf '  %s\n' "${FAILED_NAMES[@]}" >&2
  sc_log "RESULT: FAIL"
  exit 1
fi
sc_log "RESULT: PASS"
exit 0
