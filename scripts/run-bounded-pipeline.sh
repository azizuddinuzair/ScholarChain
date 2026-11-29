#!/usr/bin/env bash
# scripts/run-bounded-pipeline.sh -- one bounded batch run on two transient EMR clusters, one after
# the other: a Hadoop MapReduce cluster, then a Spark cluster (amendment 8, docs/agents.md
# decision 22; Phase 14 pre-flight ruling R1).
# Owner: infra-engineer. Supersedes scripts/emr-smoke-run.sh (kept as the Phase 4 dry-run record).
#
# Steps:
#   01 preflight: tools, clean tree (the jars carry the commit as --code-version), the jars from
#      `sbt packageJobs` (the halves that run), the selected DBLP slice and the enrichment samples
#      (Hadoop half only)
#   02 Terraform outputs (local state, no AWS call): Region, the release labels
#      (emr.hadoop_release_label, emr.spark_release_label; no release label is written in this
#      script), the `emr` shape selected by the emr_mode switch (multi-node = 1 primary + N core;
#      single-node = one primary and no core group), roles, security configuration, subnet,
#      security groups, log URI, buckets, default tags; the shape's vCPU total is checked against
#      the EC2 quota output
#   03 uploads (idempotent, retried): the jars and config/scholarchain.conf to
#      s3://<data>/artifacts/<sha>/; Hadoop half: the DBLP slice, DTD and enrichment samples to
#      s3://<data>/raw/dblp-<snapshot>-works-<N>/; Spark half: optional upload of a local ER
#      decisions run, and a check that s3://<data>/er-decisions/run=<er run>/ exists
#   04 EMR step and instance-group definitions in target/pipeline/<label>/:
#        hadoop-steps.json: the D68 PipelineDriver command (modules/hadoop/README.md "EMR command
#          line"), run with the user classpath first (HADOOP_USER_CLASSPATH_FIRST=true for the
#          driver JVM, -D mapreduce.job.user.classpath.first=true for the tasks), so the job jar's
#          bundled Scala libraries win over anything on the cluster; ActionOnFailure TERMINATE_CLUSTER
#        spark-steps.json: the D71 spark-submit command (modules/spark/README.md) with an
#          uncompressed Spark event log on the cluster's HDFS (ActionOnFailure CONTINUE), then a
#          collector step that copies the event logs to <log uri>/<label>-spark/spark-events/
#          (ActionOnFailure TERMINATE_CLUSTER)
#   Then, for each half that runs (Hadoop first, then Spark; never both clusters at once, because
#   the EC2 quota is 8 vCPU):
#      a. refuse when any EMR cluster in the Region is active (read-only list-clusters --active)
#      b. create the transient cluster: Hadoop half on hadoop_release_label with
#         Applications=Hadoop; Spark half on spark_release_label with Applications=Spark;
#         --auto-terminate (ends after the last step) plus an auto-termination idle-timeout policy
#         (terraform output emr.idle_timeout_seconds), on-demand instances, the project tags, logs to
#         <log uri>/<label>-hadoop/ or <label>-spark/
#      c. bounded wait (--max-wait-minutes, per cluster) until TERMINATED; on timeout or
#         interruption the script terminates the cluster it created (by cluster ID, nothing else)
#         and exits 5
#      d. cluster and step timelines (describe-cluster, list-steps); download outputs written since
#         the half started: Hadoop _counters.json, run-manifest.json, run-outputs.json under
#         hadoop/; Spark JSON files under 5 MB under graph/; Spark half also downloads the event
#         logs and writes spark/stage-metrics.tsv (one row per completed stage attempt)
#      e. append the half's section to target/pipeline/<label>/run-record.txt: cluster ID, name,
#         release label, applications, shape, final state, cluster timeline, step states and
#         timelines, run IDs, S3 locations, start and end times (UTC)
#   A failed Hadoop half stops the run before the Spark cluster is created.
#
# DBLP slice: --works selects a prepared slice of the first N complete DBLP records of the snapshot,
# by default datasets/downloads/dblp/release-<snapshot>/slices/dblp-<snapshot>-works-<N>.xml (an
# uncompressed file, so the driver splits it at record starts). This script uploads the slice; the
# slicing tool is dataset-engineer's.
#
# Usage: scripts/run-bounded-pipeline.sh --works 10000|50000 [--er-run-id HEX] [--er-run-local DIR]
#          [--hadoop-only | --spark-only] [--env NAME] [--region REGION] [--dblp-snapshot YYYY-MM-DD]
#          [--dblp-slice-file PATH] [--attempt N] [--max-wait-minutes N] [--dry-run] [--help]
#   --works N             slice size: 10000 or 50000 (also part of the run label)
#   --er-run-id HEX       ER decisions run already in s3://<data>/er-decisions/run=<HEX>/ (Spark half)
#   --er-run-local DIR    a local ER run directory named run=<HEX>; uploaded first (sets --er-run-id)
#   --hadoop-only         run only the Hadoop half (no ER run needed)
#   --spark-only          run only the Spark half (needs the ER run; the Hadoop outputs it names
#                         must already be in s3://<data>/hadoop/ from an earlier Hadoop half)
#   --env NAME            environment (default course)
#   --region REGION       Region; default is the Terraform output `region`
#   --dblp-snapshot D     DBLP release date (default 2026-11-01, the pinned release)
#   --dblp-slice-file P   override the slice path
#   --attempt N           PipelineDriver --attempt (default 1; a rerun with the same inputs and code
#                         computes the same run ID and is refused by the driver, so raise it)
#   --max-wait-minutes N  bound of the wait for each cluster to finish (default 180, 10..360)
#   --dry-run             print every command and the step JSON; exit 0 without calling AWS
#
# Cost: one pipeline run per window (infra/terraform/README.md, window cost estimate). Window cost
# rule (Phase 14 pre-flight R6, a human decision, not checked here): the --works 50000 runs happen
# only if the running window estimate is under $9 at that time. Prerequisites: the AWS CLI v2, jq,
# Terraform (outputs), git, sha256sum, an applied environment, the bootstrap identity's credentials
# in this shell. Step markers: "[run-bounded-pipeline] STEP NN:".
# Exit codes: 0 every step of every half that ran COMPLETED, 2 usage, 3 refused (dirty tree, quota,
# another active cluster), 4 precondition, 5 wait timeout (cluster terminated), 6 a step or a
# cluster failed.

