# shellcheck shell=bash
# scripts/lib/common.sh -- shared helpers for scripts/*.sh. Owner: infra-engineer.
#
# Sourced by the scripts, never executed. It defines:
#   - step markers "[<script>] STEP NN: ..." and FAIL / WARN / DRY-RUN / RUN line prefixes;
#   - the exit-code convention shared by every script:
#       0 success (or a dry run that printed its commands)
#       1 a check or test failed
#       2 invalid usage or argument
#       3 refused by a safety rule (dirty tree, checksum or approval mismatch, wrong account)
#       4 a precondition is missing (tool, file, Terraform output, credentials)
#       5 a bounded wait timed out
#       6 a remote operation failed
#   - sc_run: runs a command, or in --dry-run prints it and runs nothing;
#   - sc_aws / sc_aws_capture: AWS CLI calls with an explicit Region, connect and read timeouts, and
#     an outer `timeout`; in --dry-run they print the command and call nothing;
#   - sc_retry: bounded retries, used only for idempotent reads and idempotent uploads;
#   - Terraform output access from the local state (no AWS call) and Region resolution from
#     --region or the `region` output (resume 01 ruling R1; no Region literal in any script);
#   - account-ID masking (last four digits only) for everything the scripts print or record.
#
# No function here prints, logs, or records a secret value. Secrets are never passed on a command
# line; the scripts that need the API token read it from the environment and hand it to curl on
# standard input.

if [[ -n ${SC_COMMON_LOADED:-} ]]; then
  return 0
fi
SC_COMMON_LOADED=1

SC_REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SC_NAME="${SC_NAME:-script}"
SC_STEP_NO=0
SC_DRY_RUN=0
SC_AWS_REGION=""
SC_TF_OUT=""
SC_REFUSALS=0

readonly SC_RX_REGION='^[a-z]{2}(-[a-z]+)+-[0-9]$'
# shellcheck disable=SC2034 # used by the sourcing scripts (package.sh), not by this library
readonly SC_RX_SHA40='^[0-9a-f]{40}$'
# shellcheck disable=SC2034 # used by the sourcing scripts (deploy.sh, cleanup.sh), not by this library
readonly SC_RX_SHA256='^[0-9a-f]{64}$'
readonly SC_RX_ENV_NAME='^[a-z][a-z0-9-]{1,15}$'

sc_log() { printf '[%s] %s\n' "$SC_NAME" "$*"; }
sc_err() { printf '[%s] %s\n' "$SC_NAME" "$*" >&2; }
sc_warn() { printf '[%s] WARN: %s\n' "$SC_NAME" "$*" >&2; }
sc_die() {
  local code=$1
  shift
  printf '[%s] FAIL: %s\n' "$SC_NAME" "$*" >&2
  exit "$code"
}
sc_step() {
  SC_STEP_NO=$((SC_STEP_NO + 1))
  printf '\n[%s] STEP %02d: %s\n' "$SC_NAME" "$SC_STEP_NO" "$*"
}

# sc_refuse CODE MESSAGE -- a safety refusal. Live: fail with CODE. Dry run: report what a live run
# would do and continue, so the dry run still prints every later command.
sc_refuse() {
  local code=$1
  shift
  if ((SC_DRY_RUN)); then
    SC_REFUSALS=$((SC_REFUSALS + 1))
    printf '[%s] DRY-RUN: a live run would stop here with exit %s: %s\n' "$SC_NAME" "$code" "$*" >&2
    return 0
  fi
  sc_die "$code" "$*"
}

sc_on_err() {
  printf '[%s] FAIL: unexpected error at line %s (exit %s)\n' "$SC_NAME" "$2" "$1" >&2
}

# sc_init NAME -- strict mode is set by the caller (set -Eeuo pipefail); this adds the ERR trap
# and a private umask.
sc_init() {
  SC_NAME=$1
  umask 077
  trap 'sc_on_err $? $LINENO' ERR
}

