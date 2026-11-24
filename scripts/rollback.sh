#!/usr/bin/env bash
# scripts/rollback.sh -- redeploys the previous recorded ECS task definition revisions.
# Owner: infra-engineer. Executed only by deploy-engineer after human approval (/rollback;
# docs/agents.md decision 19). It runs no Terraform command and destroys nothing.
#
# It reads previous.json from a deploy record written by scripts/deploy.sh (the revisions that were
# running before that deploy) and, one service at a time, updates the service to that revision and
# waits for it to stabilize (bounded). Services are rolled one at a time, so at most one service
# runs two task sets at once (Fargate vCPU quota, resume 01 ruling R2).
#
# After a rollback the Terraform state still names the newer revisions: the next scripts/plan.sh
# shows the services changing back. Fix forward with a new commit, package, plan and deploy.
#
# Usage: scripts/rollback.sh --approved-by-human NAME [--env NAME] [--deploy-record DIR]
#                            [--timeout-seconds N] [--dry-run] [--help]
#   --approved-by-human NAME  the human who approved this rollback (recorded; required)
#   --env NAME                environment (default course)
#   --deploy-record DIR       deploy record directory (default: the one named in
#                             target/release/<env>-latest-deploy)
#   --timeout-seconds N       stabilization bound per service (default 600)
#   --dry-run                 print every command and exit 0 without calling AWS
#
# Prerequisites: the AWS CLI v2, jq, Terraform (to read the local state's outputs), and the
# bootstrap identity's credentials in this shell. Step markers: "[rollback] STEP NN:".
# Exit codes: 0 rolled back, 2 usage, 3 refused, 4 precondition, 5 timeout, 6 update failed.

set -Eeuo pipefail

# shellcheck source=scripts/lib/common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"
sc_init "rollback"

usage() { sc_usage "${BASH_SOURCE[0]}"; }

ENV_NAME="course"
APPROVER=""
DEPLOY_DIR=""
WAIT_LIMIT=600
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
    --approved-by-human)
      [[ $# -ge 2 ]] || sc_die 2 "--approved-by-human needs a name"
      APPROVER=$2
      shift
      ;;
    --deploy-record)
      [[ $# -ge 2 ]] || sc_die 2 "--deploy-record needs a directory"
      DEPLOY_DIR=$2
      shift
      ;;
    --timeout-seconds)
      [[ $# -ge 2 && $2 =~ ^[0-9]{2,5}$ ]] || sc_die 2 "--timeout-seconds needs a number"
      WAIT_LIMIT=$2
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
STAMP="$(sc_stamp)"

sc_step "preflight"
sc_require_cmd aws jq terraform
[[ $APPROVER =~ ^[A-Za-z][A-Za-z0-9\ ._@-]{1,63}$ ]] || sc_refuse 3 "--approved-by-human NAME is required (the human who approved this rollback)"
if [[ -z $DEPLOY_DIR ]]; then
  POINTER="target/release/${ENV_NAME}-latest-deploy"
  if [[ -f $POINTER ]]; then DEPLOY_DIR="$(head -n 1 "$POINTER")"; else
    sc_refuse 4 "no deploy record pointer ${POINTER}; pass --deploy-record"
    DEPLOY_DIR="<deploy record directory>"
  fi
fi
DEPLOY_DIR="$(realpath -m "$DEPLOY_DIR")"
PREV="${DEPLOY_DIR}/previous.json"
if [[ -f $PREV ]]; then
  N_PREV="$(jq 'length' "$PREV")"
  ((N_PREV > 0)) || sc_refuse 4 "the deploy record has no previous revisions (it was the first deploy): nothing to roll back to"
  sc_log "previous revisions from ${PREV#"${SC_REPO_ROOT}"/}:"
  jq -r '.[] | "  \(.service): \(.task_definition)"' "$PREV"
else
  sc_refuse 4 "previous.json not found in ${DEPLOY_DIR#"${SC_REPO_ROOT}"/}"
fi
REC_REGION=""
[[ -f ${DEPLOY_DIR}/deploy-record.txt ]] && REC_REGION="$(sc_record_get region "${DEPLOY_DIR}/deploy-record.txt")"

sc_step "Region, account and cluster"
if ! sc_tf_load_outputs "$TF_DIR" && ! ((SC_DRY_RUN)); then
  sc_die 4 "no Terraform outputs for ${ENV_NAME}"
fi
sc_resolve_region "$REC_REGION"
sc_log "account: $(sc_account_masked)"
CLUSTER="$(sc_tf_get '.ecs_cluster_name.value' '<terraform output ecs_cluster_name>')"
sc_log "cluster: ${CLUSTER}; approved by: ${APPROVER:-<missing>}"

sc_step "roll back one service at a time"
OUT="${DEPLOY_DIR}/rollback-${STAMP}.tsv"
((SC_DRY_RUN)) || printf 'service\tfrom\tto\tresult\n' >"$OUT"
if [[ -f $PREV ]]; then
  mapfile -t ROWS < <(jq -r '.[] | "\(.service)\t\(.task_definition)"' "$PREV")
else
  ROWS=($'<service>\t<family:revision>')
fi
for row in "${ROWS[@]}"; do
  svc="${row%%$'\t'*}"
  td="${row#*$'\t'}"
  current="<current>"
  if ! ((SC_DRY_RUN)); then
    current="$(sc_ecs_describe "$CLUSTER" "$svc" | jq -r '.services[0].taskDefinition | split("/") | last')"
    if [[ $current == "$td" ]]; then
      sc_log "${svc}: already on ${td}; skipped"
      printf '%s\t%s\t%s\t%s\n' "$svc" "$current" "$td" "already-current" >>"$OUT"
      continue
    fi
  fi
  sc_log "${svc}: ${current} -> ${td}"
  sc_aws 120 ecs update-service --cluster "$CLUSTER" --service "$svc" --task-definition "$td" \
    --query 'service.serviceName' --output text
  rc=0
  sc_ecs_wait_stable "$CLUSTER" "$WAIT_LIMIT" "$svc" || rc=$?
  if ((rc != 0)); then
    ((SC_DRY_RUN)) || printf '%s\t%s\t%s\t%s\n' "$svc" "$current" "$td" "failed-${rc}" >>"$OUT"
    sc_die "$rc" "${svc} did not stabilize on ${td}; stop and route to incident-responder"
  fi
  ((SC_DRY_RUN)) || printf '%s\t%s\t%s\t%s\n' "$svc" "$current" "$td" "stable" >>"$OUT"
done

sc_step "result"
if ((SC_DRY_RUN)); then
  sc_log "RESULT: DRY RUN (nothing was changed)"
  exit 0
fi
printf 'approved_by=%s\nrolled_back_utc=%s\nregion=%s\n' "$APPROVER" "$(sc_utc)" "$SC_AWS_REGION" >>"$OUT.meta"
cat "$OUT"
sc_log "RESULT: ROLLED BACK. Record: ${OUT#"${SC_REPO_ROOT}"/}. Terraform state now differs from the running revisions (fix forward)."
exit 0
