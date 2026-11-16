# Phase 5 human gate

Human architect and ratifier: Uzair Azizuddin.
Phase 5 runs in three sessions: A (amendment 6), B (the entity-resolution subsystem and review
queue), and C (gold-set evaluation), after the human labels at least 200 pairs. The phase
decision and commit.txt follow Session C.

## Session A: amendment 6 (2026-11-15)

Owning agent: factory-engineer. Reviewer: code-reviewer (read-only).
Permission mode: the initial run's mode indicator showed auto mode. The human observed that
Claude Code still asked before each constitutional edit, and approved each one. Repairs 01 and
02 ran in default mode, in fresh sessions.

### Reviewed
- prompt.md (Session A), repair-01.md, and repair-02.md, with their human rulings.
- agent-report.md: Session A, repair 01 step 1, and repair 02 step 1.
- review-report.md: Session A (REQUEST_CHANGES: M1, M2, m1-m6), repair 01 (REQUEST_CHANGES: F1,
  F2, F3, Q1-Q3), and repair 02 (APPROVE, with addendum).
- The complete diff of CLAUDE.md, docs/agents.md, and the build-engineer, domain-engineer, and
  entity-resolution-engineer role files, plus .claude/hooks/test-hooks.sh (the 5 Session A lines
  only). settings.json and guard-dangerous.sh are unchanged.

### What amendment 6 does
- A new application project, entityResolutionLlm (modules/entity-resolution-llm), owned by
  entity-resolution-engineer. It depends on core and entityResolution only, and nothing depends
  on it, except tests with test->compile scope.
- It holds the ER batch runner, the LLM adjudication adapters (network client plus port
  implementation), the cache store, and the gold-set evaluation harness under src/test.
- Pure parts (prompt rendering, strict JSON schema, parsing and validation, abstention, cache
  key, and the port) stay in entityResolution. hadoop never reaches an LLM client.
- Network: loopback only, for both the configured host and every resolved address; no
  redirects; no proxy. This holds from Phase 5 until a ratified amendment changes it.
- LLM output may only accept, reject, or abstain on a given pair. Identifiers must belong to the
  pair, and field names must be present in the input.
- Gold-label rule, stated once in CLAUDE.md "Engineering laws": label rows are test-code-only.
  Aggregate parameters chosen on the dev split may enter the policy, but only with a tuning
  record (entity-resolution-engineer writes it, and domain-engineer copies the values into
  config with a policy-version bump). The test split is used once; no further tuning after that.
- Decision 23 records all of this. The carried hadoop -> entityResolution risk is updated.
- Four more KNOWN-GAP hook tests (MA-1 to MA-3, mi-1): 304 -> 308 tests.

### Dispositions carried into the Session B work orders
- M1 (repair 02 review, domain-engineer): the scoring-policy version, thresholds, and band limits
  become file-only; the loader rejects SCHOLARCHAIN_ER_* overrides; ConfigLoaderSuite.scala:84
  is rewritten to assert the rejection.
- Q-a: the client checks the served model's digest against the pinned digest before any call,
  and refuses on mismatch.
- Q-b: an aggregate parameter is a value that does not identify or encode any single labelled
  pair (thresholds, band limits, weights).
- Q-c: the harness writes a test-split use record (timestamp, commit, policy version) and
  refuses a second use.
- Q-d: copying tuned values from a tuning record is data entry, not policy design. Wording to be
  tidied at the next amendment.
- Q-e: the adjudication response schema has no free-text fields (decision, cited field names, an
  enumerated reason code, and confidence only).

### Process notes
- Repair 01 step 1 BLOCKED-ON human: the work order's .claude/hooks/ check was wrong, because
  Session A legitimately changed test-hooks.sh. It was corrected during the run.
- The orchestrator twice referenced a diff instead of pasting it (protocol section 1). Both times
  it pasted the full diff afterwards, and the reviewer confirmed it.
- factory-engineer hit one hook over-block (`env` in a grep pattern) and fell back to the Read
  tool on a non-secret file, as the guard rule permits.

### Session A decision
ACCEPTED. Amendment 6 is ratified and takes effect after the session restart that follows its
commit.
