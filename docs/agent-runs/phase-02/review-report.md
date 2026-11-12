code-reviewer final report (review of build-engineer attempt 2), 2026-11-12

I'm returning **APPROVE**. Nothing critical or major turned up, and every claim I checked against the files held. There are six minor findings and two open questions, and you still need to make the Scala-version decision (R3) before ratifying.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 2 CODE-REVIEWER WORK ORDER (docs/agent-runs/phase-02/prompt.md), adversarial read-only review of build-engineer attempt 2 (after repair-01.md).
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep, Glob only). Files read: /home/rezas/ScholarChain/build.sbt, /home/rezas/ScholarChain/project/{Versions.scala,Dependencies.scala,HadoopClasspathGuard.scala,BuildPolicy.scala,DockerLocal.scala,plugins.sbt,build.properties}, /home/rezas/ScholarChain/docker/services/Dockerfile, /home/rezas/ScholarChain/{.gitignore,.dockerignore,.scalafmt.conf,.jvmopts,.gitattributes,.editorconfig}, /home/rezas/ScholarChain/.claude/agents/build-engineer.md, /home/rezas/ScholarChain/.claude/hooks/verify-tests-ran.sh, /home/rezas/ScholarChain/docs/agent-runs/phase-02/{prompt.md,repair-01.md}. Grep and Glob checks: env, process, network and IO calls in the build code; version literals; Scala, Java and sbt files under modules/ and tests/; whether the marker exists.
TEST RESULTS: The only evidence is build-engineer's pasted output, which I cannot reproduce.
  - sbt Test/compile: "[success] Total time: 17 s".
  - sbt check: exit 0. It shows the verifyHadoopClasspath counts ("16 entries, 0 forbidden" and "11 entries, 0 forbidden", then OK), then "markTestRun: updated .../.claude/.last-test-run" and "[success]".
  - Marker stat: absent before the check, mtime 10:46:47.737 after it.
  - Negative check: a simulated core/Test/test failure made markTestRun exit 1, and the marker mtime did not change.
  - Zero tests ran, because no test sources exist (Glob of modules/** and tests/** for *.scala, *.java, *.sbt: no files).
  This evidence is enough for a skeleton-only change that has no behavior to test. Part of the sbt check output is paraphrased ("[success] lines for ..."); see m6.
VALIDATION RESULTS:
  VERDICT: APPROVE. No critical or major findings. Minor findings and questions below, grouped by owner.

  Gate checks I verified:
  1. Gate criteria
     - No application logic: no source files under modules/ or tests/.
     - The application-project edges in build.sbt:63-121 exactly match CLAUDE.md, and the graph is acyclic. The tests-project edges are discussed in m1.
     - Root aggregates all 8 projects (build.sbt:143-147).
  2. Version ledger
     - Library and Scala versions are only in project/Versions.scala:12-25, which has no coordinates.
     - Dependencies.scala uses Versions.* only and has no version literals.
     - sbt version is in build.properties:1 (1.12.15). Plugin versions are inline in plugins.sbt:5-11. The scalafmt version is in .scalafmt.conf:3.
     - No floating, ranged, latest or SNAPSHOT versions (Grep).
     - Targets match: Scala 3.3.9, Spark 4.1.1, Hadoop 3.4.2, -release 17 for scalac and --release 17 for javac (build.sbt:18-27).
  3. Marker
     - The only marker writer in the build is build.sbt:168 (Grep for IO writes).
     - build.sbt:166 makes the write depend on verifyHadoopClasspath.dependsOn(testAll). That means every Test/test and the classpath check must succeed in the same task graph first, and markTestRun run on its own still runs the tests.
     - The check alias order matches the work order (build.sbt:174-177). The test step runs inside markTestRun.
  4. Hadoop classpath
     - Exclusions are applied at build.sbt:76.
     - The verify step fails with a MessageOnlyException (HadoopClasspathGuard.scala:80-93) when it finds a forbidden organization prefix or name fragment. It is not ceremonial, and the report's session-only negative demonstration supports this.
     - check runs it through markTestRun (build.sbt:154-166).
  5. Scopes
     - Spark and Hadoop are Provided (Dependencies.scala:35-38). MUnit is Test scope (:33). Logback is Runtime scope, only in storage, rag and services (:45, :60-64).
     - The tests project adds the cluster libraries at Test scope (:42-43).
     - The spark assembly drops scala-library-* (build.sbt:90-92). module-info files are discarded and assembly does not rerun tests (build.sbt:49-58).
  6. Build-code safety
     - Only one environment variable is read: SCHOLARCHAIN_AWS_LIVE_TESTS (BuildPolicy.scala:14).
     - Only one process is executed: `docker build`, as an argument Seq with no shell (DockerLocal.scala:21-35). It runs only from the dockerLocal alias, not from check.
     - No resolvers, publishTo, credentials, endpoints, buckets or account IDs.
     - The only network access is normal dependency resolution and the docker base-image pull.
  7. Ownership
     - All created files belong to build-engineer under docs/agents.md section 3. Versions.scala was created in Phase 2, as allowed.
     - No files were written in other owners' trees. The empty directories carry no placeholder files.
     - .gitignore covers settings.local.json, the marker, build outputs, the env-file patterns, keys and keystores, and Terraform state.
  8. Container
     - The base image is pinned by tag and digest (Dockerfile:6).
     - The process runs as non-root UID and GID 10001 (Dockerfile:21).
     - Memory uses MaxRAMPercentage, with no -Xmx (Dockerfile:19).
     - No secrets. The .dockerignore allow-list sends only the staged app.

  FINDINGS

  factory-engineer (constitutional clarification, needs human ratification):
  - m1 [minor] /home/rezas/ScholarChain/build.sbt:125 conflicts with /home/rezas/ScholarChain/CLAUDE.md, which says "No project depends on `services`" and "Adding an internal dependency edge not listed above requires a ratified change".
    - Scenario: `tests.dependsOn(core, entityResolution, hadoop, sparkAnalytics, storage, rag, services)` adds seven edges that CLAUDE.md does not list, including tests -> services.
    - The work order ("as needed ... decision 8") and decision 8 authorize a cross-module tests project, so this is a gap in the constitution's wording, not a build-engineer defect.
    - Impact: a later reviewer or agent reading CLAUDE.md literally could flag or remove these edges, or cite them as precedent for production edges into services.
    - Remedy: a ratified CLAUDE.md sentence exempting the test-only `tests` project. Optionally, build-engineer could scope these edges as `% "test->compile"` so they are test-only by construction. Compile sources are Nil at build.sbt:131, so this changes nothing today.

  build-engineer:
  - m2 [minor] /home/rezas/ScholarChain/docker/services/Dockerfile:15. `COPY --chown=${APP_UID}:${APP_GID}` makes the runtime user own the application code.
    - Scenario: a remote code execution in a future service lets the process overwrite /opt/scholarchain/lib/*.jar or bin/services.
    - Impact: an attacker can persist inside a running container, and the image is not tamper-resistant.
    - Expected: root-owned, read-only application files, with only the process UID set to non-root.
  - m3 [minor] /home/rezas/ScholarChain/.gitignore:21-34 does not ignore `secrets/`, `*.tfvars` (with a `!*.tfvars.example` exception) or Terraform plan files (`*.tfplan`, `tfplan`).
    - Scenario: in Phase 12 or 13, scripts/plan.sh writes a binary plan, or a human creates terraform.tfvars. Both can contain sensitive values, and `git add -A` would stage them.
    - Impact: secret material could be committed, against the Security invariants.
    - CLAUDE.md names `secrets/` as forbidden material, though the work-order list did not require it.
  - m4 [minor] /home/rezas/ScholarChain/.gitignore:39. The global `*.xml.gz` ignores matching files in every directory, including dataset-engineer's tree.
    - Scenario: dataset-engineer adds datasets/samples/dblp-sample.xml.gz as a committed fixture. git silently ignores it, and test-engineer's contract tests later fail on a clean clone.
    - The comment marks this as provisional; scoping it to datasets/raw/ and datasets/downloads/ would avoid the problem.
  - m5 [minor] /home/rezas/ScholarChain/project/HadoopClasspathGuard.scala:65. Unmanaged jars are matched by file-name fragments only.
    - Scenario: an unmanaged AWS SDK v2 jar named `sdk-core-2.x.jar`, `s3-2.x.jar` or `auth-2.x.jar` contains none of the fragments, so verifyHadoopClasspath reports OK.
    - Impact: the check can wrongly pass for jars placed by hand. Managed dependencies are still caught by organization.
    - This partly overlaps the disclosed R10. A possible fix is to inspect jar entries, for example the software/amazon/awssdk/ or com/amazonaws/ package paths, for unmanaged entries.
  - m6 [minor, report evidence quality] The build-engineer report's TEST RESULTS paraphrases part of the sbt check output ("[success] lines for scalafmtCheckAll, scalafmtSbtCheck, compile, and Test/compile") instead of quoting it verbatim. It also leaves out the per-project Test/test lines.
    - Impact: weaker evidence. The decisive lines (verify counts, marker update, final [success]) are quoted, and the before and after marker stat supports them.
    - Future phases should paste the sbt check transcript verbatim.

  QUESTIONS (not verified as defects):
  - Q1: Is it intended that entityResolution can depend on an AWS or LLM library while verifyHadoopClasspath still reports OK? The exclusion at build.sbt:76 silently removes the library from hadoop's classpath, and the report's own demonstration confirms this.
    - Effect: if a function that hadoop calls ever touches such a class, check stays green. The failure surfaces only as a NoClassDefFoundError in hadoop tests, if they exercise that path, or on the EMR cluster.
    - Option: a second, warning-only check on entityResolution's Compile classpath would make the dependency visible to entity-resolution-engineer in Phase 5.
  - Q2: build-engineer created empty tests/{contracts,integration,end-to-end,adversarial} directories, which are second-level paths in test-engineer's tree, not "top-level" ones.
    - They contain no files and git does not track them, so nothing is committed.
    - The work order needed them as source roots. I am not reporting this as an ownership violation.
ASSUMPTIONS:
  - The pasted build-engineer outputs are accurate transcripts. I cannot run sbt, docker or git.
  - sbt task semantics: `.value` dependencies, including `dependsOn`, complete before the task body runs, and a failing Test/test fails every task that depends on it. The report's negative check supports this.
  - excludeDependencies on hadoop applies to dependencies reached transitively through dependsOn(entityResolution), as the report's session-only demonstration shows.
  - Reading CLAUDE.md "exactly these application projects" as not covering the test-only `tests` project (see m1).
RISKS:
  - R3 (needs a human decision before or at ratification): the Spark jar is compiled with Scala 3.3.9, which needs scala-library 2.13.18, but EMR supplies 2.13.17. Scala 2.13 does not guarantee forward binary compatibility. The options are to pin Scala 3.3.7 through dependency-updater after ratification, or to accept the risk until the Phase 4 and Phase 12 cluster smoke test.
  - R4: MapReduce on emr-spark-8.1.0 still needs a cluster smoke test (bundled Scala, shaded hadoop-client conflicts, user-classpath-first).
  - R1 and R2: Spark on Scala 3 is unofficial, and there are no TypeTag encoders. spark-engineer must use explicit Encoders or StructType schemas.
  - R10 and m5: verifyHadoopClasspath matching is heuristic. LLM clients under unlisted organizations, or plain HTTP clients used to call LLM APIs, pass the check.
  - The marker text says "tests passed" even when zero tests exist. The marker was never evidence, but anyone reading the file could be misled.
  - Accepted risk M7: dockerLocal runs `docker build`, which pulls a base image over the network and writes to the local Docker image store. This was reviewed and is within scope, with no push and no registry.
MANUAL ACTION REQUIRED:
  - Human: decide R3 (keep Scala 3.3.9, or have dependency-updater pin 3.3.7 after ratification).
  - Human: confirm sbt 1.12.15. It satisfies "latest 1.12.x patch"; 1.12.14 was the expected value.
  - Human: decide whether to ratify a CLAUDE.md clarification for the tests project's edges (m1), routed to factory-engineer.
  - Human: decide whether the empty skeleton directories should be committed. They currently have no placeholders and git ignores them.
  - Optional: route m2 through m5 to build-engineer in a later repair. None of them blocks this phase.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human ratification of Phase 2, including the R3 decision, then the commit. After ratification, project/Versions.scala passes to dependency-updater. Minor findings m2 through m5 can be routed to build-engineer, and m1 to factory-engineer, at the human's discretion.
```

---

Repair round 2 (repair-02.md): code-reviewer final report, 2026-11-12

**Verdict: APPROVE.** None of the repair-02 changes has a critical or major problem. I could confirm every repair item from the files. Two gaps remain in the evidence. R3's resolved scala-library versions are summarized rather than quoted. And I can't confirm that the `sbt check` output is complete, because it doesn't show the lines sbt usually prints when a project has no tests. Neither gap blocks the phase.

- **R3 (Scala version): met.** I checked the cached Maven POMs myself. `scala3-library_3` 3.3.7 depends on scala-library 2.13.16 (pom line 102), while 3.3.8 and 3.3.9 depend on 2.13.18. Spark 4.1.1 sets scala-library to 2.13.17 (`spark-parent_2.13-4.1.1.pom:3407`). `project/Versions.scala:14` is `"3.3.7"`, with a comment explaining the ceiling.
  - On the resolved versions: the report claims sparkAnalytics Compile gets 2.13.17 and the other three classpaths get 2.13.16, so nothing exceeds 2.13.17. Those figures are a summary, not the actual classpath listing (see m6-b below).
  - The Spark job jar leaves scala-library out (`build.sbt:91-93`), so the cluster's 2.13.17 is used at run time.
- **Q1 (classpath guard): met.** No exclusion rules remain anywhere in `build.sbt` or `project/`.
  - **What it checks:** `verifyHadoopClasspath` inspects four classpaths: entityResolution Compile and Runtime, and hadoop Compile and Runtime (`build.sbt:160-168`).
  - **Why it would fail:** I read the logic (`HadoopClasspathGuard.scala:12-58`). It would catch `software.amazon.awssdk`, `com.amazonaws`, `hadoop-aws`, and the listed LLM client libraries. It also checks unmanaged jars by file name.
  - **Message:** the failure message contains the required sentence word for word (lines 79-80).
  - **Wiring:** the check throws an error that fails `markTestRun`, which is the last step of the `check` alias (`build.sbt:173-178`, `184`). So a violation fails `sbt check` and the marker is not written.
- **m1: met.** Every `tests` dependency is `test->compile` (`build.sbt:128-131`), and `tests` has no Compile sources.
- **m2: met.** The Dockerfile copies files as root and then removes all write permissions (`docker/services/Dockerfile:18-19`). The container runs as uid 10001 (line 25). Everyone keeps read and execute access, but the runtime user is the only process user.
- **m3: met.** `.gitignore:30` and `:36-39` add `secrets/`, `*.tfvars`, `!*.tfvars.example`, `*.tfplan`, and `tfplan`.
- **m4: met.** There is no global `*.xml.gz` rule any more. Only `datasets/raw/` and `datasets/downloads/` are ignored (`.gitignore:44-45`), so `datasets/samples/` stays tracked.
- **m6: partly confirmed.** The output has five `[success]` lines, matching the five steps of the alias, and the timestamps are consistent. Whether the output is truly verbatim is the open question below.
- **Ownership: no violations.** Every changed file is build-engineer's, and `project/Versions.scala` stays theirs until Phase 2 is ratified. build-engineer correctly did not write under `docs/agent-runs/`.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 2 repair round 2 (docs/agent-runs/phase-02/repair-02.md), Step 2: read-only review of build-engineer's repair-02 changes
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep, Glob only)
TEST RESULTS:
  Evidence given: build-engineer's quoted sbt check output (exit 0; verifyHadoopClasspath reports 0 forbidden entries on 4 classpaths; markTestRun updated the marker), marker Modify time 10:46:47.737612707 -> 11:11:03.045645663, and two injection runs of root/verifyHadoopClasspath that exited 1 with the required message.
  This supports a skeleton change with zero test sources. It is weakened by the m6-b question below.
VALIDATION RESULTS:
  VERDICT: APPROVE. No critical or major findings.

  build-engineer
  - R3 [met] /home/rezas/ScholarChain/project/Versions.scala:14 scala3 = "3.3.7".
    I checked the POMs independently in the coursier cache:
      scala3-library_3-3.3.7.pom:102 -> scala-library 2.13.16
      scala3-library_3-3.3.8.pom:102 and 3.3.9.pom:102 -> 2.13.18
      spark-parent_2.13-4.1.1.pom:3407 -> <scala.version>2.13.17</scala.version>
    So 3.3.7 is the newest cached 3.3.x patch at or below 2.13.17. The report claims no resolved scala-library exceeds 2.13.17 (sparkAnalytics Compile 2.13.17, sparkAnalytics Runtime and hadoop Compile/Runtime 2.13.16). The Spark job jar excludes scala-library (build.sbt:91-93).
  - m6-a [minor, evidence quality] agent-report.md, lines 240-244. The work order asked for the resolved dependency tree showing scala-library for sparkAnalytics and hadoop. The report gives only summarized versions. dependencyTree hides scala-library, and the `show ...Classpath` output it relied on is not quoted. Impact: the resolved-version claim cannot be checked from the report itself. The POM evidence above makes it plausible. Owner: build-engineer, to quote that output in a future round if the human requires it.
  - Q1 [met]
    - No exclude, ExclusionRule, or excludeDependencies remains in build.sbt or project/*.
    - build.sbt:160-168 checks entityResolution and hadoop, each Compile and Runtime dependencyClasspath.
    - HadoopClasspathGuard.scala:12-46 matches:
      - organizations: software.amazon(.*), com.amazonaws(.*), and the LLM vendor organizations
      - name fragments: hadoop-aws, aws-java-sdk, awssdk, and the LLM client names
    - Lines 48-58 also check unmanaged jars by file name.
    - The required sentence is at lines 79-80. The guard throws MessageOnlyException.
    - It is wired through markTestRun (build.sbt:173-178), the last step of the check alias (build.sbt:184), so a violation fails sbt check before the marker is written.
    - The heuristic coverage limit (prior m5) is unchanged and still open.
  - m1 [met] build.sbt:128-131: every tests edge is "test->compile". tests has no Compile sources (lines 137-138).
  - m2 [met] docker/services/Dockerfile:18-19: COPY --chown=0:0, then chmod -R a-w,a+rX. USER 10001:10001 at line 25.
  - m3 [met] .gitignore:30 and :36-39.
  - m4 [met] .gitignore:44-45. No global *.xml.gz rule, so datasets/samples/ is not ignored.
  - m6-b [QUESTION, unverified; I cannot run sbt]
    - The report says no per-project test lines appear because zero tests exist.
    - Why I doubt it: sbt 1.x's default test result logger logs "No tests to run for <project> / Test / test" when a test run produces no events. munit is on every project's Test classpath (project/Dependencies.scala:33). Neither build.sbt nor project/BuildPolicy.scala overrides testResultLogger or log levels (I grepped for both). testAll runs Test/test in 8 projects (build.sbt:159).
    - If sbt printed those lines, the quoted output is filtered and not verbatim.
    - Owner: build-engineer, to confirm with an unfiltered sbt check log. If the lines really do not appear, no action is needed.
  - Marker stat [acceptable] The Modify lines before and after are shown, though restated as bullets rather than raw stat output.

  Ownership: no violations. Every modified file (build.sbt, project/Versions.scala, project/HadoopClasspathGuard.scala, docker/services/Dockerfile, .gitignore) belongs to build-engineer. Versions.scala stays build-engineer's until Phase 2 ratification.
  Build-file security (law 6): the repair-02 edits add no process execution, network access, credential use, or writes outside build output. The only out-of-target write is markTestRun writing .claude/.last-test-run, which decision 21 ratifies.
  Regressions: none found.
ASSUMPTIONS:
  The work order's statement that emr-spark-8.1.0 provides scala-library 2.13.17 is taken as given. The 3.3.6 POM is not cached locally and is irrelevant to the choice.
  My belief that sbt prints "No tests to run" lines comes from knowledge of sbt 1.x defaults, not from observed output. That is why m6-b is a question.
RISKS:
  - Without a global *.xml.gz rule, a DBLP dump saved anywhere outside datasets/raw/ or datasets/downloads/ (for example datasets/dblp.xml.gz) would not be ignored and could be committed. dataset-engineer fixes the exact download paths in Phase 3, and the build-engineer .gitignore must follow them.
  - verifyHadoopClasspath matching is still heuristic (prior m5). A plain HTTP client calling an LLM API passes it.
  - repair-02.md tells build-engineer to write agent-report.md, but docs/agents.md section 3 reserves it for the orchestrator. The agent correctly declined. The human may want future repair orders to match section 3.
  - The hadoop fat jar now bundles scala-library 2.13.16. This still needs the Phase 4 EMR smoke test (R4).
MANUAL ACTION REQUIRED: Human accepts Scala 3.3.7 (R3) at Phase 2 ratification. Optionally route m6-b to build-engineer for an unfiltered sbt check log before ratifying.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Orchestrator appends this report to /home/rezas/ScholarChain/docs/agent-runs/phase-02/review-report.md. Then the human ratifies Phase 2 (including R3) and commits. After ratification, /home/rezas/ScholarChain/project/Versions.scala passes to dependency-updater.
```
