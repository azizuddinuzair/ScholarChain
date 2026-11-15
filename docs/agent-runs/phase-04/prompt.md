# Phase 4 work order

Phase evidence directory: `docs/agent-runs/phase-04/`

This phase runs in two sessions:
- **Session A, constitutional amendment 5.** It must be ratified, committed, and followed by a Claude Code restart before Session B starts.
- **Session B, Phase 4 main work (ingestion and normalization).** Its work order will be appended below the Session A section after the restart.

---

## Session A: constitutional amendment 5 (factory-engineer, then code-reviewer)

### Orchestrator instructions

You are the orchestrator for Phase 4, Session A. Do not perform specialist work inline. Edit no file except the phase reports named below, and write those only with the Edit or Write tool.

1. **Step 1.** Use the `factory-engineer` agent with the FACTORY-ENGINEER WORK ORDER below. Paste it in full, with no commentary of your own. Wait until it finishes before doing anything else.
2. **Record step 1.** Whatever the status, write factory-engineer's complete final report, verbatim, to `docs/agent-runs/phase-04/agent-report.md` under the header `Session A: factory-engineer final report, <date>`. If the status is BLOCKED-ON or FAILED, write the file first, then stop and present the report.
3. **Step 2.** Use the `code-reviewer` agent with the CODE-REVIEWER WORK ORDER below. Paste it in full, followed by factory-engineer's complete final report. Wait until it finishes.
4. **Record step 2.** Whatever the verdict, write code-reviewer's complete final report, verbatim, to `docs/agent-runs/phase-04/review-report.md` under the header `Session A: code-reviewer final report, <date>`.
5. **Present to me:**
   - both STATUS lines and the verdict;
   - the complete constitutional diff;
   - the validator output and the hook-test pass/fail counts, before and after;
   - any MANUAL ACTION REQUIRED.

   Then stop. Do not repair anything. I ratify, commit, and restart.

You never write `prompt.md`, `human-gate.md`, `repair-NN.md`, or `commit.txt`. You never commit, push, or touch `.claude/.last-test-run`.

GUARD RULE (applies to you and to every agent in this session; paste it into each work order verbatim):
> If a hook or permission rule blocks a command, do not achieve that command's purpose by any other route: not a different command, a different pattern, a script file you write and then run, another tool, or splitting the work. The only permitted alternative is reading a file with the Read, Grep, or Glob tool. Otherwise stop and return `BLOCKED-ON human`, quoting the blocked command and the hook message. Any other workaround is a reportable incident.

EDIT RULE (same scope):
> Create and change files only with the Edit or Write tool. Never create or edit a file with shell heredocs, `python3`, `sed`, `awk`, redirection, or any script.

---

### FACTORY-ENGINEER WORK ORDER

GUARD RULE: [orchestrator pastes verbatim]
EDIT RULE: [orchestrator pastes verbatim]

Use the factory-engineer agent to prepare constitutional amendment 5. Change only constitutional files you own:
- `CLAUDE.md`
- `docs/agents.md`
- `.claude/hooks/**`
- `.claude/agents/**`, only where named below

Do not touch `.claude/settings.json` permission rules unless a change below cannot be made without it. If it can't, return `BLOCKED-ON human` and explain why.

Read first:
- `CLAUDE.md`
- `docs/agents.md`
- `.claude/hooks/guard-dangerous.sh`
- `.claude/hooks/test-hooks.sh`
- `docs/agent-runs/phase-03/human-gate.md` (section "Guard and process incidents")
- `docs/agent-runs/phase-03/repair-01.md` (the three "Human ruling" sections)
- `docs/agent-runs/phase-03/review-report.md` (Session A finding m1)

Before any edit, run `bash .claude/hooks/test-hooks.sh` and `bash .claude/hooks/validate-agent-files.sh`, and record the baseline counts.

#### Change 1: make the guard and edit rules constitutional

Add both rules to `CLAUDE.md` under "Security and cloud invariants", worded so they apply to every agent and to the orchestrator.

**Guard rule.** Use the GUARD RULE wording above. Also record that a human may authorize a specific alternative for a specific blocked command, and that the authorization is recorded in a phase repair record.

