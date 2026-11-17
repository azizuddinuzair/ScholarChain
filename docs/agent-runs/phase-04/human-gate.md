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

### Session A post-restart verification (2026-11-14)
Session A commit: 305bdb6a125b076109d6c020cae0d38f28084ecf (pushed). After the restart, run by the human:
- bash .claude/hooks/test-hooks.sh: RESULT: 304 passed, 0 failed, 304 total
- bash .claude/hooks/validate-agent-files.sh: RESULT: PASS

## Session B: ingestion and Hadoop MapReduce (2026-11-14 to 2026-11-15)

Owning agents: entity-resolution-engineer, domain-engineer, hadoop-engineer, test-engineer,
infra-engineer, build-engineer. Reviewer: code-reviewer (read-only).
Permission mode: accept-edits. File edits were auto-approved; shell commands prompted unless
pre-approved by the human-owned, gitignored .claude/settings.local.json (read-only and local
commands: bash -n, the dry run, chmod +x of the script, git status/diff/log, ls, find, wc,
sha256sum, zcat, gzip -t, diff, sort). Every ratified ask rule stayed active; hooks active.

### Reviewed
- prompt.md (Session B); repair-03.md and repair-04.md, with their human rulings.
- agent-report.md: Session B steps 1, 2, 3, 3d, 3e, 3f, 4, 5; repair 04 steps 1-6b.
- review-report.md: Session B (REQUEST_CHANGES: 7 major, 12 minor); repair 04 (APPROVE).
- Human-run evidence: pipeline-human.log (attempt 4; counters identical to the agents'
  attempts), sbt-check-human.log (sbt clean check, 366 passed), and the fresh-clone check
  (recorded below).

### Gate checklist (docs/course-spec.md, Phase 4)
- At least two real MapReduce jobs execute: all nine, J01-J09, run on Hadoop's local job runner.
- The DBLP parser handles record boundaries: comments, CDATA, self-closing records, and
  whitespace in end tags are fixed. J01 output is identical across seven split sizes.
- Pair generation passes hand-checkable papers; pairs are canonical-ordered, with exactly
  n*(n-1)/2 per work.
- Counters and reject outputs are visible: RejectRecord in core; no job aborts on one bad input.
- Repeated runs give equivalent logical output: identical counters across attempts 1, 2, and 4;
  digests differ only in the run ID text; a rerun into an existing output is refused (ruling 10).
- Sample results carry provenance.
- The adversarial suites pass: XML, Unicode (including grapheme-safe truncation), missing
  fields, duplicates, common-name blocks, giant teams, malformed JSON, and repeated runs.
- Code review: APPROVE (repair 04).

### Human decisions
1. Phase 4 is local-only. The EMR smoke-run script is dry-run only. The real cluster smoke test
   (emr-spark-8.1.0 MapReduce, the EMR 7.x fallback, and a check for a cluster-provided Typesafe
   Config) is in Phase 12.
2. entity-resolution-engineer owns the v1 pure blocking-key and match-feature functions; the
   jobs call them (decision 2).
3. Local run input: the DBLP 16 MB prefix (154,516 records) plus the committed samples.
4. Mention-level contracts (repair 03): MentionPairCandidate, AuthorPaperRecord, MentionTeam,
   mention and source-profile MatchCandidate targets, SourceAuthorProfile, RejectRecord, and
   WorkText. Researcher-level records are unchanged for Phase 5 onwards.
5. Repair 04 rulings 1-10 and the during-run rulings, recorded in repair-04.md: .fail-test
   conversion after each fixing step; RepeatedRunsSuite rewritten for ruling 10; rawHash
   attempt-independent; feature set bumped to mf-v2; hadoop tests assert the feature-set
   constant, not a literal; grapheme-safe truncation fixed rather than carried.
6. Accepted: the duplicate-DOI v1 rule, the reject excerpt contract constants, J06 volume for
   local runs, the build.sbt comment rewrite, and the chmod +x mode change.

