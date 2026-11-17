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



---

## Session B: entity-resolution subsystem and review queue

Session A (amendment 6) is ratified and committed, and Claude Code has been restarted (post-restart: `test-hooks.sh` 308/0/308; validator PASS).

Human decisions and pins for Session B:
1. **Ollama model, pinned.**
   - Model: `qwen2.5:3b`.
   - Digest: `357c53fb659c5076de1d65ccb0b397446227b71a42be9d1603d46168015c9e4b`.
   - Q4_K_M, 3.1B parameters, served at `http://127.0.0.1:11434`.
   - Before any adjudication call, the client verifies the served digest (`/api/tags`) and refuses on mismatch (Session A Q-a).
2. **Session B makes no bulk LLM calls.** Only a client smoke test of at most 3 live calls. Real adjudication of the gold pairs runs in Session C.
3. **Inputs.** Entity resolution runs on the Phase 4 local pipeline outputs, regenerated in step 3 as attempt 5: J04 exact-identifier pairs, J06 candidates, J01/J02 records, and source profiles.
4. **Adjudication cache.** Committed under `evaluation/entity-resolution/adjudication-cache/`, keyed by input hash, prompt version, model digest, and policy version. It never contains gold-label material.
5. **Review queue.** About 300 stratified rows (researcher and work pairs; every match path; every score band, with emphasis near the thresholds). Each row is traceable to source records. The system's decision, score, and features are hidden from the human labeller.
6. **Aggregate parameter** (Session A Q-b): a value that does not identify or encode any single labelled pair, such as thresholds, band limits, or weights.

### Orchestrator instructions

You are the orchestrator for Phase 5, Session B. Do not perform specialist work inline. Follow the orchestrator protocol in `docs/agents.md` section 1 and the guard and edit rules in `CLAUDE.md`. Paste each work order, the human decisions above, and every cited report or finding **in full**.

Run steps 1 to 7 in order, each to completion before the next starts. Append each report verbatim with the Edit or Write tool:
- steps 1 to 6 go to `docs/agent-runs/phase-05/agent-report.md`, under `Session B step N: <agent> final report, <date>`;
- step 7 goes to `docs/agent-runs/phase-05/review-report.md`, under `Session B: code-reviewer final report, <date>`.

**Pre-authorized pairings:**
- **Step 2 then step 3.** If domain-engineer returns `BLOCKED-ON hadoop-engineer` because its contract change breaks `modules/hadoop` compilation or tests, continue to step 3. Step 3's passing `sbt check` supersedes step 2's. Record this in step 3's report header.
- **Step 4.** If entity-resolution-engineer returns `BLOCKED-ON hadoop-engineer` because a change it cannot avoid breaks hadoop tests, run hadoop-engineer once (step 4a) to adapt, then rerun step 4 in a fresh context if needed.
- **Any other `BLOCKED-ON`, or `FAILED`:** write the report, then stop and present it.

Every report names the tool used for every file change and every temporary mutation edit (Edit only).

When step 7 finishes, present:
- every STATUS line and the verdict;
- findings by owner;
- the final `sbt check`;
- the decision counts by outcome and match path;
- the review queue's size and strata;
- MANUAL ACTION REQUIRED.

Then stop. You never commit, push, or touch `.claude/.last-test-run`.

---

### STEP 1: BUILD-ENGINEER

Use the build-engineer agent.

1. **Define the project.** Define `entityResolutionLlm` (`modules/entity-resolution-llm`) in `build.sbt`, according to `CLAUDE.md`:
   - it depends on `core` and `entityResolution` only, and nothing depends on it;
   - add it to the aggregate, and to `tests` with `test->compile` scope;
   - test framework MUnit; no new library (the LLM client uses the JDK `java.net.http` HTTP client and uPickle);
   - fork its tests.
2. **Fork the hadoop run** (Phase 4 carried item): `hadoop / Test / run / fork := true`.
3. **Classpath guard.** Confirm `verifyHadoopClasspath` still passes, and that the `hadoop` resolved classpath does not contain `entityResolutionLlm`. Quote the evidence.

Run `sbt check` last and quote it verbatim.

