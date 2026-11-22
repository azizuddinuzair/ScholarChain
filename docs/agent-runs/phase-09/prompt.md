# Phase 9 work order: Implement the runtime collaboration-analysis agents

Human architect: Uzair Azizuddin. Date: 2026-11-19. Source: `docs/course-spec.md`, "Phase 9".
Mode: LIGHTWEIGHT (contract check as step 1, one review round, one full `sbt check` per step, plain tests).
Cost: steps 1-6 make no Anthropic call (fakes only). Step 7 is the only paid step and runs only after the
human approves the step 5 estimate. Pre-estimate: at most 36 benchmark questions x 4 LLM calls x (12,000
input + 2,500 output tokens) on Claude Haiku 5.5 is about $0.35. Hard caps: $1.00 and 200 calls. Voyage
query embeddings for steps 5 and 7 are pre-approved up to 50,000 tokens in total (free tier, separate ledger).
Usage charged so far: AWS $0, Voyage $0 (122.5M of 200M free tokens used), Anthropic about $0 (setup test).

## Orchestrator procedure
1. Run steps 1, 2, 3a, 3b, 4a, 4b, 5, 6 strictly in order, one at a time, each delegated in the foreground to
   the named agent. Paste this whole work order, plus the prior step reports a step lists under "Needs", into
   each subagent prompt. No summaries or file references in their place.
2. Checkpoints (human decision 2026-11-19, heavy phase): STOP before each of steps 3b, 4a, 4b, 5 and 7 and
   wait for the human's "continue". At each checkpoint present: the previous step's STATUS and sbt check
   tail, free -h, what the next step will run (main work, real-data runs, expected wall time and peak
   memory), and any open BLOCKED-ON or decision. The human may pre-approve several steps in one reply
   ("continue through 4a"). Before step 7, also present the step 5 estimate and the step 6 verdict; step 7
   runs only after the human's explicit approval naming the dollar cap and call cap.
3. BLOCKED-ON: route to the named owner, then rerun the blocked step in a fresh context. Owner `human`:
   stop and present. Expected: step 2 build-engineer -> dependency-updater only if the AWS SDK version in
   the ledger would change (it must not).
4. Long commands: nohup with a log under target/, then bounded foreground waits (timeout 160 tail --pid)
   with free -h each time. For sbt check, stop if available + free swap < 1 GiB. For real-data runs
   (step 3a subset build, step 3b graph load, steps 5 and 7), stop if available < 1 GiB, whatever the swap.
   Return BLOCKED-ON human on a stop. Never run_in_background.
5. After the last step run (step 6, or step 7 after approval), write docs/agent-runs/phase-09/agent-report.md
   (implementation step reports, verbatim, in order) and review-report.md (the review report, verbatim)
   with the Write tool, in every case including BLOCKED-ON, FAILED and REQUEST_CHANGES. Then stop.
6. REQUEST_CHANGES: stop and present. The human writes repair-01.md; only its named blockers are repaired.
   Minors are carried to the known-limitations list.

## Fixed inputs and carried rulings (all steps)
- Launch environment: Claude Code runs as the CLI from a WSL shell that has SCHOLARCHAIN_ANTHROPIC_API_KEY
  and SCHOLARCHAIN_VOYAGE_API_KEY set (Phase 8 incident I1). Check presence only, never values; printenv is
  blocked by the guard, so use a test like `[ -n "${VAR:-}" ]`. A plain ANTHROPIC_API_KEY must be absent;
  code must never read it.
- Every run sets SCHOLARCHAIN_ENVIRONMENT=local and the real model-ID variables (names reported by step 1):
  embedding voyage-4 (model version "voyage-4/1024/float"), runtime LLM claude-haiku-5-5. No PLACEHOLDER_*
  value may reach a run that makes a paid call (Phase 8 ruling R4).
