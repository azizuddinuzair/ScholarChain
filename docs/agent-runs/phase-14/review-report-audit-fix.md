]633;E;echo "# Phase 14 audit fix: review (recorded verbatim by the human)";592da5e9-03f7-45da-9a14-8affea39e706]633;C# Phase 14 audit fix: review (recorded verbatim by the human)

**Verdict: APPROVE.** I found no critical or major findings. The full `sbt check` in Step 3 is valid test evidence for all three steps. I read the log myself rather than relying on the reported tail.

**Answers to the checks you asked for**

1. **Root cause fixed, not masked; no validation removed.**
   - The failure came from one place: `QueryAuditRecord.validate` (`modules/core/src/main/scala/scholarchain/core/runtime/Audit.scala:562-566`).
   - Core is unchanged, and `writeAudit` still validates every record before it is stored (`QueryWorkflow.scala:476-477`).
   - The actual fix is in the guard. A failed ledger write is now recorded in memory instead of being reported as a provider failure with nothing recorded (`GuardedLlm.scala:152-156`, `:257-259`, `:284-295`).
   - One cause is still open: why the ledger directory can't be written in the ECS task. The fix doesn't hide it, because the uncertainty note and `stoppedReason` both name the exception class. But it isn't fixed either; see RISKS.

2. **Spend accounting and fail-closed.** I checked each item against the code.
   - No spend goes unrecorded. A valid line that fails to write is still added to the in-memory record (`LlmSpendLedger.scala:149-155`). So `lines`, `cumulativeCalls`, the caps, the audit's `llmCalls` and `tokenCounts`, and the metrics all count it.
   - No claim is shown when the spend isn't recorded. A successful reply that wasn't saved to disk is withheld (`GuardedLlm.scala:294`).
   - The run stops after the first failure, and every later call is refused before it is sent (`capBefore`, line 203).
   - Each service process has exactly one `GuardedLlm` (`ServiceRuntime.scala:235-248`), so the stop applies to the whole task.
   - No sequence gap on resume. After the first failed write nothing more goes to disk (`LlmSpendLedger.scala:126-131`), so the file always holds lines 1 to N with no gap.
   - One gap that is not major: if the ledger line itself is invalid after a request was sent (`Recorded.Invalid`), that one call is not counted. The run then stops, so at most one call is affected, and the old code behaved the same way.

3. **Is `LLM_CAP_REACHED` a misleading audit reason?** It is imprecise, but not major.
   - The DynamoDB audit stores only the reason code, not the note. So someone reading the audit alone can't tell a ledger write failure from a real cap.
   - They can work it out, though: `llmCalls` shows a SUCCEEDED call while the cumulative calls are below the cap.
   - A dedicated reason code would need a change to the core enum, which belongs to domain-engineer. This is a human choice; Step 2 already routed it as optional.

4. **Is `invalidAuditMessage` value-free for every `ValidationError` shape?** Yes, for every shape that can occur today.
   - Shapes that carry a value (`UnsupportedSchemaVersion`, `SchemaVersionMismatch`, `MalformedStableId`, `StableIdMismatch`, `NonCanonicalPairOrder`, `SelfPair`, `ConfidenceOutOfRange`, `InvalidTimeWindow`) are rewritten without the value (`QueryWorkflow.scala:798-806`).
   - The other shapes (`MissingProvenance`, `MissingSchemaVersion`, `BlankField`, `InvalidField`, `MalformedJson`) fall back to core's message. In the Audit, QueryPlan and LlmSpend validators those messages contain field names, fixed bounds, or quoted values, and the quoted values are masked.
   - A remaining edge, not major: the masking pattern `'[^']*'` would leave part of a value visible if a malformed ID inside a nested `queryPlan` message contained an apostrophe. That can't happen today, because the planner validates the plan first (`QueryPlannerAgent.scala:199`).
   - The services detail field is capped at 1024 characters and has control characters replaced (`WorkflowEngine.scala:274-283`). It is only logged for `AUDIT_RECORD_INVALID`.

5. **Does `logback.xml` ship in the jar, and can it be overridden into DEBUG?**
   - The assembly merge strategy in `build.sbt` (lines 76-95) has no rule that drops XML files, so the file is included.
   - `LoggingConfigSuite` checks that exactly one `logback.xml` is on the services classpath and that there is no `logback-test.xml`. A duplicate in a dependency jar would therefore fail the test.
   - The file has no scan, include, property or variable-driven level, and the test checks this.
   - Neither `docker/services/Dockerfile:41` nor the Terraform `JAVA_TOOL_OPTIONS` (`infra/terraform/environments/course/locals.tf:122`) sets `logback.configurationFile`.
   - The only remaining override path would be a future infra change to the JVM options. That is infra-engineer's territory and is not present today.

