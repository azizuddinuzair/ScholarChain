# Phase 9 repair 03 (final)

Date: 2026-11-21. Human architect: Uzair Azizuddin.
Trigger: repair-02 re-review REQUEST_CHANGES (F1 breaks a fail-closed rule; F2 window binding; F6 prompt).
Owner: rag-engineer, one fresh context, one sbt check at the end. Then code-reviewer re-reviews this repair only.
Report rule: full repository-relative paths in FILES lists; target/ in BUILD OUTPUTS.

## Blockers (repair these only)
- H9 (F1, F2) Window binding, one rule for every claim: all numeric assertions in a claim cite evidence from a
  single window; if the claim text names a window (label or years), it must be that window; ranking claims
  (including the code-built multi-researcher ranking lists kept under the H5 exception) must use the plan's
  primary window, checked per entry. Otherwise UNSUPPORTED. Applies to pair and path claims too.
  Add the reviewer's F1 and F2 failing examples as tests that fail without the fix, plus one variant each.
- H10 (F6) synthesis-v3 prompt: asks for digits, one window per claim, rank claims only from the provided
  ordering, coauthorRank only in pair claims; new prompt and schema versions recorded in audits.
- H11 Rank wording: "in the top N" is VERIFIED when the cited rank (of the plan's primary ordering) is <= N;
  "top", "first", "number one" and "No. 1" mean rank 1. Tests for both, including rank N+1 rejected.

## Rulings recorded
- Q1 confirmed: a candidate's edge reached through a resolved researcher's own retrieval stays VERIFIED when the
  ambiguous surface name is not used.
- F3 (coauthorRank direction), F5 (surname alone), F7 (H7 wording gaps): known limitations.
- Temporal comparisons across windows will mostly lose claims under H9; accepted.

## End of the loop (pre-authorized)
If the re-review finds a break of a fail-closed rule, the orchestrator routes one minimal change to rag-engineer
that removes the offending exception or claim type (those claims become UNSUPPORTED), with one sbt check and no
further review round. Any other finding is a known limitation. Then step 7 runs under the approval below.

## Step 7 approval (human, given in advance)
After the above, run step 7 with --cap-dollars 1.00 --cap-calls 200. Same rules as the work order: stop on a cap
or a permanent provider error, no resume without me, no code changes.
