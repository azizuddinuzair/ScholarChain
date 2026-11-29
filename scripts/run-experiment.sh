#!/usr/bin/env bash
# scripts/run-experiment.sh -- runs one experiment manifest under experiments/. Owner: infra-engineer.
# Manifests and the programs they name are owned by experiment-engineer (experiments/**,
# load-tests/**). This script only runs them, bounded, and records the run.
#
# Manifest contract (JSON, experiment-manifest-v1; experiment-engineer writes the manifests):
#   {
#     "schemaVersion": "experiment-manifest-v1",
#     "id": "<lower-case id>",
#     "description": "<text>",
#     "command": ["<program under experiments/ or load-tests/>", "<arg>", ...],
#     "limits": {"maxMinutes": <1..240>, ... any further limits, recorded as given ...},
#     "metrics": ["<metric or log the experiment reads>", ...]
#   }
# Refusals: a manifest outside experiments/ (after resolving symlinks and ../), a command whose
# program is outside experiments/ or load-tests/, a missing or out-of-range limits.maxMinutes, a
# dirty working tree (the record must name the exact commit).
#
# The program runs from the repository root under `timeout` (limits.maxMinutes) with these
# environment variables (no secrets): SCHOLARCHAIN_EXPERIMENT_ID, SCHOLARCHAIN_EXPERIMENT_RUN_DIR,
# SCHOLARCHAIN_ENVIRONMENT, AWS_REGION, SCHOLARCHAIN_BASE_URL (the ALB URL). Secrets the program
# needs (for example SCHOLARCHAIN_API_TOKEN) come from the human's shell, never from the manifest.
#
# Record: target/experiments/<id>/<stamp>/run-record.txt with the commit SHA, manifest SHA-256,
# resource limits, start and end times (UTC, ISO-8601), Region, exit code, and the metric locations
# (CloudWatch dashboard, log-metric namespace, service log groups, ECS cluster, run directory);
# the program's output is in run.log beside it.
#
# Usage: scripts/run-experiment.sh --manifest experiments/<...>.json [--env NAME] [--region REGION]
#                                  [--dry-run] [--help]
#   --dry-run   validate the manifest and print the command; run nothing and call no AWS API
#
# Prerequisites: jq, git, Terraform (outputs from the local state), an applied environment.
# Step markers: "[run-experiment] STEP NN:". Exit codes: 0 the program exited 0, 1 the program
# failed, 2 usage, 3 refused, 4 precondition, 5 the program hit its time limit.

set -Eeuo pipefail

# shellcheck source=scripts/lib/common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"
sc_init "run-experiment"

usage() { sc_usage "${BASH_SOURCE[0]}"; }

