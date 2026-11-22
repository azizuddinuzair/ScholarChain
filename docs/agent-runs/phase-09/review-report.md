# Phase 9 review report

Step 6, `code-reviewer`, one round. Archived verbatim by the orchestrator (main session) from the agent's final report.

**Verdict: REQUEST_CHANGES.** I found three major defects. All three are in the claim verifier or the evidence it is given, and all are owned by `rag-engineer`. Items 1 and 5 to 10 pass, apart from minors.

The main problem: the verifier checks each ID, window and number in a claim on its own. It never checks that a value belongs to the researcher or relationship the sentence names. It also misses numbers written as words. So a wrong claim from the live model in Step 7 can be shown as VERIFIED.

## Major findings (owner: `rag-engineer`)

**M1. An ambiguous name can be resolved inside a VERIFIED claim (check item 2).**
- Where:
  - `modules/rag/src/main/scala/scholarchain/rag/runtime/workflow/QueryWorkflow.scala:478-488`
  - `modules/rag/src/main/scala/scholarchain/rag/runtime/answer/AnswerSynthesisAgent.scala:140`
  - `modules/rag/src/main/scala/scholarchain/rag/runtime/answer/ClaimVerificationAgent.scala:92-94`
- Cause: `answerable()` (QueryWorkflow.scala:185) is only used to decide whether synthesis runs. The full bundle, including the AMBIGUOUS identity item (whose subjects are every candidate), is still shown to the model (AnswerSynthesisAgent.scala:140) and given to the verifier (line 478). The verifier's `subjectId` check accepts any one of an item's subjects.
- Failing input: a request naming "Wei Wang" (AMBIGUOUS, candidates Wei1 and Wei2) plus one name that resolves. The model returns the claim `"Wei Wang is <Wei1>."` of type IDENTITY, citing the ambiguous identity item, with the assertion `(subjectId, Wei1, that item)`.
- Result: no finding, so the claim is VERIFIED and appears in `answerText`, even though the response also lists AMBIGUOUS_NAME.
- Test gap: the only ambiguous-name test (QueryWorkflowSuite.scala:241-254) has a single name, so synthesis never runs.
- Expected fix: claims citing an AMBIGUOUS identity item are UNSUPPORTED, or that item is left out of the synthesis input and the verifier context. Add a test with a scripted model.

**M2. A value from one researcher can be credited to another (check items 3 and 4).**
- Where: `ClaimVerificationAgent.scala:135-152` and the path checks at 155-176.
- Cause: all passing assertions are pooled into one coverage set. An ID can be covered by one evidence item and a number by a different one.
- Failing input A:
  - Claim text: `"Researcher <Ada> has 5 distinct coauthors in window all-years."`, type METRIC.
  - It cites Ada's and Grace's METRIC_RECORDs, with assertions `(subjectId, Ada, AdaMetric)`, `(distinctCoauthorCount, 5, GraceMetric)` and `(windowId, all-years, AdaMetric)`.
  - Each check passes, so the claim is VERIFIED although Ada's stored value is not 5.
- Failing input B:
  - A COAUTHORSHIP claim says `<A>` and `<C>` are direct coauthors, citing the PATH A→B→C with `subjectId` assertions for A and C.
  - The order check passes and the endpoint check runs only for PATH claims, so the claim is VERIFIED.
- Every existing mutation test asserts a value against the same item it cites, so none of them covers this.

**M3. Numbers written as words are never checked (check item 3).**
- Where: `modules/rag/src/main/scala/scholarchain/rag/runtime/answer/FactTokens.scala:35` and `ClaimVerificationAgent.scala:148-152`.
- Cause: the number pattern only matches digits.
- Failing input: `"Researcher <Ada> has twelve distinct coauthors."` citing Ada's METRIC_RECORD with only `(subjectId, Ada, …)`. No number token is found, and "twelve" is not on the interpretive-word list, so the claim is VERIFIED.
- Ordinals ("ranked first") and counts like "three hops" get through the same way.
- The work order requires that every number in claim text be asserted. The "fabricated number" test passes only because it uses digits.

## Minor findings

- **m1 (`rag-engineer`).** The off-path hop check is not pinned by its test. In `ClaimVerifierSuite.scala:168-176` the "off" case also asserts `subjectId=Lonely` on the path, which already makes the claim CONFLICTING. Deleting `ClaimVerificationAgent.scala:169` would still pass. In that case, a claim that covers Lonely through Lonely's own METRIC_RECORD and cites the path would be VERIFIED.
- **m2 (`rag-engineer`).** Prompt text is not tied to its version. `PromptFilesSuite.scala:27` only checks the shape of the SHA-256, and audits record only the version. Editing `prompts/runtime/synthesis-v1.md` without a version bump passes the tests.
- **m3 (`rag-engineer`).** The pre-call size and cost checks rely on a chars/3 estimate (`GuardedLlm.scala:118,126`). Step 5 found real counts about 1.4 times that estimate, and the over-100k price tier is not considered. The after-response cap check limits any overrun to one call, a few tenths of a cent.
- **m4 (`rag-engineer`).** Spend can be under-recorded. An HTTP 200 reply that fails parsing becomes a permanent failure (`AnthropicClient.scala:136-139`). It is then logged at 0 tokens and $0 (`GuardedLlm.scala:179-181`), although the tokens were billed. Example: a reply that names a different model ID. The run then stops.
- **m5 (`storage-engineer`).** The homonym-number filter runs after the T2 limit (`NameIndex.scala:70-71`). If a name key has 100 or more researchers, `"<Name> 0123"` held by one beyond the first 100 by ID returns NOT_FOUND. This fails safe; no wrong resolution happens.

## Items that pass

