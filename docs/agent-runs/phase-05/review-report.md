# Phase 5 review report

## Session A: code-reviewer final report, 2026-11-15

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 5, Session A, step 2. Adversarial read-only review of constitutional amendment 6 (`docs/agent-runs/phase-05/prompt.md` lines 100-116), with factory-engineer's final report pasted in.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none. I only used Read and Grep, on these files: /home/rezas/ScholarChain/CLAUDE.md, /home/rezas/ScholarChain/docs/agents.md, /home/rezas/ScholarChain/.claude/agents/entity-resolution-engineer.md, /home/rezas/ScholarChain/.claude/agents/build-engineer.md, /home/rezas/ScholarChain/.claude/agents/rag-engineer.md, /home/rezas/ScholarChain/.claude/hooks/test-hooks.sh, /home/rezas/ScholarChain/.claude/settings.json (allow and deny prefixes only), /home/rezas/ScholarChain/docs/agent-runs/phase-04/human-gate.md, /home/rezas/ScholarChain/docs/agent-runs/phase-05/prompt.md, /home/rezas/ScholarChain/docs/course-spec.md (grep only).
TEST RESULTS: Evidence given to me is factory-engineer's observed output. test-hooks.sh went from `RESULT: 304 passed, 0 failed, 304 total` to `RESULT: 308 passed, 0 failed, 308 total`, and all four new cases show `exp=0 got=0`. validate-agent-files.sh printed `RESULT: PASS` (191 PASS, 0 FAIL, 9 NOTE) before and after, and the two outputs were byte-identical. `git diff --quiet -- .claude/settings.json .claude/hooks/guard-dangerous.sh; echo $?` printed `0`. The +4 change in the count matches the four `g 0` lines I found at test-hooks.sh:343-346. I cannot run commands, so this evidence supports the hook-test part of the change but I have not reproduced it. sbt check is not needed because no source changed. After the restart, the human should run the hook tests and the validator again (MANUAL ACTION REQUIRED).
VALIDATION RESULTS:
VERDICT: REQUEST_CHANGES (2 major, 6 minor, no critical). Every finding is owned by `factory-engineer`.

Checks that passed (verified against the files):
- Graph. CLAUDE.md:20 and :32 give `entityResolutionLlm` the internal dependencies `core` and `entityResolution` only. CLAUDE.md:33 and docs/agents.md:121 and :160 say no application project depends on it, and `tests` may use `test->compile` only. CLAUDE.md:29 and docs/agents.md:121 rule out `entityResolution` -> `entityResolutionLlm` and `hadoop` -> `entityResolutionLlm`. The graph stays acyclic. The runtime projects (CLAUDE.md:39) cannot reach it.
- Ownership. docs/agents.md:87 adds the single row `modules/entity-resolution-llm/**` with one writer, `entity-resolution-engineer`. It does not overlap `modules/entity-resolution/**`, and no other row matches it. Role file line 16 and procedure line 33 agree with it. build-engineer.md:31 adds `build.sbt` duty only, with no new path. No tool lists changed.
- KNOWN-GAP tests. All four exist at test-hooks.sh:343-346 and expect 0. They sit under the KNOWN-GAP group heading (:308) with their own amendment 6 label (:342). They match docs/agents.md section 9 (MA-1, MA-2, MA-3, mi-1) and phase-04 human-gate.md:53-54. settings.json has no allow prefix that would let these forms skip the prompt. `Bash(bash -n:*)` at :16 does not match `bash -o posix -c printenv`. Section 9 honestly records that the `Bash(printenv:*)` deny rule (:130) has not been observed against `printenv>/tmp/e`.
- Nothing else changed. The session-start git status, which is independent of the factory report, lists only the five permitted files as modified, plus the untracked `docs/agent-runs/phase-05/`. `.claude/settings.json` and `guard-dangerous.sh` are not listed.

Findings, owner `factory-engineer`:

M1 (major): the "every LLM client lives here" rule bans the runtime LLM that the course spec requires.
- Where: CLAUDE.md:34 ("Every LLM network client in the repository lives here and nowhere else."), docs/agents.md:161 (decision 23, Contents), and .claude/agents/entity-resolution-engineer.md:27 (law 6, "Every LLM network client lives in `entityResolutionLlm` ... and nowhere else").
- Failure scenario: Phase 8 (embeddings) and Phase 9 (runtime agents) need a model client in `rag` or `storage`. docs/course-spec.md:423 names "Amazon Bedrock or an instructor-approved model endpoint". rag-engineer.md:3 and law 3 assume model calls for synthesis and embeddings. Those projects may not depend on `entityResolutionLlm` (CLAUDE.md:33 and :39), and no LLM client may exist anywhere else. So rag-engineer has two options: return BLOCKED-ON and force another amendment, or break a constitutional law.
- Impact: the constitution contradicts itself and the spec, and later runtime phases cannot be built as written.
- Fix direction: scope the rule to entity-resolution adjudication, for example "every LLM network client used for entity-resolution adjudication", or "no batch project other than `entityResolutionLlm` contains an LLM client".

