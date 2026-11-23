# Phase 10 Session B repair 02

Date: 2026-11-22, about 22:50 CST. Human architect: Uzair Azizuddin.
Source: docs/agent-runs/phase-10/review-report.md, "# Session B: Phase 10" (step 8 REQUEST_CHANGES: major M1, six
minors, one route deviation). Work order: docs/agent-runs/phase-10/prompt.md (same command forms, report rules,
evidence rule and memory rules apply).

## Human rulings
R1. M1 (trace IDs never reach the workflow or the audit record): repair. The request's traceId (from traceparent or
    X-Request-Id, else generated) must reach QueryWorkflow on both the synchronous and the asynchronous path (carried
    in the job message to job-worker) and be stored on every audit record the workflow writes, so GET
    /v1/explain/{queryId} and the audit trail show the same traceId as the response header.
R2. Minor: permanent errors marked retryable: repair. 400, 401, 403, 404, 409, 422 are never retryable; 429, 502,
    503, 504 are retryable; 500 is not retryable unless the review shows a reason. Fix where the review's file:line
    puts the mapping.
R3. Minor: a self-computed graph cursor can force a very large neighbour search: repair. A cursor is accepted only if
    it decodes to a position within a configured maximum (from config, domain-engineer) and is consistent with the
    request's depth, limit and edge types; anything else is 400 with a traceId. Test with a hand-built large cursor.
R4. Minor: worker threads spin with no pause when the queue keeps failing: repair. Bounded exponential backoff with
    jitter between failed receives, minimum and maximum delay from config (domain-engineer); reset after a success.
    Test that repeated failures do not busy-loop (the delay sequence grows and is capped).
R5. Minor: Spark README contradiction (5 versus 10): repair in modules/spark/README.md so it matches the code and the
    config; documentation only.
R6. Minor: retry with the same Idempotency-Key after a partial failure keeps returning 502: carried as a known
    limitation (client workaround: a new key). Minor: a crashed job can lose one redelivery: carried.
R7. Route deviation: accepted. GET /v1/evidence/{evidenceId} keeps the spec's path; queryId is a required query
    parameter because evidence IDs are scoped to one query's evidence bundle; a missing queryId is 400 with a
    traceId. Recorded as a documented deviation in the gate; no code change unless the missing-queryId case is not
    already a 400.

## Repair steps (in order, one subagent at a time, each in a fresh context)
Paste this file, docs/agent-runs/phase-10/prompt.md and the step 8 review into every subagent prompt, plus the
reports of the earlier repair steps.
A. domain-engineer (modules/core/**, config/**): the traceId field on the workflow request context and the audit
   record contracts (backward compatible for existing audit records, frozen-example tests updated); config keys for
   R3 (maximum cursor position) and R4 (worker backoff minimum and maximum); R2 if the mapping lives in core.
B. rag-engineer (modules/rag/**): QueryWorkflow accepts the traceId and writes it on every audit record it creates;
   test that a run with traceId X produces only audit records carrying X.
C. service-engineer (modules/services/**): pass the traceId into QueryWorkflow on the sync path and through the job
   message on the async path; R3 cursor validation; R4 worker backoff; R2 if the mapping lives in services; tests,
   including one end-to-end test per path (sync and async) where a request with a given traceparent yields the same
   traceId in the response header, the explain record and the audit records. No live LLM call (scripted fake only).
D. spark-engineer (modules/spark/**): R5, README only.
E. code-reviewer (read-only, one round): the repair diff only, against R1-R5 and R7; APPROVE or REQUEST_CHANGES with
   severity, file:line, failing input and owner.
Every implementation step pastes an observed passing sbt check tail run after its last code edit (D is
documentation only and needs none). If a step needs a path outside its territory, return BLOCKED-ON with the owner.

## Records
Append the repair step reports to docs/agent-runs/phase-10/agent-report.md and the repair review to review-report.md
under "# Session B repair 02", using the Edit tool, without changing existing content. Then stop.
Loop limit: this is the only repair round for Session B. Remaining findings become known limitations in the gate.
