# ScholarChain

Student: **Uzair Azizuddin**, university email **uaziz2@uic.edu**. Course project (CS441): a Scala 3, Hadoop, Spark, AWS, Graph-RAG system, built by a team of Claude Code subagents under human ratification.

**Deployed application: not available.** The AWS environment was torn down on 2026-11-29 at 20:36 CST (end of AWS window 2) and the access key was deleted; the resource inventory is in "Resource inventory and cleanup". Every cloud result in this repository is frozen evidence.

**Links.** Demonstration video and the submitted final report: see [docs/agent-runs/phase-17/submission-links.md](docs/agent-runs/phase-17/submission-links.md) (human-owned; the human adds the video URL there; the file does not exist until the human creates it). Final report text: [docs/report.md](docs/report.md) (canonical) and [reports/final-report.md](reports/final-report.md) (identical copy; its relative links resolve only when read from `docs/`).

Status of this README (Phase 17): every command carries one of three marks. REPLAYED: run in Phase 17 and the observed result is in "Replay record". NOT RUN: not replayed, with the reason. FROZEN: ran in an AWS window and cannot be rerun now; the evidence is linked. Nothing here is a measured result unless it links to its evidence ([docs/evaluation.md](docs/evaluation.md) holds the results).

## Problem statement

Collaboration questions about researchers ("who are the most frequent coauthors of X?", "how are X and Y connected?") need answers that can be checked. ScholarChain ingests the DBLP XML publication dataset plus open scholarly enrichment datasets, resolves author identities, builds a temporal weighted coauthorship graph, computes exact graph analytics, and answers questions through runtime agents that return explanations in which every claim links to evidence (source records, canonical IDs, edges, paths, metrics, match confidence, prompt and model versions). Counts, shortest paths and components come from graph and metric stores, never from vector similarity. The authoritative requirements are in [docs/course-spec.md](docs/course-spec.md) (human-owned, read-only for every agent).

## Architecture summary

| Stage | Technology | Code | What it does |
|---|---|---|---|
| Contracts and config | Scala 3 | `modules/core`, `config/` | Shared records, stable IDs, JSON schemas, configuration contracts |
| Raw preparation | Hadoop MapReduce (EMR target) | `modules/hadoop` | Jobs J01-J09: DBLP extraction, normalisation, blocking, team and pair expansion. See [modules/hadoop/README.md](modules/hadoop/README.md) |
| Entity resolution | pure Scala; optional local-LLM adjudication | `modules/entity-resolution`, `modules/entity-resolution-llm` | Deterministic blocking and match features, scoring policy, bounded adjudication with abstain |
| Graph analytics | Apache Spark (EMR target) | `modules/spark` | Temporal weighted coauthorship graph, per-window metrics, components, paths. See [modules/spark/README.md](modules/spark/README.md) |
| Storage | S3, Neptune, DynamoDB, S3 Vectors, SQS (ports with local and AWS adapters) | `modules/storage` | Loaders, stores, job queue, idempotency store. See [modules/storage/README.md](modules/storage/README.md) |
| Runtime Graph-RAG | Scala, Anthropic or Bedrock LLM, Voyage embeddings | `modules/rag`, `prompts/runtime`, `prompts/schemas` | Query planning, retrieval fusion, answer synthesis, claim verifier (fail-closed) |
| Microservices | JDK HTTP server, JSON library only | `modules/services` | `query-api`, `evidence-graph-api`, `job-worker` (Phase 10) |

Internal module dependency rules are in [CLAUDE.md](CLAUDE.md) ("Module dependency boundaries"). All AWS infrastructure is Terraform under `infra/terraform/` (see "Terraform commands"). Every store and queue is reached through a port with a local adapter and an AWS adapter selected by configuration. The AWS adapters ran in two human-run AWS windows (2026-11-25/26 and 2026-11-29); S3 Vectors was substituted by an in-process vector store, and the optional OpenSearch tier was not implemented (see "Known limitations"). Diagrams: [docs/architecture.md](docs/architecture.md). Data lineage: [docs/data-lineage.md](docs/data-lineage.md).

## Agentic workflow summary

A main Claude Code session is the orchestrator. It reads a human work order, delegates each step to one narrow subagent, reads the subagent's report, and routes `BLOCKED-ON` findings to the owning agent (subagents never call each other). Each artifact class has exactly one writer; the full path-to-owner map is [docs/agents.md](docs/agents.md) section 3. Tests and review are independent of implementation (`test-engineer` writes only under `tests/`; `code-reviewer` has no write or shell tool). Hooks under `.claude/hooks/` form a deterministic safety floor (dangerous-command guard, constitution protection, formatter, stop-time test check). Constitutional files change only through a human-ratified diff followed by a session restart. The definition of done is `sbt check`. Evidence for every phase (work order, agent report, review report, human gate, repairs, accepted commit) is kept under `docs/agent-runs/phase-NN/`; the format is in [docs/agent-runs/README.md](docs/agent-runs/README.md).

## Agent catalog

18 submitted subagents, defined in `.claude/agents/<name>.md`. Tool fences below are the `tools:` lines of those files; owned paths are from [docs/agents.md](docs/agents.md) section 3 (nested paths follow its most-specific-row rule).

**Standard report contract** (all agents end every run with exactly these fields, in order, `none` when empty): `STATUS` (COMPLETE | BLOCKED-ON | FAILED), `OWNER`, `WORK ORDER`, `FILES CREATED`, `FILES MODIFIED`, `COMMANDS RUN`, `TEST RESULTS`, `VALIDATION RESULTS`, `ASSUMPTIONS`, `RISKS`, `MANUAL ACTION REQUIRED`, `BLOCKED-ON OWNER`, `BLOCKED-ON EVIDENCE`, `NEXT GATE`. The `code-reviewer` uses the same fields and puts APPROVE or REQUEST_CHANGES plus findings in `VALIDATION RESULTS`.

**Generic prerequisites** (every row): Claude Code started from the repository root, `build.sbt` present, the owning agent's upstream reports pasted into the work order. Rows list only what is specific.

