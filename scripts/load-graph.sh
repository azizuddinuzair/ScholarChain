#!/usr/bin/env bash
# scripts/load-graph.sh -- Neptune bulk load of one Phase 7 load-file run through the one-off
# graph-loader ECS task. Owner: infra-engineer (repair 01 ruling R4). Run by deploy-engineer or the
# human in the window, after scripts/deploy.sh; never by an authoring agent.
#
# Neptune sits in private subnets with no path from the workstation, so the loader calls run inside
# the VPC: an ECS Fargate task (terraform output graph_loader: public AWS CLI v2 image, 0.25 vCPU,
# a security group that may reach Neptune, a task role limited to neptune-db:connect,
# StartLoaderJob and GetLoaderJobStatus on the cluster). Neptune reads the files with the cluster's
# loader role, which reads only the load-file prefix of the data bucket.
#
# Steps:
#   01 preflight: tools; the run directory <root>/run=<hex> (Phase 7 layout; <root> is target/load
#      or the directory given with --run-dir); its load-files-manifest.json (load-files-manifest-v1,
#      graphRunId sc:run:<hex>, contractVersions.neptune-load exactly neptune-load-v2); every
#      NEPTUNE file listed exists with the manifest's bytes and SHA-256; no unlisted file under
#      neptune/. neptune-load-v1 runs are refused: their Researcher header declares
#      nameKeys:String[], which the openCypher loader rejects ("Array is not supported in
#      opencypher"); neptune-load-v2 (window repair 05) has openCypher scalar header types only
#      and stores nameKeys as one ';'-joined String
#   02 Terraform outputs (local state, no AWS call): Region, data bucket, load prefix, Neptune
#      endpoint and port, loader role, ECS cluster, graph_loader task definition, subnets, security
#      group, Fargate quota and task sizes
#   03 Fargate headroom (read-only describe-services and list-tasks): the services' current tasks
#      (all deployments) plus this task must fit the Fargate vCPU quota; no other graph-loader task
#      may be running
#   04 upload (idempotent, retried): <run>/neptune/ to s3://<data>/<load prefix>run_id=<hex>/neptune/
#      and the manifest beside it; the uploaded object count is checked
#   05 run the task (aws ecs run-task, not retried): its command override runs
#      `aws neptunedata start-loader-job` for the nodes, then for the relationships with the node job
#      as a dependency (Phase 7 loader options: format opencypher, mode --mode (default NEW), fail on
#      error, parallelism --parallelism (default LOW), queued requests, user-provided relationship
#      IDs; both jobs get the same mode and parallelism), and polls
#      `aws neptunedata get-loader-job-status` every --poll-seconds until both jobs end or the
#      --timeout-minutes deadline passes
#   06 bounded wait for the task to stop (deadline + 15 minutes); on timeout the script stops the
#      task it started (by task ARN, nothing else) and exits 5
#   07 the task's log (CloudWatch Logs, read-only) to target/release/graph-load-<stamp>/loader.log
#      (account IDs masked)
#   08 record target/release/graph-load-<stamp>/load-record.txt: graph run ID, manifest SHA-256, S3
#      sources, load IDs, status and counts per job, expected rows from the manifest, task ARN
#      (masked), exit code, start and end times (UTC)
#
# Usage: scripts/load-graph.sh [--run-dir DIR] [--env NAME] [--region REGION]
#                              [--timeout-minutes N] [--poll-seconds N]
#                              [--parallelism LOW|MEDIUM|HIGH] [--mode NEW|RESUME]
#                              [--dry-run] [--help]
#   --run-dir DIR        load-file run directory <root>/run=<hex> under any local root, for example
#                        target/load-v2/run=<hex> for the window repair 05 regeneration (default:
#                        the only run directory under target/load; several are refused without
#                        this flag). The S3 destination depends only on <hex>, not on <root>.
#   --env NAME           environment (default course)
#   --region REGION      Region; default is the Terraform output `region`
#   --timeout-minutes N  loader deadline inside the task (default 120 = the configured Neptune load
#                        timeout of 7200000 ms; 10..120)
#   --poll-seconds N     loader status poll interval (default 10 = the configured poll; 5..60)
#   --parallelism P      Neptune loader parallelism for both jobs: LOW, MEDIUM or HIGH (default LOW,
#                        the safe value for the course's small db.t4g.medium instance: MEDIUM ended
#                        the window's first node load with OUT_OF_MEMORY_ERROR). OVERSUBSCRIBE is
#                        not offered.
#   --mode M             Neptune loader mode for both jobs: NEW (default) starts a fresh load;
#                        RESUME finds the previous load from the same S3 source and retries only
#                        its failed or unloaded files (Neptune's documented recovery after an
#                        error such as OUT_OF_MEMORY_ERROR); Neptune stops a RESUME load when no
#                        previous load from that source exists. Fail-on-error stays on in both.
#   --dry-run            verify the local files, print every command and the task script; exit 0
#                        without calling AWS or Terraform
#
# Prerequisites: the AWS CLI v2, jq, sha256sum, Terraform (outputs), an environment applied by
# scripts/deploy.sh, the bootstrap identity's credentials in this shell, the Phase 7 load files
# (neptune-load-v2) under target/load/ or the --run-dir root (storage-engineer and spark-engineer
# outputs). Step markers:
# "[load-graph] STEP NN:". Exit codes: 0 both jobs LOAD_COMPLETED, 2 usage, 3 refused (Fargate
# headroom, another loader running), 4 precondition, 5 timeout, 6 a load, the task, or an AWS call
# failed.

