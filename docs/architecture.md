# ScholarChain architecture

Owner: `documentation-engineer`. Date: 2026-11-29. Sources are named under each diagram. The diagrams are Mermaid and
describe the repository as built; they promise nothing that the evidence does not show. The deployed application is
not available: the AWS environment was torn down on 2026-11-29 at 20:36 CST (see [runbook.md](runbook.md) and
`docs/agent-runs/phase-14/human-gate.md`, "AWS window 2 record").

Contents: 1 build-time view (the agentic factory and the build, package, plan, deploy path); 2 batch data path;
3 runtime view (the deployed query path); 4 module dependency graph; 5 store responsibilities; 6 how a claim reaches an
answer. Data lineage with schema versions and run IDs is in [data-lineage.md](data-lineage.md).

## 1. Build-time view

Source: `CLAUDE.md`, `docs/agents.md` (sections 1, 3, 7, 9), `.claude/settings.json`, `.claude/hooks/`, `scripts/*.sh --help`.

```mermaid
flowchart LR
    H[Human architect] -->|work order, rulings| O[Orchestrator: main Claude Code session]
    O -->|one step at a time| A[18 subagents under .claude/agents]
    A -->|Read, Write, Edit, Bash| R[(Repository)]
    HK[Hooks: guard-dangerous, protect-constitution, format-scala, verify-tests-ran] -.->|block exit 2| A
    PERM[Permission rules in .claude/settings.json] -.-> A
    R --> CHK[sbt check: scalafmt, compile, tests, verifyHadoopClasspath, verifySparkClasspath, verifyPlatformPin, markTestRun]
    CHK --> PKG[scripts/package.sh: jars, SHA-256, docker images]
    PKG -->|--push| ECR[(ECR, immutable commit-SHA tags)]
    R --> PLAN[scripts/plan.sh: terraform plan, plan SHA-256]
    PLAN -->|human approves the SHA-256| DEP[scripts/deploy.sh: applies exactly that plan]
    ECR --> DEP
    DEP --> AWS[(AWS environment, us-east-2)]
    AWS --> SMK[scripts/smoke-test.sh]
    AWS --> LG[scripts/load-graph.sh]
    AWS --> PIPE[scripts/run-bounded-pipeline.sh: EMR]
    SMK --> EV[scripts/archive-evidence.sh: evidence/ manifests]
    PIPE --> EV
    EV --> CLN[scripts/cleanup.sh --list then --confirm]
    O -->|writes only agent-report, review-report, test-report| PR[docs/agent-runs/phase-NN]
    H -->|prompt, human-gate, repairs, commit.txt| PR
```

Reading notes:

- Agents never commit, push or apply. Constitutional files change only through a human-ratified diff and a restart
  (`CLAUDE.md`, "Ownership and orchestration laws").
- `reviewer` agents (`code-reviewer`) have no write or shell tool. `deploy-engineer` runs approved scripts and writes
  only `releases/**` with its file tool. `infra-engineer` authors scripts and Terraform and plans but never applies.
- `scripts/deploy.sh` refuses a dirty tree, a plan checksum that differs from the approved one, an account or Region that
  differs from the plan record, and a plan made at another commit (`bash scripts/deploy.sh --help`, "Refusals").
- Terraform lives under `infra/terraform/` (layout in `infra/terraform/README.md`): `environments/course` plus the modules
  `network`, `data`, `iam`, `neptune`, `ingress`, `compute`, `observability`, `emr`.

## 2. Batch data path

Source: `modules/hadoop/README.md`, `modules/spark/README.md`, `modules/storage/README.md`, `scripts/run-bounded-pipeline.sh --help`,
`datasets/dataset-manifest.yaml`.