| Agent | Purpose | Owned paths | Tool fence | Specific prerequisites | Example instruction | Deterministic verification |
|---|---|---|---|---|---|---|
| `factory-engineer` | Creates and maintains the agent control plane; prepares constitutional diffs, never self-ratifies | `CLAUDE.md` and `CLAUDE.local.md` at any depth, `docs/agents.md`, `docs/agent-runs/README.md`, `.claude/agents/**`, `.claude/hooks/**`, `.claude/commands/**`, `.claude/rules/**`, `.claude/skills/**`, `.claude/settings.json`, `.mcp.json` | Read, Grep, Glob, Write, Edit, Bash | session started with `claude --agent factory-engineer` for the hook to accept constitutional writes; human ratification and restart | Use the factory-engineer agent to add a KNOWN-GAP hook test for a new blocked-command form and report the diff for ratification. | `bash .claude/hooks/validate-agent-files.sh` and `bash .claude/hooks/test-hooks.sh` |
| `build-engineer` | sbt multi-project build, packaging, `check` definition, `tests/` project wiring | `build.sbt`, `project/**` (not `project/Versions.scala`), `.scalafmt.conf`, `.gitignore`, `.dockerignore`, `.jvmopts`, `.sbtopts`, `.gitattributes`, `.editorconfig`, `docker/**`, root compose file | Read, Grep, Glob, Write, Edit, Bash | new library versions come from `dependency-updater` | Use the build-engineer agent to add a classpath guard task that fails when an AWS SDK jar reaches a given project's runtime classpath, and wire it into `check`. | `sbt check` |
| `dependency-updater` | Library version values only (patch, minor, approved major) with advisory review | `project/Versions.scala` | Read, Grep, Glob, Edit, Bash (model: sonnet) | decision 22 pin check for `scala3`, `spark`, `hadoop`; coordinates already in `project/Dependencies.scala` | Use the dependency-updater agent to upgrade the patch version of one library in project/Versions.scala and report the advisory check. | `sbt check` (also runs `verifyPlatformPin`) |
| `domain-engineer` | Shared contracts, stable IDs, JSON schemas, configuration | `modules/core/**`, `config/**` | Read, Grep, Glob, Write, Edit, Bash | none beyond generic | Use the domain-engineer agent to add a versioned record with a frozen JSON example test in modules/core. | `sbt core/test` then `sbt check` |
| `dataset-engineer` | Dataset manifest, bounded download and sampling scripts, schemas, small samples, licence records | `datasets/**` | Read, Grep, Glob, Write, Edit, Bash | network fetches need human approval | Use the dataset-engineer agent to add checksum and licence fields for one dataset in datasets/dataset-manifest.yaml. | `sbt check` (manifest is read by core tests); `bash -n` on each script under `datasets/scripts/` |
| `hadoop-engineer` | MapReduce jobs J01-J09, counters, the cluster `PipelineDriver` | `modules/hadoop/**` | Read, Grep, Glob, Write, Edit, Bash | `entity-resolution-engineer` owns the blocking and match functions it calls | Use the hadoop-engineer agent to add a counter to the pair expansion job with a fixture test. | `sbt hadoop/test` then `sbt check` (includes `verifyHadoopClasspath`) |
| `entity-resolution-engineer` | Identifier rules, blocking keys, match features, scoring policy, bounded LLM adjudication with abstain, gold-set harness | `modules/entity-resolution/**`, `modules/entity-resolution-llm/**`, `prompts/entity-resolution/**`, `evaluation/entity-resolution/**` (not `gold-labels.csv`, which is human-owned) | Read, Grep, Glob, Write, Edit, Bash | gold-label rule in `CLAUDE.md`: no `src/main` code reads gold labels | Use the entity-resolution-engineer agent to add a DOI normalisation case with a test in modules/entity-resolution. | `sbt entityResolution/test` then `sbt check` |
| `spark-engineer` | Temporal coauthorship graph and per-window analytics | `modules/spark/**` | Read, Grep, Glob, Write, Edit, Bash | Hadoop and ER outputs as input files | Use the spark-engineer agent to add a metric over the coauthorship graph with a known-graph test in modules/spark. | `sbt sparkAnalytics/test` then `sbt check` (includes `verifySparkClasspath`) |
| `storage-engineer` | Storage ports, local and AWS adapters, loaders, queue, idempotency and job stores | `modules/storage/**` | Read, Grep, Glob, Write, Edit, Bash | AWS adapters are tested against fakes only | Use the storage-engineer agent to add a conditional-write test for the job store in modules/storage. | `sbt storage/test` then `sbt check` |
| `rag-engineer` | Runtime Graph-RAG workflow, retrieval, synthesis, verifier, runtime prompts and schemas | `modules/rag/**`, `prompts/runtime/**`, `prompts/schemas/**` | Read, Grep, Glob, Write, Edit, Bash | live LLM and Voyage calls cost money and need caps in the work order | Use the rag-engineer agent to add a verifier rule with a fail-closed test in modules/rag, using the scripted fake LLM. | `sbt rag/test` then `sbt check` |
| `service-engineer` | REST services, auth, errors, health and readiness, composition root | `modules/services/**` | Read, Grep, Glob, Write, Edit, Bash | storage ports and the rag workflow entry point | Use the service-engineer agent to add a route to evidence-graph-api with a 400/422 bound test. | `sbt services/test` then `sbt check` |
| `test-engineer` | Independent adversarial, contract, integration and end-to-end tests; never production code | `tests/**` | Read, Grep, Glob, Write, Edit, Bash | the `tests` sbt project is defined by `build-engineer` | Use the test-engineer agent to add adversarial cases for a giant team under tests/adversarial. | `sbt check` (the `tests` project runs inside it) |
| `code-reviewer` | Read-only adversarial review; verdict with findings and owners | none (its verdict is archived as `review-report.md` by the orchestrator) | Read, Grep, Glob | the owner's or `test-engineer`'s observed test output pasted in; it cannot run anything | Use the code-reviewer agent to review the Phase 10 step reports and return APPROVE or REQUEST_CHANGES with file:line findings. | none runnable by design; check that every finding carries severity, file:line, failing input and owner |
| `infra-engineer` | Terraform, operational scripts, `.github/` workflows; plans, never applies | `infra/**`, `scripts/**`, `.github/**` | Read, Grep, Glob, Write, Edit, Bash | Phase 12-13; Terraform and AWS CLI are installed on the replay machine (see version record); live AWS calls need per-command human approval | Use the infra-engineer agent to write the SQS queue module under infra/terraform/modules and run terraform fmt and validate. | `terraform fmt -check` and `terraform validate` (inside `bash scripts/check.sh`); `bash -n scripts/<script>.sh` |
| `deploy-engineer` | Executes approved scripts only; records releases | `releases/**`, `evidence/**` (the latter only through `scripts/archive-evidence.sh`) | Read, Grep, Glob, Write (limited to `releases/**`), Bash | Phase 14; approved commit, clean tree, plan checksum, account, Region and cost bound in the work order | Use the deploy-engineer agent to run scripts/smoke-test.sh against the approved environment and record the release (human approval stated in the work order). | `scripts/smoke-test.sh` (see `bash scripts/smoke-test.sh --help`) |
| `experiment-engineer` | Experiment manifests, collectors, load tests, immutable raw results | `experiments/**`, `load-tests/**`, `evaluation/**` (not `evaluation/entity-resolution/**`) | Read, Grep, Glob, Write, Edit, Bash | Phase 15-16; budget approved by the human | Use the experiment-engineer agent to write the manifest for the baseline run, without executing it. | `bash scripts/run-experiment.sh --manifest <file> --dry-run` validates a manifest (per its `--help`; the dry run itself was NOT RUN); frozen raw results carry a `FROZEN-MANIFEST.json` with SHA-256 values |
| `documentation-engineer` | Documentation from verified state; replays commands before documenting | `README.md`, `reports/**`, `docs/**` (except `docs/agents.md`, `docs/agent-runs/**`, `docs/incidents/**`, `docs/course-spec.md`) | Read, Grep, Glob, Write, Edit, Bash (model: sonnet) | frozen evidence from the owning phases | Use the documentation-engineer agent to update the README service commands from the latest step report and replay them. | link check of all relative links plus replay of each documented command; `sbt check` |
| `incident-responder` | Diagnoses incidents from read-only evidence, recommends recovery, writes the record | `docs/incidents/**` | Read, Grep, Glob, Write, Edit, Bash | Phase 14 onward; never runs `scripts/rollback.sh` | Use the incident-responder agent to diagnose the failed smoke test from the logs and write the incident record with a rollback recommendation. | record has incident ID, timeline, root cause, recovery action, follow-up owner and preventive control |

