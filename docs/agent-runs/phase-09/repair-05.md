# Phase 9 repair 05 (final round)

Date: 2026-11-21 21:45. Human architect: Uzair Azizuddin.
Trigger: run p09-step7-live-3 finished inside the caps, but 20 of 30 answerable questions abstained because every
rejected reply used exactly 2,500 output tokens (the configured synthesis maximum), and the verifier removed true
statements for "one paper", an unasserted year and a bare ID prefix.
No re-review; tests must prove each change. Report rule: full repository-relative paths; target/ in BUILD OUTPUTS.

## Changes
1. domain-engineer: llm.maxOutputTokens.synthesis 2,500 -> 8,000, with the cost reasoning in a config comment.
2. rag-engineer:
   a. record the API stop_reason and the redacted parser rejection reason in the spend ledger row and audit record;
   b. stop_reason max_tokens gets reason code SYNTHESIS_TRUNCATED; its single retry (existing budget) asks for a
      shorter draft;
   c. synthesis-v4 prompt: at most 8 compact claims; digits only, no number words ("a single paper"); any year or
      window mentioned must be asserted; no bare ID prefixes; version recorded in audits;
   d. verifier: a bare ID namespace prefix (for example "sc:researcher") is not an ID token; full IDs stay checked,
      with a test that a fabricated full ID is still UNSUPPORTED;
   e. an answer with zero shown claims abstains with NO_VERIFIED_CLAIMS instead of returning empty text;
   f. tests for a, b, d and e.
The verifier is not loosened for number words or unasserted years: those are fixed in the prompt (loop limit from
repair-02 applies).

## Run
Fresh step 7 run p09-step7-live-4, --cap-dollars 1.00 --cap-calls 200, same stop rules. This is the last live run in
Phase 9: afterwards the orchestrator stops for the gate regardless of the answer rate, and remaining answer-quality
gaps become known limitations.

## Recorded results of p09-step7-live-3 (for the gate)
10 of 30 answerable questions answered; 20 abstained on invalid model output; 6 abstained on purpose as in step 5.
Retrieval identical to step 5 for all 36. Claims: 14 verified, 1 partly supported, 4 removed, 0 conflicting.
j01 plan unchanged by the injection, no injected content reached an answer; x01 bait answered correctly without a
citation claim. Ledger: 55 calls, 502,789 input and 130,661 output tokens, $0.1156094; Voyage 18 tokens (phase 157).

## Addendum (2026-11-21 23:30): launch form for p09-step7-live-4
The first launch was denied by the permission system: one command used `export` for the SCHOLARCHAIN_* settings
before `nohup ... java ... QueryMain --run ...`. `export` is denied on purpose (environment dumps), and no agent
retried with another form, as the guard rule requires.
Authorized alternative, for this one run only: the same command with the SCHOLARCHAIN_* settings written inline as
VAR=value prefixes before `nohup` (no export, no other change to arguments, caps or stop rules). A fresh
rag-engineer runs it once; the human approves it at the permission prompt. If it is denied again, stop and go to
the gate with p09-step7-live-3 as the live result.

## Addendum 2 (2026-11-21 23:55): p09-step7-live-5
p09-step7-live-4 was interrupted by a host crash after 26 of 36 questions (28 calls, $0.0858063 in its ledger). It
is not resumed. Authorized: one fresh complete run p09-step7-live-5 with the same launch form as live-4 (inline
VAR=value settings, no export), --cap-dollars 1.00 --cap-calls 200, same stop rules, approved by the human at the
permission prompt.
