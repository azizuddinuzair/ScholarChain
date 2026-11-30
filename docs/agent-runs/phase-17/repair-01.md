# Phase 17 repair record 01 (human-written, 2026-11-29 23:35 CST)

Applies to docs/agent-runs/phase-17/prompt.md (all rules carry over). Review: review-report.md (REQUEST_CHANGES).
Unattended. Orchestrator: append this repair's step reports to agent-report.md and the re-review to review-report.md
(append, never overwrite), then stop.

## Rulings (recorded in the gates; no repair)
Phase 16 m2 (retry after a hook block, nothing written) and m4 (gold-label file read outside test code; results
stand, no policy changed afterwards) are recorded incidents. Error analysis on the test split after its single
reported use is not a second use (no tuning followed); both go under threats to validity.

## R1 documentation-engineer (M1): write docs/report.md and reports/final-report.md
The 25-section text is in docs/agent-runs/phase-17/agent-report.md (Step 1). The earlier single Write of about 40 KB was
refused by the tool. Write the file in parts: create docs/report.md with sections 1-8, then append sections 9-16 and
17-25 with further edits; then create reports/final-report.md the same way (identical content). Apply R2 and R3 to the
text while writing. Add to threats to validity: the Phase 16 m4 gold-label read and the test-split error analysis
rulings above. Verify both files contain all 25 section headings (grep -c '^## ' or equivalent) and paste the count.

## R2 documentation-engineer (M2): P11-F3
Describe P11-F3 everywhere it appears (report, threat model, README limitations, testing matrix if mentioned) as an
OPEN MAJOR defect, with what it is, its impact and why it was not fixed, from the Phase 11 records. No softening.

## R3 documentation-engineer (M3 and minors)
docs/demo-script.md and any other doc: the fresh-clone verification is PLANNED for 2026-11-30 (the human will update
it after running it); remove any claim that it was done. Replace real bucket names, account fragments and ALB host
names in README.md and docs/** with placeholders (e.g. scholarchain-<env>-<suffix>). Fix the other minors listed in
review-report.md if each is a text-only change; list any left as known limitations. Rerun the relative link check.

## Re-review: code-reviewer (one round, limited)
R1-R3 only: both report files exist with 25 sections and match each other; P11-F3 stated as an open major; no claim
of a done fresh-clone check; no real bucket, account or host names in README.md or docs/**; links resolve.
APPROVE or REQUEST_CHANGES (majors only).
