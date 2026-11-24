#!/usr/bin/env bash
# experiments/bin/elasticity-run.sh -- elasticity-v1 program: the stepped load, then a passive
# scale-in observation. Owner: experiment-engineer. Run only through scripts/run-experiment.sh with
# experiments/elasticity-v1.json (which bounds it with limits.maxMinutes).
#
# 1. runs load-tests/graph-read-load.sh with the arguments after "--" and
#    --output-dir <run dir>/load (the load generator enforces its own caps: concurrency <= 64,
#    <= 20 minutes, read-only graph routes only);
# 2. then sends NO requests for --observe-minutes (default 30, 1..45), printing a UTC heartbeat each
#    minute, so the run record's end time covers the scale-in window;
# 3. writes <run dir>/phase-markers.csv: event,utc (load_start, load_stop, observe_end) in UTC
#    ISO-8601 with milliseconds, the same format as requests.csv.
# Even if the load fails, the observation still runs (scale-in is still informative) and the
# markers are written; the exit code is then the load generator's.
#
# Usage: experiments/bin/elasticity-run.sh [--observe-minutes N] [--run-dir DIR] -- <load args>
#   --run-dir   default $SCHOLARCHAIN_EXPERIMENT_RUN_DIR (set by scripts/run-experiment.sh)
# Exit codes: the load generator's exit code, else 0; 2 usage; 3 refused.

set -Eeuo pipefail
export LC_ALL=C TZ=UTC

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
readonly REPO_ROOT
readonly LOAD="${REPO_ROOT}/load-tests/graph-read-load.sh"
readonly MAX_OBSERVE_MINUTES=45

utc_now_ms() {
  local rt=$EPOCHREALTIME d frac
  frac="${rt#*.}000"
  printf -v d '%(%Y-%m-%dT%H:%M:%S)T' "${rt%.*}"
  printf '%s.%sZ' "$d" "${frac:0:3}"
}
log() { printf '[elasticity-run] %s %s\n' "$(utc_now_ms)" "$*" >&2; }
die() {
  local code=$1
  shift
  printf '[elasticity-run] ERROR: %s\n' "$*" >&2
  exit "$code"
}

OBSERVE=30
RUN_DIR="${SCHOLARCHAIN_EXPERIMENT_RUN_DIR:-}"
LOAD_ARGS=()
while (($# > 0)); do
  case $1 in
    -h | --help)
      sed -n '2,/^set -Eeuo/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'
      exit 0
      ;;
    --observe-minutes)
      [[ $# -ge 2 ]] || die 2 "--observe-minutes needs a value"
      OBSERVE=$2
      shift
      ;;
    --run-dir)
      [[ $# -ge 2 ]] || die 2 "--run-dir needs a value"
      RUN_DIR=$2
      shift
      ;;
    --)
      shift
      LOAD_ARGS=("$@")
      break
      ;;
    *) die 2 "unknown argument: $1 (load arguments go after --)" ;;
  esac
  shift
done
[[ $OBSERVE =~ ^[0-9]{1,2}$ ]] && ((10#$OBSERVE >= 1 && 10#$OBSERVE <= MAX_OBSERVE_MINUTES)) ||
  die 3 "refused: --observe-minutes must be 1..${MAX_OBSERVE_MINUTES}"
OBSERVE=$((10#$OBSERVE))
[[ -n $RUN_DIR ]] || die 2 "--run-dir is required (or SCHOLARCHAIN_EXPERIMENT_RUN_DIR)"
for a in "${LOAD_ARGS[@]}"; do
  [[ $a != --output-dir && $a != --dry-run ]] || die 3 "refused: ${a} is set by this wrapper, not by the manifest"
done
[[ -e "${RUN_DIR}/phase-markers.csv" ]] && die 3 "refused: ${RUN_DIR}/phase-markers.csv exists (raw results are never overwritten)"
mkdir -p "$RUN_DIR"
MARKERS="${RUN_DIR}/phase-markers.csv"
printf 'event,utc\n' >"$MARKERS"

printf 'load_start,%s\n' "$(utc_now_ms)" >>"$MARKERS"
log "load start"
rc=0
bash "$LOAD" "${LOAD_ARGS[@]}" --output-dir "${RUN_DIR}/load" || rc=$?
printf 'load_stop,%s\n' "$(utc_now_ms)" >>"$MARKERS"
log "load stop (exit ${rc}); observing scale-in for ${OBSERVE} min, no requests sent"

for ((m = 1; m <= OBSERVE; m++)); do
  sleep 60
  log "observation minute ${m}/${OBSERVE}"
done
printf 'observe_end,%s\n' "$(utc_now_ms)" >>"$MARKERS"
log "observation end; markers in ${MARKERS}"
exit "$rc"