M2 (major): the gold-label read ban covers only the one file name, so derived copies and the dev/test split are unprotected.
- Where: CLAUDE.md:36, docs/agents.md:163, and entity-resolution-engineer.md:25. All three name only `evaluation/entity-resolution/gold-labels.csv`. Human decision 3 (dev/test split by stable hash, docs/agents.md:157) appears only as a description in decision 23. No rule in CLAUDE.md or in the role file applies it.
- Failure scenario: src/test code splits the labels into `evaluation/entity-resolution/gold-dev.csv` and `gold-test.csv`, a path the engineer owns. A `src/main` threshold tuner then reads `gold-dev.csv`, or worse `gold-test.csv`. The literal wording allows this, because the src/main file is not "gold-labels.csv". "Receives its contents" may cover it, but the reading is arguable. Nothing forbids the test half from reaching threshold tuning. Nothing pins where the split function lives or keeps the split assignment fixed. Nothing says whether writing derived label files counts as "writing gold labels".
- Impact: label leakage into matching logic, and reported test metrics contaminated by tuning. This is the leakage the Phase 5 review is meant to catch.
- Fix direction: extend the ban to any file or value derived from the gold labels. Say that derived label files are gold-label material. Require the test half to be used for reported metrics only, never for tuning or policy selection. Fix where the hash-split function lives.

m1 (minor): the endpoint rule describes loopback but does not require it.
- Where: CLAUDE.md:35, docs/agents.md:162, and entity-resolution-engineer.md:27. "Network calls go only to the configured LLM endpoint" lets any configured endpoint through. "For Phase 5 that endpoint is ... loopback" only describes the setup.
- Failure scenario: someone sets the endpoint to a hosted paid API, and every rule is still met.
- Impact: breaks human decision 1 ("local ... at no cost"), plus cost and data egress.
- Fix direction: in Phase 5 the client must reject non-loopback hosts, and a feature test must prove it.

m2 (minor): the gold-label scope differs between the files.
- Where: CLAUDE.md:36 and docs/agents.md:163 say "no code under **its** `src/main`" and "only code under **its** `src/test` reads it". The role file (line 25) says "any `src/main`" and "a `src/test` tree".
- Failure scenario: CLAUDE.md does not say whether `modules/entity-resolution/src/test` or `tests/**` may read the labels. It also binds only `entityResolutionLlm`'s src/main. Decision 4 covers only "matching logic" in other modules.
- Impact: agents reading different files get different rules.
- Fix direction: use one global wording in all three files.

m3 (minor): "receives its contents" also bans pure metric code that test code calls.
- Where: CLAUDE.md:36 and entity-resolution-engineer.md:25.
- Failure scenario: a pure precision, recall, or confusion-matrix function in `src/main`, called from the src/test harness with gold labels, "receives its contents" and breaks the law. Taken literally, the whole metric harness must be duplicated in src/test. That conflicts with the Contents bullet (CLAUDE.md:34), which puts "the gold-set evaluation harness" in the module without separating main from test.
- Impact: either the law is broken, or the code is duplicated.
- Fix direction: say what is meant: src/main never obtains gold labels by its own I/O or configuration, and src/main functions may be passed label data only from src/test callers. Or say plainly that all metric code lives in src/test.

m4 (minor): "any other identifier" is too broad for the course spec.
- Where: CLAUDE.md:37, docs/agents.md:164, and entity-resolution-engineer.md:24 ("any other identifier in a response makes that response invalid").
- Failure scenario: docs/course-spec.md:526 requires adjudication output to contain "the candidate IDs, cited input fields, confidence, reason codes". A cited input field such as an ORCID or DOI from a candidate record is "another identifier" beyond the pair. Read literally, the rule rejects every valid response.
- Impact: either every valid response is rejected, or the rule is quietly ignored.
- Fix direction: "any identifier not present in the adjudicated candidates or their supplied input fields".

m5 (minor): "adapters" and "only the network client and the batch runner" disagree, and the cache store has no home.
- Where: CLAUDE.md:34 and :38, docs/agents.md:161 and :165, and entity-resolution-engineer.md:27.
- Failure scenario: the Contents bullet lists "LLM adjudication adapters (including the LLM network client)", which implies more adapters than the client. The next rule says "only the network client and the batch runner live in `entityResolutionLlm`". The cache-key computation is pure and lives in `entityResolution`, but the cache store (file or I/O) is not placed anywhere. An engineer may put cache I/O in `entityResolution`, which `hadoop` depends on.
- Impact: unclear placement, and I/O could end up in the project on the `hadoop` classpath.
- Fix direction: list the cache store explicitly as part of the client or runner in `entityResolutionLlm`.