# sc_enable_dry_run -- after this, sc_run and the AWS helpers print and never execute, and direct
# calls to aws, docker, curl, sbt, or terraform from a script body fail loudly.
# Limit (review m2): a call through an external program such as `timeout aws ...` or
# `sc_retry ... timeout aws` runs the real binary and is not caught; every dry-run path must go through
# sc_run, sc_run_quiet, sc_aws or sc_aws_capture, or check SC_DRY_RUN itself.
# shellcheck disable=SC2329 # the inner functions shadow aws, docker, curl, sbt and terraform; the calling script invokes them
sc_enable_dry_run() {
  SC_DRY_RUN=1
  aws() { sc_die 70 "internal error: dry run tried to call aws"; }
  docker() { sc_die 70 "internal error: dry run tried to call docker"; }
  curl() { sc_die 70 "internal error: dry run tried to call curl"; }
  sbt() { sc_die 70 "internal error: dry run tried to call sbt"; }
  terraform() { sc_die 70 "internal error: dry run tried to call terraform"; }
  sc_log "mode: DRY RUN. Every command is printed and none is run; no AWS, Docker, Terraform or sbt call is made."
}

sc_quote() {
  local out="" a
  for a in "$@"; do
    out+="$(printf '%q' "$a") "
  done
  printf '%s' "${out% }"
}

# sc_run CMD... -- run a command (printing it first), or print it in a dry run.
sc_run() {
  if ((SC_DRY_RUN)); then
    printf '[%s] DRY-RUN: %s\n' "$SC_NAME" "$(sc_quote "$@")"
    return 0
  fi
  printf '[%s] RUN: %s\n' "$SC_NAME" "$(sc_quote "$@")"
  "$@"
}

# sc_run_quiet CMD... -- like sc_run, but the RUN line goes to stderr so stdout can be captured.
sc_run_quiet() {
  if ((SC_DRY_RUN)); then
    printf '[%s] DRY-RUN: %s\n' "$SC_NAME" "$(sc_quote "$@")" >&2
    return 0
  fi
  printf '[%s] RUN: %s\n' "$SC_NAME" "$(sc_quote "$@")" >&2
  "$@"
}

# sc_retry ATTEMPTS DELAY CMD... -- retry a command; use only for idempotent actions.
sc_retry() {
  local attempts=$1 delay=$2 n=1
  shift 2
  while true; do
    if "$@"; then
      return 0
    fi
    if ((n >= attempts)); then
      sc_err "giving up after ${attempts} attempts: $(sc_quote "$@")"
      return 1
    fi
    sc_err "attempt ${n} of ${attempts} failed; retrying in ${delay} s (idempotent action)"
    sleep "$delay"
    n=$((n + 1))
  done
}

# sc_aws TIMEOUT ARGS... -- an AWS CLI call with the resolved Region and bounded time.
sc_aws() {
  local t=$1
  shift
  sc_run timeout "$t" aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 60 "$@"
}

# sc_aws_capture TIMEOUT ARGS... -- same, for reads whose stdout is captured; the RUN or DRY-RUN
# line goes to stderr. A dry run prints the command and returns an empty result.
sc_aws_capture() {
  local t=$1
  shift
  sc_run_quiet timeout "$t" aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 60 "$@"
}

# sc_require_cmd NAME... -- every named tool must be installed.
sc_require_cmd() {
  local c
  for c in "$@"; do
    if ! command -v "$c" >/dev/null 2>&1; then
      sc_refuse 4 "required tool '${c}' is not installed (see the prerequisites in --help)"
    fi
  done
}

sc_utc() { date -u +%Y-%m-%dT%H:%M:%SZ; }
sc_stamp() { date -u +%Y%m%dT%H%M%SZ; }

sc_git_sha() { timeout 20 git -C "$SC_REPO_ROOT" rev-parse HEAD; }
sc_git_dirty_count() { timeout 60 git -C "$SC_REPO_ROOT" status --porcelain | wc -l | tr -d ' '; }

# sc_require_clean_tree REASON -- refuse (exit 3) when the working tree has any change.
sc_require_clean_tree() {
  local n
  n="$(sc_git_dirty_count)"
  if [[ $n != "0" ]]; then
    timeout 60 git -C "$SC_REPO_ROOT" status --short | head -n 20 >&2
    sc_refuse 3 "the working tree is dirty (${n} changed or untracked paths); $1 needs a clean tree on a committed revision"
    return 0
  fi
  sc_log "working tree: clean"
}

# sc_mask -- filter: replace every 12-digit number (an AWS account ID) by ********NNNN.
sc_mask() {
  sed -E ':a
s/(^|[^0-9])[0-9]{8}([0-9]{4})([^0-9]|$)/\1********\2\3/
ta'
}

sc_mask_value() { printf '%s' "$1" | sc_mask; }

