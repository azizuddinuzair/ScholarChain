# Session A: amendment 7

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 10 Session A, Step 2 (one round, read-only): review of the constitutional amendment 7 diff that factory-engineer prepared in Step 1.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none. I have no shell. I used only Read and Grep on these files:
- `/home/rezas/ScholarChain/.claude/hooks/guard-dangerous.sh`
- `/home/rezas/ScholarChain/.claude/hooks/verify-tests-ran.sh`
- `/home/rezas/ScholarChain/.claude/hooks/test-hooks.sh`
- `/home/rezas/ScholarChain/docs/agents.md`
- `/home/rezas/ScholarChain/.claude/settings.json`
- `/tmp/claude-1000/-home-rezas-ScholarChain/b142d0fe-fbc4-4b5d-b851-aeb3bd4d2ae2/scratchpad/old-hooks/guard-dangerous.sh` (the pre-change copy)

TEST RESULTS: I could not run any test, so all the evidence here is factory-engineer's observed output:
- `bash .claude/hooks/test-hooks.sh`: 387 passed, 0 failed, exit 0.
- The same suite against the pre-change hooks: 369 passed, 18 failed, exit 1. So the new cases fail on the old behaviour.
- `bash -n` and the executable-bit check passed on all six hooks.
- `settings.json` and `.mcp.json` parse as JSON.
- `validate-agent-files.sh`: RESULT: PASS.

This evidence supports the guard change. It supports the stop-hook change, except that the docs-only branch is never run by any test (finding m2). `sbt check` was not needed, because no Scala or build source changed.

VALIDATION RESULTS:

Verdict: **REQUEST_CHANGES** (two minor findings, both owned by factory-engineer; no critical or major finding).

**Check 1: guard patterns.** Confirmed by reading the code.
- `guard-dangerous.sh:203-232` adds the DynamoDB and S3 Vectors rules. They match on `$norm`, the whole command with quotes, backslashes and newlines turned into spaces. So they catch the command inside `bash -c` and `sh -c`, after `env` and `VAR=value` prefixes, across line continuations, newlines and `&&` / `;` / `||` chains. `${S}` allows global options such as `--region`.
- Test cases cover each new pattern, including the `bash -c` and `env` forms (`test-hooks.sh:141-179`). Read-only allow cases are at `:181-193`.
- No listed read-only command hits any rule. Each new rule is tied to its operation name, and the generic rule at `:233` matches none of `describe-*`, `list-*`, `get-*`, `query`, `scan` or `query-vectors`.
- No existing rule was weakened. The old copy's Terraform (`:90`, `:95`), `s3 rb` (`:154`), EMR (`:177`), generic destructive-AWS (`:187`) and secret-material (`:337`) lines are identical to the new `:94`, `:99`, `:158`, `:181`, `:233` and `:383`.
- The course-required coverage already had tests: `test-hooks.sh:74`, `84`, `123`, `125`, `130`, `133`, `282`, and `198-202`.

**Check 2: stop hook.**
- The first stop is blocked when `stop_hook_active` is not the JSON boolean `true` (`verify-tests-ran.sh:62-65`, `:123-135`). The block message is unchanged.
- Bad input fails closed: when stdin is unparseable or empty, `jqr` returns empty, so the hook treats it as false and blocks.
- I traced the three probe paths you asked about:
  - `modules/x/src/main/scala/A.scala` is detected and classified as code, so it blocks.
  - `config/*.conf` is detected, and `is_docs_only` returns 1 at `:83`, so it blocks.
  - `modules/x/README.md` and `prompts/runtime/*.md` are never detected (`:93-99`). This gap existed before the change; the docs-only rule plays no part. It is disclosed in RISKS 3 of the Step 1 report.
- The docs-only rule cannot exempt any path that is detected today. `is_docs_only` returns false for any `*.scala`, `*.sbt` or `*.java` file, anything under a `src/` directory, and anything under `modules/`, `tests/`, `project/`, `config/`, `prompts/` or `docker/`.
- Only one Stop hook and one SubagentStop hook are wired (`settings.json:216-226`), so `stop_hook_active` can only be true because this hook blocked once.