MANIFEST=""
ENV_NAME="course"
REGION_FLAG=""
DRY=0
while (($# > 0)); do
  case $1 in
    -h | --help)
      usage
      exit 0
      ;;
    --dry-run) DRY=1 ;;
    --manifest)
      [[ $# -ge 2 ]] || sc_die 2 "--manifest needs a path"
      MANIFEST=$2
      shift
      ;;
    --env)
      [[ $# -ge 2 ]] || sc_die 2 "--env needs a name"
      ENV_NAME=$2
      shift
      ;;
    --region)
      [[ $# -ge 2 ]] || sc_die 2 "--region needs a value"
      REGION_FLAG=$2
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
[[ -n $MANIFEST ]] || sc_die 2 "--manifest is required"

cd "$SC_REPO_ROOT"
TF_DIR="$(sc_tf_dir "$ENV_NAME")"
EXP_ROOT="$(realpath -m "${SC_REPO_ROOT}/experiments")"
LOAD_ROOT="$(realpath -m "${SC_REPO_ROOT}/load-tests")"

sc_step "manifest checks"
sc_require_cmd jq git
[[ -f $MANIFEST ]] || sc_die 4 "manifest ${MANIFEST} not found"
MANIFEST_REAL="$(realpath "$MANIFEST")"
[[ $MANIFEST_REAL == "${EXP_ROOT}/"* ]] || sc_die 3 "refused: the manifest is outside experiments/ (${MANIFEST_REAL#"${SC_REPO_ROOT}"/})"
jq -e . "$MANIFEST_REAL" >/dev/null || sc_die 2 "the manifest is not valid JSON"
[[ $(jq -r '.schemaVersion // empty' "$MANIFEST_REAL") == experiment-manifest-v1 ]] || sc_die 2 "schemaVersion must be experiment-manifest-v1"
EXP_ID="$(jq -r '.id // empty' "$MANIFEST_REAL")"
[[ $EXP_ID =~ ^[a-z0-9][a-z0-9-]{0,63}$ ]] || sc_die 2 "id must be lower-case letters, digits and hyphens"
MAX_MIN="$(jq -r '.limits.maxMinutes // empty' "$MANIFEST_REAL")"
if ! { [[ $MAX_MIN =~ ^[0-9]{1,3}$ ]] && ((MAX_MIN >= 1 && MAX_MIN <= 240)); }; then sc_die 2 "limits.maxMinutes must be 1..240"; fi
mapfile -t CMD < <(jq -r '.command[]? | strings' "$MANIFEST_REAL")
((${#CMD[@]} > 0)) || sc_die 2 "command must be a non-empty array of strings"
[[ $(jq -r '.command | length' "$MANIFEST_REAL") == "${#CMD[@]}" ]] || sc_die 2 "command must contain only strings"
PROG_REAL="$(realpath -m "${SC_REPO_ROOT}/${CMD[0]}")"
if [[ $PROG_REAL != "${EXP_ROOT}/"* && $PROG_REAL != "${LOAD_ROOT}/"* ]]; then
  sc_die 3 "refused: the command's program must be under experiments/ or load-tests/ (got ${CMD[0]})"
fi
[[ -f $PROG_REAL ]] || sc_refuse 4 "program ${CMD[0]} not found"
CMD[0]="$PROG_REAL"
MANIFEST_SHA="$(sc_sha256 "$MANIFEST_REAL")"
LIMITS="$(jq -c '.limits' "$MANIFEST_REAL")"
sc_log "experiment ${EXP_ID}: $(jq -r '.description // ""' "$MANIFEST_REAL")"
sc_log "manifest ${MANIFEST_REAL#"${SC_REPO_ROOT}"/} sha256 ${MANIFEST_SHA}; limits ${LIMITS}"

sc_step "commit and environment"
GIT_SHA="$(sc_git_sha)"
sc_log "commit: ${GIT_SHA}"
sc_require_clean_tree "an experiment run"
if ! sc_tf_load_outputs "$TF_DIR" && ! ((SC_DRY_RUN)); then
  sc_die 4 "no Terraform outputs for ${ENV_NAME}: the environment must be applied first"
fi
sc_resolve_region "$REGION_FLAG"
BASE_URL="$(sc_tf_get '.alb_https_url.value' '<terraform output alb_https_url>')"
DASHBOARD="$(sc_tf_get '.dashboard_name.value' '<terraform output dashboard_name>')"
NAMESPACE="$(sc_tf_get '.log_metric_namespace.value' '<terraform output log_metric_namespace>')"
CLUSTER="$(sc_tf_get '.ecs_cluster_name.value' '<terraform output ecs_cluster_name>')"
LOG_GROUPS="<terraform output log_group_names>"
[[ -n $SC_TF_OUT ]] && LOG_GROUPS="$(jq -r '.log_group_names.value | to_entries | map("\(.key)=\(.value)") | join(",")' <<<"$SC_TF_OUT")"
STAMP="$(sc_stamp)"
RUN_DIR="target/experiments/${EXP_ID}/${STAMP}"

sc_step "run (timeout ${MAX_MIN} min)"
RUN_ENV=(SCHOLARCHAIN_EXPERIMENT_ID="$EXP_ID" SCHOLARCHAIN_EXPERIMENT_RUN_DIR="${SC_REPO_ROOT}/${RUN_DIR}"
  SCHOLARCHAIN_ENVIRONMENT="$ENV_NAME" AWS_REGION="$SC_AWS_REGION" SCHOLARCHAIN_BASE_URL="$BASE_URL")
if ((SC_DRY_RUN)); then
  sc_run mkdir -p "$RUN_DIR"
  sc_run env "${RUN_ENV[@]}" timeout --kill-after=30 "$((MAX_MIN * 60))" "${CMD[@]}"
  sc_log "RESULT: DRY RUN (the experiment was not run)"
  exit 0
fi
mkdir -p "$RUN_DIR"
START_UTC="$(sc_utc)"
sc_log "RUN: $(sc_quote env "${RUN_ENV[@]}" timeout --kill-after=30 "$((MAX_MIN * 60))" "${CMD[@]}") | tee ${RUN_DIR}/run.log"
set +e
env "${RUN_ENV[@]}" timeout --kill-after=30 "$((MAX_MIN * 60))" "${CMD[@]}" 2>&1 | tee "${RUN_DIR}/run.log"
rc=${PIPESTATUS[0]}
set -e
END_UTC="$(sc_utc)"

sc_step "record"
{
  printf 'experiment_id=%s\nmanifest=%s\nmanifest_sha256=%s\ncommit=%s\n' "$EXP_ID" "${MANIFEST_REAL#"${SC_REPO_ROOT}"/}" "$MANIFEST_SHA" "$GIT_SHA"
  printf 'limits=%s\nenvironment=%s\nregion=%s\n' "$LIMITS" "$ENV_NAME" "$SC_AWS_REGION"
  printf 'start_utc=%s\nend_utc=%s\nexit_code=%s\n' "$START_UTC" "$END_UTC" "$rc"
  printf 'metrics_dashboard=%s\nmetrics_namespace=%s\necs_cluster=%s\nlog_groups=%s\n' "$DASHBOARD" "$NAMESPACE" "$CLUSTER" "$LOG_GROUPS"
  printf 'metrics_declared=%s\nrun_dir=%s\n' "$(jq -c '.metrics // []' "$MANIFEST_REAL")" "$RUN_DIR"
} >"${RUN_DIR}/run-record.txt"
cat "${RUN_DIR}/run-record.txt"
if ((rc == 124 || rc == 137)); then
  sc_log "RESULT: TIME LIMIT (${MAX_MIN} min) reached"
  exit 5
fi
if ((rc != 0)); then
  sc_log "RESULT: FAILED (exit ${rc})"
  exit 1
fi
sc_log "RESULT: OK. Record: ${RUN_DIR}/run-record.txt"
exit 0
