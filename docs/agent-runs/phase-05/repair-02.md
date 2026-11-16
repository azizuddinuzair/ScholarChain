# Phase 5 repair 02 (amendment 6)

## Findings addressed and owner

Source: `review-report.md`, "Repair 01: code-reviewer final report" (REQUEST_CHANGES). Owner: factory-engineer.

- **F1 (major):** "Any file whose content comes from `gold-labels.csv`" also covers thresholds tuned on the dev split. That bars them from the versioned scoring policy (`config/scholarchain.conf`), and it does not say who writes the tuned values.
- **F2:** "In Phase 5" can be read as making the loopback-only rule expire after Phase 5.
- **F3:** a response that cites a field name not present in its input is not stated to be invalid.
- **Q1:** the loopback check does not cover resolved addresses, proxies, or redirects.
- **Q2:** it is unclear whether `tests/` counts as a `src/test` tree.
- **Q3:** "query answering" does not cover the embedding clients of Phases 7 and 8.

## Human rulings (2026-11-15)

1. **F1, gold-label material versus tuned parameters.**
   - Gold-label material is label rows only: `gold-labels.csv`, the dev and test splits, label-joined datasets, and per-example evaluation outputs.
   - Aggregate parameters chosen on the dev split, such as thresholds, are not gold-label material. They may enter the versioned scoring policy, but only with a tuning record that names the dev split, the policy version, and the selection criterion.
   - entity-resolution-engineer writes the tuning record under `evaluation/entity-resolution/`. domain-engineer, owner of `config/**`, copies the chosen values into `config/scholarchain.conf` and bumps the scoring-policy version, citing the tuning record.
   - Parameters are never chosen, or adjusted, using the test split. Once the test split has been used for reported metrics, no further tuning happens on that gold set; more tuning needs new labels.
2. **F2.** Replace "In Phase 5" with "From Phase 5 until a ratified amendment changes it" wherever the loopback rule appears.
3. **F3.** An adjudication response that cites a field name not present in its input is invalid, in the same way as one that contains an identifier not belonging to the candidate pair.
4. **Q1.** The loopback rule applies both to the configured host and to every address it resolves to. The client follows no redirects and uses no proxy (environment and system proxy settings are ignored). Configuration validation and the client both enforce this.
5. **Q2.** The test-only `tests` project, which has no Compile sources, counts as test code for the gold-label rule, just like a `src/test` tree.
6. **Q3.** Replace "LLM clients for runtime query answering (Phases 8 and 9)" with "LLM and embedding clients for runtime retrieval and query answering (Phases 7 to 9)".

## Work order (as pasted to the orchestrator)

You are the orchestrator for Phase 5, repair 02. Do not perform specialist work inline. Follow the orchestrator protocol in `docs/agents.md` section 1, and the guard and edit rules in `CLAUDE.md`. Paste each work order and the cited findings in full.

### STEP 1: FACTORY-ENGINEER

Use the factory-engineer agent to apply rulings 1 to 6 to the uncommitted amendment 6 working tree. Paste the code-reviewer's F1, F2, F3, and Q1 to Q3 in full below.

The files you may change are `CLAUDE.md`, `docs/agents.md`, `.claude/agents/entity-resolution-engineer.md`, and `.claude/agents/domain-engineer.md`. For `domain-engineer.md`, add only one line: it copies tuned scoring-policy values into config from an entity-resolution tuning record, bumping the policy version. Keep the full gold-label rule stated only in `CLAUDE.md`. Change nothing else.

Run and quote:
- `bash .claude/hooks/test-hooks.sh` (expect 308 passed);
- `bash .claude/hooks/validate-agent-files.sh`;
- `git diff --quiet -- .claude/settings.json .claude/hooks/guard-dangerous.sh; echo $?` (expect 0);
- `git diff -- .claude/hooks/test-hooks.sh | grep '^[+-][^+-]'` (expect exactly the 5 Session A lines).

Report with the section 10 contract, including the complete `git diff` against the last commit, with no elided lines.

Append the report to `docs/agent-runs/phase-05/agent-report.md` under `Repair 02 step 1: factory-engineer final report, <date>`.

### STEP 2: CODE-REVIEWER

Use the code-reviewer agent to perform an adversarial read-only review of the repaired amendment 6. Paste the step 1 report, rulings 1 to 6, and the original findings in full.

Verify every candidate finding against the actual files before reporting it. Check:
1. Each ruling is applied precisely.
2. **Loopholes.** Try to find:
   - a path for label rows (not aggregate parameters) to reach `src/main` or the policy;
   - tuning on the test split;
   - repeated tuning after test use;
   - a missing tuning record;
   - a non-loopback address or a redirect or proxy being allowed;
   - a field-name or identifier invention passing validation.
3. **Ownership.** The `config/**` write path for tuned values is consistent with ownership: entity-resolution-engineer writes the tuning record, and domain-engineer writes the config.
4. **Single statement.** The full gold-label rule still appears only in `CLAUDE.md`.
5. **Nothing else changed.** In particular, the `test-hooks.sh` diff is exactly the 5 Session A lines, and `settings.json` and `guard-dangerous.sh` are unchanged.

Return APPROVE or REQUEST_CHANGES. Do not edit any file.

Append the report to `docs/agent-runs/phase-05/review-report.md` under `Repair 02: code-reviewer final report, <date>`.

When step 2 finishes, present:
- both STATUS lines and the verdict;
- the complete `git diff` against the last commit, with no elided lines;
- the hook-test and validator results;
- MANUAL ACTION REQUIRED.

Then stop. You never commit, push, or touch `.claude/.last-test-run`.

## Rerun evidence

(Appended by the human after the repair run.)


## Rerun evidence (appended 2026-11-15)
Step 1 factory-engineer: COMPLETE (rulings 1-6 applied; test-hooks.sh 308/0/308; validator
PASS). Orchestrator checks: settings.json and guard-dangerous.sh unchanged; the test-hooks.sh
diff is exactly the 5 Session A lines. Step 2 code-reviewer: APPROVE for the amendment 6 diff.
One finding outside the diff (M1, domain-engineer: SCHOLARCHAIN_ER_* environment overrides of
the scoring policy) and questions Q-a to Q-e are dispositioned in human-gate.md and carried into
the Session B work orders. Orchestrator protocol deviation: the step 2 diff was first referenced
rather than pasted; the full diff was pasted and the reviewer confirmed it in an addendum.
