# shellcheck shell=bash
# scripts/lib/cleanup-lib.sh -- helpers of scripts/cleanup.sh. Owner: infra-engineer. Sourced after
# scripts/lib/common.sh, never executed; covered by scripts/tests/test-scripts.sh, which replaces
# the AWS CLI and Terraform with stubs.
#
# The helpers call `aws_q` (defined by the caller: the AWS CLI with the resolved Region, connect and
# read timeouts, and an outer timeout) and `terraform`. They read WORK (the run's work folder) and
# SC_AWS_REGION. They only touch resources whose names the caller passes in: project buckets from the
# Terraform outputs, task definition families and ECR repositories read from the Terraform state, or,
# as a fallback, task definition families that start with "<name prefix>-".
#
# Phase 14 retrieval repair, step 5 (window 1 findings):
#   - a bucket that no longer exists (NoSuchBucket) counts as emptied, not as a failure, so the
#     destroy retry no longer stops on the buckets the first destroy attempt already removed;
#   - task definition revisions are selected by exact family name and verified afterwards;
#   - the ECR repositories are checked after the destroy and reported destroyed or remaining;
#   - missing Terraform outputs, and a destroy that fails on every attempt, print the remaining
#     state addresses and the manual commands.

CL_BUCKET_GONE=10
CL_RETRY_DELAY=${CL_RETRY_DELAY:-5}

# cl_tf SECONDS ARGS... -- Terraform with an outer timeout. Every Terraform call of these helpers
# goes through it, so the tests replace this one function (a stub of `terraform` itself would not
# be seen through the external `timeout`).
cl_tf() {
  local t=$1
  shift
  timeout "$t" terraform "$@"
}

# cl_aws_try ERRFILE GONE_PATTERN ARGS... -- one aws_q call, at most 3 attempts CL_RETRY_DELAY s
# apart (callers use it only for idempotent reads and idempotent deletions). stdout is the call's
# output. Returns 0 on success, CL_BUCKET_GONE at once when the error text matches GONE_PATTERN (an
# extended regular expression, for example NoSuchBucket), and 6 after the last failed attempt, with
# the first lines of the error (account IDs masked) on stderr.
cl_aws_try() {
  local errf=$1 gone=$2 n out
  shift 2
  for ((n = 1; n <= 3; n++)); do
    if out="$(aws_q "$@" 2>"$errf")"; then
      printf '%s' "$out"
      return 0
    fi
    if [[ -n $gone ]] && grep -Eq "$gone" "$errf"; then
      return "$CL_BUCKET_GONE"
    fi
    if ((n < 3)); then
      sc_err "attempt ${n} of 3 failed: aws $1 $2; retrying in ${CL_RETRY_DELAY} s (idempotent action)"
      sleep "$CL_RETRY_DELAY"
    fi
  done
  sc_err "giving up after 3 attempts: aws $1 $2; error:"
  head -n 5 "$errf" | sc_mask >&2
  return 6
}

