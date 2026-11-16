# Phase 5 work order

Phase evidence directory: `docs/agent-runs/phase-05/`

Phase 5 runs in three sessions:
- **Session A (constitutional amendment 6).** It must be ratified, committed, and followed by a Claude Code restart.
- **Session B (build the entity-resolution subsystem and the review queue).**
- **Session C (gold-set evaluation).** It runs after the human labels at least 200 pairs.

The Session B and Session C work orders will be appended below this section later.

Human decisions for Phase 5:
1. **LLM adjudication uses a local open model served by Ollama, at no cost.** The model tag and digest are pinned in Session B.
2. **The LLM network client lives in a new sbt project** that `hadoop` does not depend on.
3. **The gold set is labeled by the human only** (decision 4). It is split by a stable hash into a dev half, used for threshold tuning, and a test half, used for reported metrics.

---

## Session A: constitutional amendment 6 (factory-engineer, then code-reviewer)

### Orchestrator instructions

You are the orchestrator for Phase 5, Session A. Do not perform specialist work inline. Follow the orchestrator protocol in `docs/agents.md` section 1, and the guard and edit rules in `CLAUDE.md`.

1. **Step 1.** Use the `factory-engineer` agent with the FACTORY-ENGINEER WORK ORDER below, pasted in full. Wait for it to finish.
2. **Record step 1, whatever the status.** Append factory-engineer's complete final report, verbatim, to `docs/agent-runs/phase-05/agent-report.md` under `Session A: factory-engineer final report, <date>`. If the status is BLOCKED-ON or FAILED, write the file first, then stop and present it.
3. **Step 2.** Use the `code-reviewer` agent with the CODE-REVIEWER WORK ORDER below. Paste it in full, followed by factory-engineer's complete report. Wait for it to finish.
4. **Record step 2, whatever the verdict.** Append code-reviewer's complete final report, verbatim, to `docs/agent-runs/phase-05/review-report.md` under `Session A: code-reviewer final report, <date>`.
5. **Present:**
   - both STATUS lines and the verdict;
   - the complete `git diff` of every changed constitutional file, with no elided lines;
   - the hook-test and validator results, before and after;
   - MANUAL ACTION REQUIRED.

Then stop. You never write `prompt.md`, `human-gate.md`, `repair-NN.md`, or `commit.txt`, and you never commit, push, or touch `.claude/.last-test-run`.

### FACTORY-ENGINEER WORK ORDER

Use the factory-engineer agent to prepare constitutional amendment 6. The files you may change are:
- `CLAUDE.md`
- `docs/agents.md`
- `.claude/agents/entity-resolution-engineer.md`
- `.claude/agents/build-engineer.md`
- `.claude/hooks/test-hooks.sh`

Do not touch `.claude/settings.json` or `.claude/hooks/guard-dangerous.sh`.

Read first:
- `CLAUDE.md`
- `docs/agents.md`
- both role files above
- `docs/agent-runs/phase-04/human-gate.md`: Session A "Known gaps", and Session B "Carried to Phase 5"

Record the baseline counts of `bash .claude/hooks/test-hooks.sh` and `bash .claude/hooks/validate-agent-files.sh` before any edit.

#### Change 1: the new sbt project `entityResolutionLlm`

**In `CLAUDE.md` "Module dependency boundaries",** add the application project `entityResolutionLlm`, rooted at `modules/entity-resolution-llm`, with these rules:
- **Internal dependencies:** `core` and `entityResolution` only.
- **No dependents:** no application project depends on it. The test-only `tests` project may depend on it with `test->compile` scope (the amendment 4 rule).
- **Contents:** the entity-resolution batch decision runner, the LLM adjudication adapters (including the network client), and the gold-set evaluation harness.
- **Network:** network calls go only to the configured LLM endpoint. For Phase 5 that is a local Ollama HTTP endpoint on the loopback interface.
- **Gold labels:** code under its `src/main` never reads `evaluation/entity-resolution/gold-labels.csv`. Only code under `src/test` may read it, run through `Test/runMain` or tests (decision 4).
- **LLM output cannot change data:** no LLM output may alter source records, or create an identifier that is not present in the adjudicated candidates.
- **Pure parts stay pure:** prompt rendering, the strict JSON schema, response parsing and validation, abstention, and cache-key computation are pure functions in `entityResolution`. Only the network client and the batch runner live in `entityResolutionLlm`.

