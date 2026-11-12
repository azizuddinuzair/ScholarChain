# Phase 2 work order: build and repository skeleton

Phase evidence directory: `docs/agent-runs/phase-02/`
Owning agent: `build-engineer`
Review: `code-reviewer` (read-only)
Spec source: `docs/course-spec.md`, "Phase 2: create the build and repository skeleton", adapted to the ratified decisions in `CLAUDE.md` and `docs/agents.md`.

## Orchestrator instructions

You are the orchestrator for Phase 2. Do not perform specialist work inline: do not edit build files, run repairs, or fix review findings yourself.

1. **Step 1 (foreground).** Use the `build-engineer` agent with the BUILD-ENGINEER WORK ORDER below, pasted verbatim. Run it in the foreground (`run_in_background: false`) and wait for its final report.
   - If it returns `BLOCKED-ON`, write `agent-report.md` first (step 2). Then stop, present the blocker, owner, and evidence to me, and wait. Do not route to another agent without my instruction.
   - If it returns `FAILED`, write `agent-report.md` first (step 2). Then stop and present the report.
2. **Write `docs/agent-runs/phase-02/agent-report.md`.** It must contain build-engineer's complete final report verbatim, under a one-line header naming the agent and the date. Do not summarize, edit, or reorder it.
3. **Step 2 (foreground).** Use the `code-reviewer` agent with the CODE-REVIEWER WORK ORDER below, pasted verbatim. Paste build-engineer's complete final report into its work order where indicated. Run it in the foreground and wait for its final report.
4. **Write `docs/agent-runs/phase-02/review-report.md`.** It must contain code-reviewer's complete final report verbatim, under a one-line header naming the agent and the date. Write it whatever the verdict or status, including `REQUEST_CHANGES`, `BLOCKED-ON`, and `FAILED`.
5. **Present to me:**
   - both STATUS lines and the reviewer verdict;
   - the findings grouped by owning agent;
   - the observed `sbt check` result;
   - the version ledger;
   - any MANUAL ACTION REQUIRED items.

   Then stop. Do not start a repair loop. I write `repair-NN.md`, `human-gate.md`, and `commit.txt`, and I commit.

You never write `prompt.md`, `human-gate.md`, `repair-NN.md`, or `commit.txt`. You never commit, push, or touch `.claude/.last-test-run`.

---

## BUILD-ENGINEER WORK ORDER

Use the build-engineer agent to create the ScholarChain sbt multi-project build and repository skeleton from scratch. Inspect the current repository state first.

If `java -version` does not report Java 17, or `sbt` is not on PATH, return `BLOCKED-ON human` immediately with the observed output. Do not install anything.

Then create only artifacts you own under `docs/agents.md` section 3. Before Phase 2 ratification, that includes creating `project/Versions.scala`.

### Toolchain and target platform (human-decided)

- **Local JDK:** Amazon Corretto 17. Compile with `-release 17` for both scalac and javac.
- **Deployment target:** Amazon EMR release `emr-spark-8.1.0`, which provides:
  - Apache Spark 4.1.1 on Scala 2.13.17;
  - Hadoop 3.4.2 (hadoop-mapred and YARN present);
  - Java 17.
- **Scala:** 3.3.x LTS, the latest patch that resolves (expected 3.3.9). Do not use Scala 3.8 or later. Their Scala-3-compiled standard library conflicts with the Scala 2.13 `scala-library` that Spark provides on the cluster.
- **sbt:** the latest 1.12.x patch (expected 1.12.14), pinned in `project/build.properties`. Do not use sbt 2.x.
- **Spark:** 4.1.1. **Hadoop:** 3.4.2.
- **Report the observed versions:**
  - `java -version`
  - `sbt --script-version`
  - `sbt about`

### Required sbt projects (ratified; IDs and directories are fixed)