# sc_tf_dir ENV -- the Terraform environment directory; refuses an unknown environment.
sc_tf_dir() {
  local env=$1 dir
  [[ $env =~ $SC_RX_ENV_NAME ]] || sc_die 2 "invalid environment name '${env}'"
  dir="${SC_REPO_ROOT}/infra/terraform/environments/${env}"
  [[ -d $dir ]] || sc_die 2 "no Terraform environment directory infra/terraform/environments/${env}"
  printf '%s' "$dir"
}

# sc_tf_load_outputs DIR -- reads `terraform output -json` from the local state into SC_TF_OUT
# (memory only; never written to a file, because ARNs carry the account ID). No AWS call. In a dry
# run Terraform is not called and SC_TF_OUT stays empty.
sc_tf_load_outputs() {
  local dir=$1
  if ((SC_DRY_RUN)); then
    sc_log "DRY-RUN: terraform -chdir=${dir#"${SC_REPO_ROOT}"/} output -json (local state, no AWS call; values shown as placeholders)"
    SC_TF_OUT=""
    return 0
  fi
  SC_TF_OUT="$(timeout 120 terraform -chdir="$dir" output -json 2>/dev/null)" || SC_TF_OUT=""
  if [[ -z $SC_TF_OUT || $SC_TF_OUT == "{}" ]]; then
    SC_TF_OUT=""
    return 1
  fi
  return 0
}

# sc_tf_get FILTER [PLACEHOLDER] -- a jq filter over the outputs (for example '.region.value');
# prints PLACEHOLDER (default <terraform output>) in a dry run or when the output is missing in a
# dry run; a missing value in a live run is a precondition failure.
sc_tf_get() {
  local filter=$1 placeholder=${2:-"<terraform output ${1}>"} v=""
  if [[ -n $SC_TF_OUT ]]; then
    v="$(jq -r "${filter} // empty" <<<"$SC_TF_OUT")"
  fi
  if [[ -z $v ]]; then
    if ((SC_DRY_RUN)); then
      printf '%s' "$placeholder"
      return 0
    fi
    sc_die 4 "Terraform output ${filter} is missing (has the environment been applied with scripts/deploy.sh?)"
  fi
  printf '%s' "$v"
}

# sc_resolve_region FLAG_VALUE -- Region from --region or the Terraform `region` output; both set
# and different is an error; neither set fails a live run.
sc_resolve_region() {
  local flag=$1 from_tf=""
  if [[ -n $SC_TF_OUT ]]; then
    from_tf="$(jq -r '.region.value // empty' <<<"$SC_TF_OUT")"
  fi
  if [[ -n $flag && -n $from_tf && $flag != "$from_tf" ]]; then
    sc_die 2 "--region ${flag} differs from the Terraform output region ${from_tf}"
  fi
  SC_AWS_REGION="${flag:-$from_tf}"
  if [[ -z $SC_AWS_REGION ]]; then
    if ((SC_DRY_RUN)); then
      SC_AWS_REGION="<region from terraform output region>"
      sc_log "Region: ${SC_AWS_REGION}"
      return 0
    fi
    sc_die 4 "no Region: pass --region or apply the environment so the Terraform output 'region' exists"
  fi
  [[ $SC_AWS_REGION =~ $SC_RX_REGION ]] || sc_die 2 "invalid Region '${SC_AWS_REGION}'"
  sc_log "Region: ${SC_AWS_REGION} (from ${flag:+--region}${flag:-terraform output region})"
}

# sc_account_masked -- the caller's account ID, masked (read-only STS call). Dry run: placeholder.
sc_account_masked() {
  local acct
  if ((SC_DRY_RUN)); then
    sc_run_quiet timeout 60 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 60 \
      sts get-caller-identity --query Account --output text
    printf '%s' "********NNNN"
    return 0
  fi
  acct="$(timeout 60 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 60 \
    sts get-caller-identity --query Account --output text)" || sc_die 4 "cannot read the caller identity (are the bootstrap credentials in this shell?)"
  [[ $acct =~ ^[0-9]{12}$ ]] || sc_die 6 "unexpected caller identity output"
  printf '********%s' "${acct: -4}"
}

