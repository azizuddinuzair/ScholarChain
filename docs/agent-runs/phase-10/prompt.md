# Phase 10 Session B work order: Expose the runtime through RESTful microservices (+ window-critical backtracks)

Human architect: Uzair Azizuddin. Date: 2026-11-22. Source: `docs/course-spec.md`, "Phase 10", plus backtrack items
from autograder V2/V3 and the Phase 9 gate (D68, D69, D70, D71, D19, D72, D25, D75, D76) that the AWS window depends on.
Session A (constitutional amendment 7) is ratified in docs/agent-runs/phase-10/human-gate.md; this session runs after
the restart, so the new guard patterns and the stop-hook rule (decision 24) are in effect.
Human decision at launch (2026-11-22): no checkpoint stop for this run; continue through step 8, then stop.
Mode: LIGHTWEIGHT (contract check as step 1, one review round, one full `sbt check` per step, plain tests).
Cost: steps 1-8 make no paid call except the step 4 real-data smoke: at most 5 Anthropic calls, cap $0.10, and at
most 500 Voyage query-embedding tokens (free tier). Running total so far: about $0.30 (Anthropic, Phase 9 ledger
USD 0.3033); AWS $0.

## Orchestrator procedure
1. Run steps 1, 2, 3, 4, 5, 6, 7, 8 strictly in order, one at a time, each delegated to the named agent. Paste this
   whole work order, plus the prior step reports a step lists under "Needs", into each subagent prompt. No summaries
   or file references in their place. If the Agent tool runs a subagent in the background, wait for its final
   report before starting anything else; never run two subagents at once; never end the session while one runs.
2. No checkpoint stop (human decision at launch). Stop only on BLOCKED-ON human, FAILED, a resource stop, or after
   step 8.
3. BLOCKED-ON: route to the named owner, then rerun the blocked step in a fresh context. Owner `human`: stop and
   present. Expected: step 2 build-engineer -> dependency-updater only if the AWS SDK version would change (it must
   not).
4. Long commands: nohup with a log under target/, then bounded foreground waits (timeout 160 tail --pid) with free -h
   each time; sbt check stops if available + free swap < 1 GiB, real-data runs if available < 1 GiB; never a
   real-data JVM and sbt check at once; never run_in_background.
5. Records: docs/agent-runs/phase-10/agent-report.md and review-report.md already contain "# Session A: amendment 7".
   Never overwrite them. After step 8 (or on any stop), append "# Session B: Phase 10" followed by the implementation
   step reports verbatim, in order, to agent-report.md, and the step 8 review verbatim to review-report.md, using the
   Edit tool, leaving all Session A content unchanged. Do this in every case including BLOCKED-ON, FAILED and
   REQUEST_CHANGES.
6. REQUEST_CHANGES: stop and present. The human writes repair-02.md; only its named blockers are repaired; minors are
   carried. One repair round, then same-class findings become known limitations.
