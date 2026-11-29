#!/usr/bin/env bash
# scripts/emr-smoke-run.sh -- bounded EMR smoke run for the ScholarChain Hadoop (and Spark) jobs.
# Owner: infra-engineer.
#
# SUPERSEDED (Phase 13): scripts/run-bounded-pipeline.sh is the EMR run script. This file is kept
# unchanged below as the Phase 4 dry-run record; it has no live mode and makes no AWS call.
#
# PHASE 4: DRY-RUN IS THE ONLY MODE.
#   This script prints the exact commands that a later, human-approved phase would run. It makes
#   NO AWS CLI call of any kind (mutating or read-only), calls no AWS SDK, reads no credential or
#   configuration file, and writes no file. An `aws` shell function below fails loudly if anything
#   in this script ever tries to call the AWS CLI.
#
# EXECUTION REQUIRES A LATER HUMAN-APPROVED PHASE.
#   Running these commands for real happens only in Phase 12 (bounded smoke test) or Phase 14
#   (apply and deploy), by deploy-engineer, through an approved script on a clean tree, after:
#     - the Terraform for the EMR roles, security configuration, subnet, buckets, and an AWS
#       Budgets alarm (with cost-allocation tags) has been reviewed, planned, and applied through
#       the approved process;
#     - the human has approved the account, Region, cost bound printed below, and this exact
#       command sequence.
#   Until then, a live mode does not exist: any SCHOLARCHAIN_EMR_SMOKE_MODE other than dry-run is
#   refused.
#
# Parameters: environment-variable names only (no command-line arguments). Every parameter is a
# non-secret identifier (Region, bucket names, role names, tag values, prices). Unset parameters
# are printed as <UNSET:NAME> placeholders; set parameters are validated, and an invalid value or
# a value outside the capacity bounds fails the run (exit 2).
#
#   SCHOLARCHAIN_EMR_SMOKE_MODE                    dry-run (default; the only accepted value)
#   AWS_REGION                                     target Region (no default)
#   SCHOLARCHAIN_ENVIRONMENT                       environment name, for example dev (no default)
#   SCHOLARCHAIN_TAG_COURSE                        Course tag value (no default)
#   SCHOLARCHAIN_TAG_OWNER                         Owner tag value (no default)
#   SCHOLARCHAIN_TAG_EXPIRATION_DATE               ExpirationDate tag, YYYY-MM-DD, today..+31 days
#   SCHOLARCHAIN_RAW_BUCKET                        raw input bucket (bounded inputs are staged here)
#   SCHOLARCHAIN_CURATED_BUCKET                    curated output bucket (Hadoop outputs)
#   SCHOLARCHAIN_GRAPH_BUCKET                      graph export bucket (J09 export, Spark input)
#   SCHOLARCHAIN_EMR_ARTIFACT_BUCKET               bucket for packageJobs jars
#   SCHOLARCHAIN_EMR_LOG_BUCKET                    bucket for EMR logs
#   SCHOLARCHAIN_EMR_RELEASE_LABEL                 must be emr-spark-8.1.0 (CLAUDE.md target pin)
#   SCHOLARCHAIN_EMR_FALLBACK_RELEASE_LABEL        an emr-7.x.y label, MapReduce-only fallback
#   SCHOLARCHAIN_EMR_INSTANCE_TYPE                 default m5.xlarge
#   SCHOLARCHAIN_EMR_CORE_INSTANCE_COUNT           default 2, bounded 1..4 (no task nodes, no scaling)
#   SCHOLARCHAIN_EMR_EBS_ROOT_GB                   default 32, bounded 16..64
#   SCHOLARCHAIN_EMR_IDLE_TIMEOUT_SECONDS          auto-termination idle timeout, default 3600, 60..7200
#   SCHOLARCHAIN_EMR_MAX_STEP_MINUTES              per-run step budget, default 60, bounded 5..240
#   SCHOLARCHAIN_EMR_SUBNET_ID                     private subnet (Terraform output, Phase 12)
#   SCHOLARCHAIN_EMR_SERVICE_ROLE                  EMR service role name (Terraform output)
#   SCHOLARCHAIN_EMR_INSTANCE_PROFILE              EC2 instance profile name (Terraform output)
#   SCHOLARCHAIN_EMR_SECURITY_CONFIGURATION        EMR security configuration name (at-rest and
#                                                  in-transit encryption; Terraform output)
#   SCHOLARCHAIN_EMR_HADOOP_MAIN_CLASS             cluster-mode Hadoop driver class (no default;
#                                                  none exists yet, see NOTE in the output)
#   SCHOLARCHAIN_EMR_SPARK_MAIN_CLASS              Spark entry point (no default; Phase 6)
#   SCHOLARCHAIN_EMR_RUN_ATTEMPT                   pipeline --attempt value, default 1
#   SCHOLARCHAIN_DBLP_SNAPSHOT_DATE                DBLP release date, YYYY-MM-DD (no default); used in
#                                                  the raw and output S3 prefixes, the staged file name
#                                                  dblp-<date>.xml.gz.prefix-16777216, and --dblp
#   SCHOLARCHAIN_OPENALEX_SNAPSHOT_DATE            OpenAlex works snapshot date, YYYY-MM-DD (no default)
#   SCHOLARCHAIN_OPENALEX_API_RETRIEVAL_DATE       OpenAlex API retrieval date, YYYY-MM-DD (no default)
#   SCHOLARCHAIN_CROSSREF_RETRIEVAL_DATE           Crossref API retrieval date, YYYY-MM-DD (no default)
#   SCHOLARCHAIN_ORCID_SNAPSHOT_DATE               ORCID public data snapshot date, YYYY-MM-DD (no default)
#   SCHOLARCHAIN_EMR_PRICE_EC2_USD_PER_INSTANCE_HOUR   optional human-supplied price (not fetched)
#   SCHOLARCHAIN_EMR_PRICE_EMR_USD_PER_INSTANCE_HOUR   optional human-supplied price (not fetched)
#   SCHOLARCHAIN_EMR_PRICE_EBS_USD_PER_GB_MONTH        optional human-supplied price (not fetched)
#   SCHOLARCHAIN_EMR_PRICE_S3_USD_PER_GB_MONTH         optional human-supplied price (not fetched)
#
# Step markers: every section starts with "[emr-smoke-run] STEP NN:", every printed command is
# framed by "BEGIN DRY-RUN COMMAND" and "END DRY-RUN COMMAND" lines, every failure starts with
# "[emr-smoke-run] FAIL:". Exit codes: 0 dry run printed, 2 refused or invalid parameter.

