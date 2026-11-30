]633;E;echo "# Phase 14 audit fix (window 2): agent reports, recorded verbatim by the human";592da5e9-03f7-45da-9a14-8affea39e706]633;C# Phase 14 audit fix (window 2): agent reports, recorded verbatim by the human

---
## step1-rag-engineer-report.md

```text
STATUS: COMPLETE
OWNER: rag-engineer
WORK ORDER: docs/agent-runs/phase-14/prompt-audit-fix.md, Step 1 (diagnosis; route the fix). Carried safety rules, command forms and report rules from docs/agent-runs/phase-14/prompt-retrieval-repair.md apply.
FILES CREATED:
- modules/rag/src/test/scala/scholarchain/rag/runtime/AwsAuditFailureSuite.scala
- BUILD OUTPUTS (under target/, not repository files): target/audit-fix/step1-testonly.log
FILES MODIFIED: none
COMMANDS RUN:
- Read-only inspection only. grep and ls across modules/{rag,core,storage,services}, docker/services/Dockerfile, build.sbt, project/Dependencies.scala, and infra/ (grep --include='*.tf' only). ls of these named target/ directories, with no recursive search: target/window2/, target/load-v2/run=e45b5aee.../neptune/nodes/Researcher/, target/smoke/20261130T002030Z/, target/smoke/20261130T001554Z/. Read of target/window2/{audit-failure-events.txt,demo-d01.log,smoke-1.log} and target/smoke/20261130T002030Z/{metrics-before.json,metrics-after.json,query-request.json}. cut | grep | sort | uniq -c on Researcher part-00000.csv (ID namespaces).
- free -h -> Mem available 4.0Gi, Swap free 7.1Gi
- mkdir -p target/audit-fix && nohup sbt "rag/testOnly scholarchain.rag.runtime.AwsAuditFailureSuite" > target/audit-fix/step1-testonly.log 2>&1
  Observed tail:
  [info] compiling 1 Scala source to /home/rezas/ScholarChain/modules/rag/target/scala-3.3.7/test-classes ...
  ==> X scholarchain.rag.runtime.AwsAuditFailureSuite.ledger write fails after the provider call, d01 shape: audited, fails closed, no 500 ... munit.FailException: ...AwsAuditFailureSuite.scala:144 workflow Left (services: AUDIT_RECORD_INVALID, HTTP 500): audit record is invalid: llmFailures: an abstention on LLM_PROVIDER_ERROR names at least one failed provider request
  ==> X scholarchain.rag.runtime.AwsAuditFailureSuite.ledger write fails after the provider call, t01 shape: audited, fails closed, no 500 ... (same message)
  Test run scholarchain.rag.runtime.AwsAuditFailureSuite finished: 2 failed, 0 ignored, 3 total
  [error] Failed: Total 3, Failed 2, Errors 0, Passed 1
  [error] (rag / Test / testOnly) sbt.TestsFailedException: Tests unsuccessful
- sbt check: NOT run (work order: one full check, at the end of step 4).
TEST RESULTS: rag/testOnly AwsAuditFailureSuite: 3 total, 2 failed on purpose (they reproduce the window-2 failure and are this step's deliverable), 1 passed (control). sbt check was NOT run in this step (work order: one full check, at the end of step 4). verify-tests-ran.sh blocked the first stop because modules/rag/src/test/scala/scholarchain/rag/runtime/AwsAuditFailureSuite.scala is newer than .claude/.last-test-run. Later stops went through under decision 24 with a warning: tests were not verified after the last code edit. The reviewer and the human gate must record this, and the work is not done until sbt check passes in step 4.
VALIDATION RESULTS:
1. Every place that produces AUDIT_RECORD_INVALID:
   - There is one producer. modules/rag/src/main/scala/scholarchain/rag/runtime/workflow/QueryWorkflow.scala:463-465 (writeAudit) returns Left("audit record is invalid: " + messages) when QueryAuditRecord.validate fails.
   - modules/services/src/main/scala/scholarchain/services/app/WorkflowEngine.scala:238 (categoryOf) maps that prefix to AUDIT_RECORD_INVALID. WorkflowEngine.scala:228-230 maps the category to 500 INTERNAL. The enum case is at WorkflowEngine.scala:178.
   - The validator is modules/core/src/main/scala/scholarchain/core/runtime/Audit.scala:469-576 (QueryAuditRecord.validate), plus unplannedChecks at Audit.scala:579-622. It calls LlmCallFailure.validate and LlmFailureDetail.validate (LlmSpend.scala:164-178 and 104-149), LlmCallOutcome.validate (LlmSpend.scala:267-276), and QueryPlan.validate.
   - The check runs BEFORE auditStore.record (QueryWorkflow.scala:467). So no storage rule (DynamoDB item size, attribute or key format, or the item validators in modules/core/.../storage/QueryAuditItems.scala:258, 395, 537) can produce this category. A store refusal is AUDIT_WRITE_REJECTED or AUDIT_WRITE_FAILED. The work order's size-cap hypothesis does not apply.
2. Each rule, and whether it can fail in AWS mode but not with the fakes:
   - schemaVersion and traceId form, v4/v5 agreement (Audit.scala:471-482): no. The trace ID is already checked by WorkflowContext.validate before any stage runs.
   - queryId token, requestHash, answerHash, recordedAt (Audit.scala:483-488): no. The inputs are the same in both modes.
   - graphRunId RunIdForm (Audit.scala:485): no. The bundle validator enforces it first (Evidence.scala:342).
   - JVM-null guard (Audit.scala:489-497): no.
   - questionHash (Audit.scala:498): no.
   - queryPlan valid and queryId match (Audit.scala:499-503): no. The planner already runs QueryPlan.validate (QueryPlannerAgent.scala:199).
   - unplanned-shape rules (Audit.scala:579-622): not reached in window 2, since the requests were structured and planned. They could be reached for unstructured questions; see RISKS.
   - resolvedResearcherIds (Audit.scala:504): no. load-v2 Researcher IDs are orcid 35497, sc:researcher 128145, openalex 75, all valid forms.
   - evidenceIds form and distinct, evidenceBundleId (Audit.scala:505-509): no. QueryEvidenceBundle.validate already enforces them (Evidence.scala:386-407).
   - version-map keys and values (Audit.scala:510-520): no. The values come from config, prompt versions and the Bedrock model ID, and are never blank.
   - tokenCounts (Audit.scala:521-536): no. Stages come from validated ledger lines and are distinct by groupBy.
   - stageLatenciesMs (Audit.scala:537-540): no. The keys are fixed constants.
   - verificationCounts, abstained implies reasons (Audit.scala:541-551): no.
   - llmFailures size and entries (Audit.scala:552-561): no. They come from validated ledger lines.
   - "an abstention on LLM_PROVIDER_ERROR names at least one failed provider request" (Audit.scala:562-566): YES. This is the failing rule.
   - llmCalls size and entries (Audit.scala:567-575): no. They come from validated ledger lines.
3. Root cause (owner: rag-engineer, modules/rag). Every LLM spend-ledger append fails in the ECS task, and the workflow turns that into an LLM_PROVIDER_ERROR abstention with no recorded failure. The chain:
   a. LlmSpendLedger.append (modules/rag/src/main/scala/scholarchain/rag/runtime/llm/LlmSpendLedger.scala:99-118) returns Left ("LLM ledger write failed: <ExceptionClass>", or "LLM ledger line is invalid").
   b. GuardedLlm.record (modules/rag/src/main/scala/scholarchain/rag/runtime/llm/GuardedLlm.scala:114-132) maps that Left to LlmFailure.Permanent. On the success path (GuardedLlm.scala:252-261), a provider reply that was received and paid for becomes a "provider failure", and nothing is recorded anywhere.
   c. AnswerSynthesisAgent.draft (modules/rag/src/main/scala/scholarchain/rag/runtime/answer/AnswerSynthesisAgent.scala:206-213) maps Permanent to LLM_PROVIDER_ERROR. The planner does the same at modules/rag/src/main/scala/scholarchain/rag/runtime/plan/QueryPlannerAgent.scala:383-387.
   d. QueryWorkflow.llmFailures (QueryWorkflow.scala:167-180) reads failures only from ledger lines, and there are none.
   e. Audit.scala:562-566 rejects the record. QueryWorkflow.scala:465 returns Left. WorkflowEngine.scala:238 maps it to AUDIT_RECORD_INVALID, and the service answers HTTP 500.
4. Live evidence:
   - target/smoke/20261130T002030Z/metrics-after.json shows "llm":{"enabled":true,"calls":0,"inputTokens":0,"outputTokens":0,"costUsd":0}, with counters workflow.failures.AUDIT_RECORD_INVALID: 2. metrics-before.json shows calls 0 after the first failed query.
   - The smoke requests are structured (query-request.json: operations ["DIRECT_COAUTHORS"], dryRun false). So there is no planner call, and synthesis is the only LLM call, which matches the ~11 s LLM latency before the failure.
5. Reproduction (the failing test exists):
   - Suite: modules/rag/src/test/scala/scholarchain/rag/runtime/AwsAuditFailureSuite.scala.
   - Composition (AWS mode):
     - the live NeptuneGraphStore over NeptuneHttpsFake;
     - the real DynamoDB code path of QueryAuditStore (KeyValueTables.inMemory over InMemoryDynamoBackend, from storage src/main, which rag tests can reach);
     - the live workflow through QueryWorkflowBuilder;
     - a traced query-audit-v5 run with the window-2 trace ID 58446b3b14a84988a3ee81e1fd80520c;
     - the d01 shape (DIRECT_COAUTHORS, k 10) and the t01 shape (MAX_TEAM_SIZE).
   - The GuardedLlm ledger path is unwritable because its parent is a regular file. LlmSpendLedger.open succeeds, as the service did at startup with readyz ok, and every append fails.
   - Tests "ledger write fails after the provider call, d01 shape" and "..., t01 shape" fail now with the exact production Left. After the fix they require:
     - a Right result;
     - an audit that passes QueryAuditRecord.validate, carries the trace ID, and reads back equal through the DynamoDB path;
     - fail-closed behavior: abstained, and no verified claim when the spend could not be recorded.
   - The control test (same composition, writable ledger) passes: the audit is valid, llmCalls is non-empty, and readback through DynamoDB is equal.
   - No storage-owner test is needed for this failure, because the store is never reached and size is not the failing rule.
6. Step 2 owner: rag-engineer (modules/rag). Suggested scope:
   - A ledger write failure after a provider call must stay accounted for and must not pose as a provider error: keep an in-memory record or a typed outcome that the audit can cite, and fail closed.
   - The audit must stay valid, with no validation removed.
   - The workflow Left and issue must name the failed rule and the exception class, never values.
   - Follow-up for service-engineer: the services workflow-failed log line currently logs only `cause` (WorkflowEngine.scala), so logging the rule name there is their change.
   - Possible environment follow-up for build-engineer (docker/**) or infra-engineer (task definition) to make the runtime output root writable; see RISKS.
7. Step 3 owner: service-engineer.
   - No runtime logging configuration exists. There is no logback.xml under any modules/*/src/main/resources, and modules/services/src/main/resources does not exist.
   - logback-classic is on the Runtime classpath of storage, rag and services (project/Dependencies.scala:17, 76, 101-106). So the services assembly jar runs with Logback's built-in default: root DEBUG to the console. That explains the org.apache.hc.client5.http.wire and SDK signing DEBUG output.
   - docker/services/Dockerfile sets no logging property.
   - Path for the fix: modules/services/src/main/resources/logback.xml (new file). It lives under modules/services, not docker/**.
ASSUMPTIONS:
- The deployed images at bbe4866 contain the same rag and core code as the working tree for the files cited. At the start, git status showed only the untracked work-order file.
- The ledger held zero lines because every append failed. The alternative, that no request was ever sent, contradicts the ~11 s LLM latency the human observed.
RISKS:
- Why the append fails in ECS is NOT verified offline. The most likely cause, unverified and recalled rather than checked against AWS documentation, is this: the Fargate task volume mounted at /tmp (infra/terraform/modules/compute/main.tf:99-102, 150-152) is created root-owned with mode 0755 because the image declares no VOLUME /tmp, while the process runs as uid 10001 (docker/services/Dockerfile:45). Files.createDirectories under /tmp/scholarchain/runtime then fails.
- If that is right, the environment fix belongs to build-engineer (docker/**) or infra-engineer, and other per-process writes under the same root (the query-embedding ledger) would fail too. A rag-side fix makes the failure correctly typed and audited, but live LLM answers will keep failing closed until the write itself works. Step 2 should log the ledger exception class so the next AWS window can confirm the cause.
- Unstructured questions hit the same chain through the planner (QueryPlannerAgent.scala:383-387), giving an unplanned audit that fails the same rule.
- Tests were not verified after the last code edit. Each stop-hook block was answered by stopping again under decision 24, as the orchestrator instructed. This is the only open item from the hook.
- Until step 2 lands, sbt check would fail on the 2 reproduction tests.
MANUAL ACTION REQUIRED: none for this step. In the next AWS window, check that metrics llm.calls rises with each live query, which confirms the ledger write works.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE:
- Step 2: rag-engineer fixes modules/rag; the 2 failing AwsAuditFailureSuite tests must pass.
- Follow-ups, routed by the orchestrator: service-engineer to log the named rule in workflow-failed; build-engineer or infra-engineer to make the runtime output root writable, once the step 2 logs confirm the exception class.
- Step 3: service-engineer, modules/services/src/main/resources/logback.xml.
- Step 4: one full sbt check, then code-reviewer.
```