**Edit rule.** Agents and the orchestrator create and change repository files, and phase report files, only with the Edit or Write tool. Never with shell heredocs, `python3`, `sed`, `awk`, `tee`, redirection, or a script written for the purpose. These outputs are not edits and stay allowed:
- files produced by running the repository's own committed tools: sbt tasks including `sbt fmt`, `markTestRun`, and assembly; an owner's committed scripts writing their documented outputs; `scripts/archive-evidence.sh`;
- build output under `target/`;
- scratch files under the session scratchpad. Scratch files may not be executed as a way around a block (guard rule).

**Orchestrator protocol.** Add to `docs/agents.md`, in the section that defines orchestrator duties, or a new subsection there:
- the orchestrator pastes work orders, rules, and cited review findings in full, never as file references or summaries;
- it adds no commentary to rules;
- it runs steps strictly one after another;
- it writes phase reports only with Edit or Write.

#### Change 2: narrow three over-blocking guard patterns in `.claude/hooks/guard-dangerous.sh`

Each narrowing must keep blocking the real threat. Add hook tests in `.claude/hooks/test-hooks.sh` for every case listed below, in both directions. Every existing test must still pass, unless the human-ruled false positive itself is an existing test case. If so, report it and change only that expectation.

**(a) Environment dump.** The command `python3 -c "print(sorted(set([3,1,3])))"` was blocked as "environment dump (set with no arguments)".

Must still block:
- `set`
- `set | grep AWS`
- `env`
- `printenv`
- `export -p`
- `declare -p`
- `declare -x`
- `( set )`
- `sh -c 'set'`

Must allow:
- `python3 -c "print(sorted(set([3,1,3])))"`
- `set -euo pipefail`
- `set -x`
- `echo "use set() in python"`

**(b) Secret-material file extensions.** The command `sbt 'show core/Compile/dependencyClasspath' # moduleID.key,` was blocked at the private-key pattern (`guard-dangerous.sh:279`).

Must still block:
- `cat server.key`
- `cp ./certs/tls.key /tmp/x`
- `openssl rsa -in a.key -check`
- `less id.pem`
- `cat "my cert.p12"`
- `grep -r BEGIN keys/prod.key`
- `base64 secrets/app.jks`

Must allow:
- `sbt 'show core/Compile/dependencyClasspath' # moduleID.key,`
- `grep -n "entry.get(moduleID.key)" project/HadoopClasspathGuard.scala`
- `echo "the .key field"`

**(c) `.env` mentioned only as text.** A command whose text merely mentioned "`.env`-style files" (for example `grep -n "reads no .env-style files" modules/core/src/main/scala/scholarchain/core/config/ConfigLoader.scala`) was blocked as "command referencing secret material".

Must still block:
- `cat .env`
- `source .env`
- `. ./.env`
- `cp .env /tmp/x`
- `grep KEY .env.local`
- `cat config/.env.production`
- `tail -f ../.env`
- `env $(cat .env) sbt run`

Must allow:
- `grep -n "reads no .env-style files" modules/core/src/main/scala/scholarchain/core/config/ConfigLoader.scala`
- `git check-ignore -v --no-index .env`
- `echo "never read .env files"`

If (c) cannot be narrowed so that every must-block case stays blocked, keep the stricter behavior. Record each remaining false positive as an accepted KNOWN-GAP test, and say so.

**Not weakened.** The `Read` and `Grep` deny rules for `.env*` and secret paths in `.claude/settings.json` are the second layer for (b) and (c). Leave them unchanged and confirm they are unchanged.

#### Change 3: fix the wording from Phase 3 Session A finding m1

In `docs/agents.md` section 5:
- Retitle the heading so it no longer says "Phase 1 ratification amendments", for example "Ratified decisions".
- Correct the intro sentence: decision 22 comes from Phase 2 remaining risk 1 only; the `tests` exemption (remaining risk 2) is recorded in section 4.
- Add amendment 5 to the intro's list of amendments.

#### Constraints

- Change nothing else.
- Widen no tool, ownership, or autonomy.
- Every floor invariant stays intact: dangerous-command guards, the test-stop hook, the formatter, secret-read denial, terraform apply and destroy denial, destructive AWS denial, and force-push denial.

#### Validation

