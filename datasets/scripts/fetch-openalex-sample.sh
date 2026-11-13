#!/usr/bin/env bash
# Bounded OpenAlex sample. Owner: dataset-engineer.
#
# Default behaviour (no credentials needed):
#   1. Reads the public works manifest of the pinned OpenAlex snapshot over HTTPS,
#      downloads the first listed works part file only if it is at most 8 MiB, checks
#      its size against the manifest, and keeps its first --max-records records.
#   2. Fetches OpenAlex works for DOIs taken from the DBLP sample (linkage sample)
#      and the OpenAlex author records of ORCID-bearing authorships of those works.
#
# Optional environment variable (never printed, never written): OPENALEX_API_KEY.
# Full entity download requires BOTH --full and --confirm; --full alone prints the
# expected size from the snapshot manifest and exits. Needs a human-approved work order.
# The --full --confirm path is untested in Phase 3. It checks every part's size against
# the manifest content_length and runs gzip -t on it, records SHA-256 per part, has no
# total time limit unless SC_FULL_MAX_TIME is set, and resumes partial parts on rerun.
#
# Usage:
#   bash datasets/scripts/fetch-openalex-sample.sh [--max-records N] [--dblp-sample PATH] [--out DIR]
#   bash datasets/scripts/fetch-openalex-sample.sh --full [--entity works] [--confirm]
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/common.sh"

SNAPSHOT="2026-10-14"
BUCKET_HTTPS="https://openalex.s3.amazonaws.com"
MAX_RECORDS=8
DBLP_SAMPLE="${SAMPLES_DIR}/dblp/dblp-2026-11-01-sample.xml"
OUT_DIR="${DOWNLOADS_DIR}/openalex/sample"
ENTITY="works"
FULL=0
CONFIRM=0
MAX_PART_BYTES=8388608

while [[ $# -gt 0 ]]; do
  case "$1" in
    --max-records) MAX_RECORDS="${2:?}"; shift 2 ;;
    --dblp-sample) DBLP_SAMPLE="${2:?}"; shift 2 ;;
    --out) OUT_DIR="${2:?}"; shift 2 ;;
    --entity) ENTITY="${2:?}"; shift 2 ;;
    --full) FULL=1; shift ;;
    --confirm) CONFIRM=1; shift ;;
    -h|--help) sed -n '2,20p' "$0"; exit 0 ;;
    *) die "unknown argument: $1" ;;
  esac
done

require_tool curl python3 gzip
is_positive_int "$MAX_RECORDS" || die "--max-records must be a positive integer"
(( MAX_RECORDS <= 200 )) || die "--max-records above 200 is not a bounded sample"
[[ "$ENTITY" =~ ^[a-z-]+$ ]] || die "invalid --entity"

work="${DOWNLOADS_DIR}/openalex/snapshot-${SNAPSHOT}"
mkdir -p "$work"
manifest="${work}/${ENTITY}-manifest.json"
http_get "${BUCKET_HTTPS}/data/jsonl/${ENTITY}/manifest.json" "$manifest"

# Prints: manifest_date record_count content_length first_url first_len first_count
read -r m_date m_count m_len f_url f_len f_count < <(python3 -I - "$manifest" <<'PY'
import json, sys
m = json.load(open(sys.argv[1]))
f = m["files"][0]
print(m["date"], m["record_count"], m["content_length"], f["url"], f["meta"]["content_length"], f["meta"]["record_count"])
PY
)
[[ "$m_date" == "$SNAPSHOT" ]] || die "snapshot manifest date is ${m_date}, script is pinned to ${SNAPSHOT}; update the manifest entry and script together (delete ${manifest} to refetch)"

