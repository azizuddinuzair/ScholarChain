#!/usr/bin/env bash
# Bounded ORCID sample from the annual Public Data File. Owner: dataset-engineer.
#
# Default behaviour (no credentials needed): range-reads the first --scan-bytes of
# ORCID_2026_10_summaries.tar.gz (1 MiB by default, of ~57 GB) from the official
# figshare download, and writes at most --max-records record summaries, skipping any
# summary that carries a public email address (rule in lib/orcid_tool.py).
#
# The ORCID Public API is NOT used: it requires registered client credentials.
#
# Full download requires BOTH --full and --confirm; --full alone prints the expected
# sizes from the figshare article metadata and exits. Needs a human-approved work order.
# The --full --confirm path is untested in Phase 3. It has no total time limit unless
# SC_FULL_MAX_TIME (seconds) is set, and a rerun resumes a partial download.
#
# Usage:
#   bash datasets/scripts/fetch-orcid-sample.sh [--max-records N] [--scan-bytes B] [--out DIR]
#   bash datasets/scripts/fetch-orcid-sample.sh --full [--confirm]
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/common.sh"

RELEASE="2026_10"
SNAPSHOT_DATE="2026-10-13"
FIGSHARE_ARTICLE="34697766"
SUMMARIES_NAME="ORCID_${RELEASE}_summaries.tar.gz"
SUMMARIES_URL="https://ndownloader.figshare.com/files/70342863"
SUMMARIES_MD5="a55a16fe0b292bda03cc6016546c8984"
MAX_RECORDS=10
SCAN_BYTES=1048576
OUT_DIR="${DOWNLOADS_DIR}/orcid/sample"
FULL=0
CONFIRM=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --max-records) MAX_RECORDS="${2:?}"; shift 2 ;;
    --scan-bytes) SCAN_BYTES="${2:?}"; shift 2 ;;
    --out) OUT_DIR="${2:?}"; shift 2 ;;
    --full) FULL=1; shift ;;
    --confirm) CONFIRM=1; shift ;;
    -h|--help) sed -n '2,18p' "$0"; exit 0 ;;
    *) die "unknown argument: $1" ;;
  esac
done

require_tool curl python3 md5sum
is_positive_int "$MAX_RECORDS" || die "--max-records must be a positive integer"
is_positive_int "$SCAN_BYTES" || die "--scan-bytes must be a positive integer"
(( MAX_RECORDS <= 100 )) || die "--max-records above 100 is not a bounded sample"
(( SCAN_BYTES <= 16777216 )) || die "--scan-bytes above 16 MiB is not a bounded sample"

if (( FULL )); then
  meta="${DOWNLOADS_DIR}/orcid/figshare-${FIGSHARE_ARTICLE}.json"
  mkdir -p "$(dirname "$meta")"
  http_get "https://api.figshare.com/v2/articles/${FIGSHARE_ARTICLE}" "$meta"
  python3 -I - "$meta" <<'PY' >&2
import json, sys
d = json.load(open(sys.argv[1]))
total = 0
for f in d["files"]:
    total += f["size"]
    print(f"  {f['name']}\t{f['size']} bytes\tmd5 {f['computed_md5']}")
print(f"  total {total} bytes")
PY
  if (( ! CONFIRM )); then
    log "not downloading: pass --confirm as well, and only under a human-approved work order"
    exit 0
  fi
  dest="${RAW_DIR}/orcid/snapshot_date=${SNAPSHOT_DATE}"
  assert_allowed_out_dir "$dest"
  # UNTESTED in Phase 3. No fixed total time limit by default (SC_FULL_MAX_TIME, seconds,
  # 0 = none); a rerun resumes the partial file.
  http_get "$SUMMARIES_URL" "${dest}/${SUMMARIES_NAME}" "$SC_FULL_MAX_TIME"
  printf '%s  %s\n' "$SUMMARIES_MD5" "$SUMMARIES_NAME" > "${dest}/${SUMMARIES_NAME}.md5"
  verify_md5 "${dest}/${SUMMARIES_NAME}" "${dest}/${SUMMARIES_NAME}.md5"
  log "activities files are not downloaded by this script; see the manifest entry"
  list_outputs "$dest"
  exit 0
fi

assert_allowed_out_dir "$OUT_DIR"
work="${DOWNLOADS_DIR}/orcid/release-${RELEASE}"
prefix="${work}/${SUMMARIES_NAME}.prefix-${SCAN_BYTES}"
log "range-reading first ${SCAN_BYTES} bytes of ${SUMMARIES_NAME} (${SUMMARIES_URL})"
range_get "$SUMMARIES_URL" "$SCAN_BYTES" "$prefix"
python3 -I "${LIB_DIR}/orcid_tool.py" "$prefix" "$OUT_DIR" --max-records "$MAX_RECORDS"
list_outputs "$OUT_DIR"