m6 (minor): the role-file description omits the new test tree.
- Where: entity-resolution-engineer.md:3. The description ends "tests under modules/entity-resolution/src/test" and leaves out `modules/entity-resolution-llm/src/test`.
- Impact: small; it can mislead when the orchestrator picks an agent by its description.
ASSUMPTIONS:
- `entityResolutionLlm` is a batch project, as factory-engineer's assumption states. I treat this as consistent with CLAUDE.md:29.
- The session-start git status counts as independent evidence that no files changed beyond the five reported. I could not read the blob contents through git.
RISKS:
- `verifyHadoopClasspath` matches libraries by name. An Ollama client built on the JDK `java.net.http` uses no library at all, so it would pass if it ever reached `hadoop` or `entityResolution`. Only the structural rule and review stop this. In Session B, build-engineer could add a structural check that no project lists `entityResolutionLlm` in `dependsOn`. That is a recommendation, not a finding against this amendment.
- If `src/test` tests in `entityResolutionLlm` read the human-owned gold labels or call a live Ollama endpoint during `sbt check`, `sbt check` would depend on local state. Session B should design around this.
- The four KNOWN-GAP forms stay unblocked by the hook. Keep running in default permission mode.
MANUAL ACTION REQUIRED:
- Do not ratify yet. Route M1, M2 and m1-m6 to factory-engineer for a repaired amendment 6 diff, then run review again.
- After the eventual ratification, commit and restart, then run `bash .claude/hooks/test-hooks.sh` and `bash .claude/hooks/validate-agent-files.sh` and check the observed counts yourself.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Orchestrator routes the findings to factory-engineer for repair (repair record owned by human), then code-reviewer re-reviews the repaired amendment 6. Human ratification, commit, and session restart come after an APPROVE.

## Repair 01: code-reviewer final report, 2026-11-15

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 5, repair 01, step 2 (`docs/agent-runs/phase-05/repair-01.md`). Adversarial read-only review of the repaired amendment 6. This includes the human's request during the run to confirm the test-hooks.sh, settings.json, and guard-dangerous.sh state.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none. I have no shell. I used Read and Grep only, on /home/rezas/ScholarChain/CLAUDE.md, /home/rezas/ScholarChain/docs/agents.md, /home/rezas/ScholarChain/.claude/agents/entity-resolution-engineer.md, /home/rezas/ScholarChain/.claude/agents/build-engineer.md, /home/rezas/ScholarChain/.claude/hooks/test-hooks.sh, /home/rezas/ScholarChain/docs/agent-runs/phase-05/repair-01.md, /home/rezas/ScholarChain/docs/agent-runs/phase-05/agent-report.md (the Session A diff and the repair 01 COMPLETE DIFF), /home/rezas/ScholarChain/docs/course-spec.md, and /home/rezas/ScholarChain/config/scholarchain.conf.
TEST RESULTS: These are the factory-engineer's observed results; I did not run them. `bash .claude/hooks/test-hooks.sh` gave `RESULT: 308 passed, 0 failed, 308 total`. `validate-agent-files.sh` gave `RESULT: PASS`. The orchestrator observed that `git diff --quiet -- .claude/settings.json .claude/hooks/guard-dangerous.sh; echo $?` printed `0`. `sbt check` was not run. That is acceptable for this change: only constitutional Markdown changed, and no source file in the verify-tests-ran set. This evidence supports the change as far as the hook and validator floor goes.
VALIDATION RESULTS:
VERDICT: REQUEST_CHANGES

Check 1. Were rulings 1 to 8 applied precisely? Yes, all eight, verified against the working tree.
- R1 (M1): CLAUDE.md:35, docs/agents.md:162, role-file law 6 (entity-resolution-engineer.md:27), and the section 6 risk at docs/agents.md:194. A grep outside docs/agent-runs finds no remaining "LLM network client in the repository" wording.
- R2 (M2): CLAUDE.md:75-80.
- R3 (m1): CLAUDE.md:36, docs/agents.md:163, role-file law 6.
- R4 (m2): see Check 3.
- R5 (m3): CLAUDE.md:78.
- R6 (m4): CLAUDE.md:38, docs/agents.md:165, role-file law 3 (line 24).
- R7 (m5): CLAUDE.md:34 and :39, docs/agents.md:87, :161, :166, role file lines 16, 26, and 27.
- R8 (m6): role file line 3.

Check 2. Remaining loopholes:
- Non-loopback endpoint: closed for Phase 5.
- Tuning on the test split: closed (CLAUDE.md:80).
- Runtime LLM clients for Phases 8 and 9: no longer forbidden.
- Gold-derived file reachable from `src/main`: the rule is closed in that direction but too broad in the other. See finding F1.
- Invented identifier through the field-name allowance: mostly closed. See finding F3.