**Check 3: messages and ownership.**
- Every new block message gives what was blocked, why, and who may do it and how.
- The O02 paragraph (`agents.md:50`) only restates the existing most-specific-row rule. No owner changes.
- Decision 24 (`agents.md:171-181`) changes no owner.
- The D06 claim matches decision 22's text: Scala 3.3.x LTS, Spark 4.1.x and Hadoop 3.4.x against `emr-spark-8.1.0`.

**Check 4: territory.** Git status shows only the three hook files and `docs/agents.md` modified, plus the untracked, human-owned `docs/agent-runs/phase-10/`. `CLAUDE.md` and `settings.json` are untouched. There is no ownership violation.

Findings, grouped by owner. Both are owned by factory-engineer.

- **m1 (minor): decision 24 overstates the test-stop guarantee.** Locations: `/home/rezas/ScholarChain/docs/agents.md:178` and `/home/rezas/ScholarChain/.claude/hooks/verify-tests-ran.sh:24-25`.
  - The text says "The first stop after a code edit without a passing `sbt check` is always blocked."
  - Failing sequence:
    1. Edit `A.scala` and stop. The hook blocks (`stop_hook_active` false).
    2. During the continuation, edit `B.scala` and stop again. Claude Code sends `stop_hook_active: true`, and `:111-121` allows the stop with a warning.
  - So the first stop after the `B.scala` edit is not blocked. The hook cannot tell edits made before the block from edits made after it. Test case (b) (`test-hooks.sh:555`) reuses the fixture without regard to edit timing, so it would not catch this either.
  - Impact: the constitution, which the human is asked to ratify, states a floor invariant more strongly than the hook enforces it. A second Stop hook added later would also make `stop_hook_active` true without this hook ever blocking.
  - Fix: reword both places to say "the first stop in each stop-hook continuation (`stop_hook_active` false) is blocked; any later stop in that continuation, including after further code edits, is allowed with the warning". Optionally also note the dependence on this being the only Stop/SubagentStop hook.

- **m2 (minor): test case (c) passes even when the docs-only logic is broken.** Location: `/home/rezas/ScholarChain/.claude/hooks/test-hooks.sh:561-562` (case (c)), against `/home/rezas/ScholarChain/.claude/hooks/verify-tests-ran.sh:78-88,93-99`.
  - The paths in case (c) (`docs/notes.md`, `README.md`, `modules/x/README.md`) are filtered out by the detection list at `:93-99` before `is_docs_only` runs.
  - Failing change: replace the body of `is_docs_only` with `return 1`, or delete the `docs_stale` branch. All 387 tests would still pass.
  - Impact: the docs-only branch is dead code that no test runs, and the label "(c) docs-only change, stale marker -> allowed" suggests coverage that does not exist. The risk is low, because a broken branch fails closed.
  - Fix: relabel (c) to say docs paths are not detected. Then either state in decision 24 that the branch is unreachable today (already partly said at `agents.md:176`), or add a unit-style case that would fail if the branch were removed.

Questions (not verified, so not findings):
- Q1. Claude Code shows a `systemMessage` to the user, not to the model. For a SubagentStop, I could not confirm from the repository whether the orchestrator ever sees the warning. The first block message is byte-identical to the old one and says nothing about the reporting duty. In practice, recording the duty depends on the agent following decision 24 and on the human watching the UI.

ASSUMPTIONS:
- `git diff` against HEAD matches the diff pasted in the Step 1 report. I checked key lines against the scratchpad copy of the old hook and against the working tree, but I could not run git.
- Claude Code sets `stop_hook_active` true only while it is continuing because a Stop/SubagentStop hook blocked, as its documentation describes.

RISKS:
- As the Step 1 report says (its RISKS 1), the hooks are already live in this session before ratification.
- One block, then warn, lets an agent finish without tests on its second stop. This was ruled by the human, and the human should ratify it knowingly (see m1).
- Heuristic gaps that remain (accepted under section 6):
  - A request body passed through a variable or command substitution gets through, for example `aws dynamodb transact-write-items --transact-items "$(cat t.json)"`: there is no `file://` and no literal `delete`.
  - `aws dynamodb update-time-to-live`, which deletes items through TTL, is not covered. It was not in scope.
- The `settings.json` deny rules do not cover the new DynamoDB update and transact forms (Step 1 RISKS 7).

