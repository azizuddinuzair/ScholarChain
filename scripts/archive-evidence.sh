#!/usr/bin/env bash
# scripts/archive-evidence.sh -- gathers run evidence into evidence/<stamp>/ manifests and an S3
# prefix for the bulk files. Owner: infra-engineer. Run by deploy-engineer (evidence/** is written
# only by this script; docs/agents.md decision 6).
#
# Gathered into a staging directory target/evidence/<stamp>/bulk/ (copies; text files have every
# 12-digit account ID masked to its last four digits):
#   test reports       docs/agent-runs/phase-*/test-report.md and the newest target/check/<stamp>/ logs
#   plan checksums     target/terraform/*.plan-record (never the plan file or plan text)
#   image digests      target/release/<sha>/{images.tsv,checksums.sha256,package-record.txt,image-tags.tfvars.json}
#   release metadata   target/release/deploy-*/ records, target/release/graph-load-*/ (Neptune load
#                      record and loader log) and releases/**
#   run manifests      target/pipeline/*/ (run-record.txt, steps, outputs listing, downloaded outputs)
#   smoke results      target/smoke/*/
#   experiment outputs target/experiments/**
#   CloudWatch exports ECS CPU, memory and running tasks per service, SQS depth and DLQ depth, ALB
#                      request count, 5xx and p95 latency (get-metric-data, 60 s period, the last
#                      --metrics-hours hours), and the dashboard definition
# Then it writes, in the repository (committed by the human):
#   evidence/<stamp>/MANIFEST.tsv   path, bytes, SHA-256, S3 URI of every staged file
#   evidence/<stamp>/SUMMARY.txt    commit, Region, latest plan SHA-256, image digests, latest deploy,
#                                   pipeline run IDs, smoke result, counts, S3 prefix, and the local
#                                   copy (folder, source, files verified, time)
# uploads the staging directory to s3://<evidence bucket>/evidence/<stamp>/ (versioned bucket;
# idempotent upload, retried), and (repair 01 ruling R3) downloads that S3 copy again to a local
# folder OUTSIDE the repository, <local root>/<stamp>/, verifying every file against the SHA-256 in
# MANIFEST.tsv (exit 6 on any difference). The local root is --local-dir, else the environment
# variable SCHOLARCHAIN_EVIDENCE_LOCAL_ROOT, else ~/scholarchain-evidence. With --no-upload the
# local copy is made from the staging directory and verified the same way. scripts/cleanup.sh
# deletes the S3 copy only after it verifies this local copy against the committed manifests again.
# This script deletes nothing anywhere. The graded evidence is the committed evidence/ manifests
# and the demo video; the local copy keeps the bulk files after cleanup.
#
# Usage: scripts/archive-evidence.sh [--env NAME] [--region REGION] [--metrics-hours N]
#                                    [--no-metrics] [--no-upload] [--local-dir DIR] [--dry-run]
#                                    [--help]
#   --metrics-hours N  CloudWatch export window (default 24, 1..72)
#   --no-metrics       skip the CloudWatch export (for example before the environment exists)
#   --no-upload        stage and write the manifests, but do not upload (the S3 URIs are planned)
#   --local-dir DIR    local evidence root outside the repository (default
#                      $SCHOLARCHAIN_EVIDENCE_LOCAL_ROOT, else ~/scholarchain-evidence)
#   --dry-run          list what would be gathered and print every command; write and call nothing
#
# Prerequisites: jq, sha256sum, git, Terraform (outputs), and for metrics or upload the AWS CLI v2
# with the bootstrap identity's credentials. Step markers: "[archive-evidence] STEP NN:".
# Exit codes: 0 archived, 2 usage, 4 precondition, 6 an AWS call failed.

set -Eeuo pipefail

# shellcheck source=scripts/lib/common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"
sc_init "archive-evidence"

usage() { sc_usage "${BASH_SOURCE[0]}"; }