Run and quote the observed output of:
- `bash .claude/hooks/test-hooks.sh`: before and after counts, plus every new test name with its result;
- `bash .claude/hooks/validate-agent-files.sh`;
- `bash -n` on every changed hook;
- a JSON parse of `.claude/settings.json`, confirming it is unchanged with `git diff --quiet -- .claude/settings.json`.

#### Report

Use the `docs/agents.md` section 10 contract. Under VALIDATION RESULTS, include:
- the complete unified diff of every changed file, with no elided lines;
- the old and new regex for each narrowed pattern;
- a per-change authority justification;
- one-writer, collision, and orphan audits;
- a statement that nothing takes effect before human ratification and a session restart.

Then stop.

---

### CODE-REVIEWER WORK ORDER

Use the code-reviewer agent to perform an adversarial read-only review of amendment 5. The orchestrator pastes factory-engineer's complete final report below.

Verify every candidate finding against the actual files before reporting it. Check:

1. **Change 1.**
   - Both rules appear in `CLAUDE.md` with the required wording and scope.
   - The edit rule's allowed-outputs list does not open a loophole. In particular, a scratch script may not be executed to get around a block.
   - The orchestrator protocol is consistent with `docs/agent-runs/README.md`.
2. **Change 2, the most important part.** For each narrowed pattern:
   - Read the new regex, and try to construct an input it no longer blocks that the old one did and that is a real threat. Examples: a real `.env` read via a variable, a glob, `$(...)`, quoting tricks, or a path with a directory; a bare `set` reached through `;`, `&&`, a subshell, or `bash -c`; a real key file with an uppercase extension or reached through a variable.
   - Report each such input as a finding with its severity. A regression on a real secret read or an environment dump is critical.
   - Confirm that every listed must-block and must-allow case has a test with the right expectation.
   - Confirm the test counts went up.
   - Confirm `.claude/settings.json` is unchanged.
3. **Change 3.** The wording is accurate.
4. **Nothing else changed.** No widened tool, ownership, or autonomy. Every floor invariant is intact. The validator and hook-test output is observed, not just claimed.

For each finding give severity, file and line, failure input, impact, and owning agent. Return APPROVE or REQUEST_CHANGES within the report contract. Do not edit any file.


---

## Session B: raw ingestion and Hadoop MapReduce

Session A (amendment 5) is ratified at `305bdb6a125b076109d6c020cae0d38f28084ecf`, and Claude Code has been restarted since.

Human decisions for Session B:
1. **Local-only.**
   - No AWS calls, no EMR cluster, and no S3 writes in Phase 4.
   - infra-engineer writes the bounded EMR smoke-run script with dry-run as its only mode.
   - The real cluster smoke test (MapReduce on `emr-spark-8.1.0`, with EMR 7.x as the fallback for MapReduce only, and the check of whether EMR ships its own Typesafe Config) runs in Phase 12.
2. **Ownership (decision 2).**
   - entity-resolution-engineer writes the v1 pure blocking-key and match-feature functions first.
   - hadoop-engineer's blocking and candidate jobs call those functions and never reimplement them.
   - Phase 5 extends the functions.
3. **Local run input.** The local bounded pipeline runs on the DBLP 16 MB prefix that dataset-engineer already downloaded: `datasets/downloads/dblp/release-2026-11-01/dblp-2026-11-01.xml.gz.prefix-16777216`, about 154,515 complete records. Read it in place, with the committed DTD `datasets/samples/dblp/dblp.dtd`. Its truncated final record is an expected reject. OpenAlex, ORCID, and Crossref run on their committed samples under `datasets/samples/`.

### Orchestrator instructions

You are the orchestrator for Phase 4, Session B. Do not perform specialist work inline. Follow the orchestrator protocol in `docs/agents.md` section 1 and the guard and edit rules in `CLAUDE.md`.

Run steps 1 to 6 in order, each to completion before the next starts. After each step, append that agent's complete final report, verbatim, using the Edit or Write tool only:
- steps 1 to 5 go to `docs/agent-runs/phase-04/agent-report.md`, under `Session B step N: <agent> final report, <date>`;
- step 6 goes to `docs/agent-runs/phase-04/review-report.md`, under `Session B: code-reviewer final report, <date>`.

Append below the Session A content. Never overwrite it.

