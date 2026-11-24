#!/usr/bin/env bash
# scripts/run-bounded-pipeline.sh -- one bounded batch run on a transient EMR cluster.
# Owner: infra-engineer. Supersedes scripts/emr-smoke-run.sh (kept as the Phase 4 dry-run record).
#
# Steps:
#   01 preflight: tools, clean tree (the jars carry the commit as --code-version), the jars from
#      `sbt packageJobs`, the selected DBLP slice, the enrichment samples
#   02 Terraform outputs (local state, no AWS call): Region (ruling R1), the `emr` shape selected by
#      the emr_mode switch (ruling R3: multi-node = 1 primary + N core; single-node = one primary and
#      no core group), roles, security configuration, subnet, security groups, log URI, buckets,
#      default tags; the shape's vCPU total is checked against the EC2 quota output
#   03 uploads (idempotent, retried): jars and config/scholarchain.conf to
#      s3://<data>/artifacts/<sha>/, the DBLP slice, DTD and enrichment samples to
#      s3://<data>/raw/dblp-<snapshot>-works-<N>/; optional upload of a local ER decisions run;
#      check that s3://<data>/er-decisions/run=<er run>/ exists (needed by the Spark step)
#   04 EMR step definitions (target/pipeline/<label>/steps.json, instance-groups.json):
#        hadoop: the D68 PipelineDriver command (modules/hadoop/README.md "EMR command line")
#        spark:  the D71 spark-submit command (modules/spark/README.md), unless --hadoop-only
#      Both steps use ActionOnFailure TERMINATE_CLUSTER.
#   05 create the transient cluster: --auto-terminate (ends after the last step) plus an
#      auto-termination idle-timeout policy (terraform output emr.idle_timeout_seconds), on-demand
#      instances, the project tags, logs to the EMR log prefix
#   06 bounded wait (--max-wait-minutes); on timeout or interruption the script terminates the
#      cluster it created (by cluster ID, nothing else) and exits 5
#   07 step states; download run outputs written since the start (Hadoop _counters.json,
#      run-manifest.json, run-outputs.json; small Spark JSON outputs) to target/pipeline/<label>/
#   08 record target/pipeline/<label>/run-record.txt: snapshot, works, slice SHA-256, commit,
#      configuration SHA-256, cluster ID, shape, release, step states, run IDs, S3 locations,
#      start and end times (UTC)
#
# DBLP slice: --works selects a prepared slice of the first N complete DBLP records of the snapshot,
# by default datasets/downloads/dblp/release-<snapshot>/slices/dblp-<snapshot>-works-<N>.xml (an
# uncompressed file, so the driver splits it at record starts; .xml.gz is read by one mapper). This
# script uploads the slice; it does not create it (no slicing tool exists yet: dataset-engineer).
#
# Usage: scripts/run-bounded-pipeline.sh --works 10000|50000 [--er-run-id HEX | --hadoop-only]
#          [--er-run-local DIR] [--env NAME] [--region REGION] [--dblp-snapshot YYYY-MM-DD]
#          [--dblp-slice-file PATH] [--attempt N] [--max-wait-minutes N] [--dry-run] [--help]
#   --works N             slice size: 10000 or 50000
#   --er-run-id HEX       ER decisions run already in s3://<data>/er-decisions/run=<HEX>/ (Spark step)
#   --er-run-local DIR    a local ER run directory named run=<HEX>; uploaded first (sets --er-run-id)
#   --hadoop-only         run only the Hadoop step (no ER run needed)
#   --env NAME            environment (default course)
#   --region REGION       Region; default is the Terraform output `region`
#   --dblp-snapshot D     DBLP release date (default 2026-11-01, the pinned release)
#   --dblp-slice-file P   override the slice path
#   --attempt N           PipelineDriver --attempt (default 1; a rerun with the same inputs and code
#                         computes the same run ID and is refused by the driver, so raise it)
#   --max-wait-minutes N  bound of the wait for the cluster to finish (default 180, 10..360)
#   --dry-run             print every command and the step JSON; exit 0 without calling AWS
#
# Cost: one run only per window (infra/terraform/README.md, window cost estimate). Prerequisites:
# the AWS CLI v2, jq, Terraform (outputs), git, sha256sum, an applied environment, the bootstrap
# identity's credentials in this shell. Step markers: "[run-bounded-pipeline] STEP NN:".
# Exit codes: 0 both steps COMPLETED, 2 usage, 3 refused, 4 precondition, 5 wait timeout (cluster
# terminated), 6 a step or the cluster failed.