# cl_empty_bucket BUCKET -- deletes every object version and delete marker, at most 1000 per round
# and at most 1000 rounds. A bucket that does not exist (NoSuchBucket, for example removed by an
# earlier destroy attempt) is reported and counts as empty. Returns 0, 5 (still not empty after the
# last round) or 6 (an AWS call failed).
cl_empty_bucket() {
  local b=$1 i page n rc
  if ((SC_DRY_RUN)); then
    sc_log "DRY-RUN: loop (at most 1000 rounds): aws --region ${SC_AWS_REGION} s3api list-object-versions --bucket ${b} --max-items 1000 --output json"
    sc_log "DRY-RUN:   NoSuchBucket: bucket ${b} no longer exists, counted as empty (not a failure)"
    sc_log "DRY-RUN:   then aws --region ${SC_AWS_REGION} s3api delete-objects --bucket ${b} --delete file://${WORK}/delete-${b}.json (Versions and DeleteMarkers, Quiet)"
    return 0
  fi
  for ((i = 1; i <= 1000; i++)); do
    rc=0
    page="$(cl_aws_try "${WORK}/list-${b}.err" 'NoSuchBucket' s3api list-object-versions --bucket "$b" --max-items 1000 --output json)" || rc=$?
    if ((rc == CL_BUCKET_GONE)); then
      sc_log "bucket ${b}: no longer exists (NoSuchBucket); nothing to empty"
      return 0
    fi
    ((rc == 0)) || return 6
    n="$(jq '[(.Versions // [])[], (.DeleteMarkers // [])[]] | length' <<<"$page")"
    if ((n == 0)); then
      sc_log "bucket ${b}: empty"
      return 0
    fi
    jq '{Objects: [(.Versions // [])[], (.DeleteMarkers // [])[] | {Key, VersionId}], Quiet: true}' <<<"$page" >"${WORK}/delete-${b}.json"
    # Deleting a version that is already gone succeeds, so a retry is idempotent.
    rc=0
    cl_aws_try "${WORK}/delete-${b}.err" 'NoSuchBucket' s3api delete-objects --bucket "$b" \
      --delete "file://${WORK}/delete-${b}.json" --output json >/dev/null || rc=$?
    if ((rc == CL_BUCKET_GONE)); then
      sc_log "bucket ${b}: no longer exists (NoSuchBucket); nothing to empty"
      return 0
    fi
    ((rc == 0)) || return 6
    sc_log "bucket ${b}: deleted ${n} versions or markers (round ${i})"
  done
  sc_err "bucket ${b}: not empty after 1000 rounds"
  return 5
}

# cl_empty_buckets BUCKET... -- cl_empty_bucket for each; stops at the first failure and returns
# its code.
cl_empty_buckets() {
  local b rc
  for b in "$@"; do
    rc=0
    cl_empty_bucket "$b" || rc=$?
    if ((rc != 0)); then
      sc_err "could not empty bucket ${b} (exit ${rc})"
      return "$rc"
    fi
  done
  return 0
}

