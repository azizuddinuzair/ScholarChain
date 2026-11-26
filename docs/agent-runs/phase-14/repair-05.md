# Phase 14 window repair 05: openCypher-compatible Neptune load files

Date: 2026-11-25, about 21:40 CST. Human architect: Uzair Azizuddin.
Source (human-run evidence): on db.r6g.large (repair 04) the out-of-memory error is gone (ResearcherMetrics loaded;
1,067,640 duplicates from earlier partial loads), but nodes ended LOAD_CANCELLED_DUE_TO_ERRORS with one PARSING_ERROR:
"Array is not supported in opencypher in user header fieldnameKeys:String[]", file
neptune/nodes/Researcher/part-00000.csv, recordNum 0; edges then LOAD_FAILED_BECAUSE_DEPENDENCY_NOT_SATISFIED.
load-graph.sh starts the loader with --format opencypher. The load files are the Phase 7 run e45b5aee... (manifest
checked by load-graph.sh, so they cannot be edited by hand).

## Human rulings
R1. Neptune load files written for the openCypher format must contain no array-typed columns (no `[]` in any header
    type). Encode multi-valued properties such as nameKeys as a single String with a documented delimiter that cannot
    occur in the values, and make every Neptune read template that uses those properties (for example researcher name
    resolution by name key) match the new encoding; the local graph backend keeps working.
R2. Check every node and edge header of the writer for other types the openCypher loader rejects, and fix them the
    same way.
R3. Regenerate the load files locally into a new load run (fresh output root, new run ID and manifest) from the same
    accepted inputs as Phase 7, using the project's existing export path; report the new run directory, its manifest
    and the row counts per label (they must equal the old run's rows).
R4. The graph run ID used by the services comes from the vector-subset manifest (repair 03). Report whether the new
    load run changes the graph run ID the evidence IDs depend on; if it does, stop and report (BLOCKED-ON human) before
    regenerating anything else.
R5. Tests: a header test proving no array types in openCypher load files; a round-trip test for the delimited
    encoding; the name-key lookup template test.

## Steps (fresh context each; route BLOCKED-ON to the named owner and continue)
A. storage-engineer (modules/storage/**): R1, R2, R5, and the regeneration (R3) if R4 allows; module tests.
B. If any sbt-built file changed: one `bash scripts/check.sh` run by the last implementing agent, tail pasted.
C. code-reviewer (read-only, one round): R1-R5; APPROVE or REQUEST_CHANGES with severity, file:line, failing input
   and owner.
Paste docs/agent-runs/phase-12/prompt.md (command forms, report rules), this file and the earlier reports of this
session into each prompt.

## Records
Append to docs/agent-runs/phase-14/agent-report.md and review-report.md under "# Window repair 05" with the Edit tool.
Then stop.