MANUAL ACTION REQUIRED: The human writes `repair-01.md` for m1, and optionally m2, and decides on one block, then warn, knowingly.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: The human writes `repair-01.md`. factory-engineer repairs m1 and m2 and reruns `test-hooks.sh` and `validate-agent-files.sh` with observed output. Then the human ratifies in `docs/agent-runs/phase-10/human-gate.md`, restarts the session, and runs the post-restart probes.

## Session A repair 01

**Verdict: APPROVE.** I found one minor test gap and one question for you. I checked everything by reading the files, not by running anything.

**What I checked**

- **R2 (the text matches the behaviour).** The hook keeps no state between calls and decides only from `stop_hook_active` (`verify-tests-ran.sh:73-76`, `:123-148`). The new header text (`:29-42`), decision 24 (`docs/agents.md:178-180`) and the section 9 row (`docs/agents.md:283`) all describe the actual behaviour:
  - The first stop attempt after a code edit, with a stale or missing marker, is blocked with exit 2.
  - Every further attempt with `stop_hook_active` true is allowed with the warning, including attempts made after more edits.
  - The behaviour itself is unchanged: the decision logic is the same as in the scratch `before/` copy (`before/verify-tests-ran.sh:110-139`).
- **R3 (tests (c) and (c2) can fail).** The new detection line `docs/*|*.md) ;;` (`verify-tests-ran.sh:110`) means docs paths now reach the docs-only branch, so that branch can run.
  - (c) (`test-hooks.sh:564-565`) is a "silent" case. If a docs path were wrongly treated as code, the hook would exit 2 and (c) would fail. That matches the reported b1 result.
  - (c2) (`test-hooks.sh:566-567`) expects a block. If docs files exempted a mixed change, the hook would exit 0 and (c2) would fail. That matches the reported b2 result.
- **R4 (new detection and classification).** Detection now includes `prompts/*` and `docker/*` (`:109`). In `is_docs_only`, the code rules for `prompts/*`, `project/*` and `config/*` come before the docs rules (`:95`), so `prompts/**/*.md` counts as code. All the required tests are present (`test-hooks.sh:569-576`): `prompts/runtime/x.md` blocked, `docker/x` blocked, `modules/x/README.md` allowed with no warning.
- **No weakening.** Every path the hook detected before (`*.scala`, `*.sbt`, `*.java`, `project/*`, `src/*/resources`, `config/*`, `prompts/schemas/*`) is still code. Taking `modules/*` and `tests/*` out of the code rule loses no block, because no `*.md` file outside `src/` under those folders was detected before. The change only adds new blocks: all of `prompts/**`, all of `docker/**` except `*.md` files, and `*.md` files under `src/` outside the resources folders.
- **Scope.** Only `verify-tests-ran.sh`, `test-hooks.sh` and `docs/agents.md` changed, and each matches the reported diff.

