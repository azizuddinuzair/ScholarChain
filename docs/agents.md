# ScholarChain agent ownership map

This file is constitutional and authoritative. It is owned by `factory-engineer`, imported by `CLAUDE.md`, and changes only through a human-ratified constitutional diff followed by a session restart. It refines the "Agent authority and ownership matrix" in `docs/course-spec.md` to exact repository paths using the spec's "Recommended repository layout" and the human's Phase 1 ownership decisions.

## 1. Topology

- The main Claude Code session is the orchestrator. It has no file under `.claude/agents/`. It interprets the human work order, invokes the owning subagent, reads its report, invokes test or review agents when the phase requires them, routes `BLOCKED-ON` dependencies, and presents results to the human.
- The orchestrator never performs a specialist's work inline.
- Subagents do not invoke one another. All routing passes through the orchestrator. A subagent that needs another owner's work returns `BLOCKED-ON` with the owner and evidence; the orchestrator routes it, validates the repair, and reruns the blocked agent in a fresh context.
- Each subagent receives only its role file, `CLAUDE.md` (with this file), the current work order, and any prior reports explicitly pasted into the work order.

Orchestrator protocol (amendment 5):

- The orchestrator pastes work orders, rules, and cited review findings in full into the subagent prompt, never as file references or summaries.
- The orchestrator adds no commentary to rules.
- The orchestrator runs work-order steps strictly one after another.
- The orchestrator writes phase reports only with the Edit or Write tool (`CLAUDE.md`, edit rule).

## 2. Agent catalog

