# Phase 8 human gate: Embeddings (local half, 8a)

Date: 2026-11-19. Human architect and ratifier: Uzair Azizuddin.
Mode: LIGHTWEIGHT (human decision 2026-11-16, deadline-driven: one review round, plain tests,
test-engineer deferred to Phase 11).
Owning agents: domain-engineer (step 1: contract check; fact-file-v1, embedding and spend-ledger contracts,
config keys), spark-engineer (step 2: FactFilesJob fact files, PairCrosscheckJob Hadoop J08 cross-check),
storage-engineer (step 3: local text/vector stores and EmbeddingBatchRunner), rag-engineer (step 4:
semantic templates, VoyageEmbedder, EmbedMain dry run; step 6: the single paid pass and smoke queries).
Reviewer: code-reviewer (read-only; step 5 APPROVE, 0 critical, 0 major, 6 minor, 2 questions).
Constitutional files changed: none.
Status: ACCEPTED.

## 1. Starting state
Phase 7 accepted and committed. Input: accepted graph run
sc:run:e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11 (Phase 6 repair 01) and the
Hadoop/ER runs it was built from (Phase 3-5 accepted hashes recorded in their gates). Embedding model
voyage-4, output_dimension 1024, float (model version string "voyage-4/1024/float").

## 2. What was reviewed
prompt.md (local 8a: steps 1-5, stop for human approval, step 6), repair-01.md (H1, H2) and its
pre-step-6 addendum, the step 1-4 and step 6 reports in agent-report.md, review-report.md (step 5), the
step 4 dry-run log, the step 6 logs, and the human's own Voyage checks (section 4).

## 3. Human rulings during the run
- R1 (2026-11-18, after step 1 BLOCKED-ON): the work order's counts were wrong (123,460 paper documents
  expected; 111,765 works have an author team), and the fact files needed fields from other tables.
  Ruling in repair-01.md: H1 paper documents = 111,765 (works without an author team excluded); H2 fact
  files may copy listed fields (researcher identity, first 25 author names plus total, venue names, path
  per-hop data, community venue names) from other tables of the same accepted run, joined only in the
  step 2 Spark fact-files stage, each source verified against s3.json.
- R2 (2026-11-18, at the step 5 stop): step 6 approved with --cap-tokens 140000000 and --rag-bucket
  scholarchain-rag-uzair-2026, same bucket and cap on every invocation, stop on any failure, no resume
  without approval, no code changes, delete nothing, then the known-answer smoke queries. Q1 answered:
  Voyage usage tier 1 (payment method on file). Q2 checked: the API echoes model "voyage-4". The corrected
  corpus total 313,813 (m5) and these decisions were appended to repair-01.md as an addendum.
- R3 (2026-11-18/19, after the key-missing block, incident I1): rerun step 6 with R2 unchanged, plus two
  report checks: every vector carries embeddingModelVersion "voyage-4/1024/float", and no placeholder
  value appears in any vector, metadata, manifest or ledger row. Placeholder model-ID variables accepted
  for this phase.
- R4 (2026-11-19, at this gate): the relaunch after the SCHOLARCHAIN_ENVIRONMENT config-load refusal
  (incident I3) is accepted as a fresh start, not a resume: the refused launch sent no request, used no
  tokens and wrote no output. From Phase 9 on, the launch environment sets SCHOLARCHAIN_ENVIRONMENT
  explicitly in the work order.

## 4. Manual changes (disclosure)
No human edits to agent-owned files. Human actions: appended the pre-step-6 addendum to repair-01.md
(human-owned); one Voyage test request from the human's shell (1 token, model echo and dimension check,
key never printed); Voyage account holds a $7 credit (payment method on file), unchanged by this phase;
restarted Claude Code as the command-line client from a WSL shell that had the key (I1); copied
target/embeddings, target/facts and target/crosscheck to ~/scholarchain-artifacts/phase-08 (outside the
repo) as a backup.

## 5. Process incidents
- I1 First step 6 attempt blocked: SCHOLARCHAIN_VOYAGE_API_KEY was absent from the agents' environment,
  because the VS Code extension launches Claude Code from a VS Code server started before the key
  existed. rag-engineer checked presence only (never the value) and returned BLOCKED-ON human. 0 tokens,
  $0. Resolved by restarting Claude Code from a shell with the key.
- I2 Guard hook blocked printenv as an environment dump during the presence check. Hook held; the
  orchestrator used a presence-only test instead.
- I3 First relaunch refused at config load: SCHOLARCHAIN_ENVIRONMENT unset. No request, no tokens, no
  output. rag-engineer relaunched once with the committed placeholder PLACEHOLDER_ENVIRONMENT, renamed the
  refused launch's log and wrote a timestamp file under target/. Ruled in R4.
- I4 Guard hook blocked a harmless grep whose pattern contained the substring ".env". Hook held; the
  agent read the two config files (not secrets) with the Read tool.
- I5 Caught errors (factory evidence): step 1 caught the work order's paper count (123,460 vs 111,765)
  and returned BLOCKED-ON instead of guessing; code-reviewer caught the repair-01 addition error
  (321,813 vs 313,813, m5).
