#!/usr/bin/env bash
# Bounded DBLP sample from the pinned monthly XML release. Owner: dataset-engineer.
#
# Default behaviour downloads only the first --scan-bytes of the compressed release
# with an HTTP Range request (16 MiB by default, of a ~1.1 GB file), selects at most
# --max-records complete records (rule in lib/dblp_tool.py and the manifest), and
# writes them plus the release DTD to --out.
#
# Full corpus download requires BOTH --full and --confirm; --full alone prints the
# expected size and exits. Full downloads also need a human-approved work order.
# The --full --confirm path is untested in Phase 3 (no total time limit unless
# SC_FULL_MAX_TIME is set; a rerun resumes a partial download).
#
# Usage:
#   bash datasets/scripts/fetch-dblp-sample.sh [--max-records N] [--scan-bytes B] [--out DIR]
#   bash datasets/scripts/fetch-dblp-sample.sh --full [--confirm]
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/common.sh"

RELEASE="2026-11-01"
RELEASE_DOI="10.4230/dblp.xml.${RELEASE}"
RELEASE_URL="https://drops.dagstuhl.de/storage/artifacts/dblp/xml/${RELEASE:0:4}/dblp-${RELEASE}.xml.gz"
RELEASE_MD5_URL="${RELEASE_URL}.md5"
DTD_VERSION="2023-06-28"
DTD_URL="https://drops.dagstuhl.de/storage/artifacts/dblp/xml/2023/dblp-${DTD_VERSION}.dtd"
DTD_MD5_URL="${DTD_URL}.md5"

MAX_RECORDS=120
SCAN_BYTES=16777216
OUT_DIR="${DOWNLOADS_DIR}/dblp/sample"
FULL=0
CONFIRM=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --max-records) MAX_RECORDS="${2:?}"; shift 2 ;;
    --scan-bytes) SCAN_BYTES="${2:?}"; shift 2 ;;
    --out) OUT_DIR="${2:?}"; shift 2 ;;
    --full) FULL=1; shift ;;
    --confirm) CONFIRM=1; shift ;;
    -h|--help) sed -n '2,16p' "$0"; exit 0 ;;
    *) die "unknown argument: $1" ;;
  esac
done

require_tool curl python3 md5sum sha256sum awk gzip
is_positive_int "$MAX_RECORDS" || die "--max-records must be a positive integer"
is_positive_int "$SCAN_BYTES" || die "--scan-bytes must be a positive integer"
(( MAX_RECORDS <= 2000 )) || die "--max-records above 2000 is not a bounded sample"
(( SCAN_BYTES <= 67108864 )) || die "--scan-bytes above 64 MiB is not a bounded sample"

if (( FULL )); then
  size="$(content_length "$RELEASE_URL")"
  log "FULL DBLP release ${RELEASE} (DOI ${RELEASE_DOI}): ${RELEASE_URL}"
  log "expected size: ${size} bytes ($(human_bytes "${size:-0}"))"
  if (( ! CONFIRM )); then
    log "not downloading: pass --confirm as well, and only under a human-approved work order"
    exit 0
  fi
  dest="${RAW_DIR}/dblp/snapshot_date=${RELEASE}"
  assert_allowed_out_dir "$dest"
  http_get "$RELEASE_MD5_URL" "${dest}/dblp-${RELEASE}.xml.gz.md5"
  # UNTESTED in Phase 3. No fixed total time limit by default (SC_FULL_MAX_TIME).
  http_get "$RELEASE_URL" "${dest}/dblp-${RELEASE}.xml.gz" "$SC_FULL_MAX_TIME"
  http_get "$DTD_URL" "${dest}/dblp-${DTD_VERSION}.dtd"
  verify_md5 "${dest}/dblp-${RELEASE}.xml.gz" "${dest}/dblp-${RELEASE}.xml.gz.md5"
  (cd "$dest" && sha256sum "dblp-${RELEASE}.xml.gz" > "dblp-${RELEASE}.xml.gz.sha256")
  gzip -t "${dest}/dblp-${RELEASE}.xml.gz"
  list_outputs "$dest"
  exit 0
fi

assert_allowed_out_dir "$OUT_DIR"
work="${DOWNLOADS_DIR}/dblp/release-${RELEASE}"
mkdir -p "$work"
prefix="${work}/dblp-${RELEASE}.xml.gz.prefix-${SCAN_BYTES}"

log "range-reading first ${SCAN_BYTES} bytes of ${RELEASE_URL}"
range_get "$RELEASE_URL" "$SCAN_BYTES" "$prefix"

log "fetching DTD ${DTD_URL} and verifying its upstream MD5"
http_get "$DTD_URL" "${work}/dblp-${DTD_VERSION}.dtd"
http_get "$DTD_MD5_URL" "${work}/dblp-${DTD_VERSION}.dtd.md5"
verify_md5 "${work}/dblp-${DTD_VERSION}.dtd" "${work}/dblp-${DTD_VERSION}.dtd.md5"

out_xml="${OUT_DIR}/dblp-${RELEASE}-sample.xml"
python3 -I "${LIB_DIR}/dblp_tool.py" sample "$prefix" "$out_xml" --max-records "$MAX_RECORDS"
# The sample's DOCTYPE references "dblp.dtd", so the DTD is placed beside it under that name.
cp "${work}/dblp-${DTD_VERSION}.dtd" "${OUT_DIR}/dblp.dtd"

list_outputs "$OUT_DIR"