---
## step2-rag-engineer-report.md

STATUS: COMPLETE
OWNER: rag-engineer
WORK ORDER: docs/agent-runs/phase-14/prompt-audit-fix.md, Step 2 (fix the root cause named in Step 1). The carried rules from docs/agent-runs/phase-14/prompt-retrieval-repair.md apply. As the orchestrator instructed, this step ran only targeted testOnly commands. The one full sbt check belongs to Step 4.
FILES CREATED:
- none. modules/rag/src/test/scala/scholarchain/rag/runtime/AwsAuditFailureSuite.scala was created in Step 1 and is still untracked. This step extended it (see FILES MODIFIED).
- BUILD OUTPUTS (under target/, not repository files): target/audit-fix/step2-testonly.log, target/audit-fix/step2-testonly-related.log
FILES MODIFIED:
- modules/rag/src/main/scala/scholarchain/rag/runtime/llm/LlmSpendLedger.scala
  - `append` now returns `Either[LlmSpendLedger.AppendError, LlmSpendLedgerLine]`.
    - `AppendError.Invalid(reason)`: the line failed validation and is not accounted.
    - `AppendError.NotPersisted(line, exceptionClass)`: the line is valid and accounted in memory, but it is not on disk.
  - After the first failed disk write, the ledger writes nothing more to disk. Later lines go to memory only, so a resumed ledger never sees a sequence gap.
  - New accessors: `writeFailure` (the exception simple name only, never a path or a message) and `unpersistedLines`.
  - `lines`, `cumulativeCalls`, and `cumulativeCostUsd` include the in-memory lines, so the run caps and the services LlmBudget and metrics count the real spend.
