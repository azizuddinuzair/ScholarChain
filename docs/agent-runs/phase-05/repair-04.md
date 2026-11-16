# Phase 5 repair 04 (Session B, step 5 BLOCKED-ON domain-engineer)

## Trigger
After repair 03, step 3a (test-engineer) and step 3b (domain-engineer: match-decision-v3; removed
models.adjudicationModel) completed, and step 4 (entity-resolution-engineer) completed:
er-v1, mf-v3, adjudicate-v1. Green sbt check: hadoop 95, core 174, entityResolution 173,
tests 60. Step 5 returned BLOCKED-ON domain-engineer without writing code. MatchDecision cannot
record a researcher decision between two mentions or source author profiles:
Validators.matchEndpoints (Validators.scala:403-409) requires a researcher-ID target, and
MatchDecision has no sourceKind or targetKind. Step 5 rejected a private decision format and
invented researcher IDs.

## Human rulings (2026-11-15)
1. Step 5a, domain-engineer: match-decision-v4, with sourceKind and targetKind validated exactly
   like MatchCandidate's; matchPath as an enum field (EXACT_ID, DETERMINISTIC_BIBLIOGRAPHIC,
   PROBABILISTIC, LLM_ADJUDICATED), replacing the MATCH_PATH: entry in rulesFired; a new frozen
   fixture and an old-version rejection test.
2. Pre-authorized pairing: if 5a breaks entityResolution (MatchDecisions.toRecord), domain-engineer
   returns BLOCKED-ON entity-resolution-engineer. The step 5 rerun first adapts toRecord in its
   own module, then completes step 5, and its green sbt check supersedes 5a's. If 5a breaks any
   other module, stop.
3. The orchestrator's factual notes in the step 4 and 5 prompts are accepted; they changed no
   rule.
4. Lesson for later phases: each phase's work order opens with a domain-engineer contract check
   that confirms core can represent every record the phase will produce, before implementation.

## Rerun evidence
(Appended by the human after the run.)