6. **Would the tests fail if the changes were reverted?** Yes.
   - The two reproduction tests in Step 1 failed with the exact production error before the fix.
   - The new tests in `AwsAuditFailureSuite` check behaviour the old code didn't have.
   - `LoggingConfigSuite` fails at once if `logback.xml` is missing.
   - `WorkflowFailureLogSuite` calls `logFields` and `logDetail`, which didn't exist before.

7. **Ownership.** No violations. The `modules/rag/**` files were written by rag-engineer and the `modules/services/**` files by service-engineer. No build file, `config/**`, `docker/**` or core file changed.

8. **Test code safety (law 6).** I found no process execution, network access, writes outside temporary directories, or credential use. The XML parser in `LoggingConfigSuite` turns DOCTYPE declarations off.

**Process fact (2): `nohup sbt check > log 2>&1 &` with `timeout 160 tail --pid` waits.** I don't count this as a deviation. "Never run_in_background" refers to the Bash tool's background parameter. The rule itself requires a nohup run with a log and `tail --pid` waits, which only works if there is a background PID. The waits were bounded, memory was checked (lowest reading about 4.9 GiB available plus free swap, above the 1 GiB limit), and the agent observed the result.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: docs/agent-runs/phase-14/prompt-audit-fix.md, Step 4 second half (one review round, majors only)
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep, Glob only)
TEST RESULTS: Evidence given and verified by Read/Grep of target/audit-fix/step4-sbt-check.log: one full sbt check after the last code edit. Per-project totals 344 (1 ignored), 91, 339, 101, 62, 515, 183, 140, 171 (1 ignored), with 0 failed and 0 errors. AwsAuditFailureSuite 7/7, LoggingConfigSuite 6/6, WorkflowFailureLogSuite 3/6? no: 3/3. markTestRun updated the marker, and the log ends with [success] Total time: 904 s. This supports the change. Steps 1 and 2 stopped under decision 24 without sbt check, as the work order's single-final-check rule instructed. Recorded here as required; the Step 3 full check covers those edits.
VALIDATION RESULTS: APPROVE. No critical or major findings. Checked: root cause fixed with no core validation removed (Audit.scala:562-566 unchanged; GuardedLlm.scala:152-156, 257-259, 284-295); spend recorded in memory on write failure, no claim shown, run stops, no sequence gap (LlmSpendLedger.scala:126-155); size rule not involved (validation runs before the store); invalidAuditMessage value-free for every current ValidationError shape (QueryWorkflow.scala:796-823); workflow-failed detail only for AUDIT_RECORD_INVALID, capped and control characters replaced (WorkflowEngine.scala:274-299); logback.xml root INFO, wire and header loggers OFF, hc, http, awssdk and netty at WARN, no override mechanism, single copy on the classpath asserted (modules/services/src/main/resources/logback.xml; LoggingConfigSuite.scala:57-134); tests would fail if reverted; no ownership violations; test code has no process, network or credential use. Process fact (2) judged not a deviation. Non-major observations, not findings: LLM_CAP_REACHED is an imprecise durable audit code for a ledger write failure (a dedicated code needs a core enum change by domain-engineer, a human choice); an invalid ledger line after a sent request leaves that one call unrecorded (bounded to one call, same as before); the quote-masking pattern can leave part of a value visible if a value contains an apostrophe, which can't happen today because the plan is validated first.
ASSUMPTIONS: The working-tree files I read are the ones the Step 3 sbt check compiled and tested (the check started after the last reported edit; I cannot check file times without a shell). Logback reads no environment variable that selects a configuration file unless one is set through JVM options; none is set in docker/** or the Terraform JAVA_TOOL_OPTIONS.
RISKS: (1) The environmental cause is still unresolved: the ledger directory can't be written in the Fargate task (unverified guess: a root-owned /tmp volume and uid 10001). Live LLM answers will now return HTTP 200 abstentions instead of 500s, and after the first failure in a task every later query is refused until the task restarts. This is owned by build-engineer (docker/**) or infra-engineer, and is not in this work order. The query-embedding SpendLedger may fail the same way. (2) readyz does not reflect a stopped LLM run. (3) Library WARN and ERROR lines include stack traces (withThrowable=true), which can contain AWS error text. (4) The images must be rebuilt before the next AWS window, or logback.xml and the fix will not be deployed.
MANUAL ACTION REQUIRED: Rebuild the service images before the next AWS window. In that window, confirm: no DEBUG or wire lines in the ECS logs; /metrics llm.calls rises with each live query; if llm.stopped turns true, the note names the exception class. Decide whether the ledger directory fix goes to build-engineer or infra-engineer, and whether to ask domain-engineer for a dedicated abstention reason code.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human gate for the Phase 14 audit fix (record the decision 24 stops in Steps 1 and 2, covered by the Step 3 full sbt check); then route the ledger directory follow-up to build-engineer or infra-engineer.
```

Correction to TEST RESULTS above: WorkflowFailureLogSuite passed 3/3, as in the log at line 54.
