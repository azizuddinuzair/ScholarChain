#!/usr/bin/env bash
# scripts/plan.sh -- terraform plan for one environment, recorded for human review. Never applies.
# Owner: infra-engineer.
#
# Steps:
#   01 preflight: tools, Git commit SHA and working-tree state (recorded; scripts/deploy.sh refuses
#      a plan made on a dirty tree), variable files
#   02 caller identity (read-only STS call; the account ID is recorded masked, last four digits)
#   03 terraform init (local backend; documented in infra/terraform/environments/<env>/backend.tf)
#   04 terraform plan -out=target/terraform/<env>-<stamp>.tfplan; the full plan output is shown on
#      the terminal and kept in target/terraform/<env>-<stamp>-plan.log (never hidden)
#   05 terraform show -no-color of the plan -> target/terraform/<env>-<stamp>-plan.txt
#   06 summary from `terraform show -json` (kept in memory only: the JSON form can hold sensitive
#      state values in clear text, so it is never written to disk): add / change / destroy /
#      replace counts, every IAM action, every stateful resource action; any destroy or replacement
#      of a stateful resource is flagged STATEFUL-DESTROY
#   07 record target/terraform/<env>-<stamp>.plan-record (plan file, plan SHA-256, commit SHA, tree
#      state, masked account, Region, stage, counts) and copy it to <env>-latest.plan-record
#
# Stages:
#   --stage full        (default) the whole environment
#   --stage registries  only the ECR repositories and their lifecycle policies (-target), so that
#                       scripts/package.sh --push has repositories before the first full plan
#
# Usage: scripts/plan.sh [--env NAME] [--var-file PATH] [--image-tags-file PATH]
#                        [--stage full|registries] [--allow-placeholder-images] [--dry-run] [--help]
#   --env NAME                  environment directory under infra/terraform/environments (default course)
#   --var-file PATH             variables file (default infra/terraform/environments/<env>/<env>.tfvars,
#                               the gitignored copy of <env>.tfvars.example)
#   --image-tags-file PATH      image tags from scripts/package.sh --push (default
#                               target/release/<HEAD>/image-tags.tfvars.json when it exists)
#   --allow-placeholder-images  allow a full plan without an image tags file (the 40-zero
#                               placeholder tags from the variables file; such a plan is for review
#                               only and scripts/deploy.sh refuses it)
#   --dry-run                   print every command and exit 0 without calling Terraform or AWS
#
# Prerequisites: Terraform (version pinned in versions.tf), jq, git, sha256sum, the AWS CLI v2, and
# the bootstrap identity's AWS credentials in this shell (terraform plan makes read-only AWS calls).
# The plan file and the plan text contain resource ARNs with the account ID; they stay under
# target/ (gitignored) and are never copied into reports. Step markers: "[plan] STEP NN:".
# Exit codes: 0 plan recorded, 2 usage, 4 precondition, 6 terraform plan failed.

set -Eeuo pipefail

# shellcheck source=scripts/lib/common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"
sc_init "plan"

usage() { sc_usage "${BASH_SOURCE[0]}"; }