set -Eeuo pipefail
IFS=$'\n\t'
umask 077

readonly SCRIPT_NAME="emr-smoke-run"
STEP_NO=0

# on_err RC LINE -- the exit status and line are passed in from the trap (same pattern as
# sc_on_err in scripts/lib/common.sh), so no variable is assigned inside the trap string.
# shellcheck disable=SC2329 # invoked from the ERR trap string on the next line, which shellcheck does not follow
on_err() { printf "[%s] FAIL: unexpected error at line %s (exit %s)\n" "$SCRIPT_NAME" "$2" "$1" >&2; }
trap 'on_err $? $LINENO' ERR

log() { printf '[%s] %s\n' "$SCRIPT_NAME" "$*"; }
step() {
  STEP_NO=$((STEP_NO + 1))
  printf '\n[%s] STEP %02d: %s\n' "$SCRIPT_NAME" "$STEP_NO" "$*"
}
die() {
  printf '[%s] FAIL: %s\n' "$SCRIPT_NAME" "$*" >&2
  exit 2
}
join_space() {
  local IFS=' '
  printf '%s' "$*"
}
begin_cmd() { printf -- '----- BEGIN DRY-RUN COMMAND (%s) -----\n' "$1"; }
end_cmd() { printf -- '----- END DRY-RUN COMMAND -----\n'; }

# Hard guard: this script never calls the AWS CLI in Phase 4.
# shellcheck disable=SC2329 # guard shadow: it exists only to intercept any accidental `aws` call, so it is never invoked
aws() { die "refusing to invoke the AWS CLI: Phase 4 permits dry-run only (no AWS call of any kind)"; }

usage() {
  cat <<'USAGE'
usage: scripts/emr-smoke-run.sh            (no arguments; parameters come from environment variables)
Prints, without executing, the bounded EMR smoke-run commands for a later human-approved phase.
See the header comment of this file for the environment-variable names.
USAGE
}

