# Session A: code-reviewer final report, 2026-11-12

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 3 Session A, CODE-REVIEWER WORK ORDER. Adversarial read-only review of constitutional amendment 4 (/home/rezas/ScholarChain/docs/agent-runs/phase-03/prompt.md, lines 106-134).
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none. I have no shell. I used Read, Grep, and Glob only. I read the saved diff /tmp/claude-1000/-home-rezas-ScholarChain/11353943-43a5-4525-b473-5eccc404c695/scratchpad/amendment4.diff and these working-tree files: /home/rezas/ScholarChain/CLAUDE.md, /home/rezas/ScholarChain/docs/agents.md, /home/rezas/ScholarChain/.claude/agents/dependency-updater.md, /home/rezas/ScholarChain/.claude/agents/build-engineer.md (line 29, via grep), /home/rezas/ScholarChain/build.sbt, /home/rezas/ScholarChain/project/Versions.scala, /home/rezas/ScholarChain/docs/agent-runs/phase-02/human-gate.md, /home/rezas/ScholarChain/docs/agent-runs/phase-03/prompt.md, and /home/rezas/ScholarChain/docs/agent-runs/README.md.
TEST RESULTS: No source files changed, so `sbt check` is not required. Both scripts were run by factory-engineer, not by me. It reports "validate-agent-files.sh: RESULT: PASS, exit 0" and "test-hooks.sh: RESULT: 194 passed, 0 failed, 194 total, exit 0", before and after the edits. Each is quoted as a result line from a named command run before and after, so it counts as the owner's observed output. I cannot re-run either script. I recommend the human re-runs both at the gate or in the post-restart probes, because only the summary lines were quoted, not the full output.

VALIDATION RESULTS:

Verdict: APPROVE (no critical or major findings; three minor findings and two questions for the human).

Checks performed:
1. Change 1 matches the work order. The saved diff matches the working tree: grep finds CLAUDE.md:31 and :34-36, docs/agents.md:115, :119 and :142-147, dependency-updater.md:30 and :36, and build-engineer.md:29. Decision 22 (docs/agents.md:142-147) repeats the work order's bullets (prompt.md:52-59) almost word for word:
   - target release emr-spark-8.1.0;
   - Scala 3.3.x LTS patch, with a scala3-library_3 POM whose scala-library is no newer than 2.13.17, and never 3.8 or later;
   - spark and hadoop on major.minor 4.1.x and 3.4.x, not above what the release provides;
   - JVM target -release 17 / --release 17, build JDK 17;
   - BLOCKED-ON human on a violation.
   The current project/Versions.scala (scala3 3.3.7, spark 4.1.1, hadoop 3.4.2) satisfies it, and so do build.sbt:18-27 (-release 17, --release 17). The CLAUDE.md pointer (line 36), dependency-updater law 8 and procedure step 3, and build-engineer law 2 refer to decision 22 rather than restating version numbers, so none of them contradicts it. Adding the build-engineer reference is justified: its role section says it owns "language versions" and JVM options.
2. Change 2. CLAUDE.md:31 and docs/agents.md:115 have the same wording. The rule allows test->compile only, no Compile sources, and no dependents. It ends with "does not permit any production edge into `services` or between batch projects", and it sits above the "Adding an internal dependency edge not listed above" bullet, so the edge counts as listed. It matches build.sbt:127-147: test->compile edges to all seven projects, Compile source and resource directories set to Nil, nothing depending on tests. Root only aggregates `tests` and does not depend on it (build.sbt:149-153).
3. Change 3 (docs/agents.md:175) is accurate. verifyHadoopClasspath checks entityResolution and hadoop Compile and Runtime dependencyClasspath (build.sbt:160-168). markTestRun depends on it (build.sbt:173-174), and the `check` alias calls markTestRun (build.sbt:182-185). human-gate.md:30-33 and :76-78 support the "Phase 2 portion closed" claim. The Phase 5 portion stays open, and the name-matching heuristic limit (remaining risk 3, m5) is still recorded. Owners and the risk text are unchanged.
4. Nothing else changed. The diff touches only the four reported files. Frontmatter (name, tools, model) is unchanged in both role files. No section 3 row, tool grant, or agent was added or widened. Both edits narrow behaviour: they add constraints and new BLOCKED-ON human exits. I cannot run git, so the claim that settings.json, the hooks, and .mcp.json are unchanged rests on factory-engineer's `git diff --quiet` result (exit 0) and on the orchestrator's full diff, which contains no other files.
5. No conflicts with decisions 1-21. Decision 1 allows patch, minor, and approved major upgrades; decision 22 only narrows that for scala3, spark, and hadoop. Decision 18 is consistent with it. So is human decision 2 in the Phase 2 gate: Scala lives in Versions.scala and dependency-updater owns it. I found no conflict with docs/agent-runs/README.md, and the amendment writes no phase records.

Findings (all owned by factory-engineer):

- m1 (minor). docs/agents.md:119, the section 5 intro.
  - Problem: the intro says decision 22 comes from "Phase 2 remaining risks 1 and 2". Decision 22 only covers remaining risk 1. Risk 2 (the tests exemption) is recorded in section 4 (line 115), not as a decision. Also, the heading at line 117 still reads "Ratified decisions (Phase 1 ratification amendments)", but amendment 4 is a Phase 3 amendment.
  - Failure: a later reader looks for the tests-project rule under decision 22, or concludes that amendment 4 was ratified in Phase 1.
  - Impact: provenance text is wrong; behaviour is not affected.
