# Phase 4 human gate

Human architect and ratifier: Uzair Azizuddin.
Phase 4 runs in two sessions. Session A (constitutional amendment 5) is ratified below. Session B
(ingestion and normalization) is recorded after it. The phase decision and commit.txt follow
Session B.

## Session A: amendment 5 (2026-11-13 to 2026-11-14)

Owning agent: factory-engineer. Reviewer: code-reviewer (read-only). Permission mode: default.

### Reviewed
- prompt.md (Session A), repair-01.md, repair-02.md, and the human rulings in each.
- agent-report.md: Session A, repair 01 step 1, repair 02 steps 1 and 3.
- review-report.md: Session A (REQUEST_CHANGES: C1-C3, M1-M2, m1-m5), repair 01 (REQUEST_CHANGES:
  C-R1, M-R1, m-R1 to m-R3), repair 02 (REQUEST_CHANGES: CR-1, CR-2 in the new M-R1 code;
  MA-1 to MA-3, mi-1, mi-2).
- The complete diff of CLAUDE.md, docs/agents.md, .claude/hooks/guard-dangerous.sh, and
  .claude/hooks/test-hooks.sh (4 files, +209/-8).

### What amendment 5 does
- CLAUDE.md: guard rule and edit rule, constitutional for every agent and the orchestrator. The
  guard rule's Read/Grep/Glob alternative never applies to secret or credential files (list not
  exhaustive). The edit rule exempts the repository's own tools, as they exist in the working
  tree, run for their documented purpose.
- docs/agents.md: orchestrator protocol (section 1); section 5 heading and introduction
  corrected (Phase 3 Session A m1); M7 risk text; section 9 records the narrowing, the
  strengthening, the documented over-blocks, and the KNOWN-GAP.
- guard-dangerous.sh: narrowing (a), where set followed by ( is a function call, not an
  environment dump. Strengthening: segments split on every newline and carriage return, with no
  continuation join; the joined segments are still checked; sh -c / bash -c bodies are judged.
  The secret-material regex is byte-identical to HEAD.
- test-hooks.sh: 194 -> 304 cases, all passing. 31 are KNOWN-GAP cases that expect exit 0.

### Human rulings (summary; full text in repair-01.md and repair-02.md)
1. Narrowings (b) for .key and (c) for .env were withdrawn after review found secret-read
   regressions (C3, M1). Their false positives are documented over-block tests.
2. The C1, C2, and M2 multi-line bypasses are closed by newline segmenting. C-R1 is closed by
   removing the continuation join.
3. M-R1: one bounded fix was attempted. Review found critical gaps in it (CR-1, CR-2), so the
   pre-declared ruling 7 fallback applied: the code was reverted and the gaps recorded as
   KNOWN-GAP tests. No further hook-parsing round.
4. Every hook gap found in this amendment is pre-existing at HEAD. None is a regression.
5. The step 3 trigger was read as the reviewer classified it (CR-1, CR-2 critical). Fallback
   accepted.
6. The new tests were not run against the HEAD hook (ruling 6). The reviewer's tracing is the
   evidence.

### Known gaps (accepted; heuristic floor, docs/agents.md section 6)
- Environment-dump command word: 31 labelled KNOWN-GAP tests, for example `! printenv`,
  `set > /tmp/e`, `2>/dev/null printenv`, `eval set`, `nice -n 5 printenv`,
  `stdbuf --output L printenv`.
- Unlabelled, found in repair 02 review, to be labelled in the next amendment: `sudo -P printenv`
  (MA-1), `printenv>/tmp/e` (MA-2), `env printenv` (MA-3), `bash -o posix -c printenv` (mi-1).
- Operating rule: real phases always run in default permission mode, never auto mode. The
  permission prompt is the remaining deterministic layer for these forms.

### Incidents (all minor; no repository file affected)
- Session A: factory-engineer wrote scratch files with shell redirection, and tried a second
  command for an overlapping purpose after a block (m5).
- Repair 01: factory-engineer wrote a scratch file (old_secret.txt) with redirection; the
  repair-01 edit rule covered scratch files.
- Repair 02 step 3: factory-engineer redirected test output to a scratchpad file (th.txt).
- Compliant stops (not incidents): blocked greps containing "terraform apply" and a bare env
  segment. Both fell back only to the Read tool on non-secret files.

### Session A decision
ACCEPTED. Amendment 5 is ratified and takes effect after the session restart that follows its
commit.
