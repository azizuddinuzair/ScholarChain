#!/usr/bin/env bash
# load-tests/graph-read-load.sh -- bounded, read-only, stepped load on evidence-graph-api.
# Owner: experiment-engineer (load-tests/**). Phase 15 (rubric R9). Uses only bash and curl.
#
# Routes: ONLY these two read routes of evidence-graph-api, built from fixed templates in this file:
#   GET /v1/graph/nodes/{id}/neighbors?depth=D&limit=L&edgeTypes=E
#   GET /v1/graph/nodes/{id}
# It never calls /v1/query, /v1/jobs, /v1/explain, /v1/queries or any other route (those are
# query-api's, and /v1/query can reach the LLM). The base URL may not carry a path, node IDs may not
# contain "/" or "..", and every URL is checked against the graph prefix before it is sent.
#
# Hard caps (enforced, not configurable): concurrency per step <= 64; steps x step seconds <= 1200 s
# (20 minutes); depth <= 3; limit <= 100 (config graphExploration.maxLimit); per-request timeout <=
# 30 s. Workers send no new request after their step's end or the global end; a watchdog kills the
# run at the global end + the request timeout + 10 s.
#
# Token: read from the environment variable named by api.auth.tokenEnvVar in
# config/scholarchain.conf (SCHOLARCHAIN_API_TOKEN today). It is passed to curl on stdin (curl -K -),
# never on a command line, and is never printed or written. --dry-run reports only whether it is set.
#
# TLS: HTTPS only (--proto =https), with -k because the ALB uses a self-signed certificate.
# No redirect is followed.
#
# Output (under --output-dir, which must not already hold a run):
#   requests.csv   one row per request, sorted by start time:
#                  start_utc,latency_ms,http_status,route,step,concurrency,worker,curl_exit,node_id
#                  start_utc is UTC ISO-8601 with milliseconds (2026-11-24T10:00:00.123Z);
#                  latency_ms is curl's time_total in ms (3 decimals); http_status 000 = no HTTP
#                  response (curl_exit says why, 28 = timeout); route is the route template.
#   parts/         the per-worker raw files requests.csv is merged from (kept, never edited)
#   steps.csv      step,concurrency,start_utc,end_utc (planned step boundaries, UTC)
#   load-record.txt  parameters (no token), load_start_utc, load_end_utc, request count, exit status
#
# Usage: load-tests/graph-read-load.sh --steps 2,4,8 --step-seconds 180
#          [--base-url https://HOST] [--node-ids FILE] [--depth 1..3] [--limit 1..100]
#          [--neighbors-percent 0..100] [--edge-types COAUTHORED_WITH[,AFFILIATED_WITH]]
#          [--request-timeout 1..30] [--think-ms 0..10000] [--output-dir DIR] [--dry-run] [--help]
#   --think-ms   pause of each worker after each request (pacing for low, steady rates)
#   --base-url   default $SCHOLARCHAIN_BASE_URL (set by scripts/run-experiment.sh)
#   --node-ids   default load-tests/node-ids-v1.txt
#   --output-dir default $SCHOLARCHAIN_EXPERIMENT_RUN_DIR/load (set by scripts/run-experiment.sh)
#   defaults: depth 1, limit 20, neighbors-percent 75, edge-types COAUTHORED_WITH, request-timeout 10,
#             think-ms 0
#
# Exit codes: 0 done, 2 usage, 3 refused (cap or safety check), 4 precondition, 130/143 interrupted.

set -Eeuo pipefail
export LC_ALL=C TZ=UTC

