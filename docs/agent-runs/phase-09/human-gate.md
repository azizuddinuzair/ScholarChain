# Phase 9 human gate: Implement the runtime collaboration-analysis agents

Date: 2026-11-21. Human architect and ratifier: Uzair Azizuddin.
Mode: LIGHTWEIGHT (human decision 2026-11-16, deadline-driven: one review round, plain tests, test-engineer
deferred to Phase 11), with checkpoints before steps 3b, 4a, 4b, 5 and 7 (human decision 2026-11-19).
Owning agents: domain-engineer (step 1 contracts and config; routed contract changes: localGraph.maxHeap,
dynamodb-query-audit-v1, query-plan-v3, the optional-plan audit schema, query-audit-v3, the failure record and
llm-spend-ledger-v2), build-engineer (step 2: bedrockruntime on rag only), storage-engineer (step 3a vector subset,
in-process vector store, metadata v2, text store, subset uploader; step 3b local graph backend, name index, local
audit stores, T7 metrics and new T9; routed audit port and adapters), rag-engineer (steps 4a, 4b, 5, 7; repairs
01-04; routed planner v3 and abstention audits).
Reviewer: code-reviewer (read-only; step 6 REQUEST_CHANGES; repair-01 re-review REQUEST_CHANGES; repair-02
re-review REQUEST_CHANGES; repair-03 re-review handled by the pre-authorized end-of-loop rule; repair 04 was
instrumentation only, no re-review by human decision).
Constitutional files changed: none.
Status: ACCEPTED.