set -Eeuo pipefail

# shellcheck source=scripts/lib/common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"
sc_init "load-graph"

usage() { sc_usage "${BASH_SOURCE[0]}"; }

RUN_DIR=""
ENV_NAME="course"
REGION_FLAG=""
TIMEOUT_MIN=120
POLL_S=10
PARALLELISM=LOW
LOAD_MODE=NEW
DRY=0
while (($# > 0)); do
  case $1 in
    -h | --help)
      usage
      exit 0
      ;;
    --dry-run) DRY=1 ;;
    --run-dir)
      [[ $# -ge 2 ]] || sc_die 2 "--run-dir needs a directory"
      RUN_DIR=$2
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
    --timeout-minutes)
      if ! { [[ $# -ge 2 && $2 =~ ^[0-9]{1,3}$ ]] && (($2 >= 10 && $2 <= 120)); }; then sc_die 2 "--timeout-minutes must be 10..120"; fi
      TIMEOUT_MIN=$2
      shift
      ;;
    --poll-seconds)
      if ! { [[ $# -ge 2 && $2 =~ ^[0-9]{1,2}$ ]] && (($2 >= 5 && $2 <= 60)); }; then sc_die 2 "--poll-seconds must be 5..60"; fi
      POLL_S=$2
      shift
      ;;
    --parallelism)
      [[ $# -ge 2 && $2 =~ ^(LOW|MEDIUM|HIGH)$ ]] || sc_die 2 "--parallelism must be LOW, MEDIUM or HIGH"
      PARALLELISM=$2
      shift
      ;;
    --mode)
      [[ $# -ge 2 && $2 =~ ^(NEW|RESUME)$ ]] || sc_die 2 "--mode must be NEW or RESUME"
      LOAD_MODE=$2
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
OUT="target/release/graph-load-${STAMP}"
START_UTC="$(sc_utc)"

# run_masked CMD... -- like sc_run, but the printed command line has account IDs masked (the
# loader role ARN and task ARNs carry the account ID).
run_masked() {
  if ((SC_DRY_RUN)); then
    printf '[%s] DRY-RUN: %s\n' "$SC_NAME" "$(sc_quote "$@")" | sc_mask >&2
    return 0
  fi
  printf '[%s] RUN: %s\n' "$SC_NAME" "$(sc_quote "$@")" | sc_mask >&2
  "$@"
}

aws_q() { timeout 120 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 60 "$@"; }

# ---- 01 ---------------------------------------------------------------------------------------
sc_step "preflight: tools and the Phase 7 load files"
sc_require_cmd aws jq sha256sum terraform
if [[ -z $RUN_DIR ]]; then
  mapfile -t RUNS < <(find target/load -mindepth 1 -maxdepth 1 -type d -name 'run=*' 2>/dev/null | sort || true)
  ((${#RUNS[@]} > 0)) || sc_die 4 "no Phase 7 load-file run under target/load/ (expected target/load/run=<hex>/ with load-files-manifest.json)"
  ((${#RUNS[@]} == 1)) || sc_die 2 "several load-file runs under target/load/ (${RUNS[*]}): choose one with --run-dir"
  RUN_DIR=${RUNS[0]}
fi
RUN_DIR="${RUN_DIR%/}"
RUN_BASE="$(basename "$RUN_DIR")"
[[ $RUN_BASE =~ ^run=([0-9a-f]{64})$ ]] || sc_die 2 "--run-dir must be a directory named run=<64 hex> (Phase 7 layout); got ${RUN_BASE}"
RUN_HEX=${BASH_REMATCH[1]}
MANIFEST="${RUN_DIR}/load-files-manifest.json"
[[ -f $MANIFEST ]] || sc_die 4 "${MANIFEST} not found"
[[ $(jq -r '.schemaVersion' "$MANIFEST") == "load-files-manifest-v1" ]] || sc_die 4 "${MANIFEST} is not load-files-manifest-v1"
GRAPH_RUN_ID="$(jq -r '.graphRunId' "$MANIFEST")"
[[ $GRAPH_RUN_ID == "sc:run:${RUN_HEX}" ]] || sc_die 4 "manifest graphRunId ${GRAPH_RUN_ID} does not match the directory ${RUN_BASE}"
NEPTUNE_CONTRACT="$(jq -r '.contractVersions["neptune-load"] // empty' "$MANIFEST")"
# Exactly neptune-load-v2 (window repair 05): v1 files declare nameKeys:String[], which Neptune's
# openCypher loader rejects with "Array is not supported in opencypher".
[[ $NEPTUNE_CONTRACT == "neptune-load-v2" ]] || sc_die 4 "manifest neptune-load contract is '${NEPTUNE_CONTRACT}', expected neptune-load-v2 (neptune-load-v1 files declare array columns that the openCypher loader rejects; regenerate the load files)"
MANIFEST_SHA="$(sc_sha256 "$MANIFEST")"
sc_log "run: ${RUN_DIR} (graph run ${GRAPH_RUN_ID}); manifest sha256 ${MANIFEST_SHA}"

# Every NEPTUNE file of the manifest, checked against its bytes and SHA-256.
mapfile -t NFILES < <(jq -r '.files[] | select(.target == "NEPTUNE") | [.path, (.bytes | tostring), .sha256] | @tsv' "$MANIFEST")
((${#NFILES[@]} > 0)) || sc_die 4 "the manifest lists no NEPTUNE file"
bad=0
for row in "${NFILES[@]}"; do
  IFS=$'\t' read -r rel bytes sha <<<"$row"
  [[ $rel == "${RUN_BASE}/neptune/"* ]] || {
    sc_err "manifest path outside ${RUN_BASE}/neptune/: ${rel}"
    bad=1
    continue
  }
  f="$(dirname "$RUN_DIR")/${rel}"
  if [[ ! -f $f ]]; then
    sc_err "missing: ${f}"
    bad=1
  elif [[ $(stat -c %s "$f") != "$bytes" || $(sc_sha256 "$f") != "$sha" ]]; then
    sc_err "bytes or SHA-256 differ from the manifest: ${f}"
    bad=1
  fi
done
mapfile -t LOCAL_FILES < <(cd "$(dirname "$RUN_DIR")" && find "${RUN_BASE}/neptune" -type f | sort)
mapfile -t LISTED < <(printf '%s\n' "${NFILES[@]}" | cut -f 1 | sort)
if [[ $(printf '%s\n' "${LOCAL_FILES[@]}") != "$(printf '%s\n' "${LISTED[@]}")" ]]; then
  diff <(printf '%s\n' "${LISTED[@]}") <(printf '%s\n' "${LOCAL_FILES[@]}") >&2 || true
  sc_err "the files under ${RUN_DIR}/neptune/ differ from the manifest's NEPTUNE list"
  bad=1
fi
((bad == 0)) || sc_die 4 "the load files do not match ${MANIFEST}; nothing was uploaded"
NODE_ROWS="$(jq '[.files[] | select(.target == "NEPTUNE" and (.path | contains("/neptune/nodes/"))) | .rowCount] | add // 0' "$MANIFEST")"
EDGE_ROWS="$(jq '[.files[] | select(.target == "NEPTUNE" and (.path | contains("/neptune/edges/"))) | .rowCount] | add // 0' "$MANIFEST")"
sc_log "verified ${#NFILES[@]} Neptune files: ${NODE_ROWS} node rows, ${EDGE_ROWS} relationship rows (manifest counts)"

# ---- 02 ---------------------------------------------------------------------------------------
sc_step "Terraform outputs (local state, no AWS call)"
if ! sc_tf_load_outputs "$TF_DIR" && ! ((SC_DRY_RUN)); then
  sc_die 4 "no Terraform outputs for ${ENV_NAME}: deploy the environment first (scripts/deploy.sh)"
fi
sc_resolve_region "$REGION_FLAG"
DATA_BUCKET="$(sc_tf_get '.bucket_names.value.data' '<data bucket>')"
LOAD_PREFIX="$(sc_tf_get '.neptune_load_prefix.value' '<load prefix>/')"
NEPTUNE_HOST="$(sc_tf_get '.neptune_endpoint.value' '<neptune endpoint>')"
NEPTUNE_PORT="$(sc_tf_get '.neptune_port.value' '8182')"
LOADER_ROLE="$(sc_tf_get '.neptune_loader_role_arn.value' '<neptune loader role ARN>')"
CLUSTER="$(sc_tf_get '.ecs_cluster_name.value' '<ecs cluster>')"
TASK_DEF="$(sc_tf_get '.graph_loader.value.task_definition_arn' '<graph-loader task definition ARN>')"
TASK_FAMILY="$(sc_tf_get '.graph_loader.value.task_definition_family' '<graph-loader family>')"
CONTAINER="$(sc_tf_get '.graph_loader.value.container_name' 'graph-loader')"
LOG_GROUP="$(sc_tf_get '.graph_loader.value.log_group_name' '<graph-loader log group>')"
LOG_PREFIX="$(sc_tf_get '.graph_loader.value.log_stream_prefix' 'ecs/graph-loader')"
LOADER_CPU="$(sc_tf_get '.graph_loader.value.cpu' '256')"
PLATFORM="$(sc_tf_get '.graph_loader.value.platform_version' '1.4.0')"
SG="$(sc_tf_get '.graph_loader.value.security_group_id' '<graph-loader security group>')"
SUBNETS="$(sc_tf_get '.graph_loader.value.subnet_ids | join(",")' '<public subnet 1>,<public subnet 2>')"
QUOTA_VCPU="$(sc_tf_get '.fargate_bounds.value.quota_vcpu' '4')"
[[ $LOAD_PREFIX == */ ]] || sc_die 4 "Terraform output neptune_load_prefix must end in '/'"
S3_BASE="s3://${DATA_BUCKET}/${LOAD_PREFIX}run_id=${RUN_HEX}"
NODES_SOURCE="${S3_BASE}/neptune/nodes/"
EDGES_SOURCE="${S3_BASE}/neptune/edges/"
ENDPOINT_URL="https://${NEPTUNE_HOST}:${NEPTUNE_PORT}"
sc_log "account: $(sc_account_masked)"
sc_log "load sources: ${NODES_SOURCE} then ${EDGES_SOURCE}; Neptune ${ENDPOINT_URL}"
sc_log "loader mode ${LOAD_MODE}, parallelism ${PARALLELISM} (both jobs), fail on error"
sc_log "task: $(sc_mask_value "$TASK_DEF") in cluster ${CLUSTER} (${LOADER_CPU} CPU units); log group ${LOG_GROUP}"

# ---- 03 ---------------------------------------------------------------------------------------
sc_step "Fargate headroom and concurrent loads (read-only)"
SERVICES=(query-api evidence-graph-api job-worker)
if ((SC_DRY_RUN)); then
  sc_aws_capture 60 ecs describe-services --cluster "$CLUSTER" --services "${SERVICES[@]}" --output json >/dev/null
  sc_aws_capture 60 ecs list-tasks --cluster "$CLUSTER" --family "$TASK_FAMILY" --desired-status RUNNING --output json >/dev/null
  sc_log "DRY-RUN: refuse unless sum over services of (desired tasks of every deployment x task CPU) + ${LOADER_CPU} <= ${QUOTA_VCPU} x 1024, and no ${TASK_FAMILY} task is running"
else
  svc_json="$(sc_ecs_describe "$CLUSTER" "${SERVICES[@]}")" || sc_die 6 "describe-services failed"
  used="$(jq -r --argjson sizes "$(jq -c '.fargate_bounds.value.services' <<<"$SC_TF_OUT")" \
    '[.services[] | ([.deployments[]?.desiredCount] | add // 0) * ($sizes[.serviceName].cpu // 1024)] | add // 0' <<<"$svc_json")"
  total=$((used + LOADER_CPU))
  sc_log "Fargate CPU units: services ${used} + graph-loader ${LOADER_CPU} = ${total} of $((QUOTA_VCPU * 1024))"
  ((total <= QUOTA_VCPU * 1024)) || sc_refuse 3 "the graph-loader task would exceed the Fargate vCPU quota (${total} > $((QUOTA_VCPU * 1024)) CPU units): wait for scale-in or a deployment to finish"
  running="$(sc_retry 3 5 aws_q ecs list-tasks --cluster "$CLUSTER" --family "$TASK_FAMILY" --desired-status RUNNING --output json | jq '.taskArns | length')" ||
    sc_die 6 "list-tasks failed"
  ((running == 0)) || sc_refuse 3 "${running} graph-loader task(s) already running: one load at a time"
fi

# ---- 04 ---------------------------------------------------------------------------------------
sc_step "upload the load files to ${S3_BASE}/ (idempotent)"
sc_run mkdir -p "$OUT"
sc_run sc_retry 3 10 timeout 3600 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 120 \
  s3 cp --recursive --only-show-errors "${RUN_DIR}/neptune/" "${S3_BASE}/neptune/"
sc_run sc_retry 3 10 timeout 120 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 60 \
  s3 cp --only-show-errors "$MANIFEST" "${S3_BASE}/load-files-manifest.json"
if ((SC_DRY_RUN)); then
  sc_aws_capture 120 s3api list-objects-v2 --bucket "$DATA_BUCKET" --prefix "${LOAD_PREFIX}run_id=${RUN_HEX}/neptune/" --query 'length(Contents)' --output text >/dev/null
  sc_log "DRY-RUN: refuse unless the object count equals ${#NFILES[@]}"
else
  n_up="$(sc_retry 3 5 aws_q s3api list-objects-v2 --bucket "$DATA_BUCKET" --prefix "${LOAD_PREFIX}run_id=${RUN_HEX}/neptune/" \
    --query 'length(Contents)' --output text)" || sc_die 6 "list-objects-v2 failed"
  [[ $n_up == "${#NFILES[@]}" ]] || sc_die 6 "uploaded object count ${n_up} differs from the manifest's ${#NFILES[@]} Neptune files"
  sc_log "uploaded: ${n_up} objects under ${S3_BASE}/neptune/"
fi

# ---- 05 ---------------------------------------------------------------------------------------
sc_step "run the graph-loader task (aws neptunedata start-loader-job, then get-loader-job-status)"
# The task's shell script (POSIX sh in the AWS CLI image). Parameters arrive as environment
# overrides; the script prints greppable "SC_LOAD" lines that step 07 parses. No secret is involved:
# the CLI signs with the task role's temporary credentials from the ECS credential endpoint.
read -r -d '' TASK_SCRIPT <<'SH' || true
set -u
cli="aws --cli-connect-timeout 10 --cli-read-timeout 60 neptunedata"
start_job() {
  set -- "$1" "$2" --endpoint-url "$SC_ENDPOINT_URL" --source "$1" --format opencypher \
    --s3-bucket-region "$SC_S3_REGION" --iam-role-arn "$SC_LOADER_ROLE_ARN" --mode "$SC_LOAD_MODE" \
    --fail-on-error --parallelism "$SC_PARALLELISM" --queue-request --user-provided-edge-ids
  d=$2; shift 2
  if [ -n "$d" ]; then set -- "$@" --dependencies "$d"; fi
  echo "SC_LOAD command: $cli start-loader-job $* --query payload.loadId --output text" >&2
  $cli start-loader-job "$@" --query payload.loadId --output text
}
wait_job() {
  while :; do
    s=$($cli get-loader-job-status --endpoint-url "$SC_ENDPOINT_URL" --load-id "$2" \
      --query payload.overallStatus.status --output text) || s=UNREADABLE
    echo "SC_LOAD poll element=$1 load_id=$2 status=$s" >&2
    case "$s" in
      LOAD_NOT_STARTED | LOAD_IN_QUEUE | LOAD_IN_PROGRESS | UNREADABLE) ;;
      *) echo "$s"; return 0 ;;
    esac
    if [ "$(date +%s)" -ge "$deadline" ]; then echo TIMEOUT; return 0; fi
    sleep "$SC_POLL_SECONDS"
  done
}
report() {
  el=$1; id=$2; st=$3
  c=$($cli get-loader-job-status --endpoint-url "$SC_ENDPOINT_URL" --load-id "$id" \
    --query 'payload.overallStatus.[totalRecords,totalDuplicates,parsingErrors,datatypeMismatchErrors,insertErrors,totalTimeSpent]' \
    --output text) || c="None None None None None None"
  set -- $c
  echo "SC_LOAD result element=$el load_id=$id status=$st total_records=$1 duplicates=$2 parsing_errors=$3 datatype_errors=$4 insert_errors=$5 seconds=$6"
  $cli get-loader-job-status --endpoint-url "$SC_ENDPOINT_URL" --load-id "$id" --details --errors \
    --page 1 --errors-per-page 10 --output json || echo "SC_LOAD details unreadable element=$el"
}
deadline=$(($(date +%s) + SC_DEADLINE_SECONDS))
aws --version
nodes_id=$(start_job "$SC_NODES_SOURCE" "") || { echo "SC_LOAD failed step=start element=nodes"; exit 6; }
echo "SC_LOAD started element=nodes load_id=$nodes_id"
edges_id=$(start_job "$SC_EDGES_SOURCE" "$nodes_id") || { echo "SC_LOAD failed step=start element=edges"; exit 6; }
echo "SC_LOAD started element=edges load_id=$edges_id"
ns=$(wait_job nodes "$nodes_id")
es=$(wait_job edges "$edges_id")
report nodes "$nodes_id" "$ns"
report edges "$edges_id" "$es"
if [ "$ns" = LOAD_COMPLETED ] && [ "$es" = LOAD_COMPLETED ]; then echo "SC_LOAD done result=ok"; exit 0; fi
echo "SC_LOAD done result=failed nodes=$ns edges=$es"
exit 6
SH
DEADLINE_S=$((TIMEOUT_MIN * 60))
OVERRIDES="$(jq -cn --arg c "$CONTAINER" --arg script "$TASK_SCRIPT" \
  --arg ep "$ENDPOINT_URL" --arg ns "$NODES_SOURCE" --arg es "$EDGES_SOURCE" --arg role "$LOADER_ROLE" \
  --arg rg "$SC_AWS_REGION" --arg dl "$DEADLINE_S" --arg ps "$POLL_S" \
  --arg md "$LOAD_MODE" --arg pa "$PARALLELISM" '
  {containerOverrides: [{name: $c, command: [$script], environment: [
    {name: "SC_ENDPOINT_URL", value: $ep}, {name: "SC_NODES_SOURCE", value: $ns},
    {name: "SC_EDGES_SOURCE", value: $es}, {name: "SC_LOADER_ROLE_ARN", value: $role},
    {name: "SC_S3_REGION", value: $rg}, {name: "SC_DEADLINE_SECONDS", value: $dl},
    {name: "SC_POLL_SECONDS", value: $ps}, {name: "SC_LOAD_MODE", value: $md},
    {name: "SC_PARALLELISM", value: $pa}]}]}')"
((${#OVERRIDES} < 8000)) || sc_die 4 "internal error: the task overrides are ${#OVERRIDES} characters (ECS limit 8192)"
NETCFG="awsvpcConfiguration={subnets=[${SUBNETS}],securityGroups=[${SG}],assignPublicIp=ENABLED}"
RUN_TASK=(timeout 120 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 60
  ecs run-task --cluster "$CLUSTER" --task-definition "$TASK_DEF" --launch-type FARGATE
  --platform-version "$PLATFORM" --count 1 --started-by scholarchain-load-graph
  --network-configuration "$NETCFG" --propagate-tags TASK_DEFINITION --overrides "$OVERRIDES" --output json)
if ((SC_DRY_RUN)); then
  sc_log "DRY-RUN: final loader commands inside the task (mode ${LOAD_MODE}, parallelism ${PARALLELISM}, both jobs):"
  for _src in "$NODES_SOURCE" "$EDGES_SOURCE"; do
    _cmd=(aws --cli-connect-timeout 10 --cli-read-timeout 60 neptunedata start-loader-job
      --endpoint-url "$ENDPOINT_URL" --source "$_src" --format opencypher
      --s3-bucket-region "$SC_AWS_REGION" --iam-role-arn "$LOADER_ROLE" --mode "$LOAD_MODE"
      --fail-on-error --parallelism "$PARALLELISM" --queue-request --user-provided-edge-ids)
    [[ $_src == "$EDGES_SOURCE" ]] && _cmd+=(--dependencies "<nodes load ID>")
    _cmd+=(--query payload.loadId --output text)
    printf '[%s] DRY-RUN:   %s\n' "$SC_NAME" "$(sc_quote "${_cmd[@]}")" | sc_mask
  done
  unset _src _cmd
  sc_log "DRY-RUN: the task's script (command override, run by /bin/sh -c in the container):"
  printf '%s\n' "$TASK_SCRIPT" | sed 's/^/    /'
  run_masked "${RUN_TASK[@]}"
  TASK_ARN="<task ARN>"
  TASK_ID="<task id>"
else
  # Not retried: run-task is not idempotent (a retry could start a second load).
  rt_json="$(run_masked "${RUN_TASK[@]}")" || sc_die 6 "run-task failed"
  if [[ $(jq '.failures | length' <<<"$rt_json") != 0 ]]; then
    jq -c '.failures' <<<"$rt_json" | sc_mask >&2
    sc_die 6 "run-task reported failures"
  fi
  TASK_ARN="$(jq -r '.tasks[0].taskArn // empty' <<<"$rt_json")"
  [[ -n $TASK_ARN ]] || sc_die 6 "run-task returned no task ARN"
  TASK_ID="${TASK_ARN##*/}"
  sc_log "started task $(sc_mask_value "$TASK_ARN")"
fi

# ---- 06 ---------------------------------------------------------------------------------------
WAIT_S=$((DEADLINE_S + 900))
sc_step "bounded wait for the task to stop (at most ${WAIT_S} s)"
EXIT_CODE=""
STOP_REASON=""
if ((SC_DRY_RUN)); then
  sc_log "DRY-RUN: poll every 30 s, at most ${WAIT_S} s: aws --region ${SC_AWS_REGION} ecs describe-tasks --cluster ${CLUSTER} --tasks <task ARN> --output json"
  sc_log "DRY-RUN: on timeout: aws --region ${SC_AWS_REGION} ecs stop-task --cluster ${CLUSTER} --task <task ARN> --reason 'load-graph.sh wait timeout' (this task only), then exit 5"
else
  deadline=$((SECONDS + WAIT_S))
  while true; do
    dt="$(sc_retry 3 5 aws_q ecs describe-tasks --cluster "$CLUSTER" --tasks "$TASK_ARN" --output json)" || sc_die 6 "describe-tasks failed"
    last="$(jq -r '.tasks[0].lastStatus // "UNKNOWN"' <<<"$dt")"
    sc_log "task ${TASK_ID}: ${last} ($(((deadline - SECONDS) / 60)) min left)"
    if [[ $last == STOPPED ]]; then
      EXIT_CODE="$(jq -r --arg c "$CONTAINER" '.tasks[0].containers[]? | select(.name == $c) | .exitCode // "none"' <<<"$dt")"
      STOP_REASON="$(jq -r '.tasks[0].stoppedReason // ""' <<<"$dt")"
      break
    fi
    if ((SECONDS >= deadline)); then
      sc_err "the task did not stop within ${WAIT_S} s; stopping it (task ${TASK_ID} only)"
      aws_q ecs stop-task --cluster "$CLUSTER" --task "$TASK_ARN" --reason "load-graph.sh wait timeout" --output json >/dev/null ||
        sc_err "stop-task failed; stop task ${TASK_ID} by hand"
      sc_die 5 "wait timeout; the Neptune loader jobs may still run (check get-loader-job-status from inside the VPC)"
    fi
    sleep 30
  done
  sc_log "task stopped: container exit code ${EXIT_CODE}; reason: ${STOP_REASON}"
fi

# ---- 07 ---------------------------------------------------------------------------------------
sc_step "the task's log (read-only) to ${OUT}/loader.log"
STREAM="${LOG_PREFIX}/${TASK_ID}"
if ((SC_DRY_RUN)); then
  sc_log "DRY-RUN: loop (at most 200 pages): aws --region ${SC_AWS_REGION} logs get-log-events --log-group-name ${LOG_GROUP} --log-stream-name ${STREAM} --start-from-head [--next-token <token>] --output json"
  sc_log "DRY-RUN: append each event message to ${OUT}/loader.log (account IDs masked)"
else
  sleep 10 # CloudWatch Logs delivery lag after the task stops
  : >"${OUT}/loader.log"
  token=""
  for ((page = 1; page <= 200; page++)); do
    args=(logs get-log-events --log-group-name "$LOG_GROUP" --log-stream-name "$STREAM" --start-from-head --output json)
    [[ -n $token ]] && args+=(--next-token "$token")
    ev="$(sc_retry 3 5 aws_q "${args[@]}")" || {
      sc_warn "get-log-events failed; the log is incomplete"
      break
    }
    jq -r '.events[].message' <<<"$ev" | sc_mask >>"${OUT}/loader.log"
    next="$(jq -r '.nextForwardToken // ""' <<<"$ev")"
    [[ -n $next && $next != "$token" ]] || break
    token=$next
  done
  sc_log "log lines: $(wc -l <"${OUT}/loader.log")"
  grep '^SC_LOAD \(started\|result\|done\|failed\)' "${OUT}/loader.log" || sc_warn "no SC_LOAD result lines in the task log"
fi

# ---- 08 ---------------------------------------------------------------------------------------
sc_step "record ${OUT}/load-record.txt"
if ((SC_DRY_RUN)); then
  sc_log "DRY-RUN: would write ${OUT}/load-record.txt (graph run, manifest SHA-256, sources, load IDs, status and counts per job, expected rows ${NODE_ROWS} nodes and ${EDGE_ROWS} relationships, task, exit code, times)"
  ((SC_REFUSALS == 0)) || sc_log "DRY-RUN: ${SC_REFUSALS} refusal(s) above would stop a live run"
  sc_log "RESULT: DRY RUN (nothing was uploaded, started or written)"
  exit 0
fi
field() { # field ELEMENT KEY -- a key=value of the element's SC_LOAD result line
  grep "^SC_LOAD result element=$1 " "${OUT}/loader.log" | tail -n 1 | tr ' ' '\n' | sed -n "s/^$2=//p"
}
NODES_STATUS="$(field nodes status || true)"
EDGES_STATUS="$(field edges status || true)"
{
  printf 'created_utc=%s\nstarted_utc=%s\nenvironment=%s\nregion=%s\n' "$(sc_utc)" "$START_UTC" "$ENV_NAME" "$SC_AWS_REGION"
  printf 'graph_run_id=%s\nrun_dir=%s\nmanifest_sha256=%s\nneptune_files=%s\n' "$GRAPH_RUN_ID" "$RUN_DIR" "$MANIFEST_SHA" "${#NFILES[@]}"
  printf 'expected_node_rows=%s\nexpected_relationship_rows=%s\n' "$NODE_ROWS" "$EDGE_ROWS"
  printf 'nodes_source=%s\nedges_source=%s\n' "$NODES_SOURCE" "$EDGES_SOURCE"
  printf 'loader_options=format opencypher, mode %s, failOnError, parallelism %s, queueRequest, userProvidedEdgeIds\n' "$LOAD_MODE" "$PARALLELISM"
  for el in nodes edges; do
    printf '%s_load_id=%s\n%s_status=%s\n%s_total_records=%s\n%s_duplicates=%s\n%s_parsing_errors=%s\n%s_datatype_errors=%s\n%s_insert_errors=%s\n%s_seconds=%s\n' \
      "$el" "$(field "$el" load_id || true)" "$el" "$(field "$el" status || true)" \
      "$el" "$(field "$el" total_records || true)" "$el" "$(field "$el" duplicates || true)" \
      "$el" "$(field "$el" parsing_errors || true)" "$el" "$(field "$el" datatype_errors || true)" \
      "$el" "$(field "$el" insert_errors || true)" "$el" "$(field "$el" seconds || true)"
  done
  printf 'task=%s\ntask_exit_code=%s\ntask_stopped_reason=%s\nlog=%s/loader.log\n' "$TASK_ARN" "$EXIT_CODE" "$STOP_REASON" "$OUT"
} | sc_mask >"${OUT}/load-record.txt"
cat "${OUT}/load-record.txt"
tr_n="$(field nodes total_records || true)"
[[ $tr_n == "$NODE_ROWS" ]] || sc_warn "nodes total_records ${tr_n:-none} differs from the manifest's ${NODE_ROWS} rows (what totalRecords counts is unverified; Phase 7 risk)"
tr_e="$(field edges total_records || true)"
[[ $tr_e == "$EDGE_ROWS" ]] || sc_warn "relationships total_records ${tr_e:-none} differs from the manifest's ${EDGE_ROWS} rows (what totalRecords counts is unverified; Phase 7 risk)"

sc_step "result"
if [[ $EXIT_CODE == 0 && $NODES_STATUS == LOAD_COMPLETED && $EDGES_STATUS == LOAD_COMPLETED ]]; then
  sc_log "RESULT: LOADED. ${OUT}/load-record.txt"
  exit 0
fi
sc_die 6 "the load did not complete (task exit ${EXIT_CODE:-none}; nodes ${NODES_STATUS:-none}; relationships ${EDGES_STATUS:-none}); see ${OUT}/loader.log"