### STEP 2: DOMAIN-ENGINEER

Use the domain-engineer agent. Paste the Phase 4 gate's "Carried to Phase 5" domain items and the Session A dispositions (M1, Q-a, Q-e) in full below. The agent must:

1. **M1: make the scoring policy file-only.** The scoring-policy version, thresholds, and band limits are read only from the versioned config file. Remove their `${?SCHOLARCHAIN_ER_*}` overrides. The loader rejects any such variable if it is set, with an actionable error. Rewrite `ConfigLoaderSuite.scala:84` to assert the rejection.
2. **D2:** integer config keys reject fractional values.
3. **Q2:** `NamespacedId` rejects Unicode whitespace and control characters, like the DOI format.
4. **D1-new:** `MatchCandidate.score` distinguishes a missing feature from a real zero.
5. **Feature-set version field.** Add a dedicated feature-set version field on `MatchCandidate`, so that `Provenance.modelVersion` is free for the LLM model.
   - Bump the schema versions, update the frozen fixtures, and keep the old-version rejection tests.
6. **LLM configuration keys** (PROVISIONAL defaults; validation ranges; tests):
   - **Endpoint URL.** Validation requires a literal loopback host (`127.0.0.1`, `::1`, or `localhost`) and rejects any other host. Resolved-address checks are the client's job.
   - **Model:** model name; pinned digest (defaults from the pins above).
   - **Generation and limits:** `num_ctx` (default 2048); `num_predict` (default 200); temperature (default 0); seed; request timeout; maximum adjudications per run (default 300).
   - **Cache directory:** default `evaluation/entity-resolution/adjudication-cache`.
   - **Prompt token budget per field.**

   None of these keys may be overridden for the scoring policy (item 1).
7. **Hadoop breakage.** If the contract change breaks `modules/hadoop`, return `BLOCKED-ON hadoop-engineer` with the `sbt check` output. Do not edit `modules/hadoop`.

Run `sbt check` last and quote it verbatim.

### STEP 3: HADOOP-ENGINEER

Use the hadoop-engineer agent. Paste the step 2 report and the Phase 4 gate's "Carried to Phase 5" hadoop items (H1 to H5, Q1, Q4) in full below. The agent must:

1. **Adapt to the step 2 contract changes:** MatchCandidate score presence, and the feature-set version field.
2. **Fix the carried items:**
   - **H1:** an unclosed attribute quote must not swallow the following records.
   - **H2:** add a counter for unknown top-level elements.
   - **H3:** `rawHash` over the full record (streamed), not only the first 16 MiB.
   - **H4:** mutation-proof the J03 and J05 reject paths.
   - **H5:** a missing record-limit key fails loudly.
   - **Q1:** a nesting-depth limit, so deep records are rejected rather than crashing.
   - **Q4:** the duplicate-DOI rule keeps the smallest DBLP key among records that have authors.
3. **Prove the fixes.** Each fix gets a test that fails on the old code, proven by a temporary Edit-tool mutation.
4. **Regenerate the pipeline outputs as attempt 5** with the documented `hadoop/Test/runMain` command (now forked). Quote the counters and the output root.

Run `sbt check` last and quote it verbatim.

### STEP 4: ENTITY-RESOLUTION-ENGINEER (entityResolution, pure)

Use the entity-resolution-engineer agent. Paste the course spec's Phase 5 work order, the human decisions above, and the step 2 and 3 reports in full below. Implement in `modules/entity-resolution`; everything here is pure and deterministic.

1. **Exact identifier rules** for DOI, arXiv ID, ORCID, OpenAlex ID, Semantic Scholar ID, and repository URL. Reuse the `core` parsers.
2. **Normalization:** extend it as the spec requires (Unicode, punctuation, whitespace, title markup, initials, name order, DOI prefixes).
3. **Features:** add initials, author order, affiliation compatibility, external IDs, venue compatibility, and source reliability. Citation-neighbourhood evidence is not available in our datasets: document that and do not fake it.
   - Keep every feature function that `modules/hadoop` already calls byte-compatible. Add new functions alongside them.
   - If a change to a hadoop-called function is unavoidable, return `BLOCKED-ON hadoop-engineer`.
