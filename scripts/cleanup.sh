#!/usr/bin/env bash
# scripts/cleanup.sh -- removes one course environment. Owner: infra-engineer.
# Run ONLY by explicit human invocation (docs/agents.md section 8, item 2; executed through
# deploy-engineer's /cleanup gate or by the human). Two separate invocations are required:
#
#   1. scripts/cleanup.sh --list [--env NAME]
#      Read-only. Inventories every resource it would remove: the Terraform-managed addresses of
#      the environment, every resource tagged Project=<project> and Environment=<env> (Resource
#      Groups Tagging API), active EMR clusters named <prefix>-*, ACTIVE ECS task definition
#      revisions of the <prefix>-* families (kept by skip_destroy for rollback), and the SSM
#      parameters named by the ssm_parameter_names output (metadata only; values are never read).
#      Writes target/cleanup/<env>-<stamp>.inventory.txt (account IDs masked), prints it and its
#      SHA-256. Bucket object and version counts are printed and written to a .counts.txt beside
#      it; they are not part of the hashed inventory, because log delivery keeps adding objects.
#
#   2. scripts/cleanup.sh --confirm <SHA-256 printed by step 1> [--env NAME] [--var-file PATH]
#                         [--evidence-local-root DIR]
#      A SHA-256 that matches no inventory file from a prior --list run exits 3 at once, also
#      with --dry-run (repair 01 ruling R1). Otherwise it refuses (exit 3) unless: a fresh
#      inventory taken now has the same SHA-256 (nothing was added or removed since);
#      archive-evidence has run after the latest deploy, graph load, pipeline, smoke and experiment
#      records (a newer evidence/<stamp>/MANIFEST.tsv; a missing record folder counts as no
#      record); no project EMR cluster is active. Then, BEFORE anything is deleted:
#        - destroy safety (ruling R2): the applied Terraform outputs show cleanup_mode = true and
#          the derived settings (deletion protection off, Neptune skip_final_snapshot on, ECR force
#          delete on); the state shows the same on the Neptune cluster, every DynamoDB table, the
#          ALB and every ECR repository; and read-only describe calls show deletion protection off
#          on the Neptune cluster, every DynamoDB table and the ALB. Any other value refuses (exit
#          3) and nothing is changed;
#        - evidence (ruling R3): every object in the evidence bucket is listed in a committed
#          evidence/<stamp>/MANIFEST.tsv (or is that stamp's manifest/ copy), and every listed file
#          of the local copy (SUMMARY.txt local_copy_dir, or --evidence-local-root DIR/<stamp>)
#          has the manifest's SHA-256. Otherwise it refuses (exit 3) and nothing is changed.
#      Then:
#        a. empties every project bucket (the evidence bucket included: its local copy is
#           verified), all object versions and delete markers included (list-object-versions,
#           delete-objects in batches of at most 1000, bounded loop). A bucket that no longer
#           exists (NoSuchBucket) counts as empty, not as a failure (Phase 14 repair: window 1's
#           retry stopped on the buckets that the first destroy attempt had already removed);
#        b. terraform plan -destroy to target/cleanup/<env>-<stamp>/destroy-N.tfplan (full output
#           shown and kept), then empties the logs bucket again immediately before the apply (ALB
#           access logs and VPC flow logs keep arriving until the load balancer and the VPC are
#           gone; window 1 failed on BucketNotEmpty for it), then terraform apply of exactly that
#           destroy plan. At most 3 attempts; before each retry every bucket is emptied again
#           (buckets already destroyed are skipped). If every attempt fails, it prints the
#           remaining state addresses and the manual commands, and exits 6;
#        c. deregisters the leftover ACTIVE task definition revisions of the project's task
#           definition families (the exact family names read from the state before the destroy;
#           fallback: families named <prefix>-*), lists them again and exits 6 if any revision is
#           still ACTIVE; then deletes every INACTIVE revision of the same families;
#        d. reports each ECR repository (names read from the state before the destroy) as
#           destroyed (RepositoryNotFoundException) or STILL EXISTS (read-only describe call);
#        e. deletes the SSM parameters named by ssm_parameter_names (by name; never read);
#        f. writes the after inventory with the line "S3 copy removed at cleanup; local copy
#           verified" and its times, the ECR result line, its SHA-256, and prints what remains.
#      Missing Terraform outputs (for example after a destroy that stopped part way, which removes
#      the root outputs first): the script prints the addresses `terraform state list` still shows
#      (also written to target/cleanup/<env>-<stamp>.remaining-state.txt) and the manual commands,
#      and exits 4 without changing anything.
#      Stateful deletion settings come from the applied variables: the course tfvars sets
#      cleanup_mode = true from the first apply (no deletion protection, no final Neptune
#      snapshot, ECR force delete). Persistent-environment defaults stay protective, and with them
#      this script refuses before it deletes anything.
#
# Usage: scripts/cleanup.sh (--list | --confirm SHA256) [--env NAME] [--region REGION]
#                           [--var-file PATH] [--image-tags-file PATH]
#                           [--evidence-local-root DIR] [--dry-run] [--help]
#   --evidence-local-root DIR  root of the local evidence copies (default: the local_copy_dir
#                              recorded in each evidence/<stamp>/SUMMARY.txt)
#   --dry-run   print every command of the chosen mode and exit 0 (a wrong --confirm SHA-256 still
#               exits 3); no AWS or Terraform call
#
# Prerequisites: Terraform, the AWS CLI v2, jq, sha256sum, the bootstrap identity's credentials,
# the local state of the environment. Step markers: "[cleanup] STEP NN:". Exit codes: 0 done,
# 2 usage, 3 refused, 4 precondition, 5 timeout, 6 a deletion or the destroy failed.

