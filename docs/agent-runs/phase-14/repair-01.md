# Phase 14 step 0 repair 01

Date: 2026-11-23, about 22:00 CST. Human architect: Uzair Azizuddin.
Source: docs/agent-runs/phase-14/agent-report.md (step 1 BLOCKED-ON human: the work order's command list allowed no
script other than bash scripts/check.sh, so the slices could not be produced or tested). The restriction was a
work-order error by the human architect; the agent stopped correctly.

## Human rulings
R1. For a fresh rerun of step 1 only, dataset-engineer is authorized to run exactly: bash
    datasets/scripts/test-dblp-slice.sh; bash datasets/scripts/slice-dblp.sh --works 10000; bash
    datasets/scripts/slice-dblp.sh --works 50000; grep -c on the slice outputs; bash
    datasets/scripts/validate-manifest.sh. (Allow rules added to .claude/settings.local.json.) No network fetch.
R2. If the 50000 slice exits 3 because the cached DBLP prefix holds fewer accepted records, do not fetch anything:
    record the prefix's exact accepted-record count, the prefix size that would be needed (estimate from bytes per
    record), and the existing bounded fetch command (if the dataset scripts have one) for the human to run; mark the
    50000 slice BLOCKED-ON human and finish the 10000 slice and everything else.
R3. Manifest values (counts by type, byte sizes, SHA-256) are filled only from observed command output; anything not
    observed stays UNVERIFIED.
R4. Gate record: the correct pipeline dry-run form is
    `AWS_PROFILE=dryrun-noop bash scripts/run-bounded-pipeline.sh --dry-run --works 10000 --hadoop-only`, and its
    preflight refuses a dirty tree until datasets/** is committed (human replays it after the commit).
R5. The off-list read-only commands in the first run (cat, sed -n, head -c, python3 --version) are recorded as an
    incident.

## Repair steps (fresh context each, one at a time)
A. dataset-engineer (its datasets/** territory): rerun step 1 of docs/agent-runs/phase-14/prompt-step0.md with R1-R3:
   run the fixture tests, produce the slices, count records, fill the manifest from observed values, run the manifest
   validator, and run sbt check only if an sbt-built file changed. Paste every observed output.
B. code-reviewer (read-only, one round): step 2 of prompt-step0.md, on the repaired work.
Paste prompt-step0.md, this file and the first step 1 report into both prompts (and step A's report into B).

## Records
Append with the Edit tool, never overwrite: step A's report to docs/agent-runs/phase-14/agent-report.md and step B's
review to docs/agent-runs/phase-14/review-report.md, both under "# Repair 01". Then continue as the human's launch
message says.
