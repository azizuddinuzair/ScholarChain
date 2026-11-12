# Phase 3 work order

Phase evidence directory: `docs/agent-runs/phase-03/`

This phase runs in two sessions. Session A, a constitutional amendment, must be ratified, committed, and followed by a Claude Code restart before Session B starts. Session B's work order will be appended below the Session A section after the restart.

---

## Session A: constitutional amendment (factory-engineer, then code-reviewer)

### Orchestrator instructions

You are the orchestrator for Phase 3, Session A. Do not perform specialist work inline. Edit no file except the phase reports named below.

1. **Step 1 (foreground).** Use the `factory-engineer` agent with the FACTORY-ENGINEER WORK ORDER below, pasted verbatim, and wait for its final report.
2. **Write `docs/agent-runs/phase-03/agent-report.md`, always, whatever the status.**
   - Use the header: `Session A: factory-engineer final report, <date>`.
   - Copy the report verbatim. Do not summarize, edit, or reorder it.
   - If the status is BLOCKED-ON or FAILED, write the file first, then stop and present the report.
3. **Step 2 (foreground).** Use the `code-reviewer` agent with the CODE-REVIEWER WORK ORDER below, pasted verbatim. Paste factory-engineer's complete final report where indicated, and wait for its final report.
4. **Write `docs/agent-runs/phase-03/review-report.md`, always, whatever the verdict or status.**
   - Use the header: `Session A: code-reviewer final report, <date>`.
   - Copy the report verbatim.
5. **Present to me:**
   - both STATUS lines and the verdict;
   - the complete constitutional diff;
   - the validator and hook-test results;
   - any MANUAL ACTION REQUIRED.

   Then stop. Do not repair anything. I ratify, commit, and restart.

You never write `prompt.md`, `human-gate.md`, `repair-NN.md`, or `commit.txt`. You never commit, push, or touch `.claude/.last-test-run`.

---

### FACTORY-ENGINEER WORK ORDER

Use the factory-engineer agent to prepare a constitutional amendment, called amendment 4, that makes two Phase 2 carried items durable. Change only constitutional files you own. Write no build, application, data, or configuration file.

Read first:
- `CLAUDE.md`
- `docs/agents.md`
- `.claude/agents/dependency-updater.md`
- `.claude/agents/build-engineer.md`
- `docs/agent-runs/phase-02/human-gate.md` ("Remaining risks" 1 and 2)
- `docs/agent-runs/phase-02/review-report.md` (finding m1)

#### Change 1: target-platform version pin (Phase 2 remaining risk 1)

Record this rule in `docs/agents.md` as section 5 decision 22 ("Target platform pin, amendment 4"). Add a one-line pointer to it in `CLAUDE.md` under "Security and cloud invariants" or a new "Target platform" subsection.

- **Target runtime:** Amazon EMR release `emr-spark-8.1.0`. It provides Spark 4.1.x, scala-library 2.13.17 (Spark-provided), Hadoop 3.4.x, and Java 17. Changing the target EMR release is a human decision, recorded by a ratified amendment.
- **Scala.** `scala3` in `project/Versions.scala` must satisfy all of these:
  - It is a Scala 3.3.x LTS patch.
  - Its `scala3-library_3` POM depends on a `scala-library` no newer than the target release's scala-library (2.13.17 today; Scala 3.3.7 at ratification).
  - It is never Scala 3.8 or later, whose Scala-3-compiled standard library conflicts with Spark's provided scala-library.
- **Spark and Hadoop.** In `project/Versions.scala`, `spark` and `hadoop` must match the target release's major.minor (4.1.x and 3.4.x) and must not exceed the versions the release provides.
- **JVM target.** scalac `-release 17` and javac `--release 17` stay as they are. The build JDK is 17.
- **Verification duty.** Before proposing or making any change to `scala3`, `spark`, or `hadoop`, `dependency-updater` checks the rule against the published POMs and the EMR release notes, and puts that evidence in its report. If the rule would be violated, it returns `BLOCKED-ON human`.
- **Role file.** Add the rule, by reference to decision 22, to the procedure in `.claude/agents/dependency-updater.md`. Add a reference to `.claude/agents/build-engineer.md` too if that file describes version or JVM-target choices.

#### Change 2: test-only `tests` project (Phase 2 review finding m1)

In `CLAUDE.md` "Module dependency boundaries", add one rule stating all of these:

- The `tests` sbt project, rooted at `tests/`, is test-only. It is not an application project. Its files are owned by `test-engineer`, and `build-engineer` defines it in `build.sbt` (decision 8).
- It may depend on any application project, with `test->compile` scope only.
- It has no Compile sources.
- No project depends on it.
- This exemption does not permit any production edge into `services` or between batch projects.

Mirror the same rule in `docs/agents.md` section 4.

#### Change 3: carried-risk status update

In `docs/agents.md` section 6, update the hadoop -> entityResolution carried-risk row:

- Phase 2 portion: closed by `verifyHadoopClasspath`, which is part of `sbt check`. Cite `docs/agent-runs/phase-02/human-gate.md`.
- Phase 5 portion: stays open. The guard matches by name, so its heuristic limit stays recorded.

#### Constraints

- Change nothing else.
- Preserve every floor invariant: dangerous-command guards, test-stop hook, formatter, secret-read denial, terraform apply and destroy denial, destructive AWS denial, and force-push denial.
- Widen no tools, ownership, or autonomy.

#### Validation

Run and report the observed output of:
- `bash .claude/hooks/validate-agent-files.sh`
- `bash .claude/hooks/test-hooks.sh` (pass/fail count)
- JSON parse checks, if any JSON changed

#### Report

Use the `docs/agents.md` section 10 contract. Under VALIDATION RESULTS, include:
- the complete unified diff of every changed file;
- a per-change authority justification;
- a one-writer, collision, and orphan audit;
- a statement that nothing takes effect before human ratification and a session restart.

Then stop for ratification.

---

### CODE-REVIEWER WORK ORDER

Use the code-reviewer agent to perform an adversarial read-only review of the Session A constitutional amendment (amendment 4).

Inputs: the current repository files and factory-engineer's final report, pasted below.

[ORCHESTRATOR: paste factory-engineer's complete final report here]

Verify every candidate finding against the actual files before reporting it. Check:

1. **Change 1 matches the work order exactly.**
   - Target release `emr-spark-8.1.0`.
   - Scala 3.3.x LTS, with scala-library no newer than 2.13.17; no 3.8+.
   - Spark 4.1.x and Hadoop 3.4.x, no higher than the release provides.
   - JVM 17.
   - dependency-updater must return BLOCKED-ON human on a violation.
   - The rule appears in `docs/agents.md` decision 22, the `CLAUDE.md` pointer, and the role file(s), and these copies do not contradict each other.
2. **Change 2.**
   - The `tests` exemption is test->compile only, with no Compile sources and nothing depending on `tests`.
   - It cannot be read as permitting production edges into `services` or between batch projects.
   - It is consistent with the current `build.sbt`.
3. **Change 3.** The carried-risk update is accurate. The Phase 5 portion stays open.
4. **Nothing else changed.**
   - No tool, ownership, or autonomy is widened.
   - Every floor invariant and hook is intact.
   - The validator and hook-test output are observed, not claimed.
5. **No conflict with existing decisions.** Check decisions 1 to 21 and with `docs/agent-runs/README.md`.

For each finding provide severity, file and line, failure scenario, impact, and owning agent. Return APPROVE or REQUEST_CHANGES within the report contract. Do not edit any file.