Agent classes: **constitutional** (writes the control plane), **implementation** (writes owned source or data artifacts), **test** (writes test territory only), **reviewer** (no write tools), **operator** (executes approved scripts and authors nothing, except `deploy-engineer`'s ratified `Write` grant limited to release records under `releases/**`).

| Agent | Class | Tools | Model |
|---|---|---|---|
| `factory-engineer` | constitutional | Read, Grep, Glob, Write, Edit, Bash | inherit |
| `build-engineer` | implementation | Read, Grep, Glob, Write, Edit, Bash | inherit |
| `domain-engineer` | implementation | Read, Grep, Glob, Write, Edit, Bash | inherit |
| `dataset-engineer` | implementation | Read, Grep, Glob, Write, Edit, Bash | inherit |
| `hadoop-engineer` | implementation | Read, Grep, Glob, Write, Edit, Bash | inherit |
| `entity-resolution-engineer` | implementation | Read, Grep, Glob, Write, Edit, Bash | inherit |
| `spark-engineer` | implementation | Read, Grep, Glob, Write, Edit, Bash | inherit |
| `storage-engineer` | implementation | Read, Grep, Glob, Write, Edit, Bash | inherit |
| `rag-engineer` | implementation | Read, Grep, Glob, Write, Edit, Bash | inherit |
| `service-engineer` | implementation | Read, Grep, Glob, Write, Edit, Bash | inherit |
| `test-engineer` | test | Read, Grep, Glob, Write, Edit, Bash | inherit |
| `code-reviewer` | reviewer | Read, Grep, Glob | inherit |
| `infra-engineer` | implementation | Read, Grep, Glob, Write, Edit, Bash | inherit |
| `deploy-engineer` | operator | Read, Grep, Glob, Write, Bash (Write limited to `releases/**`) | inherit |
| `experiment-engineer` | implementation | Read, Grep, Glob, Write, Edit, Bash | inherit |
| `documentation-engineer` | implementation | Read, Grep, Glob, Write, Edit, Bash | sonnet |
| `incident-responder` | implementation | Read, Grep, Glob, Write, Edit, Bash | inherit |
| `dependency-updater` | implementation | Read, Grep, Glob, Edit, Bash | sonnet |

No agent receives MCP tools in this ratification. MCP tools may be granted later by explicit tool name only, through a ratified amendment (see section 9).

## 3. Artifact ownership map (one writer per path)

Globs use `**` for any depth. A path is owned by the most specific matching row. Every row has exactly one writer.

Nested paths (amendment 7, from autograder warning O02). Where one row names a path inside another row's glob, the more specific row wins, and the enclosing glob does not cover that path. So `project/Versions.scala` (`dependency-updater`) wins over `project/**` (`build-engineer`); `docs/agents.md` and `docs/agent-runs/README.md` (`factory-engineer`), `docs/agent-runs/phase-*/**` (human, and the orchestrator for its three report files), `docs/incidents/**` (`incident-responder`), and `docs/course-spec.md` (human) win over `docs/**` (`documentation-engineer`); `evaluation/entity-resolution/**` (`entity-resolution-engineer`) wins over `evaluation/**` (`experiment-engineer`); and `evaluation/entity-resolution/gold-labels.csv` (human) wins over both. Each file therefore still has exactly one writer. This rule states the existing precedence and changes no owner.

The constitutional rows for `**/CLAUDE.md`, `**/CLAUDE.local.md`, `.claude/rules/**`, and `.claude/skills/**` take precedence over every directory row (for example, `modules/core/CLAUDE.md` is constitutional, not `domain-engineer`'s). `.claude/.last-test-run` takes precedence over the `.claude/**` rows.

| Path | Owner | Notes |
|---|---|---|
| `CLAUDE.md` | `factory-engineer` | constitutional; root project memory |
| `**/CLAUDE.md` (any depth below the root) | `factory-engineer` | constitutional; overrides every directory row (section 5, decision 17) |
| `CLAUDE.local.md` and `**/CLAUDE.local.md` (any depth) | `factory-engineer` | constitutional; overrides every directory row (section 5, decision 17) |
| `docs/agents.md` | `factory-engineer` | constitutional |
| `docs/agent-runs/README.md` | `factory-engineer` | constitutional; evidence format only |
| `.claude/agents/**` | `factory-engineer` | constitutional |
| `.claude/hooks/**` | `factory-engineer` | constitutional |
| `.claude/commands/**` | `factory-engineer` | constitutional |
| `.claude/rules/**` | `factory-engineer` | constitutional (section 5, decision 17) |
| `.claude/skills/**` | `factory-engineer` | constitutional (section 5, decision 17) |
| `.claude/settings.json` | `factory-engineer` | constitutional |
| `.mcp.json` | `factory-engineer` | constitutional |
| `build.sbt` | `build-engineer` | |
| `project/**` | `build-engineer` | every file except `project/Versions.scala` after Phase 2 ratification |
| `project/build.properties` | `build-engineer` | the sbt version (section 5, decision 18) |
| `project/plugins.sbt` | `build-engineer` | sbt plugin coordinates with their versions inline; plugin versions never live in `project/Versions.scala` (section 5, decision 18) |
| `project/Dependencies.scala` | `build-engineer` | library coordinates (organization, name, scope, module wiring) that reference version values from `project/Versions.scala`; never version literals (section 5, decision 1) |
| `project/Versions.scala` | `dependency-updater` | library dependency version values only, no coordinates, no sbt, plugin, or scalafmt versions (decision 18); created by `build-engineer` in Phase 2; after Phase 2 ratification `dependency-updater` is its sole writer, including adding and removing version entries (section 5, decision 1) |
| `.scalafmt.conf` | `build-engineer` | includes the scalafmt version (section 5, decision 18) |
| `.dockerignore` | `build-engineer` | section 5, decision 20 |
| `.jvmopts` | `build-engineer` | section 5, decision 20 |
| `.sbtopts` | `build-engineer` | section 5, decision 20 |
| `.gitattributes` | `build-engineer` | section 5, decision 20 |
| `.editorconfig` | `build-engineer` | section 5, decision 20 |
| `.gitignore` | `build-engineer` | must ignore `.claude/settings.local.json` (added in Phase 2) |
| `.claude/settings.local.json` | human | personal and gitignored; no agent writes |
| `~/.claude/**` (user-level, outside the repository) | human | no agent writes; denied by an `Edit(~/.claude/**)` permission rule and by `protect-constitution.sh` (section 5, decision 17) |
| `config/**` | `domain-engineer` | versioned configuration files, including `config/local-placeholders.conf` (placeholder names and environment-variable names only; real secret values exist only in the human's shell environment) (section 5, decision 14) |
| `docker/**` | `build-engineer` | container build files not generated by sbt (section 5, decision 13) |
| local compose file at repository root (`compose.yaml` or `docker-compose.yml`) | `build-engineer` | only when justified |
| `.claude/.last-test-run` | `build-engineer` | created and updated only by the `markTestRun` sbt task at the end of a passing `sbt check`; no agent writes, touches, copies, or moves it with any tool (section 5, decision 21) |
| `modules/core/**` | `domain-engineer` | includes `modules/core/src/test/**` |
| `datasets/**` | `dataset-engineer` | `dataset-manifest.yaml`, `scripts/`, `schemas/`, `samples/`, license records |
| `modules/hadoop/**` | `hadoop-engineer` | includes `modules/hadoop/src/test/**` |
| `modules/entity-resolution/**` | `entity-resolution-engineer` | includes `modules/entity-resolution/src/test/**` and the pure blocking-key and match-feature functions that `modules/hadoop` calls |
| `modules/entity-resolution-llm/**` | `entity-resolution-engineer` | includes `modules/entity-resolution-llm/src/test/**`; sbt project `entityResolutionLlm`: batch decision runner, LLM adjudication adapters (network client and adjudication port implementation), adjudication cache store, gold-set evaluation harness under `src/test` (section 5, decision 23) |
| `prompts/entity-resolution/**` | `entity-resolution-engineer` | LLM adjudication prompts |
| `evaluation/**` | `experiment-engineer` | evaluation datasets, harnesses, and results, except `evaluation/entity-resolution/**` (section 5, decision 15) |
| `evaluation/entity-resolution/**` | `entity-resolution-engineer` | review queues and evaluation outputs, including gold-derived outputs (gold-label rule in `CLAUDE.md`); except `gold-labels.csv` |
| `evaluation/entity-resolution/gold-labels.csv` | human | human-reviewed gold labels; no agent writes; never read by code under `src/main` |
| `modules/spark/**` | `spark-engineer` | includes `modules/spark/src/test/**` |
| `modules/storage/**` | `storage-engineer` | includes `modules/storage/src/test/**` |
| `modules/rag/**` | `rag-engineer` | includes `modules/rag/src/test/**` |
| `prompts/runtime/**` | `rag-engineer` | versioned runtime prompts |
| `prompts/schemas/**` | `rag-engineer` | runtime model output schemas |
| `modules/services/**` | `service-engineer` | includes `modules/services/src/test/**` |
| `tests/**` | `test-engineer` | every file under `tests/`, including `contracts/`, `integration/`, `end-to-end/`, `adversarial/`; the sbt subproject rooted at `tests/` is defined in `build.sbt` by `build-engineer` |
| `infra/**` | `infra-engineer` | `infra/terraform/environments/`, `infra/terraform/modules/` |
| `scripts/**` | `infra-engineer` | `plan.sh`, `deploy.sh`, `rollback.sh`, `smoke-test.sh`, `run-bounded-pipeline.sh`, `cleanup.sh`, and later automation scripts |
| `.github/**` | `infra-engineer` | includes optional workflows under `.github/workflows/` that only call `scripts/` |
| `releases/**` | `deploy-engineer` | release manifest and release records; the only path `deploy-engineer` writes with the `Write` tool; new files only |
| `evidence/**` | `deploy-engineer` | written only by running `scripts/archive-evidence.sh`, never by a file-writing tool; bulk evidence goes to S3 and only manifests are committed |
| `experiments/**` | `experiment-engineer` | manifests, collectors, raw results (immutable after collection) |
| `load-tests/**` | `experiment-engineer` | |
| `README.md` | `documentation-engineer` | |
| `reports/**` | `documentation-engineer` | final report and derived tables |
| `docs/**` | `documentation-engineer` | except `docs/agents.md`, `docs/agent-runs/**`, `docs/incidents/**`, `docs/course-spec.md` |
| `docs/incidents/**` | `incident-responder` | |
| `docs/course-spec.md` | human | no agent writes |
| `LICENSE` | human | no agent writes |
| `docs/agent-runs/phase-NN/agent-report.md`, `review-report.md`, `test-report.md` | orchestrator (main session) | assembled verbatim from agent final reports; no subagent writes |
| `docs/agent-runs/phase-*/**` (all other files, including `prompt.md`, `human-gate.md`, `commit.txt`, `repair-NN.md`) | human | no agent writes, including the orchestrator |

Agents that own nothing on disk: `code-reviewer` (review verdicts are returned as its final report and archived as `review-report.md`). `dependency-updater` writes no report files; its dependency update report is its final report only. `deploy-engineer` returns deployment execution reports as its final report, which the orchestrator archives as `agent-report.md`.

Any path that no row above matches has no owner (section 6).

## 4. Module dependency boundaries

Defined in `CLAUDE.md`. Summary: `core` depends on nothing internal; `entityResolution`, `sparkAnalytics`, and `storage` depend only on `core`; `hadoop` depends on `core` and `entityResolution` (ratified batch-to-batch edge, decision 2); `entityResolutionLlm` depends on `core` and `entityResolution` (ratified batch-to-batch edge, decision 23, amendment 6), and no application project depends on it; `rag` depends on `core` and `storage`; `services` depends on `core`, `storage`, and `rag`. These two are the only batch-to-batch edges. No cycles: `entityResolution` never depends on `hadoop` or `entityResolutionLlm`, `hadoop` never depends on `entityResolutionLlm`, and no project depends on `services`.

Test-only `tests` project (amendment 4): the `tests` sbt project, rooted at `tests/`, is test-only and is not an application project. Its files are owned by `test-engineer`, and `build-engineer` defines it in `build.sbt` (decision 8). It may depend on any application project with `test->compile` scope only. It has no Compile sources. No project depends on it. This exemption does not permit any production edge into `services` or between batch projects.

## 5. Ratified decisions

The human decided the items below in ratified amendments: decisions 1 through 12 in amendment 1, a revised decision 1 plus decisions 13 through 16 in amendment 2 (both Phase 1), decisions 17 through 21 in amendment 3 (Phase 1 repair round 4, `docs/agent-runs/phase-01/repair-04.md`), and decision 22 in amendment 4 (Phase 3, from Phase 2 remaining risk 1 only, `docs/agent-runs/phase-02/human-gate.md`; the test-only `tests` project exemption from Phase 2 remaining risk 2 is recorded in section 4, not as a decision). Amendment 5 (Phase 4, from the items queued in `docs/agent-runs/phase-03/human-gate.md`, "Guard and process incidents", and `docs/agent-runs/phase-03/repair-01.md`) adds no numbered decision: it makes the guard rule and the edit rule constitutional in `CLAUDE.md`, adds the orchestrator protocol to section 1, narrows one over-blocking `guard-dangerous.sh` pattern, makes its segmenting split on newlines, and records the environment-dump command-word gaps as KNOWN-GAP hook tests (section 9), and corrects this heading and introduction. Amendment 6 (Phase 5, from the human decisions in `docs/agent-runs/phase-05/prompt.md` and the items queued in `docs/agent-runs/phase-04/human-gate.md`, Session A "Known gaps") adds decision 23 and four more KNOWN-GAP hook tests (section 9); Phase 5 repair 01 (human rulings 1 to 8 in `docs/agent-runs/phase-05/repair-01.md`) revises decision 23 and adds the gold-label rule to `CLAUDE.md` before ratification, and Phase 5 repair 02 (human rulings 1 to 6 in `docs/agent-runs/phase-05/repair-02.md`) revises both again before ratification. Amendment 7 (Phase 10 Session A, `docs/agent-runs/phase-10/prompt-session-a.md`; sources: autograder V1 finding R03, autograder V1 warning O02, Phase 9 incident I9 and deferred item D73, and deferred item D06) adds decision 24, adds explicit DynamoDB and S3 Vectors deletion rules to `guard-dangerous.sh` (section 9), and states the nested-paths precedence rule in section 3 without changing any owner. D06 needs no change, because decision 22 already pins the versions. Amendment 8 (Phase 14 pre-flight, `docs/agent-runs/phase-14/prompt-amendment-08.md`; source: human-run read-only EMR release checks on 2026-11-23 in us-east-2) revises decision 22: Hadoop MapReduce jobs target `emr-7.14.0` and Spark jobs target `emr-spark-8.1.0`, because `emr-spark-8.1.0` has no Hadoop application. It adds no numbered decision and changes no owner. They replace the earlier proposals and assumptions. Like every constitutional text, they take effect only after the human ratifies this diff and restarts the session.

1. **Dependency ownership (value and structure split; revised in amendment 2).** `project/Versions.scala` contains version values only. `build-engineer` creates it in Phase 2. After Phase 2 ratification, `dependency-updater` is its sole writer, including adding and removing version entries; version changes stay limited to patch and minor upgrades, or explicitly approved major upgrades. `build-engineer` owns `project/Dependencies.scala` (library coordinates), `build.sbt`, and every other file under `project/`, and never edits `project/Versions.scala` after Phase 2 ratification. To add a dependency, `build-engineer` adds the coordinates to `project/Dependencies.scala` and returns `BLOCKED-ON dependency-updater` for the version entry. To remove a dependency, `build-engineer` removes the coordinates and `dependency-updater` then removes the unused version entry. `dependency-updater` never adds, removes, or rescopes coordinates. `project/Versions.scala` is the only path whose writer changes over time. It never has two writers at once.
2. **Blocking keys.** `entity-resolution-engineer` owns the pure blocking-key and match-feature functions in `modules/entity-resolution`. `hadoop-engineer` owns the MapReduce jobs that call them and never reimplements them. `hadoop` depends on `core` and `entityResolution`. `entityResolution` depends on `core` only. The classpath risk of this edge is carried in section 6 (amendment 2).
3. **Prompts.** `entity-resolution-engineer` owns `prompts/entity-resolution/**`. `rag-engineer` owns `prompts/runtime/**` and `prompts/schemas/**`.
4. **Gold set.** `entity-resolution-engineer` owns `evaluation/entity-resolution/**`, except `evaluation/entity-resolution/gold-labels.csv`, which is human-owned. Matching logic under any `src/main` never reads the gold labels. The full gold-label rule, which also covers gold-derived artifacts, is in `CLAUDE.md`, "Engineering laws" (amendment 6).
5. **Releases.** `deploy-engineer` holds `Write`, limited by its role file to `releases/**`. It still never edits Terraform, scripts, application source, or any other path.
6. **Evidence.** `deploy-engineer` owns `evidence/**`, which is written only by running `scripts/archive-evidence.sh`. Bulk evidence goes to S3, and only manifests are committed.
7. **Dependency update reports.** No separate files. The update report is `dependency-updater`'s final report only.
8. **Tests sbt project.** `build-engineer` defines an sbt subproject rooted at `tests/` in `build.sbt`. `test-engineer` owns every file under `tests/**`.
9. **Personal settings.** `.claude/settings.local.json` is human-owned and must be gitignored. `build-engineer` adds the ignore rule in Phase 2. No agent writes the file.
10. **Local secret placeholders.** `config/local-placeholders.conf` is owned by `domain-engineer` (under `config/**`, decision 14) and contains placeholder names only. Real secret values exist only in the human's shell environment.
11. **Unowned paths.** For any new top-level path, or any path that no section 3 row matches, the agent returns `BLOCKED-ON human`. Assigning an owner is a constitutional change.
12. **Phase records.** The orchestrator may write `agent-report.md`, `review-report.md`, and `test-report.md` under `docs/agent-runs/phase-NN/`. It never writes `prompt.md`, `human-gate.md`, `commit.txt`, or `repair-NN.md`, which are human-owned. `protect-constitution.sh` enforces this for file-writing tools. Its shell-command check is heuristic (section 6). Append-only records and no orchestrator overwrite of an existing report are enforced by convention and review, not by hooks.
13. **Container build files.** `build-engineer` owns `docker/**`.
14. **Configuration.** `domain-engineer` owns `config/**`, including `config/local-placeholders.conf`.
15. **Evaluation.** `experiment-engineer` owns `evaluation/**`, except `evaluation/entity-resolution/**` (`entity-resolution-engineer`, decision 4) and `evaluation/entity-resolution/gold-labels.csv` (human).
16. **Remaining prompt paths.** Paths under `prompts/` other than `prompts/entity-resolution/**`, `prompts/runtime/**`, and `prompts/schemas/**` stay unassigned. An agent that needs one returns `BLOCKED-ON human` (section 6).
17. **Claude Code memory and configuration files (amendment 3).** `CLAUDE.md` and `CLAUDE.local.md` at any depth, `.claude/rules/**`, and `.claude/skills/**` are constitutional and owned by `factory-engineer`. Only `factory-engineer` writes them, through a ratified constitutional diff, and these rows take precedence over directory rows. The user-level `~/.claude/**` is human-owned, and no agent writes it. The human has amended the seed role file `.claude/agents/factory-engineer.md` to list these paths among its owned artifacts, so the role file and this map agree (Phase 1 repair round 6).
18. **Version ownership scope (amendment 3).** `project/Versions.scala` holds library dependency versions only (`dependency-updater`, decision 1). `build-engineer` owns the sbt version (`project/build.properties`), sbt plugin versions (inline in `project/plugins.sbt`), and the scalafmt version (`.scalafmt.conf`). `dependency-updater` proposes updates to these by returning `BLOCKED-ON build-engineer` with the proposed version and its release-note and advisory evidence.
19. **Rollback execution (amendment 3).** `deploy-engineer` is the only agent that executes `scripts/rollback.sh`, and only after human approval recorded in its work order (`/rollback`). `incident-responder` diagnoses, recommends a rollback with evidence, and writes `docs/incidents/**`. It never executes `scripts/rollback.sh` or any other recovery action.
20. **Root build dotfiles (amendment 3).** `build-engineer` owns `.dockerignore`, `.jvmopts`, `.sbtopts`, `.gitattributes`, and `.editorconfig`.
21. **Test marker (amendment 3).** Only the sbt `markTestRun` task creates or updates `.claude/.last-test-run`. `protect-constitution.sh` blocks file-writing tools and common shell writes (touch, redirection, cp, mv, tee, and others) that target it, for every agent, and a permission rule denies `Edit(./.claude/.last-test-run)`. Shell coverage is heuristic (section 6). The marker alone is never accepted as test evidence; reports carry the observed `sbt check` output. Phase 2 note for `build-engineer`: `markTestRun` must not refresh the marker unless the tests ran and passed in the same invocation.
22. **Target platform pin (amendment 4, revised by amendment 8).** Source: Phase 2 remaining risk 1, `docs/agent-runs/phase-02/human-gate.md`; amendment 8: `docs/agent-runs/phase-14/prompt-amendment-08.md`.
    - **Target runtime (amendment 8).** Two Amazon EMR releases. Hadoop MapReduce jobs run on `emr-7.14.0` (Hadoop 3.4.2, Java 17). Spark jobs run on `emr-spark-8.1.0` (Spark 4.1.1, Spark-provided scala-library 2.13.17, Java 17). Changing either target EMR release is a human decision, recorded by a ratified amendment.
    - **Evidence (amendment 8).** Human-run read-only checks on 2026-11-23 at 21:57 in us-east-2 found that `emr-spark-8.1.0` has no Hadoop application. Its applications are AmazonCloudWatchAgent 1.300034.0, JupyterEnterpriseGateway 2.6.0, Livy 0.9.0, and Spark 4.1.1. `emr-7.14.0` provides Hadoop 3.4.2 and Spark 3.5.8. For comparison, `emr-7.13.0` provides Hadoop 3.4.2 and `emr-7.12.0` provides Hadoop 3.4.1. The amendment 4 assumption that `emr-spark-8.1.0` provides Hadoop 3.4.x was wrong.
    - **Scala.** `scala3` in `project/Versions.scala` must satisfy all of these: it is a Scala 3.3.x LTS patch; its `scala3-library_3` POM depends on a `scala-library` no newer than the scala-library that the Spark target release provides (2.13.17 in `emr-spark-8.1.0`; Scala 3.3.7 at ratification); and it is never Scala 3.8 or later, whose Scala-3-compiled standard library conflicts with Spark's provided scala-library.
    - **Spark and Hadoop (amendment 8).** In `project/Versions.scala`, `spark` matches 4.1.x and does not exceed 4.1.1 (the Spark target release, `emr-spark-8.1.0`), and `hadoop` matches 3.4.x and does not exceed 3.4.2 (the Hadoop target release, `emr-7.14.0`).
    - **JVM target.** scalac `-release 17` and javac `--release 17` stay as they are. The build JDK is 17.
    - **Verification duty.** Before proposing or making any change to `scala3`, `spark`, or `hadoop`, `dependency-updater` checks this rule against the published POMs and the EMR release notes and puts that evidence in its report. If the change would violate the rule, it returns `BLOCKED-ON human`.
23. **LLM adjudication module (amendment 6, revised by Phase 5 repairs 01 and 02).** Source: the Phase 5 human decisions in `docs/agent-runs/phase-05/prompt.md` and the human rulings in `docs/agent-runs/phase-05/repair-01.md` and `docs/agent-runs/phase-05/repair-02.md`. The binding rules are in `CLAUDE.md` (the `entityResolutionLlm` rules under "Module dependency boundaries" and the gold-label rule under "Engineering laws"); this entry records them.
    - **Human decisions.** (1) LLM adjudication uses a local open model served by Ollama, at no cost. The model tag and digest are pinned in Phase 5 Session B. (2) The LLM network client lives in a new sbt project that `hadoop` does not depend on. (3) The gold set is labeled by the human only (decision 4). It is split by a stable hash of the candidate-pair ID into a dev half, used for threshold tuning, and a test half, used for reported metrics (gold-label rule in `CLAUDE.md`).
    - **Project.** The application project `entityResolutionLlm`, rooted at `modules/entity-resolution-llm`, is owned by `entity-resolution-engineer` (section 3), including `modules/entity-resolution-llm/src/test/**`. `build-engineer` defines it in `build.sbt` according to `CLAUDE.md`, and `verifyHadoopClasspath` keeps passing.
    - **Internal dependencies.** `core` and `entityResolution` only.
    - **No dependents.** No application project depends on it. The test-only `tests` project may depend on it with `test->compile` scope only (section 4, amendment 4 rule).
    - **Contents.** The entity-resolution batch decision runner, the LLM adjudication adapters, the adjudication cache store, and the gold-set evaluation harness. An adapter is the LLM network client plus the implementation of the adjudication port defined in `entityResolution`. The adjudication cache store reads and writes cached responses. The gold-set evaluation harness lives under `modules/entity-resolution-llm/src/test`.
    - **LLM client scope.** Every LLM network client used for entity-resolution adjudication lives here and nowhere else. LLM and embedding clients for runtime retrieval and query answering (Phases 7 to 9) are governed by those phases and their owners.
    - **Network.** Its network calls go only to the configured LLM endpoint. From Phase 5 until a ratified amendment changes it, the configured LLM endpoint host must be a loopback address (`127.0.0.1`, `::1`, or `localhost`), and every address that host resolves to must also be a loopback address. The client follows no redirects and uses no proxy; environment and system proxy settings are ignored. Configuration validation and the client both enforce this, and reject any other host or resolved address. Changing that needs a ratified amendment.
    - **Gold labels.** The gold-label rule in `CLAUDE.md`, "Engineering laws", applies. It is stated in full only there.
    - **LLM output cannot change data.** No LLM output alters a source record. An LLM decision may only accept, reject, or abstain on a candidate pair it was given. An adjudication response may cite only field names present in its input; a response that cites any other field name is invalid. Every identifier in a response must be one of the identifiers of the candidate pair it was given; any other identifier makes the response invalid.
    - **Pure parts stay pure.** Prompt rendering, the strict JSON output schema, response parsing and validation, abstention, cache-key computation, and the adjudication port are pure, deterministic definitions in `entityResolution`. Of the LLM adjudication path, only the adapters, the adjudication cache store, and the batch runner live in `entityResolutionLlm`. Cache I/O never lives in `entityResolution`.
24. **Stop-hook loop (amendment 7).** Source: Phase 9 incident I9 and deferred item D73 (`docs/agent-runs/phase-09/human-gate.md`; `verify-tests-ran.sh` blocked a subagent and the orchestrator nine times in a row, twice, until Claude Code's own block cap), and the human ruling of 2026-11-22 in `docs/agent-runs/phase-10/prompt-session-a.md`. `verify-tests-ran.sh` behaves as follows:
    - **Detection.** It detects the files listed in section 9 that are newer than `.claude/.last-test-run`, or that exist when the marker does not. Phase 10 Session A repair 01 (ruling R4) widens detection from `prompts/schemas/**` to `prompts/**`, adds `docker/**`, and also detects `docs/**` and `*.md` files at any depth so that they can be classified. Root build dotfiles stay undetected (carried limitation: rarely edited, `build-engineer` only).
    - **Classification.** Every stale path is classified (repair 01, ruling R4).
      - A path is always "code" when it is a `*.scala`, `*.sbt`, or `*.java` file, lies under any `src/` directory, or lies under `prompts/`, `project/`, or `config/`. All of `prompts/**` is code, including `*.md` files, because `prompts/runtime/**` and `prompts/schemas/**` are loaded by code and tests. `project/**` and `config/**` were detected as code before amendment 7, so their `*.md` files stay code and no earlier block is lost.
      - Otherwise a path is "docs-only" when it lies under `docs/`, or is a `*.md` file outside any `src/` directory and outside `prompts/`. Module README files such as `modules/x/README.md` are docs-only.
      - Every other path, including `docker/**` and any unknown path, is "code" (fail-closed).
      - If every stale path is docs-only, the stop is allowed with no message. A change set with at least one stale code path is never docs-only.
    - **`stop_hook_active`.** The hook reads this field from its stdin JSON the same way it reads its other fields. Only the JSON boolean `true` counts. A missing field, `false`, a string, unparseable input, or a missing `jq` all count as false. The hook keeps no state between calls and decides from this field alone (repair 01, ruling R2).
    - **First stop attempt (the floor).** If code paths are stale (or the marker is missing) and `stop_hook_active` is false, the stop is blocked with exit 2 and the same message as before, telling the agent to run `sbt check`. Claude Code sends `false` when the stop attempt does not follow a stop-hook block in the same turn, so the first stop attempt after a code edit with a stale or missing marker is always blocked. This stays a floor invariant.
    - **Further stop attempts (one block, then warn).** If code paths are stale and `stop_hook_active` is true, the stop is allowed with exit 0 and a visible warning: `{"systemMessage": "..."}` on stdout, and the same text on stderr. Claude Code sends `true` on every further stop attempt in that turn while it is continuing because of a stop-hook block, so every such attempt is allowed with the warning, including attempts made after more code edits during that continuation. The warning says that tests were not verified after the last code edit, and that the step report, the reviewer, and the human gate must record this. An agent that stops this way reports it under TEST RESULTS and RISKS. `code-reviewer` and the human gate record it, and the work is not done until `sbt check` passes.
    - **Fresh marker.** The stop is allowed, as before.
    - **Marker and secrets.** The hook never writes or refreshes the marker, and never reads `.env` files or other secret material.

Accepted as proposed:

- Module directories `modules/entity-resolution` (sbt `entityResolution`) and `modules/spark` (sbt `sparkAnalytics`).
- `code-reviewer` holds no `Bash` and no write tool.
- Name-based constitutional protection (section 9, identity limitation) is an accepted, documented RISK.
- MCP servers stay UNVERIFIED, and no agent receives MCP tools.
- `guard-dangerous.sh` over-blocking is accepted (section 9).
- `infra-engineer` owns all of `.github/**`.
- Only the sbt `markTestRun` task writes `.claude/.last-test-run`.
- Live AWS inspection by `infra-engineer` needs per-command human approval.
- Permission rules assume Claude Code starts from the repository root.
- `build-engineer` creates empty module source roots and empty top-level directories from the ratified ownership map, as documented in its role file (amendment 2).

## 6. Unassigned paths and carried risks (open)

No agent writes to these paths until the human ratifies an owner. An agent that needs one returns `BLOCKED-ON human` with this section as evidence (decision 11).

| Path or artifact | Ambiguity | Status |
|---|---|---|
| Paths under `prompts/` other than `prompts/entity-resolution/**`, `prompts/runtime/**`, and `prompts/schemas/**`, including files directly under `prompts/` | No ratified owner (decision 16) | unassigned; `BLOCKED-ON human` |
| Any other path that no section 3 row matches, and any new top-level path | | unassigned until ratified |

Carried risks (open until the named owners close them with observed evidence):

| Risk | Owners | Closing evidence |
|---|---|---|
| The `hadoop` -> `entityResolution` edge (decision 2) could put LLM clients, AWS SDK clients, or their transitive dependencies on the Hadoop job classpath. | `build-engineer` (Phase 2: wires the edge so that no LLM or AWS SDK client library reaches the `hadoop` classpath, for example through scoping or exclusions; splitting `entityResolution` into a separate sbt project needs a ratified change to `CLAUDE.md`) and `entity-resolution-engineer` (Phase 5: keeps LLM adjudication and any AWS or LLM client use out of the code that `hadoop` calls, and returns `BLOCKED-ON build-engineer` if a client library would reach the `hadoop` classpath) | Phase 2 portion: closed (amendment 4) by `verifyHadoopClasspath`, which runs as part of `sbt check` and fails when a forbidden library reaches the `entityResolution` or `hadoop` Compile or Runtime classpath (`docs/agent-runs/phase-02/human-gate.md`, gate checklist and reviewer finding Q1). Phase 5 portion: structural part addressed (amendment 6, decision 23) by keeping every LLM network client used for entity-resolution adjudication, and the adjudication cache store, in `entityResolutionLlm`, which `hadoop` never depends on; still open for evidence: the Phase 5 report shows the resolved `hadoop` classpath without LLM or AWS SDK client libraries, and the Phase 5 review verifies that resolved classpath and checks the `entityResolution` functions that `hadoop` calls. Heuristic limit (stays recorded): the guard matches libraries by organization and name, and unmanaged jars by file-name fragment, so an unknown LLM client, a plain HTTP client calling an LLM API, or an oddly named unmanaged jar would pass (Phase 2 remaining risk 3, review finding m5). |

Accepted risks (amendment 3; the human accepted these, and they stay open as documented limits of the mechanism):

| Risk | Mechanism limit | Second layer or detection |
|---|---|---|
| Shell path checks are heuristic (review M1) | `protect-constitution.sh` and `guard-dangerous.sh` match command text. Indirection bypasses them: `cd` before a relative path, globs, variables, symlinks, interpreters, and tools not in their lists. Writes performed inside a script are invisible to them. | Permission prompts (every write-capable command outside the allow list asks) and human review of every diff before ratification and commit |
| Hooks fail open (review M6) | Claude Code blocks only on exit code 2. A deleted, emptied, non-executable, or crashing hook does not block. | `bash .claude/hooks/validate-agent-files.sh` (hook presence, executable bit, syntax, wiring) and the post-restart probes in each phase gate |
| sbt executes build and test code (review M7) | `sbt` is allow-listed. Build definitions (`build.sbt`, `project/**`, any `*.sbt`) and test code run with the agent's shell permissions, and no hook sees what they execute. The `CLAUDE.md` edit rule exempts files produced by the repository's own tools as they exist in the working tree, run for their documented purpose (amendment 5), so an uncommitted build change can add an sbt task that writes files and run it before the human commit. | `code-reviewer` reviews build files and test code before ratification. The agent shell must hold no deploy-capable AWS credentials. Running a tool outside its documented purpose to write files is an edit-rule violation and a reportable incident. |
| Conventions not enforced by hooks (review m3) | `releases/**` new-files-only, `deploy-engineer` shell writes outside `releases/**`, append-only phase records, and no orchestrator overwrite of an existing phase report are role-file and README rules only. | Convention, `code-reviewer` review, and human review of the phase diff |
| MCP servers unpinned (review m6) | `.mcp.json` names images and packages without exact versions. | All servers are disabled (`disabledMcpjsonServers` in `.claude/settings.json`, and `enableAllProjectMcpServers` is false). Before a server is first enabled, a ratified amendment pins its image or package to an exact version or digest. |

## 7. Lifecycle-to-agent routing

| Phase | Purpose | Owning agent(s) | Test and review | Human gate |
|---|---|---|---|---|
| 0 | Plant the seed agent | plain orchestrator creates `.claude/agents/factory-engineer.md` only | human line-by-line review | ratify seed, commit, restart |
| 1 | Build the agent control plane | `factory-engineer` | `code-reviewer` (read-only constitutional review) | ratify constitutional diff, run probes, commit, restart |
| 2 | Build and repository skeleton | `build-engineer` | `code-reviewer` APPROVE | ratify, commit |
| 3 | Contracts, configuration, dataset manifest | `dataset-engineer` and `domain-engineer` (separate work orders) | `code-reviewer` verifies no invented license, identifier, or source | ratify, commit |
| 4 | Raw ingestion and Hadoop MapReduce | `hadoop-engineer`; EMR smoke-run script by `infra-engineer` | `test-engineer` adversarial cases; `code-reviewer` APPROVE | ratify, commit |
| 5 | Entity resolution | `entity-resolution-engineer` | `code-reviewer` checks label leakage; `test-engineer` | human reviews gold labels, ratify |
| 6 | Temporal coauthorship graph and Spark analytics | `spark-engineer` | `test-engineer` known-graph cases; `code-reviewer` | ratify, commit |
| 7 | Storage adapters and loading | `storage-engineer` | `test-engineer` contract cases; `code-reviewer` | ratify, commit |
| 8 | Embeddings and S3 Vectors | `storage-engineer` and `rag-engineer` (separate work orders) | `code-reviewer` | approve bounded AWS ingestion and cost |
| 9 | Runtime collaboration-analysis agents | `rag-engineer` | `test-engineer` injection and grounding cases; `code-reviewer` | ratify, commit |
| 10 | RESTful microservices | `service-engineer` | `test-engineer` API cases; `code-reviewer` | ratify, commit |
| 11 | Adversarial testing and full review | `test-engineer`, then `code-reviewer` | findings routed to owners; repair loop | ratify when no critical or major finding remains |
| 12 | AWS infrastructure in Terraform | `infra-engineer` | `code-reviewer` infrastructure review | human reviews and signs the plan; no apply |
| 13 | Build, deployment, experiment automation | `infra-engineer` | `code-reviewer` | approve human-approval mechanism in scripts |
| 14 | Apply and deploy through human approval | `deploy-engineer`; `incident-responder` on failure | smoke tests | plan checksum, account, Region, cost bound, apply approval |
| 15 | Data pipeline and elasticity experiments | `experiment-engineer` | `code-reviewer` checks no production edits | approve experiment manifests and budget |
| 16 | Evaluation | `experiment-engineer`, then `documentation-engineer` after raw outputs are frozen | independent review of evaluation data | ratify, commit |
| 17 | Documentation, final review, release | `documentation-engineer`; then `code-reviewer` final review and `test-engineer` final run | final reviewer APPROVE | release approval, cleanup approval |

Cross-cutting routes (any phase after their prerequisites exist):

| Trigger | Route to |
|---|---|
| Change to any constitutional file | `factory-engineer` (requires ratification and restart) |
| Defect found by `test-engineer` or `code-reviewer` | owner of the defective path per section 3 |
| Production incident, failed smoke test, alarm | `incident-responder` (diagnosis, rollback recommendation, incident record); never executes rollback |
| Approved rollback | `deploy-engineer` executes `scripts/rollback.sh` after human approval, through the `/rollback` gates (decision 19) |
| Dependency patch or minor version update, or an approved major upgrade | `dependency-updater` (edits `project/Versions.scala` only); structural build change goes to `build-engineer` |
| sbt version, sbt plugin version, or scalafmt version update | `build-engineer` (`project/build.properties`, `project/plugins.sbt`, `.scalafmt.conf`); `dependency-updater` may propose it through `BLOCKED-ON build-engineer` (decision 18) |
| New library dependency | `build-engineer` adds the coordinates to `project/Dependencies.scala` and returns `BLOCKED-ON dependency-updater`; then `dependency-updater` adds the version entry to `project/Versions.scala` and runs `sbt check` |
| Removed library dependency | `build-engineer` removes the coordinates from `project/Dependencies.scala`; then `dependency-updater` removes the unused version entry from `project/Versions.scala` |
| Change to a blocking-key or match-feature function used by MapReduce | `entity-resolution-engineer`; the calling job change goes to `hadoop-engineer` |
| Release manifest or release record | `deploy-engineer` (`releases/**` only) |
| Cleanup of cloud resources | `deploy-engineer` executing `scripts/cleanup.sh` after explicit human invocation |
| Path with no owner | human (section 6) |

## 8. Escalation rules

The orchestrator stops and asks the human before any of the following. A subagent that meets one returns `BLOCKED-ON human` with evidence.

1. **Constitutional changes.** Any change to `CLAUDE.md` or `CLAUDE.local.md` at any depth, this file, `docs/agent-runs/README.md`, `.claude/agents/**`, `.claude/hooks/**`, `.claude/commands/**`, `.claude/rules/**`, `.claude/skills/**`, `.claude/settings.json`, or `.mcp.json`, including narrowing. Only `factory-engineer` prepares the diff. It takes effect after human ratification and a session restart.
2. **Data destruction.** Deleting or overwriting raw data, curated outputs, graph data, vectors, DynamoDB items, run ledgers, experiment raw results, or evidence. No agent performs destructive data repair. Cleanup runs only through `scripts/cleanup.sh` after explicit human invocation and a resource inventory.
3. **Security changes.** IAM policies or roles, KMS keys, Secrets Manager entries, security groups, public access settings, authentication or authorization behavior, logging redaction, hook or permission rules. Human review is required before merge and before apply.
4. **Terraform apply.** Never run by an agent tool call. Applied only through the approved deployment script, against a human-verified plan checksum, account, and Region, with no unexplained destroy or replacement.
5. **Deployment.** Only `deploy-engineer`, only an approved commit on a clean tree, only approved scripts and environments, only after human approval.
6. **Expensive scale changes.** EMR cluster creation, scale-out, managed scaling limits, ECS maximums, model-call concurrency or token budgets, OpenSearch provisioning, or any action outside the approved cost budget.
7. **Ambiguous ownership.** Any path not owned in section 3, or two plausible owners. Escalate to the human and record the decision through a ratified change to this file.

## 9. Hooks, permissions, and MCP trust boundaries

Deterministic floor (constitutional; see `.claude/settings.json` and `.claude/hooks/`):

| Mechanism | Event | Effect |
|---|---|---|
| `guard-dangerous.sh` | PreToolUse on Bash | heuristic command-text match (section 6). Blocks: Terraform apply, destroy, and state mutation; force push; `git reset --hard`, `git clean -f`, branch deletion, `filter-branch`, `git rebase`, and `git commit --amend`; `git stash` forms that drop entries or include untracked files; `git checkout` with a pathspec; `git restore` of working-tree paths; any git command with `--output` in any form; `aws s3 rm` (with or without `--recursive`), `s3 rb`, recursive `s3 mv`, and `s3 sync --delete`; destructive S3, DynamoDB, Neptune, S3 Vectors, ECR, KMS, and EMR operations, including EMR termination and scale-out; explicit DynamoDB rules (amendment 7): `delete-table`, `delete-backup`, `delete-item`, `delete-global-table`, and `delete-resource-policy`; `update-table` or `update-global-table` that disables deletion protection or deletes a replica; `update-continuous-backups` unless it explicitly enables point-in-time recovery; and `batch-write-item`, `transact-write-items`, or PartiQL statements that contain `DeleteRequest` or `Delete`. Request bodies read from a file (`file://`, `--cli-input-json`) are blocked, because they cannot be inspected. Explicit S3 Vectors rules (amendment 7): `delete-index`, `delete-vector-bucket`, `delete-vectors`, and `delete-vector-bucket-policy`. Destructive database statements, including `MATCH ... DELETE`; `rm -r` on broad paths; environment dumps (bare `env` or `printenv`; any command that invokes `jq`, `gojq`, `jaq`, or `yq` and whose text uses `env`, `$ENV`, or `strenv` anywhere, including inside braces, brackets, parentheses, and string interpolation; `set` with no arguments, `export -p`, `declare -x`, any reference to `/proc/*/environ`); and commands that reference secret material (`.env*`, `secrets/`, private keys, `*.p12`, `*.pfx`, `*.jks`, `*.keystore`, AWS, Terraform, GitHub CLI, Docker, and Kubernetes credential files, Terraform state) |
| `protect-constitution.sh` | PreToolUse on Write, Edit, MultiEdit, NotebookEdit, Bash | Path checks for file-writing tools resolve `../` and symlinks. Bash checks are a heuristic command-text match (section 6). Blocks constitutional-file writes (including `CLAUDE.md` and `CLAUDE.local.md` at any depth, `.claude/rules/**`, and `.claude/skills/**`) unless the hook input identifies the agent as `factory-engineer`. Blocks all agent writes to human-owned files (`docs/course-spec.md`, `LICENSE`, `evaluation/entity-resolution/gold-labels.csv`, `.claude/settings.local.json`, `~/.claude/**`). Blocks all agent writes to `.claude/.last-test-run`. Blocks every git command with `--output` in any form. Blocks all subagent writes to `docs/agent-runs/phase-*/**`, and allows the main-thread orchestrator only `agent-report.md`, `review-report.md`, and `test-report.md` directly under `docs/agent-runs/phase-NN/`. Blocks file-writing tools on `evidence/**` (script-only). Limits `deploy-engineer`'s file-writing tools to `releases/**`; its shell writes are limited by convention only (section 6). |
| `format-scala.sh` | PostToolUse on Write, Edit, MultiEdit | formats a changed `.scala` file; no-op when no Scala file changed or no formatter is installed |
| `verify-tests-ran.sh` | Stop and SubagentStop | blocks stopping when a tracked or untracked-but-not-ignored source file is newer than `.claude/.last-test-run`, or when source files exist and the marker does not. Source files: `*.scala`, `*.sbt`, `*.java`, `project/**`, `src/main/resources/**` and `src/test/resources/**` at any depth, `config/**`, `prompts/**`, and `docker/**`; `docs/**` and `*.md` files are also detected but only for classification; files under `target/` and root build dotfiles are not detected. No-op before `build.sbt` exists. A `SubagentStop` from `code-reviewer` is exempt, because it holds no write or shell tool. Amendment 7 (decision 24): stale paths are classified as docs-only or code (`prompts/**`, including `*.md`, is code; module README files are docs-only), and unknown paths count as code. A stop with only docs-only changes is allowed silently. The first stop attempt after a code edit with a stale or missing marker is blocked. Every further stop attempt whose input has `stop_hook_active` set to the JSON boolean `true`, including one made after more code edits, is allowed with a `systemMessage` warning, repeated on stderr, that tests were not verified; the report, the reviewer, and the human gate must record it. The hook never writes the marker. |
| `validate-agent-files.sh` | manual script | validates agents, tool fences, hooks (presence, executable bit, syntax, wiring), and JSON; it detects deleted or broken hooks only when run (section 6) |
| `test-hooks.sh` | manual script | hook test suite: feeds synthetic hook JSON to `guard-dangerous.sh`, `protect-constitution.sh`, `format-scala.sh`, and `verify-tests-ran.sh`, never executes the commands under test, compares exit codes with expected values, and prints a pass/fail count. The `verify-tests-ran.sh` decision-24 cases run against throwaway fixture directories that `mktemp` creates outside the repository, and they also check the stdout and stderr of the warning path. Cases marked KNOWN-GAP record accepted risks (section 6). Not wired as a hook; exempt from the wiring check in `validate-agent-files.sh`. |
| permission rules | all tools | deny: secret and credential reads (including `~/.terraform.d/credentials.tfrc.json`, `~/.config/gh/**`, `~/.docker/config.json`, `~/.kube/**`, `**/*.p12`, `**/*.pfx`, `**/*.jks`, `**/*.keystore`); Terraform apply and destroy; force push, `git rebase`, `git commit --amend`, and destructive `git stash` forms; `git diff`/`log`/`show --output`; the leading forms of environment dumps (bare `env`, `set`, and `export`, `printenv`, `export -p`, `declare -x`, `declare -p`, `/proc/*/environ` reads); destructive AWS commands; edits of human-owned files, `~/.claude/**`, and `.claude/.last-test-run`. Ask: constitutional edits, Git push and commit, every `jq` command (jq is not allow-listed because its `env` and `$ENV` forms print the environment; the hook blocks those forms), all AWS CLI calls (per-command human approval for live inspection), network fetches, and operational scripts. Prefix rules match only the leading form of a command, so the hooks cover the other forms. |

Identity limitation (accepted RISK): the constitutional guard trusts the `agent_type` and `agent_id` fields of the Claude Code hook input. They identify a subagent by its configured name, not cryptographically. The main thread is identified as `factory-engineer` only when the session is started with `claude --agent factory-engineer`.

Over-blocking (accepted): `guard-dangerous.sh` matches dangerous patterns anywhere in a command string, including quoted text and `echo` arguments, so it also blocks harmless commands that only mention a dangerous phrase. Amendment 5 makes one narrowing and one strengthening, records the over-block cases that stay, and records one known gap. Each item has hook tests:

- Narrowing (a): `set` immediately followed by optional spaces and `(` is a function call (for example Python `set([..])`), not an environment dump. A bare `set`, `( set )`, `$(set)`, `set | ..`, and `set` alone on a line followed by `(true)` on the next line stay blocked.
- Newline segmenting (a strengthening): every place the hook splits a command into segments splits on newline and carriage return as well as on `;`, `|`, `&`, `(`, `)`, `{`, `}`, `&&`, and `||`, so each line of a multi-line command is judged as its own command (for example `ls` followed by `env` on the next line is blocked). Every newline and every carriage return splits; there is no backslash-newline continuation join (Phase 4 repair 02, ruling 1), because a wrong join (an escaped backslash `\\`, or a backslash inside a comment or quotes) hides the next line. The newline-joined segments are also checked, so a newline inside a quoted argument cannot split one command's flags apart, and flags that span a continued line (`git push origin main \` followed by `--force`) are still caught. Accepted over-block: a continued command is judged as if the line break ended it, so `env FOO=1 \` followed by `sbt check` is judged as a bare `env` and blocked, and a continued line that begins with a dump word (`ls \` followed by `env`) is blocked.
- Environment-dump command word, KNOWN-GAP (Phase 4 repair 02, ruling 7): the environment-dump rule judges only the first word of a segment after skipping `NAME=value` assignments and the fixed prefix words `sudo`, `command`, `builtin`, `exec`, `nohup`, `time`, and `nice` (and, after `sh -c` and similar, the same list again). It does not skip shell reserved words or operators, `eval`, leading redirections, the options or arguments of prefix words, or prefix words outside that list, and it counts redirection words among the arguments of `set`, `env`, and `export` as real arguments. A bounded repair attempt was withdrawn after review found critical gaps in it, and no further hook-parsing repair round follows. These inputs are therefore not blocked, and each is a hook test labelled KNOWN-GAP that expects exit 0: `if true; then printenv; fi`, `! printenv`, `eval set`, `while false; do :; done; until false; do env; done`, `2>/dev/null printenv`, `command -p printenv`, `nice -n 5 printenv`, `time -p env`, `set > /tmp/e`, `set 2>&1`, `env > /tmp/e`, `then printenv`, and `timeout 5 printenv`, plus further inputs of the same class (`2>&1 printenv`, `&>/dev/null env`, `export > /tmp/e`, `sudo -u root printenv`, `sudo --user root printenv`, `timeout -s KILL 5 env`, `eval export -p`, `if ! printenv; then true; fi`, `bash -c 'nice -n 5 printenv'`, `stdbuf --output L printenv`, a quoted or escaped redirection file name containing a space such as `set > "/tmp/a b"`, and a quoted assignment value such as `FOO="1" printenv` or `env FOO="1"`). Amendment 6 labels four more inputs of the same class, found in the Phase 4 repair 02 review (`docs/agent-runs/phase-04/human-gate.md`, Session A "Known gaps"), each a hook test labelled KNOWN-GAP that expects exit 0: `sudo -P printenv` (MA-1), `printenv>/tmp/e` (MA-2), `env printenv` (MA-3), and `bash -o posix -c printenv` (mi-1). The leading-form permission deny rules for `env`, `printenv`, `set`, `export`, and `declare` do not match these forms either, with one unverified exception that is not relied on: whether the `Bash(printenv:*)` prefix rule matches `printenv>/tmp/e` has not been observed. The remaining layers are the permission prompt (none of these forms begins with an allow-listed prefix, so each one asks) and the guard rule in `CLAUDE.md`: an agent never uses such a form to achieve a blocked dump (section 6, shell checks are heuristic).
- Documented over-block cases (amendment 5 ruling): the secret-material pattern is unchanged, so these harmless commands stay blocked and are recorded as hook tests that expect a block: `sbt '...' # moduleID.key,`, `grep -n "entry.get(moduleID.key)" ...`, `grep -n "reads no .env-style files" ...`, `git check-ignore -v --no-index .env`, `echo "the .key field"`, and `echo "never read .env files"`. Use the Read, Grep, or Glob tool for such searches instead (except on secret or credential files, `CLAUDE.md` guard rule).

Working directory (accepted assumption): permission rules use `./`-relative paths and assume Claude Code is started from the repository root.

MCP servers in `.mcp.json`. None is granted to any subagent in this ratification. All are disabled: `.claude/settings.json` lists every one in `disabledMcpjsonServers`, and `enableAllProjectMcpServers` is false. Enabling a server is a constitutional change.

| Server | Purpose | Trust boundary | Environment variables |
|---|---|---|---|
| `github` | repository, issue, and pull-request browsing | read-only mode; token must be a fine-grained PAT scoped to this one repository with read-only contents, issues, pull requests, and metadata | `GITHUB_PERSONAL_ACCESS_TOKEN` (secret, from the shell environment only); `GITHUB_READ_ONLY=1` and `GITHUB_TOOLSETS` are fixed in `.mcp.json` |
| `aws-api` | read-only AWS API inspection | server read-only mode plus an AWS profile mapped to a read-only IAM role (for example `ReadOnlyAccess` or `ViewOnlyAccess`); never a deployment or admin profile; credentials are read by the server process, not by agents | `AWS_REGION`, `SCHOLARCHAIN_READONLY_AWS_PROFILE` (profile name, not a secret); `READ_OPERATIONS_ONLY=true` fixed in `.mcp.json` |
| `terraform` | Terraform Registry provider and module documentation | public documentation only; no HCP Terraform or Terraform Enterprise token is configured, so it has no workspace or state access | none |
| `aws-docs` | AWS documentation lookup | public documentation only; no AWS credentials | none required; `FASTMCP_LOG_LEVEL` and `AWS_DOCUMENTATION_PARTITION` fixed in `.mcp.json` |

Package names, image names, and server flags in `.mcp.json` are UNVERIFIED until the human confirms them (see the Phase 1 report). They are not pinned to exact versions. When a server is first enabled, the same ratified amendment pins its image to a tag or digest, or its package to an exact version (accepted risk, section 6). No secret value is ever written into `.mcp.json`; secrets are referenced only as `${VAR}`.

## 10. Report contract

Every agent ends every run with exactly these fields, in this order:

```text
STATUS: COMPLETE | BLOCKED-ON | FAILED
OWNER:
WORK ORDER:
FILES CREATED:
FILES MODIFIED:
COMMANDS RUN:
TEST RESULTS:
VALIDATION RESULTS:
ASSUMPTIONS:
RISKS:
MANUAL ACTION REQUIRED:
BLOCKED-ON OWNER:
BLOCKED-ON EVIDENCE:
NEXT GATE:
```

Empty fields are `none`. Failures and skipped steps are reported as they happened. Hidden model reasoning is never stored.
