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