| sbt project | Directory | Internal dependencies |
|---|---|---|
| `core` | `modules/core` | none |
| `hadoop` | `modules/hadoop` | `core`, `entityResolution` |
| `entityResolution` | `modules/entity-resolution` | `core` |
| `sparkAnalytics` | `modules/spark` | `core` |
| `storage` | `modules/storage` | `core` |
| `rag` | `modules/rag` | `core`, `storage` |
| `services` | `modules/services` | `core`, `storage`, `rag` |
| `tests` | `tests` | as needed for cross-module tests (decision 8); nothing depends on `tests` |

- Add no other internal edge.
- A root aggregate project aggregates all of the above.
- The `tests` project compiles test sources from `tests/contracts`, `tests/integration`, `tests/end-to-end`, and `tests/adversarial`. You define the source-root mapping. `test-engineer` owns the files.
- Provided dependencies do not propagate across `dependsOn`. Declare Spark and Hadoop explicitly on the `tests` Test classpath.

### Version ledger (ratified split, decisions 1 and 18)

| Version | Location | Notes |
|---|---|---|
| Library dependency versions | `project/Versions.scala` | values only, no coordinates |
| Scala compiler version | `project/Versions.scala` | human decision for this phase |
| Library coordinates | `project/Dependencies.scala` | reference `Versions` values; never version literals |
| sbt version | `project/build.properties` | |
| sbt plugin versions | inline in `project/plugins.sbt` | never in `Versions.scala` |
| scalafmt version | `.scalafmt.conf` | |

- No floating, `latest`, `+`, range, or SNAPSHOT versions anywhere.

### Required principles

- **Scala 3 everywhere.** Consume Spark artifacts with `CrossVersion.for3Use2_13`.
  - Use the Hadoop Java API and the Spark DataFrame and Java APIs.
  - Do not rely on Scala-2-macro features such as TypeTag-derived `spark.implicits._` encoders. Record this as a risk for `spark-engineer`.
  - Resolve any "conflicting cross-version suffixes" error with explicit exclusions, and report each one.
- **One JSON library:** uPickle, pinned.
- **One test framework:** MUnit, pinned. Keep it in Test scope only.
- **Provided scope** for Hadoop (prefer the shaded `hadoop-client-api` and `hadoop-client-runtime`) and Spark in `hadoop` and `sparkAnalytics`. The cluster supplies them.
- **Logging.**
  - `hadoop` and `sparkAnalytics` bundle no logging backend; the cluster supplies one.
  - Runtime projects get a logging implementation in Runtime scope only.
- **Spark tests on JDK 17.**
  - Set `Test / fork := true` in `sparkAnalytics` and `tests`.
  - Add the `--add-opens` and `--add-exports` JVM options that Spark 4 documents for Java 17. Do this now, so later local Spark tests do not fail on module access.
- **scalafmt** with `runner.dialect = scala3`, plus an sbt-file override so `.sbt` files format correctly.
- **`markTestRun` task.**
  - It updates `.claude/.last-test-run` only after the aggregated tests ran and passed in the same invocation (decision 21).
  - It must depend on the test tasks, so that running it alone still runs the tests first.
  - No other task, script, or tool writes the marker.
- **Aliases:** `fmt`, `check`, `packageJobs`, `dockerLocal`.
  - `check` runs, in order:
    1. `scalafmtCheckAll` and `scalafmtSbtCheck`;
    2. compilation, including Test;
    3. all tests and contract tests that need no AWS;
    4. `verifyHadoopClasspath` (below);
    5. `markTestRun`.
  - Tests that need live AWS are excluded from `check` by default. Gate them behind one documented mechanism (a tag or one named environment variable) and report it.
  - `packageJobs` builds assembly jars for `hadoop` and `sparkAnalytics`.
    - The `hadoop` jar bundles both `scala3-library_3` and `scala-library` (the MapReduce task classpath has no Scala).
    - The `sparkAnalytics` jar bundles `scala3-library_3` and excludes `scala-library`, Spark, and Hadoop (the cluster provides them).
  - `dockerLocal` builds local images for `services`.