- I6 Subagents cannot write agent-report.md; the orchestrator appended the step reports verbatim.

## 6. Run results
- Fact files: target/facts/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/,
  manifest SHA-256 8b8b145f3e2585aab46c65dea72d6e88bee391ea8d976a57997ed487c78233ec; 9 source tables
  (65 files) verified against s3.json.
- Hadoop J08 cross-check (R8 evidence): 745,495 pairs read, 41 self-pairs dropped, 745,275 distinct
  (pair, work) keys on each side, 0 only on one side, 0 joint-publication count differences, largest team
  62 authors; result SHA-256 56e88655952789b915c830b077197063ab58f1143b2e4f405ec1a15157e5ea09.
- Dry run (step 4): 313,813 documents, 249,611,915 characters, 83,309,336 (chars/3) / 62,520,778
  (chars/4) estimated tokens, 2,456 requests, 0 number-audit violations, 43,898 researcher profiles state
  unresolved identity, longest text 1,989 characters.
- Paid pass (step 6): completed in one invocation, no stop, no resume. 122,504,590 tokens from Voyage's
  usage counts (47% above the conservative estimate), smoke queries 82 more (total 122,504,672, under the
  140M cap); $0 (inside the 200M free tokens; about 77.5M remain). 2,474 requests (2,456 plus 18 retries,
  each succeeding on its second attempt), 0 permanent failures, 0 failed documents.
- Vectors per index: researcher-profile-v1 163,717; collaboration-community-v1 38,304;
  paper-abstract-v1 111,765; collaboration-path-v1 20; topic-institution-summary-v1 7; total 313,813.
  All carry "voyage-4/1024/float"; no placeholder value in any output or log. All 313,813 text links
  resolve; a 1-in-50 sample matched hashes.
- Embedding manifest COMPLETED, SHA-256 f236fb16...5adfb8 (full value and run folder under
  target/embeddings/ in agent-report.md, step 6), agreeing with the spend ledger (2,474 lines,
  122,504,590 tokens). RunLedger: embed SUCCEEDED, 313,813 items, 18 retries; 313,813 texts and vectors
  written, 0 conflicts.
- 4.0G on disk (2.5G texts, 1.5G vectors); wall time 66 min 54 s; lowest memory 2.1Gi available, swap
  untouched.
- Smoke queries: 12 of 12 known-answer queries returned the expected entity at rank 1. Researcher-name
  queries won by narrow score margins (0.017 to 0.08).

## 7. Decisions taken at the gate
- Phase accepted; no repair-02. Minors m1-m6 carried (section 8).
- R4 accepted (relaunch was a fresh start).
- No full re-embed without a human decision: it would now exceed the free tokens (about $7).
- The 8b half (upload to S3 Vectors, live text objects in scholarchain-rag-uzair-2026) runs in the AWS
  window after the Phase 12 Terraform creates the bucket and vector index; how many of the 313,813
  vectors to upload is decided then.

## 8. Known limitations carried to the final report
- m1 RAG bucket not bound to the run (manifest has no bucket field); mitigated by one invocation with one
  bucket.
- m2 Smoke-query tokens checked against their own ledger only.
- m3 Billed-but-failed requests ledgered as 0 tokens; with 18 retries the cap undercount is at most 18
  requests' tokens.
- m4 No manifest if the last response crosses the cap (did not occur).
- m5 Repair-01 total corrected to 313,813.
- m6 Cross-check output root is a CLI default (target/crosscheck), not config.
- Token estimator (chars/3) underestimated by 47%: long hex IDs (about 30% of researcher text) tokenize
  densely and may also add retrieval noise.
- 429s not distinguishable from other transient failures in the ledger.
- Placeholder model-ID environment variables and the coexisting models.embeddingModel / embedding.model
  keys remain until Phase 9.
- Local stores only: no S3 Vectors upload, no live retrieval yet; smoke evaluation is 12 known-answer
  queries; name-query margins are narrow (Phase 16 retrieval evaluation).
- Outputs live under target/ (not committed); a fresh clone cannot reproduce them without the earlier
  phase outputs and Voyage tokens.

## Phase decision
ACCEPTED. The accepted commit is recorded in commit.txt.

## Ratification statement
I, Uzair Azizuddin, reviewed the Phase 8 work order, repair-01 and its addendum, the step 1, 2, 3, 4 and 6
reports, the step 5 review, and the human-run evidence recorded above. I accept the local embedding half
(8a) - fact files, the Hadoop J08 cross-check, the local text and vector stores, and 313,813 voyage-4
vectors - at commit b395a80d9bb6ad6d0af441192aa09a66c320f450, with the human rulings R1-R4, carried minors and remaining risks recorded in this
file. The accepted outputs are under target/facts, target/crosscheck and target/embeddings (local, not
committed, backed up to ~/scholarchain-artifacts/phase-08); Phase 9 reads from them.

## Accepted commit
b395a80d9bb6ad6d0af441192aa09a66c320f450 (also in commit.txt).
