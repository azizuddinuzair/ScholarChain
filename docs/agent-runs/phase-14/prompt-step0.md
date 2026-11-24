# Phase 14 step 0 work order: bounded DBLP slices for the EMR runs

Human architect: Uzair Azizuddin. Date: 2026-11-23. Source: Phase 13 gate, decision 2 (run-bounded-pipeline.sh
expects DBLP slice files for --works 10000 and 50000 that do not exist). Cost: $0, local only.
Mode: LIGHTWEIGHT. Command forms and report rules: as in docs/agent-runs/phase-12/prompt.md (no aws CLI, no docker,
no scripts other than bash scripts/check.sh; anything else is NOT RUN for the human). Never run sbt clean.

## Orchestrator procedure
Step 1 dataset-engineer, then step 2 code-reviewer, one at a time; paste this work order (and the step 1 report into
step 2). Write docs/agent-runs/phase-14/agent-report.md (step 1 verbatim) and review-report.md (step 2 verbatim) with
the Write tool in every case, then stop. BLOCKED-ON another owner: route it, rerun in a fresh context; human: stop.

## Step 1: dataset-engineer
Territory: your paths in docs/agents.md section 3 (never scripts/** or infra/**). Read scripts/run-bounded-pipeline.sh
for the exact slice file names, locations and format it expects, and the dataset manifest for the DBLP snapshot.
1. A deterministic, streaming slice tool: the first N publication records, in file order, of the record types the
   Hadoop reader accepts, from the pinned DBLP snapshot; well-formed XML keeping the header and DOCTYPE; whatever the
   Hadoop reader needs for entities (for example the DTD next to the slice) provided the same way the local runs do.
   Bounded memory (streaming, at most 1 GB heap).
2. Produce the two slices the script expects (N = 10000 and 50000) in its expected location (gitignored data paths),
   and record each in the dataset manifest: selection rule, record count by type, byte size, SHA-256.
3. Tests on a small fixture: exact N, well-formedness, deterministic output (same bytes twice).
4. If the script's expectations cannot be met without changing the script, return BLOCKED-ON infra-engineer with the
   exact change.
Validation: sbt check after the last code edit (observed tail); record counts checked with grep -c on the outputs.
Report the exact `AWS_PROFILE=dryrun-noop bash scripts/run-bounded-pipeline.sh --dry-run --works 10000` line for the
human to replay (do not run it).

## Step 2: code-reviewer (one round, read-only)
Determinism, exact counts, well-formed output, bounded memory, the manifest entries, the files the script expects.
APPROVE or REQUEST_CHANGES with severity, file:line, failing input and owner.