- **1. User text cannot become database code.** Template texts are fixed and every value travels as a parameter (`GraphTemplates.scala:249-292`). The single Gremlin query is built only from validated IDs and bounded integers. Limits are 1 to 100, depth at most 6, and the query timeout applies. Operations are a closed enum, and `PlanTextGuard` is an extra layer.
- **2. Names resolve only through the name index.** There is no vector fallback in `ResearcherResolverAgent`. M1 is the exception at the answer stage.
- **4. Answer assembly.** `answerText` is built only from VERIFIED and labelled claims (`AnswerAssembler.scala:58`). It is still exposed through M2 and M3.
- **5. Key handling, caps and the `--count-tokens` path.**
  - Key: read only through `apiKeyEnvVar` and sent only as `x-api-key`. Redirects are off and no proxy is used. `PaidRunCheck` refuses a placeholder or a set plain `ANTHROPIC_API_KEY`.
  - Caps and ledger: call and dollar caps are checked before and after each call, and the throttle and per-query limit apply. Every call gets a ledger line.
  - `--count-tokens` cannot send a `/v1/messages` request: the workflow has no model, and `PromptTokenCounter` only calls `countTokens` and builds requests. `--run` refuses it (`QueryMain.scala:256`).
- **6. Prompts and retrieved text.** Prompts are versioned files, and the versions are recorded in every audit. Retrieved text goes into escaped data blocks (`Prompts.scala:70-83`).
- **7. Vector subset.**
  - The 10,000 cap is enforced in core and on snapshot load.
  - The v1-to-v2 conversion refuses a wrong bucket and a mix of buckets.
  - No bucket name appears in code or metadata outside `docs/`.
- **8. Local graph parity.** The breadth-first smallest-ID-parent rule gives the same path as `GraphStore.tieBreak`. Ordering and limits match the Neptune templates, and the load is refused unless counts equal the manifest.
- **9. Module edges.** `rag` depends on `core` and `storage` only. `bedrockruntime` is added to `rag` alone, at the existing version, and the Hadoop classpath guard still lists bedrock as forbidden.
  - Build and test code review: the build change is one coordinate line. Test servers bind to 127.0.0.1 only. No rag test reads `sys.env`, starts a process, or writes outside `target/`.
- **10. Benchmark independence.** `expected_facts.py` reads the load CSVs, fact files and subset metadata directly. It uses the Python standard library only, re-implements each rule from the documentation, and writes only a new output file.
- **Ownership.** Every changed path matches its owner.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 9, Step 6 (code-reviewer, one round)
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep, Glob only)
TEST RESULTS: Evidence given: observed sbt check tails for steps 1, 2, 3a, 3b (both runs), every pre-emptive routing, 4a, 4b and 5. The last one is step 5: rag 199, core 421, storage 201 (1 ignored), all modules Failed 0, verifyHadoopClasspath OK, verifyPlatformPin OK, markTestRun updated, [success] Nov 20 2026 11:40:56 PM. This shows the tests ran and passed. It does not show the verifier is sound: the existing mutation tests would still pass with M1, M2 and M3 in place, and one check (m1) is not pinned by its test.
VALIDATION RESULTS: REQUEST_CHANGES.
  rag-engineer, major:
    M1 QueryWorkflow.scala:478-488, AnswerSynthesisAgent.scala:140, ClaimVerificationAgent.scala:92-94: a claim citing the AMBIGUOUS identity item with subjectId=<one candidate> is VERIFIED and shown, so the ambiguous name is resolved in the answer.
    M2 ClaimVerificationAgent.scala:135-176: values are not bound to the researcher the claim names; Grace's distinctCoauthorCount=5 credited to Ada is VERIFIED; a path A-B-C read as a direct A-C coauthorship is VERIFIED.
    M3 FactTokens.scala:35 and ClaimVerificationAgent.scala:148-152: numbers written as words ("twelve distinct coauthors") are never checked, so the claim is VERIFIED.
  rag-engineer, minor:
    m1 ClaimVerifierSuite.scala:168-176: the PATH_HOP_NOT_ON_PATH check is not pinned by its test.
    m2 PromptFilesSuite.scala:27: prompt text is not tied to its version.
    m3 GuardedLlm.scala:118,126: the chars/3 estimate undercounts; overrun limited to one call.
    m4 AnthropicClient.scala:136-139 with GuardedLlm.scala:179-181: a billed HTTP 200 reply that fails parsing is recorded at $0.
  storage-engineer, minor:
    m5 NameIndex.scala:70-71: the homonym filter runs after the T2 limit (fails safe, NOT_FOUND).
  Passing: items 1, 4 (apart from M2 and M3), 5, 6, 7, 8, 9, 10; ownership; build and test code review.