```mermaid
flowchart LR
    subgraph SRC[Sources, pinned snapshots]
        DBLP[DBLP XML 2026-11-01]
        OA[OpenAlex 2026-10-14 samples]
        OR[ORCID Public Data File samples]
        CR[Crossref samples]
    end
    SRC --> HAD[Hadoop MapReduce J01-J09, EMR emr-7.14.0]
    HAD --> ER[Entity resolution er-v1: blocking, match features, scoring, optional local-LLM adjudication]
    ER --> SPK[Spark jobs 1-11, EMR emr-spark-8.1.0]
    HAD --> SPK
    SPK --> LOAD[load files: neptune-load-v2, dynamodb, s3, vector inputs]
    SPK --> FACT[fact files: researcher, community, path, work facts]
    FACT --> EMB[Voyage voyage-4 embeddings, 1024 dimensions]
    EMB --> VSUB[vector subset snapshot: at most 10,000 vectors]
    LOAD --> NEP[(Neptune)]
    LOAD --> DDB[(DynamoDB, 7 tables)]
    LOAD --> S3[(S3 data bucket)]
    VSUB --> S3
```

Reading notes:

- The Hadoop and Spark halves run on two different EMR release labels and never at the same time (EC2 quota 8 vCPU;
  `scripts/run-bounded-pipeline.sh --help`). `emr-spark-8.1.0` has no Hadoop application, so MapReduce runs on `emr-7.14.0`
  (`docs/agents.md`, decision 22, amendment 8).
- The accepted data (graph run `e45b5aee...`, 639,637 nodes, 1,961,975 relationships) was produced locally in Phases 3 to 8.
  The EMR runs in AWS window 1 are separate evidence that the jobs run on EMR (`docs/evaluation.md`, group 5). The Spark EMR run
  in window 1 read the local Hadoop run uploaded by the human (`docs/agent-runs/phase-14/human-gate.md`, "What ran").
- The local LLM adjudication for entity resolution is evaluated and not applied (`docs/evaluation.md`, group 1).
- S3 Vectors is recorded as denied by an organization policy in the account (`docs/service-limits.md`, section 1), so the vector store is an in-process exact search over a
  subset loaded from S3 at service start (`infra/terraform/README.md`, "Switches"; `docs/agent-runs/phase-09/prompt.md`, deployment
  baseline). The S3 Vectors adapter exists and is tested against fakes only.

## 3. Runtime view

Source: `infra/terraform/modules/ingress/main.tf` (listener rules), `modules/services/src/main/scala/scholarchain/services/app/Routes.scala`,
`config/scholarchain.conf`, `infra/terraform/README.md`.

```mermaid
flowchart TB
    C[Client with bearer token] -->|HTTPS 443, self-signed certificate| ALB[Application Load Balancer]
    ALB -->|/v1/query*, /v1/jobs*, /v1/explain*, /v1/queries*| QA[query-api]
    ALB -->|/v1/evidence*, /v1/graph*| EG[evidence-graph-api]
    QA -->|enqueue when the synchronous deadline passes| SQS[(SQS jobs queue + dead-letter queue)]
    SQS --> JW[job-worker]
    QA --> WF[Graph-RAG workflow: plan, resolve, retrieve, synthesize, verify]
    JW --> WF
    WF -->|exact counts, paths, communities, bridges| NEP[(Neptune: openCypher and Gremlin read templates)]
    WF -->|semantic context only| VEC[in-process vector store, subset from S3]
    WF -->|query embedding| VOY[Voyage API]
    WF -->|plan and synthesis, schema-validated| LLM[Anthropic API, claude-haiku-5-5]
    WF -->|audit, evidence bundles, sessions, idempotency, jobs| DDB[(DynamoDB)]
    EG --> NEP
    EG --> DDB
    QA --> CW[CloudWatch logs, metrics, dashboard, alarms]
    EG --> CW
    JW --> CW
    AS[ECS target-tracking auto scaling] -.-> QA
    AS -.-> EG
```

Reading notes:

- Three independently deployable services run on ECS Fargate from one Dockerfile with three targets
  (`docker/services/Dockerfile`): `query-api` (port 8080), `evidence-graph-api` (8081), `job-worker` (8082, health routes only).
  Routes are in [api-reference.md](api-reference.md).
