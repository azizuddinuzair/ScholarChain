# Phase 10 human gate: Expose the runtime through RESTful microservices

Date: 2026-11-22. Human architect and ratifier: Uzair Azizuddin.
Mode: LIGHTWEIGHT (human decision 2026-11-16, deadline-driven: one review round, plain tests).
Status: IN PROGRESS. Session A (constitutional amendment 7) is ratified below. Session B (the Phase 10 work order,
docs/agent-runs/phase-10/prompt.md) follows in a fresh session after a Claude Code restart.

## Session A: constitutional amendment 7
Owning agent: factory-engineer (.claude/hooks/**, docs/agents.md). Reviewer: code-reviewer (read-only; step 2
REQUEST_CHANGES with minors m1, m2 and question Q1; repair 01 review APPROVE with one minor).
Constitutional files changed: .claude/hooks/guard-dangerous.sh, .claude/hooks/verify-tests-ran.sh,
.claude/hooks/test-hooks.sh, docs/agents.md (amendment 7 and decision 24 in section 5). CLAUDE.md and
.claude/settings.json unchanged.

### A1. Starting state
Phase 9 accepted commit f9b18783c632d27c08987ce92f2bb0927976a481 (docs/agent-runs/phase-09/commit.txt); HEAD 6989bbc
"phase-09 human: accepted commit corrected to include runtime prompts"; clean tree, pushed (checked 2026-11-22 00:26).
Sources of the amendment: autograder V1 R03 (no DynamoDB or S3 Vectors delete patterns), autograder V1 O02 (overlapping
writer entries), Phase 9 incident I9 (verify-tests-ran.sh blocked a subagent and the orchestrator 9 times in a row,
twice), and the pending version-pin item from Phase 2.

### A2. What was reviewed
docs/agent-runs/phase-10/prompt-session-a.md, the factory-engineer step 1 report, the code-reviewer step 2 report,
docs/agent-runs/phase-10/repair-01.md, the factory-engineer repair report and the repair review (all in
agent-report.md and review-report.md, Session A sections).

### A3. Human rulings
- 2026-11-22 00:30: stop-hook option A: classify changed paths; docs-only changes never block; code changes block
  the first stop, and a further stop while stop_hook_active is true is allowed with a visible warning; unknown paths
  count as code. Written into prompt-session-a.md before launch.
- 2026-11-22 07:55: repair-01.md rulings R1 to R8 (accept one block then warn with an evidence rule; fix the decision
  24 wording; make test (c) able to fail and add (c2); widen detection to prompts/** and docker/**, prompts/**.md is
  code; Q1 accepted as a limitation; settings.json deny rules carried; hooks live before ratification and the
  orchestrator departures recorded).
- 2026-11-22 08:45: R4 interpretation: the stricter reading factory-engineer implemented is accepted. config/*.md,
  project/*.md, and .scala, .sbt or .java files under docs/ stay code (fail-closed; keeps every block the previous
  hook applied). Recorded here only; not pasted into a session.

### A4. Manual changes (disclosure)
- 2026-11-22 about 00:35: removed the two allow entries for scripts/emr-smoke-run.sh from .claude/settings.local.json
  (human-owned, gitignored), 41 to 39 rules, because that script can drive AWS and Phase 10 does not need it.
- After Session A ended: deleted its scratch folder under /tmp/claude-1000/ (left by a guard-blocked rm -rf).
- No human edits to agent-owned files.

### A5. Process incidents
- I1. Hook scripts are read on every call, so the edited guard and stop hook were live in Session A before
  ratification. "Effective only after ratification and restart" holds literally only for settings files. No harm.
- I2. Both subagents ran in the background in both rounds; the orchestrator reported that its Agent tool exposed no
  foreground switch. Steps still ran strictly one after another.
- I3. The first step 2 reviewer prompt replaced the step 1 diff with a placeholder note; the orchestrator stopped that
  reviewer before it reported and reran it with the full report. Only the rerun is archived.
- I4. Both rounds' subagent reports came back with <, > and & escaped as HTML entities; the orchestrator restored
  those characters in the archived reports and changed nothing else.
- I5. The guard held: it blocked two step 1 commands that contained blocked phrases only as text, and in the repair
  a scratch rm -rf with a variable path and a grep of settings.json mentioning a terraform phrase. No workaround;
  the Read tool was used instead.

### A6. Results
- Step 1: test-hooks.sh 387 passed; 18 of the new tests fail against the old hooks.
- Repair 01: test-hooks.sh 392 passed, 0 failed; three R4 tests fail against the pre-repair hook; deliberately
  broken copies show test (c) and test (c2) failing. bash -n and executable bits pass on every hook;
  .claude/settings.json parses; validate-agent-files.sh PASS; settings.json, format-scala.sh and
  protect-constitution.sh unchanged.
- Version pins: decision 22 (amendment 4) already pins Scala 3.3.x LTS, Spark 4.1.x and Hadoop 3.4.x to
  emr-spark-8.1.0; no change needed. The pending pin item is closed.

### A7. Decisions taken at the gate
- One block then warn accepted, with the evidence rule: every implementation step report pastes an observed passing
  sbt check tail after its last code edit, and code-reviewer checks it. Carried into the Session B work order.
- settings.json deny rules for the new forms: carried (guard-dangerous.sh is the enforcing control).
- Repair review minor m1: carried as a known limitation (loop limit reached).

### A8. Known limitations
- No test covers a *.md file under src/ outside the resources folders; removing *.md from the detection line would
  let such a file stop silently with all tests passing (repair review m1).
- The warning is a systemMessage shown to the human, not to the model; the orchestrator may not see a subagent's
  warning (Q1). Mitigated by the evidence rule.
- While stop_hook_active is true, every further stop is allowed with the warning, even after more edits (inherent to
  stop_hook_active).
- Root build dotfiles are not detected by the stop hook.
- The guard matches command text; the new forms are not mirrored as settings.json deny rules.

### Amendment 7 ratification
I, Uzair Azizuddin, reviewed the Session A work order, the factory-engineer step 1 and repair reports, the
code-reviewer step 2 and repair reviews, repair-01.md and the validation output recorded above. I ratify amendment 7
(guard-dangerous.sh DynamoDB and S3 Vectors delete patterns, the verify-tests-ran.sh loop fix with docs-only
classification, the nested-paths precedence rule, and decision 24) at the commit recorded on the next line, with the
rulings and limitations recorded in this section. It takes effect for Session B after a Claude Code restart.
Amendment 7 commit: 46bc5ed4bf8e1964a3f4ed271fa698adde15c814

### Session A addendum (recorded 2026-11-23)
Post-restart probes, 2026-11-22 14:41, fresh default-mode session: `echo 'aws dynamodb delete-table --table-name X'`
and `echo 'aws s3vectors delete-index --index-name X'` were both blocked by guard-dangerous.sh with the DynamoDB and
S3 Vectors deletion messages; neither command ran.

## Session B: Phase 10 work order
Owning agents: domain-engineer (step 1, repair A: API contracts, error codes, config-v8, traceId fields, cursor cap and
backoff config), build-engineer (step 2: sqs on storage, sparkAnalytics classpath guard, services jar), storage-engineer
(step 3: job queue, idempotency store, job store, emulator readiness), service-engineer (step 4, repair C: three
services, R4 properties, local smoke, trace propagation, cursor check, worker backoff), hadoop-engineer (step 5:
cluster driver, chunked expansion, skew notes, DblpReaderSuite limit), test-engineer (step 5 routing: one test
expectation updated for chunked expansion), spark-engineer (step 6, repair D: spark-submit entry, driver collects
table), documentation-engineer (step 7: root README), rag-engineer (repair B: traceId on audit records).
Reviewer: code-reviewer (read-only; step 8 REQUEST_CHANGES with one major M1 and six minors; repair 02 review APPROVE
with one new minor).
Constitutional files changed in Session B: none (amendment 7 was ratified in Session A).

### B1. Starting state
Amendment 7 commit (above) on top of the Phase 9 accepted commit f9b18783c632d27c08987ce92f2bb0927976a481. Inputs: the
Phase 9 local runtime assets under target/ (local graph backend, 10,000-vector subset, benchmark-v1). Launch
2026-11-22 about 15:00 CST: Claude Code CLI from a WSL shell with the project keys, `claude --permission-mode
acceptEdits`, allow list in .claude/settings.local.json (human-owned, gitignored): the 39 rules after removing the two
emr-smoke-run.sh entries plus Bash(timeout * java *) and Bash(nohup timeout * java *), 41 rules. Phase 9 ran in the
VS Code extension's "Edit automatically" mode, which is the same acceptEdits mode (recorded here as asked in the
Phase 9 handoff).

### B2. What was reviewed
docs/agent-runs/phase-10/prompt.md, step 1-7 reports (including the blocked first step 5 run, the test-engineer routing
and the rerun), the step 8 review, docs/agent-runs/phase-10/repair-02.md, repair step A-D reports and the repair
review (agent-report.md and review-report.md, Session B sections).

### B3. Human rulings
- 2026-11-22 at launch: no checkpoint stop; cut line 3 applied (no local spark-submit); GET /metrics and circuit
  breakers kept (both in the course spec).
- 2026-11-22 22:50: repair-02.md rulings R1-R7 (repair M1 trace propagation, retryable mapping, cursor bound, worker
  backoff, Spark README; carry the idempotency 502-after-partial-failure and lost-redelivery minors; accept the
  evidence route deviation).
- 2026-11-23: accept the repair; carry m-R3a and the reviewer's out-of-scope risks (B8). The idle-polling risk
  (receiveWaitSeconds = 0) is handled in the Phase 12-13 work order addendum: the cloud environment sets SQS long
  polling to 20 seconds through config, no hardcoding.

### B4. Manual changes (disclosure)
- .claude/settings.local.json: two java allow rules added before launch (B1).
- No human edits to agent-owned files.

### B5. Process incidents
- I6. The first step 5 run was BLOCKED: a test-engineer test still expected giant teams to get no pairs. Routed to
  test-engineer, who updated the expectation in tests/**; step 5 reran in a fresh context with no further code change
  and passed. Owner separation held.
- I7. Stop hook (decision 24): after its first block, the first step 5 run probably stopped a second time with the
  "tests not verified" warning, and the orchestrator's own stop may have been let through once while test-engineer
  ran; the orchestrator did not see the warning either time (known limitation Q1). Later passing sbt checks cover both;
  every step and repair step has a passing sbt check after its last code edit (evidence rule met).
- I8. Off-list commands: step 7 ran `claude --version`, which the work order excluded; several steps used read-only
  commands not on the list (sed -n, cut, command joins). None wrote files or worked around a guard.
- I9. Subagents ran in the background as in Session A; steps still ran strictly one after another.

### B6. Run results
- Tests: 1,708 after repair 02 (sbt check passed after steps A, B and C with all three classpath guards OK).
- Real-data smoke (step 4): the three services started from the services jar, one at a time (never all three at once);
  they need -Xmx1536m rather than -Xmx1g; 3 live Anthropic calls, USD 0.0082; project LLM total about USD 0.31.
- Hadoop: ToolRunner cluster driver runs J01-J09 in local mode from URIs; chunked expansion fixture exact; real outputs
  unchanged (no team exceeded the cap in any run).
- Spark: GraphPipelineMain takes its master from spark-submit (entry proved by test; spark-submit not run locally);
  driver-collects table lists 39 call sites.
- README: agent catalog, replay section, version record and local service commands; allowed local commands replayed.
  NOT RUN (need the human or AWS): interactive claude sessions, the in-session dangerous-command probe, the replay
  exercise on a branch; carried to the Phase 17 README completion.

### B7. Decisions taken at the gate
- Accept Phase 10 at the commit below.
- Evidence route deviation accepted: GET /v1/evidence/{evidenceId} keeps the spec's path; queryId is a required query
  parameter (evidence IDs are scoped to one query's bundle); a missing queryId returns 400 with a traceId. Listed in
  the report's deviations.
- Task sizing for Phase 12: each service task needs at least 2048 MiB.

### B8. Known limitations carried to the final report
- m-R3a: when a neighbours list reaches the cursor cap, the last page has no next cursor, indistinguishable from the
  true end of the list.
- Retrying the same Idempotency-Key after a partial failure keeps returning 502 (client workaround: a new key).
- A crashed job can lose one redelivery.
- Audit read failures map to 502 retryable even when the stored record is corrupt.
- receiveWaitSeconds = 0 lets an idle worker poll with no pause (handled by configuration in Phase 12-13).
- The Spark example limits (5 and 10) are hardcoded rather than read from config.
- The rag-engineer half of the temperature/audit cleanup (a request refused before sending still uses the old reason
  code and retry note) is carried.
- The three services were never run at the same time locally (memory); first joint run is in the AWS window.

## Phase decision
ACCEPTED.

## Ratification statement
I, Uzair Azizuddin, reviewed the Phase 10 Session A work order and amendment 7 records (ratified above), the Session B
work order, the step 1-7 reports including the step 5 routing, the step 8 review, repair-02.md, the repair A-D reports
and the repair review, and the evidence recorded above. I accept the Phase 10 RESTful microservices (query-api,
evidence-graph-api, job-worker with versioned routes, typed errors, idempotency, async jobs, authentication, trace IDs,
health and readiness, metrics and circuit breakers), the Hadoop cluster driver with chunked pair expansion, the Spark
spark-submit entry, the sparkAnalytics classpath guard and the root README, at the commit recorded below, with the
rulings, carried minors and remaining risks recorded in this file.

## Accepted commit
1bd4415017e48203a010ac05e5d9a3f3e72dc79f (also in commit.txt).

## Addendum (recorded 2026-11-23 02:10): accepted commit corrected
After the gate push, `git status --short` showed project/SparkClasspathGuard.scala untracked: the build-engineer
territory commit named only build.sbt and project/Dependencies.scala, and build.sbt references this guard, so the
commit recorded above would not build from a clean checkout. The file was committed unchanged as a build-engineer
follow-up ("phase-10 build-engineer: sparkAnalytics classpath guard source (missed in the territory commit)"). The
accepted commit is corrected to that follow-up commit, recorded on the next line and in commit.txt. The ratification
statement above applies to the corrected commit. No other file changed.
Corrected accepted commit: 074b882999a3b528550ec55bebc5715d08e25959