4. **A versioned scoring policy:** weights, and score to outcome.
   - Separate accept, reject, and unresolved thresholds come from the file-only config.
   - Conflict detection: disagreeing authoritative identifiers give CONFLICT, never a silent merge.
   - Match paths: EXACT_ID, DETERMINISTIC_BIBLIOGRAPHIC, PROBABILISTIC, LLM_ADJUDICATED.
5. **MatchDecision records** with every field the spec requires: source record ID, candidate target ID, features used, rules fired, model and prompt version when applicable, confidence, decision, reason codes, timestamp, and run ID.
6. **The pure LLM parts:**
   - **Prompt:** `prompts/entity-resolution/adjudicate-v1.md`. A short fixed instruction, plus only the pair's relevant fields, truncated to the per-field token budget.
   - **Strict JSON response schema** with no free-text fields (Session A Q-e): decision ACCEPT, REJECT, or ABSTAIN; the cited field names; an enumerated reason code; and confidence.
   - **Parser and validator:** reject malformed JSON, any identifier not belonging to the pair, and any cited field name not present in the input.
   - **Abstention handling.**
   - **The cache key:** input hash, prompt version, model digest, and policy version.
   - **The adjudication port** (a trait).
7. **MUnit tests** for all of the above, including adversarial LLM responses: an invented identifier, an unknown field name, extra fields, wrong types, and an abstain.

Run `sbt check` last and quote it verbatim. Report:
- the policy version;
- the feature definitions;
- the thresholds;
- the prompt version and size in tokens (estimated);
- the response schema.

### STEP 5: ENTITY-RESOLUTION-ENGINEER (entityResolutionLlm)

Use the entity-resolution-engineer agent. Paste the step 4 report and the human decisions above in full below. Implement in `modules/entity-resolution-llm`:

1. **The Ollama adapter,** implementing the step 4 port with the JDK HTTP client:
   - no redirects and no proxy (system and environment proxies ignored);
   - the configured host, and every address it resolves to, must be loopback;
   - the digest check against the pin before any call;
   - schema-constrained `format`, `num_ctx`, `num_predict`, temperature 0, and the seed;
   - one call at a time;
   - the timeout;
   - the maximum-adjudications cap.
2. **The cache store** under the configured directory. Write every response before using it, and never call the model for a key that is already cached.
3. **The batch decision runner** over the step 3 outputs.
   - It writes ACCEPTED, REJECTED, UNRESOLVED, and CONFLICT outputs (versioned, under `target/`), plus counts by outcome and by match path, separately for researcher pairs and work pairs.
   - In Session B it does not call the LLM. UNRESOLVED stays UNRESOLVED.
4. **Live smoke test:** at most 3 live Ollama calls through the adapter, on synthetic pairs only. Show the digest check passing, the cache files written, and a rerun served from the cache with zero calls.
   - Also show that a wrong pinned digest is refused, and that a non-loopback endpoint is refused.
5. **The review queue,** about 300 rows, in `evaluation/entity-resolution/review-queue.csv`.
   - **Strata:** researcher and work pairs, every match path, and every score band, emphasising the band around the thresholds. Use a fixed random seed, recorded.
   - **Each row:** a stable candidate-pair ID; source record IDs and datasets; and the fields a human needs to judge (names, name variants, titles, years, venues, coauthors, affiliations, identifiers).
   - **Hidden from the labeller:** the system's decision, score, and features. Keep the mapping to them in a separate file that the labelling instructions tell the human not to open.
   - **Also write:**
     - `evaluation/entity-resolution/labeling-guide.md`: labels SAME, DIFFERENT, or UNSURE, with criteria and worked examples. UNSURE rows are excluded from metrics and counted.
     - `evaluation/entity-resolution/gold-labels.template.csv`: the header only (`candidate_pair_id,label,notes`). The human creates `gold-labels.csv` from it; you never write `gold-labels.csv`.
6. **No gold-label material** is read or produced anywhere in this step.