- **Carried risk: Hadoop classpath** (`docs/agents.md` section 6, your Phase 2 obligation).
  - Wire the `hadoop` -> `entityResolution` edge so that no LLM client or AWS SDK library can reach the `hadoop` classpath. Use scoping or exclusions.
  - Add a deterministic sbt task, `verifyHadoopClasspath`, and include it in `check`. It inspects the resolved `hadoop` Compile and Runtime classpaths and fails with an actionable message if any of these appear:
    - organization `software.amazon.awssdk` or `com.amazonaws`;
    - `hadoop-aws`;
    - any LLM client library.
  - Splitting `entityResolution` into a separate sbt project needs a ratified change to `CLAUDE.md`. If you conclude that it is required, return `BLOCKED-ON human` instead of doing it.
- **Containers.** `docker/**` and `dockerLocal` use:
  - an Amazon Corretto 17 runtime image pinned to an exact version tag;
  - a non-root user;
  - percentage-based memory (`-XX:MaxRAMPercentage`, not a fixed `-Xmx`).

  If you cannot verify an image digest offline, pin the exact tag and list digest pinning under MANUAL ACTION REQUIRED.
- **Environment.** Build behavior depends only on explicitly documented environment variables. Report every one. Put no secrets, cloud endpoints, bucket names, account IDs, or deployment procedures in any build file.
- **No application logic.** Write no Scala source under any `modules/*/src` or `tests/**` tree.

### Create

- `build.sbt`
- `project/build.properties`
- `project/plugins.sbt`
- `project/Dependencies.scala`
- `project/Versions.scala`
- any other `project/*.scala` build helpers
- `.scalafmt.conf`
- `.jvmopts` or `.sbtopts`, if justified (sized for a WSL2 machine)
- `.gitattributes` and `.editorconfig`
- `.dockerignore` and `docker/**`
- `.gitignore`. It must ignore:
  - `.claude/settings.local.json` (decision 9);
  - `.claude/.last-test-run`;
  - `target/`, `project/target/`, `project/project/`;
  - `.bsp/`, `.metals/`, `.bloop/`;
  - IDE folders;
  - `.env` and `.env.*`;
  - `*.tfstate`, `*.tfstate.*`, `.terraform/`;
  - `*.pem` and keystores;
  - local dataset download areas, with a comment noting that `dataset-engineer` fixes the exact paths in Phase 3.
- A local compose file only if you can justify one now. Otherwise do not create it, and say why.
- Empty module source roots (`src/main/scala`, `src/test/scala` for each module).
- Empty top-level directories from the ratified ownership map. Placeholder files go only where your role file authorizes them. If your role file does not authorize a placeholder inside another owner's tree, leave the directory out and list it in your report.

Do not create `config/**` (domain-engineer), `datasets/**` content, `README.md`, or anything under `docs/`.

### Verify (observed output only)

The first sbt run downloads dependencies. Use a long command timeout instead of retrying.

Inspect `.gitignore` with the Read tool, not with shell commands. The guard blocks any shell command that mentions `.env`, by design.

1. Run `sbt about`.
2. Run `sbt Test/compile` on the clean repository state.
3. Run `sbt projects` and the internal dependency graph:
   - show that there are no cycles;
   - show that the edges equal the table above exactly.
4. Run `sbt "inspect tree markTestRun"`, or equivalent, to show that `markTestRun` depends on the aggregated tests.
5. Run `sbt hadoop/dependencyTree` (add `addDependencyTreePlugin` if needed) and `verifyHadoopClasspath`. This is the Phase 2 closing evidence for the carried classpath risk.
6. Run `sbt packageJobs`. List the jar paths and sizes. Show `jar tf` counts proving which Scala, Spark, and Hadoop classes each jar includes or excludes.
7. Do not run `dockerLocal` unless Docker is available. Report whether it was run.
8. Run `sbt check` last, after your final edit, so the Stop hook sees a fresh marker. Show `stat` of `.claude/.last-test-run` before and after.

