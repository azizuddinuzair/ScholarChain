# Phase 9 repair 02

Date: 2026-11-21. Human architect: Uzair Azizuddin.
Trigger: repair-01 re-review REQUEST_CHANGES (major R1, R2; minor m6, m7; question Q1).
Owner: rag-engineer, one fresh context, one sbt check at the end. Then code-reviewer re-reviews this repair only
(one round, read-only). Report rule: full repository-relative paths in FILES lists; target/ in BUILD OUTPUTS.
Principle: fail closed. Prefer rejecting (UNSUPPORTED) an ambiguous claim over parsing it more cleverly.

## Blockers (repair these only)
- H5 (R1) Multi-researcher numbers: if a claim names more than one researcher and is not a pair or path claim
  type, every numeric token in it (digits, spelled numbers, ordinals, ranks) is UNSUPPORTED. Single-researcher
  claims keep the existing subject-binding check. Pair and path claims bind numbers to the pair or path evidence.
- H6 (R2) Rank claims: "top", "first", "ranked N", "number one" and ordinals must cite the ordering evidence of the
  plan's primary ranking (same metric and window) and match its value exactly; otherwise UNSUPPORTED. A pair's
  coauthorRank supports only a pair claim; it never supports an overall rank.
- H7 (Q1, m7) Ambiguous names: evidence retrieved because a name was AMBIGUOUS (candidate lookups) is excluded from
  the synthesis bundle and cannot be cited. Any claim containing an AMBIGUOUS or NOT_FOUND surface name in any
  form (same normalization as the name index, so reordered forms like "Wang, Wei" match) is UNSUPPORTED; the
  candidates appear only in the deterministic candidates list. A claim about a candidate's identity reached
  through a resolved researcher's own retrieval (for example an edge from Ada's direct coauthors) stays allowed if
  it does not use the ambiguous name; flip the existing Q1 test accordingly and add the reviewer's m7 examples.
- H8 (m6) Bump the dry-run draft version (deterministic-draft-v2) and record it in audits.
Each of H5-H7 adds the reviewer's failing example as a test that fails without the fix, plus one variant.

## Loop limit (human decision)
This is the last verifier repair round in Phase 9. New findings of the same text-heuristic class go to known
limitations as long as the fail-closed rules above hold; only a finding that breaks a fail-closed rule, or a
different defect class, can block step 7.

## Recorded (no agent action)
- D1: Phase 8 documents use input_type document, queries use query; recall@5 = 0 and MRR = 0 for both topic
  questions with either type (no relevant researcher in the top 30). Known limitation; candidate improvement for
  later: topic search over paper-abstract-v1, then authors through the graph.
- One Voyage call of about 10 tokens during the first D1 attempt is missing from the query-embedding ledger
  (process slip, reviewer minor); recorded in the human gate. No agent edits the ledger.

## Carried minors (known limitations)
m2-m5 as in repair-01; old audit constructor; community member-list truncation.
