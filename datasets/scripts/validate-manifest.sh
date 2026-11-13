#!/usr/bin/env bash
# Validate datasets/dataset-manifest.yaml and every file under datasets/samples/.
# Owner: dataset-engineer. Offline: makes no network calls and writes no files.
#
# Usage: bash datasets/scripts/validate-manifest.sh [MANIFEST]
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/common.sh"

require_tool python3
MANIFEST="${1:-${DATASETS_DIR}/dataset-manifest.yaml}"
[[ -f "$MANIFEST" ]] || die "manifest not found: ${MANIFEST}"
REPO_ROOT="$(cd "${DATASETS_DIR}/.." && pwd)"

for s in "${SCRIPTS_DIR}"/*.sh; do
  bash -n "$s" || die "bash syntax error in ${s}"
done

python3 -I "${LIB_DIR}/validate_manifest.py" "$REPO_ROOT" "$MANIFEST"