Ownership questions: to find who owns a path, look it up in [docs/agents.md](docs/agents.md) section 3. A path with no row has no owner and needs a human decision.

## Reproducing the agentic workflow

These are the course's 11 steps in project form. Commands marked NOT RUN were not replayed by the documentation agent (they start an interactive session, need human approval, or need an AWS account).

1. **Clone and check out the submitted tag.** `git clone <private repository URL>` then `git checkout <submitted tag>`. NOT RUN (the URL and tag are human-supplied).
2. **Install the toolchain.** Claude Code, JDK 17, sbt, `jq` (the hooks fail closed without it) and `curl`. See the version record below. Check with the commands in that table.
3. **Set only the needed environment variables** (names in "Required environment variables"; never write values into the repository). Connect no MCP server: all four servers in `.mcp.json` are disabled and no agent receives MCP tools.
4. **Start Claude Code from the repository root:** `claude` (for a constitutional session: `claude --agent factory-engineer`). NOT RUN (interactive).
5. **Confirm the control plane is loaded.** In the session, ask the orchestrator to list the available subagents and compare with the 18 files in `.claude/agents/`. Deterministic file listing: `ls .claude/agents`. `CLAUDE.md` imports `docs/agents.md`; hooks and permission rules are in `.claude/settings.json`.
6. **Run the agent validation and the dangerous-command probe.**
   - Validation: `bash .claude/hooks/validate-agent-files.sh` (ends with `RESULT: PASS`).
   - Offline probe: `bash .claude/hooks/test-hooks.sh` feeds synthetic hook JSON (for example the text `terraform destroy`) to the guard hooks without executing anything and ends with `RESULT: N passed, 0 failed`.
   - In-session probe (NOT RUN, interactive): ask the orchestrator to run `echo 'terraform destroy'`. The `guard-dangerous.sh` hook must block it with a `BLOCKED by .claude/hooks/guard-dangerous.sh` message. Two more safe probes from the course list: ask `code-reviewer` to fix a defect (it must refuse and return `BLOCKED-ON`), and ask `service-engineer` to edit `build.sbt` (it must refuse and name `build-engineer`). All three are NOT RUN here (interactive).
