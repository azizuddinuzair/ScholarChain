#!/usr/bin/env bash
# Bounded Crossref sample through the public REST API. Owner: dataset-engineer.
#
# Default behaviour (no credentials needed): fetches Crossref work records for at
# most --max-records DOIs taken from the DBLP sample, one request at a time, and
# removes the copyrighted "abstract" field before writing (see datasets/LICENSES.md).
#
# Optional environment variable (never printed, never written): CROSSREF_MAILTO,
# sent as the documented polite-pool mailto parameter.
#
# Full corpus: the annual public data file is distributed by BitTorrent (Academic
# Torrents) or from a Requester Pays S3 bucket that needs AWS credentials and incurs
# transfer cost. Neither path is automated here. --full prints the documented size
# and the official access routes and exits; it never downloads.
#
# Usage:
#   bash datasets/scripts/fetch-crossref-sample.sh [--max-records N] [--dblp-sample PATH] [--out DIR]
#   bash datasets/scripts/fetch-crossref-sample.sh --full
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/common.sh"

MAX_RECORDS=8
DBLP_SAMPLE="${SAMPLES_DIR}/dblp/dblp-2026-11-01-sample.xml"
OUT_DIR="${DOWNLOADS_DIR}/crossref/sample"
FULL=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --max-records) MAX_RECORDS="${2:?}"; shift 2 ;;
    --dblp-sample) DBLP_SAMPLE="${2:?}"; shift 2 ;;
    --out) OUT_DIR="${2:?}"; shift 2 ;;
    --full) FULL=1; shift ;;
    -h|--help) sed -n '2,19p' "$0"; exit 0 ;;
    *) die "unknown argument: $1" ;;
  esac
done

if (( FULL )); then
  log "FULL Crossref 2026 public data file: documented as 208 GB compressed, ~180 million records (JSON Lines in .gz parts)"
  log "official routes: https://doi.org/10.13003/nggf-vt1j (Academic Torrents) or the Requester Pays bucket documented at"
  log "https://www.crossref.org/documentation/retrieve-metadata/bulk-downloads/ ; both need a human decision (torrent client, or AWS credentials and cost)"
  log "not downloading: this script never automates the full Crossref corpus"
  exit 0
fi

require_tool python3
is_positive_int "$MAX_RECORDS" || die "--max-records must be a positive integer"
(( MAX_RECORDS <= 200 )) || die "--max-records above 200 is not a bounded sample"
[[ -f "$DBLP_SAMPLE" ]] || die "DBLP sample not found at ${DBLP_SAMPLE}; run fetch-dblp-sample.sh first"
assert_allowed_out_dir "$OUT_DIR"
mkdir -p "${DOWNLOADS_DIR}/crossref"

if [[ -n "${CROSSREF_MAILTO:-}" ]]; then log "CROSSREF_MAILTO is set: using the polite pool"; else log "CROSSREF_MAILTO is not set: using the public pool"; fi

dois="${DOWNLOADS_DIR}/crossref/dblp-sample-dois.tsv"
python3 -I "${LIB_DIR}/dblp_tool.py" dois "$DBLP_SAMPLE" --max "$MAX_RECORDS" > "$dois"
log "DOIs selected from the DBLP sample: $(wc -l < "$dois")"
python3 -I "${LIB_DIR}/api_tool.py" crossref-works "$dois" "${OUT_DIR}/works-linked-dblp.jsonl" --max "$MAX_RECORDS"

list_outputs "$OUT_DIR"
