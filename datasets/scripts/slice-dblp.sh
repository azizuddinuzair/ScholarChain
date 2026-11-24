#!/usr/bin/env bash
# Deterministic DBLP slice for a bounded pipeline run. Owner: dataset-engineer.
#
# Writes the first N publication records, in file order, of the record types the Hadoop
# reader accepts (pipeline.dblp.recordTypes in config/scholarchain.conf: article,
# inproceedings, incollection, book, phdthesis, mastersthesis) from the pinned DBLP release,
# as a well-formed XML file that keeps the release's XML declaration, DOCTYPE, and <dblp>
# start tag byte for byte. Records are byte-for-byte copies; other record types are skipped.
# The rule and the observed counts, sizes, and SHA-256 values are recorded in
# datasets/dataset-manifest.yaml (dblp.slices).
#
# Local only: reads a file already on disk and makes no network call. The default input is
# the cached range-read prefix of the release (bash datasets/scripts/fetch-dblp-sample.sh);
# the first N records of a prefix are the first N records of the release. If the prefix
# holds fewer than N records of those types the run fails (exit 3) and writes nothing.
#
# Outputs (gitignored), in the location scripts/run-bounded-pipeline.sh expects:
#   datasets/downloads/dblp/release-<snapshot>/slices/dblp-<snapshot>-works-<N>.xml
#   ...-works-<N>.xml.sha256   (sha256sum format)
#   .../slices/dblp.dtd        (the committed DTD, so the DOCTYPE resolves locally; the
#                               pipeline script uploads datasets/samples/dblp/dblp.dtd itself)
# Idempotent: a rerun with the same input and N rewrites identical bytes.
#
# Memory: streaming; the process is limited to 1 GiB of virtual memory (ulimit -v).
#
# Usage:
#   bash datasets/scripts/slice-dblp.sh --works N [--input PATH] [--snapshot YYYY-MM-DD]
#                                       [--out-dir DIR] [--dtd PATH]
#   --works N      number of records (1..1000000); the pipeline uses 10000 and 50000
#   --input PATH   DBLP .xml.gz, prefix of one, or .xml (default: the cached prefix)
#   --snapshot D   release date (default 2026-11-01, the pinned release)
#   --out-dir DIR  default datasets/downloads/dblp/release-<snapshot>/slices
#   --dtd PATH     default datasets/samples/dblp/dblp.dtd (SHA-256 checked against the manifest)
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/common.sh"

# SHA-256 of datasets/samples/dblp/dblp.dtd as recorded in the manifest (dblp-2023-06-28.dtd).
readonly DTD_SHA256="03ec35cb34a4227572a0e89da407b06b6e44a6cc23e19cabc3b49b702a5f897d"

WORKS=""
SNAPSHOT="2026-11-01"
INPUT=""
OUT_DIR=""
DTD="${SAMPLES_DIR}/dblp/dblp.dtd"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --works) WORKS="${2:?--works needs a value}"; shift 2 ;;
    --input) INPUT="${2:?--input needs a path}"; shift 2 ;;
    --snapshot) SNAPSHOT="${2:?--snapshot needs a date}"; shift 2 ;;
    --out-dir) OUT_DIR="${2:?--out-dir needs a directory}"; shift 2 ;;
    --dtd) DTD="${2:?--dtd needs a path}"; shift 2 ;;
    -h|--help) sed -n '2,34p' "$0"; exit 0 ;;
    *) die "unknown argument: $1" ;;
  esac
done

require_tool python3 sha256sum
is_positive_int "$WORKS" || die "--works must be a positive integer"
(( WORKS <= 1000000 )) || die "--works above 1000000 is not a bounded slice"
[[ "$SNAPSHOT" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}$ ]] || die "--snapshot must be YYYY-MM-DD"

INPUT="${INPUT:-${DOWNLOADS_DIR}/dblp/release-${SNAPSHOT}/dblp-${SNAPSHOT}.xml.gz.prefix-16777216}"
OUT_DIR="${OUT_DIR:-${DOWNLOADS_DIR}/dblp/release-${SNAPSHOT}/slices}"
[[ -f "$INPUT" ]] || die "input not found: ${INPUT} (cache the release prefix with: bash datasets/scripts/fetch-dblp-sample.sh)"
case "$(basename "$INPUT")" in
  "dblp-${SNAPSHOT}."*) ;;
  *) die "input $(basename "$INPUT") is not named for release ${SNAPSHOT} (dblp-${SNAPSHOT}.*); refusing to mislabel the slice" ;;
esac
[[ -f "$DTD" ]] || die "DTD not found: ${DTD}"
got="$(sha256sum "$DTD" | awk '{print $1}')"
[[ "$got" == "$DTD_SHA256" ]] || die "DTD ${DTD} has SHA-256 ${got}, expected ${DTD_SHA256} (dblp-2023-06-28.dtd)"

assert_allowed_out_dir "$OUT_DIR"
OUT_DIR="$(cd "$OUT_DIR" && pwd)"
name="dblp-${SNAPSHOT}-works-${WORKS}.xml"
out="${OUT_DIR}/${name}"

# The DTD beside the slice, so its DOCTYPE (SYSTEM "dblp.dtd") resolves; idempotent.
if [[ "$(cd "$(dirname "$DTD")" && pwd)/$(basename "$DTD")" != "${OUT_DIR}/dblp.dtd" ]]; then
  cp "$DTD" "${OUT_DIR}/dblp.dtd.tmp.$$"
  mv "${OUT_DIR}/dblp.dtd.tmp.$$" "${OUT_DIR}/dblp.dtd"
fi

log "slicing the first ${WORKS} records of ${INPUT} into ${out}"
(
  ulimit -v 1048576
  python3 -I "${LIB_DIR}/dblp_slice.py" slice "$INPUT" "$out" --works "$WORKS" --dtd "$DTD"
)
(cd "$OUT_DIR" && sha256sum "$name" > "${name}.sha256.tmp.$$" && mv "${name}.sha256.tmp.$$" "${name}.sha256")
log "record starts by grep -c: $(grep -c -E '^<(article|inproceedings|incollection|book|phdthesis|mastersthesis)[[:space:]>]' "$out")"
list_outputs "$OUT_DIR"
