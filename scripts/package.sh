#!/usr/bin/env bash
# scripts/package.sh -- builds the release artifacts and container images. Owner: infra-engineer.
#
# Steps:
#   01 preflight: tools, Git commit SHA, working-tree state (--push refuses a dirty tree)
#   02 sbt packaging (memory guard, bounded): services/assembly, hadoop/assembly and
#      sparkAnalytics/assembly (the last two are the `packageJobs` alias)
#   03 SHA-256 of the three jars -> target/release/<sha>/checksums.sha256
#   04 docker build of the three service images from docker/services/Dockerfile (one --target per
#      service), tagged scholarchain-<service>:<git sha>
#   05 --push only: ECR login (password on stdin, never printed), tag <ECR repository>:<git sha>,
#      push (an existing immutable tag is not pushed again), read each pushed image digest
#   06 records under target/release/<sha>/: checksums.sha256, images.tsv (service, local image ID,
#      repository name, tag, digest), image-tags.tfvars.json ({"image_tags": {...}} for
#      scripts/plan.sh), package-record.txt
#
# Usage: scripts/package.sh [--push] [--env NAME] [--region REGION] [--sbt-timeout SECONDS]
#                           [--dry-run] [--help]
#   --push            also push to ECR (needs a clean tree, the applied ECR repositories from
#                     `scripts/plan.sh --stage registries` + `scripts/deploy.sh`, and AWS
#                     credentials of the bootstrap identity in this shell)
#   --env NAME        Terraform environment for the ECR repository URLs (default course)
#   --region REGION   Region; default is the Terraform output `region` (resume 01 ruling R1)
#   --sbt-timeout S   outer timeout of the sbt packaging run (default 3600)
#   --dry-run         print every command and exit 0 without calling sbt, Docker or AWS
#
# Prerequisites: git, JDK 17 + sbt, Docker Engine, jq, sha256sum; for --push also the AWS CLI v2 and
# an applied environment. Images are tagged with the full 40-character Git commit SHA (ECR tags are
# immutable; Terraform's image_tags validation accepts only hexadecimal SHAs).
# Step markers: "[package] STEP NN:". Exit codes: see scripts/lib/common.sh (0 ok, 2 usage,
# 3 refused, 4 precondition, 6 remote failure).

set -Eeuo pipefail

# shellcheck source=scripts/lib/common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"
sc_init "package"

usage() { sc_usage "${BASH_SOURCE[0]}"; }