set -Eeuo pipefail

# shellcheck source=scripts/lib/common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"
sc_init "run-bounded-pipeline"

usage() { sc_usage "${BASH_SOURCE[0]}"; }

WORKS=""
ER_RUN_ID=""
ER_LOCAL=""
HADOOP_ONLY=0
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
    --hadoop-only) HADOOP_ONLY=1 ;;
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
      [[ $# -ge 2 && $2 =~ ^[0-9]{2,3}$ ]] && (($2 >= 10 && $2 <= 360)) || sc_die 2 "--max-wait-minutes must be 10..360"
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
if ((!HADOOP_ONLY)) && [[ -z $ER_RUN_ID ]]; then
  sc_die 2 "the Spark step needs --er-run-id or --er-run-local (or pass --hadoop-only)"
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

sc_step "preflight"
sc_require_cmd aws jq terraform git sha256sum
GIT_SHA="$(sc_git_sha)"
sc_log "commit: ${GIT_SHA}"
sc_require_clean_tree "a pipeline run (the jars and outputs carry the commit as --code-version)"
VERSION="$(sc_build_version)"
SCALA_DIR="$(sc_scala_dir)"
HADOOP_JAR="modules/hadoop/target/${SCALA_DIR}/scholarchain-hadoop-${VERSION}.jar"
SPARK_JAR="modules/spark/target/${SCALA_DIR}/scholarchain-spark-${VERSION}.jar"
SLICE_FILE="${SLICE_FILE:-datasets/downloads/dblp/release-${SNAPSHOT}/slices/dblp-${SNAPSHOT}-works-${WORKS}.xml}"
for f in "$HADOOP_JAR" "$CONFIG_FILE" "$DTD_FILE" "$OA_WORKS_HEAD" "$OA_WORKS_API" "$OA_AUTHORS_API" "$CROSSREF_API"; do
  [[ -f $f ]] || sc_refuse 4 "missing ${f} (jars: run 'sbt packageJobs' or scripts/package.sh)"
done
((HADOOP_ONLY)) || [[ -f $SPARK_JAR ]] || sc_refuse 4 "missing ${SPARK_JAR} (run 'sbt packageJobs')"
if [[ -f $SLICE_FILE ]]; then
  SLICE_SHA="$(sc_sha256 "$SLICE_FILE")"
  sc_log "DBLP slice: ${SLICE_FILE} (sha256 ${SLICE_SHA})"
else
  sc_refuse 4 "DBLP slice ${SLICE_FILE} not found: prepare the first ${WORKS} complete records of the ${SNAPSHOT} release there (slicing tool: dataset-engineer), or pass --dblp-slice-file"
  SLICE_SHA="<slice sha256>"
fi
[[ -z $ER_LOCAL || -d $ER_LOCAL ]] || sc_refuse 4 "--er-run-local ${ER_LOCAL} is not a directory"
SLICE_NAME="$(basename "$SLICE_FILE")"
LABEL="w${WORKS}-${GIT_SHA:0:12}-${STAMP}"
WORK_DIR="target/pipeline/${LABEL}"
CONFIG_SHA="$(sc_sha256 "$CONFIG_FILE")"

sc_step "Terraform outputs: Region and the EMR shape selected by emr_mode"
if ! sc_tf_load_outputs "$TF_DIR" && ! ((SC_DRY_RUN)); then
  sc_die 4 "no Terraform outputs for ${ENV_NAME}: the environment must be applied first"
fi
sc_resolve_region "$REGION_FLAG"
E() { sc_tf_get ".emr.value.${1}" "<terraform output emr.${1}>"; }
MODE="$(E mode)"
RELEASE="$(E release_label)"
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
fi
CORE_TYPE=""
if ((CORE_COUNT > 0)); then CORE_TYPE="$(E core_instance_type)"; fi
sc_log "emr_mode ${MODE}: 1 x ${PRIMARY_TYPE} primary + ${CORE_COUNT} x ${CORE_TYPE:-none} core, on-demand, ${TOTAL_VCPU} vCPU of the ${VCPU_QUOTA} vCPU EC2 quota; release ${RELEASE}"
((TOTAL_VCPU <= VCPU_QUOTA)) || sc_refuse 3 "the EMR shape needs ${TOTAL_VCPU} vCPU, above the EC2 quota ${VCPU_QUOTA}"
TAG_ARGS=()
if [[ -n $SC_TF_OUT ]]; then
  mapfile -t TAG_ARGS < <(jq -r '.default_tags.value | to_entries[] | "\(.key)=\(.value)"' <<<"$SC_TF_OUT")
else
  TAG_ARGS=("Course=<tag>" "Project=<tag>" "Environment=<tag>" "Owner=<tag>" "CostCenter=<tag>" "ExpirationDate=<tag>")
fi
TAG_ARGS+=("Purpose=bounded-pipeline" "Works=${WORKS}" "SourceRevision=${GIT_SHA}"
  "ManagedBy=scripts/run-bounded-pipeline.sh" "for-use-with-amazon-emr-managed-policies=true")

S3="s3://${BUCKET}"
ART="${S3}/artifacts/${GIT_SHA}"
RAW_PREFIX="raw/dblp-${SNAPSHOT}-works-${WORKS}"
RAW="${S3}/${RAW_PREFIX}"
HADOOP_ROOT="${S3}/hadoop"
GRAPH_ROOT="${S3}/graph"
ER_DIR="${S3}/er-decisions/run=${ER_RUN_ID}"

sc_step "uploads (idempotent; retried at most 3 times)"
up() { sc_run sc_retry 3 10 timeout 600 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 120 s3 cp --only-show-errors "$@"; }
up "$HADOOP_JAR" "${ART}/$(basename "$HADOOP_JAR")"
((HADOOP_ONLY)) || up "$SPARK_JAR" "${ART}/$(basename "$SPARK_JAR")"
up "$CONFIG_FILE" "${ART}/scholarchain.conf"
up "$SLICE_FILE" "${RAW}/dblp/${SLICE_NAME}"
up "$DTD_FILE" "${RAW}/dblp/dblp.dtd"
up "$OA_WORKS_HEAD" "${RAW}/openalex/$(basename "$OA_WORKS_HEAD")"
up "$OA_WORKS_API" "${RAW}/openalex/$(basename "$OA_WORKS_API")"
up "$OA_AUTHORS_API" "${RAW}/openalex/$(basename "$OA_AUTHORS_API")"
up "$CROSSREF_API" "${RAW}/crossref/$(basename "$CROSSREF_API")"
up --recursive --exclude '*' --include '*.xml' "$ORCID_DIR/" "${RAW}/orcid/"
if ((!HADOOP_ONLY)); then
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

sc_step "EMR step definitions (D68 Hadoop driver, D71 spark-submit)"
HJAR_NAME="$(basename "$HADOOP_JAR")"
# The Hadoop step runs on the primary node through command-runner.jar: it copies the jar and the
# config file to a local temporary directory (the driver reads --config-file from the local disk),
# then runs the D68 command line. $W is expanded on the node, not here.
HADOOP_SCRIPT="set -euo pipefail; W=\$(mktemp -d /tmp/scholarchain-XXXXXX); \
aws s3 cp --only-show-errors ${ART}/${HJAR_NAME} \"\$W/${HJAR_NAME}\"; \
aws s3 cp --only-show-errors ${ART}/scholarchain.conf \"\$W/scholarchain.conf\"; \
export SCHOLARCHAIN_ENVIRONMENT=${ENV_NAME}; \
hadoop jar \"\$W/${HJAR_NAME}\" scholarchain.hadoop.pipeline.PipelineDriver \
--input-root ${RAW} --output-root ${HADOOP_ROOT} --attempt ${ATTEMPT} --code-version ${GIT_SHA} \
--dblp ${SNAPSHOT}=dblp/${SLICE_NAME} --dtd dblp/dblp.dtd \
--openalex-works 2026-10-14=openalex/$(basename "$OA_WORKS_HEAD") \
--openalex-works api-2026-11-13=openalex/$(basename "$OA_WORKS_API") \
--openalex-authors api-2026-11-13=openalex/$(basename "$OA_AUTHORS_API") \
--crossref-works api-2026-11-13=crossref/$(basename "$CROSSREF_API") \
--orcid 2026-10-13=orcid \
--config-file \"\$W/scholarchain.conf\""
STEPS_JSON="$(jq -n --arg hs "$HADOOP_SCRIPT" --arg env "$ENV_NAME" --arg art "$ART" \
  --arg sjar "$(basename "$SPARK_JAR")" --arg sha "$GIT_SHA" --arg er "$ER_DIR" \
  --arg hroot "$HADOOP_ROOT" --arg groot "$GRAPH_ROOT" --argjson hadoopOnly "$HADOOP_ONLY" '
  [{Name: "01-hadoop-pipeline-driver-J01-J09", ActionOnFailure: "TERMINATE_CLUSTER", Type: "CUSTOM_JAR",
    Jar: "command-runner.jar", Args: ["bash", "-c", $hs]}]
  + (if $hadoopOnly == 1 then [] else
    [{Name: "02-spark-graph-pipeline", ActionOnFailure: "TERMINATE_CLUSTER", Type: "CUSTOM_JAR",
      Jar: "command-runner.jar",
      Args: ["spark-submit", "--master", "yarn", "--deploy-mode", "cluster",
             "--class", "scholarchain.spark.GraphPipelineMain",
             "--conf", ("spark.yarn.appMasterEnv.SCHOLARCHAIN_ENVIRONMENT=" + $env),
             "--files", ($art + "/scholarchain.conf"),
             ($art + "/" + $sjar),
             "--code-version", $sha, "--config", "scholarchain.conf",
             "--er-run-dir", $er,
             "--hadoop-output-root", $hroot,
             "--output-root", $groot,
             "--checkpoint-dir", "hdfs:///scholarchain/graph-checkpoints"]}] end)')"
GROUPS_JSON="$(jq -n --arg p "$PRIMARY_TYPE" --arg c "$CORE_TYPE" --argjson n "$CORE_COUNT" '
  [{Name: "primary", InstanceGroupType: "MASTER", InstanceType: $p, InstanceCount: 1, Market: "ON_DEMAND"}]
  + (if $n > 0 then [{Name: "core", InstanceGroupType: "CORE", InstanceType: $c, InstanceCount: $n, Market: "ON_DEMAND"}] else [] end)')"
sc_run mkdir -p "$WORK_DIR"
if ((SC_DRY_RUN)); then
  sc_log "DRY-RUN: ${WORK_DIR}/instance-groups.json would contain:"
  printf '%s\n' "$GROUPS_JSON"
  sc_log "DRY-RUN: ${WORK_DIR}/steps.json would contain:"
  printf '%s\n' "$STEPS_JSON"
else
  printf '%s\n' "$GROUPS_JSON" >"${WORK_DIR}/instance-groups.json"
  printf '%s\n' "$STEPS_JSON" >"${WORK_DIR}/steps.json"
  jq -r '.[] | "  step \(.Name) (\(.ActionOnFailure))"' "${WORK_DIR}/steps.json"
fi

sc_step "create the transient cluster (auto-terminate after the last step, idle timeout ${IDLE_S} s)"
CLUSTER_NAME="${NAME_PREFIX}-pipeline-w${WORKS}-${GIT_SHA:0:12}"
CREATE=(timeout 300 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 120 emr create-cluster
  --name "$CLUSTER_NAME" --release-label "$RELEASE" --applications Name=Hadoop Name=Spark
  --instance-groups "file://${SC_REPO_ROOT}/${WORK_DIR}/instance-groups.json"
  --ec2-attributes "SubnetId=${SUBNET},InstanceProfile=${INSTANCE_PROFILE},EmrManagedMasterSecurityGroup=${SG_PRIMARY},EmrManagedSlaveSecurityGroup=${SG_CORE}"
  --service-role "$SERVICE_ROLE" --security-configuration "$SECURITY_CONFIG"
  --log-uri "${LOG_URI%/}/${LABEL}/" --auto-terminate --auto-termination-policy "IdleTimeout=${IDLE_S}"
  --step-concurrency-level 1 --steps "file://${SC_REPO_ROOT}/${WORK_DIR}/steps.json"
  --tags "${TAG_ARGS[@]}" --query ClusterId --output text)
CLUSTER_ID=""
terminate_own_cluster() {
  if [[ -n $CLUSTER_ID ]]; then
    sc_err "terminating the cluster this run created: ${CLUSTER_ID}"
    timeout 120 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 60 \
      emr terminate-clusters --cluster-ids "$CLUSTER_ID" || sc_err "terminate-clusters failed: terminate ${CLUSTER_ID} by hand"
  fi
}
if ((SC_DRY_RUN)); then
  sc_run "${CREATE[@]}"
  CLUSTER_ID_SHOWN="<cluster id>"
else
  trap 'terminate_own_cluster; sc_die 5 "interrupted"' INT TERM
  sc_log "RUN: $(sc_quote "${CREATE[@]}" | sc_mask)"
  CLUSTER_ID="$("${CREATE[@]}")" || sc_die 6 "create-cluster failed"
  [[ $CLUSTER_ID =~ ^j-[A-Z0-9]+$ ]] || sc_die 6 "unexpected cluster ID: ${CLUSTER_ID}"
  CLUSTER_ID_SHOWN="$CLUSTER_ID"
  sc_log "cluster: ${CLUSTER_ID} (${CLUSTER_NAME})"
fi

sc_step "bounded wait (at most ${MAX_WAIT_MIN} minutes)"
FINAL_STATE="<state>"
if ((SC_DRY_RUN)); then
  sc_log "DRY-RUN: poll every 30 s: aws --region ${SC_AWS_REGION} emr describe-cluster --cluster-id ${CLUSTER_ID_SHOWN} --query Cluster.Status"
  sc_log "DRY-RUN: on timeout or interruption: aws --region ${SC_AWS_REGION} emr terminate-clusters --cluster-ids ${CLUSTER_ID_SHOWN} (this run's cluster only)"
else
  deadline=$((SECONDS + MAX_WAIT_MIN * 60))
  while true; do
    st="$(sc_retry 3 10 timeout 60 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 60 \
      emr describe-cluster --cluster-id "$CLUSTER_ID" --query 'Cluster.Status.[State,StateChangeReason.Message]' --output text)" || st="UNKNOWN"
    FINAL_STATE="${st%%$'\t'*}"
    sc_log "$(sc_utc) cluster ${CLUSTER_ID}: ${st//$'\t'/ - }"
    case $FINAL_STATE in
      TERMINATED | TERMINATED_WITH_ERRORS) break ;;
    esac
    if ((SECONDS >= deadline)); then
      terminate_own_cluster
      sc_die 5 "the cluster did not finish within ${MAX_WAIT_MIN} minutes; terminated (logs: ${LOG_URI%/}/${LABEL}/)"
    fi
    sleep 30
  done
  trap - INT TERM
fi
END_UTC="$(sc_utc)"

sc_step "step states and run outputs"
STEP_STATES="<step states>"
if ((SC_DRY_RUN)); then
  sc_aws_capture 60 emr list-steps --cluster-id "$CLUSTER_ID_SHOWN" --query 'Steps[].[Name,Status.State]' --output text >/dev/null
  sc_aws_capture 120 s3api list-objects-v2 --bucket "$BUCKET" --prefix "hadoop/snapshot=dblp-${SNAPSHOT}/" \
    --query "Contents[?LastModified>='${START_UTC}'].[Key,Size]" --output text >/dev/null
  sc_aws_capture 120 s3api list-objects-v2 --bucket "$BUCKET" --prefix "graph/" \
    --query "Contents[?LastModified>='${START_UTC}'].[Key,Size]" --output text >/dev/null
  sc_log "DRY-RUN: download _counters.json, run-manifest.json, run-outputs.json and Spark JSON files under 5 MB to ${WORK_DIR}/outputs/"
else
  STEP_STATES="$(sc_retry 3 10 timeout 60 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 60 \
    emr list-steps --cluster-id "$CLUSTER_ID" --query 'Steps[].[Name,Status.State]' --output text)" || STEP_STATES="unknown"
  printf '%s\n' "$STEP_STATES" | sed 's/^/  /'
  : >"${WORK_DIR}/outputs.tsv"
  for prefix in "hadoop/snapshot=dblp-${SNAPSHOT}/" "graph/"; do
    sc_retry 3 10 timeout 120 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 60 \
      s3api list-objects-v2 --bucket "$BUCKET" --prefix "$prefix" \
      --query "Contents[?LastModified>='${START_UTC}'].[Key,Size]" --output text >>"${WORK_DIR}/outputs.tsv" || true
  done
  sed -i '/^None$/d' "${WORK_DIR}/outputs.tsv"
  sc_log "new objects since ${START_UTC}: $(wc -l <"${WORK_DIR}/outputs.tsv")"
  n_dl=0
  while IFS=$'\t' read -r key size; do
    [[ -n $key ]] || continue
    case $key in
      hadoop/*/_counters.json | hadoop/*/run-manifest.json | hadoop/*/run-outputs.json) ;;
      graph/*.json) ((size < 5242880)) || continue ;;
      *) continue ;;
    esac
    ((n_dl < 500)) || break
    sc_retry 3 5 timeout 120 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 60 \
      s3 cp --only-show-errors "${S3}/${key}" "${WORK_DIR}/outputs/${key}" || sc_warn "download failed: ${key}"
    n_dl=$((n_dl + 1))
  done <"${WORK_DIR}/outputs.tsv"
  sc_log "downloaded ${n_dl} files to ${WORK_DIR}/outputs/"
fi

sc_step "run record"
if ((SC_DRY_RUN)); then
  sc_log "DRY-RUN: would write ${WORK_DIR}/run-record.txt"
  sc_log "RESULT: DRY RUN (nothing was uploaded or created)"
  exit 0
fi
RUN_IDS="$(grep -oE 'run=[0-9a-f]{16,}' "${WORK_DIR}/outputs.tsv" | sort -u | tr '\n' ' ' || true)"
{
  printf 'label=%s\nenvironment=%s\nregion=%s\ncommit=%s\n' "$LABEL" "$ENV_NAME" "$SC_AWS_REGION" "$GIT_SHA"
  printf 'dblp_snapshot=%s\nworks=%s\nslice_file=%s\nslice_sha256=%s\n' "$SNAPSHOT" "$WORKS" "$SLICE_FILE" "$SLICE_SHA"
  printf 'config_sha256=%s\nattempt=%s\ner_run_id=%s\n' "$CONFIG_SHA" "$ATTEMPT" "${ER_RUN_ID:-none}"
  printf 'cluster_id=%s\ncluster_name=%s\nemr_mode=%s\nrelease=%s\n' "$CLUSTER_ID" "$CLUSTER_NAME" "$MODE" "$RELEASE"
  printf 'shape=1 x %s primary + %s x %s core (%s vCPU, on-demand)\n' "$PRIMARY_TYPE" "$CORE_COUNT" "${CORE_TYPE:-none}" "$TOTAL_VCPU"
  printf 'final_cluster_state=%s\n' "$FINAL_STATE"
  printf 'steps=%s\n' "$(printf '%s' "$STEP_STATES" | tr '\t\n' ':;')"
  printf 'run_ids=%s\n' "$RUN_IDS"
  printf 'input_root=%s\nhadoop_output_root=%s\ngraph_output_root=%s\nlog_uri=%s\n' "$RAW" "$HADOOP_ROOT" "$GRAPH_ROOT" "${LOG_URI%/}/${LABEL}/"
  printf 'start_utc=%s\nend_utc=%s\n' "$START_UTC" "$END_UTC"
} >"${WORK_DIR}/run-record.txt"
cat "${WORK_DIR}/run-record.txt"
N_STEPS="$(printf '%s\n' "$STEP_STATES" | awk -F '\t' 'NF >= 2' | wc -l)"
BAD_STEPS="$(printf '%s\n' "$STEP_STATES" | awk -F '\t' 'NF >= 2 && $2 != "COMPLETED"')"
if [[ $FINAL_STATE != TERMINATED || -n $BAD_STEPS || $N_STEPS -eq 0 ]]; then
  sc_log "RESULT: FAILED (cluster ${FINAL_STATE}; see the step states and ${LOG_URI%/}/${LABEL}/)"
  exit 6
fi
sc_log "RESULT: OK. Record: ${WORK_DIR}/run-record.txt"
exit 0
