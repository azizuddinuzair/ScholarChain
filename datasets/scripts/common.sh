#!/usr/bin/env bash
# Shared helpers for ScholarChain dataset scripts. Sourced, never executed directly.
# Owner: dataset-engineer. No credentials live here; optional credentials are read
# only from named environment variables by the scripts that need them.
set -euo pipefail

DATASETS_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SCRIPTS_DIR="${DATASETS_DIR}/scripts"
LIB_DIR="${SCRIPTS_DIR}/lib"
DOWNLOADS_DIR="${DATASETS_DIR}/downloads"
RAW_DIR="${DATASETS_DIR}/raw"
SAMPLES_DIR="${DATASETS_DIR}/samples"

# Generic client identifier. Contact details are never hard-coded.
SC_USER_AGENT="ScholarChain-dataset-scripts/0.1 (bounded sample retrieval)"
export SC_USER_AGENT

log() { printf '[%s] %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$*" >&2; }
die() { log "ERROR: $*"; exit 1; }

require_tool() {
  local t
  for t in "$@"; do
    command -v "$t" >/dev/null 2>&1 || die "required tool '$t' is not installed; install is a human decision"
  done
}

# Refuse to write outside datasets/downloads, datasets/raw, or datasets/samples.
assert_allowed_out_dir() {
  local d="$1" abs
  mkdir -p "$d"
  abs="$(cd "$d" && pwd)"
  case "$abs/" in
    "${DOWNLOADS_DIR}/"*|"${RAW_DIR}/"*|"${SAMPLES_DIR}/"*) ;;
    *) die "output directory '$abs' is outside datasets/downloads, datasets/raw, or datasets/samples" ;;
  esac
}

# http_head URL -> prints response headers (follows redirects).
http_head() {
  curl --fail --silent --show-error --location --head \
    --retry 3 --retry-delay 2 --max-time 60 \
    --user-agent "$SC_USER_AGENT" "$1"
}

# content_length URL -> prints the final Content-Length (bytes) or empty.
content_length() {
  http_head "$1" | tr -d '\r' | awk 'tolower($1)=="content-length:"{v=$2} END{print v}'
}

# Total time limit (seconds) for full-corpus downloads; 0 (the default) means no total
# limit. Full downloads still abort a stalled transfer (below 1024 B/s for 300 s), and
# a rerun resumes the partial OUTFILE.part instead of restarting from zero.
SC_FULL_MAX_TIME="${SC_FULL_MAX_TIME:-0}"
[[ "$SC_FULL_MAX_TIME" =~ ^[0-9]+$ ]] || { printf 'SC_FULL_MAX_TIME must be a non-negative integer (seconds)\n' >&2; exit 1; }

# http_get URL OUTFILE [MAX_TIME_SECONDS] -> idempotent whole-file download (skips if
# OUTFILE exists and is non-empty). MAX_TIME_SECONDS defaults to 600 for small files;
# 0 disables the total limit. An existing OUTFILE.part is resumed with an HTTP Range
# request (curl --continue-at -).
http_get() {
  local url="$1" out="$2" max_time="${3:-600}"
  local -a opts=(--fail --silent --show-error --location --retry 3 --retry-delay 2
    --speed-limit 1024 --speed-time 300 --user-agent "$SC_USER_AGENT")
  if [[ -s "$out" ]]; then
    log "exists, skipping download: $out"
    return 0
  fi
  [[ "$max_time" =~ ^[0-9]+$ ]] || die "http_get: MAX_TIME_SECONDS must be a non-negative integer"
  (( max_time > 0 )) && opts+=(--max-time "$max_time")
  if [[ -s "${out}.part" ]]; then
    log "resuming partial download at $(stat -c %s "${out}.part") bytes: ${out}.part"
    opts+=(--continue-at -)
  fi
  mkdir -p "$(dirname "$out")"
  curl "${opts[@]}" --output "${out}.part" "$url"
  mv "${out}.part" "$out"
}

# sha256_record FILE SUMSFILE -> appends "sha256  basename" for FILE to SUMSFILE unless
# FILE is already recorded there (idempotent).
sha256_record() {
  local f="$1" sums="$2" base
  base="$(basename "$f")"
  if [[ -f "$sums" ]] && awk -v b="$base" '$2==b{found=1} END{exit !found}' "$sums"; then
    return 0
  fi
  (cd "$(dirname "$f")" && sha256sum "$base") >> "$sums"
}

# range_get URL BYTES OUTFILE -> idempotent download of the first BYTES bytes.
range_get() {
  local url="$1" bytes="$2" out="$3" have
  if [[ -f "$out" ]]; then
    have="$(stat -c %s "$out")"
    if [[ "$have" == "$bytes" ]]; then
      log "exists with expected size ${bytes}, skipping: $out"
      return 0
    fi
  fi
  mkdir -p "$(dirname "$out")"
  curl --fail --silent --show-error --location \
    --retry 3 --retry-delay 2 --max-time 600 \
    --user-agent "$SC_USER_AGENT" \
    --range "0-$((bytes - 1))" --output "${out}.part" "$url"
  have="$(stat -c %s "${out}.part")"
  [[ "$have" == "$bytes" ]] || die "range request returned ${have} bytes, expected ${bytes} (server may ignore Range); refusing to continue"
  mv "${out}.part" "$out"
}

# verify_md5 FILE MD5FILE -> compares FILE's MD5 with the first token of MD5FILE
# (upstream files are either a bare hash or "hash  filename").
verify_md5() {
  local f="$1" m="$2" want got
  want="$(awk 'NR==1{print tolower($1)}' "$m")"
  got="$(md5sum "$f" | awk '{print $1}')"
  [[ -n "$want" && "$want" == "$got" ]] || die "MD5 mismatch for ${f}: upstream ${want:-<empty>}, local ${got}"
  log "MD5 OK ${got} $(basename "$f")"
}

human_bytes() {
  awk -v b="$1" 'BEGIN{split("B KiB MiB GiB TiB",u," ");i=1;while(b>=1024&&i<5){b/=1024;i++};printf "%.2f %s\n",b,u[i]}'
}

is_positive_int() { [[ "$1" =~ ^[1-9][0-9]*$ ]]; }

list_outputs() {
  local d="$1"
  log "files produced in ${d}:"
  find "$d" -type f -printf '%s\t%p\n' | sort -k2 >&2
}
