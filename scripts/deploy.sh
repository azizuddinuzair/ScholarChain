#!/usr/bin/env bash
# scripts/deploy.sh -- applies exactly one human-approved plan file. Owner: infra-engineer.
# Run only by deploy-engineer or the human, after human approval of the plan (docs/agents.md
# section 8, items 4 and 5). It never plans, never destroys outside the approved plan, and never
# applies anything except the recorded plan file.
#
# Refusals (exit 3), all checked before anything changes:
#   - the working tree is dirty;
#   - --approved-plan-sha256 is missing or differs from the SHA-256 of the recorded plan file or
#     from the plan record's plan_sha256;
#   - the plan's commit differs from HEAD, or the plan was made on a dirty tree;
#   - a full-stage plan was made without an image tags file (placeholder images);
#   - the caller's account (last four digits) or Region differs from the plan record;
#   - a service is running above its baseline task count (min_tasks): a rolling deploy at scale
#     could exceed the Fargate vCPU quota (resume 01 ruling R2). At baseline, every service rolling
#     at once needs at most 2 x 1.0 = 2.0 vCPU of the 4 vCPU quota.
#
# Steps:
#   01 preflight and refusals
#   02 identity check (read-only STS call) and baseline check (read-only ECS describe)
#   03 record the previous task definition revisions (family:revision) for scripts/rollback.sh
#   04 terraform apply of exactly the recorded plan file (output shown and kept in the deploy record)
#   05 wait for the ECS services to stabilize (bounded by --timeout-seconds; circuit-breaker failure
#      is reported with the last service events)
#   06 record deployed task definition revisions and image digests under
#      target/release/deploy-<stamp>/ and point target/release/<env>-latest-deploy at it
#
# Usage: scripts/deploy.sh --approved-plan-sha256 HEX [--env NAME] [--plan-record PATH]
#                          [--timeout-seconds N] [--dry-run] [--help]
#   --approved-plan-sha256 HEX  the SHA-256 the human approved (printed by scripts/plan.sh)
#   --env NAME                  environment (default course)
#   --plan-record PATH          plan record (default target/terraform/<env>-latest.plan-record)
#   --timeout-seconds N         bound for the ECS stabilization wait (default 900)
#   --dry-run                   print every command and exit 0 without calling Terraform or AWS
#
# Prerequisites: Terraform, the AWS CLI v2, jq, git, sha256sum, and the bootstrap identity's AWS
# credentials in this shell. Records hold family:revision and repository:tag@digest, never ARNs
# with the account ID. Step markers: "[deploy] STEP NN:". Exit codes: 0 deployed, 2 usage,
# 3 refused, 4 precondition, 5 stabilization timeout, 6 apply or rollout failed.

set -Eeuo pipefail

# shellcheck source=scripts/lib/common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"
sc_init "deploy"

usage() { sc_usage "${BASH_SOURCE[0]}"; }

