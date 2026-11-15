# Phase 4 repair 04 (Session B review)

## Findings addressed and owners

Source: `review-report.md`, "Session B: code-reviewer final report" (verdict REQUEST_CHANGES: 7 major, 12 minor).

- **domain-engineer**
  - D1: the core DOI format accepts Unicode spaces.
  - Two new configuration keys: the DBLP per-record byte limit, and the local-runner task maximum.
- **entity-resolution-engineer**
  - E1: a missing `shared_coauthor_count` is written as 0.0.
  - The title fix: escaped `<` and `>` are stripped as markup.
- **build-engineer**
  - B1: locale-test isolation.
- **hadoop-engineer**
  - Major: M1 (comments and CDATA in DBLP records), M2 (a self-closing record with attributes), M3 (an end tag with whitespace), M4 (a reject excerpt of emoji), M5 (a key that cannot be parsed).
  - Minor: m1 to m9, plus Q2 (the hardcoded local-runner task maximum).
- **infra-engineer**
  - I1: snapshot dates are constants in the S3 prefixes.
  - The script is not executable.
- **test-engineer**
  - Convert the 8 `.fail` defect tests into normal tests once the fixes land, and add regression cases.

## Human rulings (2026-11-14)

1. **Step 3f incident.** hadoop-engineer changed a test file with `sed` and removed its own spike file with `rm`. Recorded as a minor edit-rule incident.
2. **B1.** Use `Test / fork := true` for `core` and `entityResolution`. Keep `parallelExecution := false`.
3. **Q1.** Temporary mutation edits that prove a test fails are allowed. Each must be made and reverted with the Edit tool, and every report names the tool used. Past instances are recorded as unverified.
4. **Q2.** The local-runner task maximum becomes a configuration key.
5. **Q3.** Accepted as the deterministic v1 rule: when DBLP records share a DOI, keep the smallest DBLP key, and the others go to the reject output as duplicates.
6. **Reject excerpt limits (512 and 256).** Accepted as `RejectRecord` contract constants.
7. **The 16 MiB per-record DBLP limit** becomes a configuration key.
8. **J06 volume** (about 860 MB per run at block size 200) is accepted for Phase 4 local runs. Block-size tuning moves to Phase 5.
9. **m9.** The human runs the local pipeline at the gate and saves the log as evidence.
10. **m3.** The run ID must not rely on free-text `--code-version` alone. The pipeline writes a run manifest listing every job's output with a content digest, and it refuses to report, or reuse, the output of a job it did not run in the current invocation.

## Work order (as pasted to the orchestrator)

You are the orchestrator for Phase 4, repair 04. Do not perform specialist work inline. Follow the orchestrator protocol in `docs/agents.md` section 1, and the guard and edit rules in `CLAUDE.md`.

Run the seven steps below in order, each to completion before the next starts. After each step, append the agent's complete final report, verbatim, using the Edit or Write tool:
- steps 1 to 6 go to `docs/agent-runs/phase-04/agent-report.md`, under `Repair 04 step N: <agent> final report, <date>`;
- step 7 goes to `docs/agent-runs/phase-04/review-report.md`, under `Repair 04: code-reviewer final report, <date>`.

Paste each work order, the human rulings above, and the cited review findings in full.

Stop if any step returns `FAILED` or `BLOCKED-ON`. Write that report first, then present it.

When step 7 finishes, present:
- every STATUS line and the verdict;
- findings by owner;
- the final `sbt check`;
- the pipeline counters;
- MANUAL ACTION REQUIRED.

Then stop. You never commit, push, or touch `.claude/.last-test-run`.

Every report must state the tool used for every file change, and for any temporary mutation edit and its revert.

### STEP 1: DOMAIN-ENGINEER

Use the domain-engineer agent. Paste finding D1 and rulings 4 and 7 in full below. The agent must:

- **Fix D1:** the core DOI format rejects every Unicode whitespace and control character, not only ASCII spaces. Add tests, including for the em space, the no-break space, a tab, and a zero-width space.
- **Add two configuration keys,** with PROVISIONAL defaults, `${?ENV}` overrides, validation ranges, and tests:
  - the DBLP per-record byte limit (default 16 MiB);
  - the local-runner task maximum (default 2).

Run `sbt check` last and quote it verbatim.

### STEP 2: ENTITY-RESOLUTION-ENGINEER

Use the entity-resolution-engineer agent. Paste finding E1 and finding m1 (title markup) in full below. The agent must:

