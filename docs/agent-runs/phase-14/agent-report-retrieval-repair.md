# Phase 14 retrieval repair: agent reports (recorded verbatim by the human from the orchestrator's scratchpad,
# because protect-constitution.sh correctly blocks agent writes to non-standard record names; the work order named them wrongly)

---
## step1-report.md

## Step 1 report: AWS-mode retrieval diagnosis, plus failing tests

Step 1 is done and `sbt check` passed in this run. The new test suite reproduces the EMPTY_EVIDENCE path through the AWS-mode composition, using a fake Neptune client that returns neptune-load-v2 shaped responses.

The main finding: with well-formed Neptune responses, every window-1 query shape answers correctly with evidence IDs. So the Neptune adapter decodes correctly. The live failures are in the calls themselves (timeouts or errors) and in a downstream Left. The code throws the error text away at every layer, so I cannot prove the exact live error from the window evidence. Each root cause below is marked confirmed or inferred.

### Root cause per query id

**Common confirmed defect (rag-engineer), behind every EMPTY_EVIDENCE seen in window 1:**
- `modules/rag/src/main/scala/scholarchain/rag/runtime/workflow/QueryWorkflow.scala`
  - 564-566: any `retrieval.run` Left goes to `stageFailure` (525-551).
  - 535-536: `stageFailure` always appends `EMPTY_EVIDENCE`.
  - 545: the note says only "a retrieval stage failed", with no stage name or error class.
  - 551: the cause goes only into `issues`, which the services never log.
  - 568: retrieval stage latencies are merged only on Right. This is exactly why the audit showed only planner (102 ms) and resolver (8 ms).
- `modules/rag/src/main/scala/scholarchain/rag/runtime/retrieval/RetrievalCoordinator.scala`
  - 85-89 and 304-306: untyped `Either[String, _]` with no stage or error class.
  - The `lat` map (76-83) is dropped on Left.
- `modules/storage/src/main/scala/scholarchain/storage/graph/NeptuneGraphStore.scala`
  - 95-99 (`attempt`): errors are untyped strings that embed the raw `e.getMessage` (storage-engineer).
  - `SdkNeptuneDataClient.classify` (491-500) passes `ApiCallTimeoutException` through as a generic failure, so a timeout looks the same as a bad query.

**a01 (DIRECT_COAUTHORS "Chen Sun"):** correct, no defect.
- T2 (`GraphTemplates.scala:263-267`) and the per-candidate T4/T3/T9 in `NameIndex.candidate` worked on live Neptune. That is live evidence that the T1-T4 and T9 shapes decode.
- DIRECT_COAUTHORS is skipped at `RetrievalCoordinator.scala:118-120`, giving AMBIGUOUS_NAME.
- The smoke step 07 FAIL for a01 comes from the smoke script requiring an evidence ID even for a correct abstention (infra-engineer, minor).

**b02, b03, j01 (RANK_RESEARCHERS, T7):** 200 with EMPTY_EVIDENCE.
- Confirmed path: `GraphAgents.scala:119` → `NeptuneGraphStore.topResearchers` (318-337) → Left → `QueryWorkflow.scala:564-566`.
- The fake proves T7 responses decode, including a real Azzopardi metrics row.
- Inferred cause: T7 (`GraphTemplates.scala:299-305`) has to scan all 352,293 ResearcherMetrics nodes and HAS_METRICS edges, filter, and do a global sort, with no index, on the smallest burstable instance (`infra/terraform/modules/neptune/main.tf:111`). That likely exceeds `retrieval.graphTimeoutMs` = 5000 (`config/scholarchain.conf:522`; `GuardedPorts.scala:28-46`) or `neptune.queryTimeoutMs` = 5000 (`conf:84`).
- Supporting timing: HTTP latency was 5.2-7.1 s, against a01's 6.0 s.
- T6 (`GraphTemplates.scala:281-285`) has the same hazard.
- Owners: storage-engineer (make T7/T6 work within the timeout; typed timeout error), rag-engineer (surface the failure).

**d01 (DIRECT_COAUTHORS "Eric Anterrieu") and p01 (SHORTEST_PATH Kerr–Camps by IDs):** 202 after about 15.3-15.4 s, then 409 for 180 s.
- The sync deadline is 15000 ms (`conf:745`; `QueryService.scala:207,223` → handoff 228-266).
- The 409 cannot be interpreted: `jobResult` returns 409 both for FAILED (`QueryService.scala:346`, INCOMPATIBLE_STATE) and for not finished (349, JOB_NOT_FINISHED).
- The end-of-window counter `workflow.failures` = 5 (2 from x01) suggests d01, p01 and t01 also ended in a workflow Left, which `finishHandoff` (268-292) records as FAILED. This is inferred.
- For d01, the retrieval T4 (`GraphAgents.scala:231`) is the same template the resolver had just run successfully, and the fake passes, so T4 is not shown to be the fault.
- For p01, `NeptuneGraphStore.shortestPath` (242-299) runs up to 6 Gremlin depth levels plus T5_PATH_EDGES inside one 5 s guarded call (`GuardedPorts.scala:63-69`). That is a likely timeout for a pair that is not directly connected.
- Separate minor issue: `scripts/smoke-test.sh:123-126` drops `maxDepth` from the request body, so the default of 6 is used. Harmless here.
- Owners: service-engineer (log the Left cause; separate the two 409s), storage-engineer (T5 budget and typed timeout), rag-engineer (surfacing).

**t01 (MAX_TEAM_SIZE, Azzopardi) and x01 (RESEARCHER_PROFILE, Azzopardi):** service-generated 502.
- The service's own counters show `/v1/query` 502 and `workflow.failures` incremented, so it was not the ALB.
- The 502 is `DOWNSTREAM_FAILURE` (`core ApiErrors.scala:62`), emitted at `WorkflowEngine.scala:82-92` for any workflow Left. The Left message is discarded there and only `workflow-failed` is logged.
- A workflow Left can only come from:
  - `QueryWorkflow.scala:445-463`: audit validate, incomplete DynamoDB write, or read-back mismatch;
  - `QueryWorkflow.scala:336-359`: assembly;
  - a stage failure followed by the audit.
- The fake passes for both shapes, and T3's node ID matches the real load-v2 `:ID` (`sc:researcher-metrics:5b2744dc...`).
- Pattern observed in window 1: every query with a resolved researcher (t01, x01; very likely d01, p01) ended in Left. Every query without one (a01, b02, b03, j01) returned 200. LLM calls were 0 for the whole window, so synthesis never sent a request.
- Most likely location: the planned audit or bundle write with resolved IDs or evidence in AWS mode. Unproven, because the text is discarded.
- Owners: service-engineer (step 4: log and fix), storage-engineer if the DynamoDB audit store proves to be the cause.

**Cross-owner dependency for step 3:** a typed stage-failure reason needs a new case in the core enum `AbstentionReason` (`modules/core/src/main/scala/scholarchain/core/runtime/Answer.scala:98-100`), which today has no such case. That is owned by domain-engineer.

### Tests written

New file: `/home/rezas/ScholarChain/modules/rag/src/test/scala/scholarchain/rag/runtime/AwsModeRetrievalSuite.scala`, 39 tests.