# sc_memory_guard -- refuse sbt when available memory plus free swap is below 1 GiB (the work
# order's stop rule for long sbt runs on this workstation).
sc_memory_ok() {
  local avail swapfree total
  avail="$(free -b | awk '/^Mem:/ {print $7}')"
  swapfree="$(free -b | awk '/^Swap:/ {print $4}')"
  total=$((${avail:-0} + ${swapfree:-0}))
  free -h
  if ((total < 1073741824)); then
    sc_err "memory guard: available memory plus free swap is $((total / 1048576)) MiB, below the 1 GiB stop rule for sbt"
    return 1
  fi
  sc_log "memory guard: available plus free swap $((total / 1048576)) MiB (>= 1024 MiB)"
}

sc_memory_guard() {
  if ! sc_memory_ok; then
    sc_refuse 4 "memory guard: not starting sbt"
  fi
}

# sc_build_version -- ThisBuild / version from build.sbt (the jar file names use it).
sc_build_version() {
  local v
  v="$(grep -E '^ThisBuild / version := "[^"]+"' "$SC_REPO_ROOT/build.sbt" | head -n 1 | sed -E 's/.*"([^"]+)".*/\1/')"
  [[ -n $v ]] || sc_die 4 "cannot read ThisBuild / version from build.sbt"
  printf '%s' "$v"
}

# sc_scala_dir -- the Scala target directory name (scala-<version>) of the build, from
# project/Versions.scala; the assembly jars live under modules/<m>/target/<this>/.
sc_scala_dir() {
  local v
  v="$(grep -E 'val scala3 *= *"[0-9.]+"' "$SC_REPO_ROOT/project/Versions.scala" | head -n 1 | sed -E 's/.*"([0-9.]+)".*/\1/')"
  [[ -n $v ]] || sc_die 4 "cannot read the scala3 version from project/Versions.scala"
  printf 'scala-%s' "$v"
}

sc_sha256() { sha256sum "$1" | cut -d ' ' -f 1; }

# sc_record_get KEY FILE -- value of a key=value line in a record file written by these scripts.
sc_record_get() {
  sed -n "s/^${1}=//p" "$2" | head -n 1
}

# sc_ecs_describe CLUSTER SERVICE... -- describe-services as JSON (read-only, retried).
sc_ecs_describe() {
  local cluster=$1
  shift
  sc_retry 3 5 timeout 60 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 60 \
    ecs describe-services --cluster "$cluster" --services "$@" --output json
}

# sc_ecs_wait_stable CLUSTER TIMEOUT SERVICE... -- polls until every service has one deployment,
# rollout COMPLETED, and running = desired. Returns 0 stable, 5 timeout, 6 a failed rollout
# (circuit breaker). Prints the last service events on failure.
sc_ecs_wait_stable() {
  local cluster=$1 limit=$2 json pending failed deadline
  shift 2
  if ((SC_DRY_RUN)); then
    sc_log "DRY-RUN: poll every 15 s, at most ${limit} s: aws --region ${SC_AWS_REGION} ecs describe-services --cluster ${cluster} --services $* --output json"
    return 0
  fi
  deadline=$((SECONDS + limit))
  while true; do
    json="$(sc_ecs_describe "$cluster" "$@")" || return 6
    failed="$(jq -r '[.services[] | select(any(.deployments[]?; .rolloutState == "FAILED")) | .serviceName] | join(",")' <<<"$json")"
    pending="$(jq -r '[.services[] | select((.deployments | length) != 1 or .runningCount != .desiredCount or ((.deployments[0].rolloutState // "COMPLETED") != "COMPLETED")) | .serviceName] | join(",")' <<<"$json")"
    jq -r '.services[] | "  \(.serviceName): running \(.runningCount) / desired \(.desiredCount), deployments \(.deployments | length), rollout \(.deployments[0].rolloutState // "n/a")"' <<<"$json"
    if [[ -n $failed ]]; then
      sc_err "rollout FAILED (deployment circuit breaker) for: ${failed}; last events:"
      jq -r '.services[] | .serviceName as $n | .events[:5][] | "  \($n) \(.createdAt) \(.message)"' <<<"$json" | sc_mask >&2
      return 6
    fi
    if [[ -z $pending ]]; then
      sc_log "services stable: $*"
      return 0
    fi
    if ((SECONDS >= deadline)); then
      sc_err "timeout after ${limit} s; not stable: ${pending}; last events:"
      jq -r '.services[] | .serviceName as $n | .events[:5][] | "  \($n) \(.createdAt) \(.message)"' <<<"$json" | sc_mask >&2
      return 5
    fi
    sleep 15
  done
}

# sc_usage FILE -- prints the script's header comment (from line 2 to the first non-comment line).
sc_usage() {
  awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "$1"
}
