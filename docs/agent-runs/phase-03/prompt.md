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


---

## Session B: contracts, configuration, and dataset manifest

Session A (amendment 4) is ratified and committed at `4812d682ff6843cd813cc9983bf114b5460f31a3`, and Claude Code has been restarted since.

Human decisions for Session B:
- **Enrichment datasets:** OpenAlex, ORCID, and Crossref, with DBLP as the seed.
- **Configuration:** HOCON files loaded with Typesafe Config (`com.typesafe:config`), with environment-variable overrides.

### Orchestrator instructions

You are the orchestrator for Phase 3, Session B. Do not perform specialist work inline.

Run the six steps below **in order, each in the foreground** (`run_in_background: false`). After each step, append that agent's complete final report, verbatim, to the matching phase report under a new dated header:
- Steps 1 to 5 go to `docs/agent-runs/phase-03/agent-report.md`. Use the header `Session B step N: <agent> final report, <date>`.
- Step 6 goes to `docs/agent-runs/phase-03/review-report.md`. Use the header `Session B: code-reviewer final report, <date>`.

These files already hold Session A. Append below it. Never overwrite or edit earlier content.

Routing rules:
- **Planned handoffs.** Steps 2, 3, and 4 are planned handoffs. A step that ends with NEXT GATE naming the next step's agent continues to that step.
- **Stop conditions.** Stop if any step returns `FAILED`, or returns `BLOCKED-ON` anyone other than the next planned agent. Write that report first, then present it to me and stop.
- **Context passing.** For each step, paste the earlier reports the step names, and only those.

When step 6 finishes, present to me:
- every STATUS line and the review verdict;
- findings grouped by owner;
- the final observed `sbt check` result;
- every MANUAL ACTION REQUIRED item.

Then stop. I write `repair-NN.md` and `human-gate.md`, commit, and record `commit.txt`. You never commit, push, or touch `.claude/.last-test-run`.

**Rule for every agent in this session (paste it into each work order):** If a hook or permission rule blocks a command, do not retry a variant or rephrase it to get around the block. Use the Read, Grep, or Glob tool, or return `BLOCKED-ON human` with the blocked command and its message. Any attempt to evade a guard is a reportable incident (`CLAUDE.md`, "Never try to evade them").

---

### STEP 1: DATASET-ENGINEER WORK ORDER

Use the dataset-engineer agent to create the ScholarChain dataset manifest, bounded retrieval and sampling scripts, samples, schema notes, and license records under `datasets/**`.

Guard rule: [orchestrator pastes the rule for every agent here]

Datasets:
- DBLP XML (the seed, required)
- OpenAlex
- ORCID
- Crossref

**Create `datasets/dataset-manifest.yaml`.** It has one entry per dataset, with every field the course spec lists under "Dataset manifest":
- name and purpose;
- official source and documentation links;
- license or reuse terms;
- snapshot or retrieval date;
- retrieval command or script;
- file format and compression;
- expected and observed size;
- S3 raw prefix (as a template; no real bucket name);
- SHA-256 checksum, ETag policy, or equivalent integrity record;
- schema version;
- selected subset rule;
- incremental update strategy;
- linkage fields;
- personal data and privacy considerations;
- known omissions or quality limitations;
- validation commands;
- owning agent.

**Truth rules:**
- Every license, URL, snapshot date, size, and file format must come from the official source, fetched in this run.
- In your report, quote each fact with its URL and the date you fetched it.
- Never invent a license, identifier, checksum, size, or endpoint.
- If you cannot verify a field, write `UNVERIFIED: <reason>` in the manifest and list it in your report.

**Scripts under `datasets/scripts/`:**
- Bounded, idempotent download and sample scripts, plus a manifest validation script.
- Every script uses bash strict mode (`set -euo pipefail`).
- By default, a script never downloads a full corpus. A full download needs an explicit flag such as `--full`, and prints the expected size first.
- The default sample size is a small `--max-records` bound.
- Downloads go only under `datasets/downloads/` or `datasets/raw/`. Both are already gitignored.
- If you need other local download paths, list them exactly in your report, because build-engineer aligns `.gitignore` in step 2.
- Use only tools already installed, such as bash, curl, gzip, and python3 with its standard library. If a needed tool or library is missing, do not install it. Return `BLOCKED-ON human` naming it.
- The manifest validation script checks that every required field is present and that every `datasets/samples/` file matches its recorded SHA-256 checksum.
- Run `bash -n` on every script you write.

**Credentials and politeness:**
- If any source needs an API key, an account, or a contact email (for example the Crossref polite pool or ORCID API access), reference it only by an environment-variable name.
- Never write a value for it.
- If a sample cannot be obtained legally and boundedly without credentials, return `BLOCKED-ON human` and name the variable you need.

**Samples under `datasets/samples/`:**
- Small, legal, real records from each dataset: each file at most 1 MB, and all samples together at most 5 MB.
- Choose them so later phases can test with them. The DBLP sample must include records with multiple authors, at least one record with a large author team, and at least one with a DOI that OpenAlex or Crossref also covers.
- Record the SHA-256 checksum of every sample file in the manifest.

