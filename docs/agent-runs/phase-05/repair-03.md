# Phase 5 repair 03 (Session B, step 3 BLOCKED-ON test-engineer)

## Trigger
Step 2 (domain-engineer) moved MatchCandidate to match-candidate-v4 and returned BLOCKED-ON
hadoop-engineer (planned pairing). Step 3 (hadoop-engineer) adapted hadoop, fixed H1-H5, Q1, and
Q4 with mutation proofs, regenerated the outputs as attempt 5 (counters match Phase 4), and
returned BLOCKED-ON test-engineer. sbt check had 1 failure: tests/adversarial/.../
RepeatedRunsSuite.scala:159,161 hardcode match-candidate-v3 output directories (59/60 passed).
The orchestrator's Stop hook then blocked the main session 9 times while it waited for this
ruling, and Claude Code overrode it. Cause: verify-tests-ran.sh does not honour stop_hook_active.

## Human rulings (2026-11-15)
1. Step 3a, test-engineer: derive the expected directories from the production constants
   (OutputNames.Candidates, SchemaVersions), not literals. Sweep tests/** for any other hardcoded
   schema-version or output-path literal and replace it the same way. Apply the suggested
   AdversarialSupport.readDblp setting (Settings.DblpMaxRecordBytes). Its green sbt check
   supersedes steps 2 and 3.
2. Step 3b, domain-engineer: add featureSetVersion to MatchDecision (schema bump, fixture, and
   old-version rejection test), and remove models.adjudicationModel; the single source is
   entityResolution.llm.model, along with its variable and tests. If that breaks other modules,
   return BLOCKED-ON with the owner.
3. Step 2's PROVISIONAL defaults (seed 441, timeout 120000 ms, 64 tokens per field) are accepted.
4. Attempt 5 ran before the tree was green. Accepted: the only failure was a tests-project path
   literal.
5. Orchestrator incident (minor): it labelled a condensed step 1 report as verbatim.
6. Queued for the next factory-engineer amendment: verify-tests-ran.sh honours stop_hook_active,
   so a main session waiting on a human ruling with a red tree is not looped. Also queued: Q-d
   wording (Session A).

## Rerun evidence
(Appended by the human after the run.)