if [[ $# -gt 0 ]]; then
  if [[ $# -eq 1 && ( $1 == "-h" || $1 == "--help" ) ]]; then
    usage
    exit 0
  fi
  usage >&2
  die "command-line arguments are not accepted; use the environment-variable names in the header"
fi

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
readonly REPO_ROOT

# ---------------------------------------------------------------------------------------------
# Parameters
# ---------------------------------------------------------------------------------------------
declare -a UNSET_PARAMS=()
declare -a PARAM_ROWS=()

# param NAME DEFAULT REGEX
# Sets the shell variable NAME to its validated value, its default, or <UNSET:NAME>.
param() {
  local name=$1 default=$2 regex=$3 value source
  value="${!name:-}"
  if [[ -n $value ]]; then
    source="env"
  elif [[ -n $default ]]; then
    value=$default
    source="default"
  else
    UNSET_PARAMS+=("$name")
    printf -v "$name" '%s' "<UNSET:${name}>"
    PARAM_ROWS+=("$(printf '%-48s %-8s %s' "$name" "unset" "<UNSET:${name}>")")
    return 0
  fi
  if [[ ! $value =~ $regex ]]; then
    die "${name} has an invalid value (expected pattern ${regex}); the value is not printed"
  fi
  printf -v "$name" '%s' "$value"
  PARAM_ROWS+=("$(printf '%-48s %-8s %s' "$name" "$source" "$value")")
}

is_set() { [[ ${!1} != "<UNSET:"* ]]; }

# bounded NAME MIN MAX
bounded() {
  local name=$1 min=$2 max=$3 v
  is_set "$name" || return 0
  v=$((10#${!name}))
  if ((v < min || v > max)); then
    die "${name}=${v} is outside the capacity bound ${min}..${max}"
  fi
}

readonly RX_TEXT='^[A-Za-z0-9][A-Za-z0-9 ._:/=+@-]{0,127}$'
readonly RX_BUCKET='^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$'
readonly RX_INT='^[0-9]{1,5}$'
readonly RX_PRICE='^[0-9]{1,6}([.][0-9]{1,8})?$'
readonly RX_CLASS='^[A-Za-z_][A-Za-z0-9_]*([.][A-Za-z_][A-Za-z0-9_$]*)+$'
readonly RX_IAM_NAME='^[A-Za-z0-9+=,.@_-]{1,128}$'
readonly RX_DATE='^[0-9]{4}-[0-9]{2}-[0-9]{2}$'

# calendar_date NAME -- a set YYYY-MM-DD value must also be a real calendar date (date round trip).
calendar_date() {
  local name=$1 normalized
  is_set "$name" || return 0
  normalized="$(date -u -d "${!name}" +%Y-%m-%d 2>/dev/null)" \
    || die "${name} is not a valid calendar date (expected YYYY-MM-DD)"
  [[ $normalized == "${!name}" ]] || die "${name} is not a valid calendar date (expected YYYY-MM-DD)"
}

step "mode and safety checks"
param SCHOLARCHAIN_EMR_SMOKE_MODE "dry-run" '^[a-z-]{1,32}$'
if [[ $SCHOLARCHAIN_EMR_SMOKE_MODE != "dry-run" ]]; then
  die "SCHOLARCHAIN_EMR_SMOKE_MODE='${SCHOLARCHAIN_EMR_SMOKE_MODE}' refused: dry-run is the only mode in Phase 4; live execution needs a later human-approved phase (12 or 14)"
fi
log "mode: dry-run (the only mode). No AWS CLI or SDK call is made; no credential is read; no file is written."

step "parameters (environment-variable names only)"
param AWS_REGION "" '^[a-z]{2}(-[a-z]+)+-[0-9]$'
param SCHOLARCHAIN_ENVIRONMENT "" '^[a-z][a-z0-9-]{1,15}$'
param SCHOLARCHAIN_TAG_COURSE "" "$RX_TEXT"
param SCHOLARCHAIN_TAG_OWNER "" "$RX_TEXT"
param SCHOLARCHAIN_TAG_EXPIRATION_DATE "" '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'
param SCHOLARCHAIN_RAW_BUCKET "" "$RX_BUCKET"
param SCHOLARCHAIN_CURATED_BUCKET "" "$RX_BUCKET"
param SCHOLARCHAIN_GRAPH_BUCKET "" "$RX_BUCKET"
param SCHOLARCHAIN_EMR_ARTIFACT_BUCKET "" "$RX_BUCKET"
param SCHOLARCHAIN_EMR_LOG_BUCKET "" "$RX_BUCKET"
param SCHOLARCHAIN_EMR_RELEASE_LABEL "emr-spark-8.1.0" '^emr-spark-8[.]1[.]0$'
param SCHOLARCHAIN_EMR_FALLBACK_RELEASE_LABEL "" '^emr-7[.][0-9]{1,2}[.][0-9]{1,2}$'
param SCHOLARCHAIN_EMR_INSTANCE_TYPE "m5.xlarge" '^[a-z][a-z0-9-]{0,15}[.][a-z0-9]{1,16}$'
param SCHOLARCHAIN_EMR_CORE_INSTANCE_COUNT "2" "$RX_INT"
param SCHOLARCHAIN_EMR_EBS_ROOT_GB "32" "$RX_INT"
param SCHOLARCHAIN_EMR_IDLE_TIMEOUT_SECONDS "3600" "$RX_INT"
param SCHOLARCHAIN_EMR_MAX_STEP_MINUTES "60" "$RX_INT"
param SCHOLARCHAIN_EMR_SUBNET_ID "" '^subnet-[0-9a-f]{8,17}$'
param SCHOLARCHAIN_EMR_SERVICE_ROLE "" "$RX_IAM_NAME"
param SCHOLARCHAIN_EMR_INSTANCE_PROFILE "" "$RX_IAM_NAME"
param SCHOLARCHAIN_EMR_SECURITY_CONFIGURATION "" '^[A-Za-z0-9._-]{1,128}$'
param SCHOLARCHAIN_EMR_HADOOP_MAIN_CLASS "" "$RX_CLASS"
param SCHOLARCHAIN_EMR_SPARK_MAIN_CLASS "" "$RX_CLASS"
param SCHOLARCHAIN_EMR_RUN_ATTEMPT "1" '^[1-9][0-9]{0,3}$'
param SCHOLARCHAIN_DBLP_SNAPSHOT_DATE "" "$RX_DATE"
param SCHOLARCHAIN_OPENALEX_SNAPSHOT_DATE "" "$RX_DATE"
param SCHOLARCHAIN_OPENALEX_API_RETRIEVAL_DATE "" "$RX_DATE"
param SCHOLARCHAIN_CROSSREF_RETRIEVAL_DATE "" "$RX_DATE"
param SCHOLARCHAIN_ORCID_SNAPSHOT_DATE "" "$RX_DATE"
param SCHOLARCHAIN_EMR_PRICE_EC2_USD_PER_INSTANCE_HOUR "" "$RX_PRICE"
param SCHOLARCHAIN_EMR_PRICE_EMR_USD_PER_INSTANCE_HOUR "" "$RX_PRICE"
param SCHOLARCHAIN_EMR_PRICE_EBS_USD_PER_GB_MONTH "" "$RX_PRICE"
param SCHOLARCHAIN_EMR_PRICE_S3_USD_PER_GB_MONTH "" "$RX_PRICE"

bounded SCHOLARCHAIN_EMR_CORE_INSTANCE_COUNT 1 4
bounded SCHOLARCHAIN_EMR_EBS_ROOT_GB 16 64
bounded SCHOLARCHAIN_EMR_IDLE_TIMEOUT_SECONDS 60 7200
bounded SCHOLARCHAIN_EMR_MAX_STEP_MINUTES 5 240

calendar_date SCHOLARCHAIN_DBLP_SNAPSHOT_DATE
calendar_date SCHOLARCHAIN_OPENALEX_SNAPSHOT_DATE
calendar_date SCHOLARCHAIN_OPENALEX_API_RETRIEVAL_DATE
calendar_date SCHOLARCHAIN_CROSSREF_RETRIEVAL_DATE
calendar_date SCHOLARCHAIN_ORCID_SNAPSHOT_DATE

if is_set SCHOLARCHAIN_TAG_EXPIRATION_DATE; then
  exp_epoch="$(date -u -d "${SCHOLARCHAIN_TAG_EXPIRATION_DATE}" +%s 2>/dev/null)" \
    || die "SCHOLARCHAIN_TAG_EXPIRATION_DATE is not a valid calendar date"
  today_epoch="$(date -u -d "$(date -u +%Y-%m-%d)" +%s)"
  if ((exp_epoch < today_epoch || exp_epoch > today_epoch + 31 * 86400)); then
    die "SCHOLARCHAIN_TAG_EXPIRATION_DATE must be between today and 31 days from today (UTC)"
  fi
fi

printf '%-48s %-8s %s\n' "NAME" "SOURCE" "VALUE"
printf '%s\n' "${PARAM_ROWS[@]}"
log "unset parameters: ${#UNSET_PARAMS[@]}"

# Short aliases used in the printed commands.
REGION=$AWS_REGION
ENVIRONMENT=$SCHOLARCHAIN_ENVIRONMENT
RAW=$SCHOLARCHAIN_RAW_BUCKET
CURATED=$SCHOLARCHAIN_CURATED_BUCKET
GRAPH=$SCHOLARCHAIN_GRAPH_BUCKET
ARTIFACTS=$SCHOLARCHAIN_EMR_ARTIFACT_BUCKET
LOGS=$SCHOLARCHAIN_EMR_LOG_BUCKET
RELEASE=$SCHOLARCHAIN_EMR_RELEASE_LABEL
FALLBACK=$SCHOLARCHAIN_EMR_FALLBACK_RELEASE_LABEL
ITYPE=$SCHOLARCHAIN_EMR_INSTANCE_TYPE
CORE_N=$SCHOLARCHAIN_EMR_CORE_INSTANCE_COUNT
ROOT_GB=$SCHOLARCHAIN_EMR_EBS_ROOT_GB
IDLE_S=$SCHOLARCHAIN_EMR_IDLE_TIMEOUT_SECONDS
STEP_MIN=$SCHOLARCHAIN_EMR_MAX_STEP_MINUTES
HADOOP_MAIN=$SCHOLARCHAIN_EMR_HADOOP_MAIN_CLASS
SPARK_MAIN=$SCHOLARCHAIN_EMR_SPARK_MAIN_CLASS
ATTEMPT=$SCHOLARCHAIN_EMR_RUN_ATTEMPT
DBLP_SNAPSHOT=$SCHOLARCHAIN_DBLP_SNAPSHOT_DATE
OA_SNAPSHOT=$SCHOLARCHAIN_OPENALEX_SNAPSHOT_DATE
OA_API_DATE=$SCHOLARCHAIN_OPENALEX_API_RETRIEVAL_DATE
CROSSREF_DATE=$SCHOLARCHAIN_CROSSREF_RETRIEVAL_DATE
ORCID_SNAPSHOT=$SCHOLARCHAIN_ORCID_SNAPSHOT_DATE
DBLP_INPUT_FILE="dblp-${DBLP_SNAPSHOT}.xml.gz.prefix-16777216"
OA_HEAD_FILE="works-snapshot-${OA_SNAPSHOT}-head.jsonl"

# ---------------------------------------------------------------------------------------------
# Source revision and artifacts (local, read-only)
# ---------------------------------------------------------------------------------------------
step "source revision and packageJobs artifacts (local, read-only)"
GIT_SHA="$(timeout 10 git -C "$REPO_ROOT" rev-parse HEAD 2>/dev/null)" \
  || die "cannot read the Git revision of ${REPO_ROOT}"
GIT_SHORT="${GIT_SHA:0:12}"
DIRTY_COUNT="$(timeout 10 git -C "$REPO_ROOT" status --porcelain 2>/dev/null | wc -l | tr -d ' ')" \
  || die "cannot read the Git working-tree status"
log "revision: ${GIT_SHA}"
if [[ $DIRTY_COUNT != "0" ]]; then
  log "working tree: DIRTY (${DIRTY_COUNT} changed or untracked paths). A live phase refuses a dirty tree; the dry run continues."
else
  log "working tree: clean"
fi

JOBS_VERSION="$(grep -E '^ThisBuild / version := "[^"]+"' "$REPO_ROOT/build.sbt" | head -n 1 | sed -E 's/.*"([^"]+)".*/\1/')" \
  || true
[[ -n $JOBS_VERSION ]] || die "cannot read ThisBuild / version from build.sbt"
HADOOP_JAR="scholarchain-hadoop-${JOBS_VERSION}.jar"
SPARK_JAR="scholarchain-spark-${JOBS_VERSION}.jar"
log "packageJobs version (build.sbt ThisBuild / version): ${JOBS_VERSION}"
for spec in "hadoop:${HADOOP_JAR}" "spark:${SPARK_JAR}"; do
  mod="${spec%%:*}"
  jar="${spec#*:}"
  found=""
  for candidate in "$REPO_ROOT/modules/$mod"/target/scala-*/"$jar"; do
    if [[ -f $candidate ]]; then found=$candidate; fi
  done
  if [[ -n $found ]]; then
    log "artifact ${jar}: present, sha256 $(sha256sum "$found" | cut -d ' ' -f 1)"
  else
    log "artifact ${jar}: NOT BUILT (a live phase runs 'sbt packageJobs' on the approved commit first)"
  fi
done

# ---------------------------------------------------------------------------------------------
# Derived names and S3 prefix templates
# ---------------------------------------------------------------------------------------------
step "derived names and S3 prefix templates"
CLUSTER_NAME="scholarchain-${ENVIRONMENT}-emr-smoke-${GIT_SHORT}"
FALLBACK_CLUSTER_NAME="scholarchain-${ENVIRONMENT}-emr-smoke-mr-fallback-${GIT_SHORT}"
ARTIFACT_PREFIX="s3://${ARTIFACTS}/artifacts/scholarchain/${GIT_SHA}"
LOG_URI="s3://${LOGS}/emr-logs/scholarchain/${ENVIRONMENT}/emr-smoke/${GIT_SHA}/"
FALLBACK_LOG_URI="s3://${LOGS}/emr-logs/scholarchain/${ENVIRONMENT}/emr-smoke-mr-fallback/${GIT_SHA}/"
WORK_DIR='<live-run work directory created by the approved phase script>'
RAW_DBLP="s3://${RAW}/raw/dblp/snapshot_date=${DBLP_SNAPSHOT}"
RAW_OA_HEAD="s3://${RAW}/raw/openalex/snapshot_date=${OA_SNAPSHOT}"
RAW_OA_API="s3://${RAW}/raw/openalex/snapshot_date=api-${OA_API_DATE}"
RAW_CROSSREF="s3://${RAW}/raw/crossref/retrieval_date=${CROSSREF_DATE}"
RAW_ORCID="s3://${RAW}/raw/orcid/snapshot_date=${ORCID_SNAPSHOT}"
HADOOP_OUT_ROOT="s3://${CURATED}/hadoop"
GRAPH_EXPORT_ROOT="s3://${GRAPH}/hadoop-export/snapshot=dblp-${DBLP_SNAPSHOT}"
SPARK_OUT_ROOT="s3://${CURATED}/spark-smoke/${GIT_SHA}"
NODES=$((1 + 10#${CORE_N/<UNSET:*>/0}))

TAG_ARGS=(
  "'Course=${SCHOLARCHAIN_TAG_COURSE}'"
  "'Project=ScholarChain'"
  "'Environment=${ENVIRONMENT}'"
  "'Owner=${SCHOLARCHAIN_TAG_OWNER}'"
  "'ExpirationDate=${SCHOLARCHAIN_TAG_EXPIRATION_DATE}'"
  "'Purpose=emr-smoke-run'"
  "'ManagedBy=scripts/emr-smoke-run.sh'"
  "'SourceRevision=${GIT_SHA}'"
)
log "cluster name:          ${CLUSTER_NAME}"
log "fallback cluster name: ${FALLBACK_CLUSTER_NAME}"
log "artifact prefix:       ${ARTIFACT_PREFIX}/"
log "log URI:               ${LOG_URI}"
log "fallback log URI:      ${FALLBACK_LOG_URI}"
log "bounded DBLP input:    ${RAW_DBLP}/${DBLP_INPUT_FILE} (16 MiB gzip prefix; ~154,515 complete records were measured for the dblp-2026-11-01 local snapshot only; truncated final record is an expected reject)"
log "snapshot dates:        DBLP ${DBLP_SNAPSHOT}; OpenAlex works ${OA_SNAPSHOT}; OpenAlex API ${OA_API_DATE}; Crossref API ${CROSSREF_DATE}; ORCID ${ORCID_SNAPSHOT}"
log "Hadoop output root:    ${HADOOP_OUT_ROOT}/snapshot=dblp-${DBLP_SNAPSHOT}/run=<run ID hex computed by the driver>/"
log "graph export root:     ${GRAPH_EXPORT_ROOT}/run=<run ID hex>/"
TAGS_TEXT="$(join_space "${TAG_ARGS[@]}")"
log "tags:                  ${TAGS_TEXT}"
log "capacity:              1 primary + ${CORE_N} core x ${ITYPE}; 0 task nodes; no managed scaling; root EBS ${ROOT_GB} GiB per node"

# ---------------------------------------------------------------------------------------------
# Prerequisites a live phase must satisfy (printed, not checked live)
# ---------------------------------------------------------------------------------------------
step "prerequisites for a later human-approved phase (not checked here)"
cat <<EOF
- Phase 12 Terraform reviewed, planned, and applied through the approved process: buckets
  ${RAW}, ${CURATED}, ${GRAPH}, ${ARTIFACTS}, ${LOGS} (public access blocked, KMS default
  encryption, TLS-only bucket policy), EMR service role, EC2 instance profile scoped to those
  prefixes, security configuration (at-rest and in-transit encryption), private subnet with an S3
  gateway endpoint, and an AWS Budgets alarm on the cost-allocation tags above.
- Human approval recorded for: account, Region ${REGION}, the cost bound in the last step, and
  this command sequence; the approved commit checked out on a clean tree.
- A cluster-mode Hadoop driver class exists (see NOTE in the step list); a Spark entry point exists.
- The approved live script wraps every AWS call in a timeout, retries only idempotent calls
  (uploads, describe, wait), and always runs the teardown step, including on failure.
EOF

# ---------------------------------------------------------------------------------------------
# Build and stage
# ---------------------------------------------------------------------------------------------
step "build and stage the packageJobs jars and bounded inputs (idempotent uploads)"
begin_cmd "build jars on the approved commit"
cat <<EOF
cd ${REPO_ROOT}
test -z "\$(git status --porcelain)"   # refuse a dirty tree
sbt check
sbt packageJobs
EOF
end_cmd
begin_cmd "upload jars and bounded inputs (no overwrite of other prefixes; no deletion)"
cat <<EOF
timeout 300 aws s3 cp --region ${REGION} --no-progress --cli-connect-timeout 10 --cli-read-timeout 120 \\
  modules/hadoop/target/scala-3.3.7/${HADOOP_JAR} ${ARTIFACT_PREFIX}/${HADOOP_JAR}
timeout 300 aws s3 cp --region ${REGION} --no-progress --cli-connect-timeout 10 --cli-read-timeout 120 \\
  modules/spark/target/scala-3.3.7/${SPARK_JAR} ${ARTIFACT_PREFIX}/${SPARK_JAR}
timeout 300 aws s3 cp --region ${REGION} --no-progress --cli-connect-timeout 10 --cli-read-timeout 120 \\
  datasets/downloads/dblp/release-${DBLP_SNAPSHOT}/${DBLP_INPUT_FILE} \\
  ${RAW_DBLP}/${DBLP_INPUT_FILE}
timeout 120 aws s3 cp --region ${REGION} --no-progress --cli-connect-timeout 10 --cli-read-timeout 120 \\
  datasets/samples/dblp/dblp.dtd ${RAW_DBLP}/dblp.dtd
timeout 120 aws s3 cp --region ${REGION} --no-progress --cli-connect-timeout 10 --cli-read-timeout 120 \\
  datasets/samples/openalex/${OA_HEAD_FILE} ${RAW_OA_HEAD}/${OA_HEAD_FILE}
timeout 120 aws s3 cp --region ${REGION} --no-progress --cli-connect-timeout 10 --cli-read-timeout 120 \\
  datasets/samples/openalex/works-linked-dblp.jsonl ${RAW_OA_API}/works-linked-dblp.jsonl
timeout 120 aws s3 cp --region ${REGION} --no-progress --cli-connect-timeout 10 --cli-read-timeout 120 \\
  datasets/samples/openalex/authors-linked-dblp.jsonl ${RAW_OA_API}/authors-linked-dblp.jsonl
timeout 120 aws s3 cp --region ${REGION} --no-progress --cli-connect-timeout 10 --cli-read-timeout 120 \\
  datasets/samples/crossref/works-linked-dblp.jsonl ${RAW_CROSSREF}/works-linked-dblp.jsonl
timeout 300 aws s3 cp --region ${REGION} --no-progress --cli-connect-timeout 10 --cli-read-timeout 120 \\
  --recursive --exclude '*' --include '*.xml' datasets/samples/orcid/ ${RAW_ORCID}/
EOF
end_cmd

# ---------------------------------------------------------------------------------------------
# Steps and instance groups (file contents a live phase would write to its work directory)
# ---------------------------------------------------------------------------------------------
step "instance groups (bounded capacity; fixed size, no task group, no managed scaling)"
begin_cmd "${WORK_DIR}/instance-groups.json"
cat <<EOF
[
  {"Name": "primary", "InstanceGroupType": "MASTER", "InstanceType": "${ITYPE}", "InstanceCount": 1},
  {"Name": "core", "InstanceGroupType": "CORE", "InstanceType": "${ITYPE}", "InstanceCount": ${CORE_N}}
]
EOF
end_cmd

PROBE_SCRIPT="echo '== platform =='; hadoop version 2>&1 | head -n 3; (command -v mapred && mapred version 2>&1 | head -n 1) || echo 'mapred: NOT FOUND'; (command -v spark-submit && spark-submit --version 2>&1 | grep -m 1 -i version) || echo 'spark-submit: NOT FOUND'; java -version 2>&1 | head -n 1; echo '== typesafe-config jars on the cluster =='; find /usr/lib /usr/share/aws /usr/share/java -xdev -type f -name 'config-1.*.jar' 2>/dev/null | sort; find /usr/lib /usr/share/aws /usr/share/java -xdev -type f -iname '*typesafe*.jar' 2>/dev/null | sort; echo '== typesafe-config on the hadoop classpath =='; hadoop classpath --glob 2>/dev/null | tr ':' '\n' | grep -E '/config-1[.][0-9.]+[.]jar' || echo 'typesafe-config: not on the hadoop classpath'; echo '== typesafe-config in spark jars =='; ls /usr/lib/spark/jars 2>/dev/null | grep -E '^config-1[.]' || echo 'typesafe-config: not in /usr/lib/spark/jars'"

HADOOP_ARGS="\"--attempt\", \"${ATTEMPT}\", \"--code-version\", \"${GIT_SHA}\", \"--dblp\", \"${DBLP_SNAPSHOT}=${RAW_DBLP}/${DBLP_INPUT_FILE}\", \"--dtd\", \"${RAW_DBLP}/dblp.dtd\", \"--openalex-works\", \"${OA_SNAPSHOT}=${RAW_OA_HEAD}/${OA_HEAD_FILE}\", \"--openalex-works\", \"api-${OA_API_DATE}=${RAW_OA_API}/works-linked-dblp.jsonl\", \"--openalex-authors\", \"api-${OA_API_DATE}=${RAW_OA_API}/authors-linked-dblp.jsonl\", \"--crossref-works\", \"api-${CROSSREF_DATE}=${RAW_CROSSREF}/works-linked-dblp.jsonl\", \"--orcid\", \"${ORCID_SNAPSHOT}=${RAW_ORCID}/\", \"--output-root\", \"${HADOOP_OUT_ROOT}\", \"--export-root\", \"s3://${GRAPH}/hadoop-export\""

print_probe_step() {
  cat <<EOF
  {
    "Name": "01-platform-probe-mapreduce-and-typesafe-config",
    "ActionOnFailure": "CONTINUE",
    "Type": "CUSTOM_JAR",
    "Jar": "command-runner.jar",
    "Args": ["bash", "-c", "${PROBE_SCRIPT}"]
  },
EOF
}

print_hadoop_step() {
  cat <<EOF
  {
    "Name": "02-hadoop-bounded-pipeline-J01-J09",
    "ActionOnFailure": "TERMINATE_CLUSTER",
    "Type": "CUSTOM_JAR",
    "Jar": "${ARTIFACT_PREFIX}/${HADOOP_JAR}",
    "MainClass": "${HADOOP_MAIN}",
    "Args": [${HADOOP_ARGS}]
  }
EOF
}

step "EMR steps for the primary cluster (${RELEASE})"
begin_cmd "${WORK_DIR}/steps-primary.json"
{
  printf '[\n'
  print_probe_step
  print_hadoop_step
  printf '  ,\n'
  cat <<EOF
  {
    "Name": "03-spark-bounded-smoke",
    "ActionOnFailure": "TERMINATE_CLUSTER",
    "Type": "CUSTOM_JAR",
    "Jar": "command-runner.jar",
    "Args": ["spark-submit", "--deploy-mode", "cluster", "--conf", "spark.dynamicAllocation.enabled=false",
             "--num-executors", "${CORE_N}", "--class", "${SPARK_MAIN}",
             "${ARTIFACT_PREFIX}/${SPARK_JAR}",
             "--input", "${GRAPH_EXPORT_ROOT}/run=<run ID hex from step 02>/", "--output", "${SPARK_OUT_ROOT}/"]
  }
]
EOF
}
end_cmd
log "NOTE: no cluster-mode Hadoop driver exists yet. scholarchain.hadoop.pipeline.LocalBoundedPipeline"
log "      forces mapreduce.framework.name=local and fs.defaultFS=file:/// (Pipeline.localConfiguration),"
log "      so it cannot run J01-J09 on YARN against S3. The step 02 arguments are a PROPOSED driver"
log "      contract (LocalBoundedPipeline flags plus --output-root and --export-root) for hadoop-engineer"
log "      in Phase 12. SCHOLARCHAIN_EMR_HADOOP_MAIN_CLASS stays unset until that class exists."
log "NOTE: no Spark entry point exists yet (modules/spark has no sources; Phase 6). Step 03 is a template."

# ---------------------------------------------------------------------------------------------
# Create the primary cluster
# ---------------------------------------------------------------------------------------------
step "create the bounded primary cluster (${RELEASE}, auto-termination, logs to S3, tags)"
begin_cmd "create-cluster, primary"
cat <<EOF
timeout 300 aws emr create-cluster \\
  --region ${REGION} \\
  --name ${CLUSTER_NAME} \\
  --release-label ${RELEASE} \\
  --applications Name=Hadoop Name=Spark \\
  --instance-groups file://${WORK_DIR}/instance-groups.json \\
  --ebs-root-volume-size ${ROOT_GB} \\
  --ec2-attributes SubnetId=${SCHOLARCHAIN_EMR_SUBNET_ID},InstanceProfile=${SCHOLARCHAIN_EMR_INSTANCE_PROFILE} \\
  --service-role ${SCHOLARCHAIN_EMR_SERVICE_ROLE} \\
  --security-configuration ${SCHOLARCHAIN_EMR_SECURITY_CONFIGURATION} \\
  --log-uri ${LOG_URI} \\
  --auto-termination-policy IdleTimeout=${IDLE_S} \\
  --step-concurrency-level 1 \\
  --steps file://${WORK_DIR}/steps-primary.json \\
  --tags ${TAGS_TEXT} \\
  --cli-connect-timeout 10 --cli-read-timeout 120 \\
  --query ClusterId --output text
# -> CLUSTER_ID (recorded in the live run log)
EOF
end_cmd

step "wait for the primary steps (bounded by SCHOLARCHAIN_EMR_MAX_STEP_MINUTES=${STEP_MIN}) and read results"
begin_cmd "wait and inspect, read-only"
cat <<EOF
timeout 60 aws emr list-steps --region ${REGION} --cluster-id <CLUSTER_ID> \\
  --cli-connect-timeout 10 --cli-read-timeout 60 --output json
timeout $((10#${STEP_MIN/<UNSET:*>/60} * 60)) aws emr wait step-complete --region ${REGION} \\
  --cluster-id <CLUSTER_ID> --step-id <STEP_ID of 02-hadoop-bounded-pipeline-J01-J09>
timeout 60 aws emr describe-step --region ${REGION} --cluster-id <CLUSTER_ID> \\
  --step-id <STEP_ID of 01-platform-probe-mapreduce-and-typesafe-config> \\
  --cli-connect-timeout 10 --cli-read-timeout 60 --query Step.Status --output json
timeout 120 aws s3 cp --region ${REGION} --no-progress \\
  ${LOG_URI}<CLUSTER_ID>/steps/<STEP_ID of 01-platform-probe-mapreduce-and-typesafe-config>/stdout.gz - | gzip -dc
timeout 120 aws s3 ls --region ${REGION} --recursive ${HADOOP_OUT_ROOT}/snapshot=dblp-${DBLP_SNAPSHOT}/
EOF
end_cmd
cat <<'EOF'
Typesafe Config decision rule (recorded in the Phase 12 report):
- probe prints a config-1.x jar on the Hadoop classpath or in /usr/lib/spark/jars:
  record the path and version; hadoop-engineer and build-engineer decide between
  mapreduce.job.user.classpath.first / spark.{driver,executor}.userClassPathFirst and shading the
  bundled com.typesafe.config (a build-engineer change). The smoke run is not accepted until then.
- probe prints "not on the hadoop classpath" and "not in /usr/lib/spark/jars": the bundled
  Typesafe Config in the job jars is the only copy; record the probe output as evidence.
- probe prints "mapred: NOT FOUND" or step 02 fails because MapReduce is unavailable on
  emr-spark-8.1.0: run the EMR 7.x MapReduce-only fallback below.
Note: the wait has its own attempt limit in the AWS CLI (UNVERIFIED); the timeout above is the
hard bound and the live script tears down when it expires.
EOF

# ---------------------------------------------------------------------------------------------
# EMR 7.x MapReduce-only fallback
# ---------------------------------------------------------------------------------------------
step "EMR 7.x MapReduce-only fallback (only if MapReduce is unavailable or fails on ${RELEASE})"
begin_cmd "${WORK_DIR}/steps-fallback.json"
{
  printf '[\n'
  print_probe_step
  print_hadoop_step
  printf ']\n'
}
end_cmd
begin_cmd "create-cluster, MapReduce-only fallback (Hadoop application only; same bounds and tags)"
cat <<EOF
timeout 300 aws emr create-cluster \\
  --region ${REGION} \\
  --name ${FALLBACK_CLUSTER_NAME} \\
  --release-label ${FALLBACK} \\
  --applications Name=Hadoop \\
  --instance-groups file://${WORK_DIR}/instance-groups.json \\
  --ebs-root-volume-size ${ROOT_GB} \\
  --ec2-attributes SubnetId=${SCHOLARCHAIN_EMR_SUBNET_ID},InstanceProfile=${SCHOLARCHAIN_EMR_INSTANCE_PROFILE} \\
  --service-role ${SCHOLARCHAIN_EMR_SERVICE_ROLE} \\
  --security-configuration ${SCHOLARCHAIN_EMR_SECURITY_CONFIGURATION} \\
  --log-uri ${FALLBACK_LOG_URI} \\
  --auto-termination-policy IdleTimeout=${IDLE_S} \\
  --step-concurrency-level 1 \\
  --steps file://${WORK_DIR}/steps-fallback.json \\
  --tags ${TAGS_TEXT} 'Fallback=emr-7x-mapreduce-only' \\
  --cli-connect-timeout 10 --cli-read-timeout 120 \\
  --query ClusterId --output text
# -> FALLBACK_CLUSTER_ID. Spark stays on ${RELEASE}; the fallback is for MapReduce only.
# The fallback runs only after the primary cluster has been torn down (one cluster at a time).
EOF
end_cmd

# ---------------------------------------------------------------------------------------------
# Teardown
# ---------------------------------------------------------------------------------------------
step "teardown (always, including on failure or timeout; S3 outputs and logs are kept)"
begin_cmd "terminate and confirm"
cat <<EOF
timeout 120 aws emr terminate-clusters --region ${REGION} --cluster-ids <CLUSTER_ID> \\
  --cli-connect-timeout 10 --cli-read-timeout 60
timeout 3600 aws emr wait cluster-terminated --region ${REGION} --cluster-id <CLUSTER_ID>
timeout 60 aws emr describe-cluster --region ${REGION} --cluster-id <CLUSTER_ID> \\
  --cli-connect-timeout 10 --cli-read-timeout 60 --query Cluster.Status --output json
# Same three commands with <FALLBACK_CLUSTER_ID> if the fallback cluster was created.
# No S3 object is deleted here. Removing smoke outputs, logs, or staged inputs is done only by
# scripts/cleanup.sh after explicit human invocation and a listed resource inventory.
EOF
end_cmd

# ---------------------------------------------------------------------------------------------
# Cost estimate
# ---------------------------------------------------------------------------------------------
step "itemized cost estimate (no price was fetched by this script)"
P_EC2=$SCHOLARCHAIN_EMR_PRICE_EC2_USD_PER_INSTANCE_HOUR
P_EMR=$SCHOLARCHAIN_EMR_PRICE_EMR_USD_PER_INSTANCE_HOUR
P_EBS=$SCHOLARCHAIN_EMR_PRICE_EBS_USD_PER_GB_MONTH
P_S3=$SCHOLARCHAIN_EMR_PRICE_S3_USD_PER_GB_MONTH
readonly PROVISION_MIN=15
readonly S3_GB_BOUND=3
EXPECTED_MIN=$((PROVISION_MIN + 10#${STEP_MIN}))
IDLE_MIN=$(((10#${IDLE_S} + 59) / 60))
WORST_MIN=$((EXPECTED_MIN + IDLE_MIN))
GB_ROOT=$((NODES * 10#${ROOT_GB}))
UNPRICED=0

# money PRICE QUANTITY -> USD with 4 decimals, or UNVERIFIED when the price is unset
money() {
  if [[ $1 == "<UNSET:"* ]]; then
    printf 'UNVERIFIED'
  else
    awk -v p="$1" -v q="$2" 'BEGIN { printf "%.4f USD", p * q }'
  fi
}
hours() { awk -v m="$1" 'BEGIN { printf "%.4f", m / 60 }'; }

INST_H_EXP="$(awk -v n="$NODES" -v m="$EXPECTED_MIN" 'BEGIN { printf "%.4f", n * m / 60 }')"
INST_H_IDLE="$(awk -v n="$NODES" -v m="$IDLE_MIN" 'BEGIN { printf "%.4f", n * m / 60 }')"
GBMONTH_EXP="$(awk -v g="$GB_ROOT" -v m="$EXPECTED_MIN" 'BEGIN { printf "%.6f", g * m / 60 / 730 }')"
GBMONTH_IDLE="$(awk -v g="$GB_ROOT" -v m="$IDLE_MIN" 'BEGIN { printf "%.6f", g * m / 60 / 730 }')"

cat <<EOF
Assumptions:
  A1 nodes = 1 primary + ${CORE_N} core = ${NODES} x ${ITYPE}, On-Demand, fixed size (no task nodes, no scaling).
  A2 provisioning and bootstrap time = ${PROVISION_MIN} min (assumed, not measured).
  A3 step time budget = SCHOLARCHAIN_EMR_MAX_STEP_MINUTES = ${STEP_MIN} min (local J01-J09 run on 2 local
     slots measured minutes, not hours; the EMR time is not yet measured).
  A4 expected lifetime = A2 + A3 = ${EXPECTED_MIN} min ($(hours "$EXPECTED_MIN") h) when teardown runs right after step 03.
  A5 worst-case lifetime = A4 + idle timeout ${IDLE_MIN} min = ${WORST_MIN} min ($(hours "$WORST_MIN") h), if
     teardown never runs and only the auto-termination idle timeout ends the cluster.
  A6 EC2 and EMR are billed per second with a one-minute minimum (UNVERIFIED for ${RELEASE}).
  A7 root EBS ${ROOT_GB} GiB per node, prorated over 730 h per month; no extra EBS volumes.
  A8 S3 data <= ${S3_GB_BOUND} GB kept for at most one month until cleanup.sh runs (local run: DBLP
     input 16 MiB; J06 candidates ~860 MB snappy; all outputs and logs together assumed < ${S3_GB_BOUND} GB).
  A9 same-Region traffic through an S3 gateway endpoint; no NAT gateway data processing, no
     internet egress (depends on the Phase 12 network design: UNVERIFIED).
  Prices are never fetched by this script. A price shown as USD comes from a human-supplied
  SCHOLARCHAIN_EMR_PRICE_* variable for Region ${REGION} and must be checked against the AWS
  price list before approval; an unset price is shown as UNVERIFIED.

Item                                             Quantity                         Unit price               Cost
EOF
row() { printf '%-48s %-32s %-24s %s\n' "$1" "$2" "$3" "$4"; }
for pv in P_EC2 P_EMR P_EBS P_S3; do
  if [[ ${!pv} == "<UNSET:"* ]]; then UNPRICED=$((UNPRICED + 1)); fi
done
# unit PRICE SUFFIX -> "0.123/instance-h" or "not supplied"
unit() {
  if [[ $1 == "<UNSET:"* ]]; then printf 'not supplied'; else printf '%s USD/%s' "$1" "$2"; fi
}
row "C1 EC2 instance-hours, expected (A4)" "${INST_H_EXP} instance-h" "$(unit "$P_EC2" instance-h)" "$(money "$P_EC2" "$INST_H_EXP")"
row "C2 EMR surcharge, expected (A4)" "${INST_H_EXP} instance-h" "$(unit "$P_EMR" instance-h)" "$(money "$P_EMR" "$INST_H_EXP")"
row "C3 root EBS, expected (A7)" "${GBMONTH_EXP} GB-month" "$(unit "$P_EBS" GB-month)" "$(money "$P_EBS" "$GBMONTH_EXP")"
row "C4 S3 storage, one month (A8)" "${S3_GB_BOUND} GB-month" "$(unit "$P_S3" GB-month)" "$(money "$P_S3" "$S3_GB_BOUND")"
row "C5 S3 requests (PUT, GET, LIST)" "< 100,000 requests (assumed)" "not supplied" "UNVERIFIED"
row "C6 data transfer and NAT (A9)" "0 GB assumed" "not supplied" "UNVERIFIED"
row "C7 CloudWatch (EMR logs go to S3)" "0 custom metrics assumed" "not supplied" "UNVERIFIED"
row "W1 EC2, idle-timeout overrun (A5)" "${INST_H_IDLE} instance-h" "$(unit "$P_EC2" instance-h)" "$(money "$P_EC2" "$INST_H_IDLE")"
row "W2 EMR surcharge, idle-timeout overrun (A5)" "${INST_H_IDLE} instance-h" "$(unit "$P_EMR" instance-h)" "$(money "$P_EMR" "$INST_H_IDLE")"
row "W3 root EBS, idle-timeout overrun (A5)" "${GBMONTH_IDLE} GB-month" "$(unit "$P_EBS" GB-month)" "$(money "$P_EBS" "$GBMONTH_IDLE")"
row "F1 fallback cluster, if used" "C1+C2+C3 again (W1-W3 worst)" "as above" "same as C1-C3 (W1-W3)"

if ((UNPRICED == 0)); then
  EXPECTED_TOTAL="$(awk -v e="$P_EC2" -v r="$P_EMR" -v b="$P_EBS" -v s="$P_S3" -v ih="$INST_H_EXP" -v gm="$GBMONTH_EXP" -v sg="$S3_GB_BOUND" \
    'BEGIN { printf "%.4f", ih * (e + r) + gm * b + sg * s }')"
  WORST_TOTAL="$(awk -v e="$P_EC2" -v r="$P_EMR" -v b="$P_EBS" -v s="$P_S3" -v ih="$INST_H_EXP" -v iw="$INST_H_IDLE" -v gm="$GBMONTH_EXP" -v gw="$GBMONTH_IDLE" -v sg="$S3_GB_BOUND" \
    'BEGIN { printf "%.4f", 2 * ((ih + iw) * (e + r) + (gm + gw) * b) + sg * s }')"
  log "cost, priced items C1-C4: ${EXPECTED_TOTAL} USD expected; ${WORST_TOTAL} USD worst case (primary and fallback both at A5). C5-C7 stay UNVERIFIED."
else
  log "cost total: UNVERIFIED (${UNPRICED} of 4 unit prices not supplied; C5-C7 always UNVERIFIED)"
fi

# ---------------------------------------------------------------------------------------------
# Result
# ---------------------------------------------------------------------------------------------
step "result"
log "RESULT: DRY-RUN COMPLETE. No AWS CLI or SDK call was made, no credential was read, no file was written."
if ((${#UNSET_PARAMS[@]} > 0)); then
  log "live readiness: NOT READY (${#UNSET_PARAMS[@]} unset parameters: $(join_space "${UNSET_PARAMS[@]}"))"
else
  log "live readiness: parameters complete; still requires the cluster-mode Hadoop driver, the Spark entry point, and human approval (Phase 12 or 14)"
fi
exit 0
