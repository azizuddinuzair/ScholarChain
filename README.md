# ScholarChain

Student: **Uzair Azizuddin**. Course project: a Scala 3, Hadoop, Spark, AWS, Graph-RAG system, built by a team of Claude Code subagents under human ratification.

Status of this README (Phase 10, step 7): it is a skeleton. Sections for infrastructure, deployment, experiments, the final report and cleanup are marked "added in Phase 12-17" and hold no results yet. Nothing in this file is a measured result unless it links to its evidence. Every command is marked REPLAYED (with the observed output summarised in the phase report) or NOT RUN (with the reason).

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

Internal module dependency rules are in [CLAUDE.md](CLAUDE.md) ("Module dependency boundaries"). All AWS infrastructure will be Terraform under `infra/terraform/` (Phase 12; not yet written). Every store and queue is reached through a port with a local adapter and an AWS adapter selected by configuration; the AWS adapters are tested against fakes only so far, and no AWS resource exists yet.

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
| `infra-engineer` | Terraform, operational scripts, `.github/` workflows; plans, never applies | `infra/**`, `scripts/**`, `.github/**` | Read, Grep, Glob, Write, Edit, Bash | Phase 12-13; Terraform and AWS CLI are not installed on the replay machine (see version record) | Use the infra-engineer agent to write the SQS queue module under infra/terraform/modules and run terraform fmt and validate. | `terraform fmt -check` and `terraform validate` (added in Phase 12); `bash -n scripts/<script>.sh` |
| `deploy-engineer` | Executes approved scripts only; records releases | `releases/**`, `evidence/**` (the latter only through `scripts/archive-evidence.sh`) | Read, Grep, Glob, Write (limited to `releases/**`), Bash | Phase 14; approved commit, clean tree, plan checksum, account, Region and cost bound in the work order | Use the deploy-engineer agent to run scripts/smoke-test.sh against the approved environment and record the release (human approval stated in the work order). | `scripts/smoke-test.sh` (added in Phase 13; not yet present) |
| `experiment-engineer` | Experiment manifests, collectors, load tests, immutable raw results | `experiments/**`, `load-tests/**`, `evaluation/**` (not `evaluation/entity-resolution/**`) | Read, Grep, Glob, Write, Edit, Bash | Phase 15-16; budget approved by the human | Use the experiment-engineer agent to write the manifest for the baseline run, without executing it. | manifest validation script (added in Phase 15); raw results checked by `sha256sum` against the manifest |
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
| Spark | 4.1.1 (pinned, cluster-provided) | `grep -n "spark" project/Versions.scala` | EMR `emr-spark-8.1.0` target |
| Hadoop | 3.4.2 (pinned, cluster-provided) | `grep -n "hadoop" project/Versions.scala` | EMR `emr-spark-8.1.0` target |
| Python | 3.14.4 | `python3 --version` | installed locally; no command in this README uses it |
| Terraform | not installed on this machine | `terraform version` | added in Phase 12; the version is recorded then |
| AWS CLI | not installed on this machine | `aws --version` | added in Phase 12; live calls need per-command human approval |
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
| `sbt dockerLocal` | local container image | NOT RUN (Docker files arrive in Phases 12-13) |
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
SCHOLARCHAIN_ENVIRONMENT=local SCHOLARCHAIN_LLM_MODEL_ID=claude-haiku-5-5 SCHOLARCHAIN_EMBEDDING_MODEL_ID=voyage-4 SCHOLARCHAIN_RAG_BUCKET=scholarchain-rag-uzair-2026 SCHOLARCHAIN_VECTOR_SUBSET_DIR=<repository root>/target/vector-subset/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/snapshot SCHOLARCHAIN_API_TOKEN=<throwaway value> \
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

## Instructor-approved deviations

Placeholders for the human to fill with the verbatim approval messages. Nothing below is approved yet.

| # | Deviation from `docs/course-spec.md` | Date | Instructor message (verbatim) |
|---|---|---|---|
| 1 | `<to be filled by the human>` | `<date>` | `<verbatim message>` |
| 2 | `<to be filled by the human>` | `<date>` | `<verbatim message>` |

Known deviations that may need approval, recorded as facts (not as approvals): LLM adjudication for entity resolution uses a local open model on a loopback endpoint (`docs/agents.md` decision 23); the local services need 1536 MB heap; AWS adapters are verified against fakes only until Phase 14.

## Added in Phase 12-17 (not yet written)

These sections hold no content and no results. They must be filled by their owners from replayed commands and frozen evidence.

- **Terraform and infrastructure (Phase 12).** Added in Phase 12-17. Planned: `infra/terraform/` layout, how to run `terraform fmt`, `validate` and `plan`, the plan checksum procedure. No Terraform exists yet.
- **Build, deployment and automation scripts (Phase 13-14).** Added in Phase 12-17. Planned: `scripts/plan.sh`, `deploy.sh`, `smoke-test.sh`, `rollback.sh`, `run-bounded-pipeline.sh`. Today `scripts/` holds only `emr-smoke-run.sh`; it was not replayed (it targets EMR).
- **Data pipeline and elasticity experiments (Phase 15).** Added in Phase 12-17. No experiment has been run and no number is reported.
- **Evaluation and final report (Phase 16-17).** Added in Phase 12-17. `reports/` is empty.
- **Cleanup (Phase 17).** Added in Phase 12-17. Cleanup runs only through `scripts/cleanup.sh` after explicit human invocation and a resource inventory.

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
| `evaluation/`, `experiments/`, `load-tests/` | evaluation and experiment data (later phases fill these) |
| `infra/`, `scripts/`, `releases/`, `evidence/`, `reports/` | later phases (see above) |
