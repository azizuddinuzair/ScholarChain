# Phase 14 step 0: review report

Work order: docs/agent-runs/phase-14/prompt-step0.md. Orchestrator: main session, 2026-11-23.

## Step 2: code-reviewer

NOT RUN. Step 1 (dataset-engineer) ended with STATUS: BLOCKED-ON, BLOCKED-ON OWNER: human (see
docs/agent-runs/phase-14/agent-report.md). The orchestrator procedure says: "BLOCKED-ON ... human: stop". So no
code-reviewer report exists for this run, and nothing in this file is quoted from one.

Phase 11 (docs/agent-runs/phase-11/prompt.md) was not started. The human's launch instruction said to stop if step 0
ended BLOCKED.

# Repair 01

Repair record: docs/agent-runs/phase-14/repair-01.md. Orchestrator: main session, 2026-11-23.

Orchestrator note: the first step B launch was stopped by the orchestrator before it reported, because its prompt gave
the two prior reports as a file reference instead of pasting them (section 1, orchestrator protocol). It was relaunched
in a fresh context with both reports pasted in full. The report below is from the relaunch.

## Step B: code-reviewer (final report, verbatim)

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: docs/agent-runs/phase-14/repair-01.md, repair step B. This is step 2 of docs/agent-runs/phase-14/prompt-step0.md: one read-only review round of the repaired step 1 work.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none. I used only Read, Grep and Glob, on these files:
- /home/rezas/ScholarChain/datasets/scripts/lib/dblp_slice.py
- /home/rezas/ScholarChain/datasets/scripts/slice-dblp.sh
- /home/rezas/ScholarChain/datasets/scripts/test-dblp-slice.sh
- /home/rezas/ScholarChain/datasets/scripts/tests/test_dblp_slice.py
- /home/rezas/ScholarChain/datasets/scripts/tests/fixtures/dblp-slice-fixture.xml
- /home/rezas/ScholarChain/datasets/dataset-manifest.yaml (lines 1-145)
- /home/rezas/ScholarChain/datasets/scripts/lib/validate_manifest.py (check_slices)
- /home/rezas/ScholarChain/datasets/scripts/common.sh (helpers)
- /home/rezas/ScholarChain/scripts/run-bounded-pipeline.sh (lines 140-184 plus the slice and DTD references)
- /home/rezas/ScholarChain/config/scholarchain.conf (recordTypes, maxRecordBytes)
- /home/rezas/ScholarChain/.gitignore