- modules/rag/src/main/scala/scholarchain/rag/runtime/llm/GuardedLlm.scala
  - `record` returns a private ADT `Recorded`: Durable, NotPersisted(stop), or Invalid(stop).
  - When a line is not persisted or is invalid, the guard stops the run with the reason "the LLM spend ledger could not be written (<ExceptionClass>), so LLM calls are stopped". Every later call is refused before it is sent: a REFUSED_BY_CAP line, nothing sent, no unrecorded spend.
  - Per outcome:
    - A successful reply whose spend is not on disk is withheld (RefusedByCap). The existing capAfter pattern already worked this way.
    - A provider failure keeps its own LlmFailure, so the audit's llmFailures names it from the in-memory line.
    - A malformed reply stays Malformed, and its retry is refused.
    - An invalid line always returns the refusal, never a provider failure without a recorded request.
  - The class doc is updated.
- modules/rag/src/main/scala/scholarchain/rag/runtime/workflow/QueryWorkflow.scala
  - New `capNote`: on LLM_CAP_REACHED when the ledger has a writeFailure, the uncertainty note says the LLM spend could not be recorded and names the exception class only. Otherwise it keeps the cap wording.
  - `writeAudit` now returns `QueryWorkflow.invalidAuditMessage(record, errors)`. It keeps the prefix "audit record is invalid", which services `WorkflowEngine.categoryOf` still maps to AUDIT_RECORD_INVALID. The message gives:
    - the number of failed rules;
    - each rule as field and rule, at most 10. Value-carrying ValidationError shapes are rewritten without their values, and any quoted value left in a nested message becomes '<value>';
    - the sizes of evidenceIds, llmFailures, llmCalls, and tokenCounts, plus the abstention reason codes.
    - It never includes an ID, hash, trace ID, or store message.