**Handoffs:**
- **Planned handoffs.** A step whose NEXT GATE names the next step's agent continues to that step.
- **Pre-authorized handoff in step 3, used at most once.** If hadoop-engineer returns `BLOCKED-ON build-engineer` for a build change (a test or runtime dependency, an assembly main class, or a build setting):
  1. Run build-engineer with hadoop-engineer's evidence.
  2. If build-engineer returns `BLOCKED-ON dependency-updater` for a version entry, run dependency-updater. Decision 22 applies.
  3. Rerun hadoop-engineer in a fresh context with all three reports.

  Append each report under `Session B step 3a`, `3b`, or `3c`.
- **Any other block.** Stop on any other `BLOCKED-ON`, or on `FAILED`. Write that report first, then present it.

When step 6 finishes, present:
- every STATUS line and the verdict;
- findings by owner;
- the final observed `sbt check`;
- the local pipeline counters;
- MANUAL ACTION REQUIRED.

Then stop. You never commit, push, or touch `.claude/.last-test-run`.

---

### STEP 1: ENTITY-RESOLUTION-ENGINEER

Use the entity-resolution-engineer agent to write the v1 pure functions in `modules/entity-resolution` that the Phase 4 MapReduce jobs will call.

The functions must be pure and deterministic:
- no Hadoop, Spark, AWS, network, LLM, clock, or random calls (`CLAUDE.md`);
- depend on `core` only;
- locale-independent (`Locale.ROOT`; see the Phase 3 M2 finding).

Write:
1. **Name normalization.** Unicode NFKD, diacritic folding, punctuation and whitespace, initials, name order (`Last, First` and `First Last`), DBLP disambiguation suffixes such as ` 0001`, and title normalization (markup, case, punctuation).
2. **Identifier normalization** for DOI, arXiv, ORCID (checksum-validated), and OpenAlex IDs. Reuse the `core` stable-ID functions; do not duplicate them.
3. **Blocking keys** for researchers (normalized last name plus first initial, with coauthor-context and affiliation variants) and works (normalized title prefix plus year, with venue variants).
   - Blocking keys carry a policy version.
   - Define a bounded-block policy: a maximum block size, ordered fallback keys that are more specific, and the action for a block that is still oversize (split by fallback key, then emit an oversize marker and counter instead of a giant group).
4. **Match features.** Deterministic features for a pair of records within a block: name similarity, title similarity, year difference, shared venue, coauthor overlap, affiliation overlap, and exact-identifier agreement or conflict. The output is a feature vector that the caller turns into a `core` MatchCandidate.
5. **Configuration parameters.** Do not edit `config/**`. In your report, list every threshold or limit these functions need from configuration: name, meaning, unit, proposed PROVISIONAL default, and validation range. At least: max block size, fallback-key order, and policy version.

MUnit tests under `modules/entity-resolution/src/test/**`:
- Each function, including Unicode, diacritics, Turkish locale, initials, name order, DBLP suffixes, and DOI prefixes.
- Determinism.
- The oversize-block policy on a synthetic common-name block.

Run `sbt check` last and quote it verbatim. Report:
- function signatures;
- the blocking-key formulas and policy version;
- the oversize policy;
- the feature definitions;
- the configuration-parameter list for step 2.

NEXT GATE: domain-engineer (step 2).

### STEP 2: DOMAIN-ENGINEER

Use the domain-engineer agent to add configuration for Phase 4. The orchestrator pastes the step 1 report in full below.

Add to `config/scholarchain.conf`, to the `ConfigLoader` typed model, and to `ConfigKeys`, in the same style as the existing keys (`${?ENV}` overrides, PROVISIONAL defaults, validation ranges, actionable errors):
1. Every parameter in step 1's configuration-parameter list.
2. These pipeline parameters:
   - giant-team threshold: the author count above which a work is counted as an oversize team and its pair expansion is reported;
   - maximum pair expansion per work;
   - number of reducers per job: one default plus optional per-job overrides;
   - intermediate compression codec;
   - DBLP record types to retain;
   - local pipeline input and output roots. The output root defaults to a path under `target/`.

Add tests: defaults load, environment overrides work, out-of-range values are rejected, and missing required values name their variable. Bump the config schema version if the file layout changes, and update the frozen config fixtures if any exist.