- **Fix E1:** a missing coauthor feature (and any other feature whose input is absent) is represented as absent, not as 0.0. Change the feature type to make absence explicit, for example an Option or a sentinel together with a presence flag. Update the step 1 contract documentation to match. Add tests showing that missing input and true zero differ.
- **Fix the title normalization:** escaped `&lt;` and `&gt;`, and their decoded characters inside titles, are kept as text, not stripped as markup. Only real markup elements are removed. Add tests.

Run `sbt check` last and quote it verbatim.

### STEP 3: BUILD-ENGINEER

Use the build-engineer agent. Paste finding B1 and ruling 2 in full below. The agent must:

- Set `Test / fork := true` for `core` and `entityResolution`, and keep `parallelExecution := false`.
- Change nothing else.

Run `sbt check` last and quote it verbatim.

### STEP 4: HADOOP-ENGINEER

Use the hadoop-engineer agent. Paste the step 1 to 3 reports, the code-reviewer's M1 to M5 and m1 to m9 findings and Q2, and rulings 3 to 10 in full below. The agent must:

1. **Fix the DBLP reader (M1, M2, M3).**
   - Record detection ignores XML comments, CDATA sections, and processing instructions.
   - A self-closing record element with attributes is one complete record.
   - End tags with whitespace before `>` are recognized.
   - J01 output must not depend on split size. Prove it by running J01 on the same input with at least three different split sizes and showing identical logical output.
2. **Fix M4 and M5.** Reject excerpts are truncated by code points (and grapheme-safe where practical) to satisfy the core length limits. No job aborts on a single bad input: every unparseable key or record in J02, J03, J05, and J06 becomes a RejectRecord with a counter.
3. **Fix m1 to m9.**
   - Use the core ID parsers for ORCID and OpenAlex IDs in J02; do not reimplement them.
   - Add the feature-set version to candidate provenance.
   - Bound J07 reducer memory, or stream it.
   - Correct JOBS.md and the Scaladoc so they match the code.
   - Read the two new configuration keys from step 1.
   - Implement ruling 10: a run manifest with per-output content digests. The pipeline never reports or reuses output of a job it did not run in this invocation.
4. **Regenerate J06** with the step 2 feature change.
5. **Test each fix.** Add tests that fail on the old code, proven by a temporary mutation edit made and reverted with the Edit tool and named in the report.

Run `sbt check` last and quote it verbatim. Then run the local bounded pipeline twice, and report the counters, the J01 split-size evidence, and the determinism result.

### STEP 5: INFRA-ENGINEER

Use the infra-engineer agent. Paste finding I1 in full below. The agent must:

- **Fix I1:** snapshot dates become validated parameters, given by environment-variable name and checked for the YYYY-MM-DD format, never constants in the S3 prefixes.
- **Make the script executable** with `chmod +x scripts/emr-smoke-run.sh`. This is a mode change, not a content edit.
- **Keep the script dry-run only,** with no AWS call of any kind.

Run `bash -n` and a dry run, and quote both.

### STEP 6: TEST-ENGINEER

Use the test-engineer agent. Paste the step 4 report in full below. The agent must:

- **Convert the defect tests:** every `.fail` defect test whose defect step 4 fixed becomes a normal passing test.
- **Add regression cases** for:
  - comments and CDATA inside and around records;
  - self-closing records with attributes;
  - end tags with whitespace;
  - a reject excerpt of emoji;
  - unparseable keys in J03, J05, and J06;
  - a DOI with a Unicode space;
  - a missing coauthor feature versus a true zero;
  - escaped angle brackets in titles;
  - split-size independence of J01.
- **Leave unfixed defects marked.** Any defect still unfixed stays `.fail`, with its owner named.

Run `sbt check` last and quote it verbatim with test counts.

### STEP 7: CODE-REVIEWER

Use the code-reviewer agent. Paste the step 1 to 6 reports, the Session B findings, and the human rulings in full below.

Review the repair-04 changes adversarially and read-only. Verify every candidate finding against the actual files before reporting it. Check:

1. **Every listed finding is fixed,** with a test that fails on the old behavior.
2. **The DBLP reader** is now split-size independent. Try to construct a new boundary input (nested comments, CDATA containing record-like text, attributes containing `>`, entity references in tags) that breaks it.
3. **No job can abort on one bad input.**
4. **Missing features are distinguishable from zero** throughout J06 and the feature contract.
5. **The run manifest** prevents stale-output reporting.
6. **Configuration:** the new keys exist and nothing is hardcoded.
7. **Process:** no guard workaround, every change made with Edit or Write, and the tools are named.

For each finding give severity, file and line, failure input, impact, and owner. Return APPROVE or REQUEST_CHANGES. Do not edit any file.

## Rerun evidence

(Appended by the human after the repair run.)

