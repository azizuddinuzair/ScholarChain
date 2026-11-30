# Phase 14 work order: AUDIT_RECORD_INVALID in AWS mode (window 2, time-critical)

Human architect: Uzair Azizuddin. Date: 2026-11-29 18:25 CST. LIGHTWEIGHT. Cost $0; no AWS calls, fakes only.
All safety rules of prompt-retrieval-repair.md apply. TIME BOX: about 60 minutes. Use testOnly while working; run ONE
full `sbt check` at the very end (after the last code edit), not per step. Reports: write nothing under
docs/agent-runs/; save them verbatim in the scratchpad and print the paths. Unattended; checkpoints waived.
Allow-listed command forms only.

Live facts (window 2, AWS mode, images at bbe4866): readyz ok; graph probe 10/10 reads ok; every query (t01, d01)
runs graph reads, vector and text reads and the LLM call (about 11 s), then fails with
event=workflow-failed cause=AUDIT_RECORD_INVALID error=INTERNAL, HTTP 500 "the query workflow could not record or
assemble its answer". Events: target/window2/audit-failure-events.txt. The audit record goes to the DynamoDB table
scholarchain-course-query-session (sessionKey "audit") in AWS mode. The validation detail is not logged. The
retrieval-repair tests with the AWS-mode composition and fakes did not catch it, so the failing rule is likely one
that only the real AWS-mode audit store or its config applies (item size cap, attribute or schema check, key format,
a field filled only in AWS mode).

Second issue (security incident): the services log at DEBUG in AWS, including org.apache.hc.client5.http.wire raw
HTTP traffic and SDK signing stages. Production logging must be INFO with wire and signing loggers off.

## Step 1: rag-engineer (diagnosis; route the fix)
Trace every place that produces AUDIT_RECORD_INVALID (modules/rag, modules/core, modules/storage). For each rule say
whether it can fail in AWS mode but not with the fakes. Reproduce with a test that writes a realistic audit record
(t01- and d01-sized evidence, 10 graph reads, 10 texts) through the real AWS-mode audit store adapter over a fake
DynamoDB backend. Name the root cause with file:line and the owner. Done when the failing test exists.

## Step 2: the owner from step 1 (fix)
Fix the root cause so a full-size answer's audit record is accepted in AWS mode (if it is a size cap: keep the
record within DynamoDB's 400 KB item limit by design, e.g. store the large body in S3 under the audit prefix with a
pointer, or a documented bounded summary; do not just disable validation). The workflow-failed log must name the
failed rule and the sizes or field names involved, never values. If a config key is involved, BLOCKED-ON
domain-engineer for config/**. Step 1's test passes.

## Step 3: the owner of the runtime logging configuration (service-engineer, or build-engineer if it lives under
docker/**)
AWS-mode logging: root INFO; org.apache.hc.client5.http.wire, org.apache.hc and software.amazon.awssdk at WARN or
off. A test asserts the production logging configuration never enables wire or DEBUG logging.

## Step 4: one full sbt check (tail pasted), then code-reviewer (one round, majors only)
Check: the root cause is fixed, not masked; no validation removed; the record fits AWS limits by design; logs name
the rule without values; production logging is INFO; tests would fail if reverted.