PUSH=0
ENV_NAME="course"
REGION_FLAG=""
SBT_TIMEOUT=3600
DRY=0
while (($# > 0)); do
  case $1 in
    -h | --help)
      usage
      exit 0
      ;;
    --push) PUSH=1 ;;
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
    --sbt-timeout)
      [[ $# -ge 2 && $2 =~ ^[0-9]{2,5}$ ]] || sc_die 2 "--sbt-timeout needs a number of seconds"
      SBT_TIMEOUT=$2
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
readonly SERVICES=(query-api evidence-graph-api job-worker)

sc_step "preflight"
sc_require_cmd git sbt docker jq sha256sum
((PUSH)) && sc_require_cmd aws
GIT_SHA="$(sc_git_sha)"
[[ $GIT_SHA =~ $SC_RX_SHA40 ]] || sc_die 4 "cannot read a 40-character Git commit SHA"
DIRTY="$(sc_git_dirty_count)"
sc_log "commit: ${GIT_SHA}"
if ((PUSH)); then
  sc_require_clean_tree "pushing images"
elif [[ $DIRTY != "0" ]]; then
  sc_warn "working tree is dirty (${DIRTY} paths): local images are built, but they do not match commit ${GIT_SHA} and must not be pushed"
fi
VERSION="$(sc_build_version)"
SCALA_DIR="$(sc_scala_dir)"
SERVICES_JAR="modules/services/target/${SCALA_DIR}/scholarchain-services-${VERSION}.jar"
HADOOP_JAR="modules/hadoop/target/${SCALA_DIR}/scholarchain-hadoop-${VERSION}.jar"
SPARK_JAR="modules/spark/target/${SCALA_DIR}/scholarchain-spark-${VERSION}.jar"
RELEASE_DIR="target/release/${GIT_SHA}"
sc_log "jars: ${SERVICES_JAR}, ${HADOOP_JAR}, ${SPARK_JAR}"
sc_log "records: ${RELEASE_DIR}/"

sc_step "sbt packaging (services jar, Hadoop jobs jar, Spark jar)"
sc_memory_guard
sc_run timeout "$SBT_TIMEOUT" sbt -batch services/assembly hadoop/assembly sparkAnalytics/assembly
if ! ((SC_DRY_RUN)); then
  for j in "$SERVICES_JAR" "$HADOOP_JAR" "$SPARK_JAR"; do
    [[ -f $j ]] || sc_die 4 "expected jar not built: ${j}"
  done
fi

sc_step "jar checksums"
sc_run mkdir -p "$RELEASE_DIR"
if ((SC_DRY_RUN)); then
  sc_run sha256sum "$SERVICES_JAR" "$HADOOP_JAR" "$SPARK_JAR"
else
  sha256sum "$SERVICES_JAR" "$HADOOP_JAR" "$SPARK_JAR" | tee "${RELEASE_DIR}/checksums.sha256"
fi

sc_step "docker build of the three service images"
declare -A LOCAL_ID=()
for s in "${SERVICES[@]}"; do
  sc_run timeout 1800 docker build --file docker/services/Dockerfile --target "$s" \
    --build-arg "SERVICES_JAR=${SERVICES_JAR}" --tag "scholarchain-${s}:${GIT_SHA}" .
  if ((SC_DRY_RUN)); then
    LOCAL_ID[$s]="<local image id>"
  else
    LOCAL_ID[$s]="$(timeout 60 docker image inspect --format '{{.Id}}' "scholarchain-${s}:${GIT_SHA}")"
    sc_log "image scholarchain-${s}:${GIT_SHA} id ${LOCAL_ID[$s]}"
  fi
done

declare -A DIGEST=()
declare -A REPO_NAME=()
if ((PUSH)); then
  sc_step "push to ECR (immutable Git SHA tags)"
  TF_DIR="$(sc_tf_dir "$ENV_NAME")"
  if ! sc_tf_load_outputs "$TF_DIR" && ! ((SC_DRY_RUN)); then
    sc_die 4 "no Terraform outputs for ${ENV_NAME}: apply the ECR repositories first (scripts/plan.sh --stage registries, then scripts/deploy.sh)"
  fi
  sc_resolve_region "$REGION_FLAG"
  REGISTRY=""
  for s in "${SERVICES[@]}"; do
    url="$(sc_tf_get ".ecr_repository_urls.value[\"${s}\"]" "<ECR repository URL of ${s}>")"
    REPO_NAME[$s]="${url#*/}"
    [[ -z $REGISTRY ]] && REGISTRY="${url%%/*}"
  done
  sc_log "registry: $(sc_mask_value "$REGISTRY")"
  if ((SC_DRY_RUN)); then
    sc_log "DRY-RUN: timeout 60 aws --region ${SC_AWS_REGION} ecr get-login-password | timeout 60 docker login --username AWS --password-stdin <registry>"
  else
    # The registry password goes from the AWS CLI to Docker on a pipe; it is never printed or stored
    # by this script (Docker keeps its own credential entry for the registry host).
    timeout 60 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 60 ecr get-login-password |
      timeout 60 docker login --username AWS --password-stdin "$REGISTRY" >/dev/null ||
      sc_die 6 "ECR login failed"
    sc_log "ECR login: ok"
  fi
  for s in "${SERVICES[@]}"; do
    remote="${REGISTRY}/${REPO_NAME[$s]}:${GIT_SHA}"
    existing=""
    if ! ((SC_DRY_RUN)); then
      existing="$(sc_retry 3 5 timeout 60 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 60 \
        ecr describe-images --repository-name "${REPO_NAME[$s]}" --image-ids "imageTag=${GIT_SHA}" \
        --query 'imageDetails[0].imageDigest' --output text 2>/dev/null || true)"
    else
      sc_aws_capture 60 ecr describe-images --repository-name "${REPO_NAME[$s]}" --image-ids "imageTag=${GIT_SHA}" \
        --query 'imageDetails[0].imageDigest' --output text
    fi
    if [[ $existing == sha256:* ]]; then
      sc_log "${REPO_NAME[$s]}:${GIT_SHA} already exists in ECR (digest ${existing}); immutable tag, not pushed again"
      DIGEST[$s]=$existing
      continue
    fi
    sc_run timeout 60 docker tag "scholarchain-${s}:${GIT_SHA}" "$remote"
    sc_run timeout 1800 docker push "$remote"
    if ((SC_DRY_RUN)); then
      DIGEST[$s]="<digest>"
      continue
    fi
    DIGEST[$s]="$(sc_retry 3 5 timeout 60 aws --region "$SC_AWS_REGION" --cli-connect-timeout 10 --cli-read-timeout 60 \
      ecr describe-images --repository-name "${REPO_NAME[$s]}" --image-ids "imageTag=${GIT_SHA}" \
      --query 'imageDetails[0].imageDigest' --output text)" || sc_die 6 "cannot read the pushed digest of ${REPO_NAME[$s]}"
    [[ ${DIGEST[$s]} == sha256:* ]] || sc_die 6 "unexpected digest for ${REPO_NAME[$s]}: ${DIGEST[$s]}"
    sc_log "pushed ${REPO_NAME[$s]}:${GIT_SHA} digest ${DIGEST[$s]}"
  done
else
  sc_log "not pushing (no --push); image digests are recorded only for pushed images"
fi

sc_step "records under ${RELEASE_DIR}/"
if ((SC_DRY_RUN)); then
  sc_log "DRY-RUN: would write ${RELEASE_DIR}/images.tsv, ${RELEASE_DIR}/package-record.txt$( ((PUSH)) && printf ', %s' "${RELEASE_DIR}/image-tags.tfvars.json")"
else
  {
    printf 'service\tlocal_image_id\trepository\ttag\tdigest\n'
    for s in "${SERVICES[@]}"; do
      printf '%s\t%s\t%s\t%s\t%s\n' "$s" "${LOCAL_ID[$s]}" "${REPO_NAME[$s]:-scholarchain-${s}}" "$GIT_SHA" "${DIGEST[$s]:-not-pushed}"
    done
  } >"${RELEASE_DIR}/images.tsv"
  if ((PUSH)); then
    jq -n --arg sha "$GIT_SHA" \
      '{image_tags: {"query-api": $sha, "evidence-graph-api": $sha, "job-worker": $sha}}' \
      >"${RELEASE_DIR}/image-tags.tfvars.json"
  fi
  {
    printf 'commit=%s\n' "$GIT_SHA"
    printf 'tree_clean=%s\n' "$([[ $DIRTY == 0 ]] && echo true || echo false)"
    printf 'pushed=%s\n' "$([[ $PUSH == 1 ]] && echo true || echo false)"
    printf 'region=%s\n' "${SC_AWS_REGION:-none}"
    printf 'created_utc=%s\n' "$(sc_utc)"
    printf 'build_version=%s\n' "$VERSION"
  } >"${RELEASE_DIR}/package-record.txt"
  sc_mask <"${RELEASE_DIR}/images.tsv"
  cat "${RELEASE_DIR}/package-record.txt"
fi

sc_step "result"
if ((SC_DRY_RUN)); then
  sc_log "RESULT: DRY RUN (nothing was built or pushed)"
else
  sc_log "RESULT: OK. Next: scripts/plan.sh --env ${ENV_NAME}$( ((PUSH)) && printf ' --image-tags-file %s' "${RELEASE_DIR}/image-tags.tfvars.json")"
fi
exit 0