## Human ruling during the run (2026-11-14): .fail defect tests
- Step 1 hit a mechanical block: the D1 fix made test-engineer's .fail test
  (UnicodeAdversarialSuite.scala:254-256) pass, so sbt check failed. Options B and C
  (test-engineer first; or allow red checks until step 6) cannot work, because the Stop hook
  does not let an agent finish after a source edit until sbt check passes.
- Ruling: after each fixing step (1, 2, 4), test-engineer converts exactly the .fail tests that
  step's fixes made pass (steps 1a, 2a, 4a). Its passing sbt check is the green check for the
  fixing step, so the fixing agent is not rerun. A converted test that still fails goes back to
  the fixing agent. Step 6 keeps its regression cases and converts any remaining .fail tests.

## Human ruling during the run (2026-11-15): step 4a scope
- After step 4, seven tests under tests/** failed: six .fail tests that step 4 fixed, and
  RepeatedRunsSuite.scala:162-169, which asserted that a rerun reuses earlier output. Ruling 10
  forbids that reuse.
- Ruling: step 4a (test-engineer) converts the six tests and rewrites RepeatedRunsSuite:162-169.
  A rerun into an existing run's output is refused (IllegalStateException), with the original
  outputs and digests unchanged. Step 4a also keeps or adds the gate test that two runs with
  separate attempts produce matching per-output digests. Ruling 10 is not reinterpreted.

## Human ruling during the run (2026-11-15): after step 4a
- Step 4a: sbt check green (hadoop 73, core 141, entityResolution 84, tests 38). Six defect tests
  converted, RepeatedRunsSuite rewritten for ruling 10. New defect: rawHash for J01/J07 duplicate
  rejects hashes derived JSON containing the run ID (RepeatedRunsSuite.scala:381, kept .fail).
- Rulings:
  1. rawHash goes to hadoop-engineer (step 4c): the hash of the raw source record text,
     attempt-independent.
  2. Item 3 reading accepted: across attempts only the run ID text may be masked, and each
     attempt's records must carry their own run ID. After 4c, the rawHash mask is removed
     (step 4d).
  3. The feature-set version is bumped to mf-v2 (step 4b, entity-resolution-engineer), because E1
     changed feature semantics.
  4. build-engineer's build.sbt comment rewrite is accepted, subject to the step 7 review.
  5. The feature-set version in Provenance.modelVersion is accepted as an interim measure.
     Carried to Phase 5: MatchCandidate needs a dedicated feature-set version field, because
     modelVersion will hold the LLM adjudication model.


cat >> docs/agent-runs/phase-04/repair-04.md <<'EOF'

## Human ruling during the run (2026-11-15): step 4b
- Step 4b: the mf-v2 bump was done (MatchFeatures.scala, Edit tool). sbt check failed on
  hadoop-owned tests that assert the literal "mf-v1" (PipelineSuite.scala:58, :310;
  JobsIntegrationSuite.scala:372), and on JOBS.md lines 16, 19 and 104. Returned BLOCKED-ON
  hadoop-engineer.
- Ruling: folded into step 4c. Hadoop tests assert against MatchFeatures.FeatureSetVersion
  instead of a literal; JOBS.md says mf-v2; a search for any remaining "mf-v1" in modules/hadoop
  is reported. Step 4c's passing sbt check supersedes step 4b's.
- Lesson for future work orders: a version bump owned by one agent but asserted in another
  owner's files needs a paired step. Tests reference the owner's constant, not a literal.

## Human ruling during the run (2026-11-15): step 6
- Step 6 (test-engineer): sbt check green (363 passed). New defect: Rejects.fitChars can cut an
  excerpt or detail inside a ZWJ emoji sequence or skin-tone pair, contrary to the documented
  promise. Six tests kept .fail (UnicodeAdversarialSuite.scala :312, :317, :322, :326, :389,
  :439).
- Ruling: fixed now rather than carried, so no .fail tests remain to block later steps. Step 6a:
  hadoop-engineer makes truncation grapheme-safe, with a mutation proof. Step 6b: test-engineer
  converts the six tests, and its green check supersedes 6a's.

## Rerun evidence (appended 2026-11-15)
Steps 1-6b complete. Defect-test conversions: steps 1a, 2a, 4a, 4d, 6b. Final sbt check (6b):
366 passed (hadoop 81, tests 60, core 141, entityResolution 84), verifyHadoopClasspath OK,
verifyPlatformPin OK, no .fail tests remaining. Step 7 code-reviewer: APPROVE (minor H1-H5,
D1-new, D2, T1; questions Q1-Q4; dispositioned in human-gate.md). Human-run evidence:
pipeline-human.log (attempt 4), sbt-check-human.log (sbt clean check, 366 passed).
