#!/usr/bin/env bash
# experiments/bin/clocked-run.sh -- runs one experiment program between two workstation-to-AWS
# clock samples (Phase 14 pre-flight ruling R5; Phase 15 prep review M1). Owner:
# experiment-engineer. Run only through scripts/run-experiment.sh with a manifest whose command is
# this wrapper, so that limits.maxMinutes bounds the whole run, clock samples included.
#
# 1. python3 experiments/tools/collect.py clock --phase start --out-dir <run dir>/clock
#    (unauthenticated HTTPS GET / to https://monitoring.<AWS_REGION>.amazonaws.com/, Date header;
#    no credentials, no AWS API action; at most 60 s);
# 2. runs the program after "--" with bash and its arguments, unchanged (a .sh script under
#    experiments/ or load-tests/);
# 3. collect.py clock --phase end --out-dir <run dir>/clock.
# A failed clock sample never stops the run: it is logged, its clock-<phase>.csv records status
# failed (or is missing), and the summaries then label the mixed-clock values as uncorrected.
#
# Usage: experiments/bin/clocked-run.sh [--run-dir DIR] -- <program> [args...]
#   --run-dir   default $SCHOLARCHAIN_EXPERIMENT_RUN_DIR (set by scripts/run-experiment.sh)
#   region      $AWS_REGION (set by scripts/run-experiment.sh), default us-east-2
# Exit codes: the program's exit code; 2 usage; 3 refused.

set -Eeuo pipefail
export LC_ALL=C TZ=UTC

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
readonly REPO_ROOT
readonly COLLECT="${REPO_ROOT}/experiments/tools/collect.py"

log() { printf '[clocked-run] %s\n' "$*" >&2; }
die() {
  local code=$1
  shift
  printf '[clocked-run] ERROR: %s\n' "$*" >&2
  exit "$code"
}

RUN_DIR="${SCHOLARCHAIN_EXPERIMENT_RUN_DIR:-}"
PROG=()
while (($# > 0)); do
  case $1 in
    -h | --help)
      sed -n '2,/^set -Eeuo/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'
      exit 0
      ;;
    --run-dir)
      [[ $# -ge 2 ]] || die 2 "--run-dir needs a value"
      RUN_DIR=$2
      shift
      ;;
    --)
      shift
      PROG=("$@")
      break
      ;;
    *) die 2 "unknown argument: $1 (the program goes after --)" ;;
  esac
  shift
done
((${#PROG[@]} > 0)) || die 2 "no program after --"
[[ -n $RUN_DIR ]] || die 2 "--run-dir is required (or SCHOLARCHAIN_EXPERIMENT_RUN_DIR)"
prog_real="$(realpath -m -- "${REPO_ROOT}/${PROG[0]#"${REPO_ROOT}"/}")"
if [[ $prog_real != "${REPO_ROOT}/experiments/"* && $prog_real != "${REPO_ROOT}/load-tests/"* ]]; then
  die 3 "refused: the program must be under experiments/ or load-tests/ (got ${PROG[0]})"
fi
[[ -f $prog_real && $prog_real == *.sh ]] || die 3 "refused: program ${PROG[0]} not found or not a .sh script"
[[ $prog_real != "${REPO_ROOT}/experiments/bin/clocked-run.sh" ]] || die 3 "refused: clocked-run.sh cannot wrap itself"
REGION="${AWS_REGION:-us-east-2}"
CLOCK_DIR="${RUN_DIR}/clock"
mkdir -p "$CLOCK_DIR"

clock_sample() { # phase
  if python3 "$COLLECT" clock --phase "$1" --region "$REGION" --out-dir "$CLOCK_DIR"; then
    log "clock $1 sample written to ${CLOCK_DIR}/clock-$1.csv"
  else
    log "WARNING: clock $1 sample failed (exit $?); the summaries will report the offset as not measured for this phase"
  fi
}

clock_sample start
rc=0
bash "$prog_real" "${PROG[@]:1}" || rc=$?
log "program exit ${rc}"
clock_sample end
exit "$rc"