**In `docs/agents.md`:**
- **Section 3:** add the ownership row `modules/entity-resolution-llm/**`, owned by `entity-resolution-engineer`, including its `src/test/**`.
- **Section 4:** add the edge summary.
- **Section 5:** add decision 23 ("LLM adjudication module, amendment 6"), recording the rules above and the human decisions at the top of this file.
- **Section 6:** update the carried hadoop -> entityResolution risk. The structural part of the Phase 5 portion is now addressed by keeping every LLM client in `entityResolutionLlm`, which `hadoop` never depends on. The Phase 5 review still verifies the resolved `hadoop` classpath.

**In `.claude/agents/entity-resolution-engineer.md`:** add `modules/entity-resolution-llm/**` to its owned paths, and add the rules above: LLM client location, the gold-label read rule, no identifier creation by LLM output, and pure parts kept in `entityResolution`.

**In `.claude/agents/build-engineer.md`:** add one line saying it defines the `entityResolutionLlm` project in `build.sbt` according to `CLAUDE.md`, and that `verifyHadoopClasspath` must keep passing.

#### Change 2: label the queued KNOWN-GAP hook cases

In `.claude/hooks/test-hooks.sh`, add each input below as a test labelled KNOWN-GAP that expects exit 0, under the existing amendment 5 KNOWN-GAP heading:
- `sudo -P printenv` (MA-1)
- `printenv>/tmp/e` (MA-2)
- `env printenv` (MA-3)
- `bash -o posix -c printenv` (mi-1)

Extend the KNOWN-GAP list in `docs/agents.md` section 9 to name them. Do not change `guard-dangerous.sh`.

#### Constraints and validation

- Change nothing else. Widen no tool or autonomy beyond the one new ownership row. Every floor invariant stays intact.
- **Run and quote:**
  - `bash .claude/hooks/test-hooks.sh`: before and after counts, and each new test's result;
  - `bash .claude/hooks/validate-agent-files.sh`;
  - `git diff --quiet -- .claude/settings.json .claude/hooks/guard-dangerous.sh; echo $?`, which must print `0`.
- **Report** using the section 10 contract, including:
  - the complete `git diff` with no elided lines;
  - the authority justification for each change;
  - one-writer, collision, and orphan audits;
  - a statement that nothing takes effect before human ratification and a session restart.

### CODE-REVIEWER WORK ORDER

Use the code-reviewer agent to perform an adversarial read-only review of amendment 6. Paste factory-engineer's complete final report in full.

Verify every candidate finding against the actual files before reporting it. Check:
1. **Graph and dependents.** The new project's internal dependencies are exactly `core` and `entityResolution`. No application project depends on it, and `tests` may only use `test->compile`. The module graph stays acyclic, and `hadoop` can never reach an LLM client.
2. **The rules are precise and enforceable.**
   - Gold labels are readable only from `src/test` code.
   - LLM output cannot create identifiers or alter source records.
   - The pure parts stay in `entityResolution`.
   - Network access is limited to the configured endpoint.
   - Look for wording loopholes, for example an evaluation harness under `src/main`, or a cache that stores gold labels.
3. **Ownership.** The new ownership row has exactly one writer. There are no collisions or orphans. The role files match `CLAUDE.md` and `docs/agents.md`.
4. **KNOWN-GAP tests.** The four tests exist, expect exit 0, are labelled, and match section 9.
5. **Nothing else changed.** `.claude/settings.json` and `guard-dangerous.sh` are unchanged, and the validator and hook-test output is observed, not just claimed.

For each finding give severity, file and line, failure scenario, impact, and owner. Return APPROVE or REQUEST_CHANGES. Do not edit any file.