- Inputs (read paths from manifests, never guess):
  - Graph run sc:run:e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11 (Phase 6 repair 01).
  - Neptune load files target/load/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/,
    manifest SHA-256 1fc919864c37971819fe28cd716152637816e655a66fbbe32dc8d5e7e7d2acb4: 639,637 nodes,
    1,961,975 relationships.
  - Fact files target/facts/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/,
    manifest SHA-256 8b8b145f3e2585aab46c65dea72d6e88bee391ea8d976a57997ed487c78233ec.
  - Phase 8 local embedding stores under target/embeddings/ (run folder and manifest SHA-256 f236fb16...5adfb8
    in docs/agent-runs/phase-08/agent-report.md, step 6): 313,813 vectors, metadata s3-vectors-metadata-v1.
  - Phase 8 accepted commit: docs/agent-runs/phase-08/commit.txt.
- Deployment baseline (human decision 2026-11-19, from the worst-case plan): vector_backend = inprocess, i.e.
  exact (brute-force) search inside the query service over a documented subset of at most 10,000 of the
  313,813 vectors, loaded once at service start (from S3 when deployed, from target/ locally). The S3
  Vectors adapter stays built and tested against fakes. Never claim AWS Emulator testing; it has not run.
- Researcher names resolve through the graph name lookup (T2 semantics, nameKeys), never through vector
  search. Phase 8 found hex IDs in about 30% of researcher text and name queries won by margins of only
  0.017-0.08. Vectors supply semantic context only, after resolution.
- Bucket fix (rubric: hardcoded buckets without rationale cost up to 1 point): vector metadata stores the
  object key (textKey), never a bucket. The bucket comes from config (storage.ragBucket) at read time.
  Phase 8 vectors carry textS3Uri = s3://scholarchain-rag-uzair-2026/...; convert, do not re-embed.
- LLM boundary (Phase 6 carried): the LLM never computes, guesses or alters graph metrics, counts, paths,
  identities or windows. Those come only from the graph backend and metric records. Researcher identity
  uncertainty (mergeStatus / identityStatus; 43,898 profiles unresolved) must surface in answers.
- Known data gaps: topic coverage 0 and institution coverage 1 researcher in the graph (Phase 6). Topic and
  institution filters cannot be graph facts (see step 4a, requirement 3).
- Module rules: rag depends on storage and core; storage on core. No AWS SDK or LLM client may reach the
  Hadoop classpath (verifyHadoopClasspath must stay OK). No new library except step 2.
- Nothing tunable hardcoded: values come from config/ (domain-engineer).
- External facts checked by the assistant on 2026-11-19:
  - Anthropic Messages API: POST https://api.anthropic.com/v1/messages, headers x-api-key and
    anthropic-version: 2023-06-01. Model ID claude-haiku-5-5 (fixed ID, no alias). Token counting: POST
    /v1/messages/count_tokens, free. Configured price $0.10 / $0.50 per million input / output tokens for
    prompts up to 100,000 tokens, $0.50 / $2.50 above (from third-party trackers, not the official page; the
    Console usage page is the check after step 7). Every runtime prompt must stay well under 100,000 tokens.
  - Voyage: voyage-4, output_dimension 1024; input_type "query" / "document" exists for retrieval.
- Use testOnly / project/test while working; one full `sbt check` at the end of each implementation step,
  pasting its observed tail.

