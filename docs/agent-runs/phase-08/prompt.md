# Phase 8 work order: embeddings and S3 Vectors (local half, "8a")

Human architect: Uzair Azizuddin. Date: 2026-11-18. Source: `docs/course-spec.md`, "Phase 8".
Mode: LIGHTWEIGHT (contract check as step 1, one review round, one full `sbt check` per step, plain tests).
Split (human decision 2026-11-18, AWS account verification pending): this phase renders the documents, embeds them
once with Voyage AI and writes texts and vectors to LOCAL file-backed stores laid out exactly as S3 and S3 Vectors will
hold them. Uploading to S3 and PutVectors into S3 Vectors ("8b") happen in the AWS window (Phases 14-15); no AWS call
is made in this phase.
Cost: one paid embedding pass in step 6 only, after the human approves the step 4 dry-run estimate. Model voyage-4,
expected 40-80M tokens, inside Voyage's 200M free tokens per account, so expected spend $0. Hard cap 150M tokens.
Running project total so far: about $0.00001 (Anthropic key test, 22 tokens) + $0 (Voyage key test, 3 free tokens).

## Orchestrator procedure

1. Run steps 1, 2, 3, 4 and 5 strictly in order, one at a time, each delegated to the named agent. Paste this whole work
   order, plus the prior step reports a step lists under "Needs", into each subagent prompt. No summaries or file
   references in their place. Wait for each subagent to finish before starting the next.
2. STOP after step 5. Present to the human: the step 4 dry-run estimate (documents, characters, estimated tokens and
   requests per index, estimated duration and dollars) and the step 5 verdict. Step 6 (the paid pass) runs only after
   the human replies with an explicit approval that names a token cap. No agent and no orchestrator action may call the
   Voyage API before that approval, except the stub-server tests in step 4.
3. BLOCKED-ON: route to the named owner, then rerun the blocked step in a fresh context. Owner `human`: stop and
   present.
4. Long commands (a full `sbt check` takes 11-13 minutes; a foreground Bash call is capped at 10 minutes): start them
   with `nohup ... > target/<name>.log 2>&1 &`, then wait in the foreground with bounded calls of 170 s or less
   (`timeout 160 tail --pid=<PID> -f /dev/null`), recording `free -h` (with the Swap line) each time. Memory floor
   (carried from Phase 7 repair 01, H1): for sbt check and tests, stop only if available memory plus free swap falls
   below 1 GiB; for Spark real-data runs, stop if available memory falls below 1 GiB. Never set run_in_background.
5. After step 5 (and again after step 6, appending), write `docs/agent-runs/phase-08/agent-report.md` (step reports,
   verbatim, in order) and `docs/agent-runs/phase-08/review-report.md` (the step 5 report, verbatim) with the Write or
   Edit tool, in every case including BLOCKED-ON, FAILED and REQUEST_CHANGES. Append; never overwrite an existing
   report.
6. REQUEST_CHANGES: stop and present. The human writes `repair-01.md`; only its named blockers are repaired. Minors
   are carried to the known-limitations list.

## Fixed inputs and carried rulings (all steps)

- Accepted graph run: `sc:run:e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11` at
  `target/graph/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/` (local, not committed). Its
  semantic-fact tables: `semantic-summaries/type=researcher-fact` (researcher-fact-v1, 352,293 rows over 4 windows),
  `type=community-fact` (community-fact-v1, 85,534), `type=path-fact` (path-fact-v1, 20), `type=work-fact`
  (work-fact-v1, 223,527), plus `nodes/type=institution` (7) and `nodes/type=topic` (0). Read paths, schema versions
  and row counts from `load-manifests/s3.json` and `graph-run-manifest.json`; never guess them.
- The Hadoop run (for the step 2 cross-check) is the one recorded in the accepted run's manifest inputs; read it from
  there.