if (( FULL )); then
  log "FULL OpenAlex ${ENTITY} JSON Lines, snapshot ${m_date}: ${m_count} records, ${m_len} bytes compressed ($(human_bytes "$m_len"))"
  if (( ! CONFIRM )); then
    log "not downloading: pass --confirm as well, and only under a human-approved work order"
    exit 0
  fi
  dest="${RAW_DIR}/openalex/snapshot_date=${SNAPSHOT}/${ENTITY}"
  assert_allowed_out_dir "$dest"
  # UNTESTED in Phase 3. Every part is checked against the manifest content_length and
  # with gzip -t, and its SHA-256 is recorded in SHA256SUMS beside it. No fixed total
  # time limit per part by default (SC_FULL_MAX_TIME); a rerun resumes a partial part.
  cp "$manifest" "${dest}/manifest.json"
  parts="${dest}/parts.tsv"
  python3 -I - "$manifest" <<'PY' > "$parts"
import json, sys
for f in json.load(open(sys.argv[1]))["files"]:
    u = f["url"]
    print(u, u.split("/data/jsonl/", 1)[1].split("/", 1)[1], f["meta"]["content_length"], sep="\t")
PY
  n_parts=0
  while IFS=$'\t' read -r url rel want; do
    out="${dest}/${rel}"
    http_get "${BUCKET_HTTPS}/${url#s3://openalex/}" "$out" "$SC_FULL_MAX_TIME"
    have="$(stat -c %s "$out")"
    [[ "$have" == "$want" ]] || die "part ${rel}: size ${have} differs from manifest content_length ${want}; delete it and rerun"
    gzip -t "$out" || die "part ${rel}: gzip -t failed; delete it and rerun"
    sha256_record "$out" "$(dirname "$out")/SHA256SUMS"
    n_parts=$((n_parts + 1))
  done < "$parts"
  log "verified ${n_parts} parts (size equals manifest content_length, gzip -t OK, SHA-256 recorded)"
  list_outputs "$dest"
  exit 0
fi

[[ -f "$DBLP_SAMPLE" ]] || die "DBLP sample not found at ${DBLP_SAMPLE}; run fetch-dblp-sample.sh first"
assert_allowed_out_dir "$OUT_DIR"
(( f_len <= MAX_PART_BYTES )) || die "first manifest part is ${f_len} bytes, above the ${MAX_PART_BYTES}-byte bound"

part_rel="${f_url#s3://openalex/}"
part_local="${work}/${part_rel//\//_}"
log "downloading snapshot part ${part_rel} (${f_len} bytes, ${f_count} records per manifest)"
http_head "${BUCKET_HTTPS}/${part_rel}" | tr -d '\r' | grep -i -E '^(etag|content-length|last-modified):' > "${part_local}.headers" || true
http_get "${BUCKET_HTTPS}/${part_rel}" "$part_local"
have="$(stat -c %s "$part_local")"
[[ "$have" == "$f_len" ]] || die "part size ${have} differs from manifest content_length ${f_len}"
gzip -t "$part_local"
log "snapshot part size matches manifest; headers: $(tr '\n' ' ' < "${part_local}.headers")"

python3 -I "${LIB_DIR}/api_tool.py" openalex-snapshot-head "$part_local" \
  "${OUT_DIR}/works-snapshot-${SNAPSHOT}-head.jsonl" --max "$MAX_RECORDS"

dois="${DOWNLOADS_DIR}/openalex/dblp-sample-dois.tsv"
python3 -I "${LIB_DIR}/dblp_tool.py" dois "$DBLP_SAMPLE" --max "$MAX_RECORDS" > "$dois"
log "DOIs selected from the DBLP sample: $(wc -l < "$dois")"
python3 -I "${LIB_DIR}/api_tool.py" openalex-works "$dois" "${OUT_DIR}/works-linked-dblp.jsonl" --max "$MAX_RECORDS"
python3 -I "${LIB_DIR}/api_tool.py" openalex-authors "${OUT_DIR}/works-linked-dblp.jsonl" \
  "${OUT_DIR}/authors-linked-dblp.jsonl" --max "$MAX_RECORDS"

list_outputs "$OUT_DIR"
