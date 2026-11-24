#!/usr/bin/env bash
# Run the DBLP slice tool tests (datasets/scripts/tests/test_dblp_slice.py) on the synthetic
# fixture. Owner: dataset-engineer. Offline: no network call; writes only to a temporary
# directory that the tests create and remove.
#
# Usage: bash datasets/scripts/test-dblp-slice.sh
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/common.sh"

require_tool python3
python3 -I -B "${SCRIPTS_DIR}/tests/test_dblp_slice.py"
