#!/usr/bin/env bash
# scripts/smoke-test.sh -- bounded smoke test of the deployed API through the ALB.
# Owner: infra-engineer.
#
# Checks (expected status in brackets):
#   01 query-api /healthz and /readyz                               [200, 200]
#   02 evidence-graph-api /healthz and /readyz (ALB selector header) [200, 200]
#   03 expected error: POST /v1/query without a token               [401]
#   04 /metrics of query-api with the token, before the query (saved, for the LLM call count)
#   05 graph probe: GET /v1/query/graph-probe (query-api, with the token) for the known-answer
#      question's researcher                                         [200, and every read ok]
#      Fails on any read with ok=false (or allOk not true). The ALB routes /v1/query* to
#      query-api (infra/terraform/modules/ingress/main.tf), so no listener rule is added. A 404
#      means the deployed query-api image predates the probe route (repair-retrieval-01, R1).
#   06 one bounded known-answer query: a benchmark-v1 question with an expected answer, as a
#      synchronous structured request (live LLM; structured operations, so no planner call;
#      exactly one live query is sent)                              [200, or 202 then the job]
#      The answer must not abstain and must have a verified claim with at least one evidence ID:
#      any abstention (EMPTY_EVIDENCE, RETRIEVAL_STAGE_FAILED, RETRIEVAL_STAGE_UNAVAILABLE, ...)
#      fails. A 202 is polled: 409 JOB_NOT_FINISHED waits, 409 INCOMPATIBLE_STATE (the job failed)
#      stops at once with the job's error code.
#   07 evidence fetch for the first evidence ID of the first verified claim  [200]
#   08 idempotent repeat: same body, same Idempotency-Key           [200, Idempotent-Replayed]
#   09 conflicting repeat: different body, same Idempotency-Key     [409]
#      08 and 09 run only when 06 was accepted (200 or 202): without a stored idempotency record
#      each would run another live query (window 1: the repeat after a 502 ran a second query).
#   10 /metrics of query-api after the query (saved)
# Every request records status code, latency and the X-Trace-Id header in
# target/smoke/<stamp>/results.tsv; response bodies are saved beside it (they hold no secret).
#
# LLM bound: the services take no per-request call cap. This script sends exactly one non-dry-run
# query; the replay in 08 is served from the idempotency store, and 09 is refused before any
# workflow runs; both are skipped when 06 was not accepted. The probe calls no LLM. The per-task
# caps (--cap-calls, --cap-dollars in the task definitions) remain the hard bound. Compare the LLM
# section of metrics-before.json and metrics-after.json.
#
# The API token is read from the environment variable SCHOLARCHAIN_API_TOKEN (the human's shell;
# its value is the SSM SecureString the human created). It is handed to curl on standard input,
# never on a command line, and never printed or written.
#
# Usage: scripts/smoke-test.sh [--env NAME] [--base-url URL] [--question-id ID]
#                              [--probe-researcher-id ID] [--probe-window-id ID]
#                              [--request-timeout SECONDS] [--dry-run] [--help]
#   --env NAME               environment (default course); the base URL and the selector header
#                            come from its Terraform outputs
#   --base-url URL           override the ALB URL (https://...; the certificate is self-signed, so
#                            curl runs with -k)
#   --question-id ID         benchmark-v1 queryId of a known-answer question (default
#                            t01-team-azzopardi); a question whose expected result is an
#                            abstention is refused (exit 2)
#   --probe-researcher-id ID researcher for the graph probe (default: the researcher of the
#                            question's expected answer in benchmark-v1.json)
#   --probe-window-id ID     window for the graph probe (default: the question's window)
#   --request-timeout S      curl --max-time per request (default 90; the query may take longer
#                            than the synchronous deadline and then returns 202; the probe runs
#                            about ten graph reads, each bounded by the template timeout)
#   --dry-run                print every request and exit 0 without calling the API
#
# Prerequisites: curl, jq, Terraform (outputs from the local state), SCHOLARCHAIN_API_TOKEN set.
# Step markers: "[smoke-test] STEP NN:". Exit codes: 0 all checks passed, 1 a check failed,
# 2 usage, 4 precondition.

