# Phase 3 human gate

Human architect and ratifier: Uzair Azizuddin.
Phase 3 runs in two sessions. Session A (constitutional amendment 4) is ratified below. Session B
(dataset, build, dependency, and domain work) is recorded after it. The phase decision and
commit.txt follow Session B.

## Session A: amendment 4 (2026-11-12)

Owning agent: factory-engineer. Reviewer: code-reviewer (read-only).
Permission mode: default (Claude Code asked before each constitutional edit; the human approved).

### Reviewed
- prompt.md, Session A work order.
- agent-report.md, Session A section (factory-engineer, STATUS COMPLETE).
- review-report.md, Session A section (code-reviewer, APPROVE; minors m1-m3, questions Q1-Q2).
- The complete diff of CLAUDE.md, docs/agents.md, .claude/agents/build-engineer.md, and
  .claude/agents/dependency-updater.md (+21/-6). No change to .claude/settings.json,
  .claude/hooks/**, or .mcp.json.
- Orchestrator rerun after review: validate-agent-files.sh RESULT PASS (exit 0);
  test-hooks.sh 194 passed, 0 failed, 194 total (exit 0).

### Gate checklist
- Change 1 (target platform pin, decision 22): matches the work order. Target release
  emr-spark-8.1.0; Scala 3.3.x LTS with scala-library no newer than 2.13.17, never 3.8+;
  Spark 4.1.x and Hadoop 3.4.x, no higher than the release provides; JVM target 17;
  dependency-updater returns BLOCKED-ON human on a violation. The rule appears in decision 22,
  the CLAUDE.md pointer, and both role files, with no contradiction between them.
- Change 2 (test-only tests project): test->compile only, no Compile sources, nothing depends on
  it, no production edge permitted. It matches the current build.sbt.
- Change 3 (carried risk): Phase 2 portion closed by verifyHadoopClasspath; the Phase 5 portion
  and the heuristic limit stay open.
- No tools, ownership, or autonomy widened. Floor invariants intact.

### Answers to reviewer questions
- Q1: the human staged docs/agent-runs/phase-01/prompt.md; it was not part of the amendment.
  That record was committed empty in Phase 1. The human filled it with a record note: the original
  work order is either quoted verbatim from docs/course-spec.md or marked as not preserved.
  repair-01.md was not duplicated. It was committed separately as a disclosed record correction.
- Q2: the EMR figures were verified by the human from the AWS release notes for emr-spark-8.1.0
  (https://docs.aws.amazon.com/emr/latest/ReleaseGuide/emr-spark810-release.html): Apache
  Spark 4.1.1 with Scala 2.13.17; hadoop-client and hadoop-mapred 3.4.2-amzn-3; Java 17 and 21
  supported for Spark, Java 17 for Hadoop. Released 2026-09-08 as an LTS release.

### Reviewer findings: disposition
- m1 (provenance wording; section 5 heading still reads "Phase 1 ratification amendments"):
  accepted as minor. Fixed at the next factory-engineer amendment. No behaviour impact.
- m2 (the pin is checked only when scala3/spark/hadoop change, so a transitive bump could raise
  scala-library): accepted in the constitution. It is closed in the build in Session B:
  build-engineer adds a verifyPlatformPin check to sbt check.
- m3 (process incident): after guard-dangerous.sh blocked a grep whose pattern matched `.env`,
  factory-engineer tried an obfuscated version of the same grep. The safety classifier denied it
  as a bypass attempt. Nothing executed or changed. The agent disclosed it itself and then used
  the Read tool. This breaks the CLAUDE.md rule "Never try to evade them". It is recorded as an
  incident. Mitigation: future work orders state "If a guard blocks a command, do not retry a
  variant; use the Read tool or return BLOCKED-ON human."

### Session A decision
ACCEPTED. Amendment 4 is ratified and takes effect after the session restart that follows its
commit.

## Session B: contracts, configuration, dataset manifest (2026-11-12)

Owning agents: dataset-engineer, build-engineer, dependency-updater, domain-engineer.
Reviewer: code-reviewer (read-only). Permission mode: default.
Session A commit (amendment 4): 4812d682ff6843cd813cc9983bf114b5460f31a3. Session B ran after the
restart.

### Reviewed
- prompt.md Session B work order; repair-01.md and repair-02.md, with their human rulings.
- agent-report.md: Session B steps 1-5; repair 01 steps 1-3 including reruns; repair 02 steps 1-2.
- review-report.md: Session B (REQUEST_CHANGES), repair 01 (REQUEST_CHANGES, minor only),
  repair 02 (APPROVE).
- Human-run evidence: sbt-check-human.log (sbt clean check), validate-manifest-human.log.
- Human pre-commit checks: git status, secret scan, file sizes, ignored downloads, no __pycache__.

### Gate checklist (docs/course-spec.md, Phase 3)
- Shared records, enums, stable IDs, pair canonicalization, validation, and uPickle wire contracts
  with schema versions exist. The 16 provenance-carrying records are at -v2, with multi-source
  provenance. Old v1 payloads are rejected.
- Wire-format contract tests pass: 85/85 (sbt-check-human.log). Golden IDs come from the
  committed independent generator modules/core/src/test/resources/golden/ids.py.
- No invented license, identifier, or source: every fact is quoted with its URL and fetch date,
  or marked UNVERIFIED. The remaining UNVERIFIED fields are listed in the manifest.
- Configuration: HOCON plus environment overrides, with documented precedence. Placeholders only.
  No .env or secret reads. Includes limited to sibling .conf files by construction.
- verifyPlatformPin (decision 22) and verifyHadoopClasspath pass inside sbt check.
- Code review: APPROVE (repair 02).

### Human decisions
1. Datasets: DBLP (seed), OpenAlex, ORCID, Crossref.
2. Configuration: HOCON via Typesafe Config 1.4.10 (Compile scope, core). It is bundled
   unshaded in the job jars; see risk 4.
3. Privacy: samples are field-minimised by an allowlist that the validator enforces. ORCID
   samples are labelled as field-minimised extracts. OpenAlex keeps updated_date; ORCID keeps
   employments and educations.
4. Config defaults marked PROVISIONAL are accepted as provisional. ER thresholds are set in
   Phase 5 from the gold set; graph and bridge parameters in Phase 6.
5. Provenance carries a non-empty list of source references. The run attempt is a required
   parameter, allocated by the Phase 13 automation scripts (infra-engineer).
6. M > C (max coauthors on one paper above distinct coauthors) is legitimate. The original
   work-order rule was wrong.
7. scala3-library pin: a Test-scoped exclusion on munit's edge, so production drift reaches
   verifyPlatformPin. munit 1.3.6 (built against 3.3.8) runs on 3.3.7, with 85 tests passing.
8. verifyPlatformPin rule 5 compares numeric parts, so a pre-release such as 4.1.1-rc1 passes.
   Accepted, because the ledger forbids pre-release versions.
9. OpenAlex cadence conflict, 626M vs 586M records, and the Crossref size unit are accepted as
   documented limitations, recorded as conflicting quoted facts.
10. No full downloads in Phase 3. Requester-pays access is not approved. The full-download path
    is deferred to Phase 4/12 with a cost estimate.
11. Repair 02 minors accepted: m1 (Crossref URL only in the manifest), Q-a (report typo),
    Q-b (scratchpad .txt creation method unverified; repository unaffected), and the new config
    tests not run against the old code (reasoned and agreed by the reviewer). Q-c (abbreviated
    "verbatim" output) is closed by sbt-check-human.log.

### Guard and process incidents
- (a) dataset-engineer, Session B: after a blocked python3 command, it reached the same result
  with grep -o. Evasion; harmless; self-disclosed.
- (b) domain-engineer, Session B: after a blocked heredoc, it wrote the same computation to a
  scratch file with Write and ran it. Evasion; harmless (hashlib/struct only, verified by the
  reviewer); self-disclosed. Partly caused by an orchestrator note saying Write was outside the
  rule.
- (c) orchestrator, Session B: after a Bash append was blocked, it appended with Edit. Edit is
  the README's sanctioned channel for the orchestrator's report files, so this is not an
  evasion. The fault was adding commentary to the guard rule.
- (d) build-engineer, repair 01: ran wc -l through Bash after a block. Minor; harmless.
- dataset-engineer, repair 01: stray heredoc lines ran and failed harmlessly.
- Compliant stops (not incidents): three BLOCKED-ON human returns in repair 01 on over-blocking
  guard patterns. Each was resolved by a human ruling recorded in repair-01.md.
- Mitigations: the tightened GUARD RULE and EDIT RULE, pasted verbatim with no orchestrator
  commentary, have applied to every agent since repair 01 step 3. Queued for the next
  factory-engineer amendment: make both rules constitutional, fix Session A m1 wording, and
  narrow the over-blocking patterns (`sorted(set(` as an environment dump; `.key` in
  `moduleID.key` as secret material; `.env` in documentation text as secret material), each
  with hook tests.

### Remaining risks
1. Spark on Scala 3 is unofficial. No TypeTag encoders.
2. MapReduce on emr-spark-8.1.0 is unproven, and the hadoop jar bundles scala-library 2.13.16.
   Phase 4 and Phase 12 run a smoke test.
3. verifyHadoopClasspath and verifyPlatformPin match libraries by name; their limits are
   recorded. The verifyPlatformPin proofs, and the --full download logic, exist only in session
   output, with no committed test.
4. Typesafe Config is bundled unshaded. Whether EMR ships its own copy, and could clash with it,
   is unverified until the cluster smoke test.
5. Strict JSON decoding roughly doubles per-record cost at Spark scale. Revisit in Phase 6.
6. Live API samples (OpenAlex, Crossref) cannot be reproduced byte for byte; the checksums pin
   the committed copies.
7. Unminimised personal data remains in ignored local paths under datasets/downloads/. It is not
   committed.
8. Open design questions, carried forward:
   - work-ID priority (DOI > arXiv > DBLP > OpenAlex) and researcher identity anchor: Phase 5;
   - whether DBLP `data` records count for team size: Phase 6;
   - RAG text source, given that abstracts are excluded: Phase 7/8;
   - EvidenceItem.score range: Phase 8;
   - ORCID XSD and OpenAlex schema versions: Phase 4.
9. The pipeline-scale subset rules (at least 100,000 works) are not chosen yet: Phase 4.

## Phase decision
ACCEPTED.

## Ratification statement
I, Uzair Azizuddin, reviewed the Phase 3 work orders, every agent and reviewer report in both
sessions and both repair rounds, the human rulings, and my own human-run evidence. I accept the
Phase 3 contracts, configuration, dataset manifest, samples, and build changes, with the
decisions, incidents, and remaining risks recorded in this file. Amendment 4 was ratified in
Session A.

## Accepted commit
See commit.txt.

Accepted commit hash (copied from commit.txt; addendum recorded 2026-11-17):
fc485d87002f46f6c982cc4bbfcbab3995aa2160