Run `sbt check` last and quote it verbatim. Report the new keys, environment variables, defaults, and ranges.

NEXT GATE: hadoop-engineer (step 3).

### STEP 3: HADOOP-ENGINEER

Use the hadoop-engineer agent to implement the ScholarChain Hadoop MapReduce pipeline in `modules/hadoop`. The orchestrator pastes the step 1 and step 2 reports in full below.

Implement the course spec's Phase 4 work order (jobs 1 to 7), following its "Detailed Hadoop requirements" section and the recommended job chain J01 to J09:

| Job | Name | What it does |
|---|---|---|
| J01 | DblpExtractJob | An XML input format that synchronizes on complete top-level records and never splits a record. It resolves entities with the committed DTD and handles multiline titles, Unicode, missing optional fields, and repeated authors. It emits WorkRecord and AuthorMention. |
| J02 | SourceNormalizeJob | One normalizer each for OpenAlex, ORCID, and Crossref, mapping into the `core` contracts without losing source IDs. It preserves author identifiers, affiliations, topic identifiers, abstracts when present, and work identifiers. |
| J03 | ExactIdentifierIndexJob | Builds the exact-identifier indexes. |
| J04 | ExactIdentifierJoinJob | Joins the indexes, with duplicate and conflict counters. |
| J05 | BlockingKeyJob | Builds bounded blocks, calling the step 1 functions. Oversize policy from step 2 config. |
| J06 | CandidateJoinJob | Emits MatchCandidate feature records, calling the step 1 functions. |
| J07 | PublicationTeamJob | Publication-team and author-paper records. |
| J08 | CoauthorPairExpansionJob | Exactly n*(n-1)/2 canonical-ordered pairs per work, with work ID, year, author position, and provenance. It counts and reports giant teams. |
| J09 | GraphCandidateExportJob | Partitioned Spark-ready files. |

**Required:**
- **Real MapReduce jobs** (Mapper, Reducer, Job, InputFormat, Partitioner), executed through Hadoop's local job runner. These must not be collection operations made to look like MapReduce.
- **The hadoop dependency edge.** Every call into `entityResolution` uses only its pure functions. `verifyHadoopClasspath` and `verifyPlatformPin` keep passing.
- **Counters.** Hadoop counters for input, accepted, rejected, duplicate, conflict, oversize block, oversize author team, emitted pair, missing key, and schema failure records.
- **Reject outputs.** Malformed or unsupported records go to versioned reject outputs. The truncated final DBLP record is one of these.
- **Partitioning.** An explicit partition strategy per job, with reducer counts from config.
- **Output paths.** Idempotent output paths containing the run ID and dataset snapshot, under the configured local output root, which is in `target/` by default. Document the S3 prefix template for Phase 12, but write nothing to S3.
- **Hygiene.** No mutable shared state across tasks. Compressed intermediate outputs. Deterministic outputs for deterministic inputs.
- **The local bounded pipeline.** A documented `sbt` entry point, for example `sbt "hadoop/runMain ..."`, that runs J01 to J09 on the decision 3 inputs.
- **Determinism evidence.** Run the pipeline twice with the same inputs and show equivalent logical output: per-output sorted record digests match.
- **Job contracts document.** Write `modules/hadoop/JOBS.md`. For every job it documents input format, input key and value, mapper output key and value, combiner, partitioner, reducer input and output, counter names, reject conditions, expected reducers, S3 input and output prefix templates, compression codec, idempotency rule, and test fixture.
- **Tests.**
  - Unit tests for the parsers, pair generation (hand-checkable papers with 1, 2, 3, and larger author lists), normalizers, and key functions.
  - Local-runner integration tests for at least J01, J07, and J08 on fixtures.
  - Fixtures go under `modules/hadoop/src/test/resources/`.
- **Build changes.** If you need a dependency or build change, return `BLOCKED-ON build-engineer` with the exact coordinates and the reason. Do not edit build files.

Run `sbt check` last, then the local bounded pipeline twice. Quote all three verbatim (the pipeline output may be trimmed to the counter blocks and summary). Report:
- the job graph;
- mapper and reducer key-value contracts;
- partition counts;
- counters per job;
- reject counts with examples;
- output paths;
- maximum observed team size;
- largest pair expansion;
- largest observed blocking group;
- the determinism evidence.