7. Evidence rule (amendment 7, human ruling R1): reject an implementation step report that lacks an observed passing
   `sbt check` tail run after the step's last code edit, and rerun that step's check. If a stop-hook warning ("tests
   not verified") appeared during a step, the report must say so.

## Command forms (unattended run, accept-edits with a pre-approved list)
Anything not on the list stops the run waiting for the human, so use only these forms: `sbt ...`,
`nohup sbt ... > target/<name>.log 2>&1 &`, `timeout <s> sbt ...`, `timeout <s> java ...`,
`nohup timeout <s> java ... > target/<name>.log 2>&1 &`, `timeout 160 tail --pid=<PID> -f /dev/null`, `free -h`,
`df -h`, `ls`, `find`, `grep`, `head`, `tail`, `wc`, `sort`, `diff`, `sha256sum`, `du`, `pgrep`, `ps`, `date`,
`git status`, `git diff`, `git log`, `mkdir -p`, `bash -n`, and `curl -s http://127.0.0.1:<port>/...` or
`curl -s http://localhost:<port>/...` with the URL written immediately after `-s` (options such as -X, -H, -d, -w
after the URL). Start every long-lived process (service JVMs) under `timeout <seconds>` so it exits by itself; never
use kill. Keep commands simple (one command, or `cd <dir> && <command>`), no `$(...)`, loops or pipes into
interpreters. Do not run spark-submit, claude, or any other command outside this list; if a step asks for one,
record it as NOT RUN (needs human approval) with the exact command, and continue. Read and search files with the Read,
Grep and Glob tools where possible.

## Report rules
- FILES CREATED / FILES MODIFIED list every changed file with its full repository-relative path.
- Outputs under target/ go in a separate BUILD OUTPUTS list.

## Fixed inputs and carried rulings (all steps)
- Phase 9 accepted state (commit f9b18783c632d27c08987ce92f2bb0927976a481): QueryWorkflow entry point, QueryMain,
  the verifier (fail-closed rules H1-H11 plus B3), the local graph backend, the in-process vector subset (10,000
  vectors, manifest under target/), the audit port. Paths and versions from docs/agent-runs/phase-09/agent-report.md.
- Launch: CLI from a WSL shell with SCHOLARCHAIN_ANTHROPIC_API_KEY and SCHOLARCHAIN_VOYAGE_API_KEY set (presence
  checks only); plain ANTHROPIC_API_KEY absent; SCHOLARCHAIN_ENVIRONMENT=local and the real model IDs for any run
  (inline VAR=value prefixes; export and printenv are blocked).
- Services use only the JDK HTTP server (com.sun.net.httpserver) and the project's JSON library: no new HTTP
  library. Routes are thin; all logic lives in services and ports.
- At least three independently deployable services (separate main entry points, separate health endpoints, each
  scalable on its own in Phase 12): query-api, evidence-graph-api, job-worker.
- Every external store and queue is reached through a port with a local adapter and an AWS adapter selected by config
  (the five switches plus graphBackend local|neptune, stores local|aws, queue local|sqs). The AWS adapters are tested
  against fakes only in this phase.
- No AWS SDK or LLM client may reach the Hadoop classpath; the AWS SDK must also stay off the sparkAnalytics
  classpath (step 2 adds an automated guard).
- Nothing tunable hardcoded: values come from config/ (domain-engineer).
- Hadoop and Spark code that will run on EMR must use Hadoop FileSystem / Spark paths for all IO (s3://, hdfs://,
  file://), never java.io.File, and must take the master and all paths from arguments or config.
- Never run `sbt clean` (local runtime assets live under target/).

## Step 1: domain-engineer (contract check, API contracts, config, cleanup)
Territory: modules/core/**, config/**.
Contract check (report only): the existing core records the services will expose (AnswerResponse, AnswerClaim,
EvidenceItem, EvidenceBundle, QueryPlan, audit records), the existing config sections for runtime, and which
switches exist. Then:
1. API contracts (versioned, with frozen JSON examples in tests): QueryRequest (question, constraints, analysis,
   retrieval, output, mode sync|async), QueryAccepted (async: queryId, jobId, status, statusUrl), JobRecord (state
   QUEUED|RUNNING|SUCCEEDED|FAILED, stage, timestamps, error, resultUrl), EvidenceView, ExplainView (plan, stages,
   template IDs, indexes, prompt/model versions, evidence IDs, verification outcomes, latency and retry counters; no
   prompt text, no secrets), NeighborsPage (cursor), ApiError (error code, message, traceId, retryable), the
   IdempotencyRecord (key, request hash, response reference, state).
2. Error codes mapped to the spec's status table: 400, 401, 403, 404, 409, 422, 429, 502, 503, 504, 500.
3. Config: api (ports per service, auth token env var name SCHOLARCHAIN_API_TOKEN, request size limit,
   synchronousDeadlineMs 15000, per-downstream timeouts, retry limits for idempotent reads, circuit breaker
   thresholds, rate limit per token, LLM budget per hour that maps to 429, idempotency TTL), jobs (queue name,
   visibility timeout, max receives before dead-letter), graph exploration limits (depth 1..3, limit 1..200, edge-type
   allowlist), and the emulator profile (per-service endpoint override and a trust-store path, accepted only when
   SCHOLARCHAIN_ENVIRONMENT=emulator, refused otherwise).
4. D76 cleanup, if cheap: remove the unused temporary temperature accessor and the old audit constructor. If a
   storage test uses the old constructor, do not edit it: list it in the report for step 3 (storage-engineer) and
   keep the constructor deprecated instead of removing it if removal would break storage before step 3 runs.
Tests: serialization, frozen examples, error-code mapping, config defaults, refusals.
Done when: sbt check passes.

## Step 2: build-engineer (queue client, classpath guard, service entry points)
Territory: build.sbt, project/Dependencies.scala. Needs: step 1 report.
1. Add software.amazon.awssdk:sqs to storage only, at the AWS SDK version already in project/Versions.scala. If the
   ledger version would change, BLOCKED-ON dependency-updater.
2. Add a guard task (like verifyHadoopClasspath) that fails if any AWS SDK or LLM client is on the sparkAnalytics
   runtime classpath; wire it into check (D25).
3. Make the services project produce a runnable jar with the three main classes discoverable (packaging only; Docker
   files come in Phase 12-13). Report the sbt task that builds it, the jar path under target/, and the exact
   `java -Xmx1g -cp <jar> <main class>` command for each service, which step 4 uses.
Done when: sbt check passes with all guards OK.

## Step 3: storage-engineer (job queue, idempotency store, emulator readiness)
Territory: modules/storage/**. Needs: steps 1, 2 reports.
1. JobQueue port: local in-process adapter (bounded, with dead-letter after max receives) and an SQS adapter (send,
   receive with visibility timeout, delete, dead-letter by redrive), tested against a fake.
2. IdempotencyStore port: conditional create (same key + same request hash returns the stored response reference;
   same key + different hash is a conflict), local file adapter and DynamoDB adapter (fake-tested), parity tests.
3. JobStore for JobRecord (local + DynamoDB, conditional state transitions QUEUED->RUNNING->SUCCEEDED|FAILED).
4. Emulator readiness: every AWS adapter (S3, DynamoDB, S3 Vectors, Neptune data, SQS) honours the step 1 endpoint
   override and trust store when the emulator profile is active. Unit-test the client configuration only; the
   emulator suite itself runs in Phase 11.
5. D76: if step 1 listed a storage test using the old audit constructor, update that test to the current
   constructor.
Done when: tests pass and sbt check passes.

## Step 4: service-engineer (three services, R4 properties, local smoke)
Territory: modules/services/**. Needs: steps 1-3 reports and the Phase 9 QueryWorkflow entry point.
1. query-api: POST /v1/query (sync within synchronousDeadlineMs, else or on mode=async enqueue and return 202 with
   QueryAccepted), GET /v1/jobs/{jobId}, GET /v1/jobs/{jobId}/result, GET /v1/explain/{queryId},
   GET /v1/queries/{queryId}/evidence.
2. evidence-graph-api: GET /v1/evidence/{evidenceId}, GET /v1/graph/nodes/{nodeId},
   GET /v1/graph/nodes/{nodeId}/neighbors (direction, depth 1..3, limit 1..200, edgeTypes allowlist, cursor);
   unbounded or out-of-range requests rejected with 400/422. Uses only the graph port templates.
3. job-worker: consumes the JobQueue, runs QueryWorkflow, writes JobRecord transitions and results; poison messages
   go to the dead-letter path after max receives.
4. Every service: GET /healthz (liveness, no dependency calls), GET /readyz (graph loaded, vector snapshot loaded,
   stores and queue reachable), GET /metrics (JSON counters: requests by route and status, latency p50/p95/p99,
   LLM calls and tokens, verification status counts, abstentions). Request IDs and trace IDs (accept traceparent or
   X-Request-Id, else generate; propagated into the workflow and audit; returned in every response header and every
   error body). Structured JSON logs with traceId on every line; no secrets, keys, tokens or full payloads in logs or
   responses. Bearer-token authentication (token from the env var named in config; constant-time compare; 401 without,
   403 for a token lacking the scope for a route if scopes are used). Idempotency-Key on POST /v1/query (replay
   returns the stored response; different body returns 409). Rate limit and LLM budget -> 429. Timeouts -> 504,
   downstream failure -> 502, not ready -> 503, all with traceId and retryable flag. Circuit breaker around the LLM
   and graph ports (required by the course spec). Bounded thread pools.
5. Composition root wires ports from config (local backends by default).
Tests (spec list): successful synchronous query; asynchronous path end to end through the local queue and worker;
invalid JSON; unsupported constraint (422); missing evidence (404); idempotent repeat and conflicting repeat (409);
timeout and downstream failure; unauthorized (401); health vs readiness distinction; full query-to-evidence
lifecycle with fakes (query -> claims with evidence IDs -> evidence fetch -> explain). All with the scripted fake LLM.
Real-data local smoke (no sbt running at the same time): start each service from the step 2 jar with
`nohup timeout 900 java -Xmx1g -cp <jar> <main class> > target/p10-smoke/<service>.log 2>&1 &` (inline VAR=value
prefixes for SCHOLARCHAIN_ENVIRONMENT=local, the model IDs and SCHOLARCHAIN_API_TOKEN set to a throwaway test value
that is never printed); stop below 1 GiB available. Then, with curl to 127.0.0.1: healthz/readyz on all three, one
neighbors call, one async query in dry-run mode through the worker, and at most 5 live synchronous queries (cap $0.10,
5 calls), fetching evidence for one returned claim and its explain record. Record status codes, latencies, trace IDs
and the ledger total. Wait for all service JVMs to exit (timeout) before the step's sbt check.
Done when: tests pass, the smoke is recorded, and sbt check passes.

## Step 5: hadoop-engineer (cluster driver, giant teams, skew notes, test robustness)
Territory: modules/hadoop/**. Needs: step 2 report.
1. D68: a cluster-mode PipelineDriver (Hadoop Tool / ToolRunner) that runs J01-J09 in order on input and output URIs
   from arguments (s3://, hdfs://, file://), with run ID and snapshot from the manifest, fail-if-exists outputs, and
   counters plus run-outputs.json written under the output root. Packaged by packageJobs with Hadoop as provided.
   Test: run the driver in local mode on the repository samples to a temp dir and compare record counts and counters
   with the existing local pipeline run on the same samples.
2. D69: replace "teams above maxPairExpansionPerWork get no pairs" with chunked (row-block) expansion: a giant team's
   pair rows are split into blocks emitted to different reducers so every team is fully expanded; the counter
   records chunked teams. Fixture test with a small test-configured cap: exactly n(n-1)/2 pairs, no duplicates, no
   self-pairs, same provenance fields. Real outputs do not change (0 teams exceeded the cap in all runs).
3. D70 and documentation: in modules/hadoop/README.md, a "Large teams and skew" section: pair expansion policy,
   chunking, blocking caps and why a capped streaming reducer bounds memory, the counters, and a pointer to the
   Phase 8 J08 cross-check (0 differences over 745,275 keys) as evidence. Also the exact driver command line for
   EMR (the Phase 13 script will call it).
4. D75: DblpReaderSuite M1's 30 s limit timed out twice during full checks under memory pressure in Phase 9. Make it
   robust: take the limit from test configuration with a larger default, or use a lighter fixture, while keeping a
   test that fails if the reader becomes pathologically slow. Report the old and new limits and the observed time.
Done when: tests pass and sbt check passes.

## Step 6: spark-engineer (spark-submit entry, driver collects)
Territory: modules/spark/**. Needs: step 2 report.
1. D71: GraphPipelineMain runs under spark-submit from the packaged jar: master from spark-submit (no hardcoded
   master), all paths from arguments as Hadoop/Spark URIs, no java.io.File IO on data paths. Do not run spark-submit
   in this session (human decision at launch, cut line 3): prove the entry point with a test that calls main with
   file:// URIs on the repository samples and --master supplied the way spark-submit supplies it. Report the exact
   EMR spark-submit command.
2. D19: a "Driver collects" table in modules/spark/README.md: every collect / take / first / toLocalIterator call
   site (file:line), what it returns, and why it is bounded (aggregate, top-N with N from config, bounded path).
Done when: tests pass and sbt check passes.

## Step 7: documentation-engineer (root README skeleton)
Territory: README.md. Needs: steps 4, 5, 6 reports and docs/agents.md.
D72: a root README.md with: project title and student identity (Uzair Azizuddin); one-paragraph problem statement;
architecture summary; agentic workflow summary; an agent catalog with one row per submitted subagent (name,
purpose, owned paths, tool fence, prerequisites, an exact "Use the <agent> agent to ..." instruction, the
deterministic verification command, expected report fields) built from docs/agents.md and .claude/agents/*.md;
"Reproducing the agentic workflow" with the course's 11 steps in project form (exact `claude` launch from a shell,
agent validation command, the dangerous-command probe, how to replay a phase from docs/agent-runs/phase-NN/prompt.md,
when to run code-reviewer or test-engineer, BLOCKED-ON routing, comparison with archived evidence); one bounded
replay exercise a grader can run without AWS (validation, probe, replay a small phase on a branch, sbt check,
compare); a version record (Claude Code, JVM, sbt, Scala, Spark, Hadoop, Python, Terraform and AWS CLI when added)
with the command that checks each; required environment variable names without values; local build and test
commands; how to start the three services locally (from the step 4 report) with example requests; an
"Instructor-approved deviations" section with placeholders the human fills with the verbatim messages; and clearly
marked sections "added in Phase 12-17" for Terraform, deployment, experiments, report and cleanup. Replay every
documented command that is on this work order's command list and needs neither AWS nor a paid call, and report the
observed output; list every other documented command as NOT RUN (needs human approval or AWS) for the human to
replay at the gate.
Done when: the README exists and every allowed local command was replayed.

## Step 8: code-reviewer (one round)
Needs: all prior reports. Read-only. APPROVE or REQUEST_CHANGES; each finding with severity, file:line, concrete
failing input, owner. Check in this order:
1. Routes are thin; no retrieval or verification logic in routes; graph exploration bounded and allowlisted.
2. Every error response carries a traceId; status codes match the spec table; retryable flags sensible.
3. Auth on every non-health route; no secret, key, token or full payload in logs or responses; health checks expose
   nothing sensitive.
4. Idempotency semantics (replay, conflict) and job state transitions are conditional and race-safe.
5. Async path: queue, worker, dead-letter, job record; no unbounded thread or queue growth; circuit breakers present.
6. Request and response examples match the frozen contract tests; at least one end-to-end test reaches an
   evidence-backed answer.
7. Hadoop driver: real ToolRunner job chain, URIs only, fail-if-exists, counters; chunked expansion exact; D75 test
   still fails on a pathological slowdown.
8. Spark entry: no hardcoded master, URIs only; the collect table matches the code.
9. Classpath guards (Hadoop and sparkAnalytics); sqs only on storage; no new library.
10. README commands match the code; replayed ones show observed output; no invented results.
11. Evidence rule: every implementation step report has an observed passing sbt check tail after its last code edit.

## Cut lines (decided at launch, 2026-11-22)
Applied: cut 3 (step 6 entry check by test only, no local spark-submit). Not cut: GET /metrics and circuit breakers
(both in the course spec), D69 chunking. If a step cannot finish for time or resources, stop with BLOCKED-ON human
rather than cutting on your own.
Never cut: auth, trace IDs, typed errors, idempotency, async jobs, the three services, the Hadoop driver, the README
catalog and replay section.

## Out of scope
test-engineer adversarial suite and end-to-end case (Phase 11), emulator suite and session (Phase 11), Docker images,
Terraform and scripts (Phases 12-13), live AWS calls, T5 on a local Gremlin server (optional, Phase 11 if time), the
rag-engineer half of D76 (a request refused before sending still uses the old reason code and retry note; carried).

## Phase acceptance criteria
1. Three independently startable services with health and readiness endpoints.
2. Routes do not embed retrieval algorithms; graph exploration is bounded.
3. Error responses include trace IDs and follow the status table; health checks expose no secrets.
4. Idempotency-Key works for replay and conflict; async jobs run through the queue and worker with dead-letter.
5. Request and response examples match contract tests; one end-to-end API test reaches an evidence-backed answer;
   the real-data smoke is recorded within its caps.
6. The Hadoop cluster driver runs J01-J09 in local mode from URIs; chunked expansion is exact; DblpReaderSuite M1 is
   robust under load.
7. GraphPipelineMain has a spark-submit entry with no hardcoded master; the collect table is complete.
8. The root README has the agent catalog, the replay section and a replayed bounded exercise.
9. Every implementation step report carries an observed passing sbt check tail after its last code edit.
10. code-reviewer returns APPROVE, or REQUEST_CHANGES with only minors left after one repair.