# cl_family_revisions STATUS PREFIX [FAMILY...] -- prints "family:revision", one per line, of the
# task definition revisions with STATUS (ACTIVE or INACTIVE). With FAMILY arguments only revisions
# whose family is exactly one of them; without, every family that starts with "PREFIX-" (fallback
# when the state named no family). Returns 6 if a list call fails.
cl_family_revisions() {
  local status=$1 prefix=$2 f out
  shift 2
  if (($# > 0)); then
    for f in "$@"; do
      [[ -n $f ]] || continue
      out="$(sc_retry 3 "$CL_RETRY_DELAY" aws_q ecs list-task-definitions --family-prefix "$f" --status "$status" --output json)" || return 6
      jq -r --arg f "$f" '.taskDefinitionArns[]? | split("/") | last | select((split(":") | first) == $f)' <<<"$out"
    done
  else
    out="$(sc_retry 3 "$CL_RETRY_DELAY" aws_q ecs list-task-definitions --family-prefix "${prefix}-" --status "$status" --output json)" || return 6
    jq -r --arg p "${prefix}-" '.taskDefinitionArns[]? | split("/") | last | select(startswith($p))' <<<"$out"
  fi
}

# cl_deregister_active PREFIX [FAMILY...] -- deregisters every ACTIVE revision that
# cl_family_revisions selects, then lists again. Returns 0 only when no ACTIVE revision of those
# families remains; otherwise prints the remaining ones and returns 6.
cl_deregister_active() {
  local prefix=$1 out td n=0 left
  shift
  local -a tds=() remain=()
  out="$(cl_family_revisions ACTIVE "$prefix" "$@")" || return 6
  [[ -n $out ]] && mapfile -t tds <<<"$out"
  for td in "${tds[@]}"; do
    [[ -n $td ]] || continue
    # Deregistering is idempotent: a second call on an INACTIVE revision changes nothing.
    if sc_retry 3 "$CL_RETRY_DELAY" aws_q ecs deregister-task-definition --task-definition "$td" \
      --query 'taskDefinition.status' --output text >/dev/null; then
      sc_log "deregistered ${td}"
      n=$((n + 1))
    else
      sc_warn "could not deregister ${td} (checked again below)"
    fi
  done
  left="$(cl_family_revisions ACTIVE "$prefix" "$@")" || return 6
  [[ -n $left ]] && mapfile -t remain <<<"$left"
  if ((${#remain[@]} > 0)); then
    sc_err "ACTIVE task definition revisions remain after deregistration:"
    printf '  %s\n' "${remain[@]}" >&2
    return 6
  fi
  sc_log "task definitions: deregistered ${n} ACTIVE revision(s); none remains ACTIVE in ${*:-the families ${prefix}-*}"
  return 0
}

# cl_ecr_status NAME... -- read-only: describe-repositories per name. Prints one line per
# repository ("destroyed", "STILL EXISTS" or "UNKNOWN") and sets CL_ECR_DESTROYED,
# CL_ECR_REMAINING and CL_ECR_UNKNOWN (counts) and CL_ECR_REMAINING_NAMES (array).
CL_ECR_DESTROYED=0
CL_ECR_REMAINING=0
CL_ECR_UNKNOWN=0
CL_ECR_REMAINING_NAMES=()
cl_ecr_status() {
  local name rc
  CL_ECR_DESTROYED=0
  CL_ECR_REMAINING=0
  CL_ECR_UNKNOWN=0
  CL_ECR_REMAINING_NAMES=()
  for name in "$@"; do
    [[ -n $name ]] || continue
    rc=0
    cl_aws_try "${WORK}/ecr-describe.err" 'RepositoryNotFoundException' ecr describe-repositories \
      --repository-names "$name" --query 'repositories[0].repositoryName' --output text >/dev/null || rc=$?
    if ((rc == CL_BUCKET_GONE)); then
      sc_log "ECR repository ${name}: destroyed (RepositoryNotFoundException)"
      CL_ECR_DESTROYED=$((CL_ECR_DESTROYED + 1))
    elif ((rc == 0)); then
      sc_warn "ECR repository ${name}: STILL EXISTS after the destroy"
      CL_ECR_REMAINING=$((CL_ECR_REMAINING + 1))
      CL_ECR_REMAINING_NAMES+=("$name")
    else
      sc_warn "ECR repository ${name}: UNKNOWN (describe-repositories failed)"
      CL_ECR_UNKNOWN=$((CL_ECR_UNKNOWN + 1))
    fi
  done
}

# cl_state_summary TF_DIR -- read-only, in memory: from `terraform show -json` prints
# "BUCKET <name>", "FAM <task definition family>", "ECR <repository name>" for the managed
# resources still in the state, and "PFX <project>-<environment>" derived from the first resource
# whose tags_all carries Project and Environment (the Terraform name prefix is
# "<project>-<environment>"). Nothing is written to a file.
cl_state_summary() {
  local dir=$1
  cl_tf 300 -chdir="$dir" show -json -no-color | jq -r '
    [.values.root_module? // {} | recurse(.child_modules[]?) | .resources[]? | select(.mode == "managed")] as $r |
    ($r[] | if .type == "aws_s3_bucket" then "BUCKET " + .values.bucket
            elif .type == "aws_ecs_task_definition" then "FAM " + .values.family
            elif .type == "aws_ecr_repository" then "ECR " + .values.name
            else empty end),
    ([$r[] | (.values.tags_all // {}) | select(.Project and .Environment) | "PFX " + .Project + "-" + .Environment] | first // empty)'
}

# cl_manual_commands TF_DIR_REL REGION PREFIX VAR_FILE -- prints (stderr) the commands a human runs
# to finish a cleanup this script cannot finish. Bucket names come from the array CL_M_BUCKETS and
# SSM parameter names from CL_M_SSM; empty arrays print placeholders. Prints only; runs nothing.
CL_M_BUCKETS=()
CL_M_SSM=()
cl_manual_commands() {
  local tf=$1 region=$2 prefix=$3 varfile=$4 b
  local -a buckets=("${CL_M_BUCKETS[@]}") ssm=("${CL_M_SSM[@]}")
  ((${#buckets[@]} > 0)) || buckets=("<bucket from the state list above>")
  ((${#ssm[@]} > 0)) || ssm=("<the window's SSM parameter names>")
  {
    printf 'Manual commands (a human runs them one at a time and reviews each output; this script ran none of them):\n'
    printf '  1. What Terraform still manages:\n'
    printf '       terraform -chdir=%s state list\n' "$tf"
    printf '  2. Empty each remaining bucket, all versions and delete markers; repeat until the list is empty:\n'
    for b in "${buckets[@]}"; do
      printf '       aws --region %s s3api list-object-versions --bucket %s --max-items 1000 --output json\n' "$region" "$b"
      printf '       aws --region %s s3api delete-objects --bucket %s --delete file://<JSON {"Objects":[{"Key":...,"VersionId":...}],"Quiet":true} from the list>\n' "$region" "$b"
    done
    printf '  3. Destroy what remains through a shown, reviewed plan (empty the logs bucket again right before the apply:\n'
    printf '     ALB access logs and VPC flow logs keep arriving until the load balancer and the VPC are gone):\n'
    printf '       terraform -chdir=%s plan -destroy -input=false -var-file=%s -out=target/cleanup/manual-destroy.tfplan\n' "$tf" "$varfile"
    printf '       terraform -chdir=%s apply -input=false target/cleanup/manual-destroy.tfplan\n' "$tf"
    printf '  4. Leftovers that the destroy does not remove:\n'
    printf '       aws --region %s ecs list-task-definitions --family-prefix %s- --status ACTIVE --output json\n' "$region" "$prefix"
    printf '       aws --region %s ecs deregister-task-definition --task-definition <family:revision>   (each one listed)\n' "$region"
    printf '       aws --region %s ecr describe-repositories --repository-names %s/<service>   (RepositoryNotFoundException means destroyed)\n' "$region" "$prefix"
    printf '       aws --region %s ssm delete-parameters --names %s\n' "$region" "${ssm[*]}"
    printf '  5. Record what was removed, and anything that remains, in the window record.\n'
  } >&2
}

# cl_remaining_guidance REASON TF_DIR ENV REGION VAR_FILE REMAINING_FILE [PREFIX] -- called when
# the script cannot finish (Terraform outputs missing, or every destroy attempt failed). Prints
# REASON, lists the remaining state addresses (read-only `terraform state list`), writes them to
# REMAINING_FILE (account IDs masked), and prints the manual commands. Bucket names are read from
# the state; SSM names come from CL_M_SSM (set by the caller; placeholders when empty). PREFIX
# defaults to the one derived from the state's tags. Returns 0; the caller exits.
cl_remaining_guidance() {
  local reason=$1 dir=$2 env=$3 region=${4:-"<region>"} varfile=$5 remfile=$6 addrs="" n=0 summary="" l
  local prefix=${7:-"<project>-${env}"}
  CL_M_BUCKETS=()
  sc_err "${reason}"
  if ! addrs="$(cl_tf 120 -chdir="$dir" state list 2>"${remfile}.err")"; then
    sc_err "terraform state list failed (is the local state of ${env} present?):"
    head -n 5 "${remfile}.err" | sc_mask >&2
    addrs=""
  fi
  [[ -n $addrs ]] && n="$(grep -c . <<<"$addrs")"
  printf '%s\n' "$addrs" | sc_mask >"$remfile"
  if ((n > 0)); then
    sc_err "The state still lists ${n} resource address(es); these resources may still exist (also in ${remfile}):"
    sc_mask <<<"$addrs" | sed 's/^/  /' >&2
    if summary="$(cl_state_summary "$dir")"; then
      while IFS= read -r l; do
        case $l in
          "BUCKET "*) CL_M_BUCKETS+=("${l#BUCKET }") ;;
          "PFX "*) [[ -n ${7:-} ]] || prefix="${l#PFX }" ;;
        esac
      done <<<"$summary"
    else
      sc_warn "terraform show -json failed; bucket names are shown as placeholders"
    fi
  else
    sc_err "The state lists no resource: every Terraform-managed resource is gone."
    sc_err "Resources that the destroy does not remove may remain: ACTIVE task definition revisions (skip_destroy) and the window's SSM parameters."
  fi
  cl_manual_commands "${dir#"${SC_REPO_ROOT}"/}" "$region" "$prefix" "$varfile"
  return 0
}
