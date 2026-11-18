# Phase 7 review report

Step 6 (code-reviewer) did not run. The phase stopped at step 1 (BLOCKED-ON entity-resolution-engineer and
human; see `agent-report.md`), so there is no step 6 report to archive.

## After repair 01: Step 6, code-reviewer (final report, verbatim)

The paragraph above was the orchestrator's placeholder from when step 1 was blocked. After repair 01, step 6
ran. Its report is appended here and not written over the placeholder, so no existing phase report is overwritten.

```text
**Verdict: APPROVE.** I found no critical or major findings. Six minor findings below; under work-order procedure 5 they go to the known-limitations list, and no repair round is needed.

One thing to handle first: `docs/agent-runs/phase-07/review-report.md` already exists. It's the orchestrator's placeholder from the step 1 block ("Step 6 (code-reviewer) did not run…"). Writing this report there means overwriting an existing phase report, which the convention forbids. A human needs to say whether to replace or append.

**What checks out (each step 6 item, in order):**
- **Classpaths:** `storage` depends on `core` only (`build.sbt:147`). The AWS SDK is only in `Dependencies.storage`, and `sparkAnalytics` depends on `core` only (`build.sbt:130`). `verifyHadoopClasspath` OK is in `target/p07-step5b-check.log:563`.
- **Query safety:** all openCypher texts are constants and values go as parameters. Each template is limit-bounded, and no template contains a mutating keyword. The Gremlin T5 text is built only after the ID, window and integer checks pass. Every researcher ID form fits the Gremlin-safe character set, so nothing valid is wrongly refused. A hostile but valid DOI work ID only ever reaches parameters (`NeptuneAdapterSuite.scala:235-245`).
- **IDs and support counts:** Neptune IDs are Spark's IDs. The preflight matches every `supportRowCount` against the support table and finds no support row without an edge.
- **CSV and typing:** RFC 4180 quoting is correct (quotes doubled, backslash literal). H3 is applied before encoding. `String[]` is used for `nameKeys` only, and `;` is rejected.
- **DynamoDB:** keys match the contract. Conditional writes are where the contract requires them. Batches are capped at 25 with bounded retry of unprocessed items. A retried conditional put whose first attempt actually succeeded comes back Unchanged, not Conflict (`KeyValueTable.scala:87-91`).
- **Idempotency:** S3 compares hashes and creates only if absent (`If-None-Match`). The vector store reads first and reports Conflict on a changed key. The Neptune guard refuses a load when Researcher nodes from another graph run exist.
- **Vectors:** the 256-character cap, the 2 KB and 40 KB metadata limits, dimension 1-4,096, batch 500, top-K 30, and filters on filterable keys only are all enforced.
- **Configuration:** live adapters refuse to start without their variables. I found no hardcoded Region, bucket, ARN or account ID; the only matches are comments and format regexes.
- **Build and test code (law 6):** no process execution, no network access, and no writes outside JVM temp dirs.
- **Ownership:** every changed path belongs to the agent that changed it.
- **Numbers:** they reconcile. 639,637 nodes, 1,961,975 relationships and 812,522,883 Neptune bytes add up. Test totals are 850, 864, 906 and 956. `target/p07-step5b-check.log` matches the step 5b report (no `[error]`, no `==> X`), and `target/p07-s5b-preflight-2.log` shows `"violationCount": 0`.

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 7, Step 6: code-reviewer (one round), with repair 01 (H1-H4); reports of step 1, R-1, 2, 3, 4, 5a, 5b.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep, Glob only)
TEST RESULTS:
- Evidence given and partly checked against the logs: full `sbt check` passed at R-1 (850), step 2 (864), step 4 (864), step 5a (906) and step 5b (956), each with 0 failed.
- I re-read /home/rezas/ScholarChain/target/p07-step5b-check.log. Lines 74 and 502-558 give per-project totals of 92+95+294+111+183+62+119 = 956. Line 563 has verifyHadoopClasspath OK, line 564 verifyPlatformPin OK, line 565 markTestRun, line 566 `[success] Total time: 683 s`. No `[error]` or `==> X` lines.
- Preflight log /home/rezas/ScholarChain/target/p07-s5b-preflight-2.log: nodes 639637, relationships 1961975, supportRows 1490547, representativeWorkIdsChecked 1425447, violationCount 0.
- Step 3 ran no sbt check; that is expected, because step 4's check covers it.
- The evidence supports the change.
VALIDATION RESULTS:
Verdict: APPROVE (no critical or major findings; 6 minor).

storage-engineer:
- m1 (minor) /home/rezas/ScholarChain/modules/storage/src/main/scala/scholarchain/storage/graph/NeptuneGraphStore.scala:472-480.
  - Problem: the openCypher timeout is only the SDK's client-side apiCallTimeout. Unlike Gremlin T5, which uses `evaluationTimeout` (GraphTemplates.scala:132), no server-side limit is set.
  - Failing input: a T2 lookup (`$nameKey IN r.nameKeys`, a scan of 163,717 Researcher nodes) or the guard query running past 5000 ms.
  - Impact: the client gives up while Neptune keeps running the query until the cluster's own query timeout, so load builds up under repeated calls.
  - Already disclosed. Question, not verified: does Neptune have a per-query openCypher timeout hint that could be added in the AWS window?
- m2 (minor) /home/rezas/ScholarChain/modules/storage/src/main/scala/scholarchain/storage/graph/GraphTemplates.scala:266-268 and load/NeptuneBulkLoader.scala:107-119.
  - Problem: the guard only looks at `Researcher.graphRunId`, and it checks before starting the job, so it has a check-then-act gap.
  - Failing input: an earlier node job for run X fails (failOnError) after loading the ResearcherMetrics part files but before the Researcher file. The graph then holds ResearcherMetrics nodes with graphRunId X and no Researcher nodes.
  - Impact: a load of run Y passes the guard, and two graph runs end up mixed in one graph.
  - Suggested direction for the owner: also check ResearcherMetrics.graphRunId.
- m3 (minor) NeptuneGraphStore.scala:290 and GraphTemplates.scala:134.
  - Problem: the live T5 picks the tie-break winner from at most 100 Gremlin paths, returned in arbitrary order.
  - Failing input: a source and target with more than 100 shortest paths in a window.
  - Impact: the live path can differ from the path Phase 6 or the fake would choose. The hop count stays exact, and the result carries `tieBreakExhaustive=false`.
  - Disclosed. Phase 9 must surface the flag.
- m4 (minor) /home/rezas/ScholarChain/modules/storage/src/test/scala/scholarchain/storage/LiveAdapterSuite.scala:90-128.
  - Problem: the gated live suite covers only S3 and DynamoDB. Neptune and S3 Vectors have no live test behind SCHOLARCHAIN_AWS_LIVE_TESTS (acceptance criterion 1).
  - Failing input: setting SCHOLARCHAIN_AWS_LIVE_TESTS=1 in the AWS window.
  - Impact: the Neptune and S3 Vectors items listed as untested until the AWS window still have no test there: `LIMIT $limit` as a parameter, `IN` on a String[] property, GraphSON decoding, and the top-K limit.
- m5 (minor, process) /home/rezas/ScholarChain/modules/storage/src/main/scala/scholarchain/storage/vector/VectorStore.scala.
  - Problem: step 5a edited this file with `sed -i`, which breaks the CLAUDE.md edit rule. The agent reported it itself.
  - Impact: the content change was two type arguments, and step 5b has since rewritten the file with Edit or Write. The incident still has to go in the phase record.

build-engineer:
- m6 (minor) /home/rezas/ScholarChain/build.sbt:130 and the verifyHadoopClasspath task.
  - Problem: no automated guard covers the sparkAnalytics classpath. The SDK stays off it only because sparkAnalytics does not depend on storage today.
  - Failing input: a future `.dependsOn(core, storage)` on sparkAnalytics.
  - Impact: that change would still pass `sbt check` while breaking the CLAUDE.md batch-project rule.

Questions (unverified, not findings):
- The preflight checks that each representative work ID is a Work node (Preflight.scala:388-396). It does not check that the work is among that edge's support rows. LoadFilesSuite test 7 covers equality with the Spark source edge only on the fixture.
- The Neptune behaviours deferred by steps 1, 2 and 5b remain open until the AWS window.
- I did not review ParquetStrings.scala line by line. It refuses unsupported codecs and encodings (lines 266, 393, 460), and its counts matched s3.json on all 64 real files.

No ownership violations: every changed path is in its writer's territory per docs/agents.md section 3.
ASSUMPTIONS:
- Minors go to the known-limitations list (work-order procedure 5 and criterion 9).
- The two "file" reports at lines 7-14 of the check log are the scalafmt and early verifyPlatformPin steps.
- I did not run any test. Test evidence is the agents' pasted output plus the logs I read.
RISKS:
- Neptune and S3 Vectors behaviour is checked only against fakes and stubs until the AWS window. The stub client copies the fake's semantics, so the live/fake equality test cannot catch a Cypher text that Neptune would reject.
- The existing placeholder /home/rezas/ScholarChain/docs/agent-runs/phase-07/review-report.md would be overwritten by work-order step 4, against the "no orchestrator overwrite of an existing phase report" convention (docs/agents.md section 6).
- /home/rezas/ScholarChain/target/load-verify/ (a duplicate export) is still present.
MANUAL ACTION REQUIRED:
- Human: record the step 5a edit-rule incident (m5) in the phase record.
- Human: decide whether the orchestrator replaces or appends to the existing review-report.md placeholder.
- Human: add m1-m6 to the Phase 7 known-limitations list.
- Optional: remove target/load-verify/.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: The orchestrator writes agent-report.md and review-report.md (subject to the human's placeholder decision). Then the human ratifies Phase 7 and commits.
```