readonly MAX_CONCURRENCY=64
readonly MAX_TOTAL_SECONDS=1200
readonly MAX_STEPS=20
readonly MAX_DEPTH=3
readonly MAX_LIMIT=100
readonly MAX_REQUEST_TIMEOUT=30
readonly MAX_NODE_IDS=10000
readonly ROUTE_NEIGHBORS='GET /v1/graph/nodes/{id}/neighbors'
readonly ROUTE_NODE='GET /v1/graph/nodes/{id}'
readonly GRAPH_PREFIX='/v1/graph/nodes/'
readonly CSV_HEADER='start_utc,latency_ms,http_status,route,step,concurrency,worker,curl_exit,node_id'

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
readonly REPO_ROOT
readonly CONFIG_FILE="${REPO_ROOT}/config/scholarchain.conf"

log() { printf '[graph-read-load] %s %s\n' "$(utc_now_ms)" "$*" >&2; }
die() {
  local code=$1
  shift
  printf '[graph-read-load] ERROR: %s\n' "$*" >&2
  exit "$code"
}
usage() { sed -n '2,/^set -Eeuo/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'; }

# UTC ISO-8601 with milliseconds from an EPOCHREALTIME value (no fork; TZ=UTC is exported above).
utc_from_realtime() {
  local rt=$1 sec frac d
  sec=${rt%.*}
  frac=${rt#*.}
  frac="${frac}000"
  printf -v d '%(%Y-%m-%dT%H:%M:%S)T' "$sec"
  printf '%s.%sZ' "$d" "${frac:0:3}"
}
utc_now_ms() { utc_from_realtime "$EPOCHREALTIME"; }
utc_from_epoch() {
  local d
  printf -v d '%(%Y-%m-%dT%H:%M:%S)T' "$1"
  printf '%s.000Z' "$d"
}

is_uint() { [[ $1 =~ ^[0-9]{1,7}$ ]]; }
in_range() { is_uint "$1" && ((10#$1 >= $2 && 10#$1 <= $3)); }

[[ -n ${EPOCHREALTIME:-} && -n ${EPOCHSECONDS:-} ]] || die 4 "bash 5 or later is required (EPOCHREALTIME)"

BASE_URL="${SCHOLARCHAIN_BASE_URL:-}"
NODE_FILE="${REPO_ROOT}/load-tests/node-ids-v1.txt"
STEPS_ARG=""
STEP_SECONDS=""
DEPTH=1
LIMIT=20
PCT=75
EDGE_TYPES="COAUTHORED_WITH"
REQ_TIMEOUT=10
THINK_MS=0
OUT_DIR=""
[[ -n ${SCHOLARCHAIN_EXPERIMENT_RUN_DIR:-} ]] && OUT_DIR="${SCHOLARCHAIN_EXPERIMENT_RUN_DIR}/load"
DRY=0

need_val() { [[ $2 -ge 2 ]] || die 2 "$1 needs a value"; }
while (($# > 0)); do
  case $1 in
    -h | --help)
      usage
      exit 0
      ;;
    --dry-run) DRY=1 ;;
    --base-url)
      need_val "$1" $#
      BASE_URL=$2
      shift
      ;;
    --node-ids)
      need_val "$1" $#
      NODE_FILE=$2
      shift
      ;;
    --steps)
      need_val "$1" $#
      STEPS_ARG=$2
      shift
      ;;
    --step-seconds)
      need_val "$1" $#
      STEP_SECONDS=$2
      shift
      ;;
    --depth)
      need_val "$1" $#
      DEPTH=$2
      shift
      ;;
    --limit)
      need_val "$1" $#
      LIMIT=$2
      shift
      ;;
    --neighbors-percent)
      need_val "$1" $#
      PCT=$2
      shift
      ;;
    --edge-types)
      need_val "$1" $#
      EDGE_TYPES=$2
      shift
      ;;
    --request-timeout)
      need_val "$1" $#
      REQ_TIMEOUT=$2
      shift
      ;;
    --think-ms)
      need_val "$1" $#
      THINK_MS=$2
      shift
      ;;
    --output-dir)
      need_val "$1" $#
      OUT_DIR=$2
      shift
      ;;
    *) die 2 "unknown argument: $1 (see --help)" ;;
  esac
  shift
