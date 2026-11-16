# Phase 5 repair 05 (Session B, step 6 defects D1, D2)

## Trigger
Step 5a (match-decision-v4, with sourceKind, targetKind, and matchPath) and the step 5 rerun
completed: 4,988,001 decisions, 0 LLM calls, a 300-row review queue (seed 20261115), and the
smoke test passed. Step 6 (test-engineer) added 57 adversarial tests. Two exposed defects, kept
as .fail; sbt check is green.
- D1: an identical common name plus the same year plus the same author position scores 0.934,
  above the 0.93 accept threshold, with no shared coauthor, venue, affiliation, or identifier.
  year_gap is counted as corroboration (ScoringPolicy.scala, researcherV1).
- D2: ReviewFiles.scala:30 in entityResolutionLlm src/main names the hidden mapping file
  review-queue-system-decisions.csv, which the step 6 leakage scan forbids.

## Human rulings (2026-11-16)
1. D1 is a defect. Year proximity is a compatibility feature (it may lower a score), never
   corroboration. The name-only cap applies unless a real corroborator is present: a shared
   coauthor, a shared venue together with an affiliation, or a matching identifier.
   entity-resolution-engineer fixes it, bumps a scoring-rules version constant that every
   MatchDecision records alongside policyVersion, reruns the decision runner, and regenerates
   the review queue with the same seed. The config policyVersion changes in Session C, when
   tuned values are copied in.
2. D2: the producer is exempt. Exactly one src/main file (the writer) may name the mapping file,
   and no src/main code may read it. gold-labels and split files stay forbidden in every src/main.
   test-engineer narrows the scan accordingly.
3. Sequence: step 6a (entity-resolution-engineer) fixes D1 and returns BLOCKED-ON test-engineer
   once the D1 .fail test passes. Step 6b (test-engineer) converts the D1 test, narrows the D2
   scan, and converts the D2 test; its green check supersedes 6a's. Then step 7.
4. The labelling guide's rule that a preprint and its published version are SAME is confirmed.
5. The orchestrator's notes, and the condensed report labelled verbatim, are recorded (minor).

## Rerun evidence
(Appended by the human after the run.)