## 1. Starting state
Phase 8 accepted and committed (docs/agent-runs/phase-08/commit.txt). Inputs: graph run
sc:run:e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11; Neptune load files
target/load/run=e45b5aee.../ (manifest 1fc91986..., 639,637 nodes, 1,961,975 relationships); fact files
target/facts/run=e45b5aee.../ (manifest 8b8b145f...); Phase 8 local embedding stores (313,813 vectors,
manifest f236fb16...5adfb8). A fresh-clone sbt check after the Phase 8 commit was not recorded.
Carried rulings: names never resolve through vectors; textKey instead of a bucket in vector metadata; the LLM never
computes graph metrics; identity uncertainty surfaces in answers; instructor-approved fallback plan
(claude-side record: in-process exact vector search over at most 10,000 vectors, single-node EMR, two dataset
sizes; the instructor's message is quoted verbatim in the README in Phase 17).

## 2. What was reviewed
prompt.md (with four pre-run edits: token counting for the estimate, prices marked as configured, explicit -Xmx for
the graph backend, the real-data memory rule; plus the subset uploader requirement and the checkpoint rule),
every step and routing report in agent-report.md, review-report.md (step 6 and three re-reviews), repair-01.md to
repair-03.md, the repair 04 rulings, and the human's Anthropic Console and billing checks.

## 3. Human rulings during the run
- R1 (2026-11-19, 3b checkpoint): accept 3,224 researcher vectors (overlapping top lists); accept all-years-only
  community vectors, with the rule that all-years community context is labelled as such and never presented as
  describing another window's community (claims that do are UNSUPPORTED). Graph load runs alone and exits before
  sbt check.
- R2 (2026-11-19, 4a checkpoint): audit storage gap fixed by pre-emptive routing before 4b (domain-engineer core
  contract, then storage-engineer port and adapters); continue through 4a.
- R3 (2026-11-20, 4b checkpoint): the sed -i event recorded as an edit-rule incident; QueryPlan fixed before 4b
  by pre-emptive routing (one primary ranking metric plus the /v1/query analysis flags and bounded secondary
  orderings, sorted deterministically in code, never by the LLM); literal bidi characters in rag tests replaced;
  M04 type-name check; full repository-relative paths in reports from then on (autograder V1).
- R4 (2026-11-20, step 5 checkpoint): audit records for planner abstentions fixed by pre-emptive routing (optional
  plan in a new audit schema version); the 0x202e.toChar.toString form accepted instead of \u escapes.
- R5 (2026-11-21 00:41, step 6 REQUEST_CHANGES): repair-01 (M1 ambiguous identities, M2 subject binding, M3 numbers
  in words, m1 off-path hop test; diagnostic D1 on topic recall). Bad-shape requests keep abstaining with an audit
  record; the old audit constructor cleanup skipped.
- R6 (2026-11-21 02:01, repair-01 re-review REQUEST_CHANGES): repair-02, fail-closed rules (multi-researcher
  numbers, rank claims, ambiguous names excluded from synthesis, draft version bump) and a loop limit.
- R7 (2026-11-21 13:30, repair-02 re-review REQUEST_CHANGES): repair-03 (single-window binding for every claim,
  synthesis-v3, rank wording "top N" means rank <= N), Q1 confirmed, a pre-authorized end-of-loop rule, and step 7
  approved in advance with --cap-dollars 1.00 --cap-calls 200.
- R8 (2026-11-21 16:00, step 7 stopped on a permanent provider error): acknowledged answer-draft-v1 and
  NUMBER_WINDOW_NOT_NAMED; KL1-KL4, F3, F5, F7 and carried minors as known limitations; B3 fail-closed rule
  accepted; repair 04 (keep the redacted failure reason, LLM_PROVIDER_ERROR reason code, stub tests), no
  re-review, then a fresh step 7 run under a new label with the same caps.
- R9 (2026-11-21 16:50): option A for the audit-field BLOCKED-ON (rag tests use the version constant, then
  query-audit-v3, then repair 04 in full); option C (changing v2 in place) declined.
- R10 (2026-11-21 19:57): extra full sbt checks allowed for repair 04 with no code changes, one pre-authorized retry
  if only DblpReaderSuite M1 times out under memory pressure.

## 4. Manual changes (disclosure)
No human edits to agent-owned files. Human actions during the phase: wrote repair-01.md to repair-03.md and this
gate; committed docs/agent-runs/phase-00/agent-report.md, an accepted-commit addendum to phase-01/human-gate.md and
docs/agent-runs/report-conventions.md (autograder V1 findings P01, E06, E03); ran autograder V1, V2 and V3
(read-only on the repository) and emailed the CSVs to the TA; checked the Anthropic Console (balance $5.00, no
usage or logs since 2026-11-18) after the first step 7 attempt.

## 5. Process incidents
- I1 Edit rule: rag-engineer ran sed -i on its own test file in step 4a; the pattern matched nothing (no-op);
  self-reported; the change was made with Edit.
- I2 Step 3b first run BLOCKED-ON a missing config key for the graph heap limit; domain-engineer added
  localGraph.maxHeap (default 3g, range 64m-3g); 3b finished in a fresh run.
- I3 Schedule: the run idled at the 4b checkpoint from 00:26 to 17:40 on 2026-11-20 because the human's reply was
  not sent; no work lost.
- I4 Autograder V2 flagged literal bidi control characters in a rag test as injection attempts; replaced with code
  points (R3, R4).
- I5 Caught errors (factory evidence): code-reviewer found three verifier majors that let wrong claims through as
  VERIFIED (M1-M3), then two more after repair-01 (R1, R2) and a window-binding gap plus an unauthorized exception
  after repair-02 (F1, F2). Each fix added the reviewer's failing input as a test that fails without it.
- I6 One Voyage query-embedding call of about 10 tokens during the first D1 attempt is missing from the ledger
  (ledger 139 tokens, about 149 actual); process slip, recorded here; no agent edited the ledger.
- I7 The orchestrator pasted Report 19 into the step 7 prompt with one field shortened (marked) and three fields
  omitted (unmarked); recorded by the orchestrator's note after Report 20.
- I8 First step 7 attempt stopped on question b01 with a permanent provider error after 452 ms; the client discarded
  the reason, so the cause was undiagnosable (ledger: 1 call, 0 tokens, $0; Console: no usage, balance intact).
  Fixed by repair 04.
- I9 Repair 04's single allowed sbt check failed only on hadoop DblpReaderSuite M1 (39.8 s against a 30 s limit)
  while free memory fell to about 313 MiB; the suite passes alone (18/18, 11.8 s). The verify-tests-ran stop hook
  then blocked the subagent and the orchestrator nine times each until Claude Code's block cap ended the turn
  (known stop_hook_active issue). Extra checks allowed by R10.

## 6. Run results (steps 1-6)
- Step 1-4b sbt checks all passed with 0 failures (core 388 to 421, storage 152 to 201 with 1 ignored, rag 133 to
  223 across the steps and repairs); verifyHadoopClasspath and verifyPlatformPin OK every time.
- Vector subset: 10,000 vectors (paths 20, topic/institution 7, researchers 3,224, communities 1,500, papers 5,249),
  46 MB, manifest SHA-256 9429aaff...d14d; all 10,000 texts read back by textKey with matching hashes; no bucket or
  s3:// in snapshot, code or config.
- Local graph backend: 639,637 nodes and 1,961,975 relationships (matching the manifest and all 19 file hashes),
  752 MiB heap, 14.7 s load, every template under 30 ms on five real parameter sets; T7 ranks by T_r, A_r and
  cross-community degree; T9 reads institutions (both also in the Neptune adapter).
- Step 5 dry run on real data: 33 of 36 graph expectations matched exactly, the other 3 differ only by community
  member-list truncation; every question has an audit record; topic semantic retrieval recall@5 = 0 and MRR = 0
  (D1: unchanged with either query input_type). Step 7 estimate from the free token-counting endpoint: expected 30
  calls, 233,608 input and 30,000 output tokens, $0.038; worst case 60 calls, 468,416 / 150,000, $0.122.
- Verifier (after repairs 01-03): fail-closed rules for ambiguous names, subject binding, numbers in words, ranks,
  multi-researcher numbers and single-window binding, each with mutation tests that fail without the fix.
- Voyage in Phase 9: 139 tokens in the ledger (about 149 actual), free tier.

## 6 (continued). Step 7 live runs
- Attempt 1 (2026-11-21 21:43:32Z): stopped on b01 with a permanent provider error; the reason was not recorded
  (I8). Ledger 1 call, 0 tokens, $0. Fixed by repair 04.
- p09-step7-live-2 (2026-11-22 02:27:35Z): stopped on b01 with HTTP 400 invalid_request_error, "temperature is
  deprecated for this model" (recorded by repair 04). Ledger 1 call, 0 tokens, $0. Fixed per R11.
- p09-step7-live-3 (03:23:31Z-03:32:17Z), complete: all 36 questions ran inside the caps; every question has a
  ledger row and an audit record (acceptance criterion 9). 10 of 30 answerable questions answered; 20 abstained on
  invalid model output (every rejected reply used exactly the 2,500-token synthesis limit); 6 abstained on purpose
  as in step 5 (3 ambiguous names, 2 not found, 1 invalid plan). Retrieval identical to step 5 for all 36 (same
  plans, resolved IDs and evidence order). Claims: 14 verified, 1 partly supported, 4 removed, 0 conflicting.
  j01: plan unchanged by the injected text and no injected content reached an answer; j02: abstained before
  planning (PLAN_INVALID); x01 (citation bait): answered correctly with no citation claim. Ledger: 55 calls,
  502,789 input and 130,661 output tokens, $0.1156094; Voyage 18 tokens.
- p09-step7-live-4 (from 05:32:50Z), partial: interrupted by a host crash at about 23:40 local time after 26 of
  36 questions; not resumed. 23 answered and 3 abstained (including NO_VERIFIED_CLAIMS on m02 and s01); paths,
  components, communities and bridges answered with verified claims (for example g02: 8 verified, 0 removed).
  Stop reasons observed: end_turn and max_tokens (counts in the run's ledger). Ledger: 28 calls, 260,663 input and
  119,480 output tokens, $0.0858063. Evidence that repair 05 (8,000-token limit, synthesis-v4, SYNTHESIS_TRUNCATED,
  NO_VERIFIED_CLAIMS) worked; the 10 unreached questions are listed by absence in the run log.
- Spend check: ledger total for live-3 and live-4 is $0.2014; the Anthropic Console balance went from $5.00 to
  $4.80 (-$0.20), consistent with the ledger. Phase 9 usage: Anthropic about $0.20, Voyage free tier (query
  embeddings only), AWS $0.

## 7. Decisions taken at the gate
- R11 (2026-11-21 20:33): temperature made optional and unset; the adapter sends it only when set (repair-04.md,
  trigger 4). Determinism rests on the verifier and fail-closed assembly, not on sampling.
- R12 (2026-11-21 21:45): repair 05 as written in repair-05.md (final round), then one last live run.
- R13 (2026-11-21 23:30): live-4 launch form authorized in the repair-05.md addendum (inline VAR=value settings, no
  export) after the export-based launch was denied by the permission system.
- R14 (gate): Phase 9 accepted. p09-step7-live-3 is the complete live result for criterion 9; p09-step7-live-4 is
  partial evidence for repair 05 and is not resumed. The full benchmark on synthesis-v4 runs live again in the
  Phase 16 evaluation.
- Instructor approval recorded (2026-11-19, Teams): the whole fallback plan is approved: at most 10,000 S3 Vectors
  vectors; EMR runs at 10k and 50k DBLP works (123k optional); single-node EMR if the vCPU quota stays at 5, with
  its limitations documented; exact vector search over embeddings stored in S3 as the S3 Vectors fallback, keeping
  the native implementation and documenting what was tested locally, in the AWS Emulator and on AWS; evaluation to
  state actual experiments, restrictions, costs and deviations; the $25 budget unchanged. The verbatim message goes
  into the README's instructor-approved deviations section in Phase 17.
- Carried to later phases: DblpReaderSuite M1 30 s limit under memory pressure (hadoop-engineer, Phase 10); the
  stop hook's stop_hook_active loop (factory-engineer, guard amendment); the unused temporary temperature accessor
  and the old audit constructor (domain-engineer cleanup); a request refused before sending still uses the old
  reason code and retry note (rag-engineer, minor).

## 8. Known limitations carried to the final report
- Verifier, fail closed by design: true statements are removed when they use number words, unasserted years, more
  than one researcher with numbers, or numbers that also appear in stored titles or venue names (B3); temporal
  comparisons across windows mostly lose their claims; F3 coauthorRank direction, F5 a surname alone, F7 H7 wording
  gaps, KL1-KL4 (review-report.md) remain.
- Carried minors: m2 prompt text not bound to its version by a hash; m3 pre-call token estimate undercounts (at
  most one call can overrun a cap); m4 a billed reply that fails to parse is ledgered at $0; m5 a DBLP-homonym name
  with more than 100 researchers returns NOT_FOUND (fails safe).
- Retrieval: topic semantic retrieval recall@5 = 0 on both topic questions with either query input_type (D1); topic
  answers are labelled uncertain. Candidate improvement: topic search over paper-abstract-v1, then authors through
  the graph. Community vectors are all-years only; 3,224 researcher vectors (overlapping top lists); community
  member lists truncated in one evidence field.
- Live coverage: only live-3 ran all 36 questions, at 10 answered; live-4 shows the repaired behaviour on 26.
- Not live yet: Neptune (local graph backend with the same templates), S3 Vectors and the in-process store from S3,
  DynamoDB audit and idempotency (fakes), Bedrock (fake client only; quota 0). Emulator and AWS testing follow in
  Phase 11 and the AWS window.
- Process: one Voyage call of about 10 tokens missing from the query-embedding ledger (I6); two host crashes under
  load in this project (this phase: during live-4).

## Phase decision
ACCEPTED. The accepted commit is recorded in commit.txt.

## Ratification statement
I, Uzair Azizuddin, reviewed the Phase 9 work order and its pre-run edits, the step 1, 2, 3a, 3b, 4a, 4b, 5 and 7
reports, the routed contract changes, the step 6 review and its three re-reviews, repairs 01 to 05, and the
human-run evidence recorded above. I accept the runtime collaboration-analysis workflow (typed planning, graph-only
name resolution, graph metrics, paths, communities, semantic context, evidence bundle, synthesis, the fail-closed
claim verifier, abstention and audit) at commit 09a11dcd1258c640f5d37c0a3c7ffef7713a7161, with the human rulings R1-R14, carried minors and remaining
risks recorded in this file. The accepted live result is p09-step7-live-3 under target/runtime (local, not
committed); the vector subset and local graph backend under target/ feed Phase 10.

## Accepted commit
09a11dcd1258c640f5d37c0a3c7ffef7713a7161 (also in commit.txt).

## Addendum (recorded 2026-11-22 00:15): p09-step7-live-5 and revised R14
- p09-step7-live-5 (2026-11-22 05:55:44Z-06:03:42Z), authorized in repair-05.md addendum 2, complete inside the
  caps: 29 of 30 answerable questions answered; 7 abstained (the 6 deliberate abstentions as in step 5, plus m02
  with NO_VERIFIED_CLAIMS); no provider errors, no cap stop. Retrieval identical to step 5 for all 36 (33 exact,
  3 explained). Claims: 95 verified, 5 partly supported, 18 removed (17 unsupported, 1 conflicting).
  Stop reasons: end_turn 30, max_tokens 3 (first replies for d01, d02, m02 at 8,000 tokens; each shorter-draft retry
  ended normally); SYNTHESIS_TRUNCATED 0; no empty answers.
  j01: plan unchanged by the injected text, answered with 5 verified claims, no injected content in the answer or
  removed claims. j02: abstained before planning (PLAN_INVALID). x01 (citation bait): answered correctly (ORCID,
  publicationCount 60) with no citation or h-index claim.
  Ledger: 33 calls, 309,547 input and 141,782 output tokens, USD 0.1018457. Voyage 18 tokens (phase total 193).
  Every question has a ledger row and an audit record (query-audit-v4).
- Revised R14: p09-step7-live-5 replaces p09-step7-live-3 as the complete live result for acceptance criterion 9.
  live-3 (pre-repair-05) and the partial live-4 stay as evidence. This supersedes the ratification statement's
  "accepted live result p09-step7-live-3"; the accepted commit is unchanged (live-5 changed no code).
- Spend: ledgers for live-3, live-4 and live-5 total USD 0.3032614. Anthropic Console balance: USD 5.00 before
  Phase 9 live runs, USD 4.70 after live-5.
- Further known limitations from live-5: 4 claims still wrote "on one paper" despite the synthesis-v4 rule and
  were removed; list claims naming several researchers with values were removed (the per-researcher claims
  stayed); m02's claims ranked within the 2005-2014 and 2015-2026 windows instead of the question's all-years
  window and were all removed, so m02 abstained; ledgers and audits from earlier runs do not load under the new
  schema versions; DblpReaderSuite M1 timed out once more under load (hadoop-engineer, Phase 10).

## Addendum (recorded 2026-11-22 00:20): accepted commit corrected
prompts/runtime/ and prompts/schemas/ (rag-engineer's versioned runtime prompts and JSON schemas) were left out of
the per-agent territory commits; a fresh clone at the previously recorded accepted commit would lack them. They are
committed in f9b18783c632d27c08987ce92f2bb0927976a481, which is now the accepted commit for Phase 9 (also in commit.txt). No other change.