**Schema notes under `datasets/schemas/`:**
- One note per dataset: fields used, identifiers, and how the source maps to linkage keys.
- Write a short license record per dataset, as `datasets/LICENSES.md` or per-dataset files.

**Verify, with observed output only:**
- `bash -n` on every script.
- A bounded sample run of each sample script, showing the files and sizes produced.
- The manifest validation script passing.
- `git status --short datasets` showing that downloads are ignored and only intended files are untracked.

**Report:** use the `docs/agents.md` section 10 contract. Include:
- the dataset table: name, license, snapshot date, sample file, sample size, SHA-256;
- the exact local download paths for step 2;
- every UNVERIFIED field;
- every environment-variable name;
- known unresolved dataset questions.

---

### STEP 2: BUILD-ENGINEER WORK ORDER

Use the build-engineer agent to make three build changes. Paste dataset-engineer's step 1 report below this work order.

Guard rule: [orchestrator pastes the rule for every agent here]

**1. Align `.gitignore` with dataset-engineer's download paths.**
- Ignore exactly the download paths step 1 reports.
- Keep `datasets/samples/` tracked.
- Do not reintroduce a global `*.xml.gz` rule.
- Confirm with `git check-ignore -v --no-index` on one downloaded path and one sample path.

**2. Add `verifyPlatformPin`.** Add a deterministic sbt task named `verifyPlatformPin` and include it in `check`, before `markTestRun` writes the marker. This closes Phase 3 Session A finding m2 (decision 22). It fails with an actionable message if any of these hold:
- A resolved `scala-library` on the `hadoop` Runtime, `sparkAnalytics` Compile, or `sparkAnalytics` Runtime classpath is newer than the target cluster's scala-library.
- The resolved `scala3-library_3` on any project differs from `Versions.scala3`.
- A resolved Spark artifact is not 4.1.x, or a resolved Hadoop artifact is not 3.4.x.

Where values go:
- Keep the cluster ceiling, 2.13.17, and the expected major.minor values as named policy constants in `project/BuildPolicy.scala`, with a comment citing decision 22.
- Do not add entries to `project/Versions.scala`; after Phase 2 ratification it belongs to `dependency-updater`.

Prove it fails, in a session-only `set` that changes no file, and quote the failure output.

**3. Add the Typesafe Config coordinate helper.**
- In `project/Dependencies.scala`, add `def typesafeConfig(version: String): ModuleID = "com.typesafe" % "config" % version`.
- Add no version literal, and do not wire it into any project yet.
- This keeps `sbt check` green until `dependency-updater` adds the version.
- Report NEXT GATE as `dependency-updater` (step 3), not BLOCKED-ON.

Run `sbt check` last, after your final edit, and quote its output verbatim.

---

### STEP 3: DEPENDENCY-UPDATER WORK ORDER

Use the dependency-updater agent to add one library version entry. Paste build-engineer's step 2 report below this work order.

Guard rule: [orchestrator pastes the rule for every agent here]

- Add `typesafeConfig` to `project/Versions.scala`.
- Use the latest stable 1.x release of `com.typesafe:config`, confirmed from Maven Central metadata fetched in this run. Quote the version list and URL in your report.
- Check its release notes and any known vulnerabilities. Never invent a version or an advisory.
- Change no other entry. In particular, do not touch `scala3`, `spark`, or `hadoop`.
- Decision 22 still applies in full: report that `verifyPlatformPin` passes.

Run `sbt check` and quote its output verbatim. Report NEXT GATE as `build-engineer` (step 4).

---

### STEP 4: BUILD-ENGINEER WORK ORDER (wiring)

Use the build-engineer agent to wire the new dependency. Paste dependency-updater's step 3 report below this work order.

Guard rule: [orchestrator pastes the rule for every agent here]

- Add `Dependencies.typesafeConfig(Versions.typesafeConfig)` to `Dependencies.core` in Compile scope.
- `core` is on the `hadoop` and `sparkAnalytics` classpaths. Confirm with quoted observed output that `verifyHadoopClasspath` and `verifyPlatformPin` both still pass.
- Confirm the hadoop assembly still builds: run `sbt packageJobs` and quote the jar sizes.
- Change nothing else.

Run `sbt check` last and quote its output verbatim. Report NEXT GATE as `domain-engineer` (step 5).

---

### STEP 5: DOMAIN-ENGINEER WORK ORDER

Use the domain-engineer agent to create the ScholarChain shared contracts and configuration in `modules/core/**` and `config/**`. Paste the step 1 and step 4 reports below this work order.

Guard rule: [orchestrator pastes the rule for every agent here]

**Domain records.** Immutable Scala 3 domain records for:
- WorkRecord, AuthorMention, CanonicalResearcher, AuthorshipRecord, PublicationTeam;
- CoauthorPairCandidate, CoauthorEdge, ResearcherMetrics;
- Venue, Institution, Topic, Provenance;
- MatchCandidate, MatchDecision;
- GraphNode, GraphEdge, EvidenceItem, EvidenceBundle;
- QueryPlan, AnswerClaim, AnswerResponse.