set -Eeuo pipefail

# shellcheck source=scripts/lib/common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"
# shellcheck source=scripts/lib/smoke-lib.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/smoke-lib.sh"
sc_init "smoke-test"

usage() { sc_usage "${BASH_SOURCE[0]}"; }

ENV_NAME="course"
BASE_URL=""
QUESTION_ID="t01-team-azzopardi"
PROBE_RID=""
PROBE_WINDOW=""
REQ_TIMEOUT=90
DRY=0
while (($# > 0)); do
  case $1 in
    -h | --help)
      usage
      exit 0
      ;;
    --dry-run) DRY=1 ;;
    --env)
      [[ $# -ge 2 ]] || sc_die 2 "--env needs a name"
      ENV_NAME=$2
      shift
      ;;
    --base-url)
      [[ $# -ge 2 && $2 =~ ^https://[A-Za-z0-9.-]+(:[0-9]+)?$ ]] || sc_die 2 "--base-url must be https://host[:port]"
      BASE_URL=$2
      shift
      ;;
    --question-id)
      [[ $# -ge 2 && $2 =~ ^[a-z0-9-]{1,64}$ ]] || sc_die 2 "--question-id needs a benchmark queryId"
      QUESTION_ID=$2
      shift
      ;;
    --probe-researcher-id)
      [[ $# -ge 2 && $2 =~ ^[a-z]+:[A-Za-z0-9:._-]{1,200}$ ]] || sc_die 2 "--probe-researcher-id needs a researcher ID (orcid:..., sc:researcher:...)"
      PROBE_RID=$2
      shift
      ;;
    --probe-window-id)
      [[ $# -ge 2 && $2 =~ ^[a-z0-9-]{1,64}$ ]] || sc_die 2 "--probe-window-id needs a window ID"
      PROBE_WINDOW=$2
      shift
      ;;
    --request-timeout)
      [[ $# -ge 2 && $2 =~ ^[0-9]{1,4}$ ]] || sc_die 2 "--request-timeout needs seconds"
      REQ_TIMEOUT=$2
      shift
      ;;
    *)
      usage >&2
      sc_die 2 "unknown argument: $1"
      ;;
  esac
  shift
done
((DRY)) && sc_enable_dry_run

cd "$SC_REPO_ROOT"
TF_DIR="$(sc_tf_dir "$ENV_NAME")"
REQUESTS_FILE="modules/rag/src/test/resources/benchmark/benchmark-v1-requests.json"
EXPECTED_FILE="modules/rag/src/test/resources/benchmark/benchmark-v1.json"
OUT_DIR="target/smoke/$(sc_stamp)"
RESULTS="${OUT_DIR}/results.tsv"
FAILS=0

sc_step "preflight"
sc_require_cmd curl jq terraform
[[ -f $REQUESTS_FILE ]] || sc_die 4 "${REQUESTS_FILE} not found"
[[ -f $EXPECTED_FILE ]] || sc_die 4 "${EXPECTED_FILE} not found"
# The question must be a known-answer question: the smoke test fails on every abstention.
KNOWN="$(sm_known_answer "$EXPECTED_FILE" "$QUESTION_ID")" || sc_die 2 "--question-id ${QUESTION_ID} cannot be the known-answer query (see above)"
# Split on the tab by expansion (read would collapse an empty first field).
KNOWN_RID="${KNOWN%%$'\t'*}"
KNOWN_WINDOW="${KNOWN#*$'\t'}"
PROBE_RID="${PROBE_RID:-$KNOWN_RID}"
PROBE_WINDOW="${PROBE_WINDOW:-$KNOWN_WINDOW}"
[[ -n $PROBE_RID ]] || sc_die 2 "benchmark question ${QUESTION_ID} names no researcher for the graph probe; pass --probe-researcher-id"
if [[ -z $BASE_URL ]]; then
  if ! sc_tf_load_outputs "$TF_DIR" && ! ((SC_DRY_RUN)); then
    sc_die 4 "no Terraform outputs for ${ENV_NAME}; pass --base-url"
  fi
  BASE_URL="$(sc_tf_get '.alb_https_url.value' '<terraform output alb_https_url>')"
fi
if [[ -n $SC_TF_OUT ]]; then
  SELECTOR="$(jq -r '.alb_service_selector_header.value // empty' <<<"$SC_TF_OUT")"
fi
SELECTOR="${SELECTOR:-X-ScholarChain-Service}"
if [[ -z ${SCHOLARCHAIN_API_TOKEN:-} ]]; then
  sc_refuse 4 "SCHOLARCHAIN_API_TOKEN is not set in this shell (the API token; never printed)"
fi
sc_log "base URL: ${BASE_URL}; evidence-graph-api selector header: ${SELECTOR}: evidence-graph-api"
sc_log "graph probe: researcher ${PROBE_RID}, window ${PROBE_WINDOW:-<service default>}"
sc_run mkdir -p "$OUT_DIR"
((SC_DRY_RUN)) || printf 'check\tmethod\tpath\texpected\tstatus\tlatency_ms\ttrace_id\tresult\n' >"$RESULTS"

# The query body: the benchmark request as query-request-v1 (sync, live, structured operations).
# maxDepth (path questions) is the request's retrieval.maxPathDepth.
QUERY_BODY="$(jq -c --arg id "$QUESTION_ID" '
  .requests[] | select(.queryId == $id) |
  {question: .question, mode: "sync", dryRun: false,
   structured: ({operations: .operations, windowId: .windowId, k: .k,
                 researcherNames: .researcherNames, researcherIds: .researcherIds,
                 comparisonWindowIds: .comparisonWindowIds} | with_entries(select(.value != null)))}
  + (if .analysis then {analysis: .analysis} else {} end)
  + (if .constraints then {constraints: .constraints} else {} end)
  + (if .maxDepth then {retrieval: {maxPathDepth: .maxDepth}} else {} end)' "$REQUESTS_FILE")"
[[ -n $QUERY_BODY ]] || sc_die 4 "no request with queryId ${QUESTION_ID} in ${REQUESTS_FILE}"
# The conflicting body differs only in k (same idempotency key, different request hash).
CONFLICT_BODY="$(jq -c '.structured.k = ((.structured.k // 10) + 1)' <<<"$QUERY_BODY")"
IDEM_KEY="smoke-$(sc_git_sha | cut -c1-12)-$(sc_stamp)"
sc_log "question ${QUESTION_ID}: $(jq -r '.question' <<<"$QUERY_BODY")"
sc_log "idempotency key: ${IDEM_KEY}"

# req NAME METHOD PATH EXPECTED AUTH(yes|no) [BODYFILE] [extra header]...
# Sets LAST_STATUS and LAST_BODY (file path). Never puts the token on a command line.
LAST_STATUS=""
LAST_BODY=""
req() {
  local name=$1 method=$2 path=$3 expected=$4 auth=$5 body=${6:-} hdr_file out_file meta status time_s trace result
  shift 6 || shift $#
  local -a args=(-k -sS --connect-timeout 10 --max-time "$REQ_TIMEOUT" -X "$method")
  local h
  for h in "$@"; do args+=(-H "$h"); done
  [[ -n $body ]] && args+=(-H "Content-Type: application/json" --data-binary "@${body}")
  out_file="${OUT_DIR}/${name}.body"
  hdr_file="${OUT_DIR}/${name}.headers"
  args+=(-o "$out_file" -D "$hdr_file" -w '%{http_code} %{time_total}')
  if ((SC_DRY_RUN)); then
    local auth_note=""
    [[ $auth == yes ]] && auth_note=" --config - (stdin: header = \"Authorization: Bearer \$SCHOLARCHAIN_API_TOKEN\")"
    sc_log "DRY-RUN: curl${auth_note} $(sc_quote "${args[@]}") ${BASE_URL}${path}   [expect ${expected}]"
    LAST_STATUS="$expected"
    LAST_BODY="$out_file"
    return 0
  fi
  set +e
  if [[ $auth == yes ]]; then
    meta="$(printf 'header = "Authorization: Bearer %s"\n' "$SCHOLARCHAIN_API_TOKEN" | curl --config - "${args[@]}" "${BASE_URL}${path}")"
  else
    meta="$(curl "${args[@]}" "${BASE_URL}${path}")"
  fi
  set -e
  status="${meta%% *}"
  time_s="${meta##* }"
  trace="$(grep -i '^x-trace-id:' "$hdr_file" 2>/dev/null | head -n 1 | cut -d ' ' -f 2 | tr -d '\r' || true)"
  if [[ $expected == any ]]; then result="POLL"; elif [[ ,$expected, == *",${status},"* ]]; then result="PASS"; else
    result="FAIL"
    FAILS=$((FAILS + 1))
  fi
  printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$name" "$method" "$path" "$expected" "${status:-none}" \
    "$(awk -v t="${time_s:-0}" 'BEGIN { printf "%d", t * 1000 }')" "${trace:-none}" "$result" >>"$RESULTS"
  sc_log "${result}: ${name} ${method} ${path} -> ${status:-none} (expected ${expected}) trace ${trace:-none}"
  LAST_STATUS="$status"
  LAST_BODY="$out_file"
}

# verdict NAME PATH RESULT DETAIL -- one results.tsv row for a content check (not an HTTP call).
verdict() {
  local name=$1 path=$2 result=$3 detail=$4
  if [[ $result == FAIL ]]; then
    FAILS=$((FAILS + 1))
    sc_err "FAIL: ${name}: ${detail}"
  else
    sc_log "${result}: ${name}: ${detail}"
  fi
  ((SC_DRY_RUN)) || printf '%s\t-\t%s\t-\t-\t0\tnone\t%s (%s)\n' "$name" "$path" "$result" "$detail" >>"$RESULTS"
}

sc_step "query-api health"
req qa-healthz GET /healthz 200 no
req qa-readyz GET /readyz 200 no

sc_step "evidence-graph-api health (selector header)"
req eg-healthz GET /healthz 200 no "" "${SELECTOR}: evidence-graph-api"
req eg-readyz GET /readyz 200 no "" "${SELECTOR}: evidence-graph-api"

sc_step "expected error: query without a token"
BODY_FILE="${OUT_DIR}/query-request.json"
CONFLICT_FILE="${OUT_DIR}/query-conflict.json"
if ! ((SC_DRY_RUN)); then
  printf '%s\n' "$QUERY_BODY" >"$BODY_FILE"
  printf '%s\n' "$CONFLICT_BODY" >"$CONFLICT_FILE"
fi
req no-token POST /v1/query 401 no "$BODY_FILE"

sc_step "query-api metrics before the query"
req metrics-before GET /metrics 200 yes

sc_step "graph probe for researcher ${PROBE_RID} (no LLM call)"
# Served by query-api under /v1/query*, a prefix the ALB already routes to query-api.
PROBE_ROUTE="/v1/query/graph-probe"
PROBE_PATH="${PROBE_ROUTE}?researcherId=$(jq -rn --arg v "$PROBE_RID" '$v | @uri')"
[[ -z $PROBE_WINDOW ]] || PROBE_PATH+="&windowId=$(jq -rn --arg v "$PROBE_WINDOW" '$v | @uri')"
req graph-probe GET "$PROBE_PATH" 200 yes
if ((SC_DRY_RUN)); then
  sc_log "DRY-RUN: fail unless the body is a probe report with allOk true and every results[].ok true"
elif [[ $LAST_STATUS == 200 ]]; then
  if PV="$(sm_probe_verdict "$LAST_BODY")"; then
    verdict graph-probe-reads "$PROBE_ROUTE" PASS "$PV"
  else
    verdict graph-probe-reads "$PROBE_ROUTE" FAIL "$PV (see ${LAST_BODY})"
  fi
elif [[ $LAST_STATUS == 404 ]]; then
  # The failed request is already counted above; this explains it.
  sc_err "graph probe 404: query-api has no ${PROBE_ROUTE} route (the deployed image predates the probe; redeploy the current image)"
else
  sc_err "graph probe: no probe report (HTTP ${LAST_STATUS:-none}; see ${LAST_BODY})"
fi

sc_step "one bounded known-answer query (live LLM)"
req query POST /v1/query 200,202 yes "$BODY_FILE" "Idempotency-Key: ${IDEM_KEY}"
QUERY_STATUS="$LAST_STATUS"
ANSWER="$LAST_BODY"
ANSWER_READY=0
if ((SC_DRY_RUN)); then
  sc_log "DRY-RUN: 202: poll GET /v1/jobs/<jobId>/result every 10 s for at most 180 s; 409 JOB_NOT_FINISHED, 429 and 5xx wait; 409 INCOMPATIBLE_STATE (job failed) and other statuses stop"
  sc_log "DRY-RUN: fail on any abstention or when no verified claim cites an evidence ID"
elif [[ $QUERY_STATUS == 200 ]]; then
  ANSWER_READY=1
elif [[ $QUERY_STATUS == 202 ]]; then
  JOB_ID="$(jq -r '.jobId // empty' "$ANSWER")"
  if [[ -z $JOB_ID ]]; then
    verdict job-result /v1/jobs FAIL "202 without a jobId"
  else
    sc_log "202: polling job ${JOB_ID} (at most 180 s; the job runs the same single query)"
    deadline=$((SECONDS + 180))
    JOB_STATE="WAIT"
    while ((SECONDS < deadline)); do
      sleep 10
      req job-result "GET" "/v1/jobs/${JOB_ID}/result" any yes
      JOB_STATE="$(sm_job_poll_state "$LAST_STATUS" "$LAST_BODY")"
      [[ $JOB_STATE == WAIT ]] || break
    done
    case $JOB_STATE in
      DONE)
        ANSWER="$LAST_BODY"
        ANSWER_READY=1
        ;;
      WAIT) verdict job-result /v1/jobs FAIL "the job result was not ready within 180 s" ;;
      FAILED*) verdict job-result /v1/jobs FAIL "the job failed: ${JOB_STATE#FAILED } (GET /v1/jobs/${JOB_ID} has the error and trace ID)" ;;
      *) verdict job-result /v1/jobs FAIL "polling stopped: ${JOB_STATE#STOP }" ;;
    esac
  fi
fi
EVIDENCE_ID=""
if ((ANSWER_READY)); then
  if AV="$(sm_answer_verdict "$ANSWER")"; then
    EVIDENCE_ID="${AV#ANSWERED }"
    verdict known-answer /v1/query PASS "answered; first verified evidence ID ${EVIDENCE_ID}"
  else
    verdict known-answer /v1/query FAIL "${AV} (see ${ANSWER})"
  fi
elif ! ((SC_DRY_RUN)); then
  # The failed query or job is already counted above; recorded, not counted twice.
  sc_err "known-answer check not possible: no answer (query HTTP ${QUERY_STATUS:-none})"
  printf 'known-answer\t-\t/v1/query\t-\t-\t0\tnone\tSKIPPED (no answer; the query or job failure is counted above)\n' >>"$RESULTS"
fi

sc_step "evidence fetch for one verified claim"
if ((SC_DRY_RUN)); then
  req evidence GET "/v1/evidence/<evidenceId>?queryId=<queryId>" 200 yes
else
  QUERY_ID="$(jq -r '.queryId // .answer.queryId // empty' "$ANSWER" 2>/dev/null || true)"
  if [[ -n $QUERY_ID && -n $EVIDENCE_ID ]]; then
    ENC_E="$(jq -rn --arg v "$EVIDENCE_ID" '$v | @uri')"
    ENC_Q="$(jq -rn --arg v "$QUERY_ID" '$v | @uri')"
    req evidence GET "/v1/evidence/${ENC_E}?queryId=${ENC_Q}" 200 yes
  else
    # Already counted by the known-answer check; recorded, not counted twice.
    sc_log "SKIPPED: evidence fetch (no verified evidence ID or no queryId in the answer)"
    printf 'evidence\tGET\t/v1/evidence\t200\tnone\t0\tnone\tSKIPPED (no verified evidence ID in the answer)\n' >>"$RESULTS"
  fi
fi

# Without a stored idempotency record (the query was not accepted) each repeat would run another
# live query, so both are skipped then.
REPEATS=1
if ! ((SC_DRY_RUN)) && [[ $QUERY_STATUS != 200 && $QUERY_STATUS != 202 ]]; then
  REPEATS=0
fi

sc_step "idempotent repeat (same key, same body)"
if ((REPEATS)); then
  req repeat-same POST /v1/query 200,202 yes "$BODY_FILE" "Idempotency-Key: ${IDEM_KEY}"
  if ! ((SC_DRY_RUN)); then
    REPLAYED="$(grep -i '^idempotent-replayed:' "${OUT_DIR}/repeat-same.headers" | head -n 1 | cut -d ' ' -f 2 | tr -d '\r' || true)"
    sc_log "Idempotent-Replayed: ${REPLAYED:-absent}"
    if [[ $REPLAYED != true ]]; then
      FAILS=$((FAILS + 1))
      sc_err "FAIL: the repeat was not marked Idempotent-Replayed: true"
    fi
  fi
else
  sc_log "SKIPPED: the query was not accepted (HTTP ${QUERY_STATUS:-none}); a repeat would send another live query"
  printf 'repeat-same\tPOST\t/v1/query\t200,202\tnone\t0\tnone\tSKIPPED (query not accepted)\n' >>"$RESULTS"
fi

sc_step "conflicting repeat (same key, different body)"
if ((REPEATS)); then
  req repeat-conflict POST /v1/query 409 yes "$CONFLICT_FILE" "Idempotency-Key: ${IDEM_KEY}"
else
  sc_log "SKIPPED: the query was not accepted (HTTP ${QUERY_STATUS:-none}); the conflicting body would run a new live query"
  printf 'repeat-conflict\tPOST\t/v1/query\t409\tnone\t0\tnone\tSKIPPED (query not accepted)\n' >>"$RESULTS"
fi

sc_step "query-api metrics after the query"
req metrics-after GET /metrics 200 yes
if ! ((SC_DRY_RUN)); then
  cp "${OUT_DIR}/metrics-before.body" "${OUT_DIR}/metrics-before.json" 2>/dev/null || true
  cp "${OUT_DIR}/metrics-after.body" "${OUT_DIR}/metrics-after.json" 2>/dev/null || true
fi

sc_step "result"
if ((SC_DRY_RUN)); then
  sc_log "RESULT: DRY RUN (no request was sent)"
  exit 0
fi
column -t -s $'\t' "$RESULTS" 2>/dev/null || cat "$RESULTS"
sc_log "records: ${OUT_DIR}/ (results.tsv, bodies, headers, metrics-before.json, metrics-after.json)"
if ((FAILS > 0)); then
  sc_log "RESULT: FAIL (${FAILS} failed checks)"
  exit 1
fi
sc_log "RESULT: PASS"
exit 0