set -Eeuo pipefail

# shellcheck source=scripts/lib/common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"
# shellcheck source=scripts/lib/cleanup-lib.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/cleanup-lib.sh"
sc_init "cleanup"

usage() { sc_usage "${BASH_SOURCE[0]}"; }

MODE=""
CONFIRM=""
ENV_NAME="course"
REGION_FLAG=""
VAR_FILE=""
TAGS_FILE=""
EVID_ROOT=""
DRY=0
while (($# > 0)); do
  case $1 in
    -h | --help)
      usage
      exit 0
      ;;
    --dry-run) DRY=1 ;;
    --list) MODE="list" ;;
    --confirm)
      [[ $# -ge 2 ]] || sc_die 2 "--confirm needs the inventory SHA-256"
      MODE="confirm"
      CONFIRM=$2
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
    --evidence-local-root)
      [[ $# -ge 2 && -n $2 ]] || sc_die 2 "--evidence-local-root needs a directory"
      EVID_ROOT=$2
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
[[ -n $MODE ]] || sc_die 2 "choose --list or --confirm <sha256>"
if [[ $MODE == confirm && ! $CONFIRM =~ $SC_RX_SHA256 ]]; then
  sc_die 2 "--confirm needs the 64-character SHA-256 printed by a prior --list run"
fi

cd "$SC_REPO_ROOT"
TF_DIR="$(sc_tf_dir "$ENV_NAME")"
STAMP="$(sc_stamp)"
OUT="target/cleanup"
WORK="${OUT}/${ENV_NAME}-${STAMP}"
# Bounded destroy retries: each retry first empties the buckets again (log delivery can race).
DESTROY_ATTEMPTS=3

sc_step "preflight (mode ${MODE})"
sc_require_cmd terraform aws jq sha256sum
if ! sc_tf_load_outputs "$TF_DIR" && ! ((SC_DRY_RUN)); then
  # Phase 14 repair: guidance instead of a bare failure (window 1: the outputs were gone after the
  # first destroy attempt failed, while resources remained).
  mkdir -p "$OUT"
  cl_remaining_guidance "Terraform outputs are missing for ${ENV_NAME} (a destroy that stopped part way removes the root outputs first)." \
    "$TF_DIR" "$ENV_NAME" "$REGION_FLAG" "${VAR_FILE:-${TF_DIR#"${SC_REPO_ROOT}"/}/${ENV_NAME}.tfvars}" \
    "${WORK}.remaining-state.txt"
  sc_die 4 "no Terraform outputs for ${ENV_NAME}: see the remaining state addresses and the manual commands above; nothing was changed"
fi
if ((SC_DRY_RUN)); then
  sc_log "DRY-RUN: a live run without Terraform outputs runs only: timeout 120 terraform -chdir=${TF_DIR#"${SC_REPO_ROOT}"/} state list (read-only),"
  sc_log "DRY-RUN:   writes ${WORK}.remaining-state.txt, prints the remaining addresses and these manual commands, and exits 4:"
  cl_manual_commands "${TF_DIR#"${SC_REPO_ROOT}"/}" "${REGION_FLAG:-<region>}" "<name prefix>" "${VAR_FILE:-${TF_DIR#"${SC_REPO_ROOT}"/}/${ENV_NAME}.tfvars}"
fi
sc_resolve_region "$REGION_FLAG"
sc_log "account: $(sc_account_masked)"
PREFIX="$(sc_tf_get '.name_prefix.value' '<name prefix>')"
TAG_PROJECT="$(sc_tf_get '.default_tags.value.Project' '<Project tag>')"
TAG_ENV="$(sc_tf_get '.default_tags.value.Environment' '<Environment tag>')"
BUCKETS=()
if [[ -n $SC_TF_OUT ]]; then
  mapfile -t BUCKETS < <(jq -r '.bucket_names.value | to_entries[] | .value' <<<"$SC_TF_OUT")
else
  BUCKETS=("<data bucket>" "<rag bucket>" "<evidence bucket>" "<logs bucket>")
fi
EVIDENCE_BUCKET="$(sc_tf_get '.bucket_names.value.evidence' '<evidence bucket>')"
LOGS_BUCKET="$(sc_tf_get '.bucket_names.value.logs' '<logs bucket>')"
NEPTUNE_ID="$(sc_tf_get '.neptune_cluster_identifier.value' '<neptune cluster identifier>')"
TABLES=()
SSM_NAMES=()
if [[ -n $SC_TF_OUT ]]; then
  mapfile -t TABLES < <(jq -r '.dynamodb_table_names.value | to_entries[] | .value' <<<"$SC_TF_OUT")
  mapfile -t SSM_NAMES < <(jq -r '(.ssm_parameter_names.value // {}) | to_entries[] | .value' <<<"$SC_TF_OUT")
else
  TABLES=("<dynamodb table (each)>")
  SSM_NAMES=("<ssm parameter name (each)>")
fi
sc_log "prefix ${PREFIX}; tags Project=${TAG_PROJECT} Environment=${TAG_ENV}; buckets: ${BUCKETS[*]}"
sc_log "evidence bucket ${EVIDENCE_BUCKET}; Neptune cluster ${NEPTUNE_ID}; ${#TABLES[@]} DynamoDB tables; SSM parameters: ${SSM_NAMES[*]:-none}"
sc_run mkdir -p "$OUT"

aws_q() { timeout 120 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 60 "$@"; }

# inventory FILE -- the hashed inventory (read-only calls); account IDs masked.
inventory() {
  local file=$1
  {
    printf '# cleanup inventory: environment %s, prefix %s, region %s\n' "$ENV_NAME" "$PREFIX" "$SC_AWS_REGION"
    printf '## terraform-managed addresses\n'
    timeout 300 terraform -chdir="$TF_DIR" show -json -no-color |
      jq -r '[.values.root_module | recurse(.child_modules[]?) | .resources[]? | select(.mode == "managed") | .address] | sort[]'
    printf '## tagged resources (Project=%s, Environment=%s)\n' "$TAG_PROJECT" "$TAG_ENV"
    sc_retry 3 5 aws_q resourcegroupstaggingapi get-resources \
      --tag-filters "Key=Project,Values=${TAG_PROJECT}" "Key=Environment,Values=${TAG_ENV}" \
      --query 'ResourceTagMappingList[].ResourceARN' --output json | jq -r 'sort[]'
    printf '## active EMR clusters named %s-*\n' "$PREFIX"
    sc_retry 3 5 aws_q emr list-clusters --active --output json |
      jq -r --arg p "${PREFIX}-" '[.Clusters[]? | select(.Name | startswith($p)) | "\(.Id) \(.Name) \(.Status.State)"] | sort[]'
    printf '## ACTIVE task definition revisions of %s-*\n' "$PREFIX"
    sc_retry 3 5 aws_q ecs list-task-definitions --family-prefix "${PREFIX}-" --status ACTIVE --output json |
      jq -r '[.taskDefinitionArns[]? | split("/") | last] | sort[]'
    printf '## SSM parameters named by ssm_parameter_names (metadata only)\n'
    if ((${#SSM_NAMES[@]} > 0)); then
      sc_retry 3 5 aws_q ssm describe-parameters \
        --parameter-filters "Key=Name,Option=Equals,Values=$(IFS=,; printf '%s' "${SSM_NAMES[*]}")" \
        --query 'Parameters[].Name' --output json | jq -r 'sort[]'
    fi
  } | sc_mask >"$file"
}

# counts FILE -- object versions and delete markers per bucket (informational, not hashed).
counts() {
  local file=$1 b n
  : >"$file"
  for b in "${BUCKETS[@]}"; do
    n="$(sc_retry 3 5 aws_q s3api list-object-versions --bucket "$b" --output json |
      jq -r '"\((.Versions // []) | length) versions, \((.DeleteMarkers // []) | length) delete markers"' 2>/dev/null || echo "unreadable")"
    printf '%s: %s\n' "$b" "$n" >>"$file"
  done
}

print_list_commands() {
  sc_log "DRY-RUN: terraform -chdir=${TF_DIR#"${SC_REPO_ROOT}"/} show -json | jq (managed addresses only; nothing else leaves memory)"
  sc_aws_capture 120 resourcegroupstaggingapi get-resources --tag-filters "Key=Project,Values=${TAG_PROJECT}" \
    "Key=Environment,Values=${TAG_ENV}" --query 'ResourceTagMappingList[].ResourceARN' --output json >/dev/null
  sc_aws_capture 120 emr list-clusters --active --output json >/dev/null
  sc_aws_capture 120 ecs list-task-definitions --family-prefix "${PREFIX}-" --status ACTIVE --output json >/dev/null
  sc_aws_capture 120 ssm describe-parameters --parameter-filters "Key=Name,Option=Equals,Values=$(IFS=,; printf '%s' "${SSM_NAMES[*]}")" \
    --query 'Parameters[].Name' --output json >/dev/null
  local b
  for b in "${BUCKETS[@]}"; do
    sc_aws_capture 120 s3api list-object-versions --bucket "$b" --output json >/dev/null
  done
}

if [[ $MODE == list ]]; then
  sc_step "inventory (read-only)"
  INV="${WORK}.inventory.txt"
  if ((SC_DRY_RUN)); then
    print_list_commands
    sc_log "DRY-RUN: would write ${INV}, ${WORK}.counts.txt and print the inventory SHA-256"
    sc_log "RESULT: DRY RUN (nothing was listed)"
    exit 0
  fi
  inventory "$INV"
  counts "${WORK}.counts.txt"
  cat "$INV"
  sc_log "bucket contents (not hashed):"
  sed 's/^/  /' "${WORK}.counts.txt"
  INV_SHA="$(sc_sha256 "$INV")"
  sc_step "result"
  sc_log "inventory: ${INV} ($(grep -cv '^#' "$INV") entries)"
  sc_log "inventory SHA-256: ${INV_SHA}"
  sc_log "RESULT: LISTED. Nothing was changed. To remove exactly this inventory, after archive-evidence:"
  sc_log "  scripts/cleanup.sh --confirm ${INV_SHA} --env ${ENV_NAME}"
  exit 0
fi

# ---- confirm mode ----------------------------------------------------------------------------
sc_step "confirmation checks"
MATCH=""
for f in "${OUT}/${ENV_NAME}"-*.inventory.txt; do
  [[ -f $f ]] || continue
  if [[ $(sc_sha256 "$f") == "$CONFIRM" ]]; then MATCH=$f; fi
done
if [[ -z $MATCH ]]; then
  # Ruling R1: a wrong checksum is a hard refusal, also in a dry run (there is no inventory to act on).
  sc_die 3 "refused: no inventory file from a prior --list run has SHA-256 ${CONFIRM}"
fi
sc_log "confirmed inventory: ${MATCH}"
if ((SC_DRY_RUN)); then
  print_list_commands
  sc_log "DRY-RUN: refuse unless a fresh inventory has SHA-256 ${CONFIRM}"
else
  inventory "${WORK}.before.txt"
  NOW_SHA="$(sc_sha256 "${WORK}.before.txt")"
  if [[ $NOW_SHA != "$CONFIRM" ]]; then
    diff "$MATCH" "${WORK}.before.txt" >&2 || true
    sc_refuse 3 "the inventory changed since the --list run (now ${NOW_SHA}); run --list again and review"
  fi
  sc_log "fresh inventory matches: ${NOW_SHA}"
fi
# Evidence must be archived after the newest run record. A missing record folder (for example
# target/experiments when no experiment ran) means no record there, not an error (ruling R1).
newest_record="$(find target/release target/pipeline target/smoke target/experiments -type f \
  \( -name deploy-record.txt -o -name load-record.txt -o -name run-record.txt -o -name results.tsv \) \
  -printf '%T@ %p\n' 2>/dev/null | sort -n | tail -n 1 || true)"
newest_evidence="$(find evidence -name MANIFEST.tsv -type f -printf '%T@ %p\n' 2>/dev/null | sort -n | tail -n 1 || true)"
sc_log "newest run record: ${newest_record:-none}; newest evidence manifest: ${newest_evidence:-none}"
if [[ -n $newest_record ]]; then
  if [[ -z $newest_evidence ]] || awk -v r="${newest_record%% *}" -v e="${newest_evidence%% *}" 'BEGIN { exit !(e < r) }'; then
    sc_refuse 3 "archive-evidence has not run after the newest run record: run scripts/archive-evidence.sh first"
  fi
else
  sc_warn "no run records found; evidence check has nothing to compare"
fi
if ! ((SC_DRY_RUN)); then
  if awk '/^## active EMR clusters/ { f = 1; next } /^##/ { f = 0 } f && /^j-/ { found = 1 } END { exit !found }' "${WORK}.before.txt"; then
    sc_refuse 3 "a project EMR cluster is active: let it finish (auto-termination) before cleanup"
  fi
fi
VAR_FILE="$(realpath -m "${VAR_FILE:-${TF_DIR}/${ENV_NAME}.tfvars}")"
[[ -f $VAR_FILE ]] || sc_refuse 4 "variables file ${VAR_FILE} not found"
VAR_ARGS=("-var-file=${VAR_FILE}")
if [[ -n $TAGS_FILE ]]; then
  VAR_ARGS+=("-var-file=$(realpath -m "$TAGS_FILE")")
fi
sc_run mkdir -p "$WORK"

# empty_all -- empties every project bucket (scripts/lib/cleanup-lib.sh: a bucket that no longer
# exists counts as empty); any other failure stops the run.
empty_all() {
  local rc=0
  cl_empty_buckets "${BUCKETS[@]}" || rc=$?
  ((rc == 0)) || sc_die "$rc" "could not empty the project buckets (see above)"
}

# destroy_once N -- plan -destroy (shown), empty the logs bucket immediately before the apply, then
# apply exactly that plan; returns the apply status.
destroy_once() {
  local n=$1 plan="${WORK}/destroy-${1}.tfplan" rc
  local planc=(timeout 1800 terraform -chdir="$TF_DIR" plan -destroy -input=false -no-color -lock-timeout=60s
    "${VAR_ARGS[@]}" "-out=${SC_REPO_ROOT}/${plan}")
  local applyc=(timeout 3600 terraform -chdir="$TF_DIR" apply -input=false -no-color -lock-timeout=60s "${SC_REPO_ROOT}/${plan}")
  if ((SC_DRY_RUN)); then
    sc_run "${planc[@]}"
    sc_log "DRY-RUN: empty the logs bucket ${LOGS_BUCKET} again, immediately before the apply:"
    cl_empty_bucket "$LOGS_BUCKET"
    sc_run "${applyc[@]}"
    return 0
  fi
  sc_log "RUN: $(sc_quote "${planc[@]}") | tee ${WORK}/destroy-plan-${n}.log"
  set +e
  "${planc[@]}" 2>&1 | tee "${WORK}/destroy-plan-${n}.log"
  rc=${PIPESTATUS[0]}
  set -e
  ((rc == 0)) || sc_die 6 "terraform plan -destroy failed (exit ${rc})"
  sc_log "destroy plan ${plan} sha256 $(sc_sha256 "$plan")"
  # ALB access logs and VPC flow logs keep arriving until the load balancer and the VPC are gone
  # (window 1: BucketNotEmpty on the logs bucket), so the logs bucket is emptied once more here.
  rc=0
  cl_empty_bucket "$LOGS_BUCKET" || rc=$?
  ((rc == 0)) || sc_die "$rc" "could not empty the logs bucket ${LOGS_BUCKET} before the apply"
  sc_log "RUN: $(sc_quote "${applyc[@]}") | tee ${WORK}/destroy-apply-${n}.log"
  set +e
  "${applyc[@]}" 2>&1 | tee "${WORK}/destroy-apply-${n}.log"
  rc=${PIPESTATUS[0]}
  set -e
  return "$rc"
}

# ---- destroy safety (ruling R2): checked before anything is deleted -----------------------------
FAMILIES=()
ECR_NAMES=()
sc_step "destroy safety: applied cleanup_mode and deletion protection (read-only)"
if ((SC_DRY_RUN)); then
  sc_log "DRY-RUN: the same state pass also records the exact aws_ecs_task_definition families and aws_ecr_repository names (each must start with ${PREFIX}- or ${PREFIX}/, else refuse)"
  sc_log "DRY-RUN: refuse unless terraform output cleanup_mode is true and stateful_safety is {deletion_protection: false, neptune_skip_final_snapshot: true, ecr_force_delete: true}"
  sc_log "DRY-RUN: terraform -chdir=${TF_DIR#"${SC_REPO_ROOT}"/} show -json | jq (in memory): refuse unless every aws_neptune_cluster has deletion_protection false and skip_final_snapshot true, every aws_dynamodb_table deletion_protection_enabled false, every aws_lb enable_deletion_protection false, every aws_ecr_repository force_delete true"
  sc_aws_capture 60 neptune describe-db-clusters --db-cluster-identifier "$NEPTUNE_ID" --query 'DBClusters[0].DeletionProtection' --output text >/dev/null
  for t in "${TABLES[@]}"; do
    sc_aws_capture 60 dynamodb describe-table --table-name "$t" --query 'Table.DeletionProtectionEnabled' --output text >/dev/null
  done
  sc_aws_capture 60 elbv2 describe-load-balancer-attributes --load-balancer-arn '<ALB ARN from the state>' \
    --query "Attributes[?Key=='deletion_protection.enabled'].Value | [0]" --output text >/dev/null
  sc_log "DRY-RUN: refuse (exit 3, nothing deleted) unless each describe call reports deletion protection false"
else
  unsafe=()
  cm="$(jq -r '.cleanup_mode.value | tostring' <<<"$SC_TF_OUT")"
  [[ $cm == true ]] || unsafe+=("terraform output cleanup_mode is ${cm} (needs true: set cleanup_mode = true in the variables file, then plan and deploy before cleanup)")
  ss="$(jq -c '.stateful_safety.value // null' <<<"$SC_TF_OUT")"
  [[ $(jq -r 'if . == null then "missing" elif .deletion_protection == false and .neptune_skip_final_snapshot == true and .ecr_force_delete == true then "ok" else "bad" end' <<<"$ss") == ok ]] ||
    unsafe+=("terraform output stateful_safety is ${ss}")
  # One pass over the state (in memory, never written): BAD lines for protective settings, the
  # ALB ARN for the live attribute check, and (Phase 14 repair) the exact task definition family
  # and ECR repository names, used after the destroy, when the state no longer has them.
  state_lines="$(timeout 300 terraform -chdir="$TF_DIR" show -json -no-color | jq -r '
    .values.root_module | recurse(.child_modules[]?) | .resources[]? | select(.mode == "managed") |
    if .type == "aws_neptune_cluster" and (.values.deletion_protection != false or .values.skip_final_snapshot != true) then "BAD " + .address + " (deletion_protection or skip_final_snapshot)"
    elif .type == "aws_dynamodb_table" and .values.deletion_protection_enabled != false then "BAD " + .address + " (deletion_protection_enabled)"
    elif .type == "aws_lb" then (if .values.enable_deletion_protection != false then "BAD " + .address + " (enable_deletion_protection)" else "ALB " + .values.arn end)
    elif .type == "aws_ecr_repository" then ((if .values.force_delete != true then "BAD " + .address + " (force_delete)" else empty end), "ECR " + .values.name)
    elif .type == "aws_ecs_task_definition" then "FAM " + .values.family
    else empty end')" || {
    state_lines=""
    unsafe+=("terraform show -json failed")
  }
  while IFS= read -r l; do
    case $l in
      "BAD "*) unsafe+=("state: ${l#BAD }") ;;
      "FAM "*) FAMILIES+=("${l#FAM }") ;;
      "ECR "*) ECR_NAMES+=("${l#ECR }") ;;
    esac
  done <<<"$state_lines"
  # Only names of this environment: a family or repository outside the prefix is never touched.
  for l in "${FAMILIES[@]}"; do
    [[ $l == "${PREFIX}-"* ]] || unsafe+=("state: task definition family ${l} does not start with ${PREFIX}-")
  done
  for l in "${ECR_NAMES[@]}"; do
    [[ $l == "${PREFIX}/"* ]] || unsafe+=("state: ECR repository ${l} does not start with ${PREFIX}/")
  done
  sc_log "state: ${#FAMILIES[@]} task definition families (${FAMILIES[*]:-none}); ${#ECR_NAMES[@]} ECR repositories (${ECR_NAMES[*]:-none})"
  np="$(sc_retry 3 5 aws_q neptune describe-db-clusters --db-cluster-identifier "$NEPTUNE_ID" \
    --query 'DBClusters[0].DeletionProtection' --output text)" || np="unreadable"
  [[ ${np,,} == false ]] || unsafe+=("Neptune cluster ${NEPTUNE_ID}: DeletionProtection ${np}")
  for t in "${TABLES[@]}"; do
    dp="$(sc_retry 3 5 aws_q dynamodb describe-table --table-name "$t" --query 'Table.DeletionProtectionEnabled' --output text)" || dp="unreadable"
    [[ ${dp,,} == false ]] || unsafe+=("DynamoDB table ${t}: DeletionProtectionEnabled ${dp}")
  done
  while IFS= read -r l; do
    [[ $l == "ALB "* ]] || continue
    ap="$(sc_retry 3 5 aws_q elbv2 describe-load-balancer-attributes --load-balancer-arn "${l#ALB }" \
      --query "Attributes[?Key=='deletion_protection.enabled'].Value | [0]" --output text)" || ap="unreadable"
    [[ ${ap,,} == false ]] || unsafe+=("ALB $(sc_mask_value "${l#ALB }"): deletion_protection.enabled ${ap}")
  done <<<"$state_lines"
  if ((${#unsafe[@]} > 0)); then
    for u in "${unsafe[@]}"; do sc_err "unsafe: ${u}"; done
    sc_refuse 3 "the destroy cannot succeed (${#unsafe[@]} protective setting(s) above); nothing was deleted"
  fi
  sc_log "destroy safety: cleanup_mode true; deletion protection off on Neptune ${NEPTUNE_ID}, ${#TABLES[@]} DynamoDB tables and the ALB; ECR force delete on"
fi

# ---- evidence (ruling R3): the S3 copy may be removed only when a verified local copy exists ----
sc_step "evidence: every object in the evidence bucket has a verified local copy"
EVID_MANIFESTS=0
EVID_FILES=0
if ((SC_DRY_RUN)); then
  sc_aws_capture 300 s3api list-objects-v2 --bucket "$EVIDENCE_BUCKET" --query 'Contents[].Key' --output json >/dev/null
  sc_log "DRY-RUN: refuse (exit 3, nothing deleted) unless every key is an s3_uri row of a committed evidence/<stamp>/MANIFEST.tsv or evidence/<stamp>/manifest/<file> of such a stamp, and every row's local file (${EVID_ROOT:+--evidence-local-root ${EVID_ROOT}/<stamp>, else }SUMMARY.txt local_copy_dir) has the row's SHA-256"
else
  keys_file="${WORK}/evidence-keys.txt"
  covered="${WORK}/evidence-covered.txt"
  : >"$covered"
  sc_retry 3 5 timeout 300 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 120 \
    s3api list-objects-v2 --bucket "$EVIDENCE_BUCKET" --query 'Contents[].Key' --output json |
    jq -r '(. // [])[]' | sort -u >"$keys_file" || sc_die 6 "cannot list the evidence bucket"
  ebad=0
  for m in evidence/*/MANIFEST.tsv; do
    [[ -f $m ]] || continue
    sdir="$(dirname "$m")"
    stamp="$(basename "$sdir")"
    mapfile -t rows < <(awk -F '\t' -v p="s3://${EVIDENCE_BUCKET}/" 'NR > 1 && index($4, p) == 1 { print $1 "\t" $3 "\t" substr($4, length(p) + 1) }' "$m")
    ((${#rows[@]} > 0)) || continue
    EVID_MANIFESTS=$((EVID_MANIFESTS + 1))
    if [[ -n $EVID_ROOT ]]; then
      ldir="$(realpath -m "$EVID_ROOT")/${stamp}"
    else
      ldir="$(sc_record_get local_copy_dir "${sdir}/SUMMARY.txt" 2>/dev/null || true)"
      # shellcheck disable=SC2088 # matches the literal "~/" that archive-evidence.sh records in SUMMARY.txt
      if [[ $ldir == "~/"* ]]; then ldir="${HOME}/${ldir#"~/"}"; fi
    fi
    if [[ -z $ldir || ! -d $ldir ]]; then
      sc_err "${m}: no local copy folder (${ldir:-local_copy_dir not recorded in SUMMARY.txt}); run scripts/archive-evidence.sh again or pass --evidence-local-root"
      ebad=$((ebad + 1))
      continue
    fi
    for row in "${rows[@]}"; do
      IFS=$'\t' read -r rel sha key <<<"$row"
      printf '%s\n' "$key" >>"$covered"
      if [[ -f ${ldir}/${rel} && $(sc_sha256 "${ldir}/${rel}") == "$sha" ]]; then
        EVID_FILES=$((EVID_FILES + 1))
      else
        sc_err "local copy missing or different from ${m}: ${ldir}/${rel}"
        ebad=$((ebad + 1))
      fi
    done
    for f in "$sdir"/*; do
      if [[ -f $f ]]; then printf 'evidence/%s/manifest/%s\n' "$stamp" "$(basename "$f")" >>"$covered"; fi
    done
  done
  uncovered="$(comm -23 "$keys_file" <(sort -u "$covered") || true)"
  if [[ -n $uncovered ]]; then
    sc_err "objects in the evidence bucket that no committed manifest covers (not verified locally):"
    mapfile -t uncovered_lines < <(head -n 20 <<<"$uncovered")
    printf '  %s\n' "${uncovered_lines[@]}" >&2
    ebad=$((ebad + 1))
  fi
  ((ebad == 0)) || sc_refuse 3 "the evidence S3 copy cannot be removed (${ebad} problem(s) above); nothing was deleted"
  sc_log "evidence: $(wc -l <"$keys_file") objects covered; local copy verified: ${EVID_FILES} files from ${EVID_MANIFESTS} manifest(s)"
fi
EVID_VERIFIED_UTC="$(sc_utc)"

sc_step "empty the project buckets (all versions and delete markers; the evidence bucket's local copy is verified)"
empty_all

sc_step "terraform destroy through a shown destroy plan (at most ${DESTROY_ATTEMPTS} attempts)"
attempt=1
rc=0
destroy_once "$attempt" || rc=$?
while ((rc != 0 && attempt < DESTROY_ATTEMPTS)); do
  sc_warn "destroy attempt ${attempt} failed (exit ${rc}); emptying the buckets again (destroyed ones are skipped) and retrying"
  empty_all
  attempt=$((attempt + 1))
  rc=0
  destroy_once "$attempt" || rc=$?
done
if ((rc != 0)); then
  CL_M_SSM=("${SSM_NAMES[@]}")
  cl_remaining_guidance "terraform destroy failed ${attempt} times; last apply log: ${WORK}/destroy-apply-${attempt}.log (deletion protection on? set cleanup_mode = true and deploy first)" \
    "$TF_DIR" "$ENV_NAME" "$SC_AWS_REGION" "$VAR_FILE" "${WORK}.remaining-state.txt" "$PREFIX"
  sc_die 6 "terraform destroy failed ${attempt} times; see the remaining state addresses and the manual commands above"
fi

# Families and repositories read from the state before the destroy. Without any family in the state
# the fallback is every family named <prefix>-* (the project's naming rule).
if ((${#FAMILIES[@]} == 0)) && ! ((SC_DRY_RUN)); then
  sc_warn "the state named no task definition family; falling back to the families named ${PREFIX}-*"
fi
PROBLEMS=()

sc_step "deregister leftover ACTIVE task definition revisions (then verify none remains ACTIVE)"
if ((SC_DRY_RUN)); then
  sc_aws_capture 120 ecs list-task-definitions --family-prefix "<each family from the state>" --status ACTIVE --output json >/dev/null
  sc_log "DRY-RUN: keep only revisions whose family equals the state's family exactly (fallback: families named ${PREFIX}-*)"
  sc_log "DRY-RUN: aws --region ${SC_AWS_REGION} ecs deregister-task-definition --task-definition <family:revision> (each)"
  sc_log "DRY-RUN: list again; any revision still ACTIVE is printed and the run ends with exit 6 after the after inventory"
else
  rc=0
  cl_deregister_active "$PREFIX" "${FAMILIES[@]}" || rc=$?
  ((rc == 0)) || PROBLEMS+=("ACTIVE task definition revisions remain (see above)")
fi

# Ruling R3: no AWS resource survives cleanup. INACTIVE revisions (the services' leftovers above
# and the graph-loader revisions Terraform deregistered) are deleted, at most 10 per call.
sc_step "delete INACTIVE task definition revisions of the project families"
if ((SC_DRY_RUN)); then
  sc_aws_capture 120 ecs list-task-definitions --family-prefix "<each family from the state>" --status INACTIVE --output json >/dev/null
  sc_log "DRY-RUN: aws --region ${SC_AWS_REGION} ecs delete-task-definitions --task-definitions <family:revision> ... (at most 10 per call)"
else
  ITDS=()
  itds_out="$(cl_family_revisions INACTIVE "$PREFIX" "${FAMILIES[@]}")" || {
    itds_out=""
    PROBLEMS+=("could not list INACTIVE task definition revisions")
  }
  [[ -z $itds_out ]] || mapfile -t ITDS <<<"$itds_out"
  for ((i = 0; i < ${#ITDS[@]}; i += 10)); do
    batch=("${ITDS[@]:i:10}")
    if sc_retry 3 5 aws_q ecs delete-task-definitions --task-definitions "${batch[@]}" --output json >/dev/null; then
      sc_log "deleted ${batch[*]}"
    else
      sc_warn "could not delete ${batch[*]}"
    fi
  done
fi

# Window 1 left the reader unsure whether the ECR repositories went with the destroy (they did:
# force_delete is on in cleanup mode). Each repository named in the state is now checked.
sc_step "ECR repositories: destroyed or remaining (read-only)"
ECR_LINE="none in the state"
if ((SC_DRY_RUN)); then
  sc_aws_capture 60 ecr describe-repositories --repository-names "<each ECR repository from the state>" \
    --query 'repositories[0].repositoryName' --output text >/dev/null
  sc_log "DRY-RUN: RepositoryNotFoundException = destroyed; found = STILL EXISTS (exit 6 after the after inventory); other error = UNKNOWN"
elif ((${#ECR_NAMES[@]} > 0)); then
  cl_ecr_status "${ECR_NAMES[@]}"
  ECR_LINE="${CL_ECR_DESTROYED} of ${#ECR_NAMES[@]} destroyed, ${CL_ECR_REMAINING} still exist, ${CL_ECR_UNKNOWN} unknown"
  sc_log "ECR repositories: ${ECR_LINE}"
  if ((CL_ECR_REMAINING > 0)); then
    PROBLEMS+=("ECR repositories still exist: ${CL_ECR_REMAINING_NAMES[*]} (manual: aws --region ${SC_AWS_REGION} ecr delete-repository --repository-name <name> --force)")
  fi
  ((CL_ECR_UNKNOWN == 0)) || PROBLEMS+=("${CL_ECR_UNKNOWN} ECR repositories could not be checked")
else
  sc_warn "the state named no ECR repository; nothing to check"
fi

# The SecureString parameters the human created for the window (names from the Terraform output;
# the values are never read). After the destroy nothing references them.
sc_step "delete the window's SSM parameters (by name)"
if ((${#SSM_NAMES[@]} == 0)); then
  sc_warn "no ssm_parameter_names output; no SSM parameter deleted"
elif ((SC_DRY_RUN)); then
  sc_aws_capture 120 ssm delete-parameters --names "${SSM_NAMES[@]}" --output json >/dev/null
else
  # Deleting an already deleted parameter is reported, not an error, so a retry is idempotent.
  ssm_out="$(sc_retry 3 5 aws_q ssm delete-parameters --names "${SSM_NAMES[@]}" --output json)" ||
    sc_die 6 "ssm delete-parameters failed"
  sc_log "SSM parameters deleted: $(jq -r '(.DeletedParameters // []) | join(" ")' <<<"$ssm_out"); not found: $(jq -r '(.InvalidParameters // []) | join(" ")' <<<"$ssm_out")"
fi

sc_step "after inventory"
if ((SC_DRY_RUN)); then
  print_list_commands
  sc_log "DRY-RUN: the after inventory gets the line '# evidence: S3 copy removed at cleanup; local copy verified (removed_utc=<UTC> verified_utc=<UTC> files=<n> manifests=<m>)'"
  ((SC_REFUSALS == 0)) || sc_log "DRY-RUN: ${SC_REFUSALS} refusal(s) above would stop a live run"
  sc_log "RESULT: DRY RUN (nothing was deleted)"
  exit 0
fi
inventory "${WORK}.after.txt"
printf '# evidence: S3 copy removed at cleanup; local copy verified (removed_utc=%s verified_utc=%s files=%s manifests=%s)\n' \
  "$(sc_utc)" "$EVID_VERIFIED_UTC" "$EVID_FILES" "$EVID_MANIFESTS" >>"${WORK}.after.txt"
printf '# ecr repositories: %s\n' "$ECR_LINE" >>"${WORK}.after.txt"
AFTER_SHA="$(sc_sha256 "${WORK}.after.txt")"
sc_log "before: ${WORK}.before.txt (${CONFIRM})"
sc_log "after:  ${WORK}.after.txt (${AFTER_SHA})"
diff "${WORK}.before.txt" "${WORK}.after.txt" || true
REMAIN="$(grep -cv '^#' "${WORK}.after.txt" || true)"
if ((REMAIN > 0)); then
  sc_warn "${REMAIN} entries remain (tagged resources can take minutes to leave the tagging index); review ${WORK}.after.txt"
fi
if ((${#PROBLEMS[@]} > 0)); then
  for p in "${PROBLEMS[@]}"; do sc_err "remaining: ${p}"; done
  sc_die 6 "the destroy succeeded, but ${#PROBLEMS[@]} leftover problem(s) remain (above); after inventory: ${WORK}.after.txt"
fi
sc_log "RESULT: CLEANED. ECR repositories: ${ECR_LINE}. Local state and target/ records are kept. Evidence: S3 copy removed at cleanup; local copy verified (${EVID_FILES} files from ${EVID_MANIFESTS} manifests) at ${EVID_VERIFIED_UTC}; the committed evidence/ manifests are the record."
exit 0
