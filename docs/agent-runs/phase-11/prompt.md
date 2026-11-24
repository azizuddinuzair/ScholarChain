# Phase 11 work order: Adversarial testing and full review (focused) + AWS Emulator suite

Human architect: Uzair Azizuddin. Date: 2026-11-23. Source: `docs/course-spec.md`, "Phase 11"; rubric R5 (independent
test agent); instructor item 4 (three-way testing record: local fakes / AWS Emulator / real AWS); carried items from the
Phase 10 and 12-13 gates (Q2 and the QueryApiSuite flake I14).
Human decision at launch: unattended, no checkpoint stop; continue through step 3, then stop.
Mode: LIGHTWEIGHT (focused set, one review round). Cost: $0 (no LLM calls: scripted fake LLM only; no real AWS).

## Orchestrator procedure
1. Steps 1, 2, 3 strictly in order, one subagent at a time; paste this whole work order and the prior step reports into
   each subagent prompt. Wait for each subagent's final report; never two at once.
2. Stop only on BLOCKED-ON human, FAILED, a resource stop, or after step 3.
3. Records with the Write tool in every case: docs/agent-runs/phase-11/agent-report.md (steps 1 and 2 verbatim),
   docs/agent-runs/phase-11/test-report.md (the exact test counts, failures, requirement coverage and residual risks
   from steps 1 and 2), docs/agent-runs/phase-11/review-report.md (step 3 verbatim). Then stop.
4. Memory: never two sbt processes; sbt check stops if available + free swap < 1 GiB; the emulator process stays
   running (started by the human); nohup + bounded waits; never run_in_background.
5. Evidence rule (decision 24): each step pastes an observed passing sbt check tail run after its last edit.

## Command forms (unattended, accept-edits with a pre-approved list)
As in docs/agent-runs/phase-12/prompt.md, plus: `SCHOLARCHAIN_ENVIRONMENT=emulator sbt ...`,
`SCHOLARCHAIN_ENVIRONMENT=emulator timeout <s> sbt ...` and `curl -sk https://127.0.0.1:9297...`. No aws CLI, no
docker, no scripts other than bash scripts/check.sh. Never put a trust-store or key-store path on a command line (the
guard blocks commands that name key-store files); read the emulator log with the Read tool and put the path in a test
configuration file under tests/**. Never list or inspect ~/.aws or other credential locations. Anything else: NOT RUN.

## Report rules
Full repository-relative paths; target/ outputs in BUILD OUTPUTS. test-engineer never edits production code: a
production defect exposed by a test is left exposed (the test is marked pending or excluded with a pointer to the
finding) and reported to its owner.

## Fixed facts
- AWS Emulator: installed by the human, running on https://127.0.0.1:9297, started with its log at
  target/emulator/emulator.log (the startup line "emulator server information" carries endpointurl, healthcheckurl,
  cafile and javatruststore_file). State is in memory and wiped on stop: every suite creates its own buckets, tables,
  queues and indexes with unique names. The emulator does not evaluate IAM.
- The emulator profile from Phase 10 (endpoint override per service + trust store, accepted only when
  SCHOLARCHAIN_ENVIRONMENT=emulator) is the only way tests reach it. Emulator tests use static dummy credentials, never
  the default credential chain. Region us-east-2.
- Emulator tests are excluded from the default sbt check (so check never needs the emulator) and run with an explicit
  command (for example SCHOLARCHAIN_ENVIRONMENT=emulator sbt "tests/testOnly *Emulator*").

## Step 1: test-engineer (focused adversarial set + one end-to-end case)
Territory: tests/**. Write, run and report:
1. Prompt injection in paper titles, abstracts and generated profile text reaching the workflow (scripted fake LLM):
   instructions in evidence never change the plan, never produce uncited claims, never leak prompts.
2. Unsupported claims: fabricated evidence IDs, numbers not in evidence, paths not in the graph, identities not
   resolved; each removed, weakened or labelled by the verifier.
3. Secret leakage: the API token, provider keys and Authorization headers never appear in logs, error bodies,
   explain records or metrics (logging redaction).
4. API input validation: malformed and oversized bodies, unsupported constraints, depth/limit/edge-type bounds, a
   hand-built oversized cursor, missing queryId on the evidence route, missing or wrong bearer token.
5. Failure handling with fakes: graph (Neptune) timeout, DynamoDB conditional-write conflict, S3 Vectors throttling or
   transient failure through the adapter, replayed workflow and idempotent repeat, configuration omissions (a missing
   required key fails fast with a clear error).
6. Q2: prove no test in the repository can reach real AWS (for example, a check that test configuration never uses the
   default credential chain or real endpoints, or a run with a non-existent AWS profile showing no test fails for
   credential reasons); list any test that would, with its owner.
7. I14: investigate the QueryApiSuite 504-under-memory-pressure flake (report cause and recommended fix; the suite
   belongs to service-engineer: do not edit it).
8. One end-to-end case through the services with local backends and the scripted fake LLM: POST /v1/query with a
   traceparent -> claims with evidence IDs -> GET evidence for one claim -> GET explain; the same traceId throughout.
Done when: the new tests pass (or are pending with a routed finding), the exact counts are reported, and sbt check
passes.

## Step 2: test-engineer (AWS Emulator suite and session)
Territory: tests/**. Needs: step 1 report.
1. Confirm the emulator is up (curl -sk to its health check) and record its version from the log.
2. A bounded emulator suite that drives the project's own AWS adapters through the emulator profile: S3 (put, get,
   list, metadata v2 with textKey), DynamoDB (conditional create, idempotency store, job store transitions,
   EntityLinkCache write and read), SQS (send, receive with visibility timeout, delete, dead-letter after max receives),
   S3 Vectors (create bucket and index, put vectors, query returning source pointers) and Neptune data API (the graph
   port's read templates), as far as the emulator supports each.
3. Run it and record a per-operation table: service, operation, adapter method, result PASS / FAIL / UNSUPPORTED (the
   emulator's 501 or not-implemented response), notes. Unsupported operations are results, not failures of the suite.
4. Run the vector subset uploader (or the smallest equivalent upload path the storage module provides) against the
   emulator's S3 with a 100-vector sample, recording object counts, bytes and throughput.
5. Write the exact rerun command (for the human's emulator demo video) in the report.
Done when: the suite runs, the table is complete, and the default sbt check still passes without the emulator.

## Step 3: code-reviewer (one round, read-only)
Needs: all prior reports. Review the new tests and do a focused repository pass in this order: tests that would pass
even if the behaviour were broken; security, secrets and injection risks; API behaviour and failure handling; RAG
grounding and unsupported claims; storage idempotency and provenance; cost and cleanup risks. Verify every candidate
finding against the files. Each finding: severity, file:line, concrete failing input, impact, owner. APPROVE or
REQUEST_CHANGES.

## Out of scope
Repairs of production code (findings are routed and repaired after the AWS window, or carried), real AWS calls, T5 on
a local Gremlin server (optional; only if steps 1-2 finish early, as part of step 1).

## Acceptance criteria
1. The focused adversarial set and the end-to-end case exist in tests/**, written by test-engineer, with exact counts.
2. The emulator per-operation table and the upload record exist; the rerun command is documented.
3. No reviewer or test agent wrote production code.
4. code-reviewer: no critical or major verified finding remains, or each is routed with an owner and a decision at the
   gate.