- modules/rag/src/test/scala/scholarchain/rag/runtime/AwsAuditFailureSuite.scala (the Step 1 suite, extended)
  - The d01 test had asserted `ledger.lines.size == 0`. Under the fix the spend is accounted in memory, so that assertion now checks that the ledger file does not exist, plus: lines 1, unpersistedLines 1, cumulativeCalls 1, writeFailure defined. Its other assertions are unchanged. New assertions in that test:
    - the reasons contain LLM_CAP_REACHED and not LLM_PROVIDER_ERROR;
    - the audit llmCalls is exactly [(synthesis, SUCCEEDED)], with synthesis tokenCounts calls 1;
    - the note names the exception class and not the path;
    - stoppedReason is set.
  - New tests:
    - "after a ledger write failure the next query sends nothing and is still audited": the provider is called once in total, and the second audit's llmCalls is [(synthesis, REFUSED_BY_CAP)].
    - "a provider failure with an unwritable ledger keeps LLM_PROVIDER_ERROR and names it": llmFailures is [(synthesis, PERMANENT_FAILURE)], the audit is valid, and the run is stopped.
    - "planner call with an unwritable ledger: a valid unplanned audit, no 500": an unstructured question gives an unplanned, valid audit with LLM_CAP_REACHED, after one provider call.
    - "an invalid audit is reported by field and rule with sizes, never values": the message names the llmFailures rule and resolvedResearcherIds and contains "llmFailures 0". It does not contain the bad researcher value, the trace ID, or the answer hash.