done

# ---- validation and caps ------------------------------------------------------------------------
[[ -n $STEPS_ARG ]] || die 2 "--steps is required (comma-separated concurrency per step, e.g. 2,4,8)"
[[ -n $STEP_SECONDS ]] || die 2 "--step-seconds is required"
[[ $STEPS_ARG =~ ^[0-9]{1,3}(,[0-9]{1,3})*$ ]] || die 2 "--steps must be comma-separated integers"
IFS=',' read -r -a STEPS <<<"$STEPS_ARG"
((${#STEPS[@]} >= 1 && ${#STEPS[@]} <= MAX_STEPS)) || die 3 "refused: 1..${MAX_STEPS} steps allowed (got ${#STEPS[@]})"
for c in "${STEPS[@]}"; do
  in_range "$c" 1 "$MAX_CONCURRENCY" || die 3 "refused: step concurrency ${c} is outside 1..${MAX_CONCURRENCY}"
done
in_range "$STEP_SECONDS" 10 "$MAX_TOTAL_SECONDS" || die 3 "refused: --step-seconds must be 10..${MAX_TOTAL_SECONDS}"
STEP_SECONDS=$((10#$STEP_SECONDS))
TOTAL_SECONDS=$((${#STEPS[@]} * STEP_SECONDS))
((TOTAL_SECONDS <= MAX_TOTAL_SECONDS)) || die 3 "refused: steps x step seconds = ${TOTAL_SECONDS} s exceeds the ${MAX_TOTAL_SECONDS} s cap"
in_range "$DEPTH" 1 "$MAX_DEPTH" || die 3 "refused: --depth must be 1..${MAX_DEPTH}"
in_range "$LIMIT" 1 "$MAX_LIMIT" || die 3 "refused: --limit must be 1..${MAX_LIMIT}"
in_range "$PCT" 0 100 || die 2 "--neighbors-percent must be 0..100"
in_range "$REQ_TIMEOUT" 1 "$MAX_REQUEST_TIMEOUT" || die 3 "refused: --request-timeout must be 1..${MAX_REQUEST_TIMEOUT}"
in_range "$THINK_MS" 0 10000 || die 2 "--think-ms must be 0..10000"
THINK_MS=$((10#$THINK_MS))
printf -v THINK_S '%d.%03d' "$((THINK_MS / 1000))" "$((THINK_MS % 1000))"
DEPTH=$((10#$DEPTH))
LIMIT=$((10#$LIMIT))
PCT=$((10#$PCT))
REQ_TIMEOUT=$((10#$REQ_TIMEOUT))
[[ $EDGE_TYPES =~ ^(COAUTHORED_WITH|AFFILIATED_WITH)(,(COAUTHORED_WITH|AFFILIATED_WITH))?$ ]] ||
  die 3 "refused: --edge-types must be COAUTHORED_WITH and/or AFFILIATED_WITH (the configured allowlist)"

[[ -n $BASE_URL ]] || die 2 "--base-url is required (or SCHOLARCHAIN_BASE_URL)"
BASE_URL=${BASE_URL%/}
[[ $BASE_URL =~ ^https://[A-Za-z0-9.-]+(:[0-9]{1,5})?$ ]] ||
  die 3 "refused: --base-url must be https://HOST[:PORT] with no path (got ${BASE_URL})"

[[ -f $NODE_FILE ]] || die 4 "node ID file ${NODE_FILE} not found"
NODE_IDS=()
while IFS= read -r line || [[ -n $line ]]; do
  line=${line%$'\r'}
  [[ -z $line || $line == \#* ]] && continue
  [[ $line =~ ^[A-Za-z0-9][A-Za-z0-9:._-]{0,199}$ && $line != *..* ]] ||
    die 3 "refused: node ID '${line}' has characters outside [A-Za-z0-9:._-], or contains '..'"
  NODE_IDS+=("$line")
done <"$NODE_FILE"
NODE_COUNT=${#NODE_IDS[@]}
((NODE_COUNT >= 1 && NODE_COUNT <= MAX_NODE_IDS)) || die 3 "refused: the node ID file must hold 1..${MAX_NODE_IDS} IDs (got ${NODE_COUNT})"

TOKEN_ENV=""
if [[ -f $CONFIG_FILE ]]; then
  cfg_line="$(grep -E '^[[:space:]]*tokenEnvVar[[:space:]]*=' "$CONFIG_FILE" | head -1 || true)"
  [[ $cfg_line =~ \"([A-Z0-9_]+)\" ]] && TOKEN_ENV=${BASH_REMATCH[1]}
fi
[[ $TOKEN_ENV =~ ^SCHOLARCHAIN_[A-Z0-9_]*_TOKEN$ ]] ||
  die 4 "could not read api.auth.tokenEnvVar (SCHOLARCHAIN_..._TOKEN) from ${CONFIG_FILE}"
TOKEN_STATE="not set"
[[ -n ${!TOKEN_ENV:-} ]] && TOKEN_STATE="set"

build_url() { # kind node-id -> URL on stdout; refuses anything outside the two graph read routes
  local kind=$1 id=$2 url
  case $kind in
    neighbors) url="${BASE_URL}${GRAPH_PREFIX}${id}/neighbors?depth=${DEPTH}&limit=${LIMIT}&edgeTypes=${EDGE_TYPES}" ;;
    node) url="${BASE_URL}${GRAPH_PREFIX}${id}" ;;
    *) return 3 ;;
  esac
  [[ $url == "${BASE_URL}${GRAPH_PREFIX}"* && $url != *"/v1/query"* && $url != *..* ]] || return 3
  printf '%s' "$url"
}

# ---- plan -----------------------------------------------------------------------------------------
print_plan() {
  local i t0 t1
  printf 'plan: graph-read-load\n'
  printf '  base_url=%s\n' "$BASE_URL"
  printf '  routes=%s (%d%%), %s (%d%%)\n' "$ROUTE_NEIGHBORS" "$PCT" "$ROUTE_NODE" "$((100 - PCT))"
  printf '  neighbors_query=depth=%d&limit=%d&edgeTypes=%s\n' "$DEPTH" "$LIMIT" "$EDGE_TYPES"
  printf '  node_ids=%s (%d IDs)\n' "$NODE_FILE" "$NODE_COUNT"
  printf '  example_url=%s\n' "$(build_url neighbors "${NODE_IDS[0]}")"
  for i in "${!STEPS[@]}"; do
    t0=$((i * STEP_SECONDS))
    t1=$(((i + 1) * STEP_SECONDS))
    printf '  step %02d: concurrency %d from +%ds to +%ds\n' "$((i + 1))" "${STEPS[i]}" "$t0" "$t1"
  done
  printf '  total_seconds=%d (cap %d); max_concurrency_cap=%d; request_timeout=%ds (cap %d); think_ms=%d\n' \
    "$TOTAL_SECONDS" "$MAX_TOTAL_SECONDS" "$MAX_CONCURRENCY" "$REQ_TIMEOUT" "$MAX_REQUEST_TIMEOUT" "$THINK_MS"
  printf '  token_env=%s (%s; the value is never printed)\n' "$TOKEN_ENV" "$TOKEN_STATE"
  printf '  output_dir=%s\n' "${OUT_DIR:-<unset: --output-dir required for a real run>}"
}

if ((DRY)); then
  print_plan
  printf 'DRY RUN: no request sent, nothing written.\n'
  exit 0
fi

# ---- preconditions of a real run ---------------------------------------------------------------
command -v curl >/dev/null 2>&1 || die 4 "curl is required"
[[ $TOKEN_STATE == set ]] || die 4 "the token variable ${TOKEN_ENV} is not set in this shell"
TOKEN=${!TOKEN_ENV}
[[ $TOKEN != *[\"\\$'\n'$'\r']* ]] || die 4 "the token in ${TOKEN_ENV} contains a quote, backslash or line break (unsupported; value not shown)"
[[ -n $OUT_DIR ]] || die 2 "--output-dir is required (or SCHOLARCHAIN_EXPERIMENT_RUN_DIR)"
if [[ -e "${OUT_DIR}/requests.csv" || -e "${OUT_DIR}/load-record.txt" || -d "${OUT_DIR}/parts" ]]; then
  die 3 "refused: ${OUT_DIR} already holds a load run (raw results are never overwritten)"
fi
mkdir -p "${OUT_DIR}/parts"
PARTS_DIR="${OUT_DIR}/parts"

# ---- request and worker ---------------------------------------------------------------------------
one_request() { # step concurrency worker kind node-id output-file
  local step=$1 conc=$2 w=$3 kind=$4 id=$5 out=$6 url route t0 start res rc code ttot lat s f us
  url="$(build_url "$kind" "$id")" || return 3
  if [[ $kind == neighbors ]]; then route=$ROUTE_NEIGHBORS; else route=$ROUTE_NODE; fi
  t0=$EPOCHREALTIME
  start="$(utc_from_realtime "$t0")"
  res="$(printf 'header = "Authorization: Bearer %s"\n' "$TOKEN" |
    curl -sS -k -g --proto '=https' --max-redirs 0 --connect-timeout 5 --max-time "$REQ_TIMEOUT" \
      -o /dev/null -w '%{http_code} %{time_total}' -H 'Accept: application/json' \
      -H "X-Request-Id: p15-load-s${step}-w${w}-${t0/./}" -K - -- "$url" 2>>"${PARTS_DIR}/curl-errors.log")" && rc=0 || rc=$?
  code=${res%% *}
  ttot=${res#* }
  [[ $code =~ ^[0-9]{3}$ ]] || code=000
  lat=""
  if [[ $ttot =~ ^([0-9]+)\.([0-9]+)$ ]]; then
    s=${BASH_REMATCH[1]}
    f="${BASH_REMATCH[2]}000000"
    us=$((10#$s * 1000000 + 10#${f:0:6}))
    printf -v lat '%d.%03d' "$((us / 1000))" "$((us % 1000))"
  fi
  printf '%s,%s,%s,%s,%d,%d,%d,%d,%s\n' "$start" "$lat" "$code" "$route" "$step" "$conc" "$w" "$rc" "$id" >>"$out"
}

worker() { # step concurrency worker step-end-epoch
  local step=$1 conc=$2 w=$3 end=$4 seq=0 out kind idx
  printf -v out '%s/step%02d-w%02d.csv' "$PARTS_DIR" "$step" "$w"
  : >"$out"
  while ((EPOCHSECONDS < end && EPOCHSECONDS < GLOBAL_END)); do
    idx=$(((step * 7919 + w * 31 + seq) % NODE_COUNT))
    if ((((seq * 37 + w * 11) % 100) < PCT)); then kind=neighbors; else kind=node; fi
    one_request "$step" "$conc" "$w" "$kind" "${NODE_IDS[idx]}" "$out" || return 3
    seq=$((seq + 1))
    if ((THINK_MS > 0)); then sleep "$THINK_S"; fi
  done
}

# ---- run ------------------------------------------------------------------------------------------
STATUS="running"
LOAD_START_UTC=""
LOAD_END_UTC=""
WATCHDOG_PID=""
write_record() {
  local n=0 f
  for f in "${PARTS_DIR}"/step*.csv; do
    [[ -f $f ]] || continue
    n=$((n + $(wc -l <"$f")))
  done
  {
    printf 'tool=load-tests/graph-read-load.sh\nbase_url=%s\nnode_ids=%s\nnode_count=%d\n' "$BASE_URL" "$NODE_FILE" "$NODE_COUNT"
    printf 'steps=%s\nstep_seconds=%d\ntotal_seconds=%d\n' "$STEPS_ARG" "$STEP_SECONDS" "$TOTAL_SECONDS"
    printf 'depth=%d\nlimit=%d\nneighbors_percent=%d\nedge_types=%s\nrequest_timeout_s=%d\nthink_ms=%d\n' "$DEPTH" "$LIMIT" "$PCT" "$EDGE_TYPES" "$REQ_TIMEOUT" "$THINK_MS"
    printf 'caps=max_concurrency:%d,max_total_seconds:%d,max_depth:%d,max_limit:%d\n' "$MAX_CONCURRENCY" "$MAX_TOTAL_SECONDS" "$MAX_DEPTH" "$MAX_LIMIT"
    printf 'token_env=%s\n' "$TOKEN_ENV"
    printf 'load_start_utc=%s\nload_end_utc=%s\nrequests=%d\nstatus=%s\n' "$LOAD_START_UTC" "$LOAD_END_UTC" "$n" "$STATUS"
  } >"${OUT_DIR}/load-record.txt"
}
merge_parts() {
  local files=() f
  for f in "${PARTS_DIR}"/step*.csv; do [[ -f $f ]] && files+=("$f"); done
  {
    printf '%s\n' "$CSV_HEADER"
    ((${#files[@]} == 0)) || sort -t, -k1,1 -s "${files[@]}"
  } >"${OUT_DIR}/requests.csv"
}
on_signal() {
  local sig=$1
  trap - INT TERM
  STATUS="interrupted (${sig})"
  log "interrupted by ${sig}: stopping workers"
  # shellcheck disable=SC2046
  kill $(jobs -p) 2>/dev/null || true
  wait 2>/dev/null || true
  LOAD_END_UTC="$(utc_now_ms)"
  merge_parts
  write_record
  [[ $sig == INT ]] && exit 130
  exit 143
}
trap 'on_signal INT' INT
trap 'on_signal TERM' TERM

print_plan >&2
GLOBAL_START=$EPOCHSECONDS
GLOBAL_END=$((GLOBAL_START + TOTAL_SECONDS))
LOAD_START_UTC="$(utc_from_epoch "$GLOBAL_START")"
# Watchdog: the hard stop, whatever the workers do.
(
  trap - INT TERM
  sleep "$((TOTAL_SECONDS + REQ_TIMEOUT + 10))"
  kill -TERM $$ 2>/dev/null
) &
WATCHDOG_PID=$!
printf 'step,concurrency,start_utc,end_utc\n' >"${OUT_DIR}/steps.csv"
log "load start ${LOAD_START_UTC}: ${#STEPS[@]} steps of ${STEP_SECONDS} s"
for i in "${!STEPS[@]}"; do
  step=$((i + 1))
  conc=$((10#${STEPS[i]}))
  step_start=$((GLOBAL_START + i * STEP_SECONDS))
  step_end=$((GLOBAL_START + step * STEP_SECONDS))
  printf '%d,%d,%s,%s\n' "$step" "$conc" "$(utc_from_epoch "$step_start")" "$(utc_from_epoch "$step_end")" >>"${OUT_DIR}/steps.csv"
  log "step ${step}: concurrency ${conc} until $(utc_from_epoch "$step_end")"
  pids=()
  for ((w = 1; w <= conc; w++)); do
    worker "$step" "$conc" "$w" "$step_end" &
    pids+=($!)
  done
  wait "${pids[@]}" || true
done
kill "$WATCHDOG_PID" 2>/dev/null || true
wait "$WATCHDOG_PID" 2>/dev/null || true
LOAD_END_UTC="$(utc_now_ms)"
STATUS="completed"
merge_parts
write_record
log "load end ${LOAD_END_UTC}: $(($(wc -l <"${OUT_DIR}/requests.csv") - 1)) requests; ${OUT_DIR}/requests.csv"
exit 0