Check 3. Is the full gold-label rule stated only once? Yes, at CLAUDE.md:75-80. Other files point to it:
- CLAUDE.md:37 and docs/agents.md:164 are pointer-only.
- Role-file law 4 is a summary plus a pointer.
- Decision 4 (docs/agents.md:132) and the section 3 rows (docs/agents.md:90-91) keep their earlier short ownership text and add a pointer.
- Decision 23 human decision (3) (docs/agents.md:157) records the human's split decision and adds a pointer. That is a record of the decision, not a second statement of the rule.

Check 4. Did anything else change? No.
- I compared the repair 01 COMPLETE DIFF with the Session A diff in agent-report.md. The repair changes only the in-scope hunks: CLAUDE.md, the docs/agents.md rows at 87 and 90, decision 4, the section 5 intro, decision 23, the section 6 risk, and the role file. Section 4 and the section 9 KNOWN-GAP text match Session A exactly. build-engineer.md matches Session A (one sentence added to law 4) and was not touched by the repair.
- test-hooks.sh: working-tree lines 342-346 are exactly the 5 Session A lines: the `echo "-- KNOWN-GAP, amendment 6: ..."` line plus `g 0 "sudo -P printenv"`, `g 0 "printenv>/tmp/e"`, `g 0 "env printenv"`, and `g 0 "bash -o posix -c printenv"`. The orchestrator's grep output shows only these 5 added lines and no removed lines. I confirm the test-hooks.sh diff is exactly those 5 Session A lines.
- settings.json and guard-dangerous.sh: I confirm they are unchanged, based on the orchestrator's observed exit code `0`. I cannot run git, so this confirmation rests on that observed output, not on my own diff.

Findings, owner `factory-engineer`. F1 needs a new human ruling, because it narrows ruling 2's wording.

F1 (major): CLAUDE.md:76-77 and :80. As written, the gold-derived definition also covers the tuned production thresholds, so the tuned policy cannot be used.
- Where: CLAUDE.md:76 defines gold-label material as "any file whose content comes from `gold-labels.csv`" and says gold-derived outputs "live under `evaluation/entity-resolution/`". CLAUDE.md:77 says no `src/main` code "reads gold-label material, receives its contents", and no "`src/main` resource ... contains" it. CLAUDE.md:80 requires thresholds "and any other tuned parameter" to be chosen on the dev split.
- Failure scenario: in Session B, entity-resolution-engineer tunes acceptThreshold, rejectThreshold, llmBandMin, and llmBandMax on the dev split, as CLAUDE.md:80 and decision 23 (3) require. The tuned values must then go into the versioned policy config that `src/main` loads. Today those values are the PROVISIONAL ones at config/scholarchain.conf:76-84, and course-spec.md:1078 and :2660 put thresholds in versioned config. But a policy file whose values come from dev-split metrics is a "file whose content comes from `gold-labels.csv`". It must then live under `evaluation/entity-resolution/`, and `src/main` may neither read it nor "receive its contents". A literal agent therefore either returns BLOCKED-ON, or breaks the gold-label rule to ship the policy. A permissive agent decides on its own where "derived" ends, which is the hidden-judgment ambiguity the repair was meant to remove.
- Impact: the core Phase 5 deliverable (course-spec.md:1219-1220, "versioned scoring policy" with "separate thresholds") contradicts the constitution, the same class of contradiction as original M1.
- Fix direction (human ruling needed):
  - Define gold-label material as files that contain gold labels or per-candidate-pair label-derived rows: splits, label-joined datasets, per-example outputs.
  - State that aggregate tuned parameters chosen on the dev split (thresholds, band limits) are not gold-label material. They may enter the versioned scoring policy read by `src/main`, provided the tuning record under `evaluation/entity-resolution/` names the dev split and the policy version.
  - State that they never come from the test split.
  - Note that `config/**` is owned by domain-engineer, so the ruling should also say who writes the tuned values.

F2 (minor): CLAUDE.md:36, docs/agents.md:163, and role-file law 6 (entity-resolution-engineer.md:27). The loopback requirement is time-boxed to "In Phase 5".
- Failure scenario: a later phase (an entity-resolution rerun in Phase 15 or 16, or a Session C after Phase 5 closes) configures a hosted endpoint. One reading says the requirement expired with Phase 5, so no amendment is needed. "Changing that needs a ratified amendment" suggests it persists, but it does not say so.
- Impact: human decision 1 ("local ... at no cost") could quietly stop applying, with cost and data egress following.
- Fix direction: "From Phase 5 until a ratified amendment changes it, ...".

F3 (minor): CLAUDE.md:38, docs/agents.md:165, and role-file law 3 (entity-resolution-engineer.md:24). The field-name allowance is a permission, not a restriction.
- Failure scenario: a response cites a field name that is not in its input, for example `"openalex:W2741809807"` or `"orcid_0000-0002-1825-0097"`. The text says only that a response "may cite field names from its input". It never says a cited field name outside the input makes the response invalid. Catching the identifier inside it depends on the "every identifier" clause, which means the pure validator must detect identifiers inside arbitrary field-name strings. That is a heuristic. The simpler check, "every cited field name is a key present in the input", is not required.
- Impact: an invented identifier can get through a validator that accepts any string as a field name, which goes against "LLM output cannot change data".
- Fix direction: "Every cited field name must be a field name present in its input; any other cited field name makes the response invalid."