COMMANDS RUN:
- Read-only: grep across modules/rag, modules/core, modules/services, and tests (Scala sources only); git status --short.
- free -h (before each sbt run): Mem available 4.0Gi; Swap free 7.1Gi.
- nohup sbt "rag/testOnly scholarchain.rag.runtime.AwsAuditFailureSuite" > target/audit-fix/step2-testonly.log 2>&1
  Observed tail:
  [info] compiling 3 Scala sources to /home/rezas/ScholarChain/modules/rag/target/scala-3.3.7/classes ...
  [info] done compiling
  [info] compiling 1 Scala source to /home/rezas/ScholarChain/modules/rag/target/scala-3.3.7/test-classes ...
  Test run scholarchain.rag.runtime.AwsAuditFailureSuite finished: 0 failed, 0 ignored, 7 total
  [info] Passed: Total 7, Failed 0, Errors 0, Passed 7
  [success] Total time: 11 s, completed Nov 29, 2026, 6:59:38 PM
- nohup sbt "rag/testOnly scholarchain.rag.runtime.AwsAuditFailureSuite scholarchain.rag.runtime.LlmGuardSuite scholarchain.rag.runtime.ProviderFailureSuite scholarchain.rag.runtime.AnswerSynthesisSuite scholarchain.rag.runtime.QueryPlannerSuite scholarchain.rag.runtime.QueryWorkflowSuite scholarchain.rag.runtime.SynthesisTruncationSuite scholarchain.rag.runtime.WorkflowTraceSuite" > target/audit-fix/step2-testonly-related.log 2>&1
  Observed: LlmGuardSuite 16/16, QueryPlannerSuite 24/24, AnswerSynthesisSuite 6/6, AwsAuditFailureSuite 7/7, ProviderFailureSuite 12/12, WorkflowTraceSuite 8/8, SynthesisTruncationSuite 10/10, QueryWorkflowSuite 18/18.
  [info] Passed: Total 101, Failed 0, Errors 0, Passed 101
- sbt check: NOT run (the work order runs one full check, at the end of Step 4).
TEST RESULTS:
- AwsAuditFailureSuite: 7 passed, 0 failed. Both Step 1 reproduction tests now pass, and the control test still passes.
- The related rag suites: 101 passed, 0 failed.
- services, tests, and other modules were not compiled in this step. Their callers use only `ledger.lines`, `cumulativeCalls`, `stoppedReason`, and `LlmSpendLedger.open`, which keep their signatures, and grep found no other `append` caller. The Step 4 sbt check is the compile evidence for those modules.
- sbt check was NOT run. If verify-tests-ran.sh blocks this agent's first stop, the next stop goes through under decision 24 with a warning: tests were not verified by sbt check after the last code edit. The reviewer and the human gate must record this, and the work is not done until sbt check passes in Step 4.
VALIDATION RESULTS:
- Root cause fixed, not masked. No core validation rule changed or was bypassed: QueryAuditRecord.validate still runs before every store write, and the "LLM_PROVIDER_ERROR names at least one failed provider request" rule still holds. The guard no longer turns a ledger write failure into a provider failure with no recorded request.
- What each case now produces:
  - A successful but unrecorded call: LLM_CAP_REACHED, with the real request in llmCalls and tokenCounts.
  - A provider failure: LLM_PROVIDER_ERROR, with llmFailures taken from the in-memory line.