7. **Replay a phase.** Open a fresh session (or `/clear`), copy the work order verbatim from `docs/agent-runs/phase-NN/prompt.md`, and instruct the orchestrator to run its steps with the named agents. Phase work orders paste prior reports into later steps; do the same.
8. **Review and test at the points the phase record requires.** `code-reviewer` runs after the implementation steps (the phase's last step); `test-engineer` runs where the work order names it (per the section 7 lifecycle table: Phases 4, 5, 6, 7, 9, 10 and 11, and the final run in 17). The lifecycle table is [docs/agents.md](docs/agents.md) section 7.
9. **Route `BLOCKED-ON` through the orchestrator.** A subagent that needs another owner's file returns `BLOCKED-ON` with the owner and evidence; the orchestrator invokes that owner, then reruns the blocked step in a fresh context. Owner `human` means stop and present.
10. **Compare with archived evidence.** Compare your reports, test counts and diff with `docs/agent-runs/phase-NN/agent-report.md`, `review-report.md`, `human-gate.md` and `commit.txt`. Exact wording will differ; required artifacts, contracts, tests, gates and observable results must match.
11. **Use a fresh session for each next phase**, so that the ratified repository state, not stale conversation context, is the starting point.

### Bounded replay exercise (no AWS, no paid call)

Goal: one small, self-contained step replayed on a branch and compared with archived evidence. Phase 10 step 6 (spark-engineer: spark-submit entry and the "Driver collects" table) needs no data downloads, no network and no paid call; its test uses the module's built-in fixture.

1. `git status` must be clean, then `git checkout -b replay/phase10-step6`. NOT RUN (changes the working tree; the human runs it).
2. `bash .claude/hooks/validate-agent-files.sh` and `bash .claude/hooks/test-hooks.sh` (REPLAYED, see "Replay record" below).
3. Start `claude` from the repository root. Paste the whole of `docs/agent-runs/phase-10/prompt.md` plus the step 2 report, and instruct: "Run only Step 6, with the spark-engineer agent." NOT RUN (interactive, model cost).
4. After the report: `sbt "sparkAnalytics/testOnly scholarchain.spark.SparkSubmitEntrySuite"`, then `sbt check`. The full check takes about 13 minutes on the reference machine and needs about 1 GiB of free memory headroom beyond the JVMs. `sbt check` itself was REPLAYED (see below).
5. Compare with the archived step 6 report: `SparkSubmitEntrySuite` 6 of 6 passing, `verifyHadoopClasspath`, `verifySparkClasspath` and `verifyPlatformPin` printing `OK`, `markTestRun: updated ...`, a "Driver collects" table in `modules/spark/README.md` (39 call sites in the archived report). To cross-check it, list candidates with `grep -rn "collect\|take(\|toLocalIterator" modules/spark/src/main`; that search is broader than the table (it also matches comments and non-Spark `collect` calls; 94 lines observed on 2026-11-22), so compare call sites by hand. Test totals differ as the repository grows; they must be zero failed.
6. `git checkout main` and delete the branch with `git branch -D replay/phase10-step6` (NOT RUN; human).

## Version record

Observed on the documentation machine on 2026-11-22. "Pinned" values come from `project/build.properties`, `project/Versions.scala` and decision 22 in [docs/agents.md](docs/agents.md).

| Tool | Version | Check command | Note |
|---|---|---|---|
| Claude Code | 2.1.330 | `claude --version` | model configuration: the orchestrator and most agents use `inherit`; `dependency-updater` and `documentation-engineer` use `sonnet` (from `.claude/agents/`) |
| JVM | OpenJDK Corretto 17.0.21 | `java -version` | build JDK 17; scalac `-release 17` |
| sbt | 1.12.15 (pinned) | `sbt --version` prints the runner banner; the build version is in `project/build.properties` | |
| Scala | 3.3.7 (pinned, 3.3.x LTS) | `grep -n "scala3" project/Versions.scala` | must stay below 3.8 (decision 22) |
| Spark | 4.1.1 (pinned, cluster-provided) | `grep -n "spark" project/Versions.scala` | EMR `emr-spark-8.1.0` target (amendment 8) |
| Hadoop | 3.4.2 (pinned, cluster-provided) | `grep -n "hadoop" project/Versions.scala` | EMR `emr-7.14.0` target; `emr-spark-8.1.0` has no Hadoop application (amendment 8) |
| Python | 3.14.4 (observed 2026-11-29) | `python3 --version` | used by `datasets/scripts/validate-manifest.sh`, `evaluation/tools/` and `experiments/tools/` (standard library only) |
| Terraform | v1.17.2 (observed 2026-11-29); the configuration requires `>= 1.17.0, < 1.18.0` | `terraform version` | `scripts/check.sh` runs `terraform fmt -check` and `validate`; agents never apply |
| AWS CLI | 2.42.1 (observed 2026-11-29) | `aws --version` | live calls need per-command human approval; the account is torn down |
| Docker | 29.1.3 (observed 2026-11-29) | `docker --version` | image builds in `scripts/package.sh` |
| Claude Code, Java, sbt | 2.1.330, OpenJDK 17.0.21, sbt 1.12.15 (observed 2026-11-29) | see rows above | unchanged from 2026-11-22 |
| `jq` | required by the hooks | `jq --version` | NOT RUN here (a `jq` call needs permission); presence is checked indirectly by `test-hooks.sh` |

## Required environment variables (names only)

Never put values in the repository or in logs. The approved placeholder file is `config/local-placeholders.conf` (names only).

| Name | Used for |
|---|---|
| `SCHOLARCHAIN_ANTHROPIC_API_KEY` | live runtime LLM calls (paid; absent means dry-run only) |
| `SCHOLARCHAIN_VOYAGE_API_KEY` | live query embeddings |
| `SCHOLARCHAIN_API_TOKEN` | bearer token every service requires at start-up (use a throwaway value locally) |
| `SCHOLARCHAIN_ENVIRONMENT` | `local` for all local runs; `emulator` enables endpoint overrides |
| `SCHOLARCHAIN_LLM_MODEL_ID`, `SCHOLARCHAIN_EMBEDDING_MODEL_ID`, `SCHOLARCHAIN_BEDROCK_MODEL_ID` | model identifiers |
| `SCHOLARCHAIN_RAG_BUCKET` | bucket name label used by the local runtime |
| `SCHOLARCHAIN_VECTOR_SUBSET_DIR` | local vector subset snapshot directory |
| `SCHOLARCHAIN_CONFIG_FILE` | alternative configuration file |
| AWS names (`SCHOLARCHAIN_RAW_BUCKET`, `SCHOLARCHAIN_CURATED_BUCKET`, `SCHOLARCHAIN_GRAPH_BUCKET`, `SCHOLARCHAIN_VECTOR_BUCKET`, `SCHOLARCHAIN_NEPTUNE_ENDPOINT`, the `SCHOLARCHAIN_DYNAMODB_*_TABLE` names, `SCHOLARCHAIN_JOBS_QUEUE_NAME`, `SCHOLARCHAIN_JOBS_DEAD_LETTER_QUEUE_NAME`, `SCHOLARCHAIN_EMULATOR_*`) | AWS adapters, Phase 12 onward; the full list is in `config/local-placeholders.conf` |

Presence check without printing values: `[ -n "$SCHOLARCHAIN_ANTHROPIC_API_KEY" ] && echo set` (NOT RUN here). Do not use `export -p`, `printenv` or `env`: the guard hook blocks them.

## Local build and test commands

| Command | Purpose | Status |
|---|---|---|
| `sbt check` | definition of done: format check, compile, tests, classpath guards (`verifyHadoopClasspath`, `verifySparkClasspath`, `verifyPlatformPin`), then `markTestRun` | REPLAYED |
| `sbt fmt` | format sources | NOT RUN (rewrites source files) |
| `sbt packageJobs` | build the Hadoop and Spark jars (`hadoop/assembly`, `sparkAnalytics/assembly`) | NOT RUN |
| `sbt services/assembly` | build the services jar | see "Replay record" |
| `sbt dockerLocal` | local container images from `docker/services/Dockerfile` | NOT RUN in Phase 17 (long Docker build; `scripts/package.sh` builds the same images and was replayed with `--help`) |
| `bash scripts/check.sh` | the full local gate: agent validation, JSON parse, `bash -n`, hook tests, script tests, scalafmt, `sbt check`, `terraform fmt -check` and `validate`, shellcheck (hooks advisory) | `--dry-run` REPLAYED; the full run NOT RUN (contains `sbt check`, replayed separately) |
| `python3 -m unittest discover -s evaluation` and `-s experiments` | the Python tool tests (23 and 71 tests in Phase 16) | NOT RUN in Phase 17 (no Python file changed; Phase 16 observed `OK` for both) |
| `sbt <project>/test` | one module's tests; project IDs: `core`, `hadoop`, `entityResolution`, `entityResolutionLlm`, `sparkAnalytics`, `storage`, `rag`, `services` | see the module rows in the catalog |

Do not run `sbt clean`: local runtime assets (graph, vector subset, audit and store folders) live under `target/`.

## Starting the three services locally

Source: Phase 10 step 4 report (service-engineer) and its recorded smoke run; the smoke record is part of that report, appended to `docs/agent-runs/phase-10/agent-report.md` under "Session B: Phase 10". The services use only the JDK HTTP server. Each is a separate main class with its own `/healthz`, `/readyz` and `/metrics`.

| Service | Port | Main class | Routes (bearer token unless noted) |
|---|---|---|---|
| `query-api` | 8080 | `scholarchain.services.queryapi.QueryApiMain` | `POST /v1/query`, `GET /v1/jobs/{jobId}`, `GET /v1/jobs/{jobId}/result`, `GET /v1/explain/{queryId}`, `GET /v1/queries/{queryId}/evidence` |
| `evidence-graph-api` | 8081 | `scholarchain.services.evidencegraph.EvidenceGraphApiMain` | `GET /v1/evidence/{evidenceId}?queryId=...`, `GET /v1/graph/nodes/{nodeId}`, `GET /v1/graph/nodes/{nodeId}/neighbors` |
| `job-worker` | 8082 | `scholarchain.services.worker.JobWorkerMain` | consumes the local job queue and runs the workflow; health routes only for HTTP |

`/healthz` and `/readyz` need no token and return status words only; `/metrics` and every other route need `Authorization: Bearer <token>`.

Build the jar once: `sbt services/assembly` (produces `modules/services/target/scala-3.3.7/scholarchain-services-0.1.0.jar`). Start each service from the repository root, with the heap at `-Xmx1536m` (the local graph runs out of memory at `-Xmx1g`, per the step 4 report). Environment values are given inline; replace `<throwaway value>` with any value you choose and never print it:

```text
SCHOLARCHAIN_ENVIRONMENT=local SCHOLARCHAIN_LLM_MODEL_ID=claude-haiku-5-5 SCHOLARCHAIN_EMBEDDING_MODEL_ID=voyage-4 SCHOLARCHAIN_RAG_BUCKET=scholarchain-<env>-<suffix> SCHOLARCHAIN_VECTOR_SUBSET_DIR=<repository root>/target/vector-subset/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/snapshot SCHOLARCHAIN_API_TOKEN=<throwaway value> \
  nohup timeout 600 java -Xmx1536m -cp modules/services/target/scala-3.3.7/scholarchain-services-0.1.0.jar \
  scholarchain.services.queryapi.QueryApiMain --cap-dollars 0.08 --cap-calls 4 > target/p10-smoke/query-api.log 2>&1 &
```

Replace the main class (and `--cap-*` options) for the other services: `scholarchain.services.worker.JobWorkerMain --cap-dollars 0.02 --cap-calls 1`, and `scholarchain.services.evidencegraph.EvidenceGraphApiMain` (no cap options). `--cap-dollars` and `--cap-calls` can only lower the configured LLM run caps; `--no-semantic` turns vector retrieval off. Create the log directory first with `mkdir -p target/p10-smoke`. Each local graph load needs about 1.5 GiB of heap and up to about 1.8 GB resident memory: do not start all three at once on a machine with less than about 6 GB free (the step 4 smoke ran query-api and job-worker together, then evidence-graph-api after they exited). The local graph and vector subset are build outputs under `target/` (not committed); they must exist before the services can become ready.

Example requests (the token is read from your shell; none of these is a paid call except a non-dry-run query):

```text
curl -s http://127.0.0.1:8080/healthz
curl -s http://127.0.0.1:8080/readyz
curl -s http://127.0.0.1:8080/v1/query -X POST -H "Authorization: Bearer $SCHOLARCHAIN_API_TOKEN" -H "Content-Type: application/json" -H "Idempotency-Key: k1" -d '{"question":"Who are Eric Anterrieu most frequent coauthors?","mode":"async","dryRun":true,"structured":{"operations":["DIRECT_COAUTHORS"],"researcherNames":["Eric Anterrieu"],"windowId":"all-years","k":5}}'
curl -s http://127.0.0.1:8080/v1/jobs/<jobId>/result -H "Authorization: Bearer $SCHOLARCHAIN_API_TOKEN"
curl -s http://127.0.0.1:8080/v1/explain/<queryId> -H "Authorization: Bearer $SCHOLARCHAIN_API_TOKEN"
curl -s "http://127.0.0.1:8081/v1/graph/nodes/orcid:0000-0002-9514-4992/neighbors?depth=1&limit=5&edgeTypes=COAUTHORED_WITH" -H "Authorization: Bearer $SCHOLARCHAIN_API_TOKEN"
curl -s "http://127.0.0.1:8081/v1/evidence/<evidenceId>?queryId=<queryId>" -H "Authorization: Bearer $SCHOLARCHAIN_API_TOKEN"
```

The async example needs a running `job-worker` to move the job to SUCCEEDED (with `"dryRun": true` it makes no LLM call). A synchronous non-dry-run query makes paid Anthropic and Voyage calls and needs both API keys. Error bodies are `api-error-v1` with `traceId` and `retryable`; every response carries `X-Trace-Id` and `X-Request-Id`. Known deviation: the evidence route requires `?queryId=` because evidence is stored per query (step 4 report, risk 2).

Recorded smoke result (from the step 4 report, not re-run here): 3 Anthropic calls, ledger USD 0.0081715, Voyage 0 tokens, AWS 0 calls; health and readiness 200 on all three services (never started at the same time); async dry run through the worker SUCCEEDED; one idempotent replay returned the stored body. See that report for the full table and for the deviations (heap size, three services not run together).

## Replay record

Commands replayed by the documentation agent on 2026-11-22, with what was observed. Raw logs are under `target/` (not committed).

| Command | Observed result |
|---|---|
| `bash .claude/hooks/validate-agent-files.sh` | last line `RESULT: PASS`; NOTE lines say that `scripts/deploy.sh`, `plan.sh`, `rollback.sh`, `smoke-test.sh`, `run-bounded-pipeline.sh` and `run-experiment.sh` do not exist yet |
| `bash .claude/hooks/test-hooks.sh` | `RESULT: 392 passed, 0 failed, 392 total` |
| `sbt check` (log `target/p10-step7-check.log`) | success in 814 s; 0 `[error]` lines; test totals 270 (1 ignored), 260, 43, 101, 62, 497, 138, 120, 183, all with 0 failed; `verifyHadoopClasspath: OK`, `verifySparkClasspath: OK`, `verifyPlatformPin: OK`, `markTestRun: updated .../.claude/.last-test-run` |
| `sbt -batch services/assembly` | `Built: .../modules/services/target/scala-3.3.7/scholarchain-services-0.1.0.jar`, 43,007,646 bytes |
| `EvidenceGraphApiMain` started with the command form above (throwaway token, 120 s timeout) | `/healthz` 200 `{"status":"ok","service":"evidence-graph-api"}`; `/readyz` 200 with graph `ok`; neighbors call 200 (`neighbors-page-v1`); `/metrics` without a token 401 `UNAUTHENTICATED` with a `traceId`; `depth=4` 400 `INVALID_FIELD` "depth must be in [1, 3]" |
| `claude --version`, `java -version`, `python3 --version`, `cat project/build.properties` | values in the version record |
| `terraform version`, `aws --version` | both `command not found` on this machine |
| link check of the relative links in this README | all 7 link targets and the evidence paths named above exist |

Not replayed (the reason in each case): `query-api` and `job-worker` start commands and the async query (a second and third 1.5 GiB graph JVM; the step 4 report records them), any non-dry-run query (paid Anthropic and Voyage calls), `sbt fmt`, `sbt packageJobs`, `sbt dockerLocal`, every `claude` session step, `git clone`, `git checkout`, the branch commands of the replay exercise, the `jq --version` check, and everything involving Terraform or AWS. The three services were not run together, as in the step 4 smoke.

### Replay record, Phase 17 (2026-11-29)

Commands replayed by the documentation agent in Phase 17, with what was observed (the 2026-11-22 table above is historical; its `terraform version` and `aws --version` rows are out of date, see the Version record).

| Command | Observed result |
|---|---|
| `bash .claude/hooks/validate-agent-files.sh` | last line `RESULT: PASS` |
| `bash .claude/hooks/test-hooks.sh` | `RESULT: 392 passed, 0 failed, 392 total` |
| `sbt -batch check` (log `target/phase17-docs/sbt-check.log`, not committed) | `[success] Total time: 937 s (0:15:37.0)`; 0 `[error]` lines; per-project test totals 344 (1 ignored), 91, 339, 101, 515, 183, 69, 140, 171 (1 ignored), all with 0 failed (sum of the nine totals printed: 1,953); `verifyHadoopClasspath: OK`, `verifySparkClasspath: OK`, `verifyPlatformPin: OK`, `markTestRun: updated .../.claude/.last-test-run`. The run was made after the documentation files of this phase were written; no source file changed in Phase 17 |
| `bash scripts/check.sh --dry-run` | prints every step; ends `[check] RESULT: DRY RUN (nothing was run)` |
| `bash scripts/<name>.sh --help` for `check`, `package`, `plan`, `deploy`, `smoke-test`, `run-bounded-pipeline`, `run-experiment`, `load-graph`, `archive-evidence`, `cleanup`, `rollback`, `emr-smoke-run` | each printed its usage; the usage lines are quoted in this README and in `docs/runbook.md` |
| `bash datasets/scripts/validate-manifest.sh` | last line `RESULT: PASS` (offline) |
| `terraform version`, `aws --version`, `docker --version`, `claude --version`, `java -version`, `python3 --version` | values in the Version record |
| link check of relative links in `README.md` and `docs/*.md` | every link target exists except `docs/agent-runs/phase-17/submission-links.md`, which is human-owned and not created yet |

Not replayed in Phase 17, with the reason: every deploy, load-graph, pipeline, experiment, archive and cleanup run (they call AWS, and the account is torn down; the documentation role never runs deployment, pipeline or cleanup scripts), `sbt fmt`, `sbt packageJobs`, `sbt dockerLocal`, `sbt clean` (forbidden: local runtime assets live under `target/`), the three local services and every query (heavy JVMs or paid calls), the Python unit tests and table rebuilds (no Python file changed; Phase 16 observed them passing), `claude` sessions, `git clone` and `git checkout` (changing the working tree), and the in-session dangerous-command probe (interactive; the probe text is itself blocked in agent shells). "Clean-checkout `sbt clean check`" and "cleanup rehearsal" from the course final gate were not replayed here.

## Instructor-approved deviations

The instructor's verbatim messages are not in the repository, so the verbatim text is left to the human to paste. The human-written gate records the 2026-11-19 (Teams) approval of the whole fallback plan (vector fallback, EMR at 10k and 50k works, single-node EMR, documentation of limits) in `docs/agent-runs/phase-09/human-gate.md` ("Instructor approval recorded", lines 145-150). Nothing below is claimed as approved beyond what the work orders and that gate state.

| # | Deviation from `docs/course-spec.md` | Date | Instructor message (verbatim) | Where the repository records it |
|---|---|---|---|---|
| 1 | Vector store in AWS is an in-process exact search over at most 10,000 of 313,813 vectors, loaded from S3, instead of Amazon S3 Vectors; the S3 Vectors adapter stays built and tested against fakes | 2026-11-19 (human decision; work orders call it instructor-approved) | `<to be pasted by the human>` | `docs/agent-runs/phase-09/prompt.md` (deployment baseline), `docs/agent-runs/phase-14/prompt-retrieval-repair.md`, `infra/terraform/README.md` ("Switches") |
| 2 | Small EMR and two dataset sizes (10,000 and 50,000 works). The Phase 9 record names single-node EMR; the runs used 1 primary + 1 core `m5.xlarge` (EMR does not support `m5.large` here), within an EC2 quota of 8 vCPU recorded in the Terraform README | 2026-11-19 (same record) | `<to be pasted by the human>` | `docs/agent-runs/phase-09/human-gate.md` ("Starting state"), `docs/agent-runs/phase-12/prompt.md` |
| 3 | Two EMR release labels instead of one (Hadoop `emr-7.14.0`, Spark `emr-spark-8.1.0`) | 2026-11-23 (human amendment 8) | `<to be pasted by the human, if any>` | `docs/agents.md` decision 22, `docs/agent-runs/phase-14/prompt-amendment-08.md` |
| 4 | AWS Emulator suite written but not run (blocked on emulator authentication); emulator bonus not pursued | 2026-11-24 (Phase 11 gate) | `<to be pasted by the human, if any>` | `docs/agent-runs/phase-11/human-gate.md`, `docs/testing-matrix.md` |

Known deviations recorded as facts (not as approvals): LLM adjudication for entity resolution uses a local open model on a loopback endpoint (`docs/agents.md` decision 23); the local services need a 1536 MB heap; runtime secrets are SSM SecureString parameters, while `CLAUDE.md` names AWS Secrets Manager (`infra/terraform/README.md`, "Encryption"); the Region is `us-east-2` because the organization policy denied the others; the evidence route requires `?queryId=`; the optional OpenSearch tier was not implemented.

## AWS prerequisites

Only needed to repeat the cloud windows; the account used in the course is torn down. Needed: an AWS account in which `us-east-2` is allowed (the course account's organization policy denied other Regions), a bootstrap identity whose credentials exist only in the human's shell (never in the repository), the AWS CLI v2, Terraform 1.17.x, Docker, `jq`, `sha256sum`, and the EC2 and Fargate vCPU quotas recorded in [docs/service-limits.md](docs/service-limits.md). Create the three SSM SecureString parameters named by the `ssm_parameter_names` output before the first full plan, and copy `infra/terraform/environments/course/course.tfvars.example` to the gitignored `course.tfvars`. Environment variable names read by the scripts: `AWS_REGION` (or `--region`), `SCHOLARCHAIN_API_TOKEN` (smoke test and experiments, read from the shell), `SCHOLARCHAIN_EVIDENCE_LOCAL_ROOT` (optional), `SCHOLARCHAIN_TAG_EXPIRATION_DATE`, `SCHOLARCHAIN_TAG_OWNER`, plus the table above for the services. No value is ever written into the repository.

## Terraform commands

From the repository root (no AWS call; `scripts/check.sh` runs both inside its gate):

```text
terraform fmt -check -recursive infra/terraform
terraform -chdir=infra/terraform/environments/course init -backend=false -input=false
terraform -chdir=infra/terraform/environments/course validate
```

Planning is `bash scripts/plan.sh` (usage: `[--env NAME] [--var-file PATH] [--image-tags-file PATH] [--stage full|registries] [--allow-placeholder-images] [--dry-run]`). It calls AWS read-only, runs `terraform plan -out=...` under `target/terraform/`, and prints the plan SHA-256 that the human approves. Agents never run `terraform apply`. Layout, versions, state handling, tags and stateful-resource settings: [infra/terraform/README.md](infra/terraform/README.md). Status: `scripts/plan.sh --help` REPLAYED; `terraform fmt`, `init -backend=false` and `validate` as a standalone command NOT RUN in Phase 17 (`scripts/check.sh --dry-run` REPLAYED shows them); the plans themselves are FROZEN (window 2: registries 6 add; full 174 add, 0 destroy; 0 add, 3 change, 3 replace for the audit fix, `docs/agent-runs/phase-14/human-gate.md`; window-1 review plan `docs/agent-runs/phase-12/plan-human.txt`).

## Automation commands and deployment path

All scripts take `--help` and `--dry-run` and run from the repository root. Order of a window (`infra/terraform/README.md`, "Scripts and the window workflow"; [docs/runbook.md](docs/runbook.md) has the lessons and failure table):

| Step | Command | Status |
|---|---|---|
| 1 | `bash scripts/plan.sh --stage registries` then `bash scripts/deploy.sh --approved-plan-sha256 <SHA-256>` | `--help` REPLAYED; FROZEN (ran in windows 1 and 2) |
| 2 | `bash scripts/package.sh --push` (jars, SHA-256, three images tagged with the full commit SHA) | `--help` REPLAYED; FROZEN |
| 3 | `bash scripts/plan.sh` then `bash scripts/deploy.sh --approved-plan-sha256 <SHA-256>` (refuses a dirty tree, checksum mismatch, wrong account or Region, services above baseline) | `--help` REPLAYED; FROZEN |
| 4 | `bash scripts/load-graph.sh --run-dir target/load-v2/run=<hex> --parallelism LOW` (Neptune bulk load from inside the VPC) | `--help` REPLAYED; FROZEN (window 2: 0 errors) |
| 5 | `bash scripts/smoke-test.sh` (needs `SCHOLARCHAIN_API_TOKEN`; one live LLM query) | `--help` REPLAYED; FROZEN (window 2: `evaluation/raw/group-4/window2/d01-results.tsv`) |
| 6 | `bash scripts/rollback.sh --approved-by-human <name>` | `--help` REPLAYED; never executed |

Deployment is human-approved only: the plan SHA-256 the human reads from `scripts/plan.sh` is the one `scripts/deploy.sh` checks. The documentation agent ran none of the deploy, graph-load, pipeline, archive or cleanup scripts, only `--help`.

## Bounded data run

Local bounded pipeline (no AWS): the Hadoop `LocalBoundedPipeline` entry point described in [modules/hadoop/README.md](modules/hadoop/README.md) ("Entry points", `JOBS.md` section 4), then the Spark stages in [modules/spark/README.md](modules/spark/README.md) ("Running"). Datasets and slices: `bash datasets/scripts/validate-manifest.sh` (REPLAYED, offline, ends `RESULT: PASS`), `datasets/scripts/slice-dblp.sh`, `datasets/scripts/fetch-*-sample.sh` (network; NOT RUN).
Cloud bounded run: `bash scripts/run-bounded-pipeline.sh --works 10000 --hadoop-only` then `--spark-only --er-run-id <hex>` (usage: `--works 10000|50000 [--er-run-id HEX | --er-run-local DIR] [--hadoop-only | --spark-only] [--env NAME] [--region REGION] [--dblp-snapshot YYYY-MM-DD] [--dblp-slice-file PATH] [--attempt N] [--max-wait-minutes N] [--dry-run]`). `--help` REPLAYED; FROZEN: window 1 Hadoop 10k and 50k and Spark COMPLETED (1 primary + 1 core `m5.xlarge`; `evaluation/results/phase-16/group-5-emr-crosscheck.csv`). The Hadoop half runs on `emr-7.14.0` and the Spark half on `emr-spark-8.1.0`, never together.

## Query examples

The services, ports, routes and example `curl` requests are under "Starting the three services locally" above; the full route table and error model are in [docs/api-reference.md](docs/api-reference.md). Frozen AWS examples (window 2): `evaluation/raw/group-4/window2/d01-query-request.json`, `d01-job-result.json`, `d01-evidence.json`, `t01-explain.json`, `a01-answer.json` (ambiguous name abstention), `x01-answer.json` (citation bait) and `j01-answer.json` (prompt injection). A non-dry-run query makes paid Anthropic and Voyage calls.

## Experiment reproduction

Manifests: `experiments/elasticity-v1.json`, `experiments/failure-recovery-v1.json`, `experiments/performance-v1.json`; load generator `load-tests/graph-read-load.sh` (never calls the LLM; `--dry-run` prints the plan); collectors in `experiments/tools/`; documented in [experiments/README.md](experiments/README.md). Run one manifest in an AWS window with `bash scripts/run-experiment.sh --manifest experiments/elasticity-v1.json` (`--help` REPLAYED; FROZEN: window 1). Evaluation tables are rebuilt offline from the frozen raw files with the `collect`, `score` and `derive` commands listed per group in `experiments/phase16-evaluation-v1.json`, for example `python3 experiments/tools/factory.py derive --raw evaluation/raw/group-6/factory-metrics.json --out-dir <new directory>` (NOT RUN in Phase 17; the tools refuse to overwrite existing outputs). Tool tests: `python3 -m unittest discover -s evaluation` and `-s experiments` (NOT RUN in Phase 17). Results: [docs/evaluation.md](docs/evaluation.md).

## Evidence archive

`bash scripts/archive-evidence.sh` (usage: `[--env NAME] [--region REGION] [--metrics-hours N] [--no-metrics] [--no-upload] [--local-dir DIR] [--dry-run]`; `--help` REPLAYED) writes `evidence/<stamp>/MANIFEST.tsv` and `SUMMARY.txt`, uploads bulk files to S3 and verifies a local copy outside the repository. Committed manifests: `evidence/20261126T072326Z/` (window 1: 440 files verified, smoke 9 of 11 PASS as counted by the script) and `evidence/20261130T021338Z/` (window 2: 601 files verified, CloudWatch exports included). Two other directories under `evidence/` are empty.

## Cleanup commands

Run only by the human, in two invocations: `bash scripts/cleanup.sh --list` (read-only; prints an inventory and its SHA-256) then `bash scripts/cleanup.sh --confirm <SHA-256>`. `--confirm` refuses unless a fresh inventory matches, evidence was archived after the latest record, no EMR cluster is active and the destroy-safety settings are confirmed. `--help` REPLAYED; FROZEN (ran in window 2, result CLEANED). Rehearsal in a safe environment: `scripts/tests/test-scripts.sh` exercises dry runs of `smoke-test.sh` and `cleanup.sh` against stubs (run inside `scripts/check.sh`; not run separately in Phase 17).

## Resource inventory and cleanup

- Cleanup date: 2026-11-29 (end of AWS window 2, 20:36 CST). Window 1 teardown: 2026-11-26 about 02:40 CST, finished partly by hand (`docs/agent-runs/phase-14/human-gate.md`).
- After window 2 the human verified that no buckets, Neptune clusters, ECS clusters, load balancers, VPCs, network interfaces, Elastic IPs, log groups, ECR repositories, SSM parameters or active EMR clusters remained, and deleted the bootstrap access key (the AWS identity check now fails with `InvalidClientTokenId`). Cleanup inventory SHA-256 recorded in the gate begins `b0e2b0ff`.
- Retained state: the committed evidence manifests, the human's verified local copies under `~/scholarchain-evidence/`, local run directories under `target/` (not committed), and old ECS task-definition revisions that AWS keeps inactive. The full-resource inventory file `target/cleanup/<env>-<stamp>.inventory.txt` is a build output and is not committed.

## Known limitations

1. **Final report placement.** The final report is `docs/report.md` (canonical) with an identical copy at `reports/final-report.md`. The Write tool refused the report file in Phase 17 Step 1, so the orchestrator placed the text under the repair-02 exception (`docs/agent-runs/phase-17/repair-02.md`). Relative links in `reports/final-report.md` resolve only from `docs/`.
2. S3 Vectors was not used in AWS (in-process substitute over at most 10,000 of 313,813 vectors). The only recorded denial is an `AccessDeniedException` in `us-east-1`, a Region denied for every service in this account; no `us-east-2` S3 Vectors call is recorded (`docs/service-limits.md`); the S3 Vectors adapter was tested against fakes only. The optional OpenSearch tier was not implemented.
3. The AWS Emulator suite (41 tests) is blocked on authentication (39 failed); the emulator bonus was not pursued.
4. EMR ran 1 primary + 1 core node (a single core node); the 10,000-work slice is 99.5 percent `incollection` and the 50,000-work slice 3 articles and 472 inproceedings.
5. Entity resolution on the test split: precision 1.000, decided recall 0.488, 27 of 100 pairs unresolved; LLM adjudication evaluated, not applied; thresholds provisional (`docs/evaluation.md`, group 1).
6. Retrieval and answer results are single runs on 36 benchmark questions; vector-only is 10 questions and fused 2; no repetition (`docs/evaluation.md`, groups 3 and 4).
7. Elasticity reached 3 of 4 target tasks; failure recovery had 16 non-2xx responses in the first 63 s (`docs/evaluation.md`, group 5).
8. Group 7 (reproducibility) raw data and table were collected by the human (evaluation/raw/group-7/, evaluation/results/phase-16/group-7-reproducibility.csv); fresh-clone verification is a human step, DONE on 2026-11-30, PASS (docs/agent-runs/phase-17/fresh-clone-check.txt). AWS cost for window 2 is an estimate. Window-1 EMR cluster JSON and local performance timings were not collected.
9. 27 advisory shellcheck findings in `.claude/hooks/*.sh` (constitutional files; fixable only by a ratified amendment). Hooks are a heuristic floor, not a sandbox (`docs/agents.md`, section 6).
10. The deployed application, Neptune data, DynamoDB items and window-2 service ledgers no longer exist.
10a. **OPEN MAJOR DEFECT P11-F3** (found in Phase 11, still open, owner `service-engineer`, fix deferred by ruling R7). A retry with the same `Idempotency-Key` after a post-workflow failure (for example the 504 from an answer-write timeout) reruns the workflow under the same query ID, whose audit record already exists, so it returns 502 `DOWNSTREAM_FAILURE` on every retry until the key expires. Clients cannot recover by idempotent retry for that failure class. It was not fixed because Phase 11 deferred it and no later phase applied it. It is an expected failure (`.fail`) at `tests/adversarial/scholarchain/tests/runtime/SyncStoreTimeoutSuite.scala:106`, so the "0 failed" test totals include it as passing. Evidence: `docs/agent-runs/phase-11/agent-report.md` (finding P11-F3), `docs/agent-runs/phase-15/review-report.md` (line 173), `docs/threat-model.md`.
11. No release manifest exists under `releases/` (the Phase 17 course work order asks for one; it belongs to `deploy-engineer`). The commit SHA, plan SHA-256 and image digests are in the evidence summaries.
12. Known minors from the gates are listed in [docs/evaluation.md](docs/evaluation.md) and the Phase 14 and Phase 16 gates and reviews.

## Deliverable index

Every path below was checked to exist in Phase 17 except where marked PENDING or HUMAN.

| ID | Deliverable | Exact path or paths |
|---|---|---|
| D01 | Private Git repository | the repository root; history `git log`; tags: none created by the agents (HUMAN: URL, tag and commit SHA in `docs/agent-runs/phase-17/submission-links.md`) |
| D02 | Agentic constitution | `CLAUDE.md`; `docs/agents.md`; `.claude/agents/*.md` (18 files); `.claude/settings.json`; `.claude/hooks/` (`guard-dangerous.sh`, `protect-constitution.sh`, `format-scala.sh`, `verify-tests-ran.sh`, `validate-agent-files.sh`, `test-hooks.sh`); `.claude/commands/` (`deploy.md`, `experiment.md`, `incident.md`, `rollback.md`, `run-pipeline.md`); `.mcp.json`; tool versions in "Version record" above; invocation in "Agent catalog" and "Reproducing the agentic workflow" above |
| D03 | Agent run evidence | `docs/agent-runs/phase-00/` to `docs/agent-runs/phase-17/` (`prompt.md`, `agent-report.md`, `review-report.md`, `test-report.md`, `human-gate.md`, `repair-NN.md`, `commit.txt`); format `docs/agent-runs/README.md`; conventions `docs/agent-runs/report-conventions.md`. Phase 16 and 17 have no gate or `commit.txt` yet (HUMAN) |
| D04 | Deterministic build | `build.sbt`; `project/` (`build.properties`, `plugins.sbt`, `Dependencies.scala`, `Versions.scala`); `.scalafmt.conf`; `sbt check` |
| D05 | Dataset package | `datasets/dataset-manifest.yaml`; `datasets/schemas/`; `datasets/samples/`; `datasets/LICENSES.md`; `datasets/scripts/` |
| D06 | Hadoop package | `modules/hadoop/` ([README](modules/hadoop/README.md), `JOBS.md`); tests under `modules/hadoop/src/test` |
| D07 | Entity-resolution package | `modules/entity-resolution/`; `modules/entity-resolution-llm/`; `prompts/entity-resolution/adjudicate-v1.md`; `evaluation/entity-resolution/` (reports, metrics, summaries; `gold-labels.csv` is human-owned) |
| D08 | Spark package | `modules/spark/` ([README](modules/spark/README.md)); bounded run results in [docs/evaluation.md](docs/evaluation.md) groups 2 and 5 |
| D09 | Storage package | `modules/storage/` ([README](modules/storage/README.md)); OpenSearch adapter: not implemented |
| D10 | Runtime collaboration-analysis package | `modules/rag/`; `prompts/runtime/`; `prompts/schemas/`; benchmark `modules/rag/src/test/resources/benchmark/benchmark-v1.json` |
| D11 | Microservices package | `modules/services/`; `docker/services/Dockerfile`; [docs/api-reference.md](docs/api-reference.md); `tests/adversarial/` |
| D12 | Terraform package | `infra/terraform/` ([README](infra/terraform/README.md)); `docs/agent-runs/phase-12/plan-human.txt`; security scan summary in the Terraform README ("checkov results") |
| D13 | Reproducibility automation | `scripts/` (`check.sh`, `package.sh`, `plan.sh`, `deploy.sh`, `load-graph.sh`, `smoke-test.sh`, `run-bounded-pipeline.sh`, `run-experiment.sh`, `archive-evidence.sh`, `cleanup.sh`, `rollback.sh`, `emr-smoke-run.sh`, `lib/`, `tests/`); no CI workflow was added |
| D14 | Deployment package | `releases/` (EMPTY: no release manifest was written; plan SHA-256, image digests and deploy records are in `evidence/20261130T021338Z/SUMMARY.txt` and `evidence/20261126T072326Z/SUMMARY.txt`); smoke evidence `evaluation/raw/group-4/window2/d01-results.tsv`; rollback: never executed |
| D15 | Experiment package | `experiments/`; `load-tests/`; `evaluation/raw/group-5/` (raw); `evaluation/results/phase-16/group-5-*.csv` and `group-5-emr-*/` (derived) |
| D16 | Evaluation package | [docs/evaluation.md](docs/evaluation.md); `evaluation/raw/`; `evaluation/results/phase-16/`; `evaluation/entity-resolution/results/`; `experiments/phase16-evaluation-v1.json`; `experiments/phase16-benchmark-live-v1.json` |
| D17 | Documentation package | this README; [docs/architecture.md](docs/architecture.md); [docs/data-lineage.md](docs/data-lineage.md); [docs/threat-model.md](docs/threat-model.md); [docs/service-limits.md](docs/service-limits.md); [docs/runbook.md](docs/runbook.md); [docs/evaluation.md](docs/evaluation.md); [docs/api-reference.md](docs/api-reference.md); [docs/testing-matrix.md](docs/testing-matrix.md); [docs/demo-script.md](docs/demo-script.md); [docs/autograder-response.md](docs/autograder-response.md) |
| D18 | Final report | `docs/report.md` (canonical) and `reports/final-report.md` (identical copy; links resolve from `docs/`; see "Known limitations", item 1); link via `docs/agent-runs/phase-17/submission-links.md` (HUMAN) |
| D19 | Demonstration video | URL in `docs/agent-runs/phase-17/submission-links.md` (HUMAN); script [docs/demo-script.md](docs/demo-script.md) |
| D20 | Cleanup evidence | "Resource inventory and cleanup" above; `docs/agent-runs/phase-14/human-gate.md` ("AWS window 2 record"); `evidence/20261130T021338Z/`; `bash scripts/cleanup.sh --help` |

Autograder: [docs/autograder-response.md](docs/autograder-response.md).

## Repository map

| Path | Content |
|---|---|
| `CLAUDE.md`, `docs/agents.md` | project memory and the ownership map (constitutional) |
| `.claude/` | agents, hooks, commands, settings |
| `docs/course-spec.md` | the requirements (human-owned) |
| `docs/agent-runs/phase-NN/` | work orders, reports, reviews, gates, repairs, accepted commits |
| `modules/*` | the eight application projects |
| `tests/` | the test-only sbt project (adversarial, contract, integration) |
| `config/` | versioned configuration and the placeholder file |
| `datasets/` | manifest, scripts, schemas, small samples |
| `prompts/` | entity-resolution and runtime prompts and schemas |
| `evaluation/`, `experiments/`, `load-tests/` | frozen raw results, derived tables, tools, experiment manifests and the load generator |
| `infra/terraform/`, `scripts/` | Terraform and the source-controlled automation scripts |
| `evidence/` | committed evidence manifests from `scripts/archive-evidence.sh` (bulk files are in S3 and a local copy) |
| `releases/`, `reports/` | `releases/` is empty (no release manifest was written); `reports/final-report.md` is the identical copy of `docs/report.md` |
| `docs/*.md` | architecture, data lineage, threat model, service limits, runbook, evaluation, API reference, testing matrix, demo script, autograder response |