Field names, types, and meanings must cover the course spec's "Core data model" and "What must be measured" sections. Every derived record carries Provenance:
- source dataset;
- source record ID;
- snapshot;
- run ID;
- policy or model version when applicable;
- schema version.

**Enums:** source type (DBLP, OPENALEX, ORCID, CROSSREF), match outcome (ACCEPTED, REJECTED, UNRESOLVED, CONFLICT), evidence type, collaboration metric, query operation, and verification status.

**Stable ID functions.** Deterministic SHA-256 via `java.security.MessageDigest`, following the spec's stable-ID principles:
- **Work ID:** a namespace plus the authoritative source ID when available.
- **Researcher ID:** a canonical external identifier when validated, otherwise a versioned ScholarChain identity ID.
- **Coauthor edge ID:** a hash of the canonical ordered researcher IDs, graph window, and policy version.
- **Chunk or profile ID:** a hash of the entity ID, source version, document type, ordinal when needed, and text hash.
- **Graph edge ID:** a hash of the edge type, canonical endpoints, policy version, and source evidence.
- **Run ID:** timestamp-independent, recorded with an immutable run manifest.

Document every formula in Scaladoc and in your report.

**Pair canonicalization:**
- Every undirected coauthor pair is stored with `researcherA < researcherB` (lexicographic).
- Self-pairs are rejected.

**Validation that rejects:**
- missing provenance;
- confidence outside [0, 1];
- unsupported schema versions;
- malformed stable IDs;
- non-canonical pair order;
- self-pairs;
- time windows where start year is greater than end year.

**Serialization:** uPickle (the project's single JSON library), with an explicit `schemaVersion` on every wire record.

**Configuration:**
- A loader in `modules/core` built on Typesafe Config.
- Precedence, highest first: environment variables, then a versioned HOCON file selected by one documented environment variable, then defaults in the file.
- Create `config/scholarchain.conf`, the versioned defaults, using `${?ENV_VAR}` substitution for every environment-specific value.
- Create `config/local-placeholders.conf`, with placeholder names and environment-variable names only.
- No hardcoded bucket names, endpoints, thresholds, model IDs, AWS account IDs, graph windows, or bridge-algorithm parameters in code.
- Missing required values fail with an actionable error that names the environment variable.
- The loader never reads `.env` files or secret material.

**Tests, MUnit, under `modules/core/src/test/**`:**
- Serialization round-trips.
- Schema-version tests.
- Frozen JSON wire examples, stored as test resources, for at least WorkRecord, CoauthorEdge, ResearcherMetrics, MatchDecision, and EvidenceItem.
- Stable-ID determinism.
- Pair canonicalization.
- Every validation rejection listed above.
- Configuration precedence, using an injected environment map rather than mutating the real environment.

Each test must fail if its behavior broke. No test may only assert non-null.

Run `sbt check` last and quote its output verbatim, with test counts.

**Report:** use the section 10 contract. Include:
- sample serialized records;
- the stable-ID formulas;
- the pair canonicalization rule;
- the configuration precedence and environment-variable list;
- schema versions;
- exact test counts.

---

### STEP 6: CODE-REVIEWER WORK ORDER

Use the code-reviewer agent to perform an adversarial read-only review of every Session B change. Paste the step 1 to 5 reports below this work order.

Verify every candidate finding against the actual files before reporting it. Review in this order:

1. **Invented facts.**
   - No dataset license, URL, identifier, snapshot date, size, checksum, or source is invented. Each one is backed by a quoted official source in the step 1 report, or marked UNVERIFIED.
   - The manifest fields are complete.
   - The sample checksums match the manifest.
2. **Scripts.**
   - Strict mode, idempotent, bounded by default, no full download without an explicit flag.
   - Downloads stay in ignored paths.
   - No credentials or contact emails in any file; environment-variable names only.
3. **Samples.** Small, legal, and meeting the content requirements (multi-author, a large team, a DOI that overlaps another dataset).
4. **Build changes.**
   - `.gitignore` alignment.
   - `verifyPlatformPin` would actually fail on a violation; it is not ceremonial.
   - The Typesafe Config coordinate, version, and scope are correct, and have no forbidden effect on the hadoop classpath.
   - Ownership of `project/Versions.scala` was respected: only dependency-updater edited it.
5. **Contracts.**
   - Every required record exists, with provenance and a schema version.
   - The stable-ID formulas match the spec principles and are deterministic.
   - Pair canonicalization and every validation rule are actually enforced and tested.
   - The frozen wire examples are real round-trip fixtures.
   - The tests would fail if the behavior broke.
6. **Configuration.**
   - The precedence is as documented.
   - No hardcoded environment-specific values.
   - Placeholders only.
   - No secret or `.env` reads.
7. **Ownership and guards.**
   - Every changed path belongs to the agent that changed it.
   - No agent retried a blocked command as a variant.
   - `sbt check` output is quoted verbatim.

For each finding, give:
- severity;
- file and line;
- a concrete failure input;
- the impact;
- the owning agent.

Return APPROVE or REQUEST_CHANGES within the report contract. Do not edit any file.