ENV_NAME="course"
REGION_FLAG=""
HOURS=24
METRICS=1
UPLOAD=1
LOCAL_ROOT=""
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
    --region)
      [[ $# -ge 2 ]] || sc_die 2 "--region needs a value"
      REGION_FLAG=$2
      shift
      ;;
    --metrics-hours)
      [[ $# -ge 2 && $2 =~ ^[0-9]{1,2}$ ]] && (($2 >= 1 && $2 <= 72)) || sc_die 2 "--metrics-hours must be 1..72"
      HOURS=$2
      shift
      ;;
    --no-metrics) METRICS=0 ;;
    --no-upload) UPLOAD=0 ;;
    --local-dir)
      [[ $# -ge 2 && -n $2 ]] || sc_die 2 "--local-dir needs a directory"
      LOCAL_ROOT=$2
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
STAGE="target/evidence/${STAMP}/bulk"
EVID="evidence/${STAMP}"

# Local copy outside the repository (repair 01 ruling R3).
LOCAL_ROOT="${LOCAL_ROOT:-${SCHOLARCHAIN_EVIDENCE_LOCAL_ROOT:-${HOME:?HOME is not set}/scholarchain-evidence}}"
LOCAL_ROOT="$(realpath -m "$LOCAL_ROOT")"
if [[ $LOCAL_ROOT == "$SC_REPO_ROOT" || $LOCAL_ROOT == "$SC_REPO_ROOT"/* || $SC_REPO_ROOT == "$LOCAL_ROOT"/* ]]; then
  sc_die 2 "the local evidence root ${LOCAL_ROOT} must be outside the repository (and must not contain it)"
fi
LOCAL_DIR="${LOCAL_ROOT}/${STAMP}"
# Recorded with ~ for the home folder, so the committed SUMMARY.txt carries no user name.
LOCAL_DIR_REC=$LOCAL_DIR
if [[ $LOCAL_DIR == "$HOME"/* ]]; then LOCAL_DIR_REC="~/${LOCAL_DIR#"$HOME"/}"; fi

sc_step "preflight"
sc_require_cmd jq sha256sum git
((METRICS || UPLOAD)) && sc_require_cmd aws terraform
GIT_SHA="$(sc_git_sha)"
sc_log "commit: ${GIT_SHA}; dirty paths: $(sc_git_dirty_count)"
NEED_AWS=$((METRICS || UPLOAD))
if ((NEED_AWS)); then
  if ! sc_tf_load_outputs "$TF_DIR" && ! ((SC_DRY_RUN)); then
    sc_die 4 "no Terraform outputs for ${ENV_NAME}; pass --no-metrics --no-upload to archive local evidence only"
  fi
  sc_resolve_region "$REGION_FLAG"
  EVIDENCE_BUCKET="$(sc_tf_get '.bucket_names.value.evidence' '<terraform output bucket_names.evidence>')"
  S3_PREFIX="s3://${EVIDENCE_BUCKET}/evidence/${STAMP}"
else
  S3_PREFIX="none (--no-metrics --no-upload)"
fi

sc_step "gather local evidence into ${STAGE}/"
# Each find tolerates a missing start folder (|| true), so one absent source never silently skips
# the later ones (review m4: the group runs in a subshell that inherits set -e).
mapfile -t SOURCES < <(
  {
    find docs/agent-runs -path '*/phase-*/test-report.md' -type f 2>/dev/null || true
    newest_check="$(find target/check -mindepth 1 -maxdepth 1 -type d 2>/dev/null | sort | tail -n 1 || true)"
    if [[ -n $newest_check ]]; then find "$newest_check" -type f || true; fi
    find target/terraform -maxdepth 1 -name '*.plan-record' -type f 2>/dev/null || true
    find target/release -type f \( -name images.tsv -o -name checksums.sha256 -o -name package-record.txt \
      -o -name image-tags.tfvars.json -o -name previous.json -o -name deployed.tsv -o -name deploy-record.txt \
      -o -name apply.log -o -name 'rollback-*' -o -name load-record.txt -o -name loader.log \) 2>/dev/null || true
    find releases -type f 2>/dev/null || true
    find target/pipeline target/smoke target/experiments -type f 2>/dev/null || true
  } | sort -u
)
sc_log "files to gather: ${#SOURCES[@]}"
if ((SC_DRY_RUN)); then
  printf '  %s\n' "${SOURCES[@]}"
  sc_run mkdir -p "$STAGE" "$EVID"
  sc_log "DRY-RUN: copy each file to ${STAGE}/<path> and mask 12-digit account IDs in text copies"
else
  mkdir -p "$STAGE" "$EVID"
  for f in "${SOURCES[@]}"; do
    [[ -n $f ]] || continue
    mkdir -p "${STAGE}/$(dirname "$f")"
    if grep -Iq . "$f" 2>/dev/null; then
      sc_mask <"$f" >"${STAGE}/${f}"
    else
      cp "$f" "${STAGE}/${f}"
    fi
  done
fi

if ((METRICS)); then
  sc_step "CloudWatch exports (last ${HOURS} h, 60 s period)"
  CLUSTER="$(sc_tf_get '.ecs_cluster_name.value' '<cluster>')"
  QUEUE="$(sc_tf_get '.jobs_queue_name.value' '<jobs queue>')"
  DLQ="$(sc_tf_get '.jobs_dead_letter_queue_name.value' '<dead-letter queue>')"
  DASH="$(sc_tf_get '.dashboard_name.value' '<dashboard>')"
  PREFIX="$(sc_tf_get '.name_prefix.value' '<name prefix>')"
  QUERIES="$(jq -n --arg c "$CLUSTER" --arg q "$QUEUE" --arg d "$DLQ" --arg p "$PREFIX" '
    def svc_metrics($s; $i):
      [{Id: ("cpu" + $i), Label: ($s + " CPUUtilization"), MetricStat: {Metric: {Namespace: "AWS/ECS", MetricName: "CPUUtilization",
         Dimensions: [{Name: "ClusterName", Value: $c}, {Name: "ServiceName", Value: $s}]}, Period: 60, Stat: "Average"}},
       {Id: ("mem" + $i), Label: ($s + " MemoryUtilization"), MetricStat: {Metric: {Namespace: "AWS/ECS", MetricName: "MemoryUtilization",
         Dimensions: [{Name: "ClusterName", Value: $c}, {Name: "ServiceName", Value: $s}]}, Period: 60, Stat: "Average"}},
       {Id: ("run" + $i), Label: ($s + " RunningTaskCount"), MetricStat: {Metric: {Namespace: "ECS/ContainerInsights", MetricName: "RunningTaskCount",
         Dimensions: [{Name: "ClusterName", Value: $c}, {Name: "ServiceName", Value: $s}]}, Period: 60, Stat: "Average"}}];
    svc_metrics("query-api"; "qa") + svc_metrics("evidence-graph-api"; "eg") + svc_metrics("job-worker"; "jw") +
    [{Id: "sqsdepth", Label: "jobs queue visible", MetricStat: {Metric: {Namespace: "AWS/SQS", MetricName: "ApproximateNumberOfMessagesVisible",
       Dimensions: [{Name: "QueueName", Value: $q}]}, Period: 60, Stat: "Maximum"}},
     {Id: "dlqdepth", Label: "dead-letter queue visible", MetricStat: {Metric: {Namespace: "AWS/SQS", MetricName: "ApproximateNumberOfMessagesVisible",
       Dimensions: [{Name: "QueueName", Value: $d}]}, Period: 60, Stat: "Maximum"}},
     {Id: "albreq", Label: "ALB RequestCount", Expression: ("SEARCH('{AWS/ApplicationELB,LoadBalancer} MetricName=\"RequestCount\" " + $p + "', 'Sum', 60)")},
     {Id: "alb5xx", Label: "ALB target 5XX", Expression: ("SEARCH('{AWS/ApplicationELB,LoadBalancer} MetricName=\"HTTPCode_Target_5XX_Count\" " + $p + "', 'Sum', 60)")},
     {Id: "albp95", Label: "ALB TargetResponseTime p95", Expression: ("SEARCH('{AWS/ApplicationELB,LoadBalancer} MetricName=\"TargetResponseTime\" " + $p + "', 'p95', 60)")}]')"
  END_T="$(sc_utc)"
  START_T="$(date -u -d "-${HOURS} hours" +%Y-%m-%dT%H:%M:%SZ)"
  if ((SC_DRY_RUN)); then
    sc_log "DRY-RUN: ${STAGE}/cloudwatch/metric-data-queries.json would contain:"
    printf '%s\n' "$QUERIES"
  else
    mkdir -p "${STAGE}/cloudwatch"
    printf '%s\n' "$QUERIES" >"${STAGE}/cloudwatch/metric-data-queries.json"
  fi
  GMD=(timeout 300 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 120
    cloudwatch get-metric-data --start-time "$START_T" --end-time "$END_T"
    --metric-data-queries "file://${SC_REPO_ROOT}/${STAGE}/cloudwatch/metric-data-queries.json" --output json)
  if ((SC_DRY_RUN)); then
    sc_run "${GMD[@]}"
    sc_log "DRY-RUN: (the get-metric-data output goes to ${STAGE}/cloudwatch/metric-data.json)"
    sc_aws_capture 60 cloudwatch get-dashboard --dashboard-name "$DASH" --output json >/dev/null
  else
    sc_log "RUN: $(sc_quote "${GMD[@]}") > ${STAGE}/cloudwatch/metric-data.json"
    sc_retry 3 10 "${GMD[@]}" >"${STAGE}/cloudwatch/metric-data.json" || sc_die 6 "get-metric-data failed"
    sc_retry 3 10 timeout 60 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 60 \
      cloudwatch get-dashboard --dashboard-name "$DASH" --output json | sc_mask >"${STAGE}/cloudwatch/dashboard.json" ||
      sc_warn "get-dashboard failed (recorded as missing)"
    sc_mask <"${STAGE}/cloudwatch/metric-data.json" >"${STAGE}/cloudwatch/metric-data.masked.json"
    mv "${STAGE}/cloudwatch/metric-data.masked.json" "${STAGE}/cloudwatch/metric-data.json"
  fi
fi

sc_step "manifest ${EVID}/MANIFEST.tsv"
if ((SC_DRY_RUN)); then
  sc_log "DRY-RUN: would write ${EVID}/MANIFEST.tsv (path, bytes, SHA-256, S3 URI of every staged file)"
else
  {
    printf 'path\tbytes\tsha256\ts3_uri\n'
    while IFS= read -r f; do
      rel="${f#"${STAGE}"/}"
      printf '%s\t%s\t%s\t%s\n' "$rel" "$(stat -c %s "$f")" "$(sc_sha256 "$f")" \
        "$( ((UPLOAD)) && printf '%s/%s' "$S3_PREFIX" "$rel" || printf 'not-uploaded')"
    done < <(find "$STAGE" -type f | sort)
  } >"${EVID}/MANIFEST.tsv"
  sc_log "manifest: $(($(wc -l <"${EVID}/MANIFEST.tsv") - 1)) files"
fi

if ((UPLOAD)); then
  sc_step "upload bulk files to ${S3_PREFIX}/ (idempotent)"
  sc_run sc_retry 3 10 timeout 1800 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 120 \
    s3 cp --recursive --only-show-errors "${STAGE}/" "${S3_PREFIX}/"
fi

# Repair 01 ruling R3: a local copy outside the repository, downloaded from the S3 copy (or copied
# from staging with --no-upload) and verified file by file against MANIFEST.tsv.
sc_step "local copy in ${LOCAL_DIR_REC}/ (verified against the manifest)"
sc_run mkdir -p "$LOCAL_DIR"
if ((UPLOAD)); then
  LOCAL_SOURCE="s3"
  sc_run sc_retry 3 10 timeout 1800 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 120 \
    s3 cp --recursive --only-show-errors "${S3_PREFIX}/" "${LOCAL_DIR}/"
else
  LOCAL_SOURCE="staging (not uploaded)"
  sc_run cp -R "${STAGE}/." "${LOCAL_DIR}/"
fi
LOCAL_VERIFIED=0
if ((SC_DRY_RUN)); then
  sc_log "DRY-RUN: refuse (exit 6) unless every MANIFEST.tsv row's file under ${LOCAL_DIR_REC}/ has the row's SHA-256"
else
  bad=0
  while IFS=$'\t' read -r rel _bytes sha _uri; do
    if [[ ! -f ${LOCAL_DIR}/${rel} ]]; then
      sc_err "local copy missing: ${rel}"
      bad=$((bad + 1))
    elif [[ $(sc_sha256 "${LOCAL_DIR}/${rel}") != "$sha" ]]; then
      sc_err "local copy SHA-256 differs from the manifest: ${rel}"
      bad=$((bad + 1))
    else
      LOCAL_VERIFIED=$((LOCAL_VERIFIED + 1))
    fi
  done < <(tail -n +2 "${EVID}/MANIFEST.tsv")
  ((bad == 0)) || sc_die 6 "${bad} file(s) of the local copy ${LOCAL_DIR_REC} do not match ${EVID}/MANIFEST.tsv"
  sc_log "local copy verified: ${LOCAL_VERIFIED} files in ${LOCAL_DIR_REC} (source ${LOCAL_SOURCE})"
fi
LOCAL_VERIFIED_UTC="$(sc_utc)"

sc_step "summary ${EVID}/SUMMARY.txt"
if ((SC_DRY_RUN)); then
  sc_log "DRY-RUN: would write ${EVID}/SUMMARY.txt (including local_copy_dir=${LOCAL_DIR_REC}, its source and the verified file count)"
else
  latest_plan="target/terraform/${ENV_NAME}-latest.plan-record"
  latest_deploy_ptr="target/release/${ENV_NAME}-latest-deploy"
  {
    printf 'created_utc=%s\ncommit=%s\nenvironment=%s\nregion=%s\n' "$(sc_utc)" "$GIT_SHA" "$ENV_NAME" "${SC_AWS_REGION:-none}"
    printf 'latest_plan_sha256=%s\n' "$([[ -f $latest_plan ]] && sc_record_get plan_sha256 "$latest_plan" || echo none)"
    printf 'latest_plan_counts=%s\n' "$([[ -f $latest_plan ]] && printf 'add %s, change %s, destroy %s' "$(sc_record_get add "$latest_plan")" "$(sc_record_get change "$latest_plan")" "$(sc_record_get destroy "$latest_plan")" || echo none)"
    printf 'latest_deploy=%s\n' "$([[ -f $latest_deploy_ptr ]] && head -n 1 "$latest_deploy_ptr" || echo none)"
    printf 'image_digests=%s\n' "$(if [[ -f target/release/${GIT_SHA}/images.tsv ]]; then awk -F '\t' 'NR > 1 { printf "%s@%s ", $1, $5 }' "target/release/${GIT_SHA}/images.tsv"; else echo "none for ${GIT_SHA}"; fi)"
    printf 'pipeline_run_ids=%s\n' "$(find target/pipeline -name run-record.txt -type f 2>/dev/null | xargs -r grep -h -E '^((hadoop|spark)_)?run_ids=' | cut -d= -f2- | tr '\n' ' ')"
    printf 'pipeline_cluster_ids=%s\n' "$(find target/pipeline -name run-record.txt -type f 2>/dev/null | xargs -r grep -h -E '^((hadoop|spark)_)?cluster_id=' | tr '\n' ' ')"
    printf 'smoke_results=%s\n' "$(find target/smoke -name results.tsv -type f 2>/dev/null | sort | tail -n 1 | xargs -r awk -F '\t' 'NR > 1 { n++; if ($8 == "PASS") p++ } END { printf "%d of %d PASS", p, n }')"
    printf 'experiment_runs=%s\n' "$(find target/experiments -name run-record.txt -type f 2>/dev/null | wc -l)"
    printf 'files=%s\ns3_prefix=%s\n' "$(($(wc -l <"${EVID}/MANIFEST.tsv") - 1))" "$S3_PREFIX"
    printf 'local_copy_dir=%s\nlocal_copy_source=%s\nlocal_copy_files_verified=%s\nlocal_copy_verified_utc=%s\n' \
      "$LOCAL_DIR_REC" "$LOCAL_SOURCE" "$LOCAL_VERIFIED" "$LOCAL_VERIFIED_UTC"
  } >"${EVID}/SUMMARY.txt"
  cat "${EVID}/SUMMARY.txt"
fi

sc_step "manifests beside the bulk copies"
if ((UPLOAD)); then
  sc_run sc_retry 3 10 timeout 120 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 120 \
    s3 cp --recursive --only-show-errors "${EVID}/" "${S3_PREFIX}/manifest/"
fi
sc_run mkdir -p "${LOCAL_DIR}/manifest"
sc_run cp "${EVID}/MANIFEST.tsv" "${EVID}/SUMMARY.txt" "${LOCAL_DIR}/manifest/"

sc_step "result"
if ((SC_DRY_RUN)); then
  sc_log "RESULT: DRY RUN (nothing was written, uploaded or downloaded)"
  exit 0
fi
sc_log "RESULT: ARCHIVED. Manifests: ${EVID}/ (commit them); bulk: ${STAGE}/ -> ${S3_PREFIX}; verified local copy: ${LOCAL_DIR_REC}/"
exit 0