ENV_NAME="course"
RECORD=""
APPROVED=""
WAIT_LIMIT=900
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
    --plan-record)
      [[ $# -ge 2 ]] || sc_die 2 "--plan-record needs a path"
      RECORD=$2
      shift
      ;;
    --approved-plan-sha256)
      [[ $# -ge 2 ]] || sc_die 2 "--approved-plan-sha256 needs a value"
      APPROVED=$2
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
RECORD="$(realpath -m "${RECORD:-target/terraform/${ENV_NAME}-latest.plan-record}")"
STAMP="$(sc_stamp)"
DEPLOY_DIR="${SC_REPO_ROOT}/target/release/deploy-${STAMP}"
readonly SERVICES=(query-api evidence-graph-api job-worker)

sc_step "preflight and refusals"
sc_require_cmd terraform aws jq git sha256sum
[[ $APPROVED =~ $SC_RX_SHA256 ]] || sc_refuse 3 "--approved-plan-sha256 is required (64 lower-case hex characters): the human-approved plan checksum"
sc_require_clean_tree "deploying"
HEAD_SHA="$(sc_git_sha)"
if [[ ! -f $RECORD ]]; then
  sc_refuse 4 "plan record ${RECORD#"${SC_REPO_ROOT}"/} not found (run scripts/plan.sh)"
  PLAN_FILE="<plan file>" PLAN_SHA_REC="<plan sha256>" PLAN_COMMIT="<commit>" PLAN_CLEAN="true"
  STAGE="full" PLAN_ACCOUNT="********NNNN" PLAN_REGION="<region>" PLAN_TAGS="<image tags file>"
else
  PLAN_FILE="${SC_REPO_ROOT}/$(sc_record_get plan_file "$RECORD")"
  PLAN_SHA_REC="$(sc_record_get plan_sha256 "$RECORD")"
  PLAN_COMMIT="$(sc_record_get commit "$RECORD")"
  PLAN_CLEAN="$(sc_record_get tree_clean "$RECORD")"
  STAGE="$(sc_record_get stage "$RECORD")"
  PLAN_ACCOUNT="$(sc_record_get account_masked "$RECORD")"
  PLAN_REGION="$(sc_record_get region "$RECORD")"
  PLAN_TAGS="$(sc_record_get image_tags_file "$RECORD")"
  [[ $(sc_record_get environment "$RECORD") == "$ENV_NAME" ]] || sc_refuse 3 "the plan record is for another environment"
fi
sc_log "plan record: ${RECORD#"${SC_REPO_ROOT}"/}"
sc_log "plan file:   ${PLAN_FILE#"${SC_REPO_ROOT}"/} (stage ${STAGE})"
if [[ -f $PLAN_FILE ]]; then
  PLAN_SHA_NOW="$(sc_sha256 "$PLAN_FILE")"
else
  sc_refuse 4 "plan file not found"
  PLAN_SHA_NOW="<plan sha256>"
fi
sc_log "plan SHA-256: file ${PLAN_SHA_NOW}; record ${PLAN_SHA_REC}; approved ${APPROVED:-<none>}"
[[ $PLAN_SHA_NOW == "$PLAN_SHA_REC" ]] || sc_refuse 3 "the plan file's SHA-256 differs from the plan record (the file changed after planning)"
[[ $PLAN_SHA_NOW == "$APPROVED" ]] || sc_refuse 3 "the plan file's SHA-256 differs from --approved-plan-sha256"
[[ $PLAN_COMMIT == "$HEAD_SHA" ]] || sc_refuse 3 "the plan was made at commit ${PLAN_COMMIT}, but HEAD is ${HEAD_SHA}"
[[ $PLAN_CLEAN == true ]] || sc_refuse 3 "the plan was made on a dirty tree"
if [[ $STAGE == full && -z $PLAN_TAGS ]]; then
  sc_refuse 3 "this full plan uses placeholder image tags (no image tags file); run scripts/package.sh --push and plan again"
fi

sc_step "identity and baseline checks (read-only)"
SC_AWS_REGION="$PLAN_REGION"
sc_log "Region: ${SC_AWS_REGION} (from the plan record)"
ACCOUNT_NOW="$(sc_account_masked)"
sc_log "account: now ${ACCOUNT_NOW}; plan ${PLAN_ACCOUNT}"
if ! ((SC_DRY_RUN)) && [[ $ACCOUNT_NOW != "$PLAN_ACCOUNT" ]]; then
  sc_refuse 3 "the caller's account differs from the account the plan was made in"
fi
CLUSTER=""
PREVIOUS_JSON='[]'
if sc_tf_load_outputs "$TF_DIR"; then
  TF_REGION="$(jq -r '.region.value // empty' <<<"$SC_TF_OUT")"
  if [[ -n $TF_REGION && $TF_REGION != "$SC_AWS_REGION" ]]; then
    sc_refuse 3 "the plan Region ${SC_AWS_REGION} differs from the applied environment's Region ${TF_REGION}"
  fi
  CLUSTER="$(jq -r '.ecs_cluster_name.value // empty' <<<"$SC_TF_OUT")"
fi
if ((SC_DRY_RUN)); then
  CLUSTER="<terraform output ecs_cluster_name>"
  sc_aws_capture 60 ecs describe-services --cluster "$CLUSTER" --services "${SERVICES[@]}" --output json >/dev/null
  sc_log "DRY-RUN: refuse if any service runs more tasks than its min_tasks (terraform output fargate_bounds)"
elif [[ -n $CLUSTER ]]; then
  DESC="$(sc_ecs_describe "$CLUSTER" "${SERVICES[@]}")" || sc_die 6 "cannot describe the ECS services"
  for s in "${SERVICES[@]}"; do
    running="$(jq -r --arg s "$s" '[.services[] | select(.serviceName == $s and .status == "ACTIVE")][0].runningCount // empty' <<<"$DESC")"
    min="$(jq -r --arg s "$s" '.fargate_bounds.value.services[$s].min_tasks // empty' <<<"$SC_TF_OUT")"
    if [[ -z $running ]]; then
      sc_log "${s}: no active service yet"
      continue
    fi
    sc_log "${s}: running ${running}, baseline ${min:-?}"
    if [[ -n $min ]] && ((running > min)); then
      sc_refuse 3 "${s} runs ${running} tasks, above its baseline ${min}: wait for scale-in (or end the load test) before deploying"
    fi
  done
  PREVIOUS_JSON="$(jq -c '[.services[] | select(.status == "ACTIVE") | {service: .serviceName, task_definition: (.taskDefinition | split("/") | last)}]' <<<"$DESC")"
else
  sc_log "no applied ECS cluster yet (first deploy): no baseline check and no previous revisions"
fi

sc_step "record previous task definition revisions"
sc_run mkdir -p "$DEPLOY_DIR"
if ! ((SC_DRY_RUN)); then
  jq . <<<"$PREVIOUS_JSON" >"${DEPLOY_DIR}/previous.json"
  jq -r '.[] | "  \(.service): \(.task_definition)"' <<<"$PREVIOUS_JSON"
fi

sc_step "terraform apply of exactly the approved plan file"
APPLY_CMD=(timeout 3600 terraform -chdir="$TF_DIR" apply -input=false -no-color -lock-timeout=60s "$PLAN_FILE")
if ((SC_DRY_RUN)); then
  sc_run "${APPLY_CMD[@]}"
else
  sc_log "RUN: $(sc_quote "${APPLY_CMD[@]}") | tee ${DEPLOY_DIR#"${SC_REPO_ROOT}"/}/apply.log"
  set +e
  "${APPLY_CMD[@]}" 2>&1 | tee "${DEPLOY_DIR}/apply.log"
  rc=${PIPESTATUS[0]}
  set -e
  if ((rc != 0)); then
    sc_die 6 "terraform apply failed (exit ${rc}); see ${DEPLOY_DIR#"${SC_REPO_ROOT}"/}/apply.log. Route to incident-responder; rollback only through scripts/rollback.sh after human approval"
  fi
fi

if [[ $STAGE == registries ]]; then
  sc_step "registries stage: no ECS services to wait for"
else
  sc_step "wait for the ECS services to stabilize (at most ${WAIT_LIMIT} s)"
  if ! ((SC_DRY_RUN)); then
    sc_tf_load_outputs "$TF_DIR" || sc_die 4 "no Terraform outputs after apply"
    CLUSTER="$(sc_tf_get '.ecs_cluster_name.value')"
  fi
  rc=0
  sc_ecs_wait_stable "$CLUSTER" "$WAIT_LIMIT" "${SERVICES[@]}" || rc=$?
  if ((rc != 0)); then
    sc_die "$rc" "the ECS services did not stabilize; previous revisions are in ${DEPLOY_DIR#"${SC_REPO_ROOT}"/}/previous.json"
  fi
fi

sc_step "record deployed revisions and image digests"
if ((SC_DRY_RUN)); then
  sc_aws_capture 60 ecs describe-services --cluster "$CLUSTER" --services "${SERVICES[@]}" --output json >/dev/null
  sc_aws_capture 60 ecs describe-task-definition --task-definition "<family:revision>" --query 'taskDefinition.containerDefinitions[0].image' --output text >/dev/null
  sc_aws_capture 60 ecr describe-images --repository-name "<repository>" --image-ids "imageTag=<git sha>" --query 'imageDetails[0].imageDigest' --output text >/dev/null
  sc_log "DRY-RUN: would write ${DEPLOY_DIR#"${SC_REPO_ROOT}"/}/deployed.tsv and deploy-record.txt"
  sc_log "RESULT: DRY RUN (nothing was applied)"
  exit 0
fi
{
  printf 'environment=%s\nstage=%s\ncommit=%s\nplan_sha256=%s\nplan_record=%s\n' \
    "$ENV_NAME" "$STAGE" "$HEAD_SHA" "$PLAN_SHA_NOW" "${RECORD#"${SC_REPO_ROOT}"/}"
  printf 'account_masked=%s\nregion=%s\ndeployed_utc=%s\n' "$ACCOUNT_NOW" "$SC_AWS_REGION" "$(sc_utc)"
} >"${DEPLOY_DIR}/deploy-record.txt"
if [[ $STAGE == full ]]; then
  DESC="$(sc_ecs_describe "$CLUSTER" "${SERVICES[@]}")" || sc_die 6 "cannot describe the ECS services"
  printf 'service\ttask_definition\timage\tdigest\n' >"${DEPLOY_DIR}/deployed.tsv"
  for s in "${SERVICES[@]}"; do
    td="$(jq -r --arg s "$s" '[.services[] | select(.serviceName == $s)][0].taskDefinition | split("/") | last' <<<"$DESC")"
    image="$(sc_retry 3 5 timeout 60 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 60 \
      ecs describe-task-definition --task-definition "$td" --query 'taskDefinition.containerDefinitions[0].image' --output text)"
    repo_tag="${image#*/}"
    digest="$(sc_retry 3 5 timeout 60 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 60 \
      ecr describe-images --repository-name "${repo_tag%%:*}" --image-ids "imageTag=${repo_tag##*:}" \
      --query 'imageDetails[0].imageDigest' --output text)" || digest="unknown"
    printf '%s\t%s\t%s\t%s\n' "$s" "$td" "$repo_tag" "$digest" >>"${DEPLOY_DIR}/deployed.tsv"
  done
  sc_mask <"${DEPLOY_DIR}/deployed.tsv"
fi
printf '%s\n' "${DEPLOY_DIR#"${SC_REPO_ROOT}"/}" >"${SC_REPO_ROOT}/target/release/${ENV_NAME}-latest-deploy"
cat "${DEPLOY_DIR}/deploy-record.txt"

sc_step "result"
sc_log "RESULT: DEPLOYED plan ${PLAN_SHA_NOW} at commit ${HEAD_SHA}. Record: ${DEPLOY_DIR#"${SC_REPO_ROOT}"/}"
[[ $STAGE == full ]] && sc_log "Next: scripts/smoke-test.sh --env ${ENV_NAME}"
exit 0