Run `sbt check` last and quote it verbatim. Report:
- decision counts by outcome, match path, and researcher or work;
- the smoke-test evidence;
- the review-queue size and strata table;
- the resolved `hadoop` classpath, showing no LLM client.

### STEP 6: TEST-ENGINEER

Use the test-engineer agent. Paste the step 4 and step 5 reports in full below. Add adversarial tests under `tests/**`:
1. **Conflicting identifiers:** pairs with conflicting authoritative IDs give CONFLICT.
2. **Common names:** the probabilistic path does not auto-accept a common name with no corroborating evidence.
3. **Bad LLM responses** (through the port, with a test double): an invented identifier, an unknown field name, malformed JSON, and a timeout are all rejected. An abstain stays UNRESOLVED.
4. **Endpoint and model safety:** a digest mismatch, a non-loopback host, a hostname that resolves to a non-loopback address, and a redirect response are all refused.
5. **Leakage scan:** a static test that fails if any file under any `src/main` references `gold-labels`, a dev or test split file, or the review-queue mapping file.
6. **T1:** remove the stale DEFECT comments (Phase 4 carried item).

If a case exposes a defect, mark it `.fail` naming the owner, report it, and stop. Run `sbt check` last and quote it verbatim with test counts.

### STEP 7: CODE-REVIEWER

Use the code-reviewer agent. Paste the step 1 to 6 reports (and 4a if it ran) and the human decisions above in full below.

Verify every candidate finding against the actual files before reporting it. Check:
1. **The spec's Phase 5 required behaviour:**
   - all exact-ID rules;
   - normalization;
   - features, with citation evidence documented as unavailable;
   - the versioned policy;
   - separate thresholds;
   - conflict detection that never silently merges;
   - a bounded LLM band;
   - a strict schema with abstain;
   - no identifier invention and no source alteration;
   - a cache keyed as required;
   - all four outputs;
   - the review queue.