NEXT GATE: test-engineer (step 4).

### STEP 4: TEST-ENGINEER

Use the test-engineer agent to add adversarial tests under `tests/**`. Remember that the `tests` project depends on application projects test->compile only. The orchestrator pastes the step 3 report in full below.

Required cases:
- **Adversarial XML:** entity declarations, an undefined entity, CDATA, nested markup in titles, and records split across the input-format boundary.
- **Unicode:** combining characters, right-to-left text, and the Turkish dotted and dotless i.
- **Missing fields:** missing optional fields and missing required fields.
- **Duplicate IDs:** duplicate DBLP keys and duplicate DOIs across sources.
- **Common names:** a common-name block that exceeds the max block size and triggers the oversize policy.
- **Giant teams:** a giant team above the giant-team threshold, checking the counter and the exact pair count n*(n-1)/2.
- **Malformed inputs:** malformed JSON lines for each external source, which must reach the reject output.
- **Repeated runs:** equivalent output across repeated runs.

Do not edit application code. If a case exposes a defect, keep the test, mark it with the MUnit `.fail` modifier and a comment naming the owner, and report it. Run `sbt check` last and quote it verbatim with test counts.

NEXT GATE: infra-engineer (step 5).

### STEP 5: INFRA-ENGINEER

Use the infra-engineer agent to write the bounded EMR smoke-run script, dry-run only. The orchestrator pastes the step 3 report in full below.

Write `scripts/emr-smoke-run.sh`:
- bash strict mode;
- **dry-run is the only mode in Phase 4.** It prints the exact commands a later approved phase would run:
  - an EMR `emr-spark-8.1.0` cluster definition with bounded capacity, tags, an auto-termination timeout, and logs to an S3 prefix template;
  - steps that run `packageJobs` jars on a bounded input;
  - the EMR 7.x MapReduce-only fallback;
  - a check for a cluster-provided Typesafe Config;
  - teardown;
- the dry-run output includes an itemized cost estimate with each assumption stated, or `UNVERIFIED` where a price was not fetched;
- it makes no AWS CLI call of any kind, mutating or read-only, and reads no credentials;
- parameters come from environment-variable names only;
- a header comment says that execution requires a later human-approved phase (12 or 14) with budget alarms.

Run `bash -n` and a dry run, and quote both.

NEXT GATE: code-reviewer (step 6).

### STEP 6: CODE-REVIEWER

Use the code-reviewer agent to perform an adversarial read-only review of every Session B change. The orchestrator pastes the step 1 to 5 reports (and 3a to 3c if they ran) in full below.

Verify every candidate finding against the actual files before reporting it. Check:
1. **Spec Phase 4 gate.**
   - At least two real MapReduce jobs execute, and none is a collection operation made to look like MapReduce.
   - The DBLP parser handles record boundaries correctly.
   - Pair generation passes hand-checkable papers with 1, 2, 3, and larger author lists.
   - Counters and reject outputs are visible.
   - Repeated runs produce equivalent logical output.
   - Sample results carry provenance.
   - The adversarial cases exist.
2. **Ownership and purity.**
   - The blocking and feature logic lives only in `modules/entity-resolution` and is pure.
   - hadoop-engineer does not reimplement it.
   - No new LLM, AWS, or network dependency reaches the hadoop classpath.
3. **Configuration.** No hardcoded thresholds, reducer counts, codecs, or paths. The step 2 keys are validated.
4. **Correctness.**
   - Pairs are canonical-ordered, with exact counts.
   - The oversize-block and giant-team policies actually bound the reducer groups.
   - Output paths are idempotent and include the run ID and snapshot.
   - There is no mutable shared state across tasks.
5. **JOBS.md** is complete for every job and matches the code.
6. **The EMR script** makes no AWS call, reads no credentials, is dry-run only, and its cost estimate states its assumptions.
7. **Process.** No guard workaround, edits made with Edit or Write only, ownership respected, `sbt check` and pipeline output quoted verbatim.

For each finding give severity, file and line, failure input, impact, and owner. Return APPROVE or REQUEST_CHANGES. Do not edit any file.