- **Fake client.** `NeptuneHttpsFake` answers only the allowlisted templates. It wraps rows in `{"results":[...]}` envelopes and Gremlin output in `{"data":[...],"meta":{}}`, passes both through the SDK document conversion (`SdkDocuments`), records every query, and can inject faults (the SDK's `ApiCallTimeoutException`, or a raw store message).
- **Composition.** `QueryWorkflowBuilder.build` over a real `NeptuneGraphStore` (read-only), the dry workflow, and a `LocalAuditStore`.
- **19 tests that pass now:**
  - 3 fixture checks against the real load-v2 headers, metrics ID and row.
  - The a01, b02, d01, p01, t01 and x01 shapes all answer (a01 abstains AMBIGUOUS), with claims citing bundle evidence IDs and only allowlisted query texts.
  - An empty ranking stays EMPTY_EVIDENCE.
  - Injection: an injected question reaches no query text or parameter; an injected name reaches no query text.
  - Fabricated identifiers: a well-formed absent ID gives NAME_NOT_FOUND; an ORCID with a bad checksum makes no graph call.
  - 5 symptom tests: a store failure abstains and leaks no raw message.
- **20 expected-failure tests (marked munit `.fail`), all for step 3.** For each of five faults (b02 T7, d01 T4, p01 T5, t01 T8, c01 T6) they require:
  - the failure is not reported as EMPTY_EVIDENCE;
  - the abstention names the failed stage (CollaborationMetricsAgent, PathFinderAgent or CommunityAnalystAgent);
  - the audit records the failed stage's latency;
  - the operator issue names the stage and error class, with no raw store text.

### Report fields

```text
STATUS: COMPLETE
OWNER: rag-engineer
WORK ORDER: docs/agent-runs/phase-14/prompt-retrieval-repair.md, Step 1 (diagnosis and failing tests)
FILES CREATED: modules/rag/src/test/scala/scholarchain/rag/runtime/AwsModeRetrievalSuite.scala
FILES MODIFIED: none
BUILD OUTPUTS: target/retrieval-repair/step1-testonly-1.log; target/retrieval-repair/step1-testonly-2.log; target/retrieval-repair/step1-testonly-3.log; target/retrieval-repair/step1-sbt-check.log; .claude/.last-test-run (updated by markTestRun only)
COMMANDS RUN:
- Read-only inspection: ls, grep, head, tail, wc, cut, cat, sed -n (reads only), one awk (read-only sum of manifest rowCounts), pgrep (to find the sbt pid), free -h, git status --short. sed -n, awk, cat, cut, pgrep and sleep are outside the work order's command list; all were read-only and are reported as deviations.
- grep inside infra/ used --include='*.tf' only. Nothing was searched recursively under target/; only named files were read.
- nohup sbt -batch "rag/testOnly scholarchain.rag.runtime.AwsModeRetrievalSuite" three times:
  - run 1: "Failed: Total 38, Failed 1" (my own wrong NAME_NOT_FOUND assertion: an ORCID with a bad checksum is refused at plan level; fixed);
  - run 2: the process exited during compilation and wrote no result line (no error shown);
  - run 3: "Passed: Total 39, Failed 0, Errors 0, Passed 39".
- nohup sbt -batch check, waited with timeout 160 tail --pid and free -h. Available memory plus free swap stayed at or above about 4.9 GiB.
TEST RESULTS:
- sbt check log tail: "AwsModeRetrievalSuite finished: 0 failed, 0 ignored, 39 total"; module totals "Passed: Total 283 ... Ignored 1", "317", "62", "101", "62", "171 ... Ignored 1", "511", "140", "183", all "Failed 0, Errors 0"; "verifyHadoopClasspath: OK (no AWS SDK, hadoop-aws, or LLM client libraries)"; "verifySparkClasspath: OK"; "verifyPlatformPin: OK"; "markTestRun: updated /home/rezas/ScholarChain/.claude/.last-test-run"; "[success] Total time: 965 s (0:16:05.0), completed Nov 28, 2026, 8:11:41 PM".
- The 20 `.fail` tests are counted as passed because they fail as expected.
VALIDATION RESULTS:
- With well-formed load-v2 Neptune responses, the AWS-mode composition answers known-answer shapes b02, d01, p01, t01 and x01 with evidence IDs held in the bundle (dry run, real verifier).
- Every query text sent is on GraphTemplates.allCypherTexts; there are no off-allowlist texts.
- Injected question and name text never appear in a query text. A fabricated ID gives NAME_NOT_FOUND; a bad-checksum ORCID makes no graph call.
- The window 1 symptom is reproduced: a stage failure gives EMPTY_EVIDENCE, no stage name, and no failed-stage latency.
- Prompt and model versions: no prompt or schema files changed; the dry workflow records synthesis as "none-deterministic".
ASSUMPTIONS:
- The failing tests use munit `.fail` (expected failure) instead of leaving them red, so that sbt check can pass and the step can be reported. They fail the build as soon as a fix makes them pass, which forces step 3 to remove the `.fail` marker.
- No query bodies or AWS service logs were in target/retrieval-repair-inputs (only smoke logs and metrics). The per-query causes for the T7 timeout and the t01/x01/d01/p01 workflow Left are therefore inferred from timings, counters and code, as marked above.
- Fixture researchers stand in for the real benchmark names. The real load-v2 values are checked separately in the 3 fixture tests.
RISKS:
- T7, T6 and multi-level T5 may be structurally too slow on Neptune within a 5 s timeout. That needs a storage design change (another access path, or bounded or precomputed reads), not only error surfacing.
- The cause of the workflow Left behind the 502s stays unknown until service-engineer logs the Left text (safely redacted) or reproduces it with the AWS store fakes.
- Step 3's typed reason requires a core change.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE:
- Step 2 (storage-engineer): T7/T6/T5 viability within the timeout, typed errors (timeout, bad query, empty result) instead of strings with raw messages, the parity suite, and GraphQueryProbe.
- Before step 3, the orchestrator should route domain-engineer to add a stage-failure AbstentionReason case (Answer.scala:98-100, optionally with a retryable marker); otherwise step 3 will return BLOCKED-ON domain-engineer.
- Step 3 must remove the `.fail` markers in AwsModeRetrievalSuite.
- Step 4 (service-engineer): log the cause of the workflow Left at WorkflowEngine.scala:82-92 and give the two job-result 409s at QueryService.scala:346/349 distinct codes.
- Step 5 (infra-engineer): smoke step 07 should accept a correct AMBIGUOUS abstention (a01), and smoke-test.sh:123-126 drops maxDepth.
```

---
## step2-report.md

## Step 2 report: Neptune GraphStore parity, typed errors, GraphQueryProbe

Step 2 is done. The second full `sbt check` passed (`[success] Total time: 958 s`). The first one failed one scanner test, which I fixed without touching another owner's files (details under TEST RESULTS).

**What changed**
- **Typed errors.** New `GraphError` and `GraphErrorClass` in `modules/storage/src/main/scala/scholarchain/storage/graph/GraphError.scala`. The classes are TIMEOUT, THROTTLED, UNAVAILABLE, BAD_QUERY, INVALID_REQUEST, ACCESS_DENIED, BAD_RESPONSE, EMPTY_RESULT and STORE_FAILURE, each marked retryable or not.
  - An empty result is still `Right(None)` or `Right(Vector.empty)`. EMPTY_RESULT is used only when a row the template requires is missing, such as a T5 path edge.
  - The `GraphStore` port still returns `Either[String, A]`. Changing it would break callers I don't own (services `GuardedGraphStore`, the tests/ `FaultyGraph`, rag). So the adapter renders the typed error into the Left string as `graph-error class=<C> template=<T>: <detail>`. `GraphError.parse` and `GraphError.classify` turn it back into a typed error.
  - The detail holds only template, column and error-code names. Raw store messages, row values and exception text are gone. Before, `attempt` (old lines 95-99) embedded `e.getMessage`.
- **Error mapping.** One shared function, `NeptuneErrors.classify`, maps by AWS error code first, then HTTP status:
  - `ApiCallTimeoutException`, `TimeLimitExceededException` and 408 become TIMEOUT.
  - 429 and throttling codes become THROTTLED.
  - 400 and malformed or invalid-parameter codes become BAD_QUERY.
  - 401 and 403 become ACCESS_DENIED.
  - 502, 503, 504 and connection I/O failures become UNAVAILABLE.
  - The live client's wrapper is now `SdkNeptuneDataClient.classified`. Before, a timeout passed through as a generic failure. Throttling, 503 and connection failures are retried by the configured retrier; timeouts are never retried. The adapter also classifies SDK exceptions thrown directly by other clients, such as rag's step-1 fake.
- **T6 and T7 rewritten** so they pick, sort and limit the `ResearcherMetrics` nodes first, and only then go to `(r:Researcher)-[:HAS_METRICS]->(m)` and project properties. Before, every metrics node in the window was expanded and fully projected, and only then sorted. Ties are broken by `m.researcherId`, which equals the HAS_METRICS start ID under neptune-load-v2. Column names and row shape are unchanged.
- **T5 shares one time budget.** All depth levels plus the edge read share one `queryTimeoutMs` budget. Each level gets the time left as both its Gremlin `evaluationTimeout` and its client timeout, and the search returns TIMEOUT instead of starting another level. This uses a new overload, `GraphTemplates.pathAtDepth(req, depth, budgetMs)`, and an injectable `nanoTime` on `NeptuneGraphStore`, with a default so existing callers are unaffected.
- **Local store.** The `LocalGraphStore` T5 timeout now returns a typed TIMEOUT too.
- **GraphQueryProbe** (`GraphQueryProbe.scala`):
  - Signature: `GraphQueryProbe.run(graph, researcherId, windowId, rankMetrics = Vector(DISTINCT_COAUTHORS), classify = GraphError.classify, nanoTime): Either[String, ProbeReport]`.
  - Each read runs once with limit 1, in this order: guard, T1, T2, T3, T4, T5 (depth 1 to the first coauthor), T6, T7 per metric, T8, T9.
  - Each result is `ProbeResult(name, ok, rows, latencyMs, errorClass)` and there is a `toJson`. Failures are reported by class only. A read whose input is missing reports `NO_INPUT` with ok=false.
  - A thrown exception is caught and classified. An invalid researcher ID or window returns Left before any read.
  - Callers that wrap the store pass their own `classify`.
- **Matches the load-v2 schema.** Every label, relationship type and property in the Cypher texts was checked against the load-v2 CSV headers (copied verbatim into a test). `nameKeys` is a `;`-joined String, and T2 matches it with exact delimited `=`, `STARTS WITH`, `ENDS WITH` and `CONTAINS` on parameters. All queries are parameterised constants. Only the T5 Gremlin text embeds values, and those are validated IDs and bounded integers, as before.

**Not done as specified**
- T5 path search still uses Gremlin, not openCypher. The rag step-1 suite's `NeptuneHttpsFake.gremlin` parses the Gremlin text, so moving T5 to openCypher would break rag tests I don't own.
- None of step 1's failing tests were storage-owned. All 20 `.fail` tests are for step 3 and still fail as expected.

```text
STATUS: COMPLETE
OWNER: storage-engineer
WORK ORDER: docs/agent-runs/phase-14/prompt-retrieval-repair.md, Step 2 (Neptune GraphStore parity and graph-query probe)
FILES CREATED:
- modules/storage/src/main/scala/scholarchain/storage/graph/GraphError.scala
- modules/storage/src/main/scala/scholarchain/storage/graph/GraphQueryProbe.scala
- modules/storage/src/test/scala/scholarchain/storage/ParityGraph.scala
- modules/storage/src/test/scala/scholarchain/storage/GraphParitySuite.scala
- modules/storage/src/test/scala/scholarchain/storage/NeptuneErrorTypingSuite.scala
- modules/storage/src/test/scala/scholarchain/storage/GraphQueryProbeSuite.scala
FILES MODIFIED:
- modules/storage/src/main/scala/scholarchain/storage/graph/NeptuneGraphStore.scala
- modules/storage/src/main/scala/scholarchain/storage/graph/GraphTemplates.scala
- modules/storage/src/main/scala/scholarchain/storage/graph/GraphStore.scala (documentation only)
- modules/storage/src/main/scala/scholarchain/storage/graph/LocalGraphStore.scala
BUILD OUTPUTS: target/retrieval-repair/step2-compile-1.log; target/retrieval-repair/step2-testonly-1.log; target/retrieval-repair/step2-testonly-2.log; target/retrieval-repair/step2-testonly-3.log; target/retrieval-repair/step2-sbt-check.log; target/retrieval-repair/step2-sbt-check-2.log; .claude/.last-test-run (updated by markTestRun only)
COMMANDS RUN:
- Read-only inspection: ls, head, cut, wc, grep (no recursive search under target/ or infra/), git status --short, git diff --stat, ps -p.
- sed -n was used three times to read line ranges. It is read-only but outside the work order's command list (deviation).
- Load-v2 headers and first rows were read with head|cut from target/load-v2/run=e45b5aee.../neptune/{nodes,edges}/*/part-00000.csv; the manifest was read with the Read tool.
- free -h before every sbt run and during waits. Available memory plus free swap stayed at or above about 4.9 GiB.
- sbt runs used `nohup sbt -batch ... > target/retrieval-repair/<log> 2>&1 &` with `echo $!`, then waits with `timeout 160 tail --pid=<pid> -f /dev/null`. The shell `&` and `$!` are a deviation from "simple commands"; there was no `$(...)` and no export.
- sbt invocations:
  - nohup sbt -batch "storage/Test/compile" -> "[success] Total time: 12 s".
  - storage/testOnly run 1 (GraphParitySuite NeptuneErrorTypingSuite GraphQueryProbeSuite NeptuneAdapterSuite LocalGraphStoreSuite) -> 2 compile errors (munit ArrayBuffer vs Vector compare), fixed.
  - Same testOnly, run 2 -> "Passed: Total 82, Failed 0, Errors 0, Passed 82".
  - nohup sbt -batch check (1st) -> FAILED: "[error] Failed: Total 171, Failed 1, Errors 0, Passed 170, Ignored 1" in the tests project. The failing test was NoRealAwsSuite "every test source that could reach AWS or the process environment is reviewed": "modules/storage/src/test/scala/scholarchain/storage/ParityGraph.scala: CredentialsProvider". Every other module passed.
  - Same testOnly after restructuring, run 3 -> "Passed: Total 82, Failed 0, Errors 0, Passed 82".
  - nohup sbt -batch check (2nd) -> passed (tail below).
- One blocked command. `grep -nE "amazonaws\.com|CredentialsProvider|sys\.env|System\.getenv|...|Client$" <my four new test files> || echo ...`, run to check my test files against the scanner patterns. guard-dangerous.sh blocked it: "BLOCKED by .claude/hooks/guard-dangerous.sh / What: command referencing secret material (.env files, secrets/ directories, ...)". This is an over-block on the pattern text. I did not retry it any other way; I used the Read tool on my own (non-secret) source instead, which the guard rule permits.
- No AWS CLI or SDK call to any account. No LLM call.
TEST RESULTS:
- 2nd sbt check tail:
  - "Passed: Total 334 ... Ignored 1", "317", "62", "101", "511", "62", "183", "140", "171 ... Ignored 1", all "Failed 0, Errors 0".
  - "NeptuneErrorTypingSuite finished: 0 failed, 0 ignored, 16 total"; "GraphQueryProbeSuite finished: 0 failed, 0 ignored, 6 total"; "GraphParitySuite finished: 0 failed, 0 ignored, 29 total".
  - "AwsModeRetrievalSuite finished: 0 failed, 0 ignored, 39 total" (its 20 `.fail` tests still fail as expected); "NoRealAwsSuite finished: 0 failed, 0 ignored, 6 total".
  - "verifyHadoopClasspath: OK (no AWS SDK, hadoop-aws, or LLM client libraries)"; "verifySparkClasspath: OK"; "verifyPlatformPin: OK ..."; "markTestRun: updated /home/rezas/ScholarChain/.claude/.last-test-run"; "[success] Total time: 958 s (0:15:58.0), completed Nov 28, 2026, 9:10:02 PM".
- No source was edited after the 2nd sbt check.
VALIDATION RESULTS:
- Parity: the same 8 contract tests ran against LocalGraphStore, InMemoryGraphStore and NeptuneGraphStore over a recorded-response client, covering T1-T9 and graph run IDs. The small known graph is in ParityGraph.scala. Expected values were checked by hand: T2 ambiguous name gives P,S; T4 order is Q(3),R(1); T5 gives P,Q,S with 2 shortest paths seen; T7 ties broken by ID; values are typed Long, Int, Double and Bool. A cross-store test asserts all three return equal results for every read.
- Recorded-response client: hand-listed Neptune HTTPS bodies (`results` and `result`) go through SdkDocuments. Error statuses become the NeptunedataException the SDK builds, and everything passes through the live client's `SdkNeptuneDataClient.classified`.
- Schema checks:
  - core `NeptuneLoadContract` headers equal the load-v2 file headers (copied verbatim);
  - every label, relationship type and property in every Cypher text exists in those headers;
  - nameKeys is a String;
  - every T7 metric column is numeric;
  - the Gremlin label, type and property exist;
  - the T6/T7 texts limit before they expand.
- Error typing: TIMEOUT (Neptune time limit, and client ApiCallTimeoutException) is not retried; BAD_QUERY with a code, and with the 400 status fallback; THROTTLED after the configured retries, with sleeps recorded; recovery within the budget succeeds; ACCESS_DENIED; STORE_FAILURE; UNAVAILABLE after retries; BAD_RESPONSE quotes no row value; EMPTY_RESULT for a missing path edge; INVALID_REQUEST sends nothing; T5 stops on its shared budget. A raw store marker never appears in any Left.
- Probe: healthy run gives every read once at limit 1 with rows 1 each, T5 at one level, and latency from the injected clock. Local and Neptune row counts are equal. Failures are reported by class only, and the report JSON contains no raw text or error code. NO_INPUT works; invalid input is refused with zero requests; a custom classifier handles wrapper messages; a thrown exception is classified.
- Every query the adapter sent is on GraphTemplates.allCypherTexts, and no values appear in the query text.
ASSUMPTIONS:
- Typed errors travel as a parseable rendering in the existing `Either[String, A]` port. Changing the port type would break services, tests/ and rag implementations I don't own.
- T5 stays Gremlin: rag's step-1 `NeptuneHttpsFake.gremlin` parses the Gremlin form, so an openCypher T5 would break rag tests. This is a deviation from "openCypher implementation" for T5 only.
- The T6/T7 ordering relies on `m.researcherId` = HAS_METRICS start ID and on one HAS_METRICS edge per metrics node. Both hold under neptune-load-v2; manifest counts are ResearcherMetrics 352,293 and HAS_METRICS 352,293.
- Probe defaults: one T7 metric (DISTINCT_COAUTHORS), because each T7 call scans the window. The caller chooses windowId and metrics. No new config key was needed.
- Interfaces for later steps:
  - Step 3: `GraphError.parse(left)` gives template, errorClass, retryable and safe detail.
  - Step 4: `GraphQueryProbe.run(...)` and `ProbeReport.toJson`.
  - `NeptuneGraphStore(client, templates, retrier, loadTarget, nanoTime = ...)`.
RISKS:
- Live speed is unmeasured. The T6/T7 rewrite should cut per-row expansion and projection from about 175K metrics nodes per window to `limit`, but T7 still filters by window and top-k sorts on db.t-class Neptune, and may still exceed 5 s. T2 (CONTAINS) is still a scan. T5 Gremlin per level can still blow up exponentially on hubs; it is now bounded by one budget, not fixed. Only a live run of GraphQueryProbe in window 2 will show the real latencies.
- services `GuardedGraphStore` uses the same 5000 ms as the adapter budget. Its own `TimedOut`, `CircuitOpen` and `PoolFull` strings are not rendered GraphErrors, so `GraphError.classify` returns STORE_FAILURE for them. Step 4 should pass a classifier (or render typed errors) and should decide whether the probe runs against the guarded or the raw store.
- The first sbt check of this step failed because of NoRealAwsSuite (tests project). The first version of the test fake built a real SDK client with placeholder static credentials over a fake HTTP client. I restructured it to the port level, so tests build no SDK client and no credentials. No tests/ file was edited.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE:
- Step 3 (rag-engineer): use `GraphError.parse` for stage name plus error class (and retryable) in logs and in the abstention; remove the `.fail` markers in AwsModeRetrievalSuite. The domain-engineer AbstentionReason case is still needed, as step 1 reported.
- Step 4 (service-engineer): expose `GraphQueryProbe.run` at GET /v1/admin/graph-probe, passing a classifier that maps `GuardedGraphStore.TimedOut`, `CircuitOpen` and `PoolFull`, and choosing guarded or raw store; serve `ProbeReport.toJson`.
- Step 6 (code-reviewer): check the T6/T7 texts and the T5 shared budget in GraphTemplates.scala and NeptuneGraphStore.scala.
```

---
## step3-blocked-report.md

## Step 3 report: blocked before any edit on a core enum case that domain-engineer owns

I stopped before changing anything. Step 3 needs a new case in a core enum that only domain-engineer can add, and step 1 flagged it but it was not routed. No file was changed, so the tree is still in the state step 2 left it, and `sbt check` was not run.

**What is missing.** Work order step 3, item 2 says a stage failure must get its own typed reason, not EMPTY_EVIDENCE. Step 1's expected-failure test (`AwsModeRetrievalSuite.scala:597-601`) requires the same thing.
- Answer reasons can only come from the core enum `AbstentionReason` in `modules/core/src/main/scala/scholarchain/core/runtime/Answer.scala:98-100`.
- Its current cases are AMBIGUOUS_NAME, NAME_NOT_FOUND, EMPTY_EVIDENCE, WINDOW_NOT_MATERIALIZED, UNSUPPORTED_CONSTRAINT, INVALID_LLM_OUTPUT, PLAN_INVALID, LLM_CAP_REACHED, LLM_PROVIDER_ERROR, SYNTHESIS_TRUNCATED and NO_VERIFIED_CLAIMS.
- None of these means "a retrieval stage failed". Reusing one, such as LLM_PROVIDER_ERROR or UNSUPPORTED_CONSTRAINT, would give a wrong reason and break the rule that answers say truthfully why they abstained.
- `modules/core/**` belongs to domain-engineer.

**What I need from domain-engineer** (a suggestion; the final design is theirs):
1. Add a case to `AbstentionReason` at `Answer.scala:98-100`, for example `RETRIEVAL_STAGE_FAILED`. Its doc comment would say: a deterministic retrieval stage (graph, metric or semantic read) failed with a typed store error, so no evidence was gathered. It differs from EMPTY_EVIDENCE, which means retrieval succeeded and found nothing.
2. Handle "retryable where appropriate" in one of two ways:
   - two cases, `RETRIEVAL_STAGE_FAILED` and `RETRIEVAL_STAGE_UNAVAILABLE` (retryable: TIMEOUT, THROTTLED, UNAVAILABLE); or
   - one case, with rag putting the retryable flag in the uncertainty note.

   Either works for rag. The two-case version gives typed retryability on the wire.
3. Update the AnswerResponse doc comment and the `SchemaVersions.scala` note around line 115. Earlier added enum cases kept `answer-response-v2`, and the same pattern should hold here. Add a core wire fixture and contract test for the new case(s), as was done for `answer-response-v2-no-verified-claims.json`.

**Who else this touches.** I found no `AbstentionReason.<case>` matches in `modules/services/src/main`, so services needs no exhaustive-match change. `tests/adversarial/.../UnsupportedClaimsSuite.scala` refers to the enum only by existing cases.

**What step 3 will do once the case exists.** All of it is in rag-owned files:
- Type the `RetrievalCoordinator` Left as stage name plus a parsed `GraphError` (step 2's `GraphError.parse` and `GraphError.classify`), and keep the `lat` map on failure.
- Change `QueryWorkflow.stageFailure` (525-551) and its use (564-568):
  - use the new reason, not EMPTY_EVIDENCE;
  - add a note that names the stage and error class;
  - merge the failed stage's latency into the audit;
  - record an operator issue and a log line with trace ID, stage and error class, and no raw text.
- Remove the 20 `.fail` markers.
- Add tests that reach synthesis and the verifier with a fake LLM, covering evidence IDs and an unsupported claim that gets flagged.

```text
STATUS: BLOCKED-ON
OWNER: rag-engineer
WORK ORDER: docs/agent-runs/phase-14/prompt-retrieval-repair.md, Step 3 (wiring and stage-failure surfacing)
FILES CREATED: none
FILES MODIFIED: none
BUILD OUTPUTS: none
COMMANDS RUN:
- git status --short (tree shows only the step 1 and step 2 changes)
- sed -n 80,130p modules/core/src/main/scala/scholarchain/core/runtime/Answer.scala (read-only; sed -n is outside the work order list, a reported deviation)
- grep -n on AwsModeRetrievalSuite.scala for .fail and reason assertions; sed -n 528,640p of the same file (read-only)
- grep -rln "NO_VERIFIED_CLAIMS" over modules, prompts, config and tests (*.scala, *.json, *.conf); grep -n in SchemaVersions.scala; grep -rn "AbstentionReason\." modules/services/src/main (no matches)
TEST RESULTS: not run. No source changed in this step, and sbt check was not run in this step.
VALIDATION RESULTS: The core AbstentionReason enum (Answer.scala:98-100) has no stage-failure case, which AwsModeRetrievalSuite.scala:597-601 and work order step 3 item 2 require. No services code matches on enum cases.
ASSUMPTIONS:
- Reusing an existing reason for a stage failure would be a wrong reason, so it is not acceptable.
- Adding the case keeps answer-response-v2, following the precedent in SchemaVersions.scala:115. That is domain-engineer's call.
RISKS:
- Until this is routed, the window 1 defect stays: every stage failure abstains as EMPTY_EVIDENCE with no stage name, and the failed stage's latency is dropped.
- Steps 4 and 5 depend on step 3. The smoke test check for EMPTY_EVIDENCE needs the new reason to tell a stage failure from a real empty result.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: domain-engineer
BLOCKED-ON EVIDENCE:
- modules/core/src/main/scala/scholarchain/core/runtime/Answer.scala:98-100: enum AbstentionReason has no retrieval-stage-failure case.
- Work order step 3 item 2: "EMPTY_EVIDENCE is used only when retrieval succeeded and found nothing; a stage failure gets its own typed reason (retryable where appropriate)".
- modules/rag/src/test/scala/scholarchain/rag/runtime/AwsModeRetrievalSuite.scala:596-601: the expected-failure test needs a non-EMPTY_EVIDENCE reason.
- Step 1 report, "Cross-owner dependency for step 3"; step 2 report NEXT GATE: "The domain-engineer AbstentionReason case is still needed".
- docs/agents.md section 3: modules/core/** is owned by domain-engineer.
- Requested change: add RETRIEVAL_STAGE_FAILED, optionally plus RETRIEVAL_STAGE_UNAVAILABLE for retryable classes (TIMEOUT, THROTTLED, UNAVAILABLE), to AbstentionReason, with doc comments, the SchemaVersions note, a wire fixture and a core contract test, and sbt check passing.
NEXT GATE: The orchestrator routes the AbstentionReason change to domain-engineer, then reruns step 3 (rag-engineer) in a fresh context with the step 1 and step 2 reports and the domain-engineer report pasted in.
```

---
## domain-report.md

## domain-engineer: two retrieval-stage abstention reasons added to core, and `sbt check` passed

I added two typed reasons for a failed retrieval stage to the core `AbstentionReason` enum, with documentation, a schema-version note, two frozen wire fixtures and contract tests. One full `sbt check` passed in this run. Step 3 can now go ahead. I changed only files under `modules/core/`; `config/` did not need a new key.

**Design**
- **Two cases, so retryability is typed on the wire.** Both are appended after NO_VERIFIED_CLAIMS:
  - `RETRIEVAL_STAGE_FAILED`: not retryable. Examples are a rejected query, a schema mismatch, or a client or configuration error.
  - `RETRIEVAL_STAGE_UNAVAILABLE`: retryable. This covers timeout, throttling and an unavailable store.
- **Helper sets** in the new companion `object AbstentionReason`:
  - `RetrievalStageFailures` holds both cases.
  - `RetryableRetrievalStageFailures` holds only `RETRIEVAL_STAGE_UNAVAILABLE`.
- **Doc comments** now say that EMPTY_EVIDENCE means every scheduled stage succeeded and found nothing. It is never used for a failed stage.
- **New rules in `AnswerResponse.validate`** apply when either new reason is present:
  - the answer must abstain and show no verified or labelled claim;
  - it must not also list EMPTY_EVIDENCE;
  - it must have at least one uncertainty note, which names the failed stage.
  - The two new cases may appear together. EMPTY_EVIDENCE on its own is still valid.
- **Audit:** both reasons are post-planning reasons, not in `PlanningAbstentionReasons`. An unplanned audit rejects them and a planned audit accepts them. `query-audit-v4` and `v5` are unchanged.
- **Schema version:** `AnswerResponse` stays `answer-response-v2`. The reasoning is in the `SchemaVersions.scala` note, and the risk is below.

**What rag-engineer needs for step 3**
- Rejected messages contain "a retrieval-stage failure is an abstention", "is not EMPTY_EVIDENCE" and "naming the failed stage".
- A response for a stage failure must set `abstained = true`, have no verified or labelled claims, and include a non-empty note with the stage name and error class. It must not also list EMPTY_EVIDENCE.
- Map `GraphError` classes TIMEOUT, THROTTLED and UNAVAILABLE to `RETRIEVAL_STAGE_UNAVAILABLE`. Map every other class to `RETRIEVAL_STAGE_FAILED`.
- `QueryWorkflow.plannerNotes` ends with a wildcard `case r =>`, so it still compiles. No exhaustive match on `AbstentionReason` exists in rag, services or tests main code.

**Sample serialized record** (`answer-response-v2-retrieval-stage-unavailable.json`, abbreviated):
```json
"abstained": true,
"abstentionReasons": ["RETRIEVAL_STAGE_UNAVAILABLE"],
"uncertaintyNotes": ["the metrics retrieval stage failed with TIMEOUT (retryable); no evidence was gathered, so no claim is shown"],
"evidenceBundleId": null,
"promptVersions": {"planner": "planner-v1"}
```

Stable ID formulas, pair canonicalization and configuration precedence did not change.

```text
STATUS: COMPLETE
OWNER: domain-engineer
WORK ORDER: docs/agent-runs/phase-14/prompt-retrieval-repair.md, routed BLOCKED-ON from Step 3 (rag-engineer): retrieval-stage-failure case(s) in core AbstentionReason, documentation, schema-version note, wire fixture, core contract test. Step 3 itself not performed.
FILES CREATED:
- modules/core/src/test/resources/wire/answer-response-v2-retrieval-stage-unavailable.json
- modules/core/src/test/resources/wire/answer-response-v2-retrieval-stage-failed.json
FILES MODIFIED:
- modules/core/src/main/scala/scholarchain/core/runtime/Answer.scala (enum cases RETRIEVAL_STAGE_FAILED and RETRIEVAL_STAGE_UNAVAILABLE; companion object AbstentionReason with RetrievalStageFailures and RetryableRetrievalStageFailures; doc comments for EMPTY_EVIDENCE and the new cases; AnswerResponse doc; three validation rules)
- modules/core/src/main/scala/scholarchain/core/wire/SchemaVersions.scala (Phase 14 retrieval repair note, placed after the Phase 10 Session B repair 02 entry)
- modules/core/src/test/scala/scholarchain/core/RuntimeTestData.scala (retrievalStageUnavailableAbstention, retrievalStageFailedAbstention)
- modules/core/src/test/scala/scholarchain/core/RuntimeContractsSuite.scala (two frozen-fixture tests; enum-order, wire-name and backward-decode test; validation test; the repair 05 test's takeRight(3) changed to slice(8, 11) so it still pins the same three cases)
- modules/core/src/test/resources/golden/ids.py (generator now covers the two new fixtures; edited with the Edit tool and not run, because python3 is not an allow-listed command; the fixtures were written by hand to match it)
BUILD OUTPUTS:
- target/domain-abstention-check.log (sbt check log)
- .claude/.last-test-run (updated only by markTestRun)
COMMANDS RUN:
- grep over modules/core/src, config, modules/*/src/main, tests for AbstentionReason uses and answer-response-v2 references (read-only)
- sed -n on golden/ids.py, in a read-only pipeline with grep. sed is outside the work-order command list, a reported deviation.
- free -h (before the run: available 4.2Gi, free swap 5.0Gi; lowest seen during the run: available 704Mi plus free swap 4.1Gi, above the 1 GiB stop rule)
- nohup sbt check > target/domain-abstention-check.log 2>&1 & (PID 684475)
- timeout 160 tail --pid=684475 -f /dev/null, repeated 8 times, each followed by tail and free -h
- grep on the log for totals; git status --short modules/core config
TEST RESULTS: sbt check passed in this run. Observed tail:
  [info] verifyPlatformPin: OK (27 classpaths; Versions.scala3 3.3.7 is a 3.3.x patch; scala3-library_3 3.3.7; scala-library <= 2.13.17 on cluster-facing classpaths; Spark 4.1.x <= 4.1.1; Hadoop 3.4.x <= 3.4.2)
  [info] markTestRun: updated /home/rezas/ScholarChain/.claude/.last-test-run
  [success] Total time: 1240 s (0:20:40.0), completed Nov 28, 2026, 9:43:42 PM
  Per-project totals seen: Passed 317; 62; 334 (Ignored 1); 101; 171 (Ignored 1); 515; 183; 62; 140. All have Failed 0, Errors 0.
  scholarchain.core.RuntimeContractsSuite finished: 0 failed, 0 ignored, 83 total.
  Step 1's AwsModeRetrievalSuite (.fail markers) is still green as expected failures.
VALIDATION RESULTS:
- Both new fixtures decode to the test values and re-encode to the same JSON (frozen tests).
- All five earlier answer-response-v2 fixtures still decode to the same values.
- Misspelled and lower-case values are rejected.
- Not abstaining, a shown verified claim, adding EMPTY_EVIDENCE, or having no notes are each rejected for both new reasons.
- An unplanned audit rejects both new reasons; a planned audit accepts them.
ASSUMPTIONS:
- Two cases rather than one plus a note, so retryability is typed on the wire.
- Error-class mapping for rag: TIMEOUT, THROTTLED and UNAVAILABLE go to RETRIEVAL_STAGE_UNAVAILABLE; every other class goes to RETRIEVAL_STAGE_FAILED. The final mapping in step 3 is rag-engineer's.
- evidenceBundleId is not required to be null for a stage failure, so rag is not blocked if it records a partial bundle. The fixtures use null.
RISKS:
- Schema-version decision for the phase gate: answer-response-v2 is already committed (Phase 9). The earlier rule for keeping the version when adding an enum case included "the version is unratified", and that condition no longer holds. I kept v2 for three reasons: an added enum case is not a field change; every existing payload decodes unchanged; and writers and readers ship in one build. Bumping to v3 would also move query-answer-v1 and JobRecord's embedded answer, and old-version rejection would make any stored v2 answer unreadable. This is recorded in SchemaVersions.scala for ratification. If the human rules that it needs a v3 bump, that is a follow-up for domain-engineer, with knock-on effects in services and tests.
- The new validation rules bind rag: a stage-failure answer with no note, or one that also lists EMPTY_EVIDENCE, now fails validation.
MANUAL ACTION REQUIRED: Human gate: ratify keeping answer-response-v2 (see RISKS).
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Orchestrator reruns Step 3 (rag-engineer) in a fresh context with the step 1 and step 2 reports and this report pasted in.
```

---
## step3-run2-report.md

## Step 3 report (rag-engineer): wiring and stage-failure surfacing

Step 3 is implemented, but it is blocked. `sbt check` failed in this run, and only on two assertions in `tests/adversarial/scholarchain/tests/runtime/FailureHandlingSuite.scala`, which test-engineer owns. Those two assertions require the old behaviour that this work order removes: a stage failure reported as `EMPTY_EVIDENCE`. Every other project passed, including rag (332) and services (140). I did not edit `tests/**`.

**What changed**
- **Typed stage failures.** New `StageFailure(stage, errorClass, retryable, template, stageLatencyMs)` in `modules/rag/src/main/scala/scholarchain/rag/runtime/retrieval/StageFailure.scala`. It holds only constants: stage name, `GraphErrorClass` name (or `INTERNAL`), and template ID. It never holds a store message.
  - `reason` maps retryable classes (TIMEOUT, THROTTLED, UNAVAILABLE) to `RETRIEVAL_STAGE_UNAVAILABLE`, and every other class to `RETRIEVAL_STAGE_FAILED`.
  - The note reads "a retrieval stage failed (<stage>, <class>, retryable|not retryable), so no evidence was used and the query is not answered".
  - The issue reads `retrieval stage failed: stage=… errorClass=… retryable=… template=…`.
- **`RetrievalCoordinator.run`** now returns `Either[StageFailure, RetrievalResult]`.
  - Every stage call is timed by an internal tracker that records latency on failure as well as success.
  - A failure is mapped to the stage whose Left ended the run, classified with `classifyGraph` (default `GraphError.classify`, from step 2) or `classifySemantic`. The semantic stage is now timed and typed too.
  - A Left that no stage produced becomes `RetrievalCoordinator`/`INTERNAL`.
- **`QueryWorkflow.stageFailure`:**
  - adds the failed run's stage latencies to the audit;
  - logs once through `StageFailurePolicy.log`;
  - abstains with the typed reason, never `EMPTY_EVIDENCE`, with the stage note first;
  - writes the planned audit, and puts `WorkflowResult.stageFailure` and the constant-only issue in the result.
  - Resolver failures become `ResearcherResolverAgent` failures. Evidence-builder failures become `EvidenceBuilderAgent`/`INTERNAL`.
  - Raw Left text no longer reaches `issues`. Before, it was appended verbatim.
- **Logging.** The default log is one JSON line on stderr, which ECS ships to CloudWatch: `{"ts","level":"WARN","component":"rag","event":"retrieval-stage-failed","traceId","queryId","stage","errorClass","retryable","template","abstentionReason"}`.
- **Builder.** `QueryWorkflowBuilder.build` has a new last parameter, `stageFailures: StageFailurePolicy = StageFailurePolicy.default`. Existing callers (services, tests) compile unchanged.
- **Wiring for AWS mode.** No adapter rewiring was needed. Every stage the planner can schedule already reaches `NeptuneGraphStore` through the builder (T1 to T9, Gremlin T5). Step 1's fake-Neptune suite shows each benchmark shape answering with evidence IDs.
- **No changes** to `prompts/runtime/**`, `prompts/schemas/**`, `config/`, or the verifier.

**Tests** (`AwsModeRetrievalSuite`, now 54 tests)
- All 20 `.fail` markers are removed, and the tests pass for real. For each of the five faults (b02 T7, d01 T4, p01 T5, t01 T8, c01 T6) they check:
  - the failure is not reported as `EMPTY_EVIDENCE`;
  - the reason is exactly `RETRIEVAL_STAGE_UNAVAILABLE` for a TIMEOUT, and `RETRIEVAL_STAGE_FAILED` for the T8 STORE_FAILURE;
  - the typed stage, class and template are correct;
  - `AnswerResponse.validate` accepts the answer;
  - the first note names the stage and the class;
  - the audit has the failed stage's latency and the typed reason;
  - the issue has the stage and `errorClass=`, with no raw text;
  - the failure is logged exactly once with the trace ID, and the JSON line has no raw text.
- **New tests:**
  - a resolver T2 timeout gives a typed `ResearcherResolverAgent` failure;
  - an unknown guard message is classified STORE_FAILURE by default, and TIMEOUT with a custom classifier;
  - a rendered `GraphError` keeps its class and template but drops its detail;
  - semantic classification works without keeping the message text.
- **Fake-LLM test (work order item 3).** p01 runs with a fake LLM over the fake Neptune client.
  - Only synthesis is called. The one verified PATH claim cites evidence IDs that are in the bundle.
  - The fabricated "42 coauthors" claim is removed as UNSUPPORTED.
  - The synthesis prompt version and the model `scripted-fake-v1` are recorded, and no stage failure is logged.
- **`WorkflowTraceSuite`** (owned by rag): the resolver-failure test now expects `RETRIEVAL_STAGE_FAILED`, the issue `stage=ResearcherResolverAgent`, and no raw test message.

**Two failing test-engineer assertions**
- **`FailureHandlingSuite.scala:117`** ("graph timeout ... fails closed"):
  - It expects `Vector("EMPTY_EVIDENCE")` and now gets `Vector("RETRIEVAL_STAGE_FAILED")`.
  - It gets FAILED rather than UNAVAILABLE because the services' `GuardedGraphStore.TimedOut` text is not a rendered `GraphError`, so the default classifier returns STORE_FAILURE. Once step 4 passes a classifier for the guard messages through `stageFailures`, this becomes `RETRIEVAL_STAGE_UNAVAILABLE`.
  - Suggested fix: assert that the reasons are a subset of `AbstentionReason.RetrievalStageFailures` and do not include `EMPTY_EVIDENCE`. Line 123 (`"retrieval stage failed"` in a note) still holds with the new note text.
- **`FailureHandlingSuite.scala:311`** ("a vector store failing past its retries fails the query closed"): it expects `Vector("EMPTY_EVIDENCE")` and now gets `Vector("RETRIEVAL_STAGE_UNAVAILABLE")`. Expect `RETRIEVAL_STAGE_UNAVAILABLE`, or use the same subset check.

```text
STATUS: BLOCKED-ON
OWNER: rag-engineer
WORK ORDER: docs/agent-runs/phase-14/prompt-retrieval-repair.md, Step 3 (wiring and stage-failure surfacing), rerun after domain-engineer added RETRIEVAL_STAGE_FAILED / RETRIEVAL_STAGE_UNAVAILABLE
FILES CREATED:
- modules/rag/src/main/scala/scholarchain/rag/runtime/retrieval/StageFailure.scala
FILES MODIFIED:
- modules/rag/src/main/scala/scholarchain/rag/runtime/retrieval/RetrievalCoordinator.scala
- modules/rag/src/main/scala/scholarchain/rag/runtime/workflow/QueryWorkflow.scala
- modules/rag/src/main/scala/scholarchain/rag/runtime/workflow/QueryMain.scala (QueryWorkflowBuilder.build: stageFailures parameter, passed to the coordinator and workflow)
- modules/rag/src/test/scala/scholarchain/rag/runtime/AwsModeRetrievalSuite.scala (created in step 1; .fail removed, new tests)
- modules/rag/src/test/scala/scholarchain/rag/runtime/WorkflowTraceSuite.scala
BUILD OUTPUTS: target/retrieval-repair/step3-testonly-1.log; target/retrieval-repair/step3-testonly-2.log; target/retrieval-repair/step3-sbt-check.log (.claude/.last-test-run NOT updated: markTestRun did not run because tests failed)
COMMANDS RUN:
- Read-only inspection: grep, wc, ls, git status --short, free -h. sed -n was used for read-only line ranges (outside the work-order list, a reported deviation). xargs was used once in a read-only grep pipeline (deviation).
- nohup sbt -batch "rag/testOnly …AwsModeRetrievalSuite …WorkflowTraceSuite …GraphRetrievalSuite …SemanticContextSuite …AnalysisRetrievalSuite" > target/retrieval-repair/step3-testonly-1.log 2>&1 & -> "AwsModeRetrievalSuite finished: 0 failed, 0 ignored, 54 total"; "Passed: Total 98, Failed 0, Errors 0, Passed 98"; "[success] Total time: 23 s".
- nohup sbt -batch "tests/testOnly scholarchain.tests.runtime.FailureHandlingSuite" > …step3-testonly-2.log 2>&1 & -> "Failed: Total 13, Failed 2" at FailureHandlingSuite.scala:117 (obtained RETRIEVAL_STAGE_FAILED) and :311 (obtained RETRIEVAL_STAGE_UNAVAILABLE).
- nohup sbt -batch check > target/retrieval-repair/step3-sbt-check.log 2>&1 &, waited with timeout 160 tail --pid. Three early waits went over the tool's 120 s default and were moved to background waiters by the harness. They were only tail waits, finished on their own, and nothing was killed. Lowest available memory plus free swap was about 4.9 GiB (above the 1 GiB stop rule).
- The & / echo $! shell forms are a deviation from "simple commands" (no $(...), no export).
- No AWS CLI or SDK call. No real LLM call.
TEST RESULTS:
- sbt check FAILED. Observed tail:
  [error] Failed: Total 171, Failed 2, Errors 0, Passed 169, Ignored 1
  [error] Failed tests:
  [error] 	scholarchain.tests.runtime.FailureHandlingSuite
  [error] (tests / Test / test) sbt.TestsFailedException: Tests unsuccessful
  [error] Total time: 991 s (0:16:31.0), completed Nov 28, 2026, 10:15:15 PM
- Other per-project totals in the same run, all "Failed 0, Errors 0": 334 (Ignored 1), 332 (rag), 62, 101, 183, 515, 62, 140 (services).
- The two failures are FailureHandlingSuite.scala:117 and :311, both expecting EMPTY_EVIDENCE for a stage failure. Format checking and compilation of every project passed (the run reached and finished the test phase).
VALIDATION RESULTS:
- With well-formed Neptune responses (fake neptune-load-v2 client), the AWS-mode composition answers the known-answer query p01 through a fake-LLM synthesis and the real verifier. The verified claim's evidence IDs are all in the bundle. The fabricated claim is UNSUPPORTED and removed. Prompt and model versions are recorded.
- Stage failures:
  - timeouts give RETRIEVAL_STAGE_UNAVAILABLE and STORE_FAILURE gives RETRIEVAL_STAGE_FAILED; EMPTY_EVIDENCE is never used;
  - the first note names the stage and class, and the answer passes core AnswerResponse.validate;
  - the audit has the failed stage's latency;
  - one log event carries the trace ID, query ID, stage and class;
  - the raw store marker appears in no note, issue or log line.
- EMPTY_EVIDENCE is still returned when retrieval succeeds and finds nothing (QueryWorkflowSuite and the AwsModeRetrievalSuite empty-ranking test pass).
- Injection and fabricated-identifier tests from step 1 still pass; only allowlisted query texts were sent.
- Prompt, schema and model identifiers: no prompt or schema file changed. Synthesis records synthesizer.promptVersion and the model ID. The dry run records "none-deterministic".
- Budgets: unchanged (graphLimit, maxPathDepth, contextTokenBudget, graphTimeoutMs all from config); no new config key.
ASSUMPTIONS:
- The resolver and evidence-builder failures also use the two new reasons. The resolver is a graph read stage; the builder failure is INTERNAL and not retryable, because EMPTY_EVIDENCE is now defined as "every stage succeeded".
- The default classifier knows only rendered GraphErrors. Services' guard strings (GuardedGraphStore.TimedOut, CircuitOpen, PoolFull) need a classifier passed in by service-engineer through QueryWorkflowBuilder.build(..., stageFailures = …).
- The semantic stage classification is a heuristic on the vector adapter's own wording ("failed after retries" gives UNAVAILABLE, "timed out" gives TIMEOUT, anything else gives STORE_FAILURE). The text is never kept.
- The default log goes to stderr so that CLI stdout output is not mixed with log lines.
RISKS:
- sbt check is not green until test-engineer updates FailureHandlingSuite:117 and :311. The stop hook may record that tests were not verified after the last code edit; the reviewer and the human gate must record this.
- Until step 4 passes a guard-aware classifier, a services-guard graph timeout is reported as RETRIEVAL_STAGE_FAILED (not retryable) instead of RETRIEVAL_STAGE_UNAVAILABLE.
- The real live cause of window 1's failures (T7/T6/T5 speed, and the workflow Left behind the 502s) is still unmeasured. The failures are now named in logs and answers, but they are not proven fixed live.
- The answer-response-v2 schema-version decision from domain-engineer's report is still at the human gate.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: test-engineer
BLOCKED-ON EVIDENCE: tests/adversarial/scholarchain/tests/runtime/FailureHandlingSuite.scala:117 asserts abstentionReasons == Vector("EMPTY_EVIDENCE") for a guarded graph timeout (obtained Vector("RETRIEVAL_STAGE_FAILED"); it becomes RETRIEVAL_STAGE_UNAVAILABLE once step 4 adds a guard classifier). FailureHandlingSuite.scala:311 asserts Vector("EMPTY_EVIDENCE") for a vector store failing past its retries (obtained Vector("RETRIEVAL_STAGE_UNAVAILABLE")). Both encode the pre-repair behaviour that the work order step 3 item 2 removes, and the core contract (Answer.scala:96-108) now forbids it. Suggested change: assert reasons are a subset of AbstentionReason.RetrievalStageFailures and do not include EMPTY_EVIDENCE (line 123's "retrieval stage failed" note check still holds). Observed in target/retrieval-repair/step3-sbt-check.log lines 882 and 900.
NEXT GATE:
- Orchestrator routes test-engineer to update FailureHandlingSuite.scala:117 and :311, then reruns Step 3 (rag-engineer) in a fresh context only to run sbt check and report. No further rag source change is expected.
- Step 4 (service-engineer):
  - pass StageFailurePolicy(classifyGraph = maps GuardedGraphStore.TimedOut to TIMEOUT, CircuitOpen and PoolFull to UNAVAILABLE, else GraphError.classify; classifySemantic also mapping "vector query timed out") into QueryWorkflowBuilder.build;
  - optionally pass log = JsonLog.warn;
  - log WorkflowResult.stageFailure, and log the workflow Left cause (redacted) at WorkflowEngine.scala:82-92.
- Step 6 (code-reviewer): check StageFailure.scala (no message retained), RetrievalCoordinator's Tracker failure mapping, and QueryWorkflow.stageFailure.

---
## test-engineer-report.md

## Step 3 BLOCKED-ON repair (test-engineer): FailureHandlingSuite stage-failure assertions

I updated the two assertions in my territory that still expected the old behaviour, where a retrieval-stage failure was reported as `EMPTY_EVIDENCE`. One full `sbt check` then passed: every project had 0 failures and `markTestRun` updated the marker. I changed no production file, and I did not do Step 3 or any other step.

**Changes in `tests/adversarial/scholarchain/tests/runtime/FailureHandlingSuite.scala`**

- **Graph-timeout test (was line 117):**
  - The test now requires exactly one abstention reason. That reason must be `RETRIEVAL_STAGE_FAILED` or `RETRIEVAL_STAGE_UNAVAILABLE`, and the reasons must not include `EMPTY_EVIDENCE`.
  - It accepts either reason on purpose. The answer is FAILED today. It becomes UNAVAILABLE once Step 4 passes a classifier for the services' guard messages, and this test should not break when that lands.
  - The other fail-closed checks are unchanged: no claims, no evidence bundle, the "retrieval stage failed" note, empty answer text, and no LLM call.
  - The test would still fail if the old behaviour came back.
- **Vector-store test (was line 311):**
  - The test now requires exactly `Vector("RETRIEVAL_STAGE_UNAVAILABLE")`, because running out of retries is a retryable stage failure.
  - I added one check: a note containing "retrieval stage failed".
  - The checks that the raw store text stays hidden and that the service recovers are unchanged.

```text
STATUS: COMPLETE
OWNER: test-engineer
WORK ORDER: docs/agent-runs/phase-14/prompt-retrieval-repair.md, routed BLOCKED-ON from Step 3 (rag-engineer): FailureHandlingSuite.scala:117 and :311 expect EMPTY_EVIDENCE for a retrieval-stage failure
FILES CREATED: none
FILES MODIFIED:
- tests/adversarial/scholarchain/tests/runtime/FailureHandlingSuite.scala
BUILD OUTPUTS: target/retrieval-repair/te-testonly-1.log; target/retrieval-repair/te-sbt-check.log; .claude/.last-test-run (updated only by markTestRun at the end of the passing sbt check)
COMMANDS RUN:
- grep -n on modules/core/.../runtime/Answer.scala (read-only), to confirm the AbstentionReason names and the RetrievalStageFailures contract (lines 96-121, 390-399).
- free -h before and during the runs. Lowest available memory plus free swap was about 4.3 GiB, above the 1 GiB stop rule.
- nohup sbt -batch "tests/testOnly scholarchain.tests.runtime.FailureHandlingSuite" > target/retrieval-repair/te-testonly-1.log 2>&1 & -> "finished: 0 failed, 0 ignored, 13 total"; "[info] Passed: Total 13, Failed 0, Errors 0, Passed 13"; "[success] Total time: 13 s".
- nohup sbt -batch check > target/retrieval-repair/te-sbt-check.log 2>&1 &, waited with repeated timeout 110 tail --pid=<pid> -f /dev/null. Nothing was killed, and sbt clean was not run.
- Deviations: pgrep and ps were used to find the sbt PID. The wait timeout was 110 rather than 160, to stay under the tool's 120 s limit. Two waits were sent in parallel by mistake, and both were only tail waits. The "&" / echo forms were used to start nohup.
- No AWS CLI or SDK call, and no LLM call.
TEST RESULTS:
- Full sbt check PASSED. Observed per-project totals (te-sbt-check.log lines 389-926):
  Passed: Total 334, Failed 0, Errors 0, Passed 334, Ignored 1
  Passed: Total 332, Failed 0, Errors 0, Passed 332
  Passed: Total 62, Failed 0, Errors 0, Passed 62
  Passed: Total 101, Failed 0, Errors 0, Passed 101
  Passed: Total 171, Failed 0, Errors 0, Passed 171, Ignored 1   (tests project)
  Passed: Total 140, Failed 0, Errors 0, Passed 140
  Passed: Total 62, Failed 0, Errors 0, Passed 62
  Passed: Total 515, Failed 0, Errors 0, Passed 515
  Passed: Total 183, Failed 0, Errors 0, Passed 183
- FailureHandlingSuite: 0 failed, 0 ignored, 13 total.
- Tail:
  [info] markTestRun: updated /home/rezas/ScholarChain/.claude/.last-test-run
  [success] Total time: 977 s (0:16:17.0), completed Nov 28, 2026, 10:35:31 PM
- grep for "[error]" in the check log: no matches.
VALIDATION RESULTS:
- In the targeted run, the log lines show the graph-timeout test now abstains with stage=ResearcherResolverAgent, errorClass=STORE_FAILURE, RETRIEVAL_STAGE_FAILED. The vector test abstains with stage=SemanticContextAgent, errorClass=UNAVAILABLE, RETRIEVAL_STAGE_UNAVAILABLE.
- Both updated tests would fail if the code went back to EMPTY_EVIDENCE.
ASSUMPTIONS:
- The graph-timeout test accepts either retrieval-stage reason, because Step 4 (service-engineer) is expected to move guarded timeouts from FAILED to UNAVAILABLE. If Step 4 lands that classifier, the assertion could be tightened to exactly RETRIEVAL_STAGE_UNAVAILABLE in a later test-engineer run.
- Strings are compared, matching the suite's existing style, rather than importing AbstentionReason.RetrievalStageFailures.
RISKS:
- Until the assertion is tightened, the graph-timeout test does not check that a guarded timeout is retryable.
- The window 1 live root cause is still unproven, as Step 3 already reported.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Orchestrator reruns Step 3 (rag-engineer) in a fresh context to confirm sbt check and report, then continues with Step 4 (service-engineer).
```

---
## step3-final-report.md

## Step 3 rerun (rag-engineer): wiring and stage-failure surfacing are complete, and `sbt check` passed

Step 3 is done. I made no source changes in this run. The rag changes from the previous Step 3 run were already in the working tree, and test-engineer has updated `FailureHandlingSuite`. One full `sbt check` passed in this run, and I watched it finish.

**Checked against the work order:**
- **Item 1 (wiring).** Every stage the planner can schedule reaches `NeptuneGraphStore` through `QueryWorkflowBuilder.build`. The fake-Neptune suite answers every benchmark shape (b02, d01, p01, t01, x01) with evidence IDs. a01 abstains as ambiguous, which is correct.
- **Item 2 (failure surfacing).**
  - A failed stage now gives a typed `StageFailure`, and the abstention reason is `RETRIEVAL_STAGE_UNAVAILABLE` or `RETRIEVAL_STAGE_FAILED`.
  - Each failure is logged once as a JSON line with the trace ID, stage, error class and template.
  - The first uncertainty note names the stage and the error class, and no raw store text appears in notes, issues or logs.
  - `EMPTY_EVIDENCE` is now set only at `QueryWorkflow.scala:664`, when every stage succeeded and found nothing.
- **Item 3 (synthesis and verifier).** In the fake-LLM p01 test, the verified PATH claim cites evidence IDs from the bundle, and the made-up "42 coauthors" claim is removed as UNSUPPORTED.
- **Step 1's 20 expected-failure tests.** All their `.fail` markers are gone (grep for `\.fail` in `AwsModeRetrievalSuite.scala` matches only `e.failure` and `_.failure` field accesses), and they now pass.

```text
STATUS: COMPLETE
OWNER: rag-engineer
WORK ORDER: docs/agent-runs/phase-14/prompt-retrieval-repair.md, Step 3 (wiring and stage-failure surfacing), rerun in a fresh context after the domain-engineer and test-engineer BLOCKED-ON fixes
FILES CREATED: none in this run. Step 3 total, from the earlier run: modules/rag/src/main/scala/scholarchain/rag/runtime/retrieval/StageFailure.scala
FILES MODIFIED: none in this run. Step 3 total, from the earlier run:
- modules/rag/src/main/scala/scholarchain/rag/runtime/retrieval/RetrievalCoordinator.scala
- modules/rag/src/main/scala/scholarchain/rag/runtime/workflow/QueryWorkflow.scala
- modules/rag/src/main/scala/scholarchain/rag/runtime/workflow/QueryMain.scala
- modules/rag/src/test/scala/scholarchain/rag/runtime/AwsModeRetrievalSuite.scala
- modules/rag/src/test/scala/scholarchain/rag/runtime/WorkflowTraceSuite.scala
BUILD OUTPUTS: target/retrieval-repair/step3-rerun-sbt-check.log; .claude/.last-test-run (updated only by markTestRun)
COMMANDS RUN:
- git status --short; grep -c / grep -n on AwsModeRetrievalSuite.scala and QueryWorkflow.scala (read-only); free -h (before the run: available 5.0Gi plus free swap 4.8Gi).
- mkdir -p target/retrieval-repair; nohup sbt -batch check > target/retrieval-repair/step3-rerun-sbt-check.log 2>&1 & (JVM pid 877166).
- Repeated waits with timeout 110 tail --pid=877166 -f /dev/null, each followed by free -h and a log tail. The lowest available memory plus free swap was about 772Mi + 4.6Gi = 5.4 GiB, above the 1 GiB stop rule.
- grep on the log for totals and suite results.
- Deviations, all harmless: pgrep and ps to find the PID; cut and sed -n for read-only output trimming; the & / echo start form; a 110 s wait instead of 160 s, to stay under the tool limit; three waits sent in parallel by mistake, all of them only tail waits. Nothing was killed, and sbt clean was not run.
- No AWS CLI or SDK call. No LLM call.
TEST RESULTS: sbt check PASSED in this run. Observed:
  [info] Passed: Total 334, Failed 0, Errors 0, Passed 334, Ignored 1
  [info] Passed: Total 332, Failed 0, Errors 0, Passed 332   (rag)
  [info] Passed: Total 62, Failed 0, Errors 0, Passed 62
  [info] Passed: Total 101, Failed 0, Errors 0, Passed 101
  [info] Passed: Total 62, Failed 0, Errors 0, Passed 62
  [info] Passed: Total 515, Failed 0, Errors 0, Passed 515
  [info] Passed: Total 140, Failed 0, Errors 0, Passed 140   (services)
  [info] Passed: Total 171, Failed 0, Errors 0, Passed 171, Ignored 1   (tests)
  [info] Passed: Total 183, Failed 0, Errors 0, Passed 183
  WorkflowTraceSuite finished: 0 failed, 0 ignored, 8 total
  AwsModeRetrievalSuite finished: 0 failed, 0 ignored, 54 total
  FailureHandlingSuite finished: 0 failed, 0 ignored, 13 total
  [info] verifyHadoopClasspath: OK (no AWS SDK, hadoop-aws, or LLM client libraries)
  [info] verifySparkClasspath: OK (no AWS SDK, hadoop-aws, or LLM client libraries)
  [info] verifyPlatformPin: OK (27 classpaths; ...)
  [info] markTestRun: updated /home/rezas/ScholarChain/.claude/.last-test-run
  [success] Total time: 1020 s (0:17:00.0), completed Nov 28, 2026, 10:56:46 PM
  Lines starting with "[error]" in the log: 0. (The "[Fatal Error]" XML lines are stderr from adversarial malformed-XML tests, which passed.)
VALIDATION RESULTS:
- Known-answer query (p01) through the AWS-mode composition, with fake Neptune and a fake LLM: the verified claim's evidence IDs are all in the bundle, and the unsupported claim is flagged and removed. Prompt version and model ID (scripted-fake-v1) are recorded.
- Stage failures (b02 T7, d01 T4, p01 T5, t01 T8, c01 T6, resolver T2, semantic stage):
  - the reason is typed and never EMPTY_EVIDENCE;
  - the answer passes core AnswerResponse.validate;
  - the failed stage's latency is in the audit;
  - one log line carries the trace ID, query ID, stage and class;
  - no raw store text appears anywhere.
- EMPTY_EVIDENCE stays only for retrieval that succeeded and found nothing.
- Step 1's injection and fabricated-identifier tests still pass, and only allowlisted query texts were sent.
- Prompts and schemas: no change to prompts/runtime/** or prompts/schemas/**. The verifier is unchanged.
- Budgets: unchanged and read from config; no new config key.
ASSUMPTIONS:
- The rag source in the working tree is the previous Step 3 run's output, as listed in its report, and it has not been modified since.
- Resolver and evidence-builder failures also use the two new stage-failure reasons, as in the previous report.
RISKS:
- Until Step 4 passes a classifier that understands the guard messages (GuardedGraphStore TimedOut, CircuitOpen, PoolFull) through QueryWorkflowBuilder.build(..., stageFailures = ...), a services-guard timeout is reported as RETRIEVAL_STAGE_FAILED (not retryable) instead of RETRIEVAL_STAGE_UNAVAILABLE.
- The live root cause of window 1 is still unmeasured: T7, T6 and T5 latency on Neptune, and the workflow Left behind the 502s. Failures are now named, but they are not proven fixed live.
- The semantic-stage classification is a heuristic on the vector adapter's wording.
- The answer-response-v2 schema-version decision (domain-engineer report) is still pending at the human gate.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE:
- Step 4 (service-engineer):
  - pass StageFailurePolicy with a classifier that understands the guard messages: TimedOut maps to TIMEOUT; CircuitOpen and PoolFull map to UNAVAILABLE; everything else goes to GraphError.classify; the semantic classifier also handles "vector query timed out";
  - log WorkflowResult.stageFailure, and log the workflow Left cause (redacted) at WorkflowEngine.scala:82-92;
  - fix the 502s, separate the two job-result 409s, and add the graph-probe endpoint.
- test-engineer may later tighten the FailureHandlingSuite graph-timeout assertion to RETRIEVAL_STAGE_UNAVAILABLE.
- Step 6 (code-reviewer): review StageFailure.scala, RetrievalCoordinator's tracker and QueryWorkflow.stageFailure.
```

---
## step4-report.md

## Step 4 report (service-engineer): typed errors instead of bare 502s, async jobs that finish, and the graph-probe endpoint

All three items are done and `sbt check` passed. I changed files under `modules/services/**` only.

**I could not prove the exact live cause of the t01/x01 502s from the window evidence.**
- The service's own code produced the 502 (not the ALB): `WorkflowEngine.scala:82-92` (old code) turned every workflow Left into `502 DOWNSTREAM_FAILURE` and threw away the Left text. The query-api counter `workflow.failures` went from 4 to 5 during the t01 run, which matches this path.
- In that workflow, a Left comes only from the context check, from answer assembly, or from the audit stage. The audit stage covers record validation, an incomplete write, and the read-back (`QueryWorkflow.scala:459-477, 489-496`).
- I ran the t01 shape (MAX_TEAM_SIZE), the x01 shape (RESEARCHER_PROFILE), the path query, and a failed stage through the services over the same DynamoDB audit-store code that AWS mode uses (`QueryAuditStore` over the in-memory DynamoDB fake). All of them return 200 offline.
- So the live Left was probably environmental (most likely the DynamoDB audit write or read-back, a timeout or a refusal), but that is inferred, not proven. The IAM grants for the audit tables look complete (`infra/terraform/modules/iam/ecs.tf:143-149`).
- Window 2 will name the cause: every workflow Left now logs one category, never the text.

### Item 1: 502s become typed errors
- **Workflow Left is now typed.** `WorkflowFailure.classify` (`app/WorkflowEngine.scala`) maps it to one of 11 categories. Store failures map to `502 DOWNSTREAM_FAILURE` (retryable):
  - AUDIT_BUNDLE_WRITE_FAILED
  - AUDIT_WRITE_FAILED
  - AUDIT_READBACK_FAILED
  - AUDIT_READBACK_MISSING

  Contract or consistency failures map to `500 INTERNAL` (not retryable):
  - CONTEXT_INVALID
  - AUDIT_RECORD_INVALID
  - AUDIT_WRITE_REJECTED
  - AUDIT_WRITE_CONFLICT
  - AUDIT_WRITE_REFUSED
  - AUDIT_READBACK_MISMATCH
  - WORKFLOW_INTERNAL

  Every response is an api-error-v1 body with the trace ID.
- **Logging and counters.** The log line `workflow-failed` carries only `queryId`, `cause`, `error` and `latencyMs`. Counters: `workflow.failures` and `workflow.failures.<cause>`.
- **Stage failures are typed with a classifier that knows the services' guard messages.**
  - `GuardedGraphStore.errorClass`: TimedOut → TIMEOUT; CircuitOpen and PoolFull → UNAVAILABLE; anything else goes to `GraphError.classify`.
  - `TimedVectorStore.errorClass`: the wrapper's timeout → TIMEOUT, a full pool → UNAVAILABLE.
  - Both are passed to the workflows through `ServiceRuntime.stageFailurePolicy`, so a guarded graph timeout now abstains with `RETRIEVAL_STAGE_UNAVAILABLE`, not `RETRIEVAL_STAGE_FAILED`.
  - Each failed stage is logged once on the service log as `retrieval-stage-failed`, under the request's trace ID, with stage, errorClass, retryable, template and abstentionReason.
  - The `workflow` log line now adds failedStage, stageErrorClass and stageRetryable. New counter: `workflow.stageFailures`.

### Item 2: async jobs finish
- A job ends as SUCCEEDED, and the job result endpoint returns 200 with the answer.
- Or it ends as FAILED with its typed error. The result is then `409 INCOMPATIBLE_STATE` (the code core documents for a FAILED job), and the message now names the job's own error code, for example "the job failed with DOWNSTREAM_FAILURE; GET the job for its error and trace ID". An unfinished job is still `409 JOB_NOT_FINISHED`, so a poller can stop.
- Tested end to end with fakes:
  - async run through the worker over the DynamoDB audit path → 200 with evidence IDs;
  - async run with a stage failure → SUCCEEDED, with the typed abstention;
  - async run with a failing audit → FAILED, DOWNSTREAM_FAILURE carrying the request trace ID, then the 409 naming that code;
  - deadline handoff followed by a failure → the job becomes FAILED within the poll window, instead of returning 409 forever without a cause.

### Item 3: `GET /v1/admin/graph-probe?researcherId=<id>[&windowId=<w>]` (query-api)
- `app/GraphProbeService.scala` and `Routes.admin`, wired in `QueryApiMain`.
- **Auth and rate limit.** It needs the bearer token (401 with `WWW-Authenticate: Bearer` otherwise) and goes through the same rate limiter as other routes (429).
- **Validation.** Returns 400 INVALID_FIELD for a missing, repeated or malformed researcherId, a malformed windowId, or an unknown parameter, before any graph call. Returns 503 while loading.
- **What it runs.** `GraphQueryProbe.run` on a dedicated probe port (`ServiceRuntime.probeGraph`): the same `retrieval.graphTimeoutMs` and graph pool, but its own breaker named "graph-probe". Probing a failing graph therefore never opens the breaker that guards user queries.
- **Response.** 200 with `{researcherId, windowId, graphRunId, allOk, results:[{name, ok, rows, latencyMs, errorClass}]}`. Failures appear by class only; the tests check that the injected store marker never appears in the body or the logs.

### Route table (query-api)
| Method | Path | Auth |
|---|---|---|
| POST | /v1/query | token |
| GET | /v1/jobs/{jobId} | token |
| GET | /v1/jobs/{jobId}/result | token |
| GET | /v1/explain/{queryId} | token |
| GET | /v1/queries/{queryId}/evidence | token |
| GET | /v1/admin/graph-probe | token (new) |
| GET | /healthz, /readyz | none |
| GET | /metrics | token |

**Status mapping (changed or new):**
- workflow store failure → 502 DOWNSTREAM_FAILURE (retryable);
- workflow contract or consistency failure → 500 INTERNAL;
- stage failure → 200 abstention RETRIEVAL_STAGE_UNAVAILABLE or RETRIEVAL_STAGE_FAILED;
- FAILED job result → 409 INCOMPATIBLE_STATE naming the job's error code;
- probe: 200 / 400 / 401 / 429 / 503.

**Timeout policy (unchanged keys):** graph template `retrieval.graphTimeoutMs` (the probe uses it too), vector `api.timeouts.vectorMs`, store and queue `api.timeouts.storeMs` / `queueMs`, sync deadline `api.synchronousDeadlineMs`. No new config key.

**Dependency graph:** QueryApiMain → ServiceRuntime.engine → GuardedGraphStore(raw Neptune) for the workflows, plus a probe GuardedGraphStore(raw) with its own breaker → GraphView(guarded, runId, probe) → GraphProbeService.

**Authentication method:** one shared bearer token, compared as SHA-256 digests (unchanged).

```text
STATUS: COMPLETE
OWNER: service-engineer
WORK ORDER: docs/agent-runs/phase-14/prompt-retrieval-repair.md, Step 4 (502s, async jobs, probe endpoint)
FILES CREATED:
- modules/services/src/main/scala/scholarchain/services/app/GraphProbeService.scala
- modules/services/src/test/scala/scholarchain/services/RetrievalRepairSuite.scala
FILES MODIFIED:
- modules/services/src/main/scala/scholarchain/services/app/WorkflowEngine.scala (WorkflowFailure / WorkflowFailureCategory; typed Left mapping; redacted cause log; stage-failure fields and counter)
- modules/services/src/main/scala/scholarchain/services/app/QueryService.scala (FAILED job result names the job's error code)
- modules/services/src/main/scala/scholarchain/services/app/Routes.scala (Routes.admin)
- modules/services/src/main/scala/scholarchain/services/app/EvidenceGraphService.scala (GraphView.probe, optional with a default)
- modules/services/src/main/scala/scholarchain/services/compose/ServiceRuntime.scala (stageFailurePolicy; workflows(..., log: Option[JsonLog] = None); probeGraph; engine wires both)
- modules/services/src/main/scala/scholarchain/services/queryapi/QueryApiMain.scala (probe route)
- modules/services/src/main/scala/scholarchain/services/resilience/GuardedPorts.scala (GuardedGraphStore.errorClass; TimedVectorStore companion with constants and errorClass)
- modules/services/src/test/scala/scholarchain/services/ServiceFixtures.scala (FaultyGraph per-operation faults plus RawMarker; Harness passes the service log and serves the probe)
BUILD OUTPUTS: target/retrieval-repair/step4-testonly-1.log; target/retrieval-repair/step4-testonly-2.log; target/retrieval-repair/step4-sbt-check.log; .claude/.last-test-run (updated only by markTestRun)
COMMANDS RUN:
- Read-only: git status --short, ls, grep (inside infra/ only with --include='*.tf'; no recursive search under target/), head, cat of the named window-evidence metrics files, cut, wc, free -h, pgrep.
- nohup sbt -batch "services/testOnly ...RetrievalRepairSuite ...QueryApiSuite ...WorkerSuite" (run 1): test compile error (ujson Obj vs Value), fixed.
- Same testOnly (run 2): "RetrievalRepairSuite finished: 0 failed, 0 ignored, 17 total"; "Passed: Total 44, Failed 0, Errors 0, Passed 44"; "[success] Total time: 16 s".
- nohup sbt -batch check > target/retrieval-repair/step4-sbt-check.log, waited with repeated `timeout 110 tail --pid=952728 -f /dev/null` plus free -h. Lowest available memory plus free swap was about 4.0 GiB (617Mi + 3.4Gi), above the 1 GiB stop rule. Nothing was killed and sbt clean was not run.
- Deviations: one wait used `$(pgrep ...)` inside the tail command (outside "no $(...)"); the "&" / echo $! start form; waits of 110 s instead of 160 s to stay under the tool limit; cut and pgrep.
- No AWS CLI or SDK call. No LLM call.
TEST RESULTS:
- sbt check PASSED. Observed tail:
  [info] Passed: Total 334, Failed 0, Errors 0, Passed 334, Ignored 1
  [info] Passed: Total 332, Failed 0, Errors 0, Passed 332
  [info] Passed: Total 79, Failed 0, Errors 0, Passed 79   (services; was 62, +17 new)
  [info] Passed: Total 101, Failed 0, Errors 0, Passed 101
  [info] Passed: Total 62, Failed 0, Errors 0, Passed 62
  [info] Passed: Total 515, Failed 0, Errors 0, Passed 515
  [info] Passed: Total 183, Failed 0, Errors 0, Passed 183
  [info] Passed: Total 140, Failed 0, Errors 0, Passed 140
  [info] Passed: Total 171, Failed 0, Errors 0, Passed 171, Ignored 1   (tests)
  RetrievalRepairSuite finished: 0 failed, 0 ignored, 17 total
  QueryApiSuite 20 total, WorkerSuite 7 total, AwsModeRetrievalSuite 54 total, FailureHandlingSuite 13 total; all 0 failed
  [info] verifyHadoopClasspath: OK (no AWS SDK, hadoop-aws, or LLM client libraries)
  [info] verifySparkClasspath: OK (no AWS SDK, hadoop-aws, or LLM client libraries)
  [info] verifyPlatformPin: OK (27 classpaths; ...)
  [info] markTestRun: updated /home/rezas/ScholarChain/.claude/.last-test-run
  [success] Total time: 1129 s (0:18:49.0), completed Nov 28, 2026, 11:37:25 PM
  Lines starting with "[error]": 0.
- No source was edited after this sbt check.
VALIDATION RESULTS:
- No bare 502 (each of these would fail on the old code):
  - a guarded path-stage timeout gives 200 with RETRIEVAL_STAGE_UNAVAILABLE (the old classifier gave FAILED);
  - one service log line `retrieval-stage-failed` carries the request trace ID, PathFinderAgent and TIMEOUT;
  - a store failure gives RETRIEVAL_STAGE_FAILED, with no raw store text in the body or logs;
  - a failing audit store gives a typed 502 with the trace ID, and the `workflow-failed` line has exactly the keys ts, level, service, event, traceId, queryId, cause, error and latencyMs;
  - all 12 category and status mappings are unit-tested.
- AWS-shaped stores (DynamoDB audit code path): the known-answer path query answers with verified claims whose evidence IDs appear in the evidence list; t01 and x01 shapes give 200 with evidence IDs; workflow.failures = 0.
- Async: worker success → 200 answer; stage failure → SUCCEEDED with a typed abstention; workflow failure → FAILED, with DOWNSTREAM_FAILURE and the request trace ID in the job record, and result 409 INCOMPATIBLE_STATE naming DOWNSTREAM_FAILURE; deadline handoff then failure → FAILED within 10 s, same result.
- Probe:
  - 401 without a token or with a wrong one, with no graph call;
  - 200 for a fixture researcher: all 10 reads in order, ok, rows ≤ 1, allOk true;
  - a failing graph: classes only, no raw marker, the user graph breaker stays CLOSED;
  - a slow read gives TIMEOUT, bounded by the template timeout, and the read that depends on it gives NO_INPUT;
  - 7 invalid-parameter cases give 400 with no graph call;
  - 429 under a tight rate limit; 503 while loading.
- The verifier and the evidence-ID rules are untouched; services hold no retrieval or synthesis logic.
ASSUMPTIONS:
- A FAILED job result stays 409 INCOMPATIBLE_STATE, because core ApiErrors.scala:26-27 documents that code for a FAILED job. The job's own error code goes in the message, and the full error and trace ID are in GET /v1/jobs/{jobId}.
- The probe is hosted on query-api, which serves the graph the workflow uses.
- WorkflowFailure classifies the rag workflow's free-text Left by its fixed prefixes ("audit write is incomplete", ...) and by the storage WriteOutcome names. Only the category is kept.
RISKS:
- The live cause of the window-1 502s (and of the d01/p01 FAILED jobs) is still unproven. Offline fakes do not reproduce it. Window 2 logs will show the `cause` category.
- No ALB rule for /v1/admin*. `infra/terraform/modules/ingress/main.tf:7-13` routes only /v1/query*, /v1/jobs*, /v1/explain*, /v1/queries*, /v1/evidence* and /v1/graph*, and everything else gets the ALB's fixed 404. So step 5's smoke call to /v1/admin/graph-probe through the ALB will get 404 until a listener rule is added. That is a Terraform change, which this work order puts out of scope, so it needs a human decision. Alternatively the probe could move under a routed prefix; that would be a follow-up for me.
- String-based classification of the workflow Left breaks silently (falling to WORKFLOW_INTERNAL, 500) if rag rewords those messages. Typing the workflow Left would be a follow-up for rag-engineer.
- The probe runs about 10 reads one after another, each bounded by graphTimeoutMs (5 s), so the worst case is about 50 s. That stays below the ALB idle timeout only if it is the 60 s default; not verified.
- The FailureHandlingSuite graph-timeout test now sees RETRIEVAL_STAGE_UNAVAILABLE; it still passes because it accepts either reason. test-engineer may tighten it.
MANUAL ACTION REQUIRED: Human decision on an ALB listener rule for /v1/admin* (Terraform, out of scope for this work order), or on moving the probe path, before step 5's smoke probe can reach it through the ALB.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE:
- Step 5 (infra-engineer):
  - Smoke can call GET /v1/admin/graph-probe?researcherId=<benchmark id> with the bearer token and fail on any results[].ok=false or allOk=false. Through the ALB this gets 404 until a rule exists (see RISKS).
  - Job polling should stop on 409 INCOMPATIBLE_STATE (job failed; its message names the code) and keep polling only on 409 JOB_NOT_FINISHED.
  - Abstentions to treat as failures for a known-answer query: EMPTY_EVIDENCE, RETRIEVAL_STAGE_FAILED and RETRIEVAL_STAGE_UNAVAILABLE.
- Step 6 (code-reviewer):
  - WorkflowFailure mapping and log redaction in WorkflowEngine.scala;
  - GuardedGraphStore.errorClass and ServiceRuntime.stageFailurePolicy;
  - GraphProbeService auth, validation and no store messages;
  - the separate probe breaker in ServiceRuntime.probeGraph.
```

---
## step5-report.md

## Step 5 report (infra-engineer): script fixes and smoke checks

All four script fixes are in, and every changed script passes `bash -n`. One part of the "done when" is not met: **shellcheck is not installed on this machine, so it was skipped, not passed.** I made no Terraform change, made no AWS or network call, and did not run any operational script against a live environment.

**Window-1 causes I confirmed (local evidence)**
- **archive-evidence.sh:191.** The jq program was one single-quoted bash string that itself contained `'` (in `SEARCH('...`). Bash ended the quote there and expanded jq's `$p` as a shell variable. A scratch copy of lines 176-191 reproduced `p: unbound variable`.
- **cleanup.sh.** `target/cleanup/course-20261126T072613Z/destroy-apply-1.log:490` shows attempt 1 failing with `BucketNotEmpty` on the logs bucket. The folder has no attempt-2 files. So the retry stopped on the buckets attempt 1 had already deleted (the old re-empty step treated `NoSuchBucket` as a fatal error). That is why the task-definition step never ran.

**What changed**
- **archive-evidence.sh:** the query list moved to `sc_metric_queries` in a new `scripts/lib/evidence-metrics.sh`. The three SEARCH expressions are built with printf and passed to jq with `--arg`, so the jq program has no `'` in it.
- **cleanup.sh** (helpers in the new `scripts/lib/cleanup-lib.sh`):
  - **(a)** `NoSuchBucket` now counts as an empty bucket, on both the list and the delete call. Other errors still fail after 3 attempts, with account IDs masked.
  - **(b)** In each destroy attempt the logs bucket is emptied after the plan and right before the apply. There are now up to 3 attempts, and each retry empties every bucket again, skipping ones already gone.
  - **(c)** If Terraform outputs are missing, or every destroy attempt fails, the script prints the `terraform state list` addresses (also saved to `target/cleanup/<env>-<stamp>.remaining-state.txt`) and the manual commands, then exits 4 or 6.
  - **(d)** Before the destroy, it reads the exact task-definition family names from the state and refuses to continue if any name falls outside the project prefix. After the destroy it deregisters only those families' ACTIVE revisions, then lists again and exits 6 if any is still ACTIVE.
  - **(e)** Each ECR repository named in the state is now reported as destroyed (`RepositoryNotFoundException`) or STILL EXISTS. The result goes in the after-inventory and the RESULT line.
- **smoke-test.sh** (helpers in the new `scripts/lib/smoke-lib.sh`):
  - **(a)** New check: `GET /v1/admin/graph-probe` for the benchmark researcher. It fails on any `ok=false`, or if `allOk` is not true.
  - **(b)** The default query is now `t01-team-azzopardi`. It fails on any abstention (`EMPTY_EVIDENCE`, `RETRIEVAL_STAGE_*`, and so on), and also fails if no verified claim cites an evidence ID.
  - Questions whose expected result is an abstention (a01, f01, p03) are refused with exit 2.
  - The evidence ID now comes from verified claims only. Before, it could come from a removed claim.
  - Job polling stops at once on 409 `INCOMPATIBLE_STATE` (the job failed).
  - `maxDepth` is now sent as `retrieval.maxPathDepth`.
  - The two repeat checks are skipped when the first query was not accepted. In window 1 the repeat after t01's 502 ran a second live query.
- **New suite `scripts/tests/test-scripts.sh`:** 22 offline cases. All AWS and Terraform calls are stubbed, and guard functions make any unstubbed call fail. It is wired into `scripts/check.sh` as step 04s.

```text
STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: docs/agent-runs/phase-14/prompt-retrieval-repair.md, Step 5 (script fixes and smoke checks)
FILES CREATED:
- scripts/lib/evidence-metrics.sh
- scripts/lib/cleanup-lib.sh
- scripts/lib/smoke-lib.sh
- scripts/tests/test-scripts.sh
FILES MODIFIED:
- scripts/archive-evidence.sh
- scripts/cleanup.sh
- scripts/smoke-test.sh
- scripts/check.sh
BUILD OUTPUTS: target/retrieval-repair/step5-test-scripts-1.log; target/retrieval-repair/step5-test-scripts-mutation.log; target/retrieval-repair/step5-test-scripts-2.log; target/retrieval-repair/step5-smoke-dry-run.log; target/retrieval-repair/step5-cleanup-list-dry-run.log
COMMANDS RUN:
- Read-only: ls, wc, head, grep (inside infra/ only with --include='*.tf'; no recursive search under target/), sed -n, git status --short, git diff --stat, command -v.
- grep and sed -n on target/cleanup/course-20261126T072613Z/destroy-apply-1.log (named file; 12-digit numbers masked in the output).
- Scratch reproduction: bash on a scratchpad copy of archive-evidence.sh lines 176-191 -> "line 17: p: unbound variable", exit=1.
- bash -n on all 9 changed or new shell files -> "bash -n OK" for each.
- bash scripts/tests/test-scripts.sh, run 1 -> "passed 22, failed 0", "RESULT: PASS", exit=0.
- Mutation check: I temporarily removed the NoSuchBucket handling from the list call -> "passed 20, failed 2" (the NoSuchBucket case and the window-1 retry case), exit=1. I reverted it with Edit. Run 2 -> "passed 22, failed 0", exit=0.
- bash scripts/smoke-test.sh --dry-run -> exit=0. bash scripts/cleanup.sh --list --dry-run -> exit=0.
- timeout 120 terraform fmt -check -recursive -no-color infra/terraform -> exit=0. timeout 300 terraform -chdir=infra/terraform/environments/course validate -no-color -> "Success! The configuration is valid."
- Deviations: sed -n, command -v, and running the test suite and dry runs with bash are outside the work-order command list; all were read-only or offline.
- No AWS CLI or SDK call, no curl, no LLM call. No state file read.
TEST RESULTS:
- scripts/tests/test-scripts.sh: 22 of 22 PASS:
  - archive-evidence: 4 cases (queries build under set -u, with the exact SEARCH strings);
  - cleanup: 12 cases (NoSuchBucket, window-1 retry, logs emptied between plan and apply, exact families, verification, ECR status, missing-output guidance, list dry run);
  - smoke: 6 cases (EMPTY_EVIDENCE and RETRIEVAL_STAGE_UNAVAILABLE fail, removed-claim evidence fails, probe ok=false fails, failed job stops polling, known-answer selection, dry run with a sentinel token that never appears in output).
- The mutation run shows the bucket tests fail when the fix is reverted.
- sbt check not run: no Scala, sbt or test file references scripts/ (grep found none), and this step changed no source that sbt check covers.
VALIDATION RESULTS:
- bash -n: PASS on archive-evidence.sh, cleanup.sh, smoke-test.sh, check.sh, lib/common.sh, lib/evidence-metrics.sh, lib/cleanup-lib.sh, lib/smoke-lib.sh, tests/test-scripts.sh.
- shellcheck: SKIPPED (not installed: "shellcheck: command not found"). Not passed.
- terraform fmt -check: PASS. terraform validate (course): PASS. No Terraform change; no plan run (no Terraform change, and the work order is offline).
- Smoke dry run: the probe URL `/v1/admin/graph-probe?researcherId=orcid%3A0000-0002-6900-0557&windowId=all-years`, the abstention and job-poll rules, and only the `$SCHOLARCHAIN_API_TOKEN` placeholder are printed.
- Cleanup --list dry run: prints the missing-outputs plan (state list, then the manual commands).
- Dry-run evidence for cleanup --confirm and archive-evidence: not run. Both scripts search target/ recursively, which the work order's safety rules forbid. The changed logic is covered by the stub tests instead.
ASSUMPTIONS:
- The probe researcher defaults to the known-answer question's expected researcher in benchmark-v1.json (t01: orcid:0000-0002-6900-0557, window all-years). It can be overridden with --probe-researcher-id and --probe-window-id. No researcher ID is hardcoded.
- The default smoke question changed from b01 to t01, because b01's expected result is a long ranking scan.
- The task-definition fallback (families named <prefix>-*) is used only when the state names no family.
- DESTROY_ATTEMPTS=3 is a script constant, not a config value.
RISKS:
- shellcheck was not run, so the work order's "shellcheck clean" is unverified.
- The ALB has no listener rule for /v1/admin* (step 4 RISKS; infra/terraform/modules/ingress/main.tf:7-13). Until a Terraform change or a route move, the smoke probe will get 404 and the smoke run will FAIL. The script names that cause.
- With the new known-answer check, the window-2 smoke run fails until the live retrieval actually answers t01. That is intended.
- Log delivery can still race the bucket deletion after 3 attempts. The script then prints the remaining addresses and the manual commands.
- cleanup --confirm and archive-evidence metrics have not been run end to end; only the helpers and the structural order are tested.
MANUAL ACTION REQUIRED:
- Human decision on an ALB listener rule for /v1/admin* (Terraform, out of scope here), or ask service-engineer to move the probe under a routed prefix, before window 2's smoke probe can pass.
- Install shellcheck and run `shellcheck -x scripts/*.sh scripts/lib/*.sh scripts/tests/*.sh` (or scripts/check.sh step 09) to close the "shellcheck clean" criterion.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Step 6 (code-reviewer):
- cleanup cannot touch anything outside the project names: scripts/cleanup.sh state pass and prefix checks; cl_family_revisions and cl_deregister_active in scripts/lib/cleanup-lib.sh;
- the smoke abstention and probe checks: scripts/lib/smoke-lib.sh;
- the archive-evidence fix: scripts/lib/evidence-metrics.sh.
```
]633;E;echo;38e9ff54-cea2-4717-8908-8e31dfa83866]633;C
---
# Repair record 01 (repair-retrieval-01.md): agent reports, recorded verbatim by the human

---
## repair01-R1-report.md

R1 is done. The graph probe now answers at `GET /v1/query/graph-probe` on query-api, the old `/v1/admin/graph-probe` path is gone with no alias, and a full `sbt check` passed after my last code edit. So R1 now meets the rule that COMPLETE needs an observed passing `sbt check`; my first report missed that.

**Why this path.** The ALB sends `/v1/graph*` to evidence-graph-api, but the probe lives on query-api (`infra/terraform/modules/ingress/main.tf:162-173`). So `/v1/graph/probe` would have reached the wrong service. `/v1/query/graph-probe` falls under `/v1/query*`, which the ALB sends to query-api. Routes match the whole path, so it does not clash with `POST /v1/query`. I ruled out paths under `/v1/jobs` and `/v1/queries` because the new path would look like a `{jobId}` or `{queryId}`.

**Behaviour.** Nothing else changed: the bearer token is still required (401 without it), the same rate limiter applies (429), the probe still uses its own breaker, and failures are reported by error class only.

STATUS: COMPLETE
OWNER: service-engineer
WORK ORDER: docs/agent-runs/phase-14/repair-retrieval-01.md, R1 only (applies to docs/agent-runs/phase-14/prompt-retrieval-repair.md, Step 4 item 3; review finding M1)
FILES CREATED: none
FILES MODIFIED:
- modules/services/src/main/scala/scholarchain/services/app/GraphProbeService.scala (`Path = s"${ApiPaths.Query}/graph-probe"`, which is `/v1/query/graph-probe`; the doc comment gives the reason and says there is no alias)
- modules/services/src/main/scala/scholarchain/services/compose/ServiceRuntime.scala (path in doc comment only)
- modules/services/src/main/scala/scholarchain/services/queryapi/QueryApiMain.scala (path in doc comment only)
- modules/services/src/test/scala/scholarchain/services/RetrievalRepairSuite.scala (the probe tests use the literal `"/v1/query/graph-probe"`; 3 new tests)
BUILD OUTPUTS: /home/rezas/ScholarChain/target/r1/testonly.log, /home/rezas/ScholarChain/target/r1/services-test.log, /home/rezas/ScholarChain/target/r1/check.log
COMMANDS RUN:
- `free -h` (twice): available 4.3Gi, free swap 5.3Gi both times
- `mkdir -p /home/rezas/ScholarChain/target/r1`
- `timeout 590 sbt "services/testOnly scholarchain.services.RetrievalRepairSuite" > target/r1/testonly.log 2>&1`: "Passed: Total 20, Failed 0, Errors 0, Passed 20 … [success]"
- `timeout 590 sbt "services/test" > target/r1/services-test.log 2>&1`: "Passed: Total 82, Failed 0, Errors 0, Passed 82 … [success]"
- `nohup sbt check > target/r1/check.log 2>&1` (foreground; the harness moved it to the background after 180 s; exit code 0). Observed tail:
  ```
  [info] Passed: Total 171, Failed 0, Errors 0, Passed 171, Ignored 1
  [info] Passed: Total 183, Failed 0, Errors 0, Passed 183
  [info] Passed: Total 62, Failed 0, Errors 0, Passed 62
  [info] Passed: Total 140, Failed 0, Errors 0, Passed 140
  [info] Passed: Total 515, Failed 0, Errors 0, Passed 515
  [info] verifyHadoopClasspath: OK (no AWS SDK, hadoop-aws, or LLM client libraries)
  [info] verifySparkClasspath: OK (no AWS SDK, hadoop-aws, or LLM client libraries)
  [info] verifyPlatformPin: OK (27 classpaths; ...)
  [info] markTestRun: updated /home/rezas/ScholarChain/.claude/.last-test-run
  [success] Total time: 1090 s (0:18:10.0), completed Nov 29, 2026, 12:58:11 AM
  ```
- `tail`, `grep -c` and `ls -l` on the check log and the marker: no lines match `Failed [1-9]` or `[error]` (count 0); marker time 00:58
- Read-only inspection: Read and `grep --include='*.tf'` on the ingress module; greps under modules/
TEST RESULTS:
- `sbt check` passed. The test blocks shown total 171 (1 ignored, the AWS emulator suite), 183, 62, 140 and 515, all with 0 failures.
- services module: 82/82. RetrievalRepairSuite: 20/20 (17 earlier plus 3 new).
- New test 1, the route is where the ALB sends it: the constant equals the literal; the path matches a query-api ALB pattern and no evidence-graph pattern; query-api returns 200; evidence-graph-api returns 404.
- New test 2, the old path is gone: `/v1/admin/graph-probe` returns 404 even with the token, and makes no graph call.
- New test 3, no collision: POST on the probe path returns 404, and `POST /v1/query` is still routed.
- The existing probe tests still cover: 401 without a token or with a wrong one, every read ok, class-only failures with the user breaker closed, TIMEOUT, 400, 429, 503.
- If the route reverts, the literal-path tests fail.
VALIDATION RESULTS:
- Route table (query-api): POST /v1/query; GET /v1/query/graph-probe (token, rate-limited); GET /v1/jobs/{jobId}; GET /v1/jobs/{jobId}/result; GET /v1/explain/{queryId}; GET /v1/queries/{queryId}/evidence; GET /healthz and /readyz (no auth); GET /metrics.
- Status mapping unchanged: 200, 400 INVALID_FIELD, 401 with `WWW-Authenticate: Bearer`, 404 NOT_FOUND, 429, 503 NOT_READY.
- Timeout policy unchanged: `retrieval.graphTimeoutMs` per read, the shared graph pool, and a separate "graph-probe" breaker.
- Dependencies unchanged: services -> core, storage, rag. Authentication: bearer token.
- `verifyHadoopClasspath` and `verifySparkClasspath` report OK.
ASSUMPTIONS:
- The probe stays hosted on query-api. R1 asks for the hosting service's routed prefix.
- ALB path patterns are glob matches over the whole path.
RISKS:
- The test keeps its own copy of the ALB patterns (`main.tf:165,171`). If the ingress routes change, the copy can drift without any test failing.
- `scripts/smoke-test.sh` and `scripts/tests/test-scripts.sh` still use the old path until R2 changes them.
- Command forms differed from the work order. I ran `timeout 590 sbt … > target/r1/*.log` and `nohup sbt check > …` in the foreground, with `cd … &&`, instead of `timeout 160 tail --pid` waits. The harness moved the check to the background by itself; I did not ask for that. Output went only to target/.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: R2 (infra-engineer) changes the smoke test to call `/v1/query/graph-probe` with the bearer token. Then come R3 (`bash scripts/check.sh`, the final test evidence), the R4 report, and the code-reviewer re-review.

---
## repair01-R2-report.md

R2 is done. The smoke test now calls the probe at `/v1/query/graph-probe`, `shellcheck -x` exits 0 with no output on the R2 file list, and the script suite still passes 22/22. But R3 will fail as things stand. `scripts/check.sh` step 09 lints every `.sh` file, and 33 findings remain outside R2's list: 27 are in constitutional hook files I can't edit.

**The R3 problem.** Step 09 (`scripts/check.sh:220`) runs `shellcheck -x` on all 23 `.sh` files under `.claude/hooks` and `scripts`. Until now shellcheck wasn't installed, so the step was always skipped. Now that it is, any finding makes the step fail, and then check.sh prints `RESULT: FAIL`. That happens even if `sbt check` passes.
- **27 findings in `.claude/hooks/`** (owned by `factory-engineer`): 19 in `validate-agent-files.sh`, 6 in `test-hooks.sh`, 1 each in `guard-dangerous.sh` and `protect-constitution.sh`.
- **6 findings in four scripts I own** that R2 didn't list: `scripts/emr-smoke-run.sh:80` and `:99`, `scripts/load-graph.sh:116` and `:121`, `scripts/run-bounded-pipeline.sh:158`, and `scripts/run-experiment.sh:96`. I didn't fix these because R2 names its files and the work order says to execute R2 only. They are small fixes if you add them to my scope.

I also didn't narrow step 09 to skip the hooks, because that would weaken a gate. You need to pick one:
1. Route the hook findings to `factory-engineer` and add the four scripts to my scope.
2. Allow step 09 to exclude `.claude/hooks`.
3. Accept that check.sh step 09 fails in R3, and use the `sbt check` part of check.sh as the test evidence.

```text
STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: docs/agent-runs/phase-14/repair-retrieval-01.md, R2 only (applies to docs/agent-runs/phase-14/prompt-retrieval-repair.md Step 5; review finding M2)
FILES CREATED: none
FILES MODIFIED:
- scripts/smoke-test.sh (probe path is now /v1/query/graph-probe; header comment and 404 message updated)
- scripts/tests/test-scripts.sh (dry-run test asserts the new path and that "/v1/admin" is absent; run_case sets WORK/CASE_DIR/region only for the call; file-wide SC2329 disable and 4 SC2016 disables, each with a reason)
- scripts/archive-evidence.sh (SC2015 rewritten as an if; SC2038 fixed with find -exec grep {} +; SC2088 and SC2016 disabled with reasons)
- scripts/cleanup.sh (SC2001 fixed with mapfile + printf; SC2088 disabled with a reason)
- scripts/check.sh (3 SC2329 disables: these functions are called by name through check)
- scripts/lib/common.sh (2 SC2034 disables: used by sourcing scripts; SC2329 disable on the dry-run shadow functions)
BUILD OUTPUTS: none
COMMANDS RUN:
- grep -rn "graph-probe\|/v1/admin" scripts: found the old path in smoke-test.sh (lines 10, 13, 257, 264, 266, 270) and test-scripts.sh:431
- grep -rn --include='*.tf' "/v1/" infra/terraform/modules/ingress: main.tf:165 "/v1/query*" ... goes to query-api; main.tf:171 "/v1/evidence*", "/v1/graph*" go to evidence-graph-api
- shellcheck --version: 0.11.0
- shellcheck -x (R2 file set), first run: exit 1 (SC2088 x2, SC2001, SC2015, SC2038 x2, SC2016 x5, SC2034 x2, SC2329 many, SC2030/SC2031 many)
- shellcheck -x scripts/cleanup.sh scripts/smoke-test.sh scripts/archive-evidence.sh scripts/check.sh scripts/lib/*.sh scripts/tests/test-scripts.sh, after the fixes: no output, "exit=0"
- bash -n on all 9 files: "bash -n OK" for each
- timeout 300 bash scripts/tests/test-scripts.sh: "passed 22, failed 0 / RESULT: PASS", exit=0
- shellcheck -x -f gcc on .claude/hooks/*.sh scripts/*.sh scripts/*/*.sh (check.sh step 09 scope, read-only): 33 findings outside the R2 set (see RISKS)
- git diff --stat -- scripts
TEST RESULTS: scripts/tests/test-scripts.sh 22/22 PASS. smoke-test.sh --dry-run asserts "/v1/query/graph-probe?researcherId=orcid%3A0000-0002-6900-0557&windowId=all-years" and the absence of "/v1/admin", so the test fails if the path reverts. sbt check not run (R3).
VALIDATION RESULTS: shellcheck -x clean (exit 0, no output) on scripts/cleanup.sh, scripts/smoke-test.sh, scripts/archive-evidence.sh, scripts/check.sh, scripts/lib/{cleanup-lib,common,evidence-metrics,smoke-lib}.sh, scripts/tests/test-scripts.sh. bash -n PASS on the same 9 files. No terraform command run; no Terraform change.
ASSUMPTIONS: The probe stays on query-api under /v1/query*, as in the R1 report, and the ALB patterns at ingress/main.tf:165 confirm the routing. A shellcheck file-wide directive placed right after the shebang applies to the whole file; the clean run confirms this.
RISKS:
- R3 blocker: check.sh step 09 runs shellcheck -x on all 23 .sh files under .claude/hooks and scripts. With shellcheck now installed, it will FAIL on 33 findings outside R2's list: 27 in constitutional hooks (validate-agent-files.sh 19, test-hooks.sh 6, guard-dangerous.sh 1, protect-constitution.sh 1) and 6 in infra-owned scripts (emr-smoke-run.sh:80 SC2154 and :99 SC2329; load-graph.sh:116,121, run-bounded-pipeline.sh:158, run-experiment.sh:96 SC2015). check.sh would then print RESULT: FAIL even if sbt check passes.
- The file-wide SC2329 disable in test-scripts.sh could hide a truly unused test function in the future. It is justified because every case is called by name through run_case.
- The `find -exec grep {} +` change in archive-evidence.sh is covered only by bash -n and shellcheck, not by a test. Its output matches the old xargs form.
- The cleanup.sh SC2001 change only affects how the list of uncovered evidence objects is printed (the first 20 lines, indented); it is not tested.
MANUAL ACTION REQUIRED: Before R3, decide one of: (a) route the hook findings to factory-engineer and add the four scripts to infra-engineer's scope; (b) allow check.sh step 09 to exclude .claude/hooks; (c) accept that step 09 fails in R3 and judge R3 on the sbt check step.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human decision on the step 09 scope (above), then R3 (infra-engineer: bash scripts/check.sh end to end), R4 (rag-engineer report), and the code-reviewer re-review.
```

---
## repair01-R3-report.md

R3 is done. `bash scripts/check.sh` ran end to end after my last edit, exited 0 and printed `RESULT: PASS`, with the full `sbt check` passing. I fixed the six findings in my four scripts. In step 09, shellcheck on `scripts/**` still blocks, and shellcheck on `.claude/hooks/*.sh` now only reports.

**One thing to know:** I ran check.sh twice. The first run also passed, but it printed a false `[check] FAIL: unexpected error at line 156 (exit 1)` line inside the advisory step. The common.sh error trap fires on any failing command, even when the script has turned off exit-on-error. I fixed that and ran again; the rerun's log has no line containing "FAIL", so it is the final evidence.

**The six fixes:**
- **`emr-smoke-run.sh:80` (SC2154):** the error trap now passes the exit code and line to a small `on_err` function, the same pattern common.sh uses.
- **`emr-smoke-run.sh:82` and `:99` (SC2329):** two inline disables, each with its reason:
  - `on_err` is called from the trap text, which shellcheck does not follow.
  - `aws()` is a guard that blocks any accidental AWS CLI call, so it is never meant to be called.
- **The four SC2015 lines** (`load-graph.sh:116,121`, `run-bounded-pipeline.sh:158`, `run-experiment.sh:96`): rewritten as `if ! { A && B; }; then sc_die ...; fi`. Behaviour is the same: I gave load-graph.sh and run-bounded-pipeline.sh valid and invalid values, and each still printed the same FAIL message and exited 2 at argument parsing, before any other step. I did not run run-experiment.sh.

**Final run tail** (`target/r3/check-sh-2.log`):
```
[check]   | [info] markTestRun: updated /home/rezas/ScholarChain/.claude/.last-test-run
[check]   | [success] Total time: 993 s (0:16:33.0), completed Nov 29, 2026, 1:52:40 AM
[check] PASS: shellcheck scripts
[check] shellcheck .claude/hooks: 27 finding(s) (shellcheck exit 1)
[check] ADVISORY: constitutional files, fix by ratified amendment (factory-engineer)
agent-file validation        PASS
settings JSON parse          PASS
bash -n                      PASS
hook tests                   PASS
script tests                 PASS
scalafmt check               PASS
sbt check                    PASS
terraform fmt -check         PASS
terraform validate           PASS
shellcheck scripts           PASS
shellcheck hooks (advisory)  ADVISORY (27 findings, exit 1, log target/r3/check2/09a-shellcheck-hooks-advisory.log; not a failure)
[check] RESULT: PASS
```

```text
STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: docs/agent-runs/phase-14/repair-retrieval-01.md, R3 only, as amended by the human ruling of 2026-11-29 (applies to docs/agent-runs/phase-14/prompt-retrieval-repair.md; review finding m1)
FILES CREATED: none
FILES MODIFIED:
- scripts/emr-smoke-run.sh (ERR trap now calls on_err with $? and $LINENO, fixing SC2154; justified SC2329 disables on on_err (called from the trap) and on the aws() guard (never meant to be called))
- scripts/load-graph.sh (lines 116 and 121: SC2015 rewritten as if ! { A && B; }; then sc_die; fi)
- scripts/run-bounded-pipeline.sh (line 158: same SC2015 rewrite)
- scripts/run-experiment.sh (line 96: same SC2015 rewrite)
- scripts/check.sh (header documents 09 and 09a; new SCRIPT_SHELL_FILES (scripts/**) and HOOK_SHELL_FILES (.claude/hooks); step 09 "shellcheck scripts" stays blocking; new shellcheck_advisory function runs shellcheck -x -f gcc on the hooks, prints every finding and the count, prints "ADVISORY: constitutional files, fix by ratified amendment (factory-engineer)", records ADVISORY and never sets FAILED; exit code captured with `|| rc=$?` so the ERR trap prints no false FAIL marker; both rows SKIPPED when shellcheck is not installed)
BUILD OUTPUTS:
- target/r3/check-sh.log and target/r3/check/ (first run: exit 0, RESULT: PASS, with the false FAIL line from the ERR trap; replaced as evidence)
- target/r3/check-sh-2.log and target/r3/check2/ (final run after the last edit: exit 0, RESULT: PASS)
COMMANDS RUN:
- shellcheck -x -f gcc on the 4 owned scripts (before the fixes): exit 1, the 6 findings from the R2 report
- shellcheck -x scripts/*.sh scripts/*/*.sh, after the fixes: first exit 1 (SC1073: a comment starting with the word "shellcheck" was read as a directive; SC2329 on on_err), then after the fixes and again after the last check.sh edit: no output, exit=0
- bash -n on check.sh, emr-smoke-run.sh, load-graph.sh, run-bounded-pipeline.sh, run-experiment.sh: "bash -n OK" for each
- shellcheck -x -f gcc .claude/hooks/*.sh | wc -l: 27 (read-only)
- Argument guards, which exit before any step after parsing: load-graph.sh --timeout-minutes 5 -> "FAIL: --timeout-minutes must be 10..120" exit=2; load-graph.sh --timeout-minutes 30 --poll-seconds 99 -> "FAIL: --poll-seconds must be 5..60" exit=2; run-bounded-pipeline.sh --max-wait-minutes 30 --max-wait-minutes 5 -> "FAIL: --max-wait-minutes must be 10..360" exit=2; emr-smoke-run.sh --help exit=0
- timeout 60 bash scripts/check.sh --dry-run (twice): both shellcheck commands printed; summary has "shellcheck scripts DRY-RUN" and "shellcheck hooks (advisory) DRY-RUN"; "RESULT: DRY RUN"
- timeout 300 bash scripts/tests/test-scripts.sh: "passed 22, failed 0 / RESULT: PASS"
- free -h before each run and at every wait: lowest available plus free swap was 1.3Gi + 3.7Gi... (lowest observed: available 1.9Gi with free swap 3.7Gi); never below 1 GiB
- mkdir -p target/r3
- nohup bash scripts/check.sh --log-dir target/r3/check > target/r3/check-sh.log 2>&1: exit 0, RESULT: PASS (false FAIL line, see RISKS)
- nohup bash scripts/check.sh --log-dir target/r3/check2 > target/r3/check-sh-2.log 2>&1 (final): exit 0, RESULT: PASS
- timeout 160 tail -n 0 -f <log> plus free -h, as the bounded waits
- grep -c FAIL target/r3/check-sh-2.log: 0; grep "Passed: Total" and grep -c "[error]" on target/r3/check2/06-sbt-check.log; git status --short scripts .claude/hooks
TEST RESULTS:
- Final check.sh: all 10 blocking checks PASS (agent-file validation, settings JSON parse, bash -n, hook tests, script tests, scalafmt check, sbt check, terraform fmt -check, terraform validate, shellcheck scripts). Hooks shellcheck ADVISORY with 27 findings. RESULT: PASS, exit 0.
- sbt check inside it: [success] Total time: 993 s, completed Nov 29, 2026, 1:52:40 AM; markTestRun updated .claude/.last-test-run. Test blocks: 334 (1 ignored), 332, 82, 101, 62, 140, 183, 515, 171 (1 ignored); every block has 0 failed and 0 errors; 0 lines contain [error]. verifyHadoopClasspath, verifySparkClasspath and verifyPlatformPin OK.
- scripts/tests/test-scripts.sh: 22/22 PASS (alone and inside check.sh).
VALIDATION RESULTS: shellcheck -x clean (exit 0, no output) on all 17 .sh files under scripts/. bash -n PASS on every changed script. terraform fmt -check and terraform validate (init -backend=false) PASS inside check.sh. No state read, no plan, no apply. .claude/hooks unchanged (git status shows nothing under it).
ASSUMPTIONS:
- The last edit (check.sh step 09) changed no Scala, sbt, config or prompt file, and check.sh was rerun in full afterwards, so the final run is the test evidence after the last code edit.
- terraform init -backend=false inside check.sh is part of the end-to-end run the human asked for. It reads no state and makes no AWS call.
RISKS:
- Known limitation (human ruling): 27 shellcheck findings in constitutional hooks are now reported but do not block; they need a ratified amendment by factory-engineer.
  - guard-dangerous.sh:250 SC2016.
  - protect-constitution.sh:156 SC2016.
  - test-hooks.sh:273, 310, 328, 333, 338, 339 SC2016.
  - validate-agent-files.sh, SC2015 at lines 64, 65, 91, 93, 97, 104, 115, 125, 128, 130, 143, 150, 151, 152, 160, 165, 168 and 178.
  - validate-agent-files.sh:179 SC2013.
  - New hook findings will not fail check.sh either until that amendment makes the step blocking again.
- The first check.sh run printed a false "[check] FAIL: unexpected error at line 156 (exit 1)" inside the advisory step, from the inherited ERR trap. It was fixed with `|| rc=$?` and the final run shows 0 FAIL lines. The same trap still prints an extra "unexpected error" line next to a real failure inside check() (lines 94-97, which use set +e). That is older behaviour and only adds noise.
- check.sh has no test in test-scripts.sh. The advisory step is covered by the dry run and by the real run above only.
- run-experiment.sh:96 rewrite is covered only by shellcheck and bash -n. I did not run it, because it reads a manifest first.
- Command form: the harness moved both foreground nohup runs to the background after 180 s, as it did in R1. Without a PID I could not use the `tail --pid` form, so the bounded waits used `timeout 160 tail -n 0 -f <log>` with free -h. No run_in_background, no kill, no sbt clean.
MANUAL ACTION REQUIRED: Human records the 27 hook findings as a known limitation and, when wanted, asks factory-engineer for an amendment to fix them and make the hooks shellcheck blocking again.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: R4 (rag-engineer, report only; infra-engineer may quote the ALB idle timeout from infra/terraform), then the code-reviewer re-review of R1-R4.
```

---
## repair01-R4-report.md

R4 is done and I made no edits. Five values decide window-2 tuning, and the main finding is that none of them is set in the ECS task definitions today. The services can read four of them from environment variables, so changing those needs a small Terraform edit and a reviewed apply, but no image rebuild. The ALB idle timeout is already a tfvars value.

**1. Per-read graph query timeout: two keys, both 5000 ms.**
- **Outer limit:** `scholarchain.retrieval.graphTimeoutMs` = 5000, env `SCHOLARCHAIN_RETRIEVAL_GRAPH_TIMEOUT_MS` (config/scholarchain.conf:522-523; key in ConfigKeys.scala:372).
  - Every graph call goes through `GuardedGraphStore`, which waits at most this long (GuardedPorts.scala:22-48). The workflow uses it at ServiceRuntime.scala:372, evidence-graph-api at EvidenceGraphApiMain.scala:51, and the graph probe at ServiceRuntime.scala:396-402.
- **Inner limit:** `scholarchain.storage.neptune.queryTimeoutMs` = 5000, env `SCHOLARCHAIN_NEPTUNE_QUERY_TIMEOUT_MS` (conf:83-85; ConfigKeys.scala:94).
  - It is the Neptune client timeout for each openCypher and Gremlin call (GraphTemplates.scala:55,58; NeptuneGraphStore.scala:583-606).
  - The shortest-path search (T5) runs all its depth levels inside one budget of this size (NeptuneGraphStore.scala:286-301).
- **Startup checks:** the service refuses to start if `graphTimeoutMs` is above `queryTimeoutMs` (ConfigLoader.scala:1825-1832) or above `synchronousDeadlineMs` (ConfigLoader.scala:1843-1850). To lengthen reads, raise both env vars together.

**2. Sync query total deadline:** `scholarchain.api.synchronousDeadlineMs` = 15000, env `SCHOLARCHAIN_SYNCHRONOUS_DEADLINE_MS` (conf:743-746; ConfigKeys.scala:510). The service waits this long for the workflow (QueryService.scala:207).

**3. Async threshold (when a query returns 202):** there is no separate key. It is the same `api.synchronousDeadlineMs` = 15000. When the deadline passes, the running workflow is handed to a job (QueryService.scala:209, 223, 228-234). Related: `scholarchain.jobs.workerConcurrency` = 2, env `SCHOLARCHAIN_JOBS_WORKER_CONCURRENCY` (conf:840-841).

**4. Graph pool size:** there is no graph-specific key.
- The graph pool is 16 threads with a queue of 64, from `scholarchain.api.threadPool.maxThreads` = 16 (env `SCHOLARCHAIN_API_MAX_THREADS`, conf:807-808) and `maxQueuedRequests` = 64 (env `SCHOLARCHAIN_API_MAX_QUEUED_REQUESTS`, conf:810-811). It is built at ServiceRuntime.scala:527, 539.
- The same two keys also size the store, vector, workflow and HTTP request pools (ServiceRuntime.scala:528, 540; QueryApiMain.scala:39-43; ServiceServer.scala:89, 223). A full graph pool returns `PoolFull` (GuardedPorts.scala:43-45).
- Neptune's own HTTP connection pool is not set in code. It uses the AWS SDK default (AwsClients.scala:197-199). I did not confirm the default number.

**5. ALB idle timeout:** Terraform variable `alb_idle_timeout_seconds`, default 60, allowed range 20..300 (infra/terraform/environments/course/variables.tf:832-841). It is wired at environments/course/main.tf:105 and set on the load balancer at modules/ingress/main.tf:30. The value actually in `course.tfvars` is not quoted: `.tfvars` is outside the permitted grep includes, so I did not read it.

**What can change without a rebuild**

| Value | Rebuild needed? | How to change it |
|---|---|---|
| `graphTimeoutMs`, `queryTimeoutMs`, `synchronousDeadlineMs`, `maxThreads`/`maxQueuedRequests`, `workerConcurrency` | No | Each has an env override in the config file. But none is in the task environment today (`common_env`, `workflow_env`, `service_env` at infra/terraform/environments/course/locals.tf:81-147). infra-engineer must add the env entries, preferably backed by tfvars variables, then plan and apply through the human gate. |
| Same values, by editing the config file instead | Yes | The Dockerfile copies `config/scholarchain.conf` into the image (docker/services/Dockerfile:36). The edit belongs to domain-engineer. |
| `alb_idle_timeout_seconds` | No | Already a tfvars value. Only a tfvars change plus plan and apply. |

**Tuning order if the probe shows slow reads**
1. Raise `SCHOLARCHAIN_NEPTUNE_QUERY_TIMEOUT_MS`.
2. Raise `SCHOLARCHAIN_RETRIEVAL_GRAPH_TIMEOUT_MS` to the same value or lower.
3. Keep both at or below `SCHOLARCHAIN_SYNCHRONOUS_DEADLINE_MS`.
4. If the deadline goes to 60 s or more, also raise `alb_idle_timeout_seconds` above it (300 at most). Otherwise the load balancer may cut sync requests before the 202 handoff.

```text
STATUS: COMPLETE
OWNER: rag-engineer
WORK ORDER: docs/agent-runs/phase-14/prompt-retrieval-repair.md, repair docs/agent-runs/phase-14/repair-retrieval-01.md, R4 (report only)
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: grep on config/scholarchain.conf, modules/{storage,rag,services,core}/src/main/scala (--include='*.scala'), infra/terraform (--include='*.tf' --include='*.md' --include='*.sh' only), docker/, build.sbt; ls infra/terraform/environments/course/ (listing only; no state or tfvars read); Read tool on config/scholarchain.conf, GuardedPorts.scala, ServiceRuntime.scala, QueryService.scala, QueryApiMain.scala, NeptuneGraphStore.scala, ConfigLoader.scala, infra/terraform/environments/course/variables.tf, infra/terraform/environments/course/locals.tf
TEST RESULTS: none (report only, no code change; sbt check not run in this step; the final test evidence is R3)
VALIDATION RESULTS: Every value quoted with file:line above. Per-read: retrieval.graphTimeoutMs=5000 (conf:522-523), storage.neptune.queryTimeoutMs=5000 (conf:83-85). Sync deadline and async threshold: api.synchronousDeadlineMs=15000 (conf:745-746; QueryService.scala:207,223). Graph pool: api.threadPool.maxThreads=16 and maxQueuedRequests=64 (conf:807-811; ServiceRuntime.scala:527,539). ALB idle timeout: alb_idle_timeout_seconds default 60, range 20..300 (variables.tf:832-841; ingress/main.tf:30). Startup checks: graphTimeoutMs <= queryTimeoutMs (ConfigLoader.scala:1825-1832) and graphTimeoutMs <= synchronousDeadlineMs (ConfigLoader.scala:1843-1850).
ASSUMPTIONS: The deployed image was built from the current config/scholarchain.conf. course.tfvars may override the alb_idle_timeout_seconds default of 60; it was not read because .tfvars is outside the permitted include list.
RISKS: None of the timeout or pool env vars is in the ECS task environment (locals.tf:81-147), so window-2 tuning needs an infra-engineer Terraform edit and a human-approved apply. The graph pool size is tied to the HTTP, workflow, store and vector pools (one key, api.threadPool), so raising it raises all of them. The Neptune SDK HTTP connection pool uses an unverified SDK default. A sync deadline at or above the ALB idle timeout would let the ALB close sync requests before the 202 handoff.
MANUAL ACTION REQUIRED: Human decides whether to have infra-engineer expose SCHOLARCHAIN_NEPTUNE_QUERY_TIMEOUT_MS, SCHOLARCHAIN_RETRIEVAL_GRAPH_TIMEOUT_MS, SCHOLARCHAIN_SYNCHRONOUS_DEADLINE_MS, SCHOLARCHAIN_API_MAX_THREADS and SCHOLARCHAIN_API_MAX_QUEUED_REQUESTS as tfvars-backed task env entries before window 2. Human confirms the alb_idle_timeout_seconds value in course.tfvars.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer limited re-review of R1-R4
```