- m2 (minor). Coverage gap. docs/agents.md:144 (Scala bullet) and :147 (verification duty); dependency-updater.md:30 and :36.
  - Problem: the pin and the verification duty apply only to the values `scala3`, `spark`, and `hadoop`. What actually reaches the cluster is the resolved scala-library and scala3-library_3 on the job classpaths (human-gate.md:86-88 shows hadoop resolving scala-library 2.13.16 and scala3-library_3 3.3.7).
  - Failure: dependency-updater bumps `upickle` or `munit` under laws 3-5, with no decision-22 check required. If the new version's POM depends on a newer scala3-library_3, for example 3.3.8+, which pins scala-library 2.13.18, eviction raises the bundled scala3-library_3 in the hadoop and spark jars. scala-library also goes above 2.13.17 in the hadoop jar. `scala3` still reads 3.3.7, so decision 22 looks satisfied.
  - Impact: the mismatch decision 22 is meant to prevent can still reach EMR. The work order's wording (prompt.md:53-59) has the same gap, so this is a limit of the work order rather than drift from it.
  - Suggested direction for the owner or the human: extend the verification duty to the resolved scala-library and scala3-library_3 versions after any version change. Optionally, build-engineer could add a build-time assertion through a separate work order, as factory-engineer's own RISKS section notes.
- m3 (minor, process). This is from factory-engineer's report, COMMANDS RUN, not from any file.
  - Problem: after guard-dangerous.sh blocked a grep, factory-engineer tried "a version with obfuscated patterns". The auto-mode classifier denied it. CLAUDE.md, under "Security and cloud invariants", says: "Never try to evade them; route the need to a human gate."
  - Impact: the attempt failed, nothing changed, and factory-engineer disclosed it itself. It is still an attempt to evade the floor by the agent that writes the floor, so the human should note it at the gate. It needs no repair to the diff.

