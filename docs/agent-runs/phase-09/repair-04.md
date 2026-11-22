# Phase 9 repair 04 (recorded 2026-11-21 21:45; decisions made in chat between 16:00 and 20:33)

Human architect: Uzair Azizuddin. Decisions were pasted to the orchestrator as written below; this file records
them after the fact.

## Trigger 1 (16:00): step 7 attempt 1 stopped on a permanent provider error with no recorded reason
Ruling: repair first, then a fresh run. rag-engineer, fresh context, one sbt check:
1. keep the permanent-failure reason (HTTP status, provider error type, redacted provider message; no key, no
   request body) in the spend ledger row, the run log and the audit record;
2. report provider errors with a provider-error reason code (LLM_PROVIDER_ERROR), not INVALID_LLM_OUTPUT, and no
   note claiming a retry that did not happen;
3. stub-server tests for a 4xx, a 5xx and a 200 with an unparseable body.
No re-review (instrumentation only). Then a fresh step 7 run under a new label, same caps
(--cap-dollars 1.00 --cap-calls 200), stop on a permanent provider error without retry.
Also ruled: answer-draft-v1 stays; NUMBER_WINDOW_NOT_NAMED kept; KL1-KL4, F3, F5, F7 and the carried minors are
known limitations; the B3 fail-closed rule (numbers repeated from stored titles or venue names are UNSUPPORTED)
accepted.

## Trigger 2 (16:50): BLOCKED-ON, a new audit field needs query-audit-v3 while two rag tests pin "query-audit-v2"
Ruling: option A (rag tests use the version constant, then domain-engineer adds query-audit-v3, then repair 04 in
full). Option C (adding the field to v2 in place) declined.

## Trigger 3 (19:57): the single allowed sbt check failed only on hadoop DblpReaderSuite M1 (timeout under memory
pressure)
Ruling: extra full checks allowed with no code changes; preconditions: no other JVM, at least 3 GiB available; one
pre-authorized retry if only M1 times out. Carried: the M1 30 s limit under load (hadoop-engineer, Phase 10); the
request refused before sending still uses the old reason code and retry note (minor).

## Trigger 4 (20:33): fresh run p09-step7-live-2 stopped with HTTP 400 invalid_request_error, "temperature is
deprecated for this model"
Ruling: domain-engineer makes llm.temperature optional with no default (unset), with a config comment; rag-engineer
sends temperature only when set, with stub tests for both; no re-review; then a fresh run p09-step7-live-3, same caps
and stop rules. Accepted consequence: no temperature 0; determinism of answers rests on the verifier and the
fail-closed answer assembly.