2. **Amendment 6:**
   - module boundaries;
   - loopback, no-redirect, and no-proxy enforcement in both config and client;
   - the digest pin;
   - the pure parts stay in `entityResolution`;
   - the hadoop classpath carries no LLM client (the carried risk's Phase 5 evidence).
3. **Gold-label rule:**
   - no `src/main` path touches label material;
   - the review queue hides decisions, scores, and features;
   - the template is header-only;
   - no agent wrote `gold-labels.csv`.
4. **M1:** the scoring policy cannot be overridden at runtime.
5. **The carried items** D2, Q2, D1-new, the feature-set field, H1 to H5, Q1, Q4, T1, and the hadoop fork are each fixed with a test.
6. **Process:**
   - Edit or Write only, with the tools named;
   - no guard workaround;
   - at most 3 live LLM calls, synthetic pairs only;
   - outputs quoted verbatim.

For each finding give severity, file and line, failure input, impact, and owner. Return APPROVE or REQUEST_CHANGES. Do not edit any file.
### Instructor constraints (recorded 2026-11-15; to become a docs/agents.md decision at the next amendment)
- Cumulative budget ceiling $25 for the whole project, including non-AWS APIs (Anthropic, Voyage,
  and others). AWS Budgets alerts at $10, $15, and $20. The final report lists the actual charges
  per provider and the combined total.
- Smaller datasets are allowed: document the selection criteria and actual record counts.
  Experiments run at multiple dataset sizes to show scalability.
- Bedrock may have 0 quota. Approved fallback: Anthropic API (LLM) plus Voyage AI (embeddings),
  keeping a Bedrock switch. Changing the embedding model requires re-embedding and rebuilding
  indexes.
- Phase 12 design: no NAT gateway (gateway endpoints plus public-subnet tasks), the smallest
  Neptune created last, ephemeral EMR with Spot, one 1-2 day AWS window.

## Session B gate (2026-11-16)
Step 7 code-reviewer: APPROVE (no critical or major findings). Final sbt check (step 6b) exit 0:
hadoop 95, entityResolutionLlm 43, entityResolution 183, tests 119, core 188; no .fail left.
Operating mode from here: LIGHTWEIGHT (see project note operating-mode-lightweight).
Rulings:
- m1: carried as a known limitation. Session C uses only the committed config and checks that the
  run-manifest config hash matches.
- m2: carried as a known limitation (the actual smoke run made exactly 3 calls).
- Q1: carried, no fix. It affects 0 pairs today (work PROBABILISTIC ACCEPTED = 0); the labels decide.
- LLM workload: Session C adjudicates only gold-labelled pairs in the 0.65-0.93 band. Production
  is bounded by the per-run cap of 300; the rest stay UNRESOLVED (a documented limitation).
- --replace-review-queue-of: accepted as reviewed.
- Labelling: 200 rows, taken in queue order from row 1 (the order hides strata, so this is unbiased).




# Phase 5, Session C: LLM adjudication evaluation (LIGHTWEIGHT MODE)

Operating mode: LIGHTWEIGHT (human decision, 2026-11-16, deadline pressure). One evaluation pass, no
threshold tuning, one review round. Minor findings are carried as known limitations, not repaired.
Permission mode: accept-edits (never auto). Never run two sbt commands at once.

## Context (human decisions, verbatim)
- Session B accepted: step 7 code-reviewer APPROVE. Checkpoint commits pushed; gold labels frozen in a
  separate commit before this session.
- Gold labels: evaluation/entity-resolution/gold-labels.csv, 200 rows (queue rows 1-200 in order),
  single annotator, fast pass. Columns candidate_pair_id,label,notes. Label values as written:
  match / non_match / unsure (counts: match 89, non_match 70, unsure 41; researcher 62/45/7,
  work 27/25/34). Mapping: match = MATCH, non_match = NON_MATCH, unsure = UNSURE (excluded from
  precision/recall, counted and reported; note the high work UNSURE rate, 34 of 86).
  Do NOT edit gold-labels.csv.
- Session B rulings carried: m1 (config override route) is a known limitation; this session runs only
  against the committed config/local-placeholders.conf and checks the run-manifest config hash matches
  it. m2 is a known limitation. Q1 is carried; the labels decide. LLM workload: adjudicate only
  gold-labelled pairs in the 0.65-0.93 band; production stays bounded by the per-run cap of 300; the
  remaining unresolved pairs are a documented limitation.
- Pins: Ollama qwen2.5:3b, digest 357c53fb659c5076de1d65ccb0b397446227b71a42be9d1603d46168015c9e4b,
  http://127.0.0.1:11434, digest verified before any call. Prompt adjudicate-v1.
- ER run to evaluate: the step 6a run (policy er-v1, rules er-rules-2) that produced the current
  review queue (see review-queue-manifest.json for the run ID). Its decisions are under target/er-decisions/.

## Gold-label rule (constitutional, restated)
Label rows, splits and anything derived from them live in test code and evaluation outputs only.
No src/main file may read gold-labels.csv, split files, or the review mapping file. Evaluation code
goes under a src/test tree (or tests/**) and runs via Test/runMain. The test split is used exactly once.

## STEP 1, entity-resolution-engineer: evaluation
1. Validate gold-labels.csv: header, 200 rows, unique ids, every id in review-queue.csv, values in
   {match, non_match, unsure} (case-insensitive, trimmed). Any failure: BLOCKED-ON human with the bad rows.
2. Prompt consistency: confirm prompts/entity-resolution/adjudicate-v1.md is what the adapter
   actually sends (loaded from the file, or text identical to the embedded copy). If they differ:
   BLOCKED-ON human; do not pick one.
3. Deterministic split: 50/50 dev/test by SHA-256 of candidate_pair_id with seed 20261116, stratified by
   entity_kind. Write the split file under evaluation/entity-resolution/splits/ with its seed and
   method recorded.
4. LLM adjudication: for gold pairs (dev and test) whose system decision is PROBABILISTIC UNRESOLVED and
   LLM-eligible, call the pinned model through the existing adapter. The request contains only the
   records, never labels or notes. Hard cap: 150 live calls for the whole session; stop and report if
   exceeded. Cache under evaluation/entity-resolution/adjudication-cache/ (keyed as already defined).
   Record the call count, time per call, and abstain/invalid counts.
5. Metrics, computed once per split, dev first, then test (once):
   - precision, recall, F1 with MATCH as positive, UNSURE excluded; by entity_kind and by match path;
   - before LLM (UNRESOLVED shown as its own column, not counted as a decision) and after LLM;
   - coverage: share of labelled pairs the system decides (not UNRESOLVED), before and after LLM;
   - LLM: accept/reject/abstain/invalid counts and agreement with labels;
   - confusion matrices; 5-10 representative errors from the dev split, each with its records;
   - Q1 check: any work pair accepted on venue-only corroboration, and its label.
   No threshold or weight tuning. Thresholds stay PROVISIONAL.
6. Write evaluation/entity-resolution/results/phase-05-evaluation.md (numbers, method, label quality
   caveat: single annotator, fast pass, UNSURE rate) and a metrics JSON beside it. Write
   evaluation/entity-resolution/results/test-split-use.md: date, run ID, config hash, the single test
   evaluation, and a statement that no parameter was changed after seeing test results.
7. Run sbt check last; quote the result with test counts. Report contract as usual.

## STEP 2, code-reviewer: one review round
Check: the gold-label rule (no src/main reads gold, splits, or the mapping file); the test split used once
and no tuning; the LLM call count is within the cap and requests carried no label material; the
prompt file matches what was sent; the config hash matches the committed config; the metrics can be
recomputed from the committed cache and labels; the report states the label-quality caveat.
Verdict APPROVE or REQUEST_CHANGES. Only critical or major findings block; minors are carried.

## Stops
BLOCKED-ON or FAILED stops the run and goes to the human. Guard rule and edit rule apply as usual.
## Session C gate and Phase 5 acceptance (2026-11-16)
Session C code-reviewer: APPROVE (no critical or major findings). 23 live LLM calls (cap 150),
prompt file matches what was sent, config hash matches, test split used once, no tuning.
- The pre-session human-gate.md modification is the human's own edit (confirmed by the human).
- Doubtful dev labels reviewed only; labels stay frozen. Known label errors (rows): none listed. Labels were frozen as made; the fast single-annotator pass and the 41 UNSURE rows (work UNSURE 34 of 86) are recorded as label-quality limitations.
- m1 (a fresh clone cannot rerun the evaluation without local target/ data), m2 (test-once guard is
  a flag only), m3 (AdjudicationInputs parity with the Hadoop inputs unverified): accepted as known
  limitations.
- Finding: qwen2.5:3b rejected 16 human-labelled matches; its one accept was correct. Ruling: LLM
  adjudication is evaluated but NOT applied. Downstream phases use the step 6a run (0 LLM calls,
  er-v1 / er-rules-2); UNRESOLVED pairs are never merged. The work-pair LLM path is untested (no
  work pairs reached the band). Reported as a limitation and an evaluated, rejected option.
Phase 5 ACCEPTED.
- Fresh-clone check (2026-11-16 16:07): sbt check [success], 548 s; core 188, entityResolutionLlm 62, entityResolution 183, tests 119, hadoop passed.

## Ratification statement (recorded 2026-11-17 for the acceptance given on 2026-11-16)
I, Uzair Azizuddin, reviewed the Phase 5 work orders, every agent and reviewer report in
Sessions A, B and C and repair rounds 01 to 05, the human rulings, my own gold labels and my
human-run evidence. Owning agents: factory-engineer (Session A, amendment 6),
entity-resolution-engineer (Sessions B and C), with build-engineer, domain-engineer,
hadoop-engineer and test-engineer for their owned files. Reviewer: code-reviewer (read-only).
I ratified amendment 6 (Session A, committed as e6415fc on 2026-11-15) before Session B began,
and I confirm that ratification here. I accept the Phase 5 entity-resolution subsystem, the
review queue, the 200-row human gold set (frozen in its own commit before Session C) and the
one-pass gold-set evaluation, with the ruling that LLM adjudication is evaluated but not
applied, and with the decisions, incidents, carried items and remaining risks recorded in this
file.

## Accepted commit
5d61c87e50710c8544d8cab1d18e88da098b713a (also in commit.txt).