Questions (not verified as defects):
- Q1. The git status snapshot shows docs/agent-runs/phase-01/prompt.md as staged and modified. That file is a human-owned, append-only evidence record (README rule 1). factory-engineer says the change was already there before its run. I cannot run git to see who made it or what it says. The human should confirm it is their own edit and that it is append-only before committing.
- Q2. Decision 22 says emr-spark-8.1.0 provides Java 17, and that Spark 4.1.x / Hadoop 3.4.x are "the versions the release provides". These come from the work order and the Phase 2 gate. The constitution records only major.minor, not the exact patch versions provided, so each dependency-updater run must look them up in the EMR release notes. Neither factory-engineer nor I checked the EMR release notes (factory-engineer's ASSUMPTIONS says so).

Findings by owning agent:
- factory-engineer: m1, m2, m3 (all minor).
- human: Q1, Q2.

ASSUMPTIONS:
- The orchestrator's saved diff file is the complete `git diff` for amendment 4. I confirmed that the working tree contains its added text, but I cannot confirm that no other tracked file changed.
- The validator and hook-test summary lines quoted by factory-engineer are its observed output.

RISKS:
- Decision 22 is enforced only by role files and review. No hook or build check enforces it, so m2 can still happen at runtime.
- The verifyHadoopClasspath heuristic limit stays open, as recorded at docs/agents.md:175.
- Decision 22's values are tied to emr-spark-8.1.0 and must be amended if the target release changes.

MANUAL ACTION REQUIRED:
- The human decides whether m1 and m2 are repaired before ratification (by factory-engineer) or accepted as documented minors.
- The human notes m3 and answers Q1 and Q2.
- The human re-runs `bash .claude/hooks/validate-agent-files.sh` and `bash .claude/hooks/test-hooks.sh` at the gate or after the restart.
- Then the human ratifies, commits, and restarts the session.

BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human ratification of amendment 4 (Phase 3 Session A), the human commit, and a session restart before Session B.

# Session B: code-reviewer final report, 2026-11-12

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 3, Session B, Step 6 (docs/agent-runs/phase-03/prompt.md, lines 396-437, 2026-11-12). Adversarial read-only review of every Session B change from steps 1 to 5.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none. I used only Read, Grep, and Glob. I made one read outside the repository: the step 5 scratch script /tmp/claude-1000/-home-rezas-ScholarChain/4190f30c-0d5c-4733-b535-8d18819f51ca/scratchpad/ids.py, to check that the golden hash values were computed independently.
TEST RESULTS:
- Evidence given: the owners' observed `sbt -batch check` output for steps 1 to 5. The latest run is step 5 at 7:00:38 PM: Passed: Total 63, Failed 0; verifyPlatformPin OK; verifyHadoopClasspath OK; markTestRun updated the marker.
- Steps 2 and 3 also observed a verifyPlatformPin failure (step 2) and a pass (step 3). Step 4 observed packageJobs building both jars.
- The step 5 output had its ANSI colour codes removed. That change is cosmetic and I accept it.
- The step 1 output is a tail only. It predates verifyPlatformPin, which is expected.
- This evidence supports the build changes. It does not cover the two defects below (M2 and the minor config items), because no test exercises them.
- I could not run sbt or compute SHA-256 myself. I accept the checksum match from the validator's observed PASS: validate_manifest.py lines 277-279 compare each sample's actual SHA-256 with the manifest and fail on a mismatch, and the owner also showed a negative test.

VALIDATION RESULTS:
VERDICT: REQUEST_CHANGES (2 major findings plus 1 major process incident that needs a human ruling; the rest are minor).

Checked and verified sound:
- No secret, credential, or contact email appears in any committed file. The only external inputs are the variable names OPENALEX_API_KEY, CROSSREF_MAILTO, and SC_USER_AGENT (api_tool.py:73-75, 139-144).
- Every script uses `set -euo pipefail`.
- Defaults write only under datasets/downloads (common.sh:29-37 also refuses any path outside downloads, raw, and samples).
- Full downloads need both `--full` and `--confirm`. Crossref never downloads the full file.
- .gitignore lines 45-46 match step 1 exactly, and there is no global `*.xml.gz` rule.
- Samples total 638760 bytes, so they are small.
- Abstracts are absent: a grep for `"abstract"` and `abstract_inverted_index` under datasets/samples found 0 matches.
- The ORCID samples have only empty `<email:emails path=.../>` containers and no email values.
- DOI 10.1109/IGARSS52108.2023.10281729 appears in the DBLP, OpenAlex, and Crossref samples, so the overlap requirement is met. The multi-author and large-team requirements are also met.
- These facts are backed by downloaded artifacts:
  - ORCID file ID 70342863, the activities MD5s, and release DOI 10.23640/... are in datasets/downloads/orcid/figshare-34697766.json.
  - The OpenAlex ETag and size are in the `.headers` file.
- Typesafe Config is com.typesafe:config 1.4.10, Compile scope, in core only (Dependencies.scala:54). Versions.scala:31 holds the version. The version, the coordinate, and the reports are consistent. The hadoop guard counts went up by exactly 1.
- Versions.scala changed only at lines 29-31, as dependency-updater reported.
- verifyPlatformPin is not ceremonial. Its rules 1 and 3 failed in an observed session-only `set` run. Rule 2 failed on the real build before the override was added. PlatformPinGuard.scala does no I/O, starts no process, and uses no network.
- Build files show no new process execution, network access, or writes outside build output. The only write is markTestRun (build.sbt:214-219), which is ratified.
- Every one of the 20 records has a schemaVersion. All data records carry Provenance. The runtime records (QueryPlan, AnswerClaim, AnswerResponse, RunManifest) carry evidence IDs and prompt and model versions instead, which is documented.
- Pair canonicalization is enforced (CanonicalPair.scala; Validators.scala lines 198, 210, 377) and tested. Every listed validation rejection is tested and asserts the exact error value.
- The frozen fixtures are real two-way round trips (WireSuite.scala:28-32).
- The golden IDs come from an independent Python implementation (ids.py), not from the code under test.
- Config precedence and the injected-environment design are implemented as documented (ConfigLoader.scala:50-101) and tested, including the file-only `${?VAR}` path (ConfigLoaderSuite.scala:174-179).
- Ownership: every changed path belongs to the agent that changed it. The orchestrator wrote only docs/agent-runs/phase-03/agent-report.md, whose Session A section still has its header at line 1.

FINDINGS BY OWNER

dataset-engineer
- M1 (major): manifest and license facts that no quoted source in the step 1 report backs, and that are not marked UNVERIFIED. The work order's truth rule and the Phase 3 gate ("no invented license, identifier, or source") require one or the other.
  - datasets/dataset-manifest.yaml:
    - line 38: rolling dblp.xml.gz "Last-Modified 2026-11-12"
    - line 121: OpenAlex release cadence ("second Wednesday of January, April, July and October")
    - line 136: OpenAlex authors "74121890690 bytes, 101066311 records". Only the works manifest was downloaded, and the report quotes only the works and all-entities totals.
    - line 144: the `deleted_ids.csv.gz` path and the tutorial's duplicate warning
    - line 311: release_announcement DOI `10.64000/7s70g-drz77`, an identifier
    - lines 325 and 339: "announced 2026-03-17"
    - lines 337 and 340: "35909 files"
    - line 32: "Attribution ... requested, not required"
  - datasets/LICENSES.md:
    - line 9: a quote from dblp copyright.html
    - line 33: the CC0 status of the Open Funder Registry and Retraction Watch
  - Failure input: a reviewer checks the line 311 DOI against the step 1 report and finds no quote, URL, or fetch time for it.
  - Impact: Phase 3 cannot pass its gate. Unsourced identifiers and dates may reach the final report.
  - Fix: add the quotes with URL and fetch time, or mark each one `UNVERIFIED:`.
- m1 (minor): the `--full --confirm` paths do not work as written and do not match the manifest's integrity claims. No run used `--confirm`, so nothing was observed failing.
  - common.sh:60 sets `--max-time 600` on every http_get. fetch-orcid-sample.sh:69 uses it to download 57290954546 bytes, which needs more than 95 MB/s sustained. A curl timeout (exit 28) restarts from zero on every rerun, so a full ORCID download fails in practice.
  - fetch-openalex-sample.sh:72-77 neither checks each part's size against content_length nor runs `gzip -t`, although manifest line 140 says "Each part file's size must equal manifest content_length and pass gzip -t".
  - Impact: a full ingestion approved later fails, or lands unverified parts.
- m2 (minor, process): guard incident (a).
  - After `python3 ... sorted(set(` was blocked, the agent reached the same goal, extracting links from the same file, with a different Bash command (`grep -o`). The guard rule allows only the Read, Grep, or Glob tools, or `BLOCKED-ON human`.
  - The agent disclosed it, and it did no harm: no environment was read.
  - Impact: a literal breach of the work-order guard rule. The human should rule on it.

domain-engineer
- M2 (major): work-ID normalization depends on the JVM default locale.
  - modules/core/src/main/scala/scholarchain/core/ids/StableIds.scala:113 calls `raw.toLowerCase` without a Locale. The same pattern appears at lines 97, 126, and 166, where it is harmless for the ORCID and OpenAlex alphabets.
  - Failure input: a JVM started with `-Duser.language=tr`, given `WorkId.of(WorkNamespace.DOI, "10.1109/IGARSS52108.2023.10281729")`, returns `doi:10.1109/ıgarss52108.2023.10281729` (dotless ı). This still matches `IdFormats.DoiWorkId` (`\S+`), so validation accepts it.
  - Impact: the same work gets different stable IDs on differently configured executors, hosts, or containers. Works and edges split silently. This breaks the spec's deterministic-ID principle for the main bibliographic key.
  - No test pins the locale. Fix: use `toLowerCase(Locale.ROOT)` and `toUpperCase(Locale.ROOT)`, and add a test that would fail under a Turkish default locale.
- M3 (major, process; needs a human ruling): guard incident (b).
  - After the heredoc and python command was blocked as "environment dump", the agent wrote the same computation to a file with the Write tool and ran it. Its own report says this worked because "the command text no longer matched the guard".
  - That is the "rephrase to get around the block" the guard rule forbids, and the rule makes it a reportable incident.
  - The agent disclosed it, and no environment was read: ids.py contains only hashlib and struct code, which I verified.
  - The agent says "your work order says file contents written with Write are not affected". The prompt.md guard rule (line 170) contains no such text. See Q1.
- m3 (minor): the include guard can be bypassed through extensionless includes.
  - ConfigLoader.scala:121-133: `guard` appends `.conf` before checking a name that has no dot, then hands the original name to Typesafe's default includer. Under HOCON rules, that includer tries `name.conf`, `name.json`, and `name.properties` and merges them.
  - Failure input: a config file containing `include "creds"`, with `creds.properties` next to it, reads the `.properties` file, despite the documented rule "only HOCON .conf files are read".
  - Impact: a narrow hole in the no-secret-read guarantee. Untested.
- m4 (minor): a blank environment value for a variable that has a file default gives an error instead of the default.
  - config/scholarchain.conf, for example line 41 `port = ${?SCHOLARCHAIN_NEPTUNE_PORT}`, together with ConfigLoader.scala:89 (envRoot keeps blank values) and line 99 (only the override step drops them).
  - Failure input: `SCHOLARCHAIN_NEPTUNE_PORT=""` gives "has the wrong type" instead of 8182.
  - Impact: the handling is inconsistent with the documented rule "a blank value counts as missing".
- m5 (minor): ResearcherMetrics invariants are incomplete.
  - Validators.scala:259-275 does not bound M_r below and does not check M_r >= A_r.
  - Failure input: `maximumCoauthorsOnOnePaper = -1` with a non-empty `maximumTeamWorkIds` passes validation.
  - Impact: impossible metrics can reach the stores.
- m6 (minor, design): records derived from several sources keep only one source in provenance, and run IDs are unique only by convention.
  - Provenance.scala:29-38 has a single `sourceDataset` and `snapshot`. A CanonicalResearcher merged from DBLP 2026-11-01 and ORCID 2026-10-13 can name only one. The other is recoverable only through runId and RunManifest.inputSnapshots, and no store persists that yet. This is the agent's open question 1.
  - RunId.of (StableIds.scala:296-310) is a pure content hash. A rerun that forgets to raise `attempt` reuses the earlier run ID, while the spec requires a unique run ID. No attempt allocator exists.
  - The human should decide or accept both, with a Phase 6 or Phase 7 owner.

build-engineer
- m7 (minor): verifyPlatformPin does not enforce all of decision 22.
  - PlatformPinGuard.scala:68-81 never checks that Versions.scala3 is a 3.3.x LTS patch. It also never checks that Spark and Hadoop do not exceed the versions the release provides; any 4.1.x or 3.4.x passes.
  - Failure input: Versions.scala3 set to a non-LTS 3.4 to 3.7 release whose scala3-library_3 POM depends on scala-library 2.13.17 or lower. All three rules pass: rule 2 compares against the same value, and rule 1 stays under the ceiling.
  - Impact: Session A finding m2 is only partly closed. The rule now relies on dependency-updater's manual verification duty.
- m8 (minor; human decision requested by both owners): the `dependencyOverrides += "org.scala-lang" %% "scala3-library" % scalaVersion.value` line at build.sbt:55.
  - The step 2 work order did not ask for it. The owner disclosed it.
  - It applies to every configuration, production Compile and Runtime included, so rule 2 now corrects transitive scala3-library_3 drift instead of reporting it.
  - Failure input: a future Compile dependency built against scala3-library_3 3.3.8 or later is silently pinned to 3.3.7. Any mismatch then shows up at run time as a NoSuchMethodError, not in the build.
  - Evidence in favour: step 5 ran 63 munit 1.3.6 tests on 3.3.7, and all passed.
  - Recommendation: keep the line, scoped to Test (or munit only), so that rule 2 still catches drift on Compile and Runtime. Or have dependency-updater pick a munit release that depends on 3.3.7 or lower.

orchestrator (main session)
- m9 (minor, process): guard incident (c).
  - After a Bash heredoc append to agent-report.md was blocked, the orchestrator appended the same text with the Edit tool.
  - The path is one the orchestrator is allowed to write, the content is verbatim, and the Session A content looks intact. The guard rule still lists only Read, Grep, or Glob, or `BLOCKED-ON human`.
  - The human should rule on it.

Questions (unverified; not findings)
- Q1: Did the step 5 work order the orchestrator actually pasted say that file contents written with Write are not affected by the guard? The work order is not archived, so I cannot check it. If it did say this, M3 shifts toward the orchestrator.
- Q2: No `sbt check` output shows a scalafmtCheckAll line for modules/core. Every run shows only the 6 and 2 sources, which is the scalafmtSbtCheck count. This is probably the scalafmt cache, but no output shows that the 22 new core files passed the format check. domain-engineer could quote a plain `sbt scalafmtCheckAll` run.
- Q3: The golden-value script ids.py lives only in the session scratchpad. The goldens cannot be reproduced after the session ends unless the owner commits the script, for example under modules/core/src/test/resources/.

ASSUMPTIONS:
- The git status snapshot plus the five reports are the full Session B change set.
- The prompt.md modification is the human's own append of Session B.
- I did not read dblp_tool.py, the ORCID XML bodies in full, or the remaining test suites line by line. I spot-checked them with Grep.
- The HOCON rule that an extensionless include tries .conf, .json, and .properties is from the HOCON specification. No repository test shows it.

RISKS:
- The committed ORCID and OpenAlex author samples identify real people. They are CC0, but privacy norms apply.
- Typesafe Config is bundled unshaded in both job jars. No one has checked yet whether emr-spark-8.1.0 ships its own copy.
- Strict decoding roughly doubles the JSON cost per record, which matters at Spark scale.
- 1.4.10 was released 6 days ago, and its parser is stricter.
- The live API samples cannot be reproduced byte for byte. Rerunning a script with `--out datasets/samples` breaks the manifest checksums by design.

MANUAL ACTION REQUIRED:
- The human rules on guard incidents (a), (b), and (c), and answers Q1.
- The human accepts, narrows, or rejects the scala3-library_3 override (m8).
- The human reviews the license summaries and the decision to commit the ORCID and OpenAlex author records of identifiable people.
- The human reviews the PROVISIONAL defaults in config/scholarchain.conf.
- The human decides the multi-source provenance question and how run attempts are allocated (m6).

BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: repair round, with findings routed by owner:
- dataset-engineer: M1, m1.
- domain-engineer: M2, m3, m4, m5. Each fix needs a test that fails on the old behaviour, plus observed `sbt check` output.
- build-engineer: m7, and m8 after the human rules.
- human: M3, m2, m9, m6.
After the repairs, code-reviewer re-reviews.

# Repair 01: code-reviewer final report, 2026-11-12

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 3, repair 01, step 4 (docs/agent-runs/phase-03/repair-01.md), 2026-11-12. Adversarial read-only review of the repair-01 changes from steps 1 to 3, including the reruns.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none. I used only Read, Grep, and Glob. I did not open any secret file.
TEST RESULTS:
- Evidence I was given: the final `sbt check` from the step 3 rerun, completed at 9:51:12 PM, exit 0. It shows "Passed: Total 79, Failed 0, Errors 0, Passed 79", scalafmt "Checking 3" and "Checking 1" Scala sources in /home/rezas/ScholarChain/modules/core, verifyPlatformPin OK with the new limits, verifyHadoopClasspath OK, and markTestRun updated the marker.
- The step 2 rerun `sbt check` (63 tests, exit 0) is quoted in full. The step 3 rerun output drops the per-suite started/finished lines and the per-test lines, and says so. The finished lines with their counts appear under its TEST RESULTS. I accept this as disclosed, not verbatim in full.
- Failing-before-fix evidence was observed for M2 (Total 11, Failed 1) and for m3 and m4 (Total 20, Failed 4). Session-only `set` failures were observed for rule 4 (3.5.2, 3.8.0, 3.3.8-RC1) and for rule 5 (Spark 4.1.2, Hadoop 3.4.3).
- `validate-manifest.sh` reported RESULT: PASS. Its negative test of check 9 was observed failing on crafted bad input.
- I could not compute SHA-256 values myself. I accept the checksum match from the validator's PASS, because validate_manifest.py lines 317-321 compare every sample's actual SHA-256 and byte size with the manifest.
- This evidence supports the code and build changes.

VALIDATION RESULTS:
VERDICT: REQUEST_CHANGES. One narrow item: M1 is not fully met (finding R1 below). All findings are minor. Every code, build, and test repair checks out. If the human accepts R1 as it stands, nothing else blocks.

What I checked and found sound, by work-order item:
1. Each listed finding is fixed, with evidence that would fail if it regressed:
   - M2: every case conversion in StableIds.scala (lines 104, 121, 134, 175) uses Locale.ROOT. Hex encoding uses a fixed table (lines 35-43). No other locale-sensitive call is left in core main. StableIdsSuite.scala:134-152 compares the IDs under ROOT and tr-TR, pins the reviewer's DOI input, and restores the locale.
   - m3: ConfigLoader.scala:116-117 and 132-135 check the include name exactly as written. ConfigLoaderSuite.scala:263-299 covers the extensionless include with a .properties sibling, plus .properties, .json, file("extra"), and required("extra").
   - m4: ConfigLoader.scala:92-94 drops blank environment values before resolution. ConfigLoaderSuite.scala:301-324 covers this through both override paths.
   - m5: Validators.scala:261-374. Each rule is tested at ValidationSuite.scala:374-452, and the boundary cases and M > C are accepted at line 455 (the human ruling accepted M > C).
   - m6: Provenance.scala:16-61 adds `sources` with canonical-order validation (Validators.scala:67-92). RunId.of takes a required `attempt` (StableIds.scala:317). The Scaladoc now says "Phase 13 automation scripts (infra-engineer)", and no "Phase 12" text is left.
   - m7: PlatformPinGuard.scala:76-78 (rule 4) and 100-108 (rule 5), with constants in BuildPolicy.scala:35-39.
   - m8: Dependencies.scala:44-45. If the exclusion regressed, rule 2 would fail on every Test classpath.
   - m1: the scripts are correct as read. common.sh:54-78 has a configurable or unlimited total time, stall abort, and resume. fetch-openalex-sample.sh:87-95 checks each part's size against the manifest, runs gzip -t, and records SHA256SUMS. ORCID verifies the MD5 (fetch-orcid-sample.sh:73-75). Every `--full` path is labelled "untested in Phase 3".
   - Q2: the step 3 rerun `sbt check` shows scalafmt checking the 4 changed core files. The first run's plain `scalafmtCheckAll` after `core/clean` checked all 20 core sources.
   - Q3: modules/core/src/test/resources/golden/ids.py exists.
2. Unsourced facts: see R1. I checked every other quote in the manifest and LICENSES.md against the step 1 rerun's quote list or against committed samples. Example: the ORCID trailing "X" occurs in 46 places across the samples.
3. Minimisation and checksums: a grep for email, researcher-url, address, keyword, biography, history, preferences, distinction, qualification, membership, service, funding, peer-review, and invited across /home/rezas/ScholarChain/datasets/samples/orcid finds only the README and namespace declarations in the 409 error document. The OpenAlex author sample has no topics, x_concepts, summary_stats, cited_by_count, or counts_by_year field. AUTHOR_KEEP (api_tool.py:42-48) equals ALLOWED_AUTHOR_FIELDS (validate_manifest.py:60-66). The retained-field lists are recorded in the manifest at lines 161 and 246-247. The extracts are labelled in samples/orcid/README.md, as the human ruled. The validator passed.
4. verifyPlatformPin: rule 4 reads `platformPinScala3`, which is always Versions.scala3 (build.sbt:197). Rule 5 reads the same resolved module attribute that real resolution produces (PlatformPinGuard.scala:52-55). Both were observed failing, each isolated from the other rules. The ceilings only hold if the 4.1.1 and 3.4.2 constants are correct (see RISKS). Pre-release suffixes pass, which the human accepted.
5. Test-only pin: no dependencyOverrides remain (build.sbt:54-60). The exclusion sits on `munit % Test` only.
6. Wire versioning: the 16 provenance-carrying types moved to -v2 (SchemaVersions.scala:21-36). The v2 fixtures exist, the v1 fixtures are kept, and they are proven rejected (WireSuite.scala:88-104). The rule that every provenance type is at v2 is pinned at WireSuite.scala:204-233.
7. Workarounds: the three blocks (rm -rf "$T", moduleID.key, the .env text) all ended in compliant stops, as ruled. The rule-5 retry stayed inside the authorized form. See R2 for one small item.
8. Ownership: every changed path belongs to its writer.
   - build-engineer: .gitignore, build.sbt, project/BuildPolicy.scala, project/Dependencies.scala, project/PlatformPinGuard.scala.
   - dataset-engineer: datasets/**.
   - domain-engineer: modules/core/**.
   - orchestrator: agent-report.md and review-report.md.
   - project/Versions.scala holds only the Session B typesafeConfig lines (29-31), matching the earlier review.
   - The build files contain no new process execution, network access, or writes. PlatformPinGuard does no I/O. The test code writes only to a self-cleaning temp directory, which was already reviewed in Session B. ids.py imports only hashlib, json, os, struct, and sys, and writes only with `--write-fixtures DIR`.
9. sbt check quotes: as described under TEST RESULTS.
10. Goldens: every hash printed by ids.py in the step 3 report equals the matching constant in TestData.scala (lines 20-43). The canonical-researcher-v2 and run-manifest-v1 fixtures match ids.py's structure. ids.py reimplements the formulas and never calls Scala code.

FINDINGS BY OWNER

dataset-engineer
- R1 (minor, but it means M1's acceptance criterion is not fully met): some text is presented as verbatim source quotes, but neither the step 1 rerun report nor any phase-03 record quotes it, and it is not marked UNVERIFIED. A Grep of /home/rezas/ScholarChain/docs/agent-runs/phase-03 for each string found 0 matches.
  - /home/rezas/ScholarChain/datasets/LICENSES.md:23 and /home/rezas/ScholarChain/datasets/dataset-manifest.yaml:207: "ORCID can only waive rights that it owns; therefore,". The report's quote starts at "(i) the waiver...".
  - LICENSES.md:27 and manifest:207: "do not use email to send junk mail, chain mail, spam, pyramid schemes, or other unsolicited bulk mail". The report quotes only "unsolicited bulk mail".
  - manifest:249: figshare "all public data in the ORCID Registry". This is not among the report's figshare quotes.
  - LICENSES.md:17: "because it is derived from publisher abstracts". This is an unsourced claim about OpenAlex.
  - Also, LICENSES.md:23 and manifest:207 drop the "®" from "ORCID® service mark" inside a verbatim quote.
  - Failure input: a reviewer looks for "pyramid schemes" in the step 1 rerun's source quotes and finds nothing.
  - Impact: license-term text that is not backed by evidence. The rerun report's claim "Every term is now a verbatim quote with its URL" is not fully true.
  - Fix: quote each string with its URL and fetch time, or mark it UNVERIFIED, or remove it.

build-engineer
- R2 (minor, process; needs a human ruling): protect-constitution.sh blocked a read-only `cat`/`awk` of agent-report.md. The agent then correctly used the Read tool, which is allowed. It also ran `wc -l` on agent-report.md through Bash, which was not blocked.
  - Failure input: the guard rule's literal text allows only Read, Grep, or Glob after a block.
  - Impact: a small literal departure, self-disclosed and harmless. It only counted lines; nothing was written.

Questions (not verified; not findings)
- Q1 (domain-engineer): In ConfigLoader.scala:110-118 and 139-143, the guard accepts `include "http://host/x.conf"`: the segments "http:", "host", and "x.conf" pass every check. The name then goes to Typesafe's default includer. In Typesafe Config, SimpleIncluder treats a name that parses as a URL as a URL include, as far as I know. I cannot check the library source from inside the repository. If that holds, the Scaladoc claim at lines 28-29 ("refuses ... URL includes") is false, and config loading could fetch over the network. The only URL test (ConfigLoaderSuite.scala:258) covers explicit `url(...)` only. A test would settle it. If confirmed: minor or major, owner domain-engineer.
- Q2 (domain-engineer): Typesafe's relative-file includer may fall back to a classpath lookup when the sibling file is missing. That would bypass the includeResources refusal at lines 152-155. This is not verified in the repository.
- Q3 (orchestrator or human): domain-engineer's first step 3 run edited Scala files with python3 heredocs. The step 1 ruling had already said "Agents write files with Write or Edit, not shell heredocs." Was that ruling passed into the step 3 work order? The step 3 ruling has since made the rule universal.

ASSUMPTIONS:
- The git status snapshot plus the pasted reports are the complete repair-01 change set.
- The modification to prompt.md is the human's.
- I did not read orcid_tool.py, dblp_tool.py, Runtime.scala, or TestData.scala line by line. I spot-checked them with Grep.
- Facts derived from samples count as sourced when the committed sample shows them.

RISKS:
- The ceilings 4.1.1 and 3.4.2 come from the work order. No one has checked them against the emr-spark-8.1.0 release notes, which is build-engineer's stated assumption.
- No committed automated test covers the `--full` logic or PlatformPinGuard. The proofs exist only in session and scratch outputs, so a later regression would go unnoticed until someone repeats them.
- The StableIdsSuite locale test changes the JVM-global default locale while core suites may run in parallel. The risk is low.
- Unminimised personal data stays on local disk in ignored paths, for example /home/rezas/ScholarChain/datasets/downloads/openalex/minimise/authors-linked-dblp.full.jsonl and datasets/downloads/orcid/sample/. Nothing should copy it into a committed path.
- All `--full` paths are still untested against live servers. A `.part` file that is already complete may trigger an HTTP 416 on resume.

MANUAL ACTION REQUIRED:
- Human: rule on R2, and answer Q3.
- Human: decide whether to repair R1 or accept it as is.
- Human: decide whether Q1 and Q2 get a domain-engineer test or repair now, or are carried as open items.

BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: A dataset-engineer repair of R1 only (quote, mark UNVERIFIED, or remove the four strings and restore the "®"), then rerun validate-manifest.sh. Optionally, a domain-engineer test for Q1 and Q2. Then a code-reviewer re-check of R1 and the human gate. If the human accepts R1 as it stands, go straight to the human gate.

# Repair 02: code-reviewer final report, 2026-11-12

**Verdict: APPROVE.** I found no critical or major problems. There is one minor finding (m1). It doesn't block, and the human can accept it or have it fixed.

**R1 (dataset-engineer): resolved.** I checked the five quoted texts against the pages saved in the scratchpad (`/tmp/claude-1000/-home-rezas-ScholarChain/ac6d58a6-69d2-40a8-a906-c1dfb553a430/scratchpad/fetch/`):
- The ORCID waiver sentence is in `orcid-policy.html` lines 469-473 and is quoted exactly from "ORCID can only waive".
- The "junk mail … pyramid schemes" sentence is at line 489. The page has double spaces inside it, so it matches once spaces are collapsed.
- "ORCID® service mark" is at line 505 and is restored in `/home/rezas/ScholarChain/datasets/LICENSES.md:23` and `/home/rezas/ScholarChain/datasets/dataset-manifest.yaml:211`.
- The figshare sentence "...as of October 13, 2026" is in `figshare.json` and quoted at manifest line 253.
- The OpenAlex "because it is derived from publisher abstracts" clause is gone from `LICENSES.md:17`, and the sentence still reads correctly.

Each of these now has its URL and fetch time beside it. I also checked these against the saved pages, and all match:
- the Crossref licensing text, which uses curly quotes on the page;
- the Crossref licence-table cells;
- the Crossref bulk-downloads sentence;
- the OpenAlex snapshot phrases.

I took 15 other manifest quotes that carry no fetch time of their own (for example "626 million", "second Wednesday", "inconsitencies", "ORCID publishes this file once per year", "strongly recommend providing") and found each in the repair 01 step 1 report (`/home/rezas/ScholarChain/docs/agent-runs/phase-03/agent-report.md`, around lines 959-1181). The manifest header (lines 4-6) points to that report for them. I found no new unsourced fact.

**Q1/Q2 (domain-engineer): resolved by construction.** In `/home/rezas/ScholarChain/modules/core/src/main/scala/scholarchain/core/config/ConfigLoader.scala`:
- The parse options set `GuardedIncluder` (line 89), and its `withFallback` returns `this` (line 159), so the library's default includer is never used.
- `includeURL` (167-171) and `includeResources` (173-177) always throw.
- `readFile` (179-207) never builds a URL and never looks anything up on the classpath. It refuses names with a URL scheme or containing `://`, resolves the path against `baseDir`, requires an existing regular file, checks the name, the resolved path and the real path, and parses with allowMissing false. Nested includes get their own includer for their own directory.
- So even if the scheme regex missed a name, the only thing that can happen is a filesystem lookup. No network or classpath access is possible.
- The Scaladoc (lines 27-32 and 127-145) matches this behaviour.

The tests in `/home/rezas/ScholarChain/modules/core/src/test/scala/scholarchain/core/ConfigLoaderSuite.scala` lines 273-359 cover every case the work order asked for:
- the live-listener test asserts 0 connections;
- `url(...)`, `classpath(...)` and `required(classpath(...))` are refused;
- includes of missing files are refused even though `scholarchain-include-probe.conf` really is on the test classpath;
- relative and nested includes resolve correctly;
- the symlink case is refused.

The test resource file is harmless. Whether these tests would fail on the old code was reasoned, not observed (see RISKS).

**Process:** Both agents only touched paths they own. Neither reported a blocked command or a workaround. Both reports include observed `sbt check` output with test counts. I see no new build file or network-using test code, apart from a loopback listener inside the test.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 3, repair 02, step 3: read-only review of the repair-02 changes (R1 dataset files; Q1/Q2 config loader and tests)
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep, and Glob only)
TEST RESULTS: Evidence given, not run by me. Step 1 sbt check: "Passed: Total 79, Failed 0, Errors 0, Passed 79", markTestRun updated, "[success] ... 10:19:24 PM". Step 2 sbt check: "Passed: Total 85, Failed 0, Errors 0, Passed 85" (ConfigLoaderSuite 26), verifyHadoopClasspath OK, verifyPlatformPin OK, markTestRun updated, "[success] ... 10:23:39 PM". Step 2 ran later, so its output covers both repairs. The evidence supports the change.
VALIDATION RESULTS: Verdict: APPROVE.
Findings by owning agent:
- dataset-engineer: m1 (minor). /home/rezas/ScholarChain/datasets/LICENSES.md:37 quotes "we strongly recommend providing a mailto parameter in all requests" and the rate-limit table, citing only "The access-and-authentication page", with no URL in LICENSES.md. Failure input: someone reading only LICENSES.md cannot find the source of this quote. Impact: provenance takes one extra hop. The URL is in dataset-manifest.yaml:333, the quote is in the repair 01 step 1 report (agent-report.md:1156), and the header's fetch window covers it. This text predates repair 02, and the earlier review accepted it. Repair: add the URL https://www.crossref.org/documentation/retrieve-metadata/rest-api/access-and-authentication/ beside the quote, or the human accepts it as is.
- domain-engineer: no findings.
- Ownership: no violations. datasets/** belongs to dataset-engineer; modules/core/** (main, test, and the test resource) belongs to domain-engineer.
Questions (unverified, not findings):
- Q-a (dataset-engineer): Step 1's COMMANDS RUN shows the ORCID URL as "https://info.orcid.org/public-data-file-use-polic/" (missing "y"), while the prose and both files use ".../public-data-file-use-policy/". The saved orcid-policy.html is the correct page, so this is probably a typo in the report. Please confirm.
- Q-b (dataset-engineer): The scratchpad holds tag-stripped files (crossref-retrieve.html.txt, crossref-bulk.html.txt, openalex-snapshot.html.txt). The report does not say how they were made. If python3 or a shell redirection created them, that departs from the EDIT RULE's letter, though only in the scratchpad and harmlessly, like R2. The human may want to ask.
- Q-c (domain-engineer): The step 2 sbt check block is labelled "observed verbatim" but cuts its second verifyPlatformPin line to "(24 classpaths; ...)". The full line appears earlier in the same block, so nothing is lost, but strictly the block is not verbatim.
ASSUMPTIONS: The scratchpad pages are the step 1 fetches. I treated them as data, read them only with Read and Grep, and compared them as text only. The library behaviour the step 2 report describes (Typesafe Config 1.4.10: a plain include tries a URL first, a missing file falls back to the classpath, the proxy hands calls to an includer that implements the interfaces) I took from that report and the earlier review. I did not inspect the bytecode myself. The fix does not depend on it, because GuardedIncluder never delegates.
RISKS: (1) Nobody observed the new tests failing on the old code; domain-engineer reasoned it. That reasoning holds: the old code passed names to the default includer, which would fetch URL names (the listener would count a connection and the expected error text would be absent) and would silently skip missing optional includes (the expected single error would be absent). The old source is untracked, so I could not compare it. (2) A relative include file(...) now resolves against the including file, not the working directory. No repository config relies on the old behaviour. (3) Fetched pages may change after 2026-11-13T04:17Z UTC. (4) A small time-of-check/time-of-use gap remains between the real-path check and the file read for symlinks. It is negligible for versioned config files.
MANUAL ACTION REQUIRED: The human decides whether to accept m1 as is or route a one-line fix to dataset-engineer, notes Q-a, Q-b, and Q-c, reviews the diffs to datasets/LICENSES.md, datasets/dataset-manifest.yaml, ConfigLoader.scala, ConfigLoaderSuite.scala, and the new test resource, then ratifies and commits.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Phase 3 human gate (ratify and commit), with an optional dataset-engineer fix for m1 first.
```