ENV_NAME="course"
VAR_FILE=""
TAGS_FILE=""
STAGE="full"
ALLOW_PLACEHOLDER=0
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
    --var-file)
      [[ $# -ge 2 ]] || sc_die 2 "--var-file needs a path"
      VAR_FILE=$2
      shift
      ;;
    --image-tags-file)
      [[ $# -ge 2 ]] || sc_die 2 "--image-tags-file needs a path"
      TAGS_FILE=$2
      shift
      ;;
    --stage)
      [[ $# -ge 2 && $2 =~ ^(full|registries)$ ]] || sc_die 2 "--stage must be full or registries"
      STAGE=$2
      shift
      ;;
    --allow-placeholder-images) ALLOW_PLACEHOLDER=1 ;;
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
OUT_DIR="${SC_REPO_ROOT}/target/terraform"
PLAN_FILE="${OUT_DIR}/${ENV_NAME}-${STAMP}.tfplan"
PLAN_LOG="${OUT_DIR}/${ENV_NAME}-${STAMP}-plan.log"
PLAN_TXT="${OUT_DIR}/${ENV_NAME}-${STAMP}-plan.txt"
RECORD="${OUT_DIR}/${ENV_NAME}-${STAMP}.plan-record"
LATEST="${OUT_DIR}/${ENV_NAME}-latest.plan-record"

sc_step "preflight"
sc_require_cmd terraform jq git sha256sum aws
GIT_SHA="$(sc_git_sha)"
DIRTY="$(sc_git_dirty_count)"
TREE_CLEAN=$([[ $DIRTY == 0 ]] && echo true || echo false)
sc_log "commit: ${GIT_SHA}; working tree clean: ${TREE_CLEAN}"
[[ $TREE_CLEAN == true ]] || sc_warn "the tree is dirty (${DIRTY} paths): this plan is for review only; scripts/deploy.sh refuses it"
VAR_FILE="${VAR_FILE:-${TF_DIR}/${ENV_NAME}.tfvars}"
VAR_FILE="$(realpath -m "$VAR_FILE")"
if [[ ! -f $VAR_FILE ]]; then
  sc_refuse 4 "variables file ${VAR_FILE#"${SC_REPO_ROOT}"/} not found (copy ${ENV_NAME}.tfvars.example to ${ENV_NAME}.tfvars and set the window values)"
fi
DEFAULT_TAGS="${SC_REPO_ROOT}/target/release/${GIT_SHA}/image-tags.tfvars.json"
if [[ -z $TAGS_FILE && -f $DEFAULT_TAGS ]]; then TAGS_FILE=$DEFAULT_TAGS; fi
VAR_ARGS=("-var-file=${VAR_FILE}")
if [[ -n $TAGS_FILE ]]; then
  TAGS_FILE="$(realpath -m "$TAGS_FILE")"
  [[ -f $TAGS_FILE ]] || sc_refuse 4 "image tags file ${TAGS_FILE} not found"
  VAR_ARGS+=("-var-file=${TAGS_FILE}")
  jq -e --arg s "$GIT_SHA" '[.image_tags[]?] | length > 0 and all(. == $s)' "$TAGS_FILE" >/dev/null 2>&1 || sc_refuse 3 "the image tags in ${TAGS_FILE#"${SC_REPO_ROOT}"/} are not all the plan's commit ${GIT_SHA} (review m1: images of another commit would be recorded as this commit)"
  sc_log "image tags: ${TAGS_FILE#"${SC_REPO_ROOT}"/}"
elif [[ $STAGE == full ]]; then
  if ((ALLOW_PLACEHOLDER)); then
    sc_warn "no image tags file: the plan uses the variables file's image_tags (review only; deploy.sh refuses it)"
  else
    sc_refuse 4 "no image tags file for a full plan: run scripts/package.sh --push first, or pass --allow-placeholder-images for a review-only plan"
  fi
fi
TARGET_ARGS=()
if [[ $STAGE == registries ]]; then
  TARGET_ARGS=("-target=module.data.aws_ecr_repository.service" "-target=module.data.aws_ecr_lifecycle_policy.service")
  sc_log "stage registries: -target limits the plan to the ECR repositories and lifecycle policies"
fi
sc_run mkdir -p "$OUT_DIR"

sc_step "caller identity (read-only; account masked)"
# The Region of the caller-identity call: the variables file's aws_region (a plain HCL assignment).
VAR_REGION="$(sed -nE 's/^[[:space:]]*aws_region[[:space:]]*=[[:space:]]*"([a-z0-9-]+)".*/\1/p' "$VAR_FILE" 2>/dev/null | head -n 1 || true)"
if [[ -z $VAR_REGION ]]; then
  VAR_REGION="$(sed -nE '/variable "aws_region"/,/^}/ s/^[[:space:]]*default[[:space:]]*=[[:space:]]*"([a-z0-9-]+)".*/\1/p' "${TF_DIR}/variables.tf" | head -n 1)"
fi
SC_AWS_REGION="$VAR_REGION"
if [[ ! $SC_AWS_REGION =~ $SC_RX_REGION ]]; then
  sc_refuse 4 "cannot read aws_region from the variables file or the variable default"
  SC_AWS_REGION="<aws_region from the variables file>"
fi
sc_log "Region: ${SC_AWS_REGION} (variables file aws_region, else the variable default; the plan's own value is checked below)"
ACCOUNT_MASKED="$(sc_account_masked)"
sc_log "account: ${ACCOUNT_MASKED}"

sc_step "terraform init (local backend)"
sc_run timeout 600 terraform -chdir="$TF_DIR" init -input=false -no-color

sc_step "terraform plan (full output shown and kept in ${PLAN_LOG#"${SC_REPO_ROOT}"/})"
PLAN_CMD=(timeout 1800 terraform -chdir="$TF_DIR" plan -input=false -no-color -lock-timeout=60s
  "${VAR_ARGS[@]}" "${TARGET_ARGS[@]}" "-out=${PLAN_FILE}")
if ((SC_DRY_RUN)); then
  sc_run "${PLAN_CMD[@]}"
else
  sc_log "RUN: $(sc_quote "${PLAN_CMD[@]}") | tee ${PLAN_LOG#"${SC_REPO_ROOT}"/}"
  set +e
  "${PLAN_CMD[@]}" 2>&1 | tee "$PLAN_LOG"
  rc=${PIPESTATUS[0]}
  set -e
  ((rc == 0)) || sc_die 6 "terraform plan failed (exit ${rc}); see ${PLAN_LOG#"${SC_REPO_ROOT}"/}"
fi

sc_step "terraform show (plan text)"
if ((SC_DRY_RUN)); then
  sc_run timeout 300 terraform -chdir="$TF_DIR" show -no-color "$PLAN_FILE"
else
  timeout 300 terraform -chdir="$TF_DIR" show -no-color "$PLAN_FILE" >"$PLAN_TXT"
  sc_log "plan text: ${PLAN_TXT#"${SC_REPO_ROOT}"/} ($(wc -l <"$PLAN_TXT") lines)"
fi

# jq program over `terraform show -json`: only addresses, types, actions and the region variable
# leave it; no attribute value is printed.
read -r -d '' SUMMARY_JQ <<'JQ' || true
def acts: .change.actions;
def kind: (acts) as $a |
  if $a == ["create"] then "add"
  elif $a == ["update"] then "change"
  elif $a == ["delete"] then "destroy"
  elif ($a == ["delete","create"] or $a == ["create","delete"]) then "replace"
  else "other" end;
def stateful: .type as $t | [
  "aws_s3_bucket","aws_s3_bucket_versioning","aws_dynamodb_table","aws_neptune_cluster",
  "aws_neptune_cluster_instance","aws_neptune_cluster_snapshot","aws_ecr_repository","aws_sqs_queue",
  "aws_cloudwatch_log_group","aws_s3vectors_vector_bucket","aws_s3vectors_index","tls_private_key",
  "aws_acm_certificate"] | index($t) != null;
[.resource_changes[]? | select(.mode == "managed") | select(acts != ["no-op"] and acts != ["read"])] as $rc |
{
  errored: (.errored // false),
  applyable: (.applyable // true),
  region: (.variables.aws_region.value // ""),
  add: ([$rc[] | select(kind == "add")] | length),
  change: ([$rc[] | select(kind == "change")] | length),
  destroy: ([$rc[] | select(kind == "destroy")] | length),
  replace: ([$rc[] | select(kind == "replace")] | length),
  iam: [$rc[] | select(.type | startswith("aws_iam_")) | "\(kind) \(.address)"],
  stateful: [$rc[] | select(stateful) | "\(kind) \(.address)"],
  stateful_destroy: [$rc[] | select(stateful) | select(kind == "destroy" or kind == "replace") | "\(kind) \(.address)"],
  by_type: ([$rc[] | "\(kind) \(.type)"] | group_by(.) | map("\(length) x \(.[0])"))
}
JQ

sc_step "summary (add / change / destroy, IAM, stateful)"
if ((SC_DRY_RUN)); then
  sc_run timeout 300 terraform -chdir="$TF_DIR" show -json "$PLAN_FILE"
  sc_log "DRY-RUN: the JSON is piped to jq in memory (never written to disk) for the counts, IAM and stateful lists"
  SUMMARY='{"errored":false,"applyable":true,"region":"<region>","add":0,"change":0,"destroy":0,"replace":0,"iam":[],"stateful":[],"stateful_destroy":[],"by_type":[]}'
else
  SUMMARY="$(timeout 300 terraform -chdir="$TF_DIR" show -json "$PLAN_FILE" | jq -c "$SUMMARY_JQ")" ||
    sc_die 6 "cannot summarize the plan"
fi
ERRORED="$(jq -r '.errored' <<<"$SUMMARY")"
APPLYABLE="$(jq -r '.applyable' <<<"$SUMMARY")"
PLAN_REGION="$(jq -r '.region' <<<"$SUMMARY")"
ADD="$(jq -r '.add' <<<"$SUMMARY")"
CHANGE="$(jq -r '.change' <<<"$SUMMARY")"
DESTROY="$(jq -r '.destroy' <<<"$SUMMARY")"
REPLACE="$(jq -r '.replace' <<<"$SUMMARY")"
sc_log "Plan: ${ADD} to add, ${CHANGE} to change, ${DESTROY} to destroy, ${REPLACE} to replace (destroy and create)"
sc_log "resources by action and type:"
jq -r '.by_type[] | "  " + .' <<<"$SUMMARY"
sc_log "IAM actions ($(jq -r '.iam | length' <<<"$SUMMARY")):"
jq -r '.iam[] | "  " + .' <<<"$SUMMARY"
sc_log "stateful resource actions ($(jq -r '.stateful | length' <<<"$SUMMARY")):"
jq -r '.stateful[] | "  " + .' <<<"$SUMMARY"
N_STATEFUL_DESTROY="$(jq -r '.stateful_destroy | length' <<<"$SUMMARY")"
if ((N_STATEFUL_DESTROY > 0)); then
  jq -r '.stateful_destroy[] | "STATEFUL-DESTROY: " + .' <<<"$SUMMARY" >&2
  sc_warn "${N_STATEFUL_DESTROY} stateful resource(s) would be destroyed or replaced: review each before approving"
fi
if [[ $ERRORED == true || $APPLYABLE != true ]]; then
  sc_die 6 "the plan is errored or not applyable; it must not be approved"
fi
if [[ -n $PLAN_REGION && $PLAN_REGION != "$SC_AWS_REGION" ]] && ! ((SC_DRY_RUN)); then
  sc_die 6 "plan Region ${PLAN_REGION} differs from the caller-identity Region ${SC_AWS_REGION}"
fi

sc_step "record"
if ((SC_DRY_RUN)); then
  sc_run sha256sum "$PLAN_FILE"
  sc_log "DRY-RUN: would write ${RECORD#"${SC_REPO_ROOT}"/} and copy it to ${LATEST#"${SC_REPO_ROOT}"/}"
  sc_log "RESULT: DRY RUN (no plan was made)"
  exit 0
fi
PLAN_SHA="$(sc_sha256 "$PLAN_FILE")"
{
  printf 'environment=%s\n' "$ENV_NAME"
  printf 'stage=%s\n' "$STAGE"
  printf 'plan_file=%s\n' "${PLAN_FILE#"${SC_REPO_ROOT}"/}"
  printf 'plan_sha256=%s\n' "$PLAN_SHA"
  printf 'plan_text=%s\n' "${PLAN_TXT#"${SC_REPO_ROOT}"/}"
  printf 'plan_log=%s\n' "${PLAN_LOG#"${SC_REPO_ROOT}"/}"
  printf 'commit=%s\n' "$GIT_SHA"
  printf 'tree_clean=%s\n' "$TREE_CLEAN"
  printf 'account_masked=%s\n' "$ACCOUNT_MASKED"
  printf 'region=%s\n' "$SC_AWS_REGION"
  printf 'var_file=%s\n' "${VAR_FILE#"${SC_REPO_ROOT}"/}"
  printf 'image_tags_file=%s\n' "${TAGS_FILE:+${TAGS_FILE#"${SC_REPO_ROOT}"/}}"
  printf 'add=%s\nchange=%s\ndestroy=%s\nreplace=%s\n' "$ADD" "$CHANGE" "$DESTROY" "$REPLACE"
  printf 'iam_actions=%s\n' "$(jq -r '.iam | length' <<<"$SUMMARY")"
  printf 'stateful_destroy=%s\n' "$N_STATEFUL_DESTROY"
  printf 'created_utc=%s\n' "$(sc_utc)"
} >"$RECORD"
cp "$RECORD" "$LATEST"
cat "$RECORD"

sc_step "result"
sc_log "RESULT: PLAN RECORDED. Nothing was applied."
sc_log "Review ${PLAN_TXT#"${SC_REPO_ROOT}"/}; to apply exactly this plan after approval:"
sc_log "  scripts/deploy.sh --env ${ENV_NAME} --plan-record ${RECORD#"${SC_REPO_ROOT}"/} --approved-plan-sha256 ${PLAN_SHA}"
exit 0