TEST RESULTS: All evidence comes from the owner's report. I can run nothing.
- Fixture tests: the step A report shows `bash datasets/scripts/test-dblp-slice.sh` giving "Ran 14 tests in 3.707s / OK". That was after one test was rewritten; the first run was 13 ok, 1 FAIL.
- `sbt check`: last observed PASS in the first step 1 report (2026-11-23 21:47:56: verifyHadoopClasspath OK, markTestRun updated). Since then only a Python test and the YAML manifest under datasets/** changed. sbt does not build or test those, and the repair record allows skipping sbt check in that case.
- Verdict on evidence: it is enough for this change. The required tests ran and their output was observed and pasted.

VALIDATION RESULTS:
Verdict: APPROVE. There are no critical or major findings. The three minor findings below are left to the owner and the human gate.

Work-order criteria, each checked against the files:
- Files the script expects: met.
  - scripts/run-bounded-pipeline.sh:171 defaults to datasets/downloads/dblp/release-${SNAPSHOT}/slices/dblp-${SNAPSHOT}-works-${WORKS}.xml.
  - slice-dblp.sh:63-77 writes exactly that path for snapshot 2026-11-01.
  - The DTD is supplied the same way the local runs do it: the script uploads datasets/samples/dblp/dblp.dtd (run-bounded-pipeline.sh:159, 242). The wrapper also copies the DTD next to the local slice (slice-dblp.sh:80-83).
  - The outputs are gitignored (.gitignore:58 `datasets/downloads/`).
  - No change to scripts/** was needed.
- Determinism: met.
  - The output depends only on the input bytes, N and the types. There is no timestamp or environment value in the output (dblp_slice.py:266-278).
  - Covered by the tests: same bytes from .xml and .gz input, and at 1 MiB and 7-byte chunk sizes (test_dblp_slice.py:136-144).
  - On real data, a second 10000 run gave the same SHA-256 (observed in step A).
- Exact counts: met.
  - The tool stops at exactly N (dblp_slice.py:276), checks the expat-parsed counts against the selection before the rename (lines 285-290), and exits 3 with no output when fewer than N records exist.
  - grep -c on the real slices gave 10000 and 50000 (observed). The per-type counts in the manifest match the step A output.
  - The default types equal config recordTypes (scholarchain.conf:286), and a test guards against drift (test_dblp_slice.py:226-230).
- Well-formed output: met. Expat is run with the DTD resolved and the root must be dblp (dblp_slice.py:205-237). Prolog and records are byte-for-byte copies; test_dblp_slice.py:118-125 checks the whole file exactly.
- Bounded memory: met.
  - Decompression is capped by max_length (dblp_slice.py:88).
  - The buffer is compacted between records (lines 129-134).
  - The record size is capped at 16 MiB (lines 186-199), equal to maxRecordBytes.
  - The wrapper sets `ulimit -v 1048576` (slice-dblp.sh:87), and both real runs succeeded under it.
  - A test on about 120 MB of decompressed input requires peak RSS under 96 MiB with a 1 GiB RLIMIT_AS (test_dblp_slice.py:232-260). A tool that loaded the whole input would fail that test.
- Manifest entries: met.
  - dataset-manifest.yaml:114-136 has the selection rule, input, records, records_by_type, sha256, bytes, command, validation and limitations for both slices. The values match the observed step A output.
  - The one value nobody counted (the total accepted records in the prefix) is labeled UNVERIFIED (line 128), as R3 requires.
  - validate_manifest.py:258-289 recomputes the SHA-256 and size when the file is present; the validator result was PASS (observed).
- Ownership: met. Every changed file is under datasets/** (dataset-engineer). No scripts/**, infra/**, config/** or constitutional path was touched (git status snapshot plus the report).
- Security: met. No network calls, no subprocess other than the tool under test, no credential use. Writes go only to gitignored datasets/downloads (assert_allowed_out_dir, common.sh:29-37) and to test temporary directories.

Findings (owner: dataset-engineer for all three)
- m1 (minor) /home/rezas/ScholarChain/datasets/scripts/lib/dblp_slice.py:157-177. A truncated prefix that ends inside a record's start-tag name is reported as malformed input (exit 4) instead of "not enough records" (exit 3).
  - Failing input: a prefix whose decompressed bytes end with `...</book>\n<artic`, or with just `<`, when N is larger than the number of complete records.
  - Mechanism: at EOF, START_RE.match fails on the fragment. The fallback at line 170 only tolerates a partial `</dblp>`, so the code raises SliceError(4, "unexpected top-level content").
  - Impact: no wrong output is ever written. But the diagnosis is wrong in the R2 case: "need a longer prefix" shows up as "malformed input". The odds are about the length of a tag name in a few hundred bytes per record. It did not affect the two slices produced.
- m2 (minor) /home/rezas/ScholarChain/datasets/scripts/tests/test_dblp_slice.py:154-187. Two cases have no test:
  - The rewritten truncation test uses seven cut points, and none is forced to land inside a start-tag name, so m1 is never exercised.
  - /home/rezas/ScholarChain/datasets/scripts/slice-dblp.sh has no test of its own: the refusal on a DTD SHA-256 mismatch (line 72), the refusal of an input not named for the snapshot (lines 66-69), and the .sha256 sidecar (line 90). The successful paths did run on real data.
  - Impact: a regression in these refusals would go unnoticed.
- m3 (minor) /home/rezas/ScholarChain/datasets/scripts/lib/validate_manifest.py:283-289. When a slice file exists but its sha256 or bytes value is UNVERIFIED (not a 64-hex string, or not an int), the validator prints "ok slice ..." without checking anything.
  - Failing input: a manifest entry with sha256: "UNVERIFIED: ..." and the file present.
  - Impact: misleading PASS wording. It has no effect today, because both entries now hold real values.

Questions (not verified, so not findings)
- q1. The step A report says the old truncation test failed because of how the test built its input, not because of the tool. I cannot confirm this: the test file is untracked, so the old version cannot be recovered. My reading of the code found no path where a complete last record is dropped from a truncated gzip input: flush() runs at the end (dblp_slice.py:101), and the end-tag search covers the whole buffer. The new test compares the tool against an independent zlib oracle at real compressed cut points and requires at least two cuts inside the records. I consider it a sound replacement, not a weakened assertion.

ASSUMPTIONS:
- "Record types the Hadoop reader accepts" means pipeline.dblp.recordTypes (config/scholarchain.conf:286), as the owner assumed.
- The observed outputs pasted in the step A report are accurate. I cannot rerun them.

RISKS:
- Representativeness, for the human gate. This is not a code defect: the tool implements the rule the work order mandates. The 10000 slice is incollection=9947 and book=53, with no article or inproceedings. The 50000 slice has 3 articles and 472 inproceedings. Bounded EMR runs on these slices may give near-empty coauthorship graphs and ER candidate sets, and elasticity results may not carry over to the real record mix. Changing the selection rule is a human decision on the work order.
- No Hadoop job has read these slices yet. Compatibility with the reader is inferred from the structure being preserved byte for byte.
- Process: step A ran read-only commands beyond the exact R1 list (`cat` of the .sha256 files, `git check-ignore`, and sha256sum, wc, head and tail inside the step 5 loop). They were disclosed, and they belong with the R5 incident record.
- Claim not directly observed: the manifest says the 10000 slice's records are exactly the first 10000 records of the 50000 slice (dataset-manifest.yaml:127). It follows from the construction, but no command compared the two files.

MANUAL ACTION REQUIRED:
- Human: decide whether first-N-in-file-order slices are acceptable for the Phase 14 EMR runs, given the representativeness risk.
- Human: after committing datasets/**, replay `AWS_PROFILE=dryrun-noop bash scripts/run-bounded-pipeline.sh --dry-run --works 10000 --hadoop-only` (R4).
- Human: record the off-list read-only commands with the R5 incident.
- Optional: route m1 to m3 to dataset-engineer in a later repair.

BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: The orchestrator appends this review to docs/agent-runs/phase-14/review-report.md under "# Repair 01" using the Edit tool. Then comes the human gate for Phase 14 step 0: decide on the representativeness risk, commit datasets/**, and replay the dry run.

# Amendment 8

Work order: docs/agent-runs/phase-14/prompt-amendment-08.md. Orchestrator: main session, 2026-11-24.

## Step 2: code-reviewer (final report, verbatim)

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: docs/agent-runs/phase-14/prompt-amendment-08.md, step 2 (one read-only review round of constitutional amendment 8, Hadoop target release)
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none. I have no shell. I used only Read and Grep on /home/rezas/ScholarChain/CLAUDE.md, /home/rezas/ScholarChain/docs/agents.md, /home/rezas/ScholarChain/project/Versions.scala and /home/rezas/ScholarChain/.claude/agents/*.md.
TEST RESULTS: I was given the factory-engineer's observed output: validate-agent-files.sh "RESULT: PASS" with exit 0; settings.json and .mcp.json parsed OK; test-hooks.sh "392 passed, 0 failed". This change touches only CLAUDE.md and docs/agents.md, which are docs-only under decision 24, so this evidence is enough. No sbt check is needed because no source, config or prompt file changed.
VALIDATION RESULTS:
Verdict: APPROVE. No critical or major findings.

I checked each claim against the files:
1. The amended decision matches the evidence.
   - /home/rezas/ScholarChain/docs/agents.md:155 names two targets: emr-7.14.0 for Hadoop MapReduce (Hadoop 3.4.2, Java 17) and emr-spark-8.1.0 for Spark (Spark 4.1.1, scala-library 2.13.17, Java 17). This matches the work order's step 1 item 1.
   - Line 156 records the evidence: the date and time (2026-11-23 21:57), the Region (us-east-2), the four applications in emr-spark-8.1.0 with their versions, emr-7.14.0 with Hadoop 3.4.2 and Spark 3.5.8, emr-7.13.0 with Hadoop 3.4.2, and emr-7.12.0 with Hadoop 3.4.1. It also states that the amendment 4 assumption was wrong. All of this matches the work order's source text.
   - Line 157 keeps the Scala rule (3.3.x LTS, scala-library no newer than the Spark release provides, never 3.8+), now tied to the Spark target release.
   - Line 158 sets the caps: spark 4.1.x up to 4.1.1, and hadoop 3.4.x up to 3.4.2. Both are correct.
   - Lines 159-160 (JVM target and Verification duty) are unchanged.
2. Amendment 8 is recorded in the section 5 introduction at docs/agents.md:131, with "adds no numbered decision and changes no owner".
3. CLAUDE.md:46 now names both releases and points to decision 22. The edit is in territory, because the work order allows CLAUDE.md "only if it names the target EMR release", and it did.
4. No other rule or owner changed.
   - The only places in CLAUDE.md and docs/agents.md that mention an EMR release or the Spark/Hadoop pins are CLAUDE.md:46 and docs/agents.md:131 and 154-160.
   - I compared the current files with the pre-edit text loaded at session start. Section 3 rows, the catalog, decisions 1-21, 23 and 24, and sections 6-10 read the same.
5. The Versions.scala claim is correct. /home/rezas/ScholarChain/project/Versions.scala:14 has scala3 = "3.3.7", line 17 has spark = "4.1.1", and line 18 has hadoop = "3.4.2". All three satisfy the amended rule, so dependency-updater has nothing to do.

Minor findings (not blocking):
- m1 (minor, owner dependency-updater): stale comments in /home/rezas/ScholarChain/project/Versions.scala.
  - Line 16 still says "Cluster-provided runtime (Amazon EMR emr-spark-8.1.0)" for both spark and hadoop.
  - Lines 12-13 mention only emr-spark-8.1.0.
  - Impact: anyone reading the file could again think Hadoop comes from emr-spark-8.1.0. Nothing breaks. The step 1 report already flags this.
- m2 (minor, owner factory-engineer, for a later amendment): /home/rezas/ScholarChain/.claude/agents/dependency-updater.md:36 still says "the release notes of the target EMR release", singular.
  - Concrete case: a hadoop bump proposal could be checked against the emr-spark-8.1.0 notes, which list no Hadoop at all. Decision 22 at docs/agents.md:158 now names the right release for each library, and the role file defers to decision 22, so the gap is wording only.
  - It is outside this work order's territory, so no change is required now.

Question (not a finding): emr-7.14.0 provides Spark 3.5.8. I believe that build uses its own Scala 2.12 or 2.13 library, but I have not checked this against any file. Whether the Scala 3.3.7 hadoop job jar runs correctly against that cluster classpath is not covered by decision 22. The step 1 report already routes this to hadoop-engineer and build-engineer for checking before the Phase 14 EMR run.

Ownership: CLAUDE.md and docs/agents.md are factory-engineer's, so there is no violation. The other dirty files in git status, under datasets/** and elsewhere, came before this step and are not part of the amendment 8 diff.
ASSUMPTIONS:
- I could not run git diff. "No other change" rests on Grep, targeted Reads, and a comparison with the pre-edit CLAUDE.md and docs/agents.md text loaded at the start of my session.
- I accept the EMR release contents as the human's own checks quoted in the work order. "Java 17 on emr-7.14.0" comes from the work order's wording, not the quoted check, as step 1 also disclosed.
RISKS:
- Infra under infra/** and scripts/** may still use emr-spark-8.1.0 for MapReduce runs. I did not inspect this; the owner is infra-engineer.
- The Scala runtime compatibility of the hadoop jar on emr-7.14.0 is unverified; the owners are hadoop-engineer and build-engineer.
- m1 and m2 above.
MANUAL ACTION REQUIRED: The human reviews the diff, ratifies amendment 8, commits, and restarts the session. Optionally, schedule follow-ups for m1 (dependency-updater), m2 (factory-engineer), the infra check (infra-engineer) and the hadoop jar runtime check (hadoop-engineer, build-engineer).
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: The orchestrator appends the step 1 and step 2 reports under "# Amendment 8" in docs/agent-runs/phase-14/agent-report.md and review-report.md using the Edit tool. Then human ratification and a session restart.