ASSUMPTIONS: No source file changed after the step 5 sbt check, as the report states. The working tree matches the files listed in the reports; I could not run git.
RISKS: Step 7 sends real model output through this verifier. Until M1 to M3 are fixed, a wrong claim can be shown as VERIFIED in the live benchmark.
MANUAL ACTION REQUIRED: The human writes repair-01.md naming M1, M2 and M3 as blockers; the minors go to the known-limitations list.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Orchestrator stops and presents this verdict and the step 5 estimate. Repair goes to rag-engineer (M1 to M3, each with a scripted-model mutation test that would fail without the fix) and needs its own sbt check. Step 7 waits for the repair and human approval.
```

## Repair 01 re-review

`code-reviewer`, one round, read-only, covering the repair only (`docs/agent-runs/phase-09/repair-01.md`). Archived verbatim by the orchestrator (main session) from the agent's final report.

**Verdict: REQUEST_CHANGES.** H4 is fixed and pinned. The reviewer's original failing inputs for M1, M2 A, M2 B and M3 are all rejected now. But I traced two new inputs, in the same classes as M2 and M3, that the v2 verifier still marks VERIFIED although they are false. Both are owned by `rag-engineer`.

## H1 to H4

**H1 (M1): fixed. M1's input is rejected.**
- **Fix in source:** Synthesis now sees only `SynthesisInput.evidence`, which filters out `withheldFromSynthesis` (`AnswerSynthesisAgent.scala:39-43`). The dry-run draft no longer writes the "Name candidates" claim (`AnswerSynthesisAgent.scala:341-347`). The verifier adds `IDENTITY_NOT_RESOLVED` and `UNRESOLVED_NAME_IN_CLAIM` (`ClaimVerificationAgent.scala:172-190`). The workflow passes the AMBIGUOUS and NOT_FOUND names in (`QueryWorkflow.scala:476-481`).
- **Tests:** These assertions would break on v1:
  - `assertEquals(c.status, V.UNSUPPORTED)` at `ClaimVerifierSuite.scala:512`.
  - `assertEquals(codes(c), Vector("IDENTITY_NOT_RESOLVED"))` at :532.
  - `assertEquals(named.status, V.UNSUPPORTED)` at :545.
  - In `QueryWorkflowSuite.scala`: `verifiedClaims ++ labelledClaims == Vector.empty` at :295, and `!user.contains(Wei2)` at :303.
  - The dry-run variant: `!r.answerText.contains(Wei2)` at :317.

**H2 (M2): partly fixed. M2 A and B are rejected.**
- **Fix in source:** `ClaimVerificationAgent.scala:220-287` adds subject binding: `SUBJECT_NOT_ASSERTED`, `VALUE_FROM_OTHER_SUBJECT`, `NAME_NOT_ASSERTED` and `NUMBER_SUBJECT_MISMATCH`. Lines 313-352 add the direct-collaboration checks: `COAUTHOR_EDGE_MISSING`, `COAUTHOR_EDGE_ENDPOINTS` and `PATH_PRESENTED_AS_COAUTHORSHIP`.
- **Tests:** The test for A uses `publicationCount` 8 against 10 rather than the reviewer's distinct-coauthor value of 5. The shape is the same.
  - `assertEquals(c.status, V.CONFLICTING)` at :589 breaks on v1.
  - For B, `assertEquals(c.status, V.CONFLICTING)` at :679 breaks on v1.
  - The scripted-model test in `QueryWorkflowSuite.scala:390-398` breaks on its claim-status list.
- **Still open:** major finding R1 below.

**H3 (M3): partly fixed. M3's input is rejected.**
- **Fix in source:** `FactTokens.analyze` (`FactTokens.scala:187-259`) reads spelled numbers, ordinals, vague amounts and ranking words. The verifier then checks them at `ClaimVerificationAgent.scala:207-218` and 413-418.
- **Tests:** `c.findings.contains("UNCOVERED_NUMBER: 12")` at :745 breaks on v1, which had no number token. "three hops" (:801), "ranked first" (:772-773), "2nd" (:790), "top" (:792) and "dozens" (:812) each break on their finding codes.
- **Still open:** major finding R2 below.

**H4 (m1): fixed.** I traced the off-path claim at `ClaimVerifierSuite.scala:213-218`. With line 304 present, the only finding is `PATH_HOP_NOT_ON_PATH`. Without it, `PATH_ENDPOINTS` is still skipped because `offPath` is non-empty. The claim then comes out VERIFIED, so `assertEquals(off.status, V.CONFLICTING)` at :216 breaks.

## New findings

**R1, major (`rag-engineer`). A value can still be credited to the wrong researcher.**
- **Where:** `ClaimVerificationAgent.scala:262-278`. The number check looks only at the nearest researcher mentioned before the number.
- **Failing input:** use the `rankResult` bundle, where Ada's stored `publicationCount` is 10 and Grace's is 8 (`ClaimVerifierSuite.scala:573`).
  - Claim text: `"Researcher <Ada>, like <Grace>, has 8 publications."`, type METRIC.
  - It cites both METRIC_RECORDs, with assertions `(subjectId, Ada, adaMetric)`, `(subjectId, Grace, graceMetric)` and `(publicationCount, 8, graceMetric)`.
- **Trace:** Both IDs are covered and 8 is covered. Both items have a bound subject that the text names. The researcher mentioned just before "8" is Grace, so `NUMBER_SUBJECT_MISMATCH` does not fire. No direct-collaboration wording and no interpretive word appears, so the claim is VERIFIED even though Ada has 10.
- **Why major:** H2 says a value taken from another researcher's record is CONFLICTING. Only prompt rule 4 stops the model writing this sentence, and repair-01 says the verifier must not rely on the prompt.
- **Expected fix (fail-safe):** when a claim's numbers come from items of more than one subject, any number that cannot be tied to exactly one subject is UNSUPPORTED. Add this sentence as a test.

**R2, major (`rag-engineer`). The value of a ranking phrase is never checked.**
- **Where:** `ClaimVerificationAgent.scala:413-418`. `RANK_PHRASE_UNSUPPORTED` fires only when there is no rank assertion at all.
- **Failing input:** `"Researcher <R> is the top researcher in window all-years."` Cite R's METRIC_RECORD, where R's stored `rank` is 2. Assert `(subjectId, R)`, `(windowId, all-years)` and `(rank, 2)`.
- **Trace:** The text has no number or ordinal. `rankOk` is non-empty and "top" is not an interpretive word, so the claim is VERIFIED.
- **Second example:** `isRankField` (:475-476) also accepts `coauthorRank`. So "ranked first", backed by an edge's `coauthorRank=1`, verifies as an overall rank.
- **Why major:** H3 requires each ranking phrase to be covered by a rank assertion with its value. Prompt rule 6 says the same ("with that value"), but the verifier does not enforce it.
- **Expected fix:** "top" without a number needs a `rank` of 1 for the subject it refers to. "top N" needs every named researcher's rank to be N or lower. `coauthorRank` must not count as a global rank.

**m6, minor (`rag-engineer`). The dry-run draft changed behaviour without a version bump.** `DeterministicDraft` no longer writes claims for unresolved identity items, but `Version` is still `deterministic-draft-v1` (`AnswerSynthesisAgent.scala:228`). Audits recorded before and after the change cannot be told apart.

**m7, minor (`rag-engineer`). Rewording an ambiguous name gets through.**
- `UNRESOLVED_NAME_IN_CLAIM` matches only the normalized name key (:187-190).
- Failing input: `"Researcher <Wei1>, a coauthor of <Ada>, is the researcher the question asks about."` It cites edge(Ada, Wei1) and asserts both subjects. It is VERIFIED, yet it selects an identity for "Wei Wang".
- A reordered name such as "Wang, Wei" also misses the key.

**Q1, question for the human.** H1 says candidates appear in the answer "only through the deterministic candidates list". The test at `ClaimVerifierSuite.scala:547-548` deliberately keeps `"<Wei1> coauthored with <Ada>."` VERIFIED: it is a true edge, and the text names no ambiguous name. Is that allowed?

## Other checks
- **synthesis-v2:** The new prompt covers digits only, subject assertions, edges for direct collaboration, and never naming unresolved names (rules 4, 5, 6, 9 and 16). Its content is pinned by `PromptFilesSuite.scala:97-103`.
- **synthesis-v1:** It is kept as the retired version (`Prompts.scala:58`), and its packaged copy equals the canonical file (`PromptFilesSuite.scala:31-39`). I could not run git, so I cannot confirm it is unchanged since the last commit.
- **Version bumps:** `claim-verifier-v2`, `fact-tokens-v2` and `ordering-claims-v2` are present and recorded in audits (`QueryWorkflow.scala:603-605`). The only miss is m6.
- **No core change:** `Assertion` still has three fields (`Answer.scala:23`). No Phase 9 repair text appears under `modules/core`, and the core test count is still 421. I could not see a diff.
- **Regressions:** The ordering-claim header no longer contains a ranking word, and the code-built ordering test still verifies (:379-399). I found no other regression.
- **D1:** It was report-only, made no code or config change, and used about 56 of 5,000 tokens.
  - The unledgered call is a process defect, minor. It is owned by `rag-engineer`, who ran D1.
  - Cause: the ad hoc console procedure sent a `document` call before the ledger line was validated. The ledger correctly refused that line, which named no index.
  - It is not a defect in production code: `QueryEmbeddingLedger` records only QUERY lines (`SemanticContextAgent.scala:47`). It is not a `storage-engineer` defect either.
  - It had no effect on the caps, and it was disclosed. No agent should edit the ledger by hand; the human records it.
- **Ownership:** Every changed path is under `modules/rag/**` or `prompts/runtime/**`, both owned by `rag-engineer`. All other outputs are under `target/` or the scratchpad. There were no violations.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 9 repair 01 re-review (one round, read-only, repair only)
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep, Glob only)
TEST RESULTS: Evidence given: the observed sbt check tail from repair 01. All modules Failed 0 (rag 214, core 421, storage 201 with 1 ignored); verifyHadoopClasspath OK; verifyPlatformPin OK; markTestRun updated; [success] Nov 21 2026 1:48:27 AM. This shows the tests ran and passed after the repair. It does not cover R1 or R2: no test exercises them, and both traced inputs come out VERIFIED.
VALIDATION RESULTS: REQUEST_CHANGES.
  rag-engineer, major:
    R1 modules/rag/src/main/scala/scholarchain/rag/runtime/answer/ClaimVerificationAgent.scala:262-278: the nearest-preceding-mention rule lets "Researcher <Ada>, like <Grace>, has 8 publications." (Grace's publicationCount 8 asserted on Grace's item; Ada's stored value is 10) come out VERIFIED. This is the H2 value-from-another-researcher class.
    R2 ClaimVerificationAgent.scala:413-418 and :475-476: "top" passes with any rank assertion. "<R> is the top researcher" with R's rank=2 asserted is VERIFIED, and coauthorRank counts as an overall rank. This is the H3 ranking-phrase class.
  rag-engineer, minor:
    m6 modules/rag/src/main/scala/scholarchain/rag/runtime/answer/AnswerSynthesisAgent.scala:228: DeterministicDraft behaviour changed but its version is still deterministic-draft-v1.
    m7 ClaimVerificationAgent.scala:187-190: a reworded ambiguous name ("the researcher the question asks about", "Wang, Wei") with a true edge cited is VERIFIED.
    D1 unledgered call: process defect in the ad hoc D1 console procedure (about 10 Voyage tokens sent before the ledger line was validated); not a production-code defect; no cap impact.
  Question Q1 (human): may a candidate ID of an AMBIGUOUS name appear in a VERIFIED claim through a true edge (ClaimVerifierSuite.scala:547-548)?
  Passed: H1 (M1 input rejected), H4 (pinned), M2 A and B and M3 inputs rejected, each new test fails on v1 (assertions named above), synthesis-v2 prompt, synthesis-v1 retired, version bumps (apart from m6), no core edit, ownership of every changed path.
ASSUMPTIONS: I could not run git, so "no core change" and "synthesis-v1 unchanged" rest on file content, the unchanged core test count, and the report. The fixture rank value for R2 is given generically (any researcher whose stored rank is not 1).
RISKS: In step 7, live model output with appositive number placement or unqualified "top" can be shown as VERIFIED until R1 and R2 are fixed. The new checks also remove some correct claims (rag-engineer's disclosure). Real-data dry-run counts were not rerun after the repair.
MANUAL ACTION REQUIRED: The human rules on R1, R2 and Q1, and records the unledgered D1 call (about 10 tokens) in the phase records.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: The orchestrator presents this verdict to the human. If the human makes R1 and R2 blockers, they go to rag-engineer (each with its failing input as a test that fails without the fix, plus its own sbt check). Step 7 stays blocked until then.
```

## Repair 02 re-review

`code-reviewer`, one round, read-only, covering this repair only (`docs/agent-runs/phase-09/repair-02.md`), with the loop-limit rule applied. Archived verbatim by the orchestrator (main session) from the agent's final report.

**Verdict: REQUEST_CHANGES.** H5 to H8 are in place and every reviewer example is now rejected. One blocking finding comes from this repair: the strict RANKING list exception to H5 (decision 1) ignores windows. A second blocking finding is older and outside H5 to H8. You can rule to carry it instead.

## 1. H5 to H8: fix, test, earlier failing inputs

All paths below are under `/home/rezas/ScholarChain/modules/rag/src/`. ClaimVerifierSuite is `test/scala/scholarchain/rag/runtime/ClaimVerifierSuite.scala`.

| Item | Fix in source | Assertion that breaks without the fix | Earlier input now rejected |
|---|---|---|---|
| H5 | `ClaimVerificationAgent.scala:392-407`: a claim naming 2 or more researchers that is not a pair or path claim makes every numeric token `MULTI_SUBJECT_NUMBER`. Pair claims take numbers only from their edge (`:408-420`), path claims only from a cited path (`:421-427`). | ClaimVerifierSuite `:855`/`:856` (R1), `:876`/`:877` (display-name variant), `:921`/`:922` (pair claim), `:645`. QueryWorkflowSuite `:470-479`. Before this repair each of these was VERIFIED. | R1: yes, the only finding is `MULTI_SUBJECT_NUMBER`. |
| H6 | `:428-436` and `:376-391`: the stated position must equal a `rank` from the primary ranking (same `rankMetric` and plan window) for the one named researcher. `coauthorRank` counts only in a pair claim (`:417-419`). Positions are read by `FactTokens.scala:272-298`. | `:946`/`:947` (R2), `:967` (other primary metric), `:970` (no primary ranking), `:1001-1003` (coauthorRank). | R2 "top" with rank 2: yes. The coauthorRank "ranked first" example: yes (`RANK_PHRASE_UNSUPPORTED` and `UNCOVERED_ORDINAL`). |
| H7 | Withheld identity items are removed from the evidence the verifier checks (`:215-236`). Names match in any order and with initials (`:264-273`, `nameFormIn` `:611-621`, the same `NameKey.normalize` the resolver uses). New check `CANDIDATE_IDENTITY_SELECTED` (`:361-372`). Synthesis input and the dry run both skip withheld items (`AnswerSynthesisAgent.scala:39-43`, `:346`). | `:1038`/`:1039` (reworded m7), `:1046`/`:1047` ("Wang, Wei"), `:1055` ("W. Wang", "WANG-Wei"), `:1060`/`:1061` (IDENTITY claim), `:1089` (`UNCOVERED_ID: Wei2`). `:1088` already passed before this repair. | m7 reworded: yes. m7 reordered: yes. |
| H8 | `AnswerSynthesisAgent.scala:230` is now `deterministic-draft-v2`. Audits record `claimVerifier` and `factTokens` (`QueryWorkflow.scala:604-606`). | ClaimVerifierSuite `:1093`; QueryWorkflowSuite `:702`. | n/a |

Small correction to the report: for R1 the first assertion to break is the status check at `:855`, not `:856`. Either one breaks.

## 2. rag-engineer's interpretations

1. **Strict RANKING list exception: yes, as written it breaks fail-closed (F1).** The grammar does tie each number to one researcher. But the entry check (`ClaimVerificationAgent.scala:196-203`) never checks the window. So a list can mix values from different windows, and the plain H5 rule would have rejected it. If every entry's record had to be in the plan window, the exception would keep H5's purpose. The code-built `OrderingClaims` lists are single-window (`AnswerSynthesisAgent.scala:378-400`), so the risk comes from model-written lists. You still need to rule on the exception itself.
2. **"top N" matched exactly: no break.** It is stricter than "rank ≤ N" and never accepts a wrong rank. The cost is that true claims like "in the top 3" for rank 1 or 2 are removed.
3. **Q1 reading (plain true-edge claim stays VERIFIED): no break.** It follows H7's own sentence ("stays allowed if it does not use the ambiguous name"). Test `:565-566` records it. The word "flip" in the work order could be read the other way, so please confirm which you meant.
4. **Primary-ranking selection order: no break.** It only narrows which rank rows count. The metric names match on both sides: `GraphAgents.scala:124` and `RetrievalCoordinator.scala:112-117`. Plans with only TEMPORAL_COMPARISON can state no rank. A dry-run metric claim that holds "rank=N" from a non-primary row is now removed whole, which loses claims but never shows a wrong one.

## 3. Prompt mismatch, versions, regressions, core, ownership

- **Prompt mismatch: a defect, minor, not blocking (F6).**
- **Versions:** `claim-verifier-v3`, `fact-tokens-v3` and `deterministic-draft-v2` are in place and recorded in audits. `ordering-claims-v2` is unchanged and its header still fits the strict list form.
- **Regressions:** the full dry-run test asserts no removed claims (QueryWorkflowSuite `:688`), so the dry-run metric claims holding "rank=N" still pass under a matching primary ranking. The H3 tests (`:790-812`) still hold. I found no weakened test.
- **Core:** no core file uses any repair-02 symbol, and `VerificationContext` lives in `rag`. I cannot run `git diff`. Core files do show as modified in git status, but that predates this repair.
- **Ownership:** all six changed paths are under `modules/rag/**`, which `rag-engineer` owns. No violation.

## Findings (all owned by rag-engineer)

**F1: major, BLOCKING (caused by this repair).** The strict list exception does not bind entries to one window.
- **Where:** `ClaimVerificationAgent.scala:175-211`, in `fieldsOf` at `:196-203`.
- **Failing input:** a TEMPORAL_COMPARISON plan with Ada and Grace named (plan window all-years, comparison window y2010-2014), which retrieves records for each window (`RetrievalCoordinator.scala:133-140`).
  - Claim: `"Stored publicationCount in window all-years: <Ada> (10); <Grace> (5)."`, type RANKING.
  - Ada's 10 comes from her all-years record. Grace's 5 comes from her y2010-2014 record.
  - It asserts the researcher IDs, both values, and `windowId all-years` on Ada's record.
- **Trace:** `strictListOk` is true, every value is covered, the window is covered by Ada's assertion, the order check passes, and the claim is VERIFIED. The plain H5 rule would make it `MULTI_SUBJECT_NUMBER`.
- **Impact:** a value from another window is shown as all-years.
- **Fix:** require every valued entry's record to sit in the plan window (all the same window), or drop the exception and use the plain H5 rule.
- **Why blocking:** the exception was not authorized, and it turns a rejection under the work order's rule into a wrong VERIFIED claim.

**F2: major, BLOCKING (different defect class; existed before this repair).** No claim's numbers are tied to a window.
- **Where:** `:286-289` only checks that each window in the text is asserted somewhere. Nothing ties a number to a window.
- **Failing input:** the same plan.
  - Claim: `"Researcher <Ada> has 5 publications in window all-years and 10 publications in window y2010-2014."`, type TEMPORAL.
  - Ada's real values are 10 (all-years) and 5 (y2010-2014).
  - It asserts each record's subject, value and `windowId`.
- **Trace:** it is VERIFIED, because the numbers, the subject and both windows are all covered.
- **Impact:** wrong values are credited to a window, which breaks provenance. Pair claims have the same gap.
- **Why blocking:** this is evidence-binding logic, not wording heuristics, so the loop-limit rule lets it block. It is outside H5 to H8, so you may rule to carry it as a recorded limitation instead.

**F3: minor, KNOWN-LIMITATION.** A pair claim can state `coauthorRank` in the wrong direction.
- `coauthorRank` is the coauthor's position among the owner's coauthors (`GraphAgents.scala:235-238`).
- `"<owner> is the top coauthor of <co>"` verifies against `coauthorRank=1` (`:417-419`).
- It is a limitation because it binds to the pair as H5/H6 require; reading the direction from the text is a wording heuristic.

**F4: minor, KNOWN-LIMITATION.** Rank wording outside the list is not seen as a rank.
- `"Researcher <R> is the No. 1 researcher."`, asserting `distinctCoauthorCount=1` from R's record, is VERIFIED. "No." counts only after a ranking word (`FactTokens.scala:70`, `:148`).
- "No. 1" is not in H6's list, so this is the wording-heuristic class.

**F5: minor, KNOWN-LIMITATION.** A partial name does not count as a second researcher.
- `"Lovelace, like Grace Hopper, has 8 publications."`, citing only Grace's record, is VERIFIED. Only full display names are recognized (`:686-725`).
- Wording-heuristic class.

**F6: minor, KNOWN-LIMITATION (not blocking).** The `synthesis-v2` prompt contradicts the verifier.
- **Where:** `main/resources/scholarchain/rag/prompts/runtime/synthesis-v2.md`, rule 6 (`:33-35`) and rule 13 (`:57-58`).
- **Failing input:** rule 13 asks for RANKING lists that assert each researcher's rank. The verifier now always rejects these: they get `MULTI_SUBJECT_NUMBER`, and rank lists are excluded from the strict list. Rule 6 allows `coauthorRank` with no "pair claims only" limit.
- **Impact:** true claims are lost and live runs keep fewer claims. No wrong claim is shown, so no fail-closed rule is broken.
- **Fix:** a new prompt version (`synthesis-v3`) before the live run.

**F7: minor, KNOWN-LIMITATION.** Gaps in the H7 wording and name forms.
- `"Wang (<Wei1>) coauthored with <Ada>."` (surname only) and `"<Wei1> is who you are looking for."` are not caught.
- H7's rule covers the name "in any form", and these are wording-heuristic cases.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 9 repair 02 re-review (docs/agent-runs/phase-09/repair-02.md), one read-only round
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep, Glob only)
TEST RESULTS: rag-engineer reported one sbt -batch check. Read-only check of /tmp/claude-1000/-home-rezas-ScholarChain/be85ad0a-c350-4714-81f3-3d5bf1b14e5c/scratchpad/check.log matches it: rag Passed 223, core 421, storage 201 (1 ignored), others 95, 183, 132, 62, 119, all Failed 0; ClaimVerifierSuite 33 tests and QueryWorkflowSuite 17 tests, 0 failed; verifyHadoopClasspath OK; verifyPlatformPin OK; markTestRun updated; [success] Total time 775 s, completed Nov 21, 2026, 1:14:36 PM. This supports that the change compiles and its tests pass. It does not cover F1 or F2, which no test exercises.
VALIDATION RESULTS: REQUEST_CHANGES. H5-H8 fixes verified in source; every new test breaks without its fix (assertions named above); R1, R2 (with the coauthorRank example) and m7 (reworded and reordered) are now rejected. Findings, all rag-engineer: F1 major BLOCKING (strict list exception has no window binding, ClaimVerificationAgent.scala:196-203; caused by this repair); F2 major BLOCKING (no window binding for claim numbers, :286-289; older than this repair, different defect class, the human may carry it); F3 minor KNOWN-LIMITATION (coauthorRank direction); F4 minor KNOWN-LIMITATION ("No. 1" wording); F5 minor KNOWN-LIMITATION (partial names); F6 minor KNOWN-LIMITATION, not blocking (synthesis-v2.md rules 6 and 13 contradict the verifier); F7 minor KNOWN-LIMITATION (H7 surname-only and wording gaps). Interpretations: the strict list exception breaks fail-closed as written (F1); "top N" exact, the Q1 reading and the primary-ranking order break none. Version bumps correct and audited. No core edit found (grep; git diff not available to me). All changed paths are owned by rag-engineer; no ownership violation.
ASSUMPTIONS: Core files listed as modified in git status come from earlier Phase 9 steps, not this repair. A TEMPORAL_COMPARISON plan with named researchers puts each researcher's METRIC_RECORDs for several windows into one bundle (RetrievalCoordinator.scala:133-140).
RISKS: The real-data dry run was not rerun after this repair. The synthesis-v2 mismatch will lower live claim yield. Wording heuristics (F3-F5, F7) stay open as known limitations.
MANUAL ACTION REQUIRED: The human rules on: the strict list exception (keep it with a window constraint, or use the plain H5 rule); "top N" exact matching; the Q1 reading; whether F2 blocks step 7 or is carried as a recorded limitation; and whether synthesis-v3 (F6) comes before step 7.
BLOCKED-ON OWNER: rag-engineer
BLOCKED-ON EVIDENCE: F1 (ClaimVerificationAgent.scala:175-211, window not checked in fieldsOf :196-203) and F2 (:286-289), failing inputs above.
NEXT GATE: Human ruling on the interpretations and on F2, then a rag-engineer repair of F1 (and F2 if ruled blocking) with tests and an observed sbt check, then the human decides on step 7.
```

## Repair 03 re-review

`code-reviewer`, one round, read-only, covering this repair only (`docs/agent-runs/phase-09/repair-03.md`). Archived verbatim by the orchestrator (main session) from the agent's final report.

I reviewed repair 03 in one read-only round. The verdict is **REQUEST_CHANGES**. H9, H10 and H11 are in place, and the F1 and F2 inputs are now rejected. But the repair adds two fail-closed breaks (B1 and B2), and a third (B3) is still open from before. All three go to rag-engineer as one combined minimal change under the end-of-loop rule.

## 1. H9, H10, H11: fixes, tests, and the F1/F2 inputs

**H9 (window binding)** is in `/home/rezas/ScholarChain/modules/rag/src/main/scala/scholarchain/rag/runtime/answer/ClaimVerificationAgent.scala`:
- `MIXED_WINDOW_NUMBERS`, `WINDOW_NOT_NUMBER_WINDOW` and `NUMBER_WINDOW_NOT_NAMED` are at `:339-363`; `RANKING_WINDOW_NOT_PRIMARY` is at `:364-373`.
- The strict list is now checked per entry: `ownRecord`, `fieldsOf` and `entryBound` at `:204-240` require each entry's own METRIC_RECORD to be in the plan window.
- Production gets the configured years: `QueryMain.scala:90-94` passes `WindowResolver.yearRanges`.

**Tests that fail without the H9 fix** (all in `/home/rezas/ScholarChain/modules/rag/src/test/scala/scholarchain/rag/runtime/ClaimVerifierSuite.scala`):
- F1 example: the status check at `:1209` breaks (v3 returned VERIFIED).
  - Unlabelled variant: `:1218`.
  - Non-primary-window list: `:1230`.
  - The control at `:1243` still passes.
- F2 example: `:1268/:1269` breaks.
  - Named-window variant: `:1284/:1285`.
  - Unlabelled variant: `:1299/:1300`.
  - Years variant: `:1315` (v3 treated 2015 and 2026 as uncovered numbers).
- Pair claims: `:1358` and `:1376`.

**The F1 and F2 failing inputs are now rejected.** I traced both through the code above and agree.

**H11 (rank wording)** is in `:316-319` and `:463-477`, with the `No.` token at `FactTokens.scala:82, 346-350`.
- Tests that fail without it: "top 2/3/three" expected VERIFIED at `:1413`; the "No. 1" forms at `:1468`; F4 at `:1488`; the tokenizer test at `:1495` (the old code would not even compile against it).
- The checks at `:1416` and `:1441` (rank N+1 rejected) are guards only. The old code also rejected them, so they cannot prove the fix.

**H10 (synthesis-v3 prompt)** is checked in section 4.

## 2. Fail-closed breaks

### B1: FAIL-CLOSED-BREAK, introduced by this repair. Owner: rag-engineer
- **What:** the H11 relaxation is wider than the authorized "in the top N". `isTopBound` (`FactTokens.scala:41`) is true for any `top` followed by a number. The gap pattern `RankGap` (`:92`) also allows `:`, `=`, `#`, `no.` and `number` between them. Every such N is then dropped from number coverage (`ClaimVerificationAgent.scala:318-319`).
- **Failing input:** a METRIC claim `"Researcher <rid> has top 47 publications in window all-years."` (or `"... is top: 47 publications ..."`).
  - It cites `<rid>`'s primary-ranking METRIC_RECORD and asserts `subjectId <rid>`, `windowId all-years` and `rank 2`.
  - Trace: 47 is removed from `factNumbers`, and `holds` is true because 2 ≤ 47. No other check fires, so the claim is VERIFIED.
- **Impact:** a made-up count of 47 is shown as verified.
- **Minimal change (ClaimVerificationAgent only):** count a rank token as a bound only when all three hold:
  - `r.isTopBound` is true;
  - the text right before `r.start` matches `(?i)\bin\s+the\s+$`;
  - the text between the end of `top` and `r.valueStart` is whitespace only.

  Use that predicate both where `topBoundStarts` is built (`:318`) and in `holds` (`:466`). Every other `top N` goes back to an exact position, and its N must again be covered as a fact number. Existing H11 tests and the tokenizer test stay valid.

### B2: FAIL-CLOSED-BREAK, introduced by this repair. Owner: rag-engineer
- **What:** the year-range pattern `YearRange` (`FactTokens.scala:85-87`) accepts a bare `and` between two years, with no `between` before it. So "2015 and 2026", which lists two years, is read as naming window y2015-2026, and both years are hidden from number coverage (`:265-271`).
- **Failing input:** `"Researcher <Ada> published in 2015 and 2026."`
  - It cites Ada's y2015-2026 METRIC_RECORD and asserts `subjectId Ada` and `windowId y2015-2026`.
  - Trace: the window is covered, there are no fact numbers and no numeric assertions, so the claim is VERIFIED. The old code rejected it with `UNCOVERED_NUMBER`.
- **Impact:** publications in two specific years are claimed on the strength of the window record alone.
- **Minimal change (FactTokens only):** accept the `and` connector only when `between\s+` comes directly before the first year. Otherwise both years stay numbers. The test at `ClaimVerifierSuite.scala:1500` ("between 2015 and 2026") still passes. fact-tokens-v4 has not been used in any recorded run yet.

### B3: FAIL-CLOSED-BREAK, from before this repair and still open. Owner: rag-engineer
- **What:** number coverage (`coverage`, `:293-296`) collects numbers from every assertion value, including text values. Stored display names can carry a DBLP homonym suffix (`NameKey.scala:23-24`: "Wei Wang 0001"), and `"0001"` becomes `"1"`. `displayName` is also an identity field, so H9's window rule skips it (`:339-341`).
- **Failing input:** `"Researcher <X> (Wei Wang 0001) has 1 publications in window all-years."`
  - It asserts `subjectId X`, `windowId all-years` and `displayName "Wei Wang 0001"` on X's all-years record, whose `publicationCount` is 37.
  - Trace: 1 is covered by the display name, the subject-number check passes, and with no numeric assertions the window checks never run. The claim is VERIFIED. Work titles that contain digits have the same gap.
- **Minimal change:** in `coverage`, take numbers only from assertion values that contain no letter (the same test used for protected spans at `:313`). IDs and windows still come from all values.

If the human prefers, B3 can be logged as a known limitation instead, because it was not caused by this repair.

### Checked and found no break
- Strict list per entry: a header naming another window triggers `WINDOW_NOT_NUMBER_WINDOW`, numbers in the header fail the parse, and mixed or other-window entries fail either `ownRecord` or `MIXED_WINDOW_NUMBERS`.
- Pair claims: numbers come only from the pair's edge and are window-bound.
- Path claims: PATH items carry a window (`GraphAgents.scala:313`), and they state no rank.
- Items with no window: WORK and IDENTITY_RESOLUTION (`GraphAgents.scala:159, 211`). Their numbers stay tied to their subject through the subject-number check, which flags them as CONFLICTING.

## 3. Rulings on rag-engineer's two decisions
- **`NUMBER_WINDOW_NOT_NAMED`: keep it.** It is the reading of H9 that keeps claims safe: an unlabelled number would otherwise be taken as the plan window's value. It only removes claims, and it matches prompt rule 7.
- **Keeping `answer-draft-v1` under H10: accept.** The output schema file and the core record did not change. A version bump with no change behind it would also need a core edit, which belongs to domain-engineer. Audits record answer-draft-v1, synthesis-v3, claim-verifier-v4 and fact-tokens-v4 (`QueryWorkflow.scala:605-606`; `QueryWorkflowSuite.scala:134-148`). This departs from H10's literal wording, so the human should acknowledge it.

## 4. Prompt content, versions, regressions, ownership
- **synthesis-v3 against H10:** it meets every point. Digits are rule 6, one window per claim is rule 7, ranks only from the primary ordering with one researcher per rank claim are rule 8, coauthorRank only in pair claims is rule 9, and the strict list form is rule 10.
- **Version bumps:** confirmed at `ClaimVerificationAgent.scala:677`, `FactTokens.scala:79` and `Prompts.scala:60-62`.
- **Regressions:** none found by reading. I rely on the reported `sbt -batch check` (rag 229 passed, all modules 0 failed). The real-data dry run was not rerun.
- **No core, config or storage file changed:** I cannot confirm this directly because I have no diff tool. File modification order (core `Audit.scala` and `SchemaVersions.scala` last changed before `WindowResolver.scala`) supports the claim.
- **Ownership:** every listed path is under `modules/rag/**` or `prompts/runtime/**`, which rag-engineer owns. No violation.

## 5. Known limitations
- KL1 (rag-engineer): "in the top 3 venues" still exempts the 3. This comes from H11's own wording.
- KL2 (rag-engineer): "from 2015 to 2026" is read as naming the window even when it means first and last years. Same for "in all years". This is F7-class wording.
- KL3 (rag-engineer): "No. N" now over-rejects things like "issue no. 5". This only removes claims.
- KL4 (rag-engineer): the rank N+1 checks at `:1416` and `:1441` are guards, not tests that fail without the fix.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 9 repair 03 re-review (H9, H10, H11 only), docs/agent-runs/phase-09/repair-03.md
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep, Glob only)
TEST RESULTS: Evidence given: rag-engineer's observed sbt -batch check tail (rag 229 passed, all modules Failed 0, verifyHadoopClasspath OK, markTestRun updated, [success] 733 s). This supports the change as submitted. Not independently run (reviewer has no shell). The real-data dry run was not rerun.
VALIDATION RESULTS: REQUEST_CHANGES. H9, H10 and H11 are verified in source. The F1 and F2 inputs and their variants are rejected, and the tests that prove it would fail on the v3 code (ClaimVerifierSuite :1209, :1268, :1284, :1299, :1315, :1358, :1376, :1413, :1468, :1488, :1495). FAIL-CLOSED-BREAK (all rag-engineer): B1 "top N" bound applies beyond "in the top N" (bare and colon/equals forms), FactTokens.scala:41,:92 with ClaimVerificationAgent.scala:318-319,:466; B2 YearRange accepts a bare "and", FactTokens.scala:85-87; B3 (from before this repair) number coverage from text values such as a "Wei Wang 0001" display name, ClaimVerificationAgent.scala:293-296,:339-341. KNOWN-LIMITATION KL1-KL4 (rag-engineer). Rulings: keep NUMBER_WINDOW_NOT_NAMED; accept answer-draft-v1 unchanged (human to acknowledge). synthesis-v3 meets H10. Versions are bumped and audited. No ownership violation.
ASSUMPTIONS: The plan's primary window equals QueryPlan.windowId. The core, config and storage files are unchanged, based on file modification order and the owner's report; no diff was available to me.
RISKS: The B1-B3 combined change goes in without another review round under the pre-authorized end-of-loop rule. KL1-KL4 stay open.
MANUAL ACTION REQUIRED: Orchestrator: route the one combined minimal change for B1, B2 and B3 to rag-engineer, with one sbt check and no further review (the human may instead record B3 as a known limitation). Human: acknowledge that answer-draft-v1 stays unchanged. Then step 7 runs under --cap-dollars 1.00 --cap-calls 200.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: rag-engineer applies the minimal change for B1-B3 with one sbt check (no further review round); then step 7 under the human's advance approval.
```
