# Phase 4 repair 03 (Session B, step 3 BLOCKED-ON domain-engineer)

## Trigger
Session B step 3: hadoop-engineer returned BLOCKED-ON domain-engineer. The core contracts assume
resolved researchers (Phase 5), but Phase 4 produces only unresolved author mentions. Gaps, with
file and line evidence in agent-report.md "Session B step 3": CoauthorPairCandidate (no author
position; Validators.scala:433-435 requires researcher IDs), AuthorshipRecord (requires
researcherId and matchConfidence), PublicationTeam (sorted researcher IDs, not ordered mentions),
MatchCandidate (RESEARCHER target must be a researcher ID), no source author-profile record, and
no reject-record schema. hadoop-engineer rejected fake per-mention researcher IDs and GraphEdge
overloading.

## Human rulings (2026-11-14)
1. Routing to domain-engineer is authorized: step 3d. Add new mention-level contracts alongside
   the researcher-level records; do not change the existing researcher-level records.
2. RejectRecord lives in core, with its own schema version.
3. Abstract text: a core work-text record written to a separate local output, with text, text
   hash, source, and a license or reuse flag. The RAG text-source choice stays deferred to
   Phase 7/8.
4. Flaky locale test: build-engineer turns off parallel test execution for core and
   entityResolution (step 3e). Locale-mutating tests must not run concurrently.
5. Sequence: 3d domain-engineer, then 3e build-engineer, then 3f hadoop-engineer rerun in a fresh
   context. The step 3 pre-authorized build handoff (3a to 3c) stays available once, renumbered
   3g to 3i if used after 3f.

## Rerun evidence
(Appended by the human after the run.)

## Rerun evidence (appended 2026-11-15)
Step 3d domain-engineer: COMPLETE (mention-level contracts, RejectRecord, WorkText).
Step 3e build-engineer: COMPLETE (parallelExecution false; later forked in repair 04 step 3).
Step 3f hadoop-engineer: COMPLETE (J01-J09; local pipeline; determinism shown). Session B steps
4-6 followed; the step 6 review returned REQUEST_CHANGES, which repair-04.md addresses.