- Phase 7 contracts and code to reuse: `s3-vectors-metadata-v1` (filterable keys entityId, windowId, documentType,
  sourceDataset, embeddingModelVersion; non-filterable textHash, textS3Uri, runId; every value at most 256
  characters), the core `VectorKey` function, `s3-layout-v1` (texts at `texts/<index>/run_id=<hex>/<sha>.json` in the
  RAG bucket), the storage `ObjectStore` and `VectorStore` ports with their checked semantics (a changed vector or
  object under an existing key is a Conflict, an identical re-put is Unchanged), and the five index names in
  `config/scholarchain.conf`.
- Exact counts, paths, components, communities and bridge metrics come from graph or metric stores, never from vector
  similarity (CLAUDE.md). Rendered texts only COPY values from fact rows; they never compute, round differently or
  invent a metric. Long text never goes into vector metadata.
- Identity uncertainty (Phase 6 ruling): every researcher profile states the researcher's mergeStatus and
  identityStatus when they are not MERGED/UNMERGED with ACCEPTED identity, in plain words (for example "identity not
  fully resolved; this name may cover more than one person").
- Embedding model, chosen once (instructor constraint): Voyage AI `voyage-4`, output_dimension 1024, output_dtype
  float, input_type `document` for corpus texts and `query` for queries. Model version string
  `voyage-4/1024/float`. Changing any of these means a second paid pass and is not allowed in this phase. A failed or
  interrupted pass RESUMES (skips documents whose VectorKey already exists); it never restarts from zero.
- Voyage facts (checked by the assistant on 2026-11-18 against Voyage and MongoDB documentation): endpoint
  `https://api.voyageai.com/v1/embeddings` for keys issued by the Voyage dashboard (the human's key works there);
  for voyage-4 at most 1,000 inputs and at most 320,000 total tokens per request; output_dimension 2048, 1024 (default),
  512 or 256; the response carries `usage.total_tokens`; the first 200M tokens on voyage-4 are free per account, then
  $0.06 per million; the Batch API gets NO free tokens, so it is not used; usage tier 1 (payment method on file) allows
  8M tokens and 2,000 requests per minute for voyage-4; HTTP 429 means rate limited.
- Secrets: the key is only in the environment variable `SCHOLARCHAIN_VOYAGE_API_KEY` (set by the human in his shell).
  Config holds the variable NAME, never a value. No code, test, log, report or exception message prints, stores or
  echoes the key. No agent reads `~/.scholarchain-keys` or any other key file (CLAUDE.md secret law). This phase never
  uses Anthropic, and nothing reads or sets `ANTHROPIC_API_KEY`.
- Document selection (human decision 2026-11-18; one chunk per document, no further chunking):
  - researcher-profile-v1: one document per researcher, all-years window (163,717).
  - collaboration-community-v1: one per community, all-years window (expected about 38,304; step 1 confirms).
  - paper-abstract-v1: one per work (123,460). DBLP carries no abstracts, so this is a paper summary (title, venue,
    year, author names, team size); the index name stays as the spec gives it, and the limitation is recorded.
  - collaboration-path-v1: one per benchmark path (20).
  - topic-institution-summary-v1: one per institution (7) and per topic (0).
- Module rules: no new library in this phase (the HTTP client is the JDK HttpClient plus uPickle, as in Phase 5).
  `storage` depends on `core` only; `rag` depends on `core` and `storage`; no batch project depends on `rag` or
  `storage`. `verifyHadoopClasspath` must keep passing.
- Local runs on this laptop: `--master local[2]`, 3g driver, Spark local and checkpoint dirs under `target/` (WSL is
  capped at 8 GB). Writers fail if the target exists; agents delete nothing; every rerun gets a fresh output root.
- Use `testOnly` / `project/test` while working; one full `sbt check` at the end of each implementation step, pasting
  its observed tail.

## Step 1: domain-engineer (contract check and contracts)

Territory: `modules/core/**`, `config/**`.

1. Contract check (report only, no code): for each fact table above, its path, schema version, rows per window and the
   fields a template can use; the exact document count per index under the selection above; confirm that every
   entityId a document will carry is a Spark stable ID (researcherId, communityId, workId, path-evidence ID,
   institution ID). If a manifest contradicts this order, return BLOCKED-ON human with the evidence.
2. Contracts (versioned, with JSON contract tests):
   - `fact-file-v1`: one JSONL file per documentType, one fact row per line, fields copied from the fact tables, with
     a `fact-files-manifest-v1` listing files, rows, bytes and SHA-256 and the source graph run ID.
   - `semantic-document-v1`: index, documentType, entityId, windowId, sourceRecordIds, templateVersion, renderedText,
     textHash (SHA-256 of renderedText), graphRunId, vectorKey (the core VectorKey of documentType, entityId,
     windowId, embedding model version, textHash).
   - `embedding-run-manifest-v1`: provider, model, dimension, dtype, model version string, input counts per index,
     requests, total tokens (from the API's usage), retries, failures, token cap, estimated and actual dollars, start
     and end time, graphRunId, local output roots.
   - `spend-ledger-v1`: one line per API request (time, documents, tokens from usage, cumulative tokens, cumulative
     estimated dollars). No text and no key.
   - A pure `Embedder` port in core: embed(texts, inputType) returns vectors plus the token usage, or a typed failure
     (transient versus permanent). No HTTP in core.
3. Configuration: an `embedding` section in `config/scholarchain.conf`, with loader and tests: provider (voyage,
   bedrock, fake; bedrock is accepted by the loader but its adapter arrives in Phase 9, so selecting it fails with a
   clear message), model `voyage-4`, dimension 1024, dtype float, endpoint URL (default the Voyage URL above), the
   key's environment variable NAME (`SCHOLARCHAIN_VOYAGE_API_KEY`), max inputs per request 128 (must be at most 1,000),
   max tokens per request 100,000 (at most 320,000), throttle 500 requests and 2,000,000 tokens per minute (a quarter
   of tier 1), token cap 150,000,000, free allowance 200,000,000, price per million tokens after the allowance 0.06,
   retry policy (5 attempts, 500 ms base, 20 s max, full jitter), request timeout 60 s, maximum rendered text 2,000
   characters. Also an `embeddingOutput` section: local output root (default `target/embeddings/`) and fact-file root
   (default `target/facts/`).

Done when: the contract-check answers are in the report, the contracts and config are tested, and `sbt check` passes.

## Step 2: spark-engineer (fact files and the Hadoop pair cross-check)

Territory: `modules/spark/**`. Needs: step 1 report.

1. Stage `--stages fact-files --graph-run-dir <dir>`: read the accepted run's fact tables (verifying sizes and SHA-256
   against `s3.json` first) and write, under `target/facts/run=<graph run hex>/`, one `fact-file-v1` JSONL file per
   documentType for exactly the selection above (all-years researcher and community facts, one work fact per work,
   all path facts, institution and topic rows), sorted by entityId, plus `fact-files-manifest.json`. The graph run ID
   comes from `graph-run-manifest.json`. Tests on the Phase 6 fixture: counts per type, sort order, values equal the
   source rows, a re-export is byte-identical, an existing output root is refused.
2. Stage `--stages pair-crosscheck --graph-run-dir <dir>` (course rubric: Hadoop coauthor-pair preparation for large
   teams). This is a read-only cross-check, which the human allows explicitly; the Phase 6 rule that coauthor edges are
   BUILT only from J07 teams is unchanged. Read the Hadoop J08 MentionPairCandidate output of the recorded Hadoop run,
   map each mention to its researcher through the accepted run's RESOLVES_TO table, drop pairs that resolve to one
   researcher, canonicalize the order, and group by (researcher pair, work). Compare with the accepted run's all-years
   coauthor-edge-support rows. Report: J08 pairs read; self-pairs dropped; distinct (pair, work) keys on each side; keys
   only in J08; keys only in Spark; edges whose jointPublicationCount differs; the largest team checked; up to 5 examples
   of each disagreement. Expected: 0 keys only on either side. Write the result to
   `target/crosscheck/run=<graph run hex>/pair-crosscheck.json`. Tests on the fixture, including a hand-made
   disagreement that the check must catch.
3. Run both stages on the accepted run and report: output paths, rows and bytes per file, manifest SHA-256, the full
   cross-check numbers, wall time, lowest available memory observed.

Done when: tests pass, `sbt check` passes, and both real outputs exist.

## Step 3: storage-engineer (local stores and the embedding batch runner)

Territory: `modules/storage/**`. Needs: step 1 report.

1. Local file-backed backends with the same port semantics as the fakes and the live adapters:
   `LocalObjectBackend` (a directory that mirrors bucket keys, with the SHA-256 and provenance metadata kept beside
   each object) and `LocalVectorBackend` (per index: little-endian float32 vectors, a metadata JSONL and a key index;
   exact cosine top-K query, top-K at most 30, filters on filterable keys only). A changed object or vector under an
   existing key is a Conflict; an identical re-put is Unchanged.
2. `EmbeddingBatchRunner`, using only the core `Embedder` port: read semantic documents; skip those whose vectorKey
   already exists in the local vector store (resume); build requests within the configured input and token limits;
   enforce the token cap BEFORE each request (using a conservative estimate of characters divided by 3) and AFTER
   each response (using `usage.total_tokens`), stopping cleanly with a resumable state when the next request could pass
   the cap; throttle to the configured requests and tokens per minute; retry transient failures with the configured
   backoff; write each text to the object store under the s3-layout-v1 texts key and each vector with
   s3-vectors-metadata-v1 metadata whose textS3Uri points at that key; append one spend-ledger line per request;
   write the embedding-run manifest and RunLedger rows (local) at the end.
3. Dry-run mode: no Embedder call; report per index the documents, characters, estimated tokens (characters / 3 as
   the conservative figure and characters / 4 as the typical one), requests, estimated duration at the throttle, and
   estimated dollars against the free allowance.
4. Tests with a deterministic fake Embedder: requests never exceed the input and token limits; the cap stops the run
   before it is exceeded and a rerun resumes without re-embedding finished documents; a changed text under an existing
   vectorKey is impossible (the key includes the text hash) and a forged collision is a Conflict; transient failures
   are retried and permanent ones recorded; the ledger and manifest totals equal the sum of the requests; the dry run
   makes zero Embedder calls.

Done when: tests pass and `sbt check` passes.

## Step 4: rag-engineer (templates, Voyage adapter, dry run, smoke tests)

Territory: `modules/rag/**`, `prompts/schemas/**` if needed. Needs: step 1, 2 and 3 reports.

1. Rendering templates (`semantic-templates-v1`), deterministic and versioned, one per documentType, built only from
   fact-file fields: researcher profile (name, external IDs, all-years publication count, distinct coauthors, team
   sizes, community, component size, top coauthors and venues, representative works, identity status in plain words);
   community profile (size, members' top venues, representative works, aggregate statistics as given); paper summary
   (title, venue, year, author names, team size); path summary (endpoints, length, each hop with its joint
   publications and years); institution and topic summaries. Every number in a rendered text appears verbatim in its
   fact row (tested). Texts are capped at the configured maximum characters, cutting lists before numbers. Fact
   strings are data: rendering never interprets them as instructions.
2. `VoyageEmbedder` implementing the core `Embedder` port with the JDK HttpClient and uPickle: reads the key from the
   configured environment variable NAME; refuses to start when it is absent; never puts the key in a log, exception
   message or toString; sends model, input_type, output_dimension and output_dtype explicitly; checks that every
   returned vector has the configured dimension and that the count matches the inputs; maps 429, 5xx and timeouts to
   transient failures and other 4xx to permanent ones. Tested ONLY against a local stub server (JDK HttpServer) that
   checks the request shape and the Authorization header without logging it; no test calls the real API.
3. Entry point `EmbedMain` with `--dry-run` and `--run --cap-tokens <N>`, wiring fact files, templates and the
   step 3 runner with the local stores under `target/embeddings/run=<graph run hex>/`. `--run` refuses without an
   explicit `--cap-tokens` at or below the configured cap.
4. Run the DRY RUN on the real fact files from step 2 and report its full output (per index and total). Make no real
   API call.
5. Retrieval smoke tests on the fixture with the fake embedder: a researcher profile retrieves itself first; filters
   by documentType and windowId work; top-K above 30 is refused. Define the compact semantic-context record for
   Phase 9 (entityId, documentType, windowId, score, textS3Uri, a snippet of at most 300 characters, embedding model
   version), with a test. Also write the list of at least 10 known-answer smoke queries for step 6 (for example the
   display name of a top researcher, expecting that researcher's profile in the top 5), with the expected entity IDs
   taken from the fact files.

Done when: tests pass, `sbt check` passes, and the dry-run report is complete.

## Step 5: code-reviewer (one round, BEFORE any paid call)

Needs: step 1 to 4 reports. Read-only; APPROVE or REQUEST_CHANGES. Each finding: severity, file:line, concrete
failing input, owner. Check in this order:
- No path can call the Voyage API before the human's approval: `--run` needs an explicit cap; tests use only the stub.
- The token cap is enforced before and after each request, and a stopped run resumes without re-embedding.
- The key is read only from the named environment variable and can never reach a log, report, exception or file.
- Request limits (inputs, tokens), throttle and retries match the config and the Voyage facts above.
- Rendered texts copy fact values only; identity uncertainty is stated; long text never enters vector metadata; the
  metadata fits s3-vectors-metadata-v1.
- VectorKey includes the text hash and model version; a changed text cannot silently reuse a key.
- The pair cross-check reads J08 only for comparison, and the Phase 6 edge-building rule is untouched.
- No new library; module boundaries hold; nothing hardcoded that config should hold.
- Tests would fail if the behaviour were broken; reported numbers match the logs.

## Step 6: rag-engineer (the single paid embedding pass) - ONLY after explicit human approval

Needs: step 1 to 5 reports and the human's approval message with its token cap.

1. Run `EmbedMain --run --cap-tokens <approved cap>` on the real fact files, in the foreground pattern (nohup plus
   bounded waits, `free -h` each time). If it stops at the cap or on errors, report and stop; do not rerun without a
   new human instruction.
2. Run the step 4 known-answer smoke queries against the local vector store (query embeddings use input_type `query`
   and count toward the ledger) and report each query's top 5 with scores and whether the expected entity was found.
3. Report: actual tokens (from usage), requests, retries, failures, duration, documents and vectors per index, local
   output sizes, the embedding-run manifest path and SHA-256, the spend-ledger totals and the dollars charged (expected
   $0 inside the free allowance), and the smoke-query results. No code changes in this step unless the run exposes a
   defect; in that case stop and report instead of fixing.

## Out of scope (deferred, recorded as known limitations)

- Upload of texts to S3 and PutVectors into S3 Vectors, and live retrieval smoke tests ("8b"): AWS window.
- The Bedrock embedding adapter: Phase 9 (with the Bedrock LLM adapter, one dependency change).
- Researcher and community documents for the dated windows (only all-years is embedded; windowId is still stored).
- Abstracts: DBLP has none, so paper documents are summaries.
- An SQS queue: a manifest-driven batch is used (the spec allows either).
- A labelled retrieval evaluation (recall@k): Phase 16.

## Phase acceptance criteria

1. Every rendered text copies its numbers from fact rows (tested), states identity uncertainty where it applies, and
   fits the configured length.
2. The same vector key cannot refer to different text; the embedding model version is stored with every vector.
3. Each vector's textS3Uri resolves to its text in the local object store (the future S3 layout).
4. The dry-run estimate was presented and approved before any paid call; the token cap held; the ledger and the run
   manifest agree with the API's usage figures.
5. At least 10,000 vectors exist in the local stores, with counts per index reported.
6. The known-answer smoke queries ran and their results are reported.
7. The Hadoop J08 pair cross-check ran on the real data and its agreement figures are reported.
8. No key appears in any file, log or report; `verifyHadoopClasspath` and `verifyPlatformPin` pass.
9. `sbt check` passes at the end of steps 1, 2, 3 and 4.
10. code-reviewer returns APPROVE, or REQUEST_CHANGES with only minors left after repair.