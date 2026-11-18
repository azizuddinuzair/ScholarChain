# Phase 7 repair 01

Human architect: Uzair Azizuddin. Date: 2026-11-17.
Source: step 1 report (BLOCKED-ON entity-resolution-engineer and human). Lightweight mode.

## Human rulings

H1. Memory floor, replacing work-order procedure item 3 for the rest of Phase 7.
- For `sbt check` and other test runs: stop the process only if available memory PLUS free swap falls below
  1 GiB. A short dip below 1 GiB available while swap absorbs it is acceptable. Reason: WSL is now capped at
  8 GB with 8 GB swap, so Windows keeps about 7 GB (the protection that matters after the Phase 6 host
  crash). Full sbt checks run several forked test JVMs at once.
- For Spark real-data runs (the step 2 export): keep the floor of 1 GiB available.
- Agents record `free -h` including the Swap line at each bounded wait.

H2. config-v5 strictness is kept: the retired variables SCHOLARCHAIN_DYNAMODB_METRICS_TABLE and
SCHOLARCHAIN_DYNAMODB_EVIDENCE_TABLE stay rejected, and the new format checks stay.
entity-resolution-engineer updates the env map in
modules/entity-resolution/src/test/scala/scholarchain/entityresolution/scoring/ScoringPolicySuite.scala
(about lines 81-95): remove the retired variables and the placeholder values that fail the format checks,
keeping only what config-v5 requires (SCHOLARCHAIN_ENVIRONMENT and the three model IDs) or values that pass
the checks. Test code only; no production change.

H3. Step 2 export: in every Neptune CSV string property, replace each CR and LF with a single space before
writing (Neptune's handling of multi-line quoted fields is unverified). Count the affected values and report
the count; the step 2 tests expect replaced values instead of embedded newlines. Commas, double quotes and
non-ASCII stay as they are (RFC 4180 quoting).

H4. Step 2 takes the graph run ID from the accepted run's graph-run-manifest.json and never recomputes it
from the current config (config-v5 changes the config hash).

## Repair steps

R-1 entity-resolution-engineer: H2, then a full `sbt check` under H1. This check also stands as step 1's
final sbt check.
Then resume the work order at step 2. H1, H3 and H4 are pasted into every later step prompt along with the
work order.

The orchestrator appends the R-1 report to agent-report.md under "Repair 01", and continues adding the
later step reports in order.
