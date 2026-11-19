# Phase 8 review report

Step 5, code-reviewer, one read-only round before any paid call (repair 01 sequence). Archived verbatim by the orchestrator (main session).

**Verdict: APPROVE.** I found no critical or major findings. Six minor findings and two open questions follow, and none of them blocks the paid pass. I couldn't run any tests, so this rests on the observed `sbt check` results in the step 1 to 4 reports. I did confirm the step 4 dry-run table against the log.

Three things to settle before step 6:
- **RAG bucket:** choose the real name and use the same one on every `--run`, including resumes (m1).
- **Token cap:** approve a cap with a clear margin above the 83.3M conservative estimate. The configured 150M is fine (m4).
- **Voyage account tier:** confirm it is tier 1 (Q1).

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: docs/agent-runs/phase-08/prompt.md, Step 5 (one read-only review round, before any paid Voyage call), with repair-01 rulings H1 and H2 and the Step 1 to 4 reports
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (read-only review with Read, Grep and Glob)
TEST RESULTS: Evidence given, not run by me: four full sbt check runs, each "[success]" with 0 failed: step 1 697 s, step 2 716 s, step 3 713 s, step 4 715 s (10:29:43 PM, last). Per-project totals are in each report, plus verifyHadoopClasspath OK, verifyPlatformPin OK and scalafmt passing. The step 4 check covers the final state of all four steps' code, so the evidence supports the change. Dry-run numbers checked against /home/rezas/ScholarChain/target/p08-step4-dry-run3.log lines 142-148: 313,813 documents, 249,611,915 characters, 83,309,336 / 62,520,778 tokens, 2,456 requests, 41.65 / 31.26 minutes, $0, cap fits. Also lines 133 and 136: 43,898 unresolved-identity profiles, 0 audit violations. All match the report.
VALIDATION RESULTS: APPROVE. No critical or major findings. Checks in the Step 5 order:
(1) No path can call Voyage before approval. EmbedMain.parseArgs (EmbedMain.scala:126-129) refuses --run and --smoke-queries without --cap-tokens. execute refuses a cap above embedding.tokenCap (EmbedMain.scala:155) and the runner checks it again (EmbeddingBatchRunner.scala:345). --dry-run never calls the factory (EmbedMain.scala:229-252). Tests reach Voyage only through the 127.0.0.1 HttpServer stub (VoyageEmbedderSuite.scala:34). VoyageEmbedderSuite.scala:174 builds an embedder for the real URL but never calls embed. EmbedMainSuite uses an empty environment, and RagFixtures loads config from MinimalEnv (RagFixtures.scala:36-39), not the process environment.
(2) The cap is checked before every attempt (EmbeddingBatchRunner.scala:752) and after every response (line 795). It covers the whole ledger across resumes (lines 650-668). Resume skips stored keys (lines 389-393). Tests: EmbeddingBatchRunnerSuite.scala:179-253 and EmbedMainSuite.scala:270-318.
(3) Key handling. The key is read only through config.apiKeyEnvVar (VoyageEmbedder.scala:224-226). It appears only in the Authorization header. toString shows no key, error details are redacted (lines 50-52, 98-103), and exceptions report class names only. The loader never offers secret-shaped variable names to ${?VAR} substitution (ConfigLoader.scala:178-184, ConfigKeys.scala:685-687). There is no proxy and no redirect following (VoyageEmbedder.scala:237-242). Grep of target/p08-*.log for "Bearer " and pa-key patterns found 0 matches.
(4) Request limits match the config and the Voyage facts: 128 inputs, 100,000 tokens, 500 requests and 2,000,000 tokens per minute, 5 attempts, 500 ms base, 20 s max, full jitter, 60 s timeout, 2,000 characters (scholarchain.conf:416-473). Worst case 128 x 2,000 characters stays under 320k tokens even at 1 character per token. 429, 5xx and timeouts are transient; other 4xx and redirects are permanent.
(5) Templates copy fact values only: TextSafety.num never rounds, and templates do no arithmetic (SemanticTemplates.scala). The identity line covers every MergeStatus (lines 166-185). Metadata is the eight s3-vectors-metadata-v1 fields, validated by validateRecord (SemanticDocument.scala:243-262). No text goes into metadata.
(6) VectorKey.of includes documentType, entityId, windowId, model version and textHash. validate recomputes both the hash and the key (SemanticDocument.scala:167-192). A forged collision is refused before any request (EmbeddingBatchRunner.scala:389-390, test at line 255).
(7) J08 is read only in PairCrosscheckJob.scala. Schemas.scala:99-100 says the graph never reads it. No J08 reference exists in any graph-building path.
(8) No new library: the JDK HttpClient and HttpServer plus ujson, and build.sbt and project/** are unchanged per git status. Module edges hold (rag depends on storage and core; storage on core). Code hardcodes nothing that config should hold, apart from m6.
(9) Tests are meaningful. Examples: the audit catches an invented number (SemanticTemplatesSuite:29), the cap-and-resume tests, the throttle requests-per-minute and tokens-per-minute windows (EmbeddingBatchRunnerSuite:365-386), and the dry run makes zero calls.
Findings, grouped by owner:
storage-engineer:
- m1 (minor) The RAG bucket is not bound to the run. EmbeddingBatchRunner.scala:343-352 checks only the bucket's form. The collision check at line 389 compares textHash only, and embedding-run-manifest-v1 has no bucket field (EmbeddingRecords.scala, 0 "bucket" matches). Failing input: `--run --cap-tokens N --rag-bucket A` stops at the cap, then a resume with no flag and SCHOLARCHAIN_RAG_BUCKET=B (EmbedMain.scala:154). Later vectors get s3://B/... and earlier ones s3://A/..., with no refusal. Impact: mixed textS3Uri values within one run, to be fixed during the 8b upload. Repair: store the bucket in the manifest (domain-engineer) and refuse a different one.
- m3 (minor) Tokens can be billed and not counted. A 200 response rejected by parse or checkBatch (VoyageEmbedder.scala:92; runner lines 783-825), or a timed-out request that Voyage processed, is ledgered as 0 tokens, as spend-ledger-v1 requires for failures (domain-engineer contract). Impact: the cap undercounts by at most a few requests' tokens, since the run stops or exhausts its 5 attempts. Disclosed by step 3.
- m4 (minor) If the last response pushes usage past the cap, no manifest and no RunLedger rows are written for that invocation (EmbeddingBatchRunner.scala:912-916; asserted at EmbeddingBatchRunnerSuite.scala:244). Failing input: an approved cap close to the actual usage, with denser hex-ID tokenization. Impact: acceptance criterion 4 cannot be shown until a human-authorized resume. Mitigation for now: approve a cap with margin above 83.3M (150M works).
rag-engineer:
- m2 (minor) Smoke-query tokens are checked only against their own ledger (EmbedMain.scala:388-394, 406) and only before the request. Failing input: the run uses cap minus 50 tokens, then --smoke-queries with the same cap still sends about 100+ tokens. Impact: the approved cap can be exceeded by a few hundred tokens across both ledgers. Disclosed design.
spark-engineer:
- m6 (minor) The cross-check output root is a CLI default literal, "target/crosscheck" (GraphPipelineMain.scala:54), not config. Disclosed. Adding a config key would be domain-engineer's change.
domain-engineer and spark-engineer (report claims), human (repair-01 text):
- m5 (minor) The corpus total of 321,813 in repair-01 line 11, the step 1 report and the step 2 report ("exactly the 321,813 documents ruling H1 expects") is an addition error. 163,717 + 38,304 + 111,765 + 20 + 7 = 313,813, which the dry-run log line 147 confirms. No code or test contains either literal.
Questions (not verified, so not findings):
- Q1 The throttle assumes Voyage usage tier 1 (payment method on file). If the account is on a lower tier, expect repeated 429s, retries exhausting, and STOPPED_ON_FAILURE (resumable). The human should confirm the tier.
- Q2 VoyageEmbedder.scala:137-140 rejects a response whose "model" is not exactly "voyage-4". If the API echoes another string, such as a dated alias, the first request fails permanently. It fails closed, losing one request's tokens.
Ownership: every changed file in the listed paths belongs to its acting agent (config/** and modules/core/** to domain-engineer, modules/spark/** to spark-engineer, modules/storage/** to storage-engineer, modules/rag/** to rag-engineer). No ownership violation found.
Executable test code: test code opens only a 127.0.0.1 stub server. Tests create system temp directories, as earlier phases did. No process execution, no external network, no credentials, and no .claude/** writes.
ASSUMPTIONS: git status was truncated, so ownership is verified for the listed paths and the paths in the step reports only. The observed sbt check results in the reports are accurate, and no code changed after the step 4 check (10:29:43 PM). Voyage API behaviour (response model echo, rate tiers) is as the work order states.
RISKS: Hex IDs may tokenize more densely than 3 characters per token. The worst case estimated by step 4 is about 125M, still under 150M. The cap can be passed by at most one request's overshoot (m4) plus uncounted failed-request tokens (m3). models.embeddingModel and embedding.model coexist until Phase 9. EmbedMain needs placeholder model-ID variables to load configuration. The textS3Uri bucket is fixed per vector at write time (m1).
MANUAL ACTION REQUIRED: Before step 6, the human: (a) approves the dry-run estimate with an explicit token cap that has margin above 83,309,336 (m4); (b) chooses the real RAG bucket name and uses the same --rag-bucket on every --run, including resumes (m1); (c) confirms the Voyage account is usage tier 1 (Q1); (d) notes the corrected corpus total of 313,813 (m5). Minors m1 to m6 go to the known-limitations list unless repair-02 names them.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Orchestrator stops and presents the step 4 dry-run estimate and this verdict to the human. Step 6 (rag-engineer, the single paid pass) runs only after the human's explicit approval naming a token cap.
```
