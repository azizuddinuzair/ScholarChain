# Phase 17 human gate: documentation, final review, release

Work order prompt.md; reports agent-report.md and review-report.md (initial REQUEST_CHANGES; repairs 01-03; final
APPROVE). Run unattended 2026-11-29 about 23:00 to 2026-11-30 00:00.
Delivered (documentation-engineer): README.md (deliverable index, replay section, commands, deviations, limitations),
docs/architecture.md, docs/data-lineage.md, docs/runbook.md, docs/demo-script.md, docs/testing-matrix.md,
docs/threat-model.md, docs/autograder-response.md and the 25-section report text. sbt check passed (937 s, 0 failed);
hook tests 392/392.
Repairs: 01 fixed M2 (P11-F3 now stated as an OPEN MAJOR defect everywhere) and M3 (fresh-clone check stated as
planned, not done), replaced real resource names with placeholders. R1 (write the report) failed twice: Claude Code
refuses report-file writes by subagents ("Subagents should return findings as text, not write report files").
Repair 02: HUMAN-AUTHORIZED ONE-TIME OWNERSHIP EXCEPTION: the orchestrator wrote docs/report.md and
reports/final-report.md verbatim from documentation-engineer's archived text plus only the listed edits (review
APPROVE: identical files, 25 sections). Repair 03: README and autograder response point to the report; section 5
wording aligned with section 21 under the same exception; documentation-engineer also corrected demo-script line 40
(a stale "report missing" line), accepted.
Known limitations: relative links in reports/final-report.md resolve only from docs/; the reviewer's remaining minors as
listed in review-report.md.
Process: condensed prior reports passed to the reviewer twice (deviation, full texts archived).
Autograder: V1 1.0.8 baseline 36 pass / 4 fail (P01, E06 fixed since; E02, E03 explained in docs/autograder-response.md;
W01 fixed by this phase); V2 dataset 8/8, Hadoop 10 met 2 partial, Spark 11/11; V3 factory 10/10.
Repository made public and the link submitted in Teams on 2026-11-29. Incident: the account ID found in a committed
plan output was masked (see phase-12 gate).
Pending at the time of writing: fresh-clone verification and the video link (addendum below).
Decision: ACCEPTED. Accepted commit: see commit.txt (last phase-17 agent commit).
Uzair Azizuddin, 2026-11-30.

## Addendum (2026-11-30 01:55 CST, human-written)
Fresh-clone verification: PASS. git clone of the public repository at 7abc4c1, then `bash scripts/check.sh`:
RESULT: PASS, sbt check 1098 s with 0 failures in every module (docs/agent-runs/phase-17/fresh-clone-check.txt). A first
attempt crashed because the clone folder was deleted and re-cloned while it ran (human error); the second run is the
recorded one. Group 7 outputs were produced by the human running experiment-engineer's repro_check.py (committed
c254408). Human text edits to documentation-engineer files, recorded here: README.md limitation 8,
docs/evaluation.md pending list and docs/demo-script.md row 17 now state the fresh-clone check as done with PASS.
V1 1.0.8 rerun: only E02 and E03 fail (explained in docs/autograder-response.md); secret checks clean.
Remaining: the demonstration video link in submission-links.md (2026-11-30 morning).