- Fail-closed:
  - No claim is shown when the spend could not be recorded.
  - The run stops, so no further call is sent and no further spend goes unrecorded. Before the fix, the in-memory sums did not grow on a failed write, so the caps could never trigger.
- Size: no size rule was involved (Step 1 showed the store is never reached). The audit adds at most one llmCalls entry per call, within the existing MaxLlmCalls and MaxLlmFailures bounds. Nothing new goes to DynamoDB.
- Logging content: the invalid-audit Left names the rules and list sizes, never values. The test asserts that a planted value, the trace ID, and the answer hash are absent. The guard's stop reason and the note name only the exception simple name.
- Reverting the fix makes the d01 and t01 reproduction tests fail with the Step 1 Left, as observed in Step 1. The provider-failure, next-query, and message-redaction tests would also fail.
- Prompt and model versions: unchanged. No prompt or schema file under prompts/runtime/** or prompts/schemas/** was touched.
ASSUMPTIONS:
- No core change was needed: LLM_CAP_REACHED is the closest existing AbstentionReason for a run that stopped because its spend could not be recorded, and its uncertainty note gives the real reason. A dedicated reason code would need a core enum change (domain-engineer). I did not request one, because the fix stands without it.
- The deployed failure is the ledger write failure Step 1 found (llm calls 0 in metrics-after.json while each query made a provider call). Why the write fails in ECS is still unverified.
RISKS:
- Live LLM answers will keep failing closed in AWS mode until the runtime output root is writable. They now fail with HTTP 200, an abstention, and a valid audit, instead of HTTP 500. After the first failure in a task, every later query is refused before any LLM call, until the task restarts.
- The services workflow-failed log line still logs only `cause`. The rule names now sit in the workflow Left, but services must log them (routed follow-up).
- If the ledger write failed in window 2 in the way Step 1 suspected (a root-owned /tmp volume), the query-embedding SpendLedger (SemanticContextAgent) may fail too. That is a different class and not part of this fix.
- readyz does not reflect a stopped LLM run. /metrics already reports "stopped" (ServiceRuntime) and, after this fix, calls > 0 with the guard stopped.
- Tests were not verified by a full sbt check after the last code edit. Only targeted testOnly runs were made, as the orchestrator instructed. Step 4 must run sbt check.
- `LlmSpendLedger.append` changed its return type. The only caller is GuardedLlm, but other modules compile only in Step 4.
MANUAL ACTION REQUIRED: none for this step. In the next AWS window:
- /metrics llm.calls should rise with the first live query.
- If llm.stopped turns true, the abstention note and the guard's stop reason name the exception class, which confirms the write-failure cause.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE:
- Step 3: service-engineer, AWS-mode logging configuration (modules/services/src/main/resources/logback.xml).
- Routed follow-ups (orchestrator):
  - service-engineer: modules/services/src/main/scala/scholarchain/services/app/WorkflowEngine.scala. The workflow-failed log line should add the workflow Left text after the "audit record is invalid" prefix. That text is now value-free by construction (QueryWorkflow.invalidAuditMessage). Optionally, readyz or metrics could surface `GuardedLlm.stoppedReason` and `ledger.writeFailure`.
  - build-engineer (docker/**) or infra-engineer (infra/terraform/modules/compute): make the runtime output root writable by uid 10001 in the Fargate task (unverified cause, from Step 1 RISKS).
  - optional, domain-engineer: a dedicated AbstentionReason for "spend not recorded", if the human wants a code other than LLM_CAP_REACHED.
- Step 4: one full sbt check, then code-reviewer.

---
## step3-service-engineer-report.md

STATUS: COMPLETE
OWNER: service-engineer
WORK ORDER: docs/agent-runs/phase-14/prompt-audit-fix.md, Step 3 (AWS-mode logging configuration), the Step 2 routed follow-up for service-engineer (the workflow-failed log names the failed rule and sizes for AUDIT_RECORD_INVALID), and the first half of Step 4 (the one full sbt check after the last code edit). Carried rules from docs/agent-runs/phase-14/prompt-retrieval-repair.md apply.
FILES CREATED:
- modules/services/src/main/resources/logback.xml
- modules/services/src/test/scala/scholarchain/services/LoggingConfigSuite.scala
- modules/services/src/test/scala/scholarchain/services/WorkflowFailureLogSuite.scala
- BUILD OUTPUTS (under target/, not repository files): target/audit-fix/step3-testonly.log, target/audit-fix/step4-sbt-check.log
FILES MODIFIED:
- modules/services/src/main/scala/scholarchain/services/app/WorkflowEngine.scala
  - The workflow-failed line is now built by the new `WorkflowFailure.logFields(queryId, failure, message, latencyMs)`. It has the same fields as before (queryId, cause, error, latencyMs) and adds `detail` only when `WorkflowFailure.logDetail` returns one.
  - `logDetail` returns Some only for AUDIT_RECORD_INVALID, and only when the message starts with "audit record is invalid". It returns the text after that prefix, which is QueryWorkflow.invalidAuditMessage's value-free list of rules (field and rule), list sizes and abstention reason codes. Control characters are replaced and the text is capped at MaxDetailChars = 1024 (a log-safety bound, not a tunable). Every other category returns None, so its text is never logged.
  - The doc comments are updated to match.
COMMANDS RUN:
- Read-only: ls and grep across modules/services, project/Dependencies.scala, project/Versions.scala, build.sbt, and the rag QueryWorkflow.invalidAuditMessage and ruleOf code.
- free -h before each sbt run. The lowest reading during the check was Mem available 706Mi with Swap free 4.2Gi, a sum of about 4.9 GiB, above the 1 GiB stop limit.
- nohup sbt "services/testOnly scholarchain.services.LoggingConfigSuite scholarchain.services.WorkflowFailureLogSuite scholarchain.services.RetrievalRepairSuite" > target/audit-fix/step3-testonly.log 2>&1
  - Run 1: the test code did not compile. ujson.Obj has no keySet or contains, at WorkflowFailureLogSuite.scala:40 and :69. I fixed the test helper.
  - Run 2: WorkflowFailureLogSuite 3/3, LoggingConfigSuite 6/6, RetrievalRepairSuite 20/20. [info] Passed: Total 29, Failed 0, Errors 0, Passed 29.
- nohup sbt check > target/audit-fix/step4-sbt-check.log 2>&1 & (PID 77590), then six bounded waits of `free -h; timeout 160 tail --pid=77590 -f /dev/null; tail -3 <log>`.
  Observed tail:
  [info] verifyHadoopClasspath: hadoop/Runtime classpath has 12 entries, 0 forbidden
  [info] verifyHadoopClasspath: OK (no AWS SDK, hadoop-aws, or LLM client libraries)
  [info] verifySparkClasspath: sparkAnalytics/Compile classpath has 196 entries, 0 forbidden
  [info] verifySparkClasspath: sparkAnalytics/Runtime classpath has 11 entries, 0 forbidden
  [info] verifySparkClasspath: OK (no AWS SDK, hadoop-aws, or LLM client libraries)
  [info] verifyPlatformPin: OK (27 classpaths; Versions.scala3 3.3.7 is a 3.3.x patch; scala3-library_3 3.3.7; scala-library <= 2.13.17 on cluster-facing classpaths; Spark 4.1.x <= 4.1.1; Hadoop 3.4.x <= 3.4.2)
  [info] markTestRun: updated /home/rezas/ScholarChain/.claude/.last-test-run
  [success] Total time: 904 s (0:15:04.0), completed Nov 29, 2026, 7:23:56 PM
- git status --short (read-only)
TEST RESULTS:
- sbt check PASSED in this run and I observed it (above). scalafmt check passed. No [error] lines.
- Per-project "Passed" lines, in log order: 344 (1 ignored), 91 (services), 339, 101, 62, 515, 183, 140, 171 (1 ignored). Total 1946 passed, 0 failed, 0 errors, 2 ignored.
- services, 91 tests: ResilienceSuite 13, LoggingConfigSuite 6 (new), WorkflowFailureLogSuite 3 (new), AwsModeStartupSuite 5, WorkerSuite 7, EvidenceGraphApiSuite 12, TracePropagationSuite 5, RetrievalRepairSuite 20, QueryApiSuite 20.
- rag AwsAuditFailureSuite: 7/7 (Steps 1 and 2) within the full check.
- Other modules (rag, tests) compiled and passed against Step 2's LlmSpendLedger.append signature change. No other owner's defect was found.
VALIDATION RESULTS:
- Production logging. `modules/services/src/main/resources/logback.xml` is the only logback.xml on the services classpath and ends up in the assembly jar. It applies in local and AWS mode.
  - root is INFO.
  - org.apache.hc.client5.http.wire, org.apache.hc.client5.http.headers, org.apache.http.wire and org.apache.http.headers are OFF.
  - org.apache.hc, org.apache.http, software.amazon.awssdk (which covers signing) and io.netty are at WARN.
  - There is no scan, include, property or variable-driven level, so nothing can raise a level at runtime.
- The JSON log format is kept. The services' own event lines (workflow, workflow-failed, and so on) are written by JsonLog straight to System.out and never pass through Logback, so they are unchanged. Library lines now also go to stdout as one JSON object per line, through logback-classic's built-in JsonEncoder. They carry the message template only: arguments, the formatted message, MDC, KVP and context are turned off, so argument values are never logged. No new dependency and no build or Dockerfile change were needed.
- LoggingConfigSuite (6 tests) loads the production file into a fresh LoggerContext through JoranConfigurator and checks:
  - exactly one logback.xml, from modules/services, and no logback-test.xml;
  - no WARN or ERROR configuration status, so every encoder property is valid;
  - root INFO and no logger with DEBUG enabled;
  - wire and header loggers OFF, and the hc, SDK, signer and netty loggers not INFO-enabled;
  - a structural XML check (levels only INFO, WARN, ERROR or OFF; no scan, debug, include, property or conditional);
  - an encoded WARN event with a planted argument gives one JSON line with the template and without the argument.
  - With the file reverted (absent), the first test fails at once, and Logback's built-in default is root DEBUG.
- workflow-failed detail.
  - For AUDIT_RECORD_INVALID the line now carries `detail`, for example "(1 rules): llmFailures: an abstention on LLM_PROVIDER_ERROR names at least one failed provider request [sizes: evidenceIds 12, llmFailures 0, ...]".
  - Other categories keep exactly the old key set, which the existing RetrievalRepairSuite key-set test still asserts.
  - WorkflowFailureLogSuite asserts: the detail and key set for AUDIT_RECORD_INVALID; no detail and no planted store value for CONTEXT_INVALID, AUDIT_WRITE_FAILED, AUDIT_WRITE_REJECTED, AUDIT_READBACK_FAILED and WORKFLOW_INTERNAL; and the bound, the control-character stripping and the exact-prefix rule.
  - These tests would fail on the old behavior, because logFields and logDetail did not exist and the old line had no detail.
- Route table, status mapping, timeouts, auth: unchanged by this step. AUDIT_RECORD_INVALID is still 500 INTERNAL, and the workflow text is never returned to clients.
ASSUMPTIONS:
- The text after the "audit record is invalid" prefix is value-free by construction, as Step 2 (QueryWorkflow.invalidAuditMessage and ruleOf, rag-owned) says. Services adds only a length bound and control-character stripping. It does not re-redact, because ruleOf falls back to core's ValidationError.message for unlisted shapes and replaces quoted values with '<value>'.
- The live wire and signing DEBUG output came from SLF4J-bound libraries under Logback's default configuration, as Step 1 found. The org.apache.http.* loggers are added only to be safe, in case an HttpClient 4 client is present.
RISKS:
- Library WARN and ERROR lines keep `throwable` (exception class, message and stack). An AWS SDK exception message can contain service error text or request IDs, but no credentials, and signing is not logged at WARN. To drop it, set withThrowable=false.
- The JsonEncoder field names (level, loggerName, message) differ from JsonLog's (level, event, traceId), so log queries must treat library lines as their own shape.
- `GuardedLlm.stoppedReason` is not shown on readyz (out of scope). /metrics already reports stopped.
- During sbt check the tests project wrote "[Fatal Error] :1:91: XML document structures must start and end within the same entity." to stderr. This is expected parser noise from adversarial malformed-XML fixtures, and every suite passed.
MANUAL ACTION REQUIRED: none for this step. After the next image build and AWS window, confirm the ECS log stream has no DEBUG lines and no org.apache.hc.client5.http.wire lines, and that a workflow-failed AUDIT_RECORD_INVALID line, if one appears, carries `detail`.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Step 4 second half: code-reviewer (one round, majors only), covering Steps 2 and 3 and this follow-up; then the human gate. The images must be rebuilt (sbt dockerLocal or the approved pipeline) before the next AWS window, so that logback.xml ships.