set -Eeuo pipefail

# shellcheck source=scripts/lib/common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"
sc_init "run-bounded-pipeline"

usage() { sc_usage "${BASH_SOURCE[0]}"; }

WORKS=""
ER_RUN_ID=""
ER_LOCAL=""
RUN_HADOOP=1
RUN_SPARK=1
ENV_NAME="course"
REGION_FLAG=""
SNAPSHOT="2026-11-01"
SLICE_FILE=""
ATTEMPT=1
MAX_WAIT_MIN=180
DRY=0
while (($# > 0)); do
  case $1 in
    -h | --help)
      usage
      exit 0
      ;;
    --dry-run) DRY=1 ;;
    --works)
      [[ $# -ge 2 && $2 =~ ^(10000|50000)$ ]] || sc_die 2 "--works must be 10000 or 50000"
      WORKS=$2
      shift
      ;;
    --er-run-id)
      [[ $# -ge 2 && $2 =~ ^[0-9a-f]{8,64}$ ]] || sc_die 2 "--er-run-id needs the hexadecimal ER run ID"
      ER_RUN_ID=$2
      shift
      ;;
    --er-run-local)
      [[ $# -ge 2 ]] || sc_die 2 "--er-run-local needs a directory"
      ER_LOCAL=$2
      shift
      ;;
    --hadoop-only)
      ((RUN_HADOOP)) || sc_die 2 "--hadoop-only and --spark-only exclude each other"
      RUN_SPARK=0
      ;;
    --spark-only)
      ((RUN_SPARK)) || sc_die 2 "--hadoop-only and --spark-only exclude each other"
      RUN_HADOOP=0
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
    --dblp-snapshot)
      [[ $# -ge 2 && $2 =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}$ ]] || sc_die 2 "--dblp-snapshot needs YYYY-MM-DD"
      SNAPSHOT=$2
      shift
      ;;
    --dblp-slice-file)
      [[ $# -ge 2 ]] || sc_die 2 "--dblp-slice-file needs a path"
      SLICE_FILE=$2
      shift
      ;;
    --attempt)
      [[ $# -ge 2 && $2 =~ ^[1-9][0-9]{0,3}$ ]] || sc_die 2 "--attempt needs a positive integer"
      ATTEMPT=$2
      shift
      ;;
    --max-wait-minutes)
      if ! { [[ $# -ge 2 && $2 =~ ^[0-9]{2,3}$ ]] && (($2 >= 10 && $2 <= 360)); }; then sc_die 2 "--max-wait-minutes must be 10..360"; fi
      MAX_WAIT_MIN=$2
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
[[ -n $WORKS ]] || sc_die 2 "--works is required (10000 or 50000)"
if [[ -n $ER_LOCAL ]]; then
  base="$(basename "$ER_LOCAL")"
  [[ $base =~ ^run=([0-9a-f]{8,64})$ ]] || sc_die 2 "--er-run-local must be a directory named run=<hex>"
  ER_RUN_ID="${BASH_REMATCH[1]}"
fi
if ((RUN_SPARK)) && [[ -z $ER_RUN_ID ]]; then
  sc_die 2 "the Spark half needs --er-run-id or --er-run-local (or pass --hadoop-only)"
fi
if ((!RUN_SPARK)) && [[ -n $ER_RUN_ID ]]; then
  sc_die 2 "--hadoop-only takes no --er-run-id or --er-run-local"
fi
if ((RUN_HADOOP && RUN_SPARK)); then
  HALVES="hadoop spark"
elif ((RUN_HADOOP)); then
  HALVES="hadoop"
else
  HALVES="spark"
fi

cd "$SC_REPO_ROOT"
TF_DIR="$(sc_tf_dir "$ENV_NAME")"
STAMP="$(sc_stamp)"
START_UTC="$(sc_utc)"
# Enrichment samples and their snapshot labels: the committed samples, with the labels of the local
# bounded run (Phase 4 to 10 reports); every flag is optional for the driver.
readonly OA_WORKS_HEAD="datasets/samples/openalex/works-snapshot-2026-10-14-head.jsonl"
readonly OA_WORKS_API="datasets/samples/openalex/works-linked-dblp.jsonl"
readonly OA_AUTHORS_API="datasets/samples/openalex/authors-linked-dblp.jsonl"
readonly CROSSREF_API="datasets/samples/crossref/works-linked-dblp.jsonl"
readonly ORCID_DIR="datasets/samples/orcid"
readonly DTD_FILE="datasets/samples/dblp/dblp.dtd"
readonly CONFIG_FILE="config/scholarchain.conf"
# Spark event log directory on the Spark cluster's HDFS (the EMR default Spark event log location;
# cluster-local, copied to S3 by the collector step before the cluster terminates).
readonly SPARK_EVENT_DIR="hdfs:///var/log/spark/apps"
# Release label formats (not values; the values come only from the Terraform outputs).
readonly RX_HADOOP_RELEASE='^emr-[0-9]+[.][0-9]+[.][0-9]+$'
readonly RX_SPARK_RELEASE='^emr-spark-[0-9]+[.][0-9]+[.][0-9]+$'

sc_step "preflight (halves: ${HALVES})"
sc_require_cmd aws jq terraform git sha256sum
GIT_SHA="$(sc_git_sha)"
sc_log "commit: ${GIT_SHA}"
sc_require_clean_tree "a pipeline run (the jars and outputs carry the commit as --code-version)"
VERSION="$(sc_build_version)"
SCALA_DIR="$(sc_scala_dir)"
HADOOP_JAR="modules/hadoop/target/${SCALA_DIR}/scholarchain-hadoop-${VERSION}.jar"
SPARK_JAR="modules/spark/target/${SCALA_DIR}/scholarchain-spark-${VERSION}.jar"
SLICE_FILE="${SLICE_FILE:-datasets/downloads/dblp/release-${SNAPSHOT}/slices/dblp-${SNAPSHOT}-works-${WORKS}.xml}"
[[ -f $CONFIG_FILE ]] || sc_refuse 4 "missing ${CONFIG_FILE}"
SLICE_SHA="none (Spark half only)"
if ((RUN_HADOOP)); then
  for f in "$HADOOP_JAR" "$DTD_FILE" "$OA_WORKS_HEAD" "$OA_WORKS_API" "$OA_AUTHORS_API" "$CROSSREF_API"; do
    [[ -f $f ]] || sc_refuse 4 "missing ${f} (jars: run 'sbt packageJobs' or scripts/package.sh)"
  done
  if [[ -f $SLICE_FILE ]]; then
    SLICE_SHA="$(sc_sha256 "$SLICE_FILE")"
    sc_log "DBLP slice: ${SLICE_FILE} (sha256 ${SLICE_SHA})"
  else
    sc_refuse 4 "DBLP slice ${SLICE_FILE} not found: prepare the first ${WORKS} complete records of the ${SNAPSHOT} release there (slicing tool: dataset-engineer), or pass --dblp-slice-file"
    SLICE_SHA="<slice sha256>"
  fi
fi
((RUN_SPARK)) && { [[ -f $SPARK_JAR ]] || sc_refuse 4 "missing ${SPARK_JAR} (run 'sbt packageJobs')"; }
[[ -z $ER_LOCAL || -d $ER_LOCAL ]] || sc_refuse 4 "--er-run-local ${ER_LOCAL} is not a directory"
if [[ $WORKS == 50000 ]]; then
  sc_warn "window cost rule (pre-flight R6): run --works 50000 only if the running window estimate is under \$9 now"
fi
SLICE_NAME="$(basename "$SLICE_FILE")"
LABEL="w${WORKS}-${GIT_SHA:0:12}-${STAMP}"
WORK_DIR="target/pipeline/${LABEL}"
RECORD="${WORK_DIR}/run-record.txt"
CONFIG_SHA="$(sc_sha256 "$CONFIG_FILE")"

sc_step "Terraform outputs: Region, release labels, and the EMR shape selected by emr_mode"
if ! sc_tf_load_outputs "$TF_DIR" && ! ((SC_DRY_RUN)); then
  sc_die 4 "no Terraform outputs for ${ENV_NAME}: the environment must be applied first"
fi
sc_resolve_region "$REGION_FLAG"
E() { sc_tf_get ".emr.value.${1}" "<terraform output emr.${1}>"; }
MODE="$(E mode)"
HADOOP_RELEASE="$(E hadoop_release_label)"
SPARK_RELEASE="$(E spark_release_label)"
PRIMARY_TYPE="$(E primary_instance_type)"
CORE_COUNT="$(E core_instance_count)"
TOTAL_VCPU="$(E total_vcpus)"
VCPU_QUOTA="$(E ec2_vcpu_quota)"
IDLE_S="$(E idle_timeout_seconds)"
SERVICE_ROLE="$(E service_role)"
INSTANCE_PROFILE="$(E instance_profile)"
SECURITY_CONFIG="$(E security_configuration)"
SUBNET="$(E subnet_id)"
SG_PRIMARY="$(E primary_security_group)"
SG_CORE="$(E core_security_group)"
LOG_URI="$(E log_uri)"
BUCKET="$(E data_bucket)"
NAME_PREFIX="$(sc_tf_get '.name_prefix.value' '<terraform output name_prefix>')"
if ((SC_DRY_RUN)) && [[ -z $SC_TF_OUT ]]; then
  CORE_COUNT=2 TOTAL_VCPU=6 VCPU_QUOTA=8 IDLE_S=1800
  sc_log "DRY-RUN: shape shown for the default multi-node mode (1 primary + 2 core); single-node has no core group"
else
  if ((RUN_HADOOP)); then
    [[ $HADOOP_RELEASE =~ $RX_HADOOP_RELEASE ]] || sc_die 4 "terraform output emr.hadoop_release_label '${HADOOP_RELEASE}' is not an emr-X.Y.Z label"
  fi
  if ((RUN_SPARK)); then
    [[ $SPARK_RELEASE =~ $RX_SPARK_RELEASE ]] || sc_die 4 "terraform output emr.spark_release_label '${SPARK_RELEASE}' is not an emr-spark-X.Y.Z label"
  fi
fi
CORE_TYPE=""
if ((CORE_COUNT > 0)); then CORE_TYPE="$(E core_instance_type)"; fi
SHAPE_TEXT="1 x ${PRIMARY_TYPE} primary + ${CORE_COUNT} x ${CORE_TYPE:-none} core (${TOTAL_VCPU} vCPU, on-demand)"
sc_log "emr_mode ${MODE}: ${SHAPE_TEXT} per cluster, of the ${VCPU_QUOTA} vCPU EC2 quota; one cluster at a time"
((RUN_HADOOP)) && sc_log "Hadoop half: release ${HADOOP_RELEASE}, Applications=Hadoop"
((RUN_SPARK)) && sc_log "Spark half: release ${SPARK_RELEASE}, Applications=Spark"
((TOTAL_VCPU <= VCPU_QUOTA)) || sc_refuse 3 "the EMR shape needs ${TOTAL_VCPU} vCPU, above the EC2 quota ${VCPU_QUOTA}"
TAG_ARGS=()
if [[ -n $SC_TF_OUT ]]; then
  mapfile -t TAG_ARGS < <(jq -r '.default_tags.value | to_entries[] | "\(.key)=\(.value)"' <<<"$SC_TF_OUT")
else
  # Dry run without outputs: the same keys as the default_tags output (locals.tf), ManagedBy included.
  TAG_ARGS=("Course=<tag>" "Project=<tag>" "Environment=<tag>" "Owner=<tag>" "CostCenter=<tag>" "ExpirationDate=<tag>"
    "ManagedBy=<tag>")
fi
# The script's own provenance tag is LaunchedBy, never ManagedBy: ManagedBy is one of the Terraform
# default tags, and EMR rejects RunJobFlow when two tags share a key (window repair 03, R3).
TAG_ARGS+=("Purpose=bounded-pipeline" "Works=${WORKS}" "SourceRevision=${GIT_SHA}" "RunLabel=${LABEL}"
  "LaunchedBy=scripts/run-bounded-pipeline.sh" "for-use-with-amazon-emr-managed-policies=true")
# Duplicate-key check before any CLI call. "Half" is appended per half in run_half, so it is
# checked here too. Tag keys are case-sensitive in EMR, so the comparison is exact.
check_tag_keys() {
  local -A seen=()
  local t k dups=()
  for t in "$@"; do
    k="${t%%=*}"
    [[ -n $k && $k != "$t" ]] || sc_die 4 "malformed tag (expected Key=Value): ${t}"
    if [[ -n ${seen[$k]:-} ]]; then dups+=("$k"); fi
    seen[$k]=1
  done
  ((${#dups[@]} == 0)) || sc_die 4 "duplicate EMR tag keys: ${dups[*]}; EMR rejects RunJobFlow with duplicate keys"
}
check_tag_keys "${TAG_ARGS[@]}" "Half=<half>"
sc_log "EMR tags (${#TAG_ARGS[@]} plus Half=<half>; keys unique):"
for _t in "${TAG_ARGS[@]}"; do sc_log "  tag ${_t}"; done
unset _t

S3="s3://${BUCKET}"
ART="${S3}/artifacts/${GIT_SHA}"
RAW_PREFIX="raw/dblp-${SNAPSHOT}-works-${WORKS}"
RAW="${S3}/${RAW_PREFIX}"
HADOOP_ROOT="${S3}/hadoop"
GRAPH_ROOT="${S3}/graph"
ER_DIR="${S3}/er-decisions/run=${ER_RUN_ID}"
SPARK_LOG_URI="${LOG_URI%/}/${LABEL}-spark/"
HADOOP_LOG_URI="${LOG_URI%/}/${LABEL}-hadoop/"
EVENTS_URI="${SPARK_LOG_URI}spark-events/"

sc_step "uploads (idempotent; retried at most 3 times)"
up() { sc_run sc_retry 3 10 timeout 600 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 120 s3 cp --only-show-errors "$@"; }
up "$CONFIG_FILE" "${ART}/scholarchain.conf"
if ((RUN_HADOOP)); then
  up "$HADOOP_JAR" "${ART}/$(basename "$HADOOP_JAR")"
  up "$SLICE_FILE" "${RAW}/dblp/${SLICE_NAME}"
  up "$DTD_FILE" "${RAW}/dblp/dblp.dtd"
  up "$OA_WORKS_HEAD" "${RAW}/openalex/$(basename "$OA_WORKS_HEAD")"
  up "$OA_WORKS_API" "${RAW}/openalex/$(basename "$OA_WORKS_API")"
  up "$OA_AUTHORS_API" "${RAW}/openalex/$(basename "$OA_AUTHORS_API")"
  up "$CROSSREF_API" "${RAW}/crossref/$(basename "$CROSSREF_API")"
  up --recursive --exclude '*' --include '*.xml' "$ORCID_DIR/" "${RAW}/orcid/"
fi
if ((RUN_SPARK)); then
  up "$SPARK_JAR" "${ART}/$(basename "$SPARK_JAR")"
  if [[ -n $ER_LOCAL ]]; then
    up --recursive "${ER_LOCAL%/}/" "${ER_DIR}/"
  fi
  if ((SC_DRY_RUN)); then
    sc_aws_capture 60 s3api list-objects-v2 --bucket "$BUCKET" --prefix "er-decisions/run=${ER_RUN_ID}/" --max-keys 1 --query KeyCount --output text >/dev/null
  else
    n="$(sc_retry 3 5 timeout 60 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 60 \
      s3api list-objects-v2 --bucket "$BUCKET" --prefix "er-decisions/run=${ER_RUN_ID}/" --max-keys 1 --query KeyCount --output text)"
    [[ $n =~ ^[1-9] ]] || sc_die 4 "no ER decisions under ${ER_DIR}/ (upload them with --er-run-local)"
    sc_log "ER decisions present: ${ER_DIR}/"
  fi
fi

sc_step "EMR step definitions (D68 Hadoop driver with the user classpath first; D71 spark-submit and the event-log collector)"
HJAR_NAME="$(basename "$HADOOP_JAR")"
# The Hadoop step runs on the primary node through command-runner.jar: it copies the jar and the
# config file to a local temporary directory (the driver reads --config-file from the local disk),
# then runs the D68 command line. The user classpath goes first: HADOOP_USER_CLASSPATH_FIRST for
# the driver JVM, mapreduce.job.user.classpath.first (a generic -D option that ToolRunner takes
# before the driver's flags) for the map and reduce tasks. $W is expanded on the node, not here.
HADOOP_SCRIPT="set -euo pipefail; W=\$(mktemp -d /tmp/scholarchain-XXXXXX); \
aws s3 cp --only-show-errors ${ART}/${HJAR_NAME} \"\$W/${HJAR_NAME}\"; \
aws s3 cp --only-show-errors ${ART}/scholarchain.conf \"\$W/scholarchain.conf\"; \
export SCHOLARCHAIN_ENVIRONMENT=${ENV_NAME}; \
export HADOOP_USER_CLASSPATH_FIRST=true; \
hadoop jar \"\$W/${HJAR_NAME}\" scholarchain.hadoop.pipeline.PipelineDriver \
-D mapreduce.job.user.classpath.first=true \
--input-root ${RAW} --output-root ${HADOOP_ROOT} --attempt ${ATTEMPT} --code-version ${GIT_SHA} \
--dblp ${SNAPSHOT}=dblp/${SLICE_NAME} --dtd dblp/dblp.dtd \
--openalex-works 2026-10-14=openalex/$(basename "$OA_WORKS_HEAD") \
--openalex-works api-2026-11-13=openalex/$(basename "$OA_WORKS_API") \
--openalex-authors api-2026-11-13=openalex/$(basename "$OA_AUTHORS_API") \
--crossref-works api-2026-11-13=crossref/$(basename "$CROSSREF_API") \
--orcid 2026-10-13=orcid \
--config-file \"\$W/scholarchain.conf\""
# The collector copies the Spark event logs from the cluster's HDFS to the EMR log prefix (the EC2
# role may write there) before auto-termination removes HDFS.
COLLECT_SCRIPT="set -euo pipefail; W=\$(mktemp -d /tmp/scholarchain-events-XXXXXX); \
hdfs dfs -copyToLocal ${SPARK_EVENT_DIR} \"\$W/events\"; \
aws s3 cp --recursive --only-show-errors \"\$W/events/\" ${EVENTS_URI}"
HADOOP_STEPS_JSON="$(jq -n --arg hs "$HADOOP_SCRIPT" '
  [{Name: "01-hadoop-pipeline-driver-J01-J09", ActionOnFailure: "TERMINATE_CLUSTER", Type: "CUSTOM_JAR",
    Jar: "command-runner.jar", Args: ["bash", "-c", $hs]}]')"
SPARK_STEPS_JSON="$(jq -n --arg env "$ENV_NAME" --arg art "$ART" --arg sjar "$(basename "$SPARK_JAR")" \
  --arg sha "$GIT_SHA" --arg er "$ER_DIR" --arg hroot "$HADOOP_ROOT" --arg groot "$GRAPH_ROOT" \
  --arg evdir "$SPARK_EVENT_DIR" --arg cs "$COLLECT_SCRIPT" '
  [{Name: "01-spark-graph-pipeline", ActionOnFailure: "CONTINUE", Type: "CUSTOM_JAR",
    Jar: "command-runner.jar",
    Args: ["spark-submit", "--master", "yarn", "--deploy-mode", "cluster",
           "--class", "scholarchain.spark.GraphPipelineMain",
           "--conf", ("spark.yarn.appMasterEnv.SCHOLARCHAIN_ENVIRONMENT=" + $env),
           "--conf", "spark.eventLog.enabled=true",
           "--conf", ("spark.eventLog.dir=" + $evdir),
           "--conf", "spark.eventLog.compress=false",
           "--files", ($art + "/scholarchain.conf"),
           ($art + "/" + $sjar),
           "--code-version", $sha, "--config", "scholarchain.conf",
           "--er-run-dir", $er,
           "--hadoop-output-root", $hroot,
           "--output-root", $groot,
           "--checkpoint-dir", "hdfs:///scholarchain/graph-checkpoints"]},
   {Name: "02-collect-spark-event-logs", ActionOnFailure: "TERMINATE_CLUSTER", Type: "CUSTOM_JAR",
    Jar: "command-runner.jar", Args: ["bash", "-c", $cs]}]')"
# The instance groups use the AWS CLI's `emr create-cluster --instance-groups` format, whose keys
# are Name, InstanceGroupType, BidPrice, InstanceType, InstanceCount, CustomAmiId, EbsConfiguration,
# AutoScalingPolicy and Configurations. That format has no "Market" key (that key belongs to the
# RunJobFlow API's InstanceGroupConfig): a group with no BidPrice is on-demand, and this course
# never sets BidPrice (no Spot). Phase 14 window repair 02, ruling R5.
GROUPS_JSON="$(jq -n --arg p "$PRIMARY_TYPE" --arg c "$CORE_TYPE" --argjson n "$CORE_COUNT" '
  [{Name: "primary", InstanceGroupType: "MASTER", InstanceType: $p, InstanceCount: 1}]
  + (if $n > 0 then [{Name: "core", InstanceGroupType: "CORE", InstanceType: $c, InstanceCount: $n}] else [] end)')"
sc_run mkdir -p "$WORK_DIR"
if ((SC_DRY_RUN)); then
  sc_log "DRY-RUN: ${WORK_DIR}/instance-groups.json would contain:"
  printf '%s\n' "$GROUPS_JSON"
  if ((RUN_HADOOP)); then
    sc_log "DRY-RUN: ${WORK_DIR}/hadoop-steps.json would contain:"
    printf '%s\n' "$HADOOP_STEPS_JSON"
  fi
  if ((RUN_SPARK)); then
    sc_log "DRY-RUN: ${WORK_DIR}/spark-steps.json would contain:"
    printf '%s\n' "$SPARK_STEPS_JSON"
  fi
else
  printf '%s\n' "$GROUPS_JSON" >"${WORK_DIR}/instance-groups.json"
  printf '%s\n' "$HADOOP_STEPS_JSON" >"${WORK_DIR}/hadoop-steps.json"
  printf '%s\n' "$SPARK_STEPS_JSON" >"${WORK_DIR}/spark-steps.json"
  for f in hadoop spark; do
    jq -r --arg h "$f" '.[] | "  \($h) step \(.Name) (\(.ActionOnFailure))"' "${WORK_DIR}/${f}-steps.json"
  done
  {
    printf 'label=%s\nenvironment=%s\nregion=%s\ncommit=%s\nhalves=%s\nstart_utc=%s\n' "$LABEL" "$ENV_NAME" "$SC_AWS_REGION" "$GIT_SHA" "$HALVES" "$START_UTC"
    printf 'dblp_snapshot=%s\nworks=%s\nslice_file=%s\nslice_sha256=%s\n' "$SNAPSHOT" "$WORKS" "$SLICE_FILE" "$SLICE_SHA"
    printf 'config_sha256=%s\nattempt=%s\ner_run_id=%s\nemr_mode=%s\n' "$CONFIG_SHA" "$ATTEMPT" "${ER_RUN_ID:-none}" "$MODE"
    printf 'input_root=%s\nhadoop_output_root=%s\ngraph_output_root=%s\n' "$RAW" "$HADOOP_ROOT" "$GRAPH_ROOT"
  } >"$RECORD"
fi

CLUSTER_ID=""
terminate_own_cluster() {
  if [[ -n $CLUSTER_ID ]]; then
    sc_err "terminating the cluster this run created: ${CLUSTER_ID}"
    timeout 120 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 60 \
      emr terminate-clusters --cluster-ids "$CLUSTER_ID" || sc_err "terminate-clusters failed: terminate ${CLUSTER_ID} by hand"
  fi
}

# aws_read TIMEOUT ARGS... -- a live, idempotent, read-only AWS call (retried); never in a dry run.
aws_read() {
  local t=$1
  shift
  sc_retry 3 10 timeout "$t" aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 60 "$@"
}

# run_half HALF RELEASE APPLICATION LOG_URI OUTPUT_PREFIX -- one transient cluster, start to record.
# Sets HALF_OK=1 when the cluster TERMINATED and every step COMPLETED, else HALF_OK=0; exits 5 on
# timeout. It always returns 0 and is never called in a || or && context, so strict mode (errexit)
# stays in force inside it.
HALF_OK=0
run_half() {
  HALF_OK=0
  local half=$1 release=$2 app=$3 log_uri=$4 out_prefix=$5
  local name="${NAME_PREFIX}-${half}-w${WORKS}-${GIT_SHA:0:12}"
  local steps_file="${WORK_DIR}/${half}-steps.json" half_dir="${WORK_DIR}/${half}"
  local start_utc end_utc final_state="<state>" steps="<step states>" timeline="<timeline>" active st
  local shown_id="<${half} cluster id>" create deadline n_dl=0 key size run_ids bad n_steps

  sc_step "${half} half: no other EMR cluster may be active (EC2 quota ${VCPU_QUOTA} vCPU; never two clusters at once)"
  if ((SC_DRY_RUN)); then
    sc_aws_capture 60 emr list-clusters --active --query 'Clusters[].[Id,Name,Status.State]' --output text >/dev/null
  else
    active="$(aws_read 60 emr list-clusters --active --query 'Clusters[].[Id,Name,Status.State]' --output text)" ||
      sc_die 6 "list-clusters failed; not creating the ${half} cluster"
    if [[ -n ${active//[[:space:]]/} ]]; then
      printf '%s\n' "$active" | sed 's/^/  /' >&2
      sc_refuse 3 "an EMR cluster is active in ${SC_AWS_REGION}; wait until it is TERMINATED before the ${half} half"
    fi
    sc_log "no active EMR cluster"
  fi

  sc_step "${half} half: create the transient cluster (release ${release}, Applications=${app}, auto-terminate, idle timeout ${IDLE_S} s)"
  start_utc="$(sc_utc)"
  create=(timeout 300 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 120 emr create-cluster
    --name "$name" --release-label "$release" --applications "Name=${app}"
    --instance-groups "file://${SC_REPO_ROOT}/${WORK_DIR}/instance-groups.json"
    --ec2-attributes "SubnetId=${SUBNET},InstanceProfile=${INSTANCE_PROFILE},EmrManagedMasterSecurityGroup=${SG_PRIMARY},EmrManagedSlaveSecurityGroup=${SG_CORE}"
    --service-role "$SERVICE_ROLE" --security-configuration "$SECURITY_CONFIG"
    --log-uri "$log_uri" --auto-terminate --auto-termination-policy "IdleTimeout=${IDLE_S}"
    --step-concurrency-level 1 --steps "file://${SC_REPO_ROOT}/${steps_file}"
    --tags "${TAG_ARGS[@]}" "Half=${half}" --query ClusterId --output text)
  if ((SC_DRY_RUN)); then
    sc_run "${create[@]}"
  else
    trap 'terminate_own_cluster; sc_die 5 "interrupted"' INT TERM
    sc_log "RUN: $(sc_quote "${create[@]}" | sc_mask)"
    CLUSTER_ID="$("${create[@]}")" || sc_die 6 "create-cluster failed (${half} half)"
    [[ $CLUSTER_ID =~ ^j-[A-Z0-9]+$ ]] || sc_die 6 "unexpected cluster ID: ${CLUSTER_ID}"
    shown_id="$CLUSTER_ID"
    sc_log "${half} cluster: ${CLUSTER_ID} (${name}, ${release})"
  fi

  sc_step "${half} half: bounded wait (at most ${MAX_WAIT_MIN} minutes)"
  if ((SC_DRY_RUN)); then
    sc_log "DRY-RUN: poll every 30 s: aws --region ${SC_AWS_REGION} emr describe-cluster --cluster-id ${shown_id} --query Cluster.Status"
    sc_log "DRY-RUN: on timeout or interruption: aws --region ${SC_AWS_REGION} emr terminate-clusters --cluster-ids ${shown_id} (this run's cluster only)"
  else
    deadline=$((SECONDS + MAX_WAIT_MIN * 60))
    while true; do
      st="$(aws_read 60 emr describe-cluster --cluster-id "$CLUSTER_ID" --query 'Cluster.Status.[State,StateChangeReason.Message]' --output text)" || st="UNKNOWN"
      final_state="${st%%$'\t'*}"
      sc_log "$(sc_utc) ${half} cluster ${CLUSTER_ID}: ${st//$'\t'/ - }"
      case $final_state in
        TERMINATED | TERMINATED_WITH_ERRORS) break ;;
      esac
      if ((SECONDS >= deadline)); then
        terminate_own_cluster
        sc_die 5 "the ${half} cluster did not finish within ${MAX_WAIT_MIN} minutes; terminated (logs: ${log_uri})"
      fi
      sleep 30
    done
    trap - INT TERM
  fi
  end_utc="$(sc_utc)"

  sc_step "${half} half: timelines, step states and outputs"
  if ((SC_DRY_RUN)); then
    sc_aws_capture 60 emr describe-cluster --cluster-id "$shown_id" --query 'Cluster.Status.Timeline.[CreationDateTime,ReadyDateTime,EndDateTime]' --output text >/dev/null
    sc_aws_capture 60 emr list-steps --cluster-id "$shown_id" --query 'Steps[].[Name,Status.State,Status.Timeline.StartDateTime,Status.Timeline.EndDateTime]' --output text >/dev/null
    sc_aws_capture 120 s3api list-objects-v2 --bucket "$BUCKET" --prefix "$out_prefix" \
      --query "Contents[?LastModified>='<${half} start utc>'].[Key,Size]" --output text >/dev/null
    if [[ $half == hadoop ]]; then
      sc_log "DRY-RUN: download _counters.json, run-manifest.json and run-outputs.json to ${half_dir}/outputs/"
    else
      sc_log "DRY-RUN: download Spark JSON files under 5 MB to ${half_dir}/outputs/"
      sc_run timeout 600 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 120 \
        s3 cp --recursive --only-show-errors "$EVENTS_URI" "${half_dir}/spark-events/"
      sc_log "DRY-RUN: write ${half_dir}/stage-metrics.tsv from the SparkListenerStageCompleted events"
    fi
    HALF_OK=1
    return 0
  fi
  mkdir -p "$half_dir"
  timeline="$(aws_read 60 emr describe-cluster --cluster-id "$CLUSTER_ID" \
    --query 'Cluster.Status.Timeline.[CreationDateTime,ReadyDateTime,EndDateTime]' --output text)" || timeline="unknown"
  steps="$(aws_read 60 emr list-steps --cluster-id "$CLUSTER_ID" \
    --query 'Steps[].[Name,Status.State,Status.Timeline.StartDateTime,Status.Timeline.EndDateTime]' --output text)" || steps="unknown"
  printf '%s\n' "$steps" | sed 's/^/  /'
  : >"${half_dir}/outputs.tsv"
  aws_read 120 s3api list-objects-v2 --bucket "$BUCKET" --prefix "$out_prefix" \
    --query "Contents[?LastModified>='${start_utc}'].[Key,Size]" --output text >>"${half_dir}/outputs.tsv" || true
  sed -i '/^None$/d' "${half_dir}/outputs.tsv"
  sc_log "new objects under ${out_prefix} since ${start_utc}: $(wc -l <"${half_dir}/outputs.tsv")"
  while IFS=$'\t' read -r key size; do
    [[ -n $key ]] || continue
    case $key in
      hadoop/*/_counters.json | hadoop/*/run-manifest.json | hadoop/*/run-outputs.json) ;;
      graph/*.json) ((size < 5242880)) || continue ;;
      *) continue ;;
    esac
    ((n_dl < 500)) || break
    aws_read 120 s3 cp --only-show-errors "${S3}/${key}" "${half_dir}/outputs/${key}" || sc_warn "download failed: ${key}"
    n_dl=$((n_dl + 1))
  done <"${half_dir}/outputs.tsv"
  sc_log "downloaded ${n_dl} files to ${half_dir}/outputs/"
  if [[ $half == spark ]]; then
    if aws_read 600 s3 cp --recursive --only-show-errors "$EVENTS_URI" "${half_dir}/spark-events/"; then
      printf 'stage_id\tattempt\tname\ttasks\tsubmission_ms\tcompletion_ms\tduration_ms\tresult\n' >"${half_dir}/stage-metrics.tsv"
      find "${half_dir}/spark-events" -type f -print0 | sort -z | xargs -0 -r cat |
        jq -r 'select(.Event == "SparkListenerStageCompleted") | ."Stage Info"
          | [."Stage ID", ."Stage Attempt ID", ."Stage Name", ."Number of Tasks",
             ."Submission Time", ."Completion Time",
             (if ."Submission Time" and ."Completion Time" then ."Completion Time" - ."Submission Time" else null end),
             (if ."Failure Reason" then "FAILED" else "OK" end)] | @tsv' >>"${half_dir}/stage-metrics.tsv" ||
        sc_warn "could not parse the Spark event logs in ${half_dir}/spark-events/"
      sc_log "stage metrics: ${half_dir}/stage-metrics.tsv ($(($(wc -l <"${half_dir}/stage-metrics.tsv") - 1)) completed stage attempts)"
    else
      sc_warn "no Spark event logs downloaded from ${EVENTS_URI} (did the collector step run?)"
    fi
  fi

  run_ids="$(grep -oE 'run=[0-9a-f]{16,}' "${half_dir}/outputs.tsv" | sort -u | tr '\n' ' ' || true)"
  {
    printf '%s_cluster_id=%s\n%s_cluster_name=%s\n' "$half" "$CLUSTER_ID" "$half" "$name"
    printf '%s_release=%s\n%s_applications=%s\n' "$half" "$release" "$half" "$app"
    printf '%s_shape=%s\n' "$half" "$SHAPE_TEXT"
    printf '%s_final_cluster_state=%s\n' "$half" "$final_state"
    printf '%s_cluster_timeline=%s\n' "$half" "$(printf '%s' "$timeline" | tr '\t\n' ' ;')"
    printf '%s_steps=%s\n' "$half" "$(printf '%s' "$steps" | tr '\t\n' ':;')"
    printf '%s_run_ids=%s\n' "$half" "$run_ids"
    printf '%s_outputs=%s\n%s_log_uri=%s\n' "$half" "${half_dir}/outputs/" "$half" "$log_uri"
    [[ $half == spark ]] && printf 'spark_event_logs=%s\nspark_stage_metrics=%s\n' "$EVENTS_URI" "${half_dir}/stage-metrics.tsv"
    printf '%s_start_utc=%s\n%s_end_utc=%s\n' "$half" "$start_utc" "$half" "$end_utc"
  } >>"$RECORD"
  CLUSTER_ID=""
  n_steps="$(printf '%s\n' "$steps" | awk -F '\t' 'NF >= 2' | wc -l)"
  bad="$(printf '%s\n' "$steps" | awk -F '\t' 'NF >= 2 && $2 != "COMPLETED"')"
  if [[ $final_state != TERMINATED || -n $bad || $n_steps -eq 0 ]]; then
    sc_err "${half} half FAILED (cluster ${final_state}; see the step states and ${log_uri})"
    printf '%s_result=FAILED\n' "$half" >>"$RECORD"
    return 0
  fi
  printf '%s_result=COMPLETED\n' "$half" >>"$RECORD"
  sc_log "${half} half: every step COMPLETED"
  HALF_OK=1
  return 0
}

RC=0
SPARK_SKIPPED=0
if ((RUN_HADOOP)); then
  run_half hadoop "$HADOOP_RELEASE" Hadoop "$HADOOP_LOG_URI" "hadoop/snapshot=dblp-${SNAPSHOT}/"
  ((HALF_OK)) || RC=6
fi
if ((RUN_SPARK)); then
  if ((RC == 0)); then
    run_half spark "$SPARK_RELEASE" Spark "$SPARK_LOG_URI" "graph/"
    ((HALF_OK)) || RC=6
  else
    SPARK_SKIPPED=1
    sc_err "the Spark half was not started because the Hadoop half failed"
  fi
fi

sc_step "run record"
if ((SC_DRY_RUN)); then
  sc_log "DRY-RUN: would write ${RECORD}"
  sc_log "RESULT: DRY RUN (nothing was uploaded or created)"
  exit 0
fi
if ((SPARK_SKIPPED)); then
  printf 'spark_result=NOT STARTED (the Hadoop half failed)\n' >>"$RECORD"
fi
printf 'end_utc=%s\n' "$(sc_utc)" >>"$RECORD"
sc_mask <"$RECORD"
if ((RC != 0)); then
  sc_log "RESULT: FAILED (record: ${RECORD})"
  exit 6
fi
sc_log "RESULT: OK. Record: ${RECORD}"
exit 0