Questions (not verified as defects):
- Q1: Does the loopback check apply to the resolved address, or only to the configured host string? `localhost` resolves through the hosts file. JVM proxy settings or HTTP redirects could also send traffic off the machine. "Network calls go only to the configured LLM endpoint" arguably covers redirects. Proxy use is not addressed. Owner: factory-engineer, or the human if the rule should change; otherwise entity-resolution-engineer in the Session B tests.
- Q2: Does the `tests/` project count as "a `src/test` tree" (CLAUDE.md:77)? That depends on build-engineer's layout for `tests/`. If not, test-engineer cannot read gold material for adversarial tests. Owner: factory-engineer.
- Q3: CLAUDE.md:35 names "LLM clients for runtime query answering (Phases 8 and 9)". Phase 8 embedding clients in `storage` or `rag` are not "query answering" and not adjudication. I read them as unrestricted by this rule, which is correct, but the label does not match Phase 8 exactly. This is the human's verbatim wording, so no finding.

No ownership violations: every changed file is constitutional and was changed by factory-engineer. No build or test code changed. No security, IAM, or secret issue.
ASSUMPTIONS:
- I treated the COMPLETE DIFF in agent-report.md as an accurate copy of `git diff` against HEAD. I checked its post-image against the working-tree files I read; they match.
- For HEAD state of settings.json and guard-dangerous.sh, I relied on the orchestrator's observed exit 0.
- I rated F1 major because it blocks or contradicts the main Phase 5 deliverable. Original m3, a comparable over-breadth issue, was rated minor because it only affected code placement.
RISKS:
- If F1 is ratified as written, Session B either stalls or leaves the derivation boundary to agent judgment.
- The entityResolutionLlm rules are stated in three places (CLAUDE.md, decision 23, role file), so they can drift apart later. Decision 23 names CLAUDE.md as binding.
- None of these rules is enforced by a hook. Enforcement is review and tests only.
MANUAL ACTION REQUIRED:
- Human: rule on F1 (and optionally F2 and F3), then route the repair to factory-engineer.
- Orchestrator: append this report verbatim to `docs/agent-runs/phase-05/review-report.md` under "Repair 01: code-reviewer final report, 2026-11-15".
- Ratification and session restart only after the repair is re-reviewed.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human ruling on F1 (and F2, F3, and the questions if desired), then factory-engineer repair 02, then code-reviewer re-review, then human ratification, commit, and session restart before Session B.

### Repair 01: code-reviewer addendum, 2026-11-15

ADDENDUM to the Repair 01 code-reviewer report already delivered. That report stands in full. The corrected paste does not change the verdict.

I compared the pasted COMPLETE DIFF with the copy I already reviewed at /home/rezas/ScholarChain/docs/agent-runs/phase-05/agent-report.md lines 342-532. The two are identical hunk by hunk across all five files: build-engineer.md, entity-resolution-engineer.md, test-hooks.sh, CLAUDE.md, and docs/agents.md. The post-image lines also match the working-tree files I read: CLAUDE.md:29-39 and :75-80, docs/agents.md:87, :90-91, :127, :132, :156-166, and :194, entity-resolution-engineer.md:3, :16, and :24-27, build-engineer.md:31, and test-hooks.sh:342-346. Nothing in the paste adds, removes, or changes anything I checked, so findings F1, F2, F3 and questions Q1-Q3 apply unchanged.

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 5, repair 01, step 2 (`docs/agent-runs/phase-05/repair-01.md`). This addendum answers the orchestrator's corrected paste of the step 1 COMPLETE DIFF.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none. I have no shell. I compared the paste with the Read output already obtained from /home/rezas/ScholarChain/docs/agent-runs/phase-05/agent-report.md and from the working-tree files.
TEST RESULTS: unchanged from the main report. I was given the factory-engineer's observed results: test-hooks.sh `RESULT: 308 passed, 0 failed, 308 total`, and validate-agent-files.sh `RESULT: PASS`. The orchestrator observed that `git diff --quiet -- .claude/settings.json .claude/hooks/guard-dangerous.sh` exited `0`. `sbt check` was not run, and does not need to be for this change: only constitutional Markdown changed.
VALIDATION RESULTS:
VERDICT: REQUEST_CHANGES (unchanged).
- Rulings 1 to 8: all applied precisely.
- The full gold-label rule is stated only once, at CLAUDE.md:75-80; the other files refer to it.
- Nothing else changed. The test-hooks.sh diff is exactly the 5 Session A lines. settings.json and guard-dangerous.sh are unchanged, based on the orchestrator's observed exit 0; I cannot run git myself.
- Findings, owner `factory-engineer`. F1 needs a new human ruling.
  - F1 (major), CLAUDE.md:76-77 and :80: thresholds tuned on the dev split become files "whose content comes from `gold-labels.csv`". Code under `src/main` may not read such files, and they must live under `evaluation/entity-resolution/`. So the tuned values cannot go into the versioned policy config that `src/main` loads (today config/scholarchain.conf:76-84; course-spec.md:1078 and :1219-1220).
  - F2 (minor), CLAUDE.md:36, docs/agents.md:163, entity-resolution-engineer.md:27: the loopback requirement is worded "In Phase 5", so it can be read as expiring when Phase 5 ends.
  - F3 (minor), CLAUDE.md:38, docs/agents.md:165, entity-resolution-engineer.md:24: the rules allow citing field names from the input, but never say that citing a field name outside the input makes a response invalid.
