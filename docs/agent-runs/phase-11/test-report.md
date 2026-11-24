# Phase 11: test report

Work order: docs/agent-runs/phase-11/prompt.md. Orchestrator: main session, 2026-11-24. This file lists the test
counts, failures, requirement coverage and residual risks from the step 1 and step 2 reports in
docs/agent-runs/phase-11/agent-report.md. Each item is copied from those reports, and the reports stay authoritative.
Run status: step 1 COMPLETE; step 2 BLOCKED-ON human; step 3 (code-reviewer) not run.

## Exact counts

| Run | Result | Source |
|---|---|---|
| Step 1 new tests (8 suites) | 50 tests, all passing; 3 of them are munit expected failures (`.fail`) that document production defects | step 1 |
| Step 1 new tests, run with the `.fail` markers removed | Total 50, Failed 3, Errors 0, Passed 47 | step 1 |
| Step 1 final `sbt check` (2026-11-23 23:05:01) | 1,758 passed, 0 failed, 1 ignored (1,708 before plus 50 new); QueryApiSuite 20/20 | step 1 |
| Step 2 emulator suite, with `SCHOLARCHAIN_ENVIRONMENT=emulator` | Total 41, Failed 39, Errors 0, Passed 2 | step 2 |
| Step 2 per-operation table | 54 rows: 3 PASS, 51 FAIL (all "not evaluated": emulator 403 auth refusal), 0 UNSUPPORTED | step 2 |
| Step 2 without the emulator environment | AwsEmulatorSuite ignored (0 tests); NoRealAwsSuite 6/6 | step 2 |
| Step 2 final `sbt check` without the emulator (2026-11-24 00:21:48) | 1,759 passed, 0 failed, 2 ignored | step 2 |

Step 1 per-suite counts: SyncStoreTimeoutSuite 5, PromptInjectionSuite 8, NoRealAwsSuite 5 (6 after step 2),
FailureHandlingSuite 13, SecretLeakageSuite 5, UnsupportedClaimsSuite 4, ApiInputValidationSuite 8,
QueryTraceLifecycleSuite 2.

## Failures and production defects exposed (left exposed, routed)

| ID | Defect | Evidence | Owner |
|---|---|---|---|
| P11-F1 | A synthesis system prompt sentence can appear in the answer as a PARTIALLY_SUPPORTED EXPLANATION claim | PromptInjectionSuite.scala:292 (fails without `.fail`) | rag-engineer |
| P11-F2 | `GET /v1/explain` returns 500 when a removed claim's verifier finding names a 64-hex researcher ID (`looksSecret` check in `ExplainView.validate`) | PromptInjectionSuite.scala:306, HTTP 500 | domain-engineer (rag-engineer alternative) |
| P11-F3 | A retry with the same Idempotency-Key after a post-workflow failure returns 502 every time until the key expires | SyncStoreTimeoutSuite.scala:114, HTTP 502 | service-engineer (core retry semantics: domain-engineer) |
| I14 | QueryApiSuite gives 504 instead of 200 when a GC or swap stall exceeds the default 2000 ms `storeMs` on the answer write; reproduced deterministically; test-only fix recommended in ServiceFixtures.scala | SyncStoreTimeoutSuite "I14 reproduced" test | service-engineer |
| Emulator | All emulator operations refused with 403: request authentication is on and rejects the static dummy credentials | target/emulator/emulator.log line 3; 403 answers on all 5 services | human (BLOCKED-ON) |

## Requirement coverage (work order items)

| Item | Status |
|---|---|
| 1.1 Prompt injection | covered; prompt leak defect P11-F1 |
| 1.2 Unsupported claims | covered (fabricated IDs, numbers, paths, identities) |
| 1.3 Secret leakage | covered; no leak found |
| 1.4 API input validation | covered |
| 1.5 Failure handling with fakes | covered |
| 1.6 Q2 (no test reaches real AWS) | covered by NoRealAwsSuite (static and configuration checks); the dynamic run with a non-existent AWS profile was NOT RUN (command form not approved); only LiveAwsSuite (storage-engineer) can reach AWS, and only with SCHOLARCHAIN_AWS_LIVE_TESTS=1 |
| 1.7 I14 | cause found and reproduced; fix routed to service-engineer, not applied |
| 1.8 End-to-end trace case | covered (QueryTraceLifecycleSuite) |
| 2.1 Emulator health and version | health `ok`; version not recorded (none in the log or the admin endpoints) |
| 2.2-2.3 Emulator suite and per-operation table | suite and table exist; no adapter operation evaluated (403) |
| 2.4 100-vector upload record | not produced (403); test written |
| 2.5 Rerun command | documented: `SCHOLARCHAIN_ENVIRONMENT=emulator sbt "tests/testOnly scholarchain.tests.emulator.AwsEmulatorSuite"` |

## Residual risks (from the step reports)

- 3 open production defects (P11-F1, P11-F2, P11-F3) and the unapplied I14 fix.
- Design observation: an abstention caused by a graph or vector outage looks the same to a client as a genuinely empty result, and carries no retryable signal (rag-engineer, service-engineer).
- `AwsClients` sets no credentials provider, so emulator-profile clients use the SDK default chain; the suite works around this only in test code (storage-engineer).
- Q2 residual: the static scan matches text patterns, so an unlisted indirection would pass; SparkSubmitEntrySuite's child JVM inherits AWS_* variables.
- The new runtime tests use real sockets and wall-clock timeouts; the emulator SQS tests use 2.5 to 3 s sleeps against a 2 s visibility timeout.
- No emulator operation verified yet; emulator version unrecorded.
- Off-list commands reported by the agents: an `unzip` of the munit jar into the scratchpad (step 1), and `sed -n` and `cut` (step 2).