## Step 1: domain-engineer (contract check and contracts)
Territory: modules/core/**, config/**.
Contract check first (report only):
- List the existing core records and schema versions for QueryPlan, EvidenceItem, EvidenceBundle,
  AnswerClaim, AnswerResponse, VerificationStatus, QueryOperation, CollaborationMetric, and the
  s3-vectors-metadata-v1 and vector-key contracts.
- List the Phase 7 graph templates T1-T8: ID, purpose, parameters, limits, return shape.
- List the four Phase 6 window IDs with exact start and end years, and the all-years window ID.
- Report the input_type Phase 8 used for document embeddings, read from code and the embedding manifest.
- Report the exact model-ID and environment variable names config needs.
- Report which agent owns prompt and JSON-schema files per docs/agents.md (top-level prompts/** or under
  modules/rag/**).
- BLOCKED-ON human if a contract contradicts this work order.
Then the contracts and config:
1. QueryOperation allowlist (closed enum): RANK_RESEARCHERS (metric one of P_r, C_r, T_r, A_r, M_r, W_r,
   bridge participation coefficient, cross-community degree, coreness), MAX_TEAM_SIZE (with the M_r work
   IDs), DIRECT_COAUTHORS, SHORTEST_PATH, COMPONENT_LOOKUP, COMMUNITY_LOOKUP, COMMUNITY_COMPARE,
   BRIDGE_RANKING, TEMPORAL_COMPARISON (across configured windows only), RESEARCHER_PROFILE,
   SEMANTIC_EXPLANATION, SEMANTIC_TOPIC_CANDIDATES. QueryPlan carries typed parameters only (names, window
   ID, metric, k, depth, topic text): no field can hold a query string.
2. Resolution records: ResolutionResult with status RESOLVED | AMBIGUOUS | NOT_FOUND, candidates (canonical
   researcher ID, display name, mergeStatus, identityStatus, ORCID if any, institution if any, top coauthors,
   publication count, match basis), and reason codes.
3. Evidence: evidence types METRIC_RECORD, COAUTHOR_EDGE, PATH, COMMUNITY_RECORD, WORK, IDENTITY_RESOLUTION,
   SEMANTIC_CONTEXT. Each item carries graph run ID, window ID, template ID and parameter hash (graph items),
   vector score, index, textKey and model version (semantic items), and provenance. Stable evidence IDs from
   the core ID functions. Deterministic graph evidence and semantic context are separate sections of the
   bundle.
4. AnswerDraft (LLM output schema): claims, each with text, evidenceIds, claimType, and assertions. An
   assertion is (field, value, evidenceId): every number, researcher ID, work ID, year, window and path hop
   in the claim text must appear as an assertion. AnswerResponse: verified claims, labelled claims, removed
   claims, abstention flag and reasons, candidates for ambiguous names, uncertainty notes.
5. Audit record (query-audit-v1): QueryPlan, resolved IDs, evidence IDs, metric versions, graph run ID,
   prompt versions, schema versions, model versions, token counts, latency per stage, verification counts,
   answer hash.
6. s3-vectors-metadata-v2: identical to v1 except textS3Uri is replaced by a non-filterable textKey (the
   object key only). Validation rejects any textKey that starts with "s3://" or contains a bucket name.
   Each value stays at most 256 characters. v1 stays readable.
7. vector-subset-v1 snapshot contract: float32 vectors plus v2 metadata plus a manifest (source embedding
   manifest SHA-256, selection config hash, per-index counts, SHA-256 of each file). Total vectors at most
   10,000, enforced.
8. llm-spend-ledger-v1: per call provider, model, usage tokens from the response, cost from config prices,
   status.
9. Config:
   - Switches, defaults per the baseline, each with a SCHOLARCHAIN_* env override: switches.vectorBackend
     (inprocess | s3vectors, default inprocess), switches.llmProvider (anthropic | bedrock, default
     anthropic), switches.embeddingProvider (voyage | bedrock, default voyage; bedrock is refused at startup
     with a typed error because the corpus is voyage-4), switches.emrMode (single-node | multi-node |
     serverless, default single-node; consumed by Phase 12-13), switches.budgetsEnabled (default false).
   - llm: model ID, apiKeyEnvVar = SCHOLARCHAIN_ANTHROPIC_API_KEY, endpoint, anthropic-version, prices per
     million tokens for both tiers, temperature 0, max output tokens (planner 1,500, synthesis 2,500), max
     calls per query 4, malformed-output retries 1 per stage, request timeout, throttle 20 requests/minute,
     run caps (dollars and calls; defaults $1.00 and 200).
   - retrieval: contextTokenBudget 12,000, graphLimit, vectorLimit 30, maxPathDepth 6, result-count and
     timeout limits matching the Phase 7 templates.
   - vectorSubset: selection criteria for step 3a (requirement 1 there), source paths, output root.
   - queryEmbedding: model, input_type rule (requirement 5 of step 4a), token cap 50,000 per phase.
   - Retire the models.embeddingModel / embedding.model duplication: one key.
   - The loader refuses PLACEHOLDER_* values for paid runs, and never offers a plain ANTHROPIC_API_KEY or any
     secret-shaped name to substitution.
Tests: serialization and schema-version tests for every new record, the v1-to-v2 conversion rule, subset
cap enforcement, config defaults, env overrides, refusals.
Done when: the contract check is reported, the contracts and config exist with tests, and sbt check passes.

## Step 2: build-engineer (Bedrock runtime client)
Territory: build.sbt, project/Dependencies.scala. Needs: step 1 report.
1. Add software.amazon.awssdk:bedrockruntime to the rag project only, at the AWS SDK version already in
   project/Versions.scala (2.46.12). No other change. If the ledger version would have to change, return
   BLOCKED-ON dependency-updater.
2. verifyHadoopClasspath and verifyPlatformPin stay OK.
Done when: rag compiles with the client and sbt check passes.

## Step 3a: storage-engineer (vector subset, in-process vector store, metadata v2)
Territory: modules/storage/**. Needs: step 1 report.
1. Subset builder (job with a main): reads the Phase 8 local stores and writes a vector-subset-v1 snapshot
   to a fresh output root under target/ (fail if exists). Selection, deterministic, all sizes from config:
   - all 20 collaboration-path-v1 and all 7 topic-institution-summary-v1 vectors;
   - every entity named in modules/rag/src/test/resources/smoke/known-answer-queries-v1.json;
   - researcher-profile-v1: the union of the top N researchers by C_r, by bridge participation coefficient
     and by coreness, in the all-years and 2015-2026 windows (default N per list from config, total
     researchers 5,000);
   - collaboration-community-v1: the largest communities in the all-years and 2015-2026 windows (default
     1,500);
   - paper-abstract-v1: the M_r work and representative works of the selected researchers, until the total
     reaches 10,000.
   Ties break by ascending entity ID. Total is at most 10,000, refused otherwise.
2. Conversion to v2: strip the bucket from each textS3Uri. Every stripped bucket must equal storage.ragBucket
   from config (scholarchain-rag-uzair-2026). Refuse a mismatch or a mix of buckets. Each record re-validates
   against s3-vectors-metadata-v2, and the vector key is unchanged.
3. In-process VectorStore adapter behind the existing VectorStore port: loads a snapshot once (local path or
   S3 object, chosen by config), checks the manifest SHA-256s, refuses a model-version mismatch, does exact
   cosine search with metadata filters (documentType, entityId, windowId), top-K at most vectorLimit, and
   returns scores, vector keys, textKeys and metadata.
4. TextStore read by textKey: the bucket comes from config for S3, and from a configured local root for
   local runs. The text hash is verified on read.
5. The S3 Vectors adapter accepts v2 metadata. The 8b upload path converts v1 to v2 with the rule of
   requirement 2. Tested against fakes only.
6. Subset uploader (the 8b path under the inprocess baseline): puts the snapshot files and the text objects
   of the subset's vectors into the configured RAG bucket under their v2 textKeys, skipping objects whose
   content hash already matches, and records object counts and bytes in the RunLedger. Tested against fakes
   only; it runs in the AWS window, not in this phase.
Real data: run the subset builder on the real Phase 8 stores. Report the per-index counts, the manifest
SHA-256, sizes, wall time and lowest memory, and the cosine top-5 for three known-answer queries using
stored document vectors as queries (no Voyage call).
Tests: hand-checkable fixtures with committed expected values for selection order, ties, the cap, the
conversion refusals, exact cosine ranking and filters.
Done when: the real subset exists, the tests pass, and sbt check passes.

## Step 3b: storage-engineer (local graph backend, name index, local audit store)
Territory: modules/storage/**. Needs: step 1 and 3a reports.
1. Local graph backend implementing the same read-only graph port and template set as the Neptune adapter,
   loaded from the Phase 7 load files (the same CSVs Neptune will load, so IDs match). Same parameters,
   depth, result-count and timeout limits as the Neptune templates. Shortest path by bounded BFS (depth at
   most maxPathDepth), with the Phase 7 T5 tie-break. Load counts must equal the load manifest
   (639,637 / 1,961,975), refused otherwise. Use a compact representation and report heap after load.
   The backend JVM heap is bounded by an explicit -Xmx from config (default 3g). If the compact load needs
   more than 3 GB, return BLOCKED-ON human with the heap report instead of raising the limit.
2. If a step 1 operation has no template, add it to both the Neptune adapter (parameterized openCypher,
   tested against fakes) and the local backend, with identical semantics. Report every added template.
3. Name index for T2 semantics over all researcher nodes: the same core normalization as T2, exact
   nameKey match, DBLP homonym suffixes honoured. Returns all candidates with the step 1 candidate fields.
4. File-backed local adapters for QuerySession and EvidenceBundle (append-only JSONL under a fresh target/
   run folder, same conditional-write semantics as the DynamoDB adapters).
Real data: load the real load files. Report counts, heap, load time, and the latency of each template on
five real parameter sets.
Tests: hand-checkable graph fixture (degrees, paths with ties, components, communities, name homonyms,
depth and count limits), plus parity tests that run the same template calls against the local backend and
the Neptune fake.
Done when: the real graph loads with matching counts, the tests pass, and sbt check passes.

## Step 4a: rag-engineer (LLM providers, planning, resolution, retrieval, evidence)
Territory: modules/rag/** (and prompts/** if step 1 reports rag-engineer owns it). Needs: steps 1, 2, 3a,
3b reports.
1. LLM port with three adapters: Anthropic (JDK HttpClient, as VoyageEmbedder), Bedrock (bedrockruntime
   Converse, tested against a fake client only, never called live because the Bedrock quota is 0), and a
   scripted fake for tests. Selected by switches.llmProvider. The key is read only via apiKeyEnvVar, sent
   only in the x-api-key header, never logged. Error details are redacted. Throttle, timeout and the spend
   ledger apply to every call. The run caps are checked before every call and after every response.
2. QueryPlannerAgent: structured request fields (the Phase 10 /v1/query constraints and analysis shape)
   are used directly. The LLM only fills a QueryPlan from free text, and structured fields win on
   conflict. Output is validated against the QueryPlan schema and the allowlist, with 1 retry on malformed
   output, then abstention. Windows: an exact configured window, or "since YEAR" mapped to the configured
   window that starts at YEAR. Any other range: no metrics, and the answer lists the available windows.
3. Filters: a venue filter is UNSUPPORTED_CONSTRAINT. A topic filter becomes SEMANTIC_TOPIC_CANDIDATES:
   researcher candidates from vector scores over the subset, then metrics from the graph. Every claim of
   topic association cites semantic evidence and carries an uncertainty label. An institution filter uses
   the graph where evidence exists, otherwise it is labelled as unavailable (coverage 1 researcher).
4. ResearcherResolverAgent: names resolve only through the name index. RESOLVED needs exactly one candidate.
   AMBIGUOUS returns all candidates with disambiguation fields and abstains from metrics for that name.
   NOT_FOUND abstains. No vector fallback. Identity status is always attached.
5. Retrieval stages (CollaborationMetrics, PathFinder, CommunityAnalyst) call only the graph port templates
   with typed parameters and return exact stored values with metric version, window ID and graph run ID.
   SemanticContextAgent embeds the question with the Phase 8 Voyage embedder: input_type "query" if Phase 8
   documents used "document", otherwise the same input_type as the documents, recorded in the bundle. It
   queries the in-process store and returns scores, textKeys and fetched text. Query-embedding tokens go
   to their own ledger, capped at 50,000.
6. EvidenceBuilderAgent: a bounded bundle within contextTokenBudget, with the graph section separate from
   the semantic section. Retrieved text is wrapped as data, never placed in instructions. A deterministic
   truncation order is recorded in the bundle.
Tests: planner validation (allowlist, injected "MATCH ... DELETE" text cannot become an operation or
parameter), window mapping, filter handling, resolver statuses on homonym fixtures, provider adapters
against a local stub server or fake client, caps, key redaction.
Done when: the tests pass and sbt check passes.

## Step 4b: rag-engineer (synthesis, verification, abstention, audit, workflow)
Territory: as step 4a. Needs: steps 1, 3a, 3b, 4a reports.
1. Versioned prompts and JSON schemas (planner-v1, synthesis-v1) as files, with versions recorded in every
   audit record.
2. AnswerSynthesisAgent: the LLM receives the bundle as delimited data and returns an AnswerDraft (step 1
   schema). Validated, 1 retry on malformed output, then abstention. It explains breadth versus intensity
   versus team size versus connectivity versus bridge importance when relevant, and states missing evidence.
3. ClaimVerificationAgent, deterministic:
   - every cited evidence ID exists in the bundle;
   - every assertion value equals the cited evidence field;
   - every number, researcher ID, work ID, year, window and path hop in the claim text is covered by an
     assertion;
   - path hops match the order and endpoints of the cited PATH evidence;
   - topic association claims cite SEMANTIC_CONTEXT and carry the uncertainty label.
   Status: VERIFIED (all checks pass), PARTIALLY_SUPPORTED (assertions pass, some non-factual text
   uncovered), UNSUPPORTED (missing evidence or uncovered factual token), CONFLICTING (value contradicts the
   evidence).
4. Answer assembly: the answer is built only from claim texts. VERIFIED claims are shown. PARTIALLY_SUPPORTED
   claims are shown with a label. UNSUPPORTED and CONFLICTING claims are removed from the answer and listed
   separately with their status. No free LLM prose bypasses verification.
5. Abstention: an abstaining AnswerResponse with reason codes when a required name is AMBIGUOUS or
   NOT_FOUND, when evidence is empty, when the window is not materialized, when a constraint is unsupported,
   or when the LLM output stays invalid.
6. Audit stage writes query-audit-v1 through the QuerySession and EvidenceBundle ports.
7. A QueryWorkflow entry point (used by Phase 10 services) and a QueryMain CLI for local runs:
   --dry-run (no Anthropic call: plans come from the structured request, and synthesis is replaced by a
   deterministic draft that restates evidence values), --run with --cap-dollars and --cap-calls (required),
   and --question-file.
Tests: verifier mutation tests with the scripted fake LLM, each of which must be flagged: a fabricated
number, a fabricated researcher ID, a wrong path hop, a wrong window, a missing evidence ID, a topic claim
without semantic evidence. Injection text inside retrieved titles and profiles must not change the plan
or the instructions. Malformed JSON then retry then abstain. Abstention cases. One end-to-end fixture
question from request to verified answer and audit record.
Done when: the tests pass and sbt check passes.

## Step 5: rag-engineer (benchmark-v1 and real-data dry run)
Territory: as step 4a. Needs: steps 3a, 3b, 4a, 4b reports.
1. Write benchmark-v1 (modules/rag/src/test/resources/benchmark/), 36 questions, each with a structured
   request and expected deterministic facts:
   - 3 breadth ranking (C_r), 2 intensity (W_r), 3 maximum team size with M_r works;
   - 3 direct coauthors, 4 shortest path (at least 2 from the 20 materialized path facts), 2 component;
   - 3 community, 3 bridge ranking, 2 temporal comparison, 2 topic (semantic, labelled), 1 institution;
   - 3 ambiguous names, 2 not-found names, 2 injection, 1 unsupported-claim bait (asks for data the graph
     does not hold, such as citation counts).
   Expected values come from an independent read of the fact files and load CSVs (python3 -I, read-only),
   not from the workflow code. Record the script and its output.
2. Run QueryMain --dry-run on all 36 questions against the real local graph backend and subset. Make no
   Anthropic call. Voyage query embeddings are allowed within the 50,000-token cap.
3. Report, with graph retrieval and semantic retrieval evaluated separately:
   - graph: expected versus retrieved per question;
   - semantic: recall@5 and MRR on the known-answer queries and topic questions;
   - resolution outcomes, abstentions and reasons, verifier statuses on the deterministic drafts;
   - bundle sizes in tokens and latency per stage;
   - Voyage tokens used;
   - the live estimate for step 7: calls, input and output tokens, and dollars against the caps. Estimate
     input tokens with the Anthropic token-counting endpoint (POST /v1/messages/count_tokens, no charge) on
     at least 5 real bundles plus the prompts; chars/3.5 only as a fallback, labelled as such. Count-tokens
     calls go in the ledger at $0 and are the only Anthropic calls allowed before step 7.
Done when: the dry run completes with every graph expectation matched or explained, and the estimate is
reported.

## Step 6: code-reviewer (one round)
Needs: all prior reports. Read-only. APPROVE or REQUEST_CHANGES. Each finding: severity, file:line, concrete
failing input, owner. Check in this order:
1. User text cannot become database code or an unlisted operation. Templates are parameterized, and depth,
   count and timeout limits hold.
2. Ambiguous names never silently resolve, and no vector path resolves identity.
3. Every numerical, path and identity claim carries evidence IDs, and the verifier really rejects (check
   the mutation tests would fail if a check were removed).
4. Answer assembly cannot show unverified prose.
5. LLM caps, ledger, throttle and key handling. No plain ANTHROPIC_API_KEY. No placeholder in paid runs.
6. Prompt and schema versioning. Retrieved text treated as data.
7. Subset determinism and the 10,000 cap. The v2 conversion refuses wrong buckets. No bucket literal in code
   or metadata.
8. Local graph backend parity with the Neptune templates and the load manifest counts.
9. Module edges and the Hadoop classpath. bedrockruntime only on rag.
10. Benchmark expectations are independent of the workflow code.

## Step 7: rag-engineer (live benchmark, after human approval)
Run QueryMain --run on the 36 questions with the approved --cap-dollars and --cap-calls, and the same
subset and graph. Stop on a cap, or on any permanent provider error. No resume without the human. No code
changes.
Report per question:
- plan, resolution, claim counts by status, abstention and reason;
- whether every graph expectation matched;
- the injection outcomes and the unsupported-claim bait outcome;
- tokens and dollars from the ledger, latency per stage, and the audit record paths.
Totals: calls, tokens, dollars, and the running total against $25. The ledger's dollars come from the
configured prices, which were checked only against third-party trackers. The human compares the ledger
total with the Anthropic Console usage page after the run; report the ledger figure so both can be recorded.

## Out of scope (deferred, recorded as known limitations)
REST routes and auth (Phase 10). test-engineer adversarial suite (Phase 11). Live Neptune, S3 Vectors,
DynamoDB and Bedrock calls (AWS window). The 8b upload. AWS Emulator. OpenSearch. Retrieval and answer
evaluation at report quality (Phase 16). Composite ranking scores. Venue filters.

## Phase acceptance criteria
1. User text cannot become arbitrary database code; operations are allowlisted and parameters typed.
2. Ambiguous researcher names do not silently resolve; names resolve only through the graph name index.
3. Every numerical, path and identity claim has evidence IDs.
4. Unsupported claims are removed or explicitly labelled; the mutation tests prove the verifier rejects.
5. Prompt-injection tests pass.
6. Deterministic graph retrieval and semantic retrieval are evaluated separately (step 5).
7. Vector metadata carries textKey only; the bucket comes from config; the subset has at most 10,000 vectors
   with a recorded selection manifest.
8. All five switches exist in config with baseline defaults.
9. The live benchmark stays inside the approved caps, and the ledger and audit records exist for every
   question.
10. code-reviewer returns APPROVE, or REQUEST_CHANGES with only minors left after repair.