### Incidents
- Step 3f: hadoop-engineer changed a test with sed and removed its own spike file with rm
  (edit rule; minor).
- Repair 04 Q1: earlier temporary mutation edits were not tool-attributed; recorded as
  unverified. All later ones name the Edit tool.
- Orchestrator: condensed one pasted sbt listing (step 6 work order). Full reports archived.
- Compliant BLOCKED-ON stops: step 3 (core contracts), repair 04 steps 1, 2, 4, 4a, 4b, 4c, 6,
  and 6a. Each was resolved by a recorded ruling.

### Carried to Phase 5 (explicit work-order items)
- hadoop-engineer: H1 unclosed attribute quote; H2 unknown top-level element counter; H3
  rawHash over the full record; H4 mutation proofs for the J03/J05 reject paths; H5 a missing
  record-limit key fails loudly; Q1 a nesting-depth limit, so deep records are rejected rather
  than crashing; Q4 the duplicate-DOI rule keeps the smallest key among records with authors.
- domain-engineer: D2 integer config keys reject fractions; Q2 NamespacedId rejects Unicode
  whitespace; D1-new MatchCandidate.score tells a missing feature from a real zero (with
  entity-resolution-engineer); a dedicated feature-set version field on MatchCandidate
  (Provenance.modelVersion will hold the LLM model).
- test-engineer: T1 stale DEFECT comments.
- build-engineer: fork the hadoop Test/run (hadoop / Test / run / fork := true). Under unforked
  Test/runMain, sbt deletes its temporary bg-jobs jar copies before Hadoop's JVM-exit shutdown
  hook runs, so a NoSuchFileException is printed after [success]; it is harmless. Seen in
  pipeline-human.log (attempt 4).
- infra-engineer (Phase 13): Q3, a dependency fingerprint in the run manifest.

### Remaining risks
- The Phase 3 risks carry forward: Spark on Scala 3, an unproven MapReduce run on
  emr-spark-8.1.0, unshaded Typesafe Config, and strict-decoding cost.
- The KNOWN-GAP hook forms (amendment 5) rely on the shell-command prompt; never use auto mode.
- J06 volume at scale is unmeasured until Phase 5 tunes block size and Phase 12 runs on EMR.
- pipeline-human.log ends with the post-success shutdown-hook stack trace (line 280, after
  [success] on line 279). Its counters match the agents' attempts exactly (J01 123621/31055,
  J06 4958158, J07 111765/11696, J08 745495, J09 1359852).
- Never run two sbt commands at once in this repository; they share target/.

### Effort
- Phase 3: about 5 h 40 min wall clock (2026-11-12); token count not recorded.
- Phase 4 Session A (amendment 5, two repair rounds): 2026-11-13 to 2026-11-14.
- Phase 4 Session B: 3.4 h and about 1.7M tokens (to the first review).
- Phase 4 repair 04: 2026-11-14 23:20 to 2026-11-15 14:07, including unattended overnight time;
  token count not recorded.

## Phase decision
ACCEPTED.

## Ratification statement
I, Uzair Azizuddin, reviewed the Phase 4 work orders, every agent and reviewer report in both
sessions and all repair rounds, the human rulings, and my own human-run evidence. I accept the
Phase 4 ingestion and MapReduce pipeline, mention-level contracts, configuration, adversarial
tests, and dry-run EMR script, with the decisions, incidents, carried items, and remaining
risks recorded in this file. Amendment 5 was ratified in Session A.

## Accepted commit
See commit.txt.

### Fresh-clone verification (2026-11-15)
A fresh clone of the phase commit passes sbt check (366 tests: hadoop 81, core 141,
entityResolution 84, tests 60; verifyHadoopClasspath and verifyPlatformPin OK).

Accepted commit hash (copied from commit.txt; addendum recorded 2026-11-17):
ba5f8872ccbfc6388f1f20e1c082a995f3fafe84