- Questions Q1-Q3 as in the main report: loopback resolution and proxies, whether `tests/` counts as a `src/test` tree, and the Phase 8 embedding-client label.
ASSUMPTIONS: The pasted diff is the step 1 `git diff` against HEAD. I confirmed it is identical to the copy in agent-report.md and consistent with the working tree.
RISKS: unchanged from the main report.
MANUAL ACTION REQUIRED:
- Orchestrator: append the main report and this addendum verbatim to `docs/agent-runs/phase-05/review-report.md` under "Repair 01: code-reviewer final report, 2026-11-15".
- Human: rule on F1, and on F2 and F3 if desired.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human ruling on F1, then factory-engineer repair 02, then code-reviewer re-review, then ratification, commit, and session restart.

## Repair 02: code-reviewer final report, 2026-11-15

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 5, repair 02, step 2 (`docs/agent-runs/phase-05/repair-02.md`). This is an adversarial read-only review of amendment 6 as repaired by step 1 (rulings 1 to 6, which answer F1, F2, F3, Q1, Q2 and Q3).
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none. I have no shell. I used only Read, Grep and Glob, on these files:
- /home/rezas/ScholarChain/CLAUDE.md
- /home/rezas/ScholarChain/docs/agents.md
- /home/rezas/ScholarChain/.claude/agents/entity-resolution-engineer.md
- /home/rezas/ScholarChain/.claude/agents/domain-engineer.md
- /home/rezas/ScholarChain/docs/agent-runs/phase-05/repair-02.md
- /home/rezas/ScholarChain/docs/agent-runs/phase-05/agent-report.md, lines 536-835
- /home/rezas/ScholarChain/config/scholarchain.conf
- /tmp/claude-1000/-home-rezas-ScholarChain/65d0daf7-23f9-4e06-a4c8-e2e019d5eac1/scratchpad/pre/ (step 1's snapshot of the files before the step)
- grep hits in modules/**/*.scala and .claude/agents/experiment-engineer.md

TEST RESULTS:
- I ran no tests. Evidence I was given:
  - factory-engineer observed `bash .claude/hooks/test-hooks.sh`: "RESULT: 308 passed, 0 failed, 308 total".
  - factory-engineer observed `validate-agent-files.sh`: "RESULT: PASS", with 0 FAIL lines.
  - The orchestrator independently observed `git diff --quiet -- .claude/settings.json .claude/hooks/guard-dangerous.sh` (exit=0), the 5-line `test-hooks.sh` delta, `--stat` (6 files, 50 insertions, 14 deletions) and a 202-line diff.
- No `sbt check` was run. That is acceptable here because no Scala, sbt, config or other source file changed. The diff touches only constitutional markdown and `test-hooks.sh`.
- The evidence supports the change.

VALIDATION RESULTS:

Verdict: APPROVE for the repaired amendment 6 constitutional diff. Each ruling is applied word for word, and the diff introduces no defect. There is one major finding (M1). It is outside the diff, in an existing config file owned by domain-engineer. It does not contradict the amendment text, but it weakens enforcement of ruling 1. The human should decide whether M1 must be closed before Session B puts tuned values into effect.

1. Rulings applied precisely. I checked the current files and compared them with the pre-step snapshot.
- Ruling 1 (F1):
  - CLAUDE.md:76 defines gold-label material as "label rows only" and names gold-labels.csv, the splits, label-joined datasets and per-example outputs.
  - CLAUDE.md:77 says aggregate dev-split parameters are not gold-label material. It requires a tuning record that names the dev split, the policy version and the selection criterion. entity-resolution-engineer writes that record under `evaluation/entity-resolution/`. domain-engineer copies the values into `config/scholarchain.conf`, bumps the version and cites the record.
  - CLAUDE.md:81 says parameters are never chosen or adjusted on the test split, and that no further tuning happens on that gold set after test use; more tuning needs new labels.
  - The two additions are acceptable: "band limits" as an example, and dropping the redundant "names the split it used" sentence. Both are covered by the ruling.
- Ruling 2 (F2): "From Phase 5 until a ratified amendment changes it" appears in all three places the loopback rule appears: CLAUDE.md:36, docs/agents.md:163 and entity-resolution-engineer.md:27. "In Phase 5" no longer appears anywhere in those files.
- Ruling 3 (F3): the field-name invalidity sentence appears at CLAUDE.md:38, docs/agents.md:165 and entity-resolution-engineer.md:24, right beside the identifier clause.
- Ruling 4 (Q1): the same three locations cover every address the host resolves to, no redirects, no proxy (environment and system proxy settings ignored), and enforcement by both configuration validation and the client.
- Ruling 5 (Q2): CLAUDE.md:78 says the `tests` project counts as test code, just like a `src/test` tree.
- Ruling 6 (Q3): CLAUDE.md:35 and docs/agents.md:162 now read "LLM and embedding clients for runtime retrieval and query answering (Phases 7 to 9)".

2. Loophole search.
- Label rows reaching `src/main` or the policy: I found no route through the text. CLAUDE.md:76 excludes per-candidate-pair rows. CLAUDE.md:78 still forbids `src/main` code, resources, caches, cache keys and prompts from reading or containing gold-label material, so few-shot examples taken from gold rows stay forbidden. See Q-b for the undefined word "aggregate".
- Tuning on the test split: forbidden by CLAUDE.md:81 ("never chosen, or adjusted"). The config override route is M1.
- Repeated tuning after test use: forbidden by CLAUDE.md:81. Nothing records when the test split was used (Q-c).
- Missing tuning record: CLAUDE.md:77 and domain-engineer.md:29 require one for values that go through the file. The environment-variable override route in config/scholarchain.conf skips the file entirely (M1).
- Non-loopback address, redirect or proxy: covered by the text. Two limits remain for Session B: a loopback relay to a hosted API (Q-a), and the gap between validation time and connection time (step 1 risk 1).
- Field-name or identifier invention: the field-name check is now a strict key check. Detecting an identifier inside free-text response fields is still a heuristic (Q-e).

3. Ownership. The tuning record goes under `evaluation/entity-resolution/**`, which is entity-resolution-engineer's (docs/agents.md section 3). The config change goes under `config/**`, which is domain-engineer's. entity-resolution-engineer.md:25 hands the config change off with `BLOCKED-ON domain-engineer`. domain-engineer.md:29 adds exactly one line, as the work order allows. One writer per artifact is preserved. Q-d covers a wording tension in domain-engineer's refusal boundary.

4. Single statement. The full gold-label rule is stated only at CLAUDE.md:75-81.
- docs/agents.md:156 and :164 (decision 23) and :132 (decision 4) only refer to it.
- entity-resolution-engineer.md:25 and domain-engineer.md:29 only refer to it. Law 4 summarizes its scope in one clause, which existed before repair 02, and adds the handoff sentence.

5. Nothing else changed.
- Compared with the snapshot, step 1 changed only the four allowed files, and only in the places the rulings require, plus the provenance labels (assumption 1, which is acceptable).
- The `test-hooks.sh` delta is exactly the 5 Session A lines, from the orchestrator's observed output and the diff in the step 1 report.
- `settings.json` and `guard-dangerous.sh` are unchanged: the orchestrator observed exit=0.
- The `build-engineer.md` change predates repair 02.

Findings by owning agent:

domain-engineer:
- M1 (major, outside the diff): config/scholarchain.conf:75, 78, 80, 82 and 84.
  - Problem: `policyVersion`, `acceptThreshold`, `rejectThreshold`, `llmBandMin` and `llmBandMax` can each be overridden at runtime from an environment variable (`${?SCHOLARCHAIN_ER_POLICY_VERSION}`, `${?SCHOLARCHAIN_ER_ACCEPT_THRESHOLD}`, and so on). modules/core/src/test/scala/scholarchain/core/ConfigLoaderSuite.scala:84 asserts that such an override works, giving acceptThreshold 0.95.
  - Failure input: a Session B batch run, or a `Test/runMain` harness run on the test split, with `SCHOLARCHAIN_ER_ACCEPT_THRESHOLD=0.88` set in the shell. Thresholds change with no tuning record and no domain-engineer copy. Every decision is still stamped `er-v1`, and law 2 records the policy version, not the threshold values. An agent can also set `SCHOLARCHAIN_ER_POLICY_VERSION=er-v2` with no record behind it.
  - Impact:
    - Ruling 1's "only with a tuning record" path, and "never adjusted using the test split", can be bypassed with nothing to audit.
    - The policy-version provenance (CLAUDE.md:72) becomes false.
    - An agent can argue that an environment value is not "the versioned scoring policy", so the amendment does not literally cover it.
  - Fix direction: the human decides. Either domain-engineer removes the environment overrides for the scoring-policy thresholds and policyVersion, or validation rejects them in entity-resolution decision and evaluation runs. If the human wants the rule stated in the constitution, factory-engineer adds it in a later amendment.

factory-engineer: no findings on the diff.

Questions (not verified as defects):
- Q-a (entity-resolution-engineer and human): the port is not constrained, so a loopback endpoint could be a local relay or SSH tunnel to a hosted, paid model. That would defeat decision 23 (1), "local open model served by Ollama, at no cost". Nothing requires the client to verify the served model tag and digest that Session B pins. Suggestion: Session B tests check the model digest the endpoint reports.
- Q-b (human): "aggregate" is not defined. A parameter set that grows with the dev rows (per-block overrides, memorized exemplars) could be called "aggregate". The "per-candidate-pair rows" clause at CLAUDE.md:76 probably catches it, but "namely" there could be read as a closed list.
- Q-c (human and entity-resolution-engineer): no artifact records the single use of the test split (gold-set snapshot or hash, date, policy version evaluated), and the tuning record is not required to name the gold-set version. "Used once" and "no further tuning on that gold set" are therefore unauditable. This matches step 1 risk 2.
- Q-d (factory-engineer, low): domain-engineer.md:42 refuses "Match policy" to entity-resolution-engineer, while law 10 (line 29) has domain-engineer write the threshold values. The specific law 10 should govern, so the risk is low.
- Q-e (entity-resolution-engineer, Session B): if the strict JSON schema allows free-text fields such as a rationale, enforcing "every identifier" in them needs heuristic detection. The schema should leave out free text, or keep it out of validation-relevant output.

ASSUMPTIONS:
- The orchestrator's observed git outputs are accurate. I cannot run git.
- The diff in agent-report.md matches the working tree. I confirmed this for CLAUDE.md:31-81, docs/agents.md:160-165 and both role files.

RISKS:
- M1 is open until domain-engineer closes it or the human accepts it.
- Step 1 risks 1 and 2 (the gap between DNS validation and connection; tuning rules enforced only by convention) stay open.

MANUAL ACTION REQUIRED: The human reviews and ratifies the amendment 6 diff (repairs 01 and 02), commits, and restarts the session. The human also decides whether M1 must be closed by domain-engineer before Session B tuned values are applied, and answers Q-a to Q-c if wanted.

BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human ratification of amendment 6, then commit and session restart. Then route M1 to domain-engineer before Session B threshold tuning.

### Repair 02: code-reviewer addendum after the orchestrator correction, 2026-11-15

I had already delivered my final report before this correction arrived. The pasted diff does not change it.

I compared the pasted 202-line diff with the copy I reviewed in `/home/rezas/ScholarChain/docs/agent-runs/phase-05/agent-report.md`, lines 616-819. They are the same, hunk for hunk:
- `build-engineer.md`
- `domain-engineer.md` (one line)
- `entity-resolution-engineer.md`
- `test-hooks.sh` (exactly the 5 Session A lines)
- `CLAUDE.md`
- `docs/agents.md`

They also match the current working-tree files I read directly:
- CLAUDE.md:31-81
- docs/agents.md:160-165
- `.claude/agents/entity-resolution-engineer.md`:24-27
- `.claude/agents/domain-engineer.md`:29

My verdict, findings and questions stand as delivered: APPROVE for the constitutional diff, with M1 (major, outside the diff, routed to domain-engineer) and questions Q-a to Q-e.

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 5, repair 02, step 2: addendum confirming that the pasted step 1 diff matches the diff I reviewed.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep and Glob only, as in the main report)
TEST RESULTS: The evidence is unchanged from the main report: 308 of 308 hook tests passed, the validator reports PASS, and the orchestrator observed exit=0 for `settings.json` and `guard-dangerous.sh`. It supports the change.
VALIDATION RESULTS:
- Verdict: APPROVE for the repaired amendment 6 constitutional diff. The pasted diff equals the one reviewed, and rulings 1 to 6 are applied precisely.
- Single statement: the full gold-label rule appears only in CLAUDE.md.
- Ownership: the tuning record is entity-resolution-engineer's, and `config/**` is domain-engineer's. Both are consistent with the ownership map.
- M1 (major, owner domain-engineer, outside the diff): config/scholarchain.conf:75, 78, 80, 82 and 84.
  - Problem: these lines let environment variables override the scoring-policy `policyVersion` and thresholds at runtime.
  - Effect: the thresholds can change with no tuning record, and decisions keep the stamp `er-v1`. ConfigLoaderSuite.scala:84 confirms that such an override works.
- Questions Q-a to Q-e: as in the main report.
ASSUMPTIONS: The orchestrator's observed git outputs are accurate.
RISKS:
- M1 is open until domain-engineer closes it or the human accepts it.
- Step 1 risks 1 and 2 remain open.
MANUAL ACTION REQUIRED:
- The human ratifies amendment 6 (repairs 01 and 02), commits, and restarts the session.
- The human decides whether M1 must be closed before Session B uses tuned values.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human ratification and session restart. Then route M1 to domain-engineer before Session B threshold tuning.