### Report

Use the report contract in `docs/agents.md` section 10. Under `VALIDATION RESULTS` and `RISKS`, include:

- the complete version ledger, with each value's file;
- the module dependency graph;
- the environment-variable input surface;
- the `check` alias definition;
- packaging choices and the jar evidence;
- the hadoop classpath evidence;
- the AWS-test gating mechanism;
- the directories you created and the ones you skipped;
- every compatibility risk involving Scala 3, Hadoop 3.4.2, Spark 4.1.1, and Java 17. At least:
  - Spark on Scala 3 is unofficial;
  - no TypeTag encoders;
  - `scala-library` provided by the cluster versus `scala3-library` bundled;
  - running MapReduce steps on an `emr-spark-8.1.0` cluster still needs a bounded cluster smoke test (Phase 4 and Phase 12).

---

## CODE-REVIEWER WORK ORDER

Use the code-reviewer agent to perform an adversarial read-only review of the Phase 2 build and repository skeleton.

Inputs: the current repository files and build-engineer's final report, pasted below.

[ORCHESTRATOR: paste build-engineer's complete final report here]

Review in this order. Verify every candidate finding against the actual files before reporting it.

1. **Gate criteria.**
   - Is there no application logic?
   - Did the report show observed `sbt Test/compile` and `sbt check` success?
   - Is the module graph acyclic and exactly equal to the ratified edges in `CLAUDE.md`?
2. **Version ledger.**
   - Library versions appear only in `project/Versions.scala`, and that file contains no coordinates.
   - `project/Dependencies.scala` contains no version literals.
   - The sbt version, plugin versions, and scalafmt version sit in their decision-18 files.
   - There are no floating, ranged, `latest`, or SNAPSHOT versions anywhere.
   - Scala is 3.3.x LTS. sbt is 1.x. Spark is 4.1.1. Hadoop is 3.4.2. The JVM target is 17.
3. **`markTestRun` and the marker.**
   - The marker cannot be refreshed unless the tests ran and passed in the same invocation.
   - Nothing else writes `.claude/.last-test-run`.
   - The `check` alias order matches the work order.
4. **Carried risk: the hadoop classpath.**
   - The `hadoop` -> `entityResolution` wiring cannot pull an AWS SDK or LLM client onto the `hadoop` classpath.
   - `verifyHadoopClasspath` would actually fail on such a library; it is not ceremonial.
   - `check` runs it.
5. **Scope correctness.**
   - Spark and Hadoop are Provided.
   - Test libraries are Test scope.
   - Logging backends are Runtime scope only, in runtime projects.
   - There are no cross-version suffix conflicts.
   - The assembly contents match the stated packaging rules.
6. **Build-code safety (accepted risk M7: sbt executes build code).** Check every `.sbt` and `project/*.scala` file for:
   - network calls;
   - process execution;
   - environment reads beyond the documented surface;
   - file writes other than the marker and normal build outputs;
   - secrets, endpoints, or deployment logic.
7. **Ownership.**
   - Every created or modified path is owned by `build-engineer`, or is `project/Versions.scala` created in Phase 2.
   - No files were written in other owners' trees beyond placeholders the role file authorizes.
   - `.gitignore` covers `.claude/settings.local.json`, the marker, secrets, Terraform state, and build outputs.
8. **Containers.**
   - The image tag is pinned.
   - The user is non-root.
   - Memory is percentage-based.
   - There are no secrets.
9. **Report honesty.** Every command the report claims as successful has observed output in the report.

For each finding provide:

- severity (critical, major, minor);
- file and line;
- a concrete failure input or scenario;
- the expected impact;
- the owning agent.

Return `APPROVE` or `REQUEST_CHANGES` within the report contract in `docs/agents.md` section 10. Do not edit any file.