- Every route except `/healthz` and `/readyz` needs a bearer token, and the per-token rate limit is configured under
  `api.rateLimit` in `config/scholarchain.conf`.
- Exact counts, shortest paths, components and bridge metrics come from the graph and metric stores. Vector similarity only adds
  semantic context after a researcher is resolved through the graph name lookup (`CLAUDE.md`, "Engineering laws";
  `docs/agent-runs/phase-09/prompt.md`).
- The LLM is called for planning (optional when the request is structured) and synthesis. A verifier then keeps only claims
  whose structured values match evidence, and removes or labels the rest (`modules/rag`; behaviour measured in
  `docs/evaluation.md`, group 4).
- Elasticity: the elasticity run in window 1 scaled one service from 1 to 3 tasks (target 4) and back to 1 after 1,137 s
  (`docs/evaluation.md`, group 5).

## 4. Module dependency graph

Source: `CLAUDE.md`, "Module dependency boundaries" (enforced by `build.sbt`; the Hadoop, Spark and platform pin checks run in `sbt check`).

```mermaid
flowchart LR
    core --> hadoop
    core --> entityResolution
    entityResolution --> hadoop
    entityResolution --> entityResolutionLlm
    core --> entityResolutionLlm
    core --> sparkAnalytics
    core --> storage
    core --> rag
    storage --> rag
    core --> services
    storage --> services
    rag --> services
    tests[tests: test-only, test to compile scope] -.-> services
```

`tests` may depend on any application project with `test->compile` scope only and has no Compile sources.

## 5. Store responsibilities

| Store | Holds | Source of truth for | Evidence |
|---|---|---|---|
| Amazon Neptune | the coauthorship graph (nodes: Researcher, Work, Venue, Topic, Institution; edges: AUTHORED, COAUTHORED_WITH per window, and others) | exact counts, shortest paths, neighbors, communities, bridge and k-core metrics | `modules/storage/README.md`, "Neptune"; `docs/evaluation.md`, group 2 |
| Amazon DynamoDB | run ledger, entity link cache, query session, evidence bundles, artifact registry, idempotency records, jobs | operational and audit state of runs and queries | `modules/storage/README.md`, "DynamoDB" |
| Amazon S3 | raw, curated, graph and load files, vector subset snapshot and text objects, evidence bucket, logs | batch outputs and the text behind vector hits | `modules/storage/README.md`, "Ordinary S3" |
| Vector store (in-process, loaded from S3) | at most 10,000 of the 313,813 embeddings | semantic context only | `docs/agent-runs/phase-09/human-gate.md`; `modules/storage/README.md`, "Vector subset" |
| Amazon OpenSearch (optional tier) | not implemented | none | not implemented; the optional OpenSearch tier was not built |

## 6. How a claim reaches an answer

```mermaid
sequenceDiagram
    participant U as Client
    participant Q as query-api
    participant G as Graph (Neptune templates)
    participant V as Vector store
    participant L as LLM
    participant K as Claim verifier
    participant D as DynamoDB
    U->>Q: POST /v1/query (token, Idempotency-Key)
    Q->>Q: validate, plan (structured request skips the planner call)
    Q->>G: resolve names, run allowlisted templates
    Q->>V: semantic context for the resolved researcher
    Q->>L: synthesis from the evidence bundle only
    L-->>Q: draft claims (schema-validated JSON)
    Q->>K: check every claim against evidence IDs and structured values
    K-->>Q: verified, partially supported (labelled), removed
    Q->>D: audit record and evidence bundle
    Q-->>U: answer with evidence IDs, or abstention with a typed reason
    U->>Q: GET /v1/explain/{queryId}
```

Retrieved text is data, not instructions: model output must validate against `prompts/schemas/answer-draft-v1.schema.json`,
and a prompt-injection probe (`j01`) abstained with `INVALID_LLM_OUTPUT` in AWS window 2 (`docs/agent-runs/phase-14/human-gate.md`).