**Question for you (not a defect):** the factory-engineer applied R4 more strictly than its literal wording. `config/*.md`, `project/*.md` and `*.scala`/`*.sbt`/`*.java` files under `docs/` stay code. Read literally, R4 would make them docs-only. But the ratified hook at HEAD blocks them today, so the literal reading would weaken the test-stop floor. The stricter version is safe; please confirm it in the gate.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 10 Session A repair 01, repair scope step 2: review of the factory-engineer repair diff only (R2, R3, R4), one round, read-only.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep, Glob only). Read: /home/rezas/ScholarChain/.claude/hooks/verify-tests-ran.sh, /home/rezas/ScholarChain/.claude/hooks/test-hooks.sh (lines 500-613), /tmp/claude-1000/-home-rezas-ScholarChain/b142d0fe-fbc4-4b5d-b851-aeb3bd4d2ae2/scratchpad/before/verify-tests-ran.sh; Grep of /home/rezas/ScholarChain/docs/agents.md for the decision 24 and section 9 text.
TEST RESULTS: Evidence given: the factory-engineer's observed output of `bash .claude/hooks/test-hooks.sh` (RESULT: 392 passed, 0 failed), plus runs against the broken scratch copies b1 (c fails), b2 (c2 fails), b3 (23 failures) and the pre-repair hook (the 3 R4 block tests fail). The test logic I read is consistent with each of those results. No sbt check is needed: the change touches no application source, and none of the changed files is a source file that the stop hook detects. The evidence supports the change.
VALIDATION RESULTS: APPROVE.
  R2: PASS. verify-tests-ran.sh:29-42, docs/agents.md:178-180 and docs/agents.md:283 match the stateless logic at verify-tests-ran.sh:73-76 and :123-148, which is unchanged from before/verify-tests-ran.sh:110-139.
  R3: PASS. The docs-only branch can now run (verify-tests-ran.sh:110). (c) at test-hooks.sh:564-565 fails if a docs path is classified as code (exit 2 against an expected silent exit 0). (c2) at test-hooks.sh:566-567 fails if docs files exempt a mixed change set (exit 0 against an expected block).
  R4: PASS. verify-tests-ran.sh:109 detects prompts/* and docker/*. verify-tests-ran.sh:95 makes all of prompts/** code before the *.md rule. Tests are at test-hooks.sh:569-576.
  No weakening: every path detected before the repair is still classified as code. Scope: only the three named files changed, matching the diff.
  Findings by owning agent:
  factory-engineer:
  - m1 (minor). Location: verify-tests-ran.sh:110 (the `*.md` detection) together with test-hooks.sh:595. The only path class that depends on the new `*.md` detection to be blocked is a *.md file under src/ outside the resources folders, and no test covers it. Test l uses src/main/resources/notes.md, which the resources pattern at :108 already detects. Failing input: delete `|*.md` from line 110. All 392 tests still pass, yet a stale `modules/x/src/main/scala/notes.md` (marker older, stop_hook_active false) goes from blocked (exit 2) to allowed silently (exit 0). Impact: a future edit could narrow detection without any test failing. This is low risk, because these files are rarely edited and are not compiled. Per the loop limit, this becomes a known limitation in the gate. No repair is required in this round.
  Questions (not findings):
  - Q1. Report assumption 2: config/*.md, project/*.md and *.scala/*.sbt/*.java under docs/ stay code. That is stricter than R4's literal docs-only class (verify-tests-ran.sh:93,95; docs/agents.md:174-175). It avoids weakening blocks that the HEAD hook enforces today. The human should confirm it in human-gate.md.
ASSUMPTIONS: The guard-dangerous.sh changes shown in git status come from the original Session A step 1 and are outside this repair diff, as the report says. The scratch before/ copy holds only the three repaired files, so I could not check guard-dangerous.sh against a pre-repair copy. The b1, b2, b3 and old run outputs are taken from the report; I could not rerun them.
RISKS: R2's wording depends on Claude Code keeping stop_hook_active true for the rest of a turn after one stop-hook block. That is documented behaviour, not observed in this session (the report's RISK 1). The R5 systemMessage visibility limitation, root build dotfiles not being detected, and deletions not being detected are carried. The edited hooks were live before ratification (R7).
MANUAL ACTION REQUIRED: The human confirms Q1 (the stricter R4 classification) and records m1 as a known limitation in /home/rezas/ScholarChain/docs/agent-runs/phase-10/human-gate.md, then ratifies amendment 7 and restarts Claude Code.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: The orchestrator appends this report to /home/rezas/ScholarChain/docs/agent-runs/phase-10/review-report.md under "## Session A repair 01", then the human ratifies in human-gate.md and restarts the session.
```

# Session B: Phase 10

## Step 8: code-reviewer

I've finished the review round: **REQUEST_CHANGES**. There is 1 major finding and 6 minor ones. The major one is that trace IDs never reach the workflow or the audit record, which Step 4 item 4 requires and the work order lists as never-cut. I checked every finding against the file and line cited.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 10 Session B, Step 8 (one read-only review round over Steps 1 to 7, the test-engineer routing run and the Step 5 rerun)
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep and Glob only)
TEST RESULTS: The reports include an observed passing sbt check tail after each step's last code edit:
- Step 1: 729 s, 1,549 tests.
- Step 2: 713 s, with verifySparkClasspath OK and a negative run that fails as intended.
- Step 3: 722 s, 1,618 tests.
- Step 4: 776 s, 1,661 tests, no service JVM running.
- Step 5: the first run FAILED (GiantTeamSuite). test-engineer's check then passed (751 s), and the Step 5 rerun passed (756 s) with no further edit.
- Step 6: 819 s, 1,674 tests.
- Step 7: 814 s; no source changed.
All three guards printed OK and markTestRun updated the marker in every passing run. No report shows a "tests not verified" warning. One exception: after the stop hook blocked the Step 5 first run, that agent stopped again, and under decision 24 a second stop is let through with the warning. The warning would have printed after the report was written, so it could not appear there. The rerun's passing check after the last edit supersedes it, but the human gate should record it. The evidence supports the change as tested. It does not cover the defects below, which the existing tests do not exercise.
VALIDATION RESULTS:
VERDICT: REQUEST_CHANGES

Check results, in work-order order:
1. Routes are thin; graph exploration is bounded and allowlisted. PASS, with m1.
2. Every error body carries traceId; the status table matches. PASS, with m3 on retryable flags.
3. Auth on every route except healthz/readyz; no tokens in logs or bodies; health bodies show status words only. PASS.
4. Idempotency and job transitions use versioned conditional writes. PASS, with m2 and m4.
5. Async path: queue, worker, dead letters, bounded pools, both circuit breakers present. PASS, with m5.
6. Frozen contract test and an end-to-end evidence-backed test (QueryApiSuite:255, :370). PASS.
7. Hadoop driver: real Tool/ToolRunner, Hadoop URIs, fail-if-exists, counters. Chunk expansion is exact (the reducer checks the index per block). The D75 guard has a 60 s budget. PASS.
8. Spark entry: no hardcoded master (GraphPipelineMain.scala:227). The collect table has 39 rows matching 39 action call sites; the 40th grep hit, GraphPipeline.scala:63, is a plain Scala collection call. PASS, with m6.
9. sqs is on storage only (Dependencies.scala:80, :101). No new library, and the guards are wired. SparkClasspathGuard.scala does no process, network or credential calls and writes no files. PASS.
10. README commands match the code: ports 8080/8081/8082 (scholarchain.conf:724-729), sbt 1.12.15, main class names, -Xmx1536m. The replay record shows observed output and invents no results. PASS.
11. Evidence rule. PASS, with the note above.
Ownership: no file was changed outside its owner's territory.

--- domain-engineer (primary), rag-engineer, service-engineer ---
M1 (major). The trace ID is not passed into the workflow or the audit record. Step 4 item 4 requires that propagation, and the work order lists "trace IDs" as never-cut.
- Where:
  - modules/core/src/main/scala/scholarchain/core/runtime/Audit.scala has no traceId or requestId field (0 matches).
  - modules/rag/src/main/scala has 0 traceId references.
  - modules/services/src/main/scala/scholarchain/services/app/WorkflowEngine.scala:116-140: toStructured passes no trace ID, so the trace reaches only the service log lines.
- Failing input: POST /v1/query with `traceparent: 00-0af7651916cd43dd8448eb211c80319c-...`, then read the stored query-audit-v4 record or GET /v1/explain/{queryId}. Neither contains the trace ID.
- Impact: a trace cannot be linked to its audit or evidence record without the logs. Step 4 already disclosed this as risk 3.
- Owners, in order: domain-engineer adds the field (core contract), rag-engineer threads it through QueryWorkflow, service-engineer passes ctx.traceId.
- The human may instead rule this a known limitation in repair-02.

--- service-engineer ---
m1 (minor). Anyone holding the token can force a huge graph exploration with a forged cursor.
- Where:
  - modules/core/src/main/scala/scholarchain/core/api/GraphApi.scala:25 allows offsets up to 1,000,000.
  - GraphApi.scala:172-186: the cursor binding is a public, unkeyed hash, so any client can compute a valid cursor for any offset.
  - modules/services/src/main/scala/scholarchain/services/app/EvidenceGraphService.scala:95-127 keeps every found neighbor in memory until offset + limit + 1 are found.
- Failing input: `GET /v1/graph/nodes/<well-connected researcher>/neighbors?depth=3&limit=200&cursor=<self-computed cursor for offset 1000000>`.
- Impact: up to about 1M neighbor objects per request, limited only by the 15 s deadline. That puts pressure on a heap already near 1.5 GiB, across 16 concurrent requests.
- Fix options: a lower offset cap (domain-engineer) or a bounded buffer in the service.

m2 (minor). A retry after a partial failure gets 502 "retryable" over and over.
- Where:
  - modules/core/src/main/scala/scholarchain/core/api/Idempotency.scala:115-117: retry() keeps the original queryId.
  - modules/services/src/main/scala/scholarchain/services/app/QueryService.scala:94-95 reruns the query under that same ID.
- Failing input:
  1. A sync POST with Idempotency-Key k. The workflow writes its audit record, then the answer write fails (store unavailable), so the key is marked FAILED.
  2. The client retries, as `retryable=true` tells it to. The rerun's audit write conflicts with the existing record and returns 502 again, until the 24 h TTL expires.
- Step 4 disclosed this as risk 4.

m3 (minor). Some permanent inconsistencies are marked retryable.
- Where: QueryService.scala:299-302 and :340-342 return DOWNSTREAM_FAILURE (502, retryable=true).
- Failing input: GET /v1/jobs/{id}/result for a SUCCEEDED job whose answer record is missing returns 502 retryable on every call. It should be INTERNAL, or not retryable.

m4 (minor). A crashed or deferred job can lose one of its redeliveries.
- Where:
  - modules/storage/src/main/scala/scholarchain/storage/service/ServiceRecordStores.scala:252-256: claim() refuses a RUNNING job whose last update is newer than the staleness window.
  - modules/services/src/main/scala/scholarchain/services/app/JobWorker.scala:48 and :74 pass the full visibility timeout as that window, and :101 updates the job right after the claim.
- Failing input: a worker claims at T0, reports its stage at T2 > T0, then dies (or defers on a 429 admission). The SQS redelivery at about T0+300 s finds the job still fresh until T2+300 s. It is refused and uses a receive.
- Impact: with maxReceives=3 (scholarchain.conf:829), roughly one effective retry instead of two.
- Fix options: pass a window shorter than the visibility timeout (service-engineer), or change the claim rule (storage-engineer).

m5 (minor). Worker loop threads spin with no pause when receive keeps failing.
- Where: JobWorker.scala:200-203 sleeps only when the engine is not ready. :152-155 turns a receive failure into an empty batch, so the loop retries at once.
- Failing input: the local queue file lock throws, or SQS is unreachable while the engine is ready. Each loop thread retries continuously and writes a WARN line every iteration.
- Impact: CPU use and unbounded log growth.

Evidence route deviation (minor, needs a human decision). EvidenceGraphService.scala:175-182 requires `?queryId=`, so the specified form `GET /v1/evidence/{evidenceId}` returns 400. The deviation is documented (Step 4 risk 2, README).

--- spark-engineer ---
m6 (minor). modules/spark/README.md:122 says "5 example notes per report item", but IdentityJob.scala:1064 collects limit(10). The new collect table (README:619) states 10, so the README contradicts itself. Step 6 disclosed this as risk 4.

Questions (not verified, not findings): none.
ASSUMPTIONS: (1) The exploration-memory estimate in m1 is based on Step 4's 451 coauthors for a single researcher and on the 100-row template limit (scholarchain.conf:90); I did not measure it. (2) The m4 timing assumes SQS long polling returns as soon as the message becomes visible again.
RISKS:
- Off-list commands were used, all read-only:
  - Step 2: `sleep 1`.
  - Step 3: `sleep 2`.
  - Step 4: sed, cmp, echo, and `tail | head`.
  - Step 5 rerun: `;` and `|` joins.
  - Step 6: a blocked grep that contained a `for` loop; the agent then used the Read tool, which the guard rule permits.
  - Step 7: `bash .claude/hooks/*.sh`, cat and sed.
  None ran anything off the list, and there was no guard workaround.
- Carried and not re-raised:
  - The local service-stores files only grow (Step 3 risk 2).
  - A handed-off job reports no stage (Step 4 risk 5).
  - The graph breaker counts parameter rejections as failures (Step 4 risk 7).
  - There is one shared token, so 403 is never returned.
  - The EMR, YARN and spark-submit commands are untested until Phases 13-14.
- The query-api and job-worker start commands were not replayed in Step 7.
MANUAL ACTION REQUIRED: The human writes docs/agent-runs/phase-10/repair-02.md naming which findings are blockers, at least M1 or a ruling that accepts it as a known limitation. At the gate, record the probable decision-24 warning stop at the end of the Step 5 first run.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: The orchestrator appends the Session B records and stops; the human presents REQUEST_CHANGES and writes repair-02.md (one repair round; minors may be carried).
```

# Session B repair 02

## Repair step E: code-reviewer

I'm approving this repair round. Rulings R1 to R5 and R7 are implemented, each implementation step's report shows a passing `sbt check` after its last code edit, and every file stayed inside its owner's area. There is one new minor finding (m-R3a below), which becomes a known limitation at the gate.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 10 Session B repair 02, step E (one read-only review of the repair diff from steps A to D, checked against rulings R1 to R5 and R7)
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read and Grep only)
TEST RESULTS: The pasted reports show a passing sbt check after each step's last code edit:
- Step A (domain-engineer): 919 s, 1,686 tests, 0 failed.
- Step B (rag-engineer): 1046 s, 1,694 tests, 0 failed (8 new in WorkflowTraceSuite).
- Step C (service-engineer): 847 s, 1,708 tests, 0 failed (14 new services tests); the scalafmt check ran.
In all three runs verifyHadoopClasspath, verifySparkClasspath and verifyPlatformPin printed OK and markTestRun updated the marker. No report shows a "tests not verified" stop-hook warning. Step D changed only modules/spark/README.md, so under decision 24 it is docs-only and needs no check. This evidence supports the change.
VALIDATION RESULTS:
VERDICT: APPROVE

R1 (trace ID reaches the workflow and the audit record): PASS.
- Core:
  - WorkflowContext and TraceIds.context: core/runtime/Audit.scala:41-64 and core/api/ApiErrors.scala:193.
  - query-audit-v5 carries the trace ID; v4 stays current for records without one. The version comes from schemaVersionFor (Audit.scala:200-202).
  - Validation ties the version to the trace ID (Audit.scala:471-482). SchemaVersions.supported accepts both versions (SchemaVersions.scala:351).
  - ExplainView copies audit.traceId (EvidenceApi.scala:309).
- Rag:
  - QueryWorkflow.answer(request, context) checks the context before any stage runs (QueryWorkflow.scala:475-482).
  - Every audit path passes used.traceId to the planned and unplanned audit builders (:403, :437).
  - schemaVersions["QueryAudit"] names the version actually written (:326).
- Services:
  - WorkflowEngine.run calls w.answer(..., context) (WorkflowEngine.scala:64-81).
  - The sync path passes the traceId (QueryService.scala:200), and so does the async path through JobMessage.of(..., traceId, ...) (:157).
  - The deadline handoff keeps the running workflow's context and sends the same traceId in its job message (:254).
  - The worker passes m.traceId (JobWorker.scala:113).
  - No main code calls the one-argument answer any more.
- Tests:
  - TracePropagationSuite:58 (sync) and :73 (async) check that the response header, the explain record and the audit record carry the same ID. They also fail if any query-audit-v4 line is stored, so they would have failed on the old behaviour.
  - WorkflowTraceSuite covers every audit path, fail-closed inputs, and concurrent runs.
R2 (retryable flags): PASS.
- ApiErrorCode (ApiErrors.scala:47-67): only the 429, 502, 503 and 504 codes are retryable. INTERNAL (500) and both 409s (IDEMPOTENCY_IN_PROGRESS, JOB_NOT_FINISHED) are not.
- The two missing-answer cases now return INTERNAL (QueryService.scala:302, :342).
- Downstream.read (:154) and JobWorker admission (:108) follow the new flags.
R3 (cursor bound): PASS.
- NeighborsQuery.parse refuses a cursor whose offset is below 1, is not a multiple of limit, or is above maxCursorOffset (GraphApi.scala:161-169). The binding covers node, direction, depth, limit, edge types and window (:185-199).
- GraphExplorer.explore checks the offset again itself before any graph call (EvidenceGraphService.scala:101-108). Next cursors are issued only through NeighborsCursor.next (:155).
- Config: maxCursorOffset is file-only, default 1000, and range-checked (ConfigLoader.scala:1422). boundedBy keeps it (ServiceConfig.scala:239-243).
- Worst case: maxCursorOffset 1000 + maxResultLimit 100 (scholarchain.conf:92) + 1 = 1,101 neighbours per request.
- Tests: hand-built cursors are refused (EvidenceGraphApiSuite:147, :183, :200).
R4 (worker backoff): PASS.
- ReceiveBackoff (JobWorker.scala:301-316) draws each pause from [min, ceiling(n)] and is capped at the max. The ceiling helper is overflow-safe (ServiceConfig.scala:175-182).
- loopOnce pauses after every failed receive and after any exception while polling; a successful receive resets the count (JobWorker.scala:178-200). The dead-letter thread backs off as well (:250-262).
- Min and max come from config (scholarchain.conf:845+); the loader checks the ranges and that max >= min (ConfigLoader.scala:1368-1379).
- Tests: WorkerSuite:129 checks the exact delay sequence, :161 one pause per failure and the reset, :204 an upper bound on receives over real threads.
R5 (Spark README): PASS. modules/spark/README.md:122-124 now matches IdentityJob.scala:1064-1065 (limit(10)) and the Driver collects row at README:621.
R7 (evidence route): PASS. A missing queryId returns 400 INVALID_FIELD (EvidenceGraphService.scala:198-201), and EvidenceGraphApiSuite:220 checks it. There is no code change, so the deviation goes into the gate record.
Ownership: step A changed only modules/core/** and config/**, step B only modules/rag/**, step C only modules/services/**, step D only modules/spark/README.md. No violations.
Build files: none changed in this repair.

--- service-engineer (primary), domain-engineer (contract) ---
m-R3a (minor, new; under the single-round rule it becomes a known limitation). The cursor cap ends pagination silently.
- Where:
  - EvidenceGraphService.scala:150-155. When more neighbours exist but the next offset would be above maxCursorOffset, nextCursor is None.
  - The neighbors-page-v1 contract (GraphApi.scala:264-275) has no field to say the page was cut off.
- Failing input: `GET /v1/graph/nodes/<researcher with more than 1,100 neighbours within depth 3>/neighbors?depth=3&limit=100`, then follow nextCursor. Page 11 (offset 1000) comes back with nextCursor null, which looks exactly like the true end of the neighbour set.
- Impact: a client cannot tell "no more neighbours" from "the cap was reached", which hides uncertainty. Bounded neighbour exploration is not a source for counts, so no exact count is affected.
- EvidenceGraphApiSuite:183 tests this behaviour as intended.
- Fix options: a truncated flag in a new neighbors-page version (domain-engineer), with the service setting it (service-engineer); or a documented limit in the services README.

Carried items (R6), recorded and not raised as blockers:
- m2: an Idempotency-Key retry after a partial failure keeps returning 502. Steps B and C confirm that a rerun under the same queryId with a new traceparent is refused at the audit write and returns 502. This is the same class, since the old read-back already compared whole records, timestamps included (QueryWorkflow.scala:461).
- m4: a crashed job can lose one redelivery.

Questions (not verified, not findings): none.
ASSUMPTIONS:
- For an idempotent replay, the response header carries the new request's trace ID, while the explain and audit records keep the original run's trace ID. I read R1 as covering requests that run the workflow, not replays of a stored response.
- The step reports' test counts and check tails are their observed output; I cannot run sbt.
RISKS (existing behaviour outside the repair diff, for the gate record):
- Downstream.audit (Downstream.scala:163-175) maps every audit read Left, including a stored record that fails decode or validation, to 502 DOWNSTREAM_FAILURE retryable. Same class as R2, but at a file:line the step 8 review did not cite.
- receiveWaitSeconds accepts 0 (scholarchain.conf:833). With 0, a healthy but empty queue returns at once, and loopOnce does not pause after a successful receive. R4 covers failed receives only, so this is outside the ruling. The default of 10 s long-polls.
- The Spark example limits (5 and 10) are literals, not config values. Step D disclosed this; it is carried.
- Off-list read-only commands were used in steps A to D (sed -n, cut, joins with ; and |, git status --short). None wrote anything and none worked around a guard.
MANUAL ACTION REQUIRED: At the gate, record:
- m-R3a and the RISKS items above as known limitations;
- the R6 carried items, including the same-queryId retry under a new traceparent;
- the R7 documented route deviation.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: The orchestrator appends the repair step reports to docs/agent-runs/phase-10/agent-report.md and this review to review-report.md under "# Session B repair 02", using the Edit tool. Then it stops for the human gate.
```
