# Phase 17: agent report

Work order: docs/agent-runs/phase-17/prompt.md. Orchestrator: main session, 2026-11-29.

## Orchestrator notes

- Step 1 went to documentation-engineer with the full Phase 17 work order pasted. The prompt also carried the procedure, safety and report-rule sections of docs/agent-runs/phase-16/prompt.md that the work order refers to.
- **BLOCKED-ON human (final report file).** Step 1 returned BLOCKED-ON because Claude Code's Write tool refused `docs/report.md` for a subagent with "Subagents should return findings as text, not write report files." That refusal is a harness behaviour, not a project hook or permission rule.
  - The orchestrator did not write `docs/report.md` or `reports/final-report.md` itself. Both paths belong to documentation-engineer, and the orchestrator never performs a specialist's work or writes another owner's artifact (CLAUDE.md, ownership and orchestration laws).
  - The full 25-section report text is kept below, verbatim, inside the Step 1 report, so the human can place it.
  - As the procedure allows, the orchestrator recorded the block and went on to Step 2.
- **Text restored from escaping.** The harness escaped the angle brackets `<` and `>` in the subagent output as HTML entities. Three placeholders are restored below as plain angle brackets: `<SHA-256>`, `<name>` and `<to be pasted by the human>`.

## Step 1: documentation-engineer (final report, verbatim)

Step 1 is not fully done. Every required document exists except the final report. The Write tool refused to create `docs/report.md`, so neither it nor `reports/final-report.md` exists. I did not retry under another name or path, because that would be working around the refusal. The full report text is below for the orchestrator or the human to place at both paths.

# docs/report.md content (to place verbatim at `docs/report.md` and `reports/final-report.md`)

~~~markdown
# ScholarChain final report

Student: Uzair Azizuddin (uaziz2@uic.edu). Course: CS441. Date of this document: 2026-11-29. Written by `documentation-engineer` from the repository, the frozen
evaluation files and the phase gates. Results are copied from [evaluation.md](evaluation.md) and its raw files and are not recomputed. "Measured" statements cite a file;
"interpretation" statements are marked. Where an optional component was not built, the text says so. The deployed application is not available: the AWS environment was
torn down on 2026-11-29 at 20:36 CST.

## 1. Problem and motivation

Collaboration questions about researchers, such as who has the broadest set of coauthors, how two people are connected, and who links otherwise separate groups, look like
database lookups but are not. Names are ambiguous, the same person appears under several identifiers, a count depends on a time window, and a fluent answer from a language
model can sound right without being supported. ScholarChain is built around one rule: every statement an answer makes must be traceable to a source record, a canonical identifier,
a graph edge or path, a computed metric, or a match confidence, with the prompt and model versions that produced the wording. Counts, shortest paths and components come from graph
and metric stores, never from vector similarity (`CLAUDE.md`, "Engineering laws"). The model writes the explanation; code decides what is true.

A second motivation is process. The course asks that the software be produced through a controlled agentic workflow, so that ownership, evidence, repair and approval are visible.
Sections 4 to 6 and 19 describe that workflow and what it measured about itself.

## 2. The three research questions and required metrics

The central question (`docs/course-spec.md`, "Required final capability") is which researchers have the largest and most diverse coauthor sets, how strongly researchers are
connected, and which of them bridge otherwise separate communities. It splits into three questions: (1) breadth and team size, (2) connectivity through coauthors, and (3) bridges between
communities.

Per researcher the system computes publication count P, distinct coauthors C, total coauthor occurrences T, average coauthors per publication A, maximum team size M and weighted
degree W, and keeps them separate rather than collapsing them into one score. Per coauthor pair it keeps the joint publication count, first and last collaboration year and
representative works (`coauthor-edge-v3`). For connectivity it computes the component ID and size and shortest coauthorship paths (bounded breadth-first search from selected
sources). For communities and bridges it uses weighted label propagation, a participation-coefficient bridge score with cross-community degree, and k-core coreness. All metrics are
per window (all-years and several year ranges). Betweenness centrality is not computed in the Spark job; the bridge score is explicitly not path-based and is reported with its limitations
(`modules/spark/README.md`, "Job 7: bridges per window").

## 3. Dataset selection and licenses

DBLP is the backbone, and three enrichment datasets resolve identity and add context. Each is pinned to a snapshot and has a license record (`datasets/dataset-manifest.yaml`, `datasets/LICENSES.md`,
fetched 2026-11-13).

| Dataset | Used for | Snapshot | License as recorded |
|---|---|---|---|
| DBLP XML | publications, authors, venues, DBLP keys | release 2026-11-01 | CC0 1.0; ODC-BY 1.0 as a secondary license |
| OpenAlex | works, authorships, ORCID and DOI links, topics, institutions | snapshot 2026-10-14 (API samples are newer) | CC0 1.0 (the REST API terms were not separately fetched and are marked UNVERIFIED) |
| ORCID Public Data File | researcher identifiers | 2026 file, snapshot date 2026-10-13 | CC0 1.0 with community norms (attribution, no false data, no spam) |
| Crossref | DOIs, metadata | REST API samples retrieved 2026-11-13 | metadata are facts not subject to copyright; Crossref-generated data CC0; abstracts excluded |

Why these four: DBLP alone has author names but weak identifiers; ORCID and OpenAlex supply stable IDs that let entity resolution separate people who share a name; Crossref adds DOI-keyed
metadata. Personal data is minimised in the committed samples (ORCID extracts keep only listed fields; OpenAlex author samples are field-minimised; abstracts removed). Bounded slices of 10,000
and 50,000 works were made for the EMR runs; the 10,000 slice is 99.5 percent `incollection` and the 50,000 slice has 3 articles and 472 inproceedings, because the first records in file
order are encyclopedia entries. The human accepted this and it is a limitation (`docs/agent-runs/phase-14/human-gate.md`, pre-flight step 0). The demo graph in Neptune comes from the Phase 7 load files, not from these slices.

## 4. Agentic software factory architecture

A main Claude Code session is the orchestrator. It pastes a human work order into each subagent prompt, runs the steps one after another, reads the report of each agent and routes
`BLOCKED-ON` findings to the owner; subagents never call one another (`docs/agents.md`, section 1). Eighteen subagents under `.claude/agents/` each own disjoint paths and have an explicit tool fence.
Every agent ends with the same 14-field report (`STATUS` to `NEXT GATE`). Work is arranged in 18 phases (0 to 17): seed agent, control plane, build skeleton, contracts and dataset manifest, Hadoop,
entity resolution, Spark, storage, embeddings, runtime agents, services, adversarial tests, Terraform, automation, deployment, experiments, evaluation, documentation
(`docs/agents.md`, section 7). From mid-November (human decision of 2026-11-16, because of the deadline) phases ran in a LIGHTWEIGHT mode: one review round, plain tests, `test-engineer` deferred to Phase 11, recorded in the gates.

Deterministic gates sit around the agents: four hooks (`guard-dangerous.sh`, `protect-constitution.sh`, `format-scala.sh`, `verify-tests-ran.sh`), permission rules in `.claude/settings.json`, and the repository's
definition of done, `sbt check` (format check, compile, tests, `verifyHadoopClasspath`, `verifySparkClasspath`, `verifyPlatformPin`, `markTestRun`). The hook suite has 392 cases and passed 392 of 392 in Phase 17.
Why this design: a model that is asked to follow rules in prose will sometimes not follow them, so the rules that matter (who may write what, which commands never run, tests before stopping) are enforced by code
the model cannot edit. The accepted weakness is that hooks match command text, so indirection can bypass them, and a crashing hook fails open (`docs/agents.md`, section 6). Diagrams: [architecture.md](architecture.md), section 1.

## 5. Authority and ownership design

One artifact class has exactly one owning agent, and the path-to-owner map is `docs/agents.md`, section 3. Nested paths follow a most-specific-row rule (amendment 7). Constitutional files (`CLAUDE.md`,
`docs/agents.md`, `.claude/**`) change only through a human-ratified diff and a session restart, prepared by `factory-engineer`. Reviewers have no write or shell tool, so a reviewer cannot repair what it reports.
Infrastructure authors plan but never apply, and deployment operators run approved scripts but never author them. No agent approves its own work. `test-engineer` writes only under `tests/`.
Module boundaries are part of the constitution: `core` depends on nothing; `hadoop` and `entityResolutionLlm` depend on `entityResolution` (two ratified batch-to-batch edges); runtime projects never depend on batch projects;
`sbt check` enforces classpath rules so that no LLM or AWS SDK client reaches the Hadoop or Spark jar.

Two special rules show the intent. The gold-label rule keeps human entity-resolution labels out of all production code: only test code reads them, thresholds are chosen on a dev split and the test split is used once, and
amendment 6 added a separate module, `entityResolutionLlm`, so that LLM clients can never reach the Hadoop classpath. The guard rule says that if a hook blocks a command, the agent must not achieve the same purpose another way;
it returns `BLOCKED-ON human`. Phase 16 recorded one apparent breach of that rule (section 21).

## 6. Human gates and repair loops

Every phase has a human gate (`docs/agent-runs/phase-NN/human-gate.md`) that states what was reviewed, accepted or rejected, manual changes, remaining risk and the accepted commit, and repair records (`repair-NN.md`) when a review
asked for changes. Measured from the phase records by `experiments/tools/factory.py` (`docs/evaluation.md`, group 6; text rules, noisy): 38 repair files, 47 review verdicts (30 APPROVE, 17 REQUEST_CHANGES), 9 of 15 phases approved in the first
review round, 44 BLOCKED-ON events (at least 17 to the human; the collector's 15 is a lower bound), and reviewer findings of 4 critical, 34 major and 108 minor. Repair iterations per phase range widely (for example phase 1: 6, phase 4: 4, phase 5: 5, phase 9: 5, phase 14: 6).

The four kinds of authorship the course asks to distinguish, as far as the records allow:

- Agent-generated and accepted without code change: phases whose gate records no repair and no manual edit (for example the Phase 12 gate records "No human edits to agent-owned files").
- Agent-generated and repaired by another agent: the usual path. A reviewer returned REQUEST_CHANGES and the owning agent repaired (for example Phase 9 repairs 01 to 05; Phase 14 retrieval repair, audit fix, runtime-directory fix).
- Agent-generated and manually edited: disclosed in the gates, for example `chmod +x` on `scripts/*.sh` (Phase 13), and the human recording two agent reports verbatim from the orchestrator's scratchpad because the hook correctly blocked the agent's writes to non-standard names (Phase 14 retrieval repair).
- Human-authored: work orders, the 200 gold labels, all rulings and amendments, `course.tfvars`, the AWS window operations (clock fixes, MTU, `ecs stop-task`, access-key deletion), and the cost records.

A complete per-file classification of every file into these four classes was not produced. The gates are the record.

## 7. Hadoop pipeline

Why Hadoop MapReduce: the first stage is a large parse, normalize, block and join job over an XML dump where each mapper sees a record and each reducer sees a key, which is the shape MapReduce is for, and the course requires it. Nine jobs, J01 to J09 (`modules/hadoop/JOBS.md`): DBLP extraction, source normalization,
exact-identifier index and join, blocking keys, candidate join, publication teams, coauthor pair expansion and graph candidate export. A paper with n authors induces n(n-1)/2 pairs, so J08 expands every team in full, streams values through a secondary sort and keeps constant state, with chunking for very large teams and counters for
oversize teams, chunked teams, pair blocks and emitted pairs (`modules/hadoop/README.md`, "Counters to watch"). Blocking functions come from the pure `entityResolution` project, so the jobs never reimplement them.

Two entry points run the same chain: a local bounded pipeline through Hadoop's local runner (used for the accepted data) and a cluster `PipelineDriver` run on EMR. The Scala 3 job jar bundles its Scala libraries and is loaded first (`HADOOP_USER_CLASSPATH_FIRST`) on `emr-7.14.0` (Hadoop 3.4.2) because `emr-spark-8.1.0` has no Hadoop application (amendment 8).

Measured on EMR in window 1 (1 primary + 1 core `m5.xlarge`; `evaluation/results/phase-16/group-5-emr-crosscheck.csv`): the 10,000-work Hadoop step completed in 884.2 s (cluster lifetime 1,221.8 s) and the 50,000-work step in 1,070.2 s (1,405.3 s). Interpretation: five times the works took 1.21 times the step time, which suggests fixed
costs dominate at these sizes; one run per size, so not a scaling law. The V2 autograder judged 10 of 12 Hadoop items met and 2 partial (`docs/autograder-response.md`).

## 8. Entity-resolution method and evaluation

Method (`modules/entity-resolution/`): deterministic exact identifier matches (ORCID, DOI, DBLP record), deterministic bibliographic matches, a probabilistic score over match features with a versioned policy (`er-v1`, rules `er-rules-2`), conflict detection that never merges on a conflicting identifier, and optional bounded
adjudication by a local open model served by Ollama (`qwen2.5:3b`, temperature 0, loopback endpoint only) that may only accept, reject or abstain on a pair it was given, with a strict JSON schema and a cache. Why a local model: no cost, no data leaves the machine, and the rule that LLM output cannot change data. The accepted run has 4,988,001 decisions and 0 LLM calls; LLM adjudication was evaluated and not applied.

Measured on the human-labelled gold set (200 pairs, split by a stable hash into dev and test halves; test used once on 2026-11-16 and re-derived offline in Phase 16 with identical metrics; `docs/evaluation.md`, group 1): on the 100-pair test split after the LLM step, 20 true positives, 0 false positives, 21 false negatives and 20 true negatives, precision 1.000, decided recall 0.488, end-to-end recall 0.444, coverage 0.813, 27 of 100 pairs unresolved. Before the LLM step precision was 1.000, decided recall 0.625 and coverage 0.693. The LLM step raised coverage and lowered decided recall because it rejected 16 labelled matches, so its REJECT decisions are not applied.
Over all 4,988,001 candidate pairs of the bounded run, 861,094 (0.1726) are UNRESOLVED. Threats: one annotator, 41 of 200 labels UNSURE, a stratified sample, thresholds provisional and never tuned (no tuning record), LLM quality on work pairs unmeasured, and some conflict errors may be label errors.

## 9. Spark coauthorship graph, metrics, paths, communities, bridges and temporal analytics

Why Spark: the graph has 639,637 nodes and 1,961,975 relationships in the accepted run, and per-window joins and iterative algorithms (label propagation, k-core by neighbour h-index) are the shape of work Spark does well without collecting data on one machine. Eleven jobs (`modules/spark/README.md`): identity and authorship from the ER decisions, coauthor graph per window, breadth and team size, connected components, bounded
shortest paths and a distance estimate, communities by weighted label propagation, bridges by participation coefficient and cross-community degree, coreness, temporal trends and per-researcher deltas, semantic-context facts, and export (plus load-file, fact-file and pair cross-check stages). Every action that returns rows to the driver is listed with its bound ("Driver collects", 39 call sites); graph tables are never collected.

Measured (`docs/evaluation.md`, group 2): 19 of 19 load files match their manifest; 0 duplicate node or relationship IDs; 0 missing endpoints; every one of 1,111,186 coauthor edges is backed by a shared work in its window; the coauthor counts and weighted degrees of all 352,293 metric rows equal the edge-derived values; known-graph Spark suites pass (0 failed). Three findings are reported but not judged: 41 duplicate AUTHORED pairs, 11,695 of 123,460 works without an AUTHORED edge, and 8,150 researchers without a coauthor edge. The Spark job completed on EMR in 1,300.4 s after one failed attempt (54.4 s) in window 1; its input was the local Hadoop run, uploaded by the human (disclosed). Limits: no betweenness; label propagation depends on tie-breaks and may not converge; the 20-edge provenance sample was first scored 0 of 20 under a wrong rule and 20 of 20 under the corrected rule, both kept.

## 10. Storage architecture

Each store has one job. Amazon Neptune holds the graph and answers exact graph questions through an allowlist of nine read templates (T1 to T9; shortest path uses Gremlin because openCypher in Neptune has no shortest-path function). Amazon DynamoDB holds operational state: run ledger, entity link cache (identity uncertainty of 28,765 mentions), query session, evidence bundles (write once), artifact registry, idempotency records and jobs, with TTLs where state is transient.
Amazon S3 holds raw, curated, graph and load files, vector subset snapshots and texts, evidence archives and logs. Why not one database: Neptune is good at traversals and bad at being a run ledger; DynamoDB gives conditional writes for idempotency and audit; S3 is the cheap durable layer between batch and load. Every store and queue is reached through a port with a local adapter (file or in-memory) and an AWS adapter selected by configuration, which let all runtime work be tested without AWS (`modules/storage/README.md`).
Load files use `neptune-load-v2` (openCypher scalar headers only, after the `String[]` rejection in window 1). The window-2 bulk load finished with LOAD_COMPLETED and 0 errors (nodes in 1,169 s, edges in 1,299 s; `evaluation/results/phase-16/group-5-neptune-load.csv`). Window 1's loads needed three repairs (memory, headers, security group); three loader runs were cancelled or failed, and one record has no status, before the successful load that started at 05:39:38Z.

## 11. S3 Vectors and optional OpenSearch design

Design: embeddings (Voyage `voyage-4`, 1,024 dimensions, 313,813 vectors in the local run) give semantic context for a researcher who has already been resolved through the graph name lookup. Names never resolve through vectors, because Phase 8 found hex IDs in about 30 percent of researcher text and name queries won by margins of only 0.017 to 0.08.
An S3 Vectors adapter with metadata and limit checks (`s3-vectors-metadata-v1`, v2) was built and tested against fakes only. **S3 Vectors was not used in AWS**: the Terraform README records it as denied by an organization policy, and the deployment used `vector_backend = inprocess`, an exact search over a subset of at most 10,000 of the 313,813 vectors, loaded from S3 at service start. The deviation is described as
instructor-approved in the phase-9 and phase-14 work orders (decision of 2026-11-19); the instructor's message is not in the repository, and the README leaves the verbatim text to the human. **The optional OpenSearch tier was not implemented.** Measured quality: the vector-only path returned the labelled researcher at rank 1 for 10 of 10 single-label known-answer queries (Phase 9 run; 2 further questions not evaluable), which checks that the index works rather than measuring retrieval on hard questions; the two fused topic questions scored 0 of the relevant authors in the top 5 (`docs/evaluation.md`, group 3).

## 12. Runtime collaboration-analysis agents

A query passes through planning, name resolution, retrieval, fusion, synthesis and verification (`modules/rag`). A structured request skips the planner call; a natural-language question is planned by an LLM against a schema (`prompts/runtime/planner-v1.md`, `planner-v2.md`, `prompts/schemas/plan-proposal-v2.schema.json`). Resolution and every count, path, component or metric use the Neptune templates, so the model never computes graph facts. Semantic context comes from the vector subset. Synthesis (`prompts/runtime/synthesis-v1.md` to `synthesis-v4.md`, model `claude-haiku-5-5`) produces a draft that must validate against `prompts/schemas/answer-draft-v1.schema.json`; a verifier then checks every claim against the evidence bundle and either keeps it as verified, labels it `PARTIALLY_SUPPORTED`, or removes it, and the answer abstains with a typed reason when nothing can be supported (for example `AMBIGUOUS_NAME` with candidates).
Retrieved text is data, never instructions. Why an LLM at all: the user asks in prose and expects a readable explanation; why not more of it: determinism, cost and verifiability. Spend is capped per run and per hour (`docs/service-limits.md`). The Bedrock provider switch exists in configuration; it was not used in any recorded run.

## 13. Microservice architecture and API

Three independently deployable services share one Dockerfile with three targets: `query-api` (query, jobs, explain), `evidence-graph-api` (evidence and graph reads; the elasticity subject because its routes never call the LLM) and `job-worker` (consumes the SQS queue). They use only the JDK HTTP server and a JSON library, which keeps the images small and the dependency surface short. A synchronous request not finished by the deadline becomes an async job (HTTP 202), idempotency keys make retries safe, and errors use one typed model (`api-error-v1`: code, message, trace ID, retryable flag). Route reference and error table: [api-reference.md](api-reference.md).
Live behaviour in window 2: the d01 query returned 202 then an answer with 8 verified claims and an evidence ID that the evidence route returned with 200; a repeat returned the stored response and a conflicting repeat returned 409; a call without a token returned 401.

## 14. Terraform architecture

Everything in AWS is defined under `infra/terraform/` (modules `network`, `data`, `iam`, `neptune`, `ingress`, `compute`, `observability`, `emr`; one `course` environment). Region `us-east-2` (other Regions are denied by an organization policy), providers pinned (aws 6.73.0), local state because one human operates one bounded window from one workstation, default tags (course, project, environment, owner, cost center, expiration date, managed-by) on every taggable resource, AWS-managed encryption keys, a public ALB with a self-signed certificate and a /32 ingress allow rule, per-service least-privilege task roles, Fargate in public subnets with no NAT gateway (to avoid its cost), and a `cleanup_mode` that turns off deletion protection for the course environment only.
Verification: `terraform fmt -check` and `terraform validate` run inside `scripts/check.sh`; `checkov` reported 37 failed checks at Phase 12, each justified in `infra/terraform/README.md`, and only baseline findings remained after the timeout change. The plans actually applied are in the gate records (window 2: registries 6 add; full 174 add, 0 destroy; re-plan after the ACM failure 49 add; audit-fix plan 0 add, 3 change, 3 replace). Agents planned but never applied.

## 15. Build, deployment, experiment and reproduction automation

`sbt check` is the definition of done for code. Operations are source-controlled scripts under `scripts/`, each with `--help` and `--dry-run`: `check.sh` (local gate), `package.sh` (jars, checksums, images, push), `plan.sh` (plan and checksum), `deploy.sh` (applies exactly one human-approved plan; refuses dirty tree, checksum mismatch, wrong account or Region), `load-graph.sh`, `smoke-test.sh`, `run-bounded-pipeline.sh`, `run-experiment.sh`, `archive-evidence.sh`, `cleanup.sh` (two-step with an inventory hash) and `rollback.sh`. Why scripts and not agent shell commands: an approved script is reviewable, repeatable and can enforce refusals, while a model's ad hoc commands cannot be audited in advance.
Experiments are manifests under `experiments/` with collectors and a bounded load generator that never calls the LLM. Raw results are frozen and refused for overwrite; derived tables are rebuilt from raw files. The shellcheck result on `scripts/**` blocks and is clean on 17 scripts; the same check on `.claude/hooks/*.sh` reports 27 findings and is advisory by ruling because the hooks are constitutional. Operations: [runbook.md](runbook.md).

## 16. Security and threat model

Summary of [threat-model.md](threat-model.md). Controls: constitutional protection and tool fences for agents; hooks blocking destructive and secret-reading commands; bearer-token authentication, request size and rate limits, bounded pools, circuit breakers and spend caps in the services; least-privilege roles, encryption at rest and in transit and a /32 ingress rule in AWS; schema-validated model output, a claim verifier and an injection suite; evidence IDs, plan checksums, immutable image tags and SHA-256 evidence manifests for provenance.
Measured: 8 prompt-injection probes, 4 unsupported-claim cases and 5 secret-leak cases in the adversarial suite pass; live, the injection question abstained and the citation-bait question returned only identity and publication count. Open: no WAF, secrets in SSM SecureString rather than Secrets Manager (a difference from the course law, not a recorded deviation), hooks that fail open, and signatures absent from all provenance records.

## 17. Elasticity experiments

Window 1, `evidence-graph-api` under a stepped graph-read load (concurrency 2, 4, 8, 16, 16; 180 s each; no LLM call), `evaluation/raw/group-5/elasticity-v1/`. Measured: 4,386 requests, 4,383 2xx, 3 HTTP 429, 0 5xx; p95 latency 1,089.885, 1,631.221, 2,728.057, 4,489.874 and 4,409.540 ms across the steps; the service scaled from 1 to 3 tasks (the target was 4) and returned to 1 task 1,137.229 s after the load stopped; throughput was about 4.9 requests per second in the derived summary (the human gate records a plateau of about 5.4). The client and AWS clocks were aligned with a measured offset of 320 ms plus or minus 143 ms.
Failure recovery: with a steady trickle of load a task was stopped at 07:07:02Z; 351 requests followed, 16 were not 2xx (2 x 502 and 14 x 503), all within 63.125 s, the first 2xx after the last error came at 65.680 s, and the human recorded the replacement running 67 s after the stop. Interpretation: scale-out reached 3 of the 4 target tasks, so the target was not met; scale-in took about 19 minutes; clients saw 16 server errors in the first minute after the failure, a negative result that the human record does not mention. The CloudWatch dashboard definition and exports for window 2 are archived (`evidence/20261130T021338Z/`); window-1 metric exports were missing because the archive script failed, and were not re-collected. One run each; the 5 s task poll for failure recovery was not run.

## 18. Retrieval and answer evaluation

Measured (`docs/evaluation.md`, groups 3 and 4). Graph-only retrieval returned the labelled answer in the labelled order for 16 of 16 ranked lists (recall at K 1.0, MRR 1.0), 13 of 13 targets, 1 of 1 institution set and 6 of 6 abstentions. The labels come from the same load files as the data, so this shows the query paths are correct, not that the data is. Vector-only: 10 of 10 at rank 1. Fused topic questions: 0 of 2. Answers, three runs:

| Run | Questions | Claims verified / labelled / removed | Support rate | Shown identifiers and numbers correct | Contradictions | Abstention accuracy |
|---|---|---|---|---|---|---|
| Phase 9 live-5 | 36 | 95 / 5 / 18 | 0.805 | 152/152 and 183/183 | 0 of 100 | 35 of 36 |
| Window 2 (6 questions) | 6 | 13 / 1 / 2 | 0.8125 | 24/24 and 13/13 | 0 of 14 | 5 of 6 |
| Phase 16 run 4c (local) | 36 | 83 / 6 / 24 | 0.735 | 140/140 and 142/142 | 0 of 89 | 34 of 36 |

Interpretation: no shown claim contradicted the ground truth and every shown identifier and number was correct, but the check covers structured values, not wording; most removed claims have correct values (17 of 18, 2 of 2, 21 of 24), so the verifier is conservative; the fall from 0.805 to 0.735 is a difference between two single runs at different code revisions, not a measured trend. Window-2 per question: d01 8 verified claims; p01 3 verified, 1 removed; t01 one claim labelled partially supported (the unsupported-claim behaviour, live); x01 identity and publication count only; a01 abstained `AMBIGUOUS_NAME`; j01 abstained `INVALID_LLM_OUTPUT` and was scored a false abstention because it was sent as a plain question.

## 19. Agentic factory evaluation

Measured (`docs/evaluation.md`, group 6): first-pass completion by agent varies (`hadoop-engineer` 0 of 3 phases COMPLETE because all three ended BLOCKED-ON, `domain-engineer` 7 of 10, `build-engineer` 8 of 10, seven others at 100 percent of their reports); the review process found defects (4 critical, 34 major); 15 phases have a first review verdict, 9 APPROVE and 6 REQUEST_CHANGES. The autograder V3 factory judge scored 10 of 10 items met and V1 reported 36 pass, 4 fail, 9 warn on 2026-11-28 (`docs/autograder-response.md`).
Interpretation: a BLOCKED-ON is often correct behaviour under ownership rules, so first-pass counts are not a quality measure; the phrase-based counts of hook blocks (34), human rewrites (59) and incident mentions (161) include design discussion and are upper bounds of text mentions. Group 7 (reproducibility) has no raw data: the collection command was blocked by a hook and the human must run it, so reproducibility is argued from the phase records, not from a collected table.

## 20. Cost analysis

All AWS costs are quoted from human records, not measured by an agent; Billing charges can lag up to 24 hours.

| Provider | Item | Amount | Source and status |
|---|---|---|---|
| AWS | window 1 (2026-11-25 17:46 to 2026-11-26 02:40 CST) | about USD 3 | Billing console reading of 2026-11-28 ("November to date"), `docs/agent-runs/phase-14/human-gate.md` |
| AWS | window 2 (2026-11-29 16:05 to 20:36 CST) | about USD 3 | human estimate (Neptune `db.r6g.large` about 4 h, Fargate, ALB; the same estimate lists LLM about USD 0.10); not confirmed in Billing |
| Anthropic | Phase 9 live runs 3, 4 and 5 (ledgers) | USD 0.1156094 + 0.0858063 + 0.1018457 = 0.3032614 | recomputed from ledgers, equal to the human record (`evaluation/results/phase-16/group-5-llm-cost.csv`) |
| Anthropic | Billing console reading up to 2026-11-28 | USD 0.32 | excludes the Phase 16 4c run |
| Anthropic | Phase 10 local service smoke | USD 0.0081715 | ledger |
| Anthropic | Phase 16 4c run (32 calls) | USD 0.0955502 | ledger, cap USD 0.50 and 40 calls |
| Voyage AI | embeddings and query embeddings | USD 0 | free allowance, human record; 18 tokens in the 4c run |
| Local compute | Ollama adjudication, local Hadoop and Spark runs, tests | USD 0 | human's own machine |

Interpretation, not a billing figure: the sum of the quoted values is about USD 6.4 of the USD 25 course budget (3 + 3 + 0.32 + 0.0955502). The Terraform README's own pre-window estimate was about USD 8.92 for one 24-hour window (assumed list prices, `infra/terraform/README.md`, "Window cost estimate"); the real windows were shorter. A spend limit was raised to USD 400 after a forecast-based stop and lowered to USD 100 (the lowest AWS allowed). Window-2 service ledgers were deleted at cleanup, so window-2 LLM spend is an estimate only. Nothing billable was running after cleanup.

## 21. Failures and incident analysis

Failures (measured or recorded):

- **Window 1, empty evidence.** No evidence-backed answer was produced in AWS: the benchmark queries abstained `EMPTY_EVIDENCE` after planning and resolution, d01 and p01 went async and t01 and x01 returned 502. The retrieval repair found that failures were failed or slow downstream calls whose error text was discarded at every layer, and added typed graph errors, a graph probe route, typed stage failure reasons and removal of bare 502s. Window 1 had uploaded only the vector snapshot with `aws s3 sync`, so the 10,000 text objects were missing (the likely cause of the semantic-stage failures). In window 2 the graph probe returned 10 of 10 reads ok after the timeouts were raised and the texts were uploaded; which of the two changes fixed the window-1 failure was not isolated.
- **Window 2, audit and ledger.** Every query returned HTTP 500 `AUDIT_RECORD_INVALID`: the LLM spend ledger could not be written because Fargate mounts `/tmp` root-owned while the image runs as uid 10001, the failure was misreported, and the audit rejected the record. Three owners fixed it (a ledger failure now abstains with a valid audit; logging; image runtime directory ownership), verified by a local run as uid 10001 on a read-only root.
- **ACM clock skew.** The deploy failed at the certificate import with "certificate is valid in the future" because the WSL clock was ahead after a Windows restart; the clock was corrected and the plan redone (49 add, 0 destroy).
- **Upload resets.** Two broken-pipe failures pushing one large layer (fixed by MTU 1280 and a direct `docker push`), and a graph-load upload retried.
- **Other.** Three Hadoop 10k runs never started a cluster; one Spark run failed; several Neptune load attempts failed or were cancelled in window 1; the first teardown stopped on a non-empty logs bucket and a script bug, and the human finished it by hand; the archive script failed at line 191 in window 1.

Incidents (disclosed in the gates, with remediation):

| Incident | Where recorded | Remediation |
|---|---|---|
| Recursive greps by agents printed Terraform state lines (IAM role names, a bucket name, the account ID) in window 1; no credential exposed | `docs/agent-runs/phase-14/human-gate.md` | work orders forbid recursive search under `infra/` and `target/`; account IDs masked in reports |
| Credential-location listing (`ls ~/.aws \| wc -l`, `find /`): counts and entry names only | Phase 12 gate (I10), Phase 14 gate | agents told never to inspect credential locations; the guard does not block directory listings (known gap, carried) |
| Services logged at DEBUG with raw HTTP wire traffic in AWS (window 2), possibly including task-role session headers | Phase 14 gate | logs were private and deleted at cleanup; temporary credentials expire; production `logback.xml` plus a test forbidding DEBUG and wire logging |
| Host crashes (bugcheck 0x10E, third occurrence, Phase 12 repair step A) | Phase 12 gate (I11) | step rerun from partial edits in a new session; no revert |
| Off-list commands by agents (read-only `sed -n`, `awk`, `pgrep`, `terraform fmt/validate`, `timeout ... sbt`) | Phase 12 (I12), Phase 14, Phase 16 reports | self-reported; the human rulings are in the gates |
| Phase 16: after a hook block an agent retried the command with arguments removed (a guard-rule breach: blocked, wrote nothing); shell `rm` of two self-created fixtures; a one-off read of a gold-derived file outside test code | `docs/agent-runs/phase-16/review-report.md` (m2, m4) | the human gate must rule; no output changed |
| Orchestrator paste-protocol slips; stop-hook warnings (decision 24) | Phase 13 and 14 gates | process notes |

## 22. Threats to validity

- Internal: single runs for every performance, latency and answer-quality number, with LLM nondeterminism; one annotator for the entity-resolution gold set (41 of 200 UNSURE); labels for retrieval come from the same files as the data, and the corrected provenance rule was written after seeing the first failure; the claim checker sees structured values only.
- Construct: "claim support rate" counts removed claims in the denominator, so a stricter verifier lowers it. Precision of 1.000 in entity resolution is on 100 pairs and moves several points with one pair. Group 6 counts come from text rules over prose.
- External: the graph is a bounded DBLP-based extract (accepted run: 639,637 nodes), not the full dump; the EMR slices are not representative (99.5 percent `incollection` in the 10,000 slice); the load test is one small deployment (about 5 requests per second); costs are quoted, and window 2 is an estimate.
- Process: vector and fused retrieval scores use Phase 9 code, before the Phase 14 retrieval repair; the test split of the gold set was mined for error classes after its single reported use (a human ruling is pending); window-2 x01, a01 and j01 latencies were not recorded; the failure-recovery replacement-task times exist only in the human record.

## 23. Limitations

- EMR used 1 primary + 1 core `m5.xlarge`, a single core node, not a scale-out cluster.
- The in-process vector store substitutes for S3 Vectors in AWS (described as instructor-approved on 2026-11-19 in the work orders; the message is not in the repository), over at most 10,000 of 313,813 vectors. The S3 Vectors adapter ran against fakes only.
- The optional OpenSearch tier was not implemented.
- The AWS Emulator suite is blocked on authentication (39 of 41 tests failed on 403) and the emulator bonus was not pursued.
- Region `us-east-2` only, by organization policy; self-signed certificate; Fargate quota 4 vCPU.
- The deployed application is gone; every live claim rests on frozen evidence.
- Betweenness centrality is not computed; communities come from label propagation and depend on tie-breaks.
- Entity resolution: decided recall 0.488 on the test split, 27 percent unresolved, LLM adjudication not applied, thresholds provisional.
- Hook shellcheck: 27 advisory findings in constitutional files (fixable only by a ratified amendment).
- No release manifest exists under `releases/`.
- Known minors carried from the gates, for example: printed cleanup guidance takes its prefix from tags; `INVALID_REQUEST` detail may hold user input (not output by any caller); later analysis reads still run after one fails; transient embedding failures are classified non-retryable; a graph-timeout test accepts either reason; the golden `ids.py` was not rerun; the retry after a post-workflow failure returned 502 (P11-F3) and its closure is not recorded.
- Not fully evaluated: group 7 reproducibility data; EMR cluster and step JSON for window 1; the local performance-v1 timings; the failure-recovery poll; window-2 billing; LLM quality on work pairs; fused retrieval beyond 2 questions; Hadoop counter values from the EMR runs (not collected into a committed file).

## 24. Lessons learned

These are interpretations drawn from the records, not measurements.

- Make failure visible before scaling it. The window-1 retrieval failure was unobservable because every layer discarded the error text; typed errors and a probe route made window 2 diagnosable.
- Cheap local fakes found most defects, and the expensive windows found the rest: `/tmp` ownership on Fargate, wire logging, clock skew, MTU, missing text objects. None of these could appear in a fake. Budget a second window.
- Ownership and gates slow single steps and help the whole: the hooks blocked agents from writing outside their territory many times, and the reviewers found defects that the owners then fixed, while no agent approved its own work.
- Deterministic code for facts, a model for prose. The verifier removed many claims whose values were right, which costs support rate but kept every shown number correct.
- Put the evaluation on the calendar. Group 7 (reproducibility) ended without data because a hook, correctly, blocked the collection command and the work order had not routed it to a human step in advance.
- Write the teardown path first. The cleanup script's two bugs surfaced only at the end of window 1; the second teardown went through the script.

## 25. Reproduction and cleanup instructions

Reproduction without AWS: follow the README ("Local build and test commands", "Reproducing the agentic workflow", "Starting the three services locally"). `sbt check` is the definition of done; it passed in Phase 17 in 937 s with 0 failed. Frozen evaluation tables are rebuilt with the commands in `experiments/phase16-evaluation-v1.json`.
Reproduction with AWS needs a new account and window: [runbook.md](runbook.md) gives the order (registries plan, deploy, package and push, full plan, deploy, subset upload, graph load, force-new-deployment, smoke, archive) with the lessons of both windows; every step needs human approval and an approved plan checksum.
Cleanup: `bash scripts/cleanup.sh --list`, then `bash scripts/cleanup.sh --confirm <SHA-256>`; run only by the human. It ran once through the script in window 2 (after the partly manual teardown of window 1), and the human verified that nothing billable remained and deleted the access key on 2026-11-29. Resource inventory, retained state and cleanup date are in the README ("Resource inventory and cleanup").
~~~

# Step 1 report

```text
STATUS: BLOCKED-ON
OWNER: documentation-engineer
WORK ORDER: docs/agent-runs/phase-17/prompt.md, Step 1 (README.md and docs/** documentation). Only the final report path is blocked; everything else is complete.
FILES CREATED:
- docs/architecture.md (build-time, batch, runtime, module and claim-sequence diagrams in Mermaid)
- docs/data-lineage.md
- docs/threat-model.md (7 required threat classes)
- docs/service-limits.md
- docs/runbook.md
- docs/api-reference.md (route reference and error model; the course spec asks for one, the work order did not name a path)
- docs/testing-matrix.md
- docs/demo-script.md (the 22 demonstration requirements in order)
- docs/autograder-response.md (V1 1.0.8, V2, V3)
NOT CREATED (blocked): docs/report.md and reports/final-report.md. The Write tool refused docs/report.md with "Subagents should return findings as text, not write report files." I did not retry under another name or path. The full 25-section text is in this message above.
FILES MODIFIED:
- README.md (student and email, deployed-application status, links, version record, replay record, AWS prerequisites, Terraform, automation and deployment, bounded run, queries, experiments, evidence archive, cleanup, resource inventory, instructor-approved deviations table, known limitations, deliverable index D01-D20, stale agent-catalog cells)
- docs/evaluation.md (Phase 16 review minor m3 fixed: "No AWS call" instead of "No cloud call"; group 6 human-count lower-bound note from m1; group 2 bridges name-matching rule from Q2)
COMMANDS RUN:
- bash .claude/hooks/validate-agent-files.sh
- bash .claude/hooks/test-hooks.sh
- sbt -batch check (nohup, log target/phase17-docs/sbt-check.log)
- bash scripts/<name>.sh --help for check, package, plan, deploy, smoke-test, run-bounded-pipeline, run-experiment, load-graph, archive-evidence, cleanup, rollback, emr-smoke-run
- bash scripts/check.sh --dry-run
- bash datasets/scripts/validate-manifest.sh
- terraform version, aws --version, docker --version, claude --version, java -version, python3 --version (versions only)
- read-only inspection: ls, cat, head, tail, sed -n, grep, cut, awk (counting rows in three window-2 results files), wc, git status, git log, git tag, free -h, pgrep -c
- shell link check (grep and test -e over README.md and docs/*.md); a backticked-path existence check; a secret and account-ID pattern grep over the new docs
- I read the human's autograder logs and one evidence note outside the repository: ~/selfcheck-v1-1128-1942.log, ~/v2-1129-1605.log, ~/v3-1129-1625.log, ~/scholarchain-evidence/s3vectors-scp-deny-2026-11-22.txt (12-digit numbers masked on read)
- not run: any deploy, load-graph, pipeline, archive, cleanup or rollback script (only --help), sbt clean, sbt fmt, any query
TEST RESULTS:
- sbt -batch check: [success] Total time: 937 s; 0 [error] lines. Per-project totals: 344 (1 ignored), 91, 339, 101, 515, 183, 69, 140, 171 (1 ignored), all 0 failed (sum 1,953). verifyHadoopClasspath OK, verifySparkClasspath OK, verifyPlatformPin OK, markTestRun updated .claude/.last-test-run. The run happened after the docs were written, and I changed no source file.
- bash .claude/hooks/test-hooks.sh: RESULT: 392 passed, 0 failed, 392 total.
VALIDATION RESULTS:
- validate-agent-files.sh: RESULT: PASS. validate-manifest.sh: RESULT: PASS. scripts/check.sh --dry-run: RESULT: DRY RUN.
- Link check (README.md plus 10 docs/*.md): every relative link resolves except docs/agent-runs/phase-17/submission-links.md, which is human-owned and not yet created. The README links to it on purpose.
- Secret scan of the new docs for 12-digit numbers, AKIA, sk-ant, private IPs and ELB DNS names found nothing. Bucket names, account IDs and the ALB DNS name are not copied into the docs.
- Required paths: README.md, docs/architecture.md, data-lineage.md, runbook.md, demo-script.md, testing-matrix.md, autograder-response.md, evaluation.md (Phase 16), threat-model.md, service-limits.md and api-reference.md exist. docs/report.md and reports/final-report.md do not.
- README and docs mark every command REPLAYED, NOT RUN or FROZEN. The deployed application is stated as not available (torn down 2026-11-29 20:36 CST).
ASSUMPTIONS:
- The work order says docs/report.md; the course spec says reports/final-report.md. I intended the full text in docs/report.md and a pointer at the spec path, but the file could not be created. The text above is written to be placed at both paths.
- Cost totals are quoted from the human records; the "about USD 6.4" sum in the report is labelled as arithmetic, not a billing figure.
- The window-2 "11 of 14 PASS" comes from the archive script's own count (exact "PASS" in the result column). The d01 smoke file shows 14 of 15 rows PASS-prefixed and 0 FAIL, so I cite both and say I did not establish the script's basis for 14.
- S3 Vectors: the human's record is an AccessDenied in us-east-1, which is denied for every service. I wrote that S3 Vectors is "recorded as denied" (the Terraform README's statement) and that no us-east-2 call appears in the files I read.
RISKS:
- docs/report.md and reports/final-report.md are missing, so deliverable D18 and the Phase 17 W01 check fail on that path until the text is placed.
- Instructor-approved deviations: the instructor's messages are not in the repository. The README table keeps `<to be pasted by the human>` placeholders, and the deviation 2 text ("single-node" approved, 1+1 `m5.xlarge` used) is my reading of the Phase 9 record.
- Not re-investigated, and said so in docs/autograder-response.md: E04 and E05 entries for phases 1, 3, 5 and 14, and the pending status of P11-F3's closure.
- README cleanup date uses the 2026-11-29 20:36 CST record; the inventory hash is quoted only by its prefix.
- CLAUDE.md names Secrets Manager while the Terraform README documents SSM SecureString. I recorded it as a difference, not an approved deviation.
- docs/evaluation.md edits touched a Phase 16 file that is still uncommitted.
MANUAL ACTION REQUIRED:
1. Place the report text above at docs/report.md and reports/final-report.md (orchestrator Write or human), then update the README "Known limitations" item 1 and deliverable D18, and the autograder-response W01 row.
2. Create docs/agent-runs/phase-17/submission-links.md (video URL, repository URL, tag, commit SHA).
3. Paste the instructor's verbatim approval messages into the README deviations table.
4. Create a release manifest under releases/ via deploy-engineer if the course gate requires it; none exists.
5. Run the Phase 16 group 7 commands, tag the repository and commit; agents do not commit.
BLOCKED-ON OWNER: human or orchestrator (placement of the final report file; the tool refused the write, not an ownership rule)
BLOCKED-ON EVIDENCE: Write(docs/report.md) returned: "Subagents should return findings as text, not write report files. Include this content in your final response instead." The full text is in this message.
NEXT GATE: Step 2 code-reviewer. Ask it to check that every README command exists, every number matches evaluation or the gate records, the deliverable index is complete, limitations are honest, and the report text once placed. Expect D18 and W01 findings until it is placed.
BUILD OUTPUTS: target/phase17-docs/sbt-check.log; .claude/.last-test-run (updated by sbt markTestRun); target/ build products from sbt check (not enumerated)
```

# Repair 01 (docs/agent-runs/phase-17/repair-01.md)

Orchestrator: main session, 2026-11-29. Each repair went to documentation-engineer in its own foreground invocation, in order. Every prompt pasted in full the repair record, the Phase 17 work order, the referenced Phase 16 prompt sections and the cited review findings. Angle brackets that the harness escaped in subagent output are restored as plain `<` and `>`.

## R1: documentation-engineer (final report, verbatim)

```text
STATUS: BLOCKED-ON
OWNER: documentation-engineer
WORK ORDER: Phase 17 repair 01, step R1 (M1): write `docs/report.md` and `reports/final-report.md`, with the R2 and R3 changes applied to the report text only
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: `grep -n '~~~'` and `wc -l` on `/home/rezas/ScholarChain/docs/agent-runs/phase-17/agent-report.md`. They located the report text at lines 20-271 (25 sections). I also read that range with Read. I then made one Write call to `/home/rezas/ScholarChain/docs/report.md` with sections 1-8, as the repair record directs. That call was refused.
TEST RESULTS: none. No code changed and no tests were run.
VALIDATION RESULTS: The section-heading count could not be checked because neither file exists. The link check was not run.
ASSUMPTIONS: The Write tool is refused for this agent at this path, as it was in the earlier step. I did not retry. I did not try `reports/final-report.md`, Edit, or any shell route, because the orchestrator facts forbid working around a refusal.
RISKS:
- M1 stays open: D18, V1 W01, and the README and demo-script links that point at `docs/report.md` still have no target.
- The R2 and R3 changes for the two report files were prepared but not placed. They are listed below.
- R2 and R3 for the other documents (README, threat model, testing matrix, demo script, runbook, autograder response, evaluation) are separate invocations. I did not touch them.
MANUAL ACTION REQUIRED: The human must place the report text, or authorize a specific alternative for this blocked write. Per the guard rule, that authorization goes in a phase repair record. Reproduced below is the exact refusal text, and the edits to make to the candidate text at `docs/agent-runs/phase-17/agent-report.md` lines 21-270. Section 5's last sentence changes in the same way. Sections 1-10, 12-20 and 24-25 are unchanged.
- Section 11, instructor approval: replace "the instructor's message is not in the repository, and the README leaves the verbatim text to the human" with "the approval is recorded, with date, channel and content, in `docs/agent-runs/phase-09/human-gate.md` (lines 145-150, 'Instructor approval recorded (2026-11-19, Teams)'); the verbatim message is still for the human to paste into the README".
- Section 11, S3 Vectors caveat: after "denied by an organization policy" add "The only recorded denial is `ListVectorBuckets` in `us-east-1`, a Region denied for every service in this account. No `us-east-2` S3 Vectors call is recorded, so the `us-east-2` status rests on the Terraform README's statement (`docs/service-limits.md`)."
- Section 23, second bullet: apply the same two changes, replacing "the message is not in the repository".
- Section 23, last "Known minors" bullet: remove "the retry after a post-workflow failure returned 502 (P11-F3) and its closure is not recorded". Add a separate first bullet in the Limitations list:
  - "**OPEN MAJOR defect P11-F3 (service-engineer, carried since Phase 11).** A client that retries with the same `Idempotency-Key` after a post-workflow 504 (for example an answer-write timeout) gets 502 `DOWNSTREAM_FAILURE` on every retry until the key expires. The cause is that `IdempotencyRecord.retry` keeps the query ID, so the rerun hits the existing audit record (`tests/adversarial/scholarchain/tests/runtime/SyncStoreTimeoutSuite.scala:100-106`). Impact: a client cannot recover by retrying, and the failed call has already spent an LLM call. It was not fixed because the fix was deferred by ruling R7 in Phase 11 (`docs/agent-runs/phase-11/agent-report.md`). It is carried as 'major, deferred' in `docs/agent-runs/phase-14/review-report.md` and `docs/agent-runs/phase-15/review-report.md`. The test is an expected failure (`.fail`), so the 0-failed test totals include it."
- Section 22, Process bullet: replace "(a human ruling is pending)" with "; the human ruled that error analysis on the test split after its single reported use is not a second use, because no tuning followed". Add a new bullet: "Phase 16 m4: a gold-derived file was read once outside test code. The human recorded it as an incident. The results stand, and no policy was changed afterwards."
- Section 21, last incident row: replace "the human gate must rule; no output changed" with "recorded as incidents by human ruling (phase-17 repair 01): m2 (retry after a hook block, nothing written) and m4 (gold-label file read outside test code; results stand, no policy changed afterwards); no output changed".
- Section 21, first incident row: if it names any real bucket, account fragment or host, replace it with a placeholder such as `scholarchain-<env>-<suffix>`. The candidate text names none.
BLOCKED-ON OWNER: human
BLOCKED-ON EVIDENCE: The Write tool refused the call to create `/home/rezas/ScholarChain/docs/report.md` with: "Subagents should return findings as text, not write report files. Include this content in your final response instead." The same refusal blocked the earlier Step 1 write of about 40 KB, which the orchestrator facts note.
NEXT GATE: After the human places both report files with the edits above, `documentation-engineer` should run R2 and R3 on the remaining documents (R3 includes the fresh-clone item). The `code-reviewer` re-review follows. In the checks, `grep -c '^## '` on each report file must return 26. That is the title line's neighbour count: 25 numbered sections and no other `##` headings. The count should be reported by whoever places the files.

BUILD OUTPUTS: none
```

## R2: documentation-engineer (final report, verbatim)

```text
STATUS: COMPLETE for the P11-F3 edits that R2 asked for. One part of R2 is blocked: `docs/report.md` and `reports/final-report.md` do not exist.
OWNER: documentation-engineer
WORK ORDER: Phase 17 repair 01, R2 (M2, P11-F3)
FILES CREATED: none
FILES MODIFIED:
- `/home/rezas/ScholarChain/docs/threat-model.md`: replaced the "closure not recorded" wording with an OPEN MAJOR DEFECT paragraph. It covers what the defect is, its impact, why it was not fixed, and the `.fail` test reference at `SyncStoreTimeoutSuite.scala:106`.
- `/home/rezas/ScholarChain/README.md`: added Known limitations item "10a", an OPEN MAJOR DEFECT entry with the same content and evidence paths.
- `/home/rezas/ScholarChain/docs/testing-matrix.md`: added a bullet under "What the matrix does not show". It says the "0 failed" totals include this expected failure.

COMMANDS RUN:
- grep for P11-F3 across README.md, docs/*.md and reports. Only `docs/threat-model.md:91` mentioned it.
- grep and sed on the Phase 11 and Phase 15 records, to check the facts I cited against them.
- sed on `SyncStoreTimeoutSuite.scala` lines 85-125, to read the test and its comment.
- A final grep count and file-existence check on the three edited docs and the three evidence files I cite.

TEST RESULTS: not applicable. These are documentation-only edits, and I did not run `sbt check`.
VALIDATION RESULTS:
- Each of the three edited files now contains P11-F3 exactly once.
- Every evidence path I cite exists: `docs/agent-runs/phase-11/agent-report.md`, `docs/agent-runs/phase-15/review-report.md`, and `tests/adversarial/scholarchain/tests/runtime/SyncStoreTimeoutSuite.scala`.
- I added no markdown links, only code-formatted paths, so there is nothing new for the relative link check. I did not rerun the full link check, because R3 owns it.
- The facts come from the Phase 11 and Phase 15 records and the test file, as the review cited them. I did not rerun the test.

ASSUMPTIONS:
- The cited line range 100-104 in `SyncStoreTimeoutSuite.scala` is correct. I read that region, and the comment block on lines 99-105 describes the 502-on-retry behavior.
- The Phase 14 review line (`phase-14/review-report.md:250`) was taken from the review finding, not re-read. I cited Phase 15 line 173 instead, which I did read.

RISKS:
- The report sections (`docs/report.md` and `reports/final-report.md`) still do not exist, so the report-side R2 text is not applied. The P11-F3 wording is ready to reuse in section 23 and in threats to validity.
- No other doc mentions P11-F3. I did not check `docs/evaluation.md`, `docs/runbook.md` or `docs/api-reference.md` for related claims, such as idempotent-retry guarantees, that the open defect would contradict.

MANUAL ACTION REQUIRED: the human has to write the two report files, because the Write tool refused them. When they do, they should copy the P11-F3 paragraph from `docs/threat-model.md` into report section 23.
BLOCKED-ON OWNER: human, for the report files only. R1's Write refusal was: "Subagents should return findings as text, not write report files."
BLOCKED-ON EVIDENCE: R1 refusal text in `docs/agent-runs/phase-17/agent-report.md`, under "Repair 01 / R1".
NEXT GATE: R3, then the limited re-review by `code-reviewer`.
BUILD OUTPUTS: none.
```

## R3: documentation-engineer (final report, verbatim)

```text
STATUS: COMPLETE
OWNER: documentation-engineer
WORK ORDER: Phase 17 repair 01, step R3 (M3 and minors)
FILES CREATED: none
FILES MODIFIED:
- /home/rezas/ScholarChain/README.md
- /home/rezas/ScholarChain/docs/demo-script.md
- /home/rezas/ScholarChain/docs/evaluation.md
- /home/rezas/ScholarChain/docs/runbook.md

What changed:
- **M3, fresh-clone claim:** `docs/demo-script.md` row 17, `docs/evaluation.md` group 7 and `README.md` limitation 8 now say the fresh-clone verification is PLANNED for 2026-11-30. They say it has not been done, that no result is recorded, and that the human will update the line after running it.
- **Placeholders (m3):** `README.md` line 161 had `SCHOLARCHAIN_RAG_BUCKET=scholarchain-rag-uzair-2026`. It now reads `scholarchain-<env>-<suffix>`. I grepped README.md and the docs for other bucket names, account IDs (12 digits), private IPs, ALB hosts, ARNs and VPC IDs. I found none. The match in `docs/service-limits.md` line 18 is only the `~/scholarchain-evidence/` path.
- **m1, instructor approval:** the README deviations intro now cites the human gate's "Instructor approval recorded" entry (2026-11-19, Teams) in `docs/agent-runs/phase-09/human-gate.md`, lines 145-150. The verbatim message is still left for the human to paste.
- **m2, S3 Vectors caveat:** README Known limitation 2 now says the only recorded denial is in `us-east-1`, which is denied for every service. It also says no `us-east-2` S3 Vectors call is recorded, and cites `docs/service-limits.md`.
- **m4, window-1 smoke count:** `docs/runbook.md` section 5 now gives both figures. The archive script counts 9 of 11. The human gate records "smoke 10/11 (evidence check failed, as expected)" (`docs/agent-runs/phase-14/human-gate.md`, line 50).

COMMANDS RUN:
- grep over README.md and docs/*.md for fresh-clone wording and for bucket, account, host, IP and ARN patterns.
- Read-only `sed -n` on README.md, `docs/runbook.md`, `docs/testing-matrix.md`, `docs/service-limits.md` and the phase-09 gate.
- A relative-link check: a small Python script in the scratchpad, run with `python3 -I`.

TEST RESULTS: not applicable. Only text files changed, so `sbt check` was not run.
VALIDATION RESULTS: the link check covered README.md and `docs/*.md` and found 47 relative links, 1 broken. The broken one is `docs/agent-runs/phase-17/submission-links.md` (linked from README.md). It is human-owned and the human adds the video URL, so it was not created.

ASSUMPTIONS:
- The review-report minors are limited to M3 and m1-m4 as cited in the repair message. I did not see the full review-report.md.
- `docs/agent-runs/**` is outside my ownership, so any placeholder or claim issue there is untouched.

RISKS:
- Instructor deviation message cells still say `<to be pasted by the human>`.
- The `docs/report.md` and `reports/final-report.md` files do not exist (R1 blocked on human). The README limitation 1 says so.

MANUAL ACTION REQUIRED:
- The human runs the fresh-clone verification and updates `docs/demo-script.md`, `docs/evaluation.md` and `README.md`.
- The human creates `docs/agent-runs/phase-17/submission-links.md`.
- The human pastes the instructor messages into the README deviations table.

BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer limited re-review (R1-R3). R1 remains blocked on the human, so the report files are still missing.

BUILD OUTPUTS: none (no files under `target/` were produced; the scratch link-check script is at /tmp/claude-1000/-home-rezas-ScholarChain/2eb1347a-873e-49a6-9514-d450cc33086f/scratchpad/lc.py).
```

# Repair 02 (docs/agent-runs/phase-17/repair-02.md)

## Step 1: orchestrator (one-time ownership exception, human ruling in repair 02)

```text
STATUS: COMPLETE
OWNER: orchestrator (main session), under the one-time exception in docs/agent-runs/phase-17/repair-02.md; the files remain documentation-engineer's artifacts
WORK ORDER: docs/agent-runs/phase-17/repair-02.md, step 1
FILES CREATED:
- docs/report.md (Write with sections 1-16, then one Edit appending sections 17-25)
- reports/final-report.md (written the same way, identical content)
FILES MODIFIED:
- docs/agent-runs/phase-17/agent-report.md (this appended section)
COMMANDS RUN:
- grep -c '^## [0-9]' docs/report.md; grep -c '^## [0-9]' reports/final-report.md; diff -q docs/report.md reports/final-report.md
- awk to extract the archived "~~~markdown" block of Step 1 into the scratchpad (/tmp/claude-1000/-home-rezas-ScholarChain/2eb1347a-873e-49a6-9514-d450cc33086f/scratchpad/archived-report.md), then diff against docs/report.md
TEST RESULTS: not applicable (documentation only; no source changed)
VALIDATION RESULTS:
- grep -c '^## [0-9]' docs/report.md -> 25
- grep -c '^## [0-9]' reports/final-report.md -> 25
- diff -q docs/report.md reports/final-report.md -> no output (exit 0)
- diff archived text vs docs/report.md: 250 vs 252 lines; hunks only at 124,125c124,125 (section 11); 210c210 (section 21); 218c218,219 (section 22); 221a223, 223c225 and 232c234 (section 23). No other line differs.
EXACT EDITS APPLIED (all from the repair 01 R1 report, nothing else):
1. Section 11, S3 Vectors caveat: "...records it as denied by an organization policy, and the deployment used ..." became "...records it as denied by an organization policy. The only recorded denial is `ListVectorBuckets` in `us-east-1`, a Region denied for every service in this account. No `us-east-2` S3 Vectors call is recorded, so the `us-east-2` status rests on the Terraform README's statement (`docs/service-limits.md`). The deployment used ...". Joining the inserted sentences meant splitting the original sentence: ", and the deployment" became ". The deployment".
2. Section 11, instructor approval: "the instructor's message is not in the repository, and the README leaves the verbatim text to the human" replaced by "the approval is recorded, with date, channel and content, in `docs/agent-runs/phase-09/human-gate.md` (lines 145-150, 'Instructor approval recorded (2026-11-19, Teams)'); the verbatim message is still for the human to paste into the README".
3. Section 21, last incident row, remediation cell: "the human gate must rule; no output changed" replaced by "recorded as incidents by human ruling (phase-17 repair 01): m2 (retry after a hook block, nothing written) and m4 (gold-label file read outside test code; results stand, no policy changed afterwards); no output changed".
4. Section 22, Process bullet: "(a human ruling is pending)" replaced by "; the human ruled that error analysis on the test split after its single reported use is not a second use, because no tuning followed". The space before the parenthesis was dropped so the text reads "...single reported use; the human ruled...". A new bullet was added after it: "Phase 16 m4: a gold-derived file was read once outside test code. The human recorded it as an incident. The results stand, and no policy was changed afterwards."
5. Section 23: a new first bullet with R1's OPEN MAJOR P11-F3 text, verbatim.
6. Section 23, vector bullet: "the message is not in the repository" replaced by the same approval citation as edit 2. The S3 Vectors caveat sentences from edit 1 were appended at the end of the bullet.
7. Section 23, "Known minors" bullet: "; the retry after a post-workflow failure returned 502 (P11-F3) and its closure is not recorded" removed. The bullet now ends "...the golden `ids.py` was not rerun."
NOT APPLIED:
- R1 also said "Section 5's last sentence changes in the same way". That sentence gives no edit, and repair 02 lists only sections 11, 21-22 and 23, so section 5 is unchanged.
- R1's section 21 first-row placeholder instruction needed no change, because that row names no real resource.
ASSUMPTIONS: The "<SHA-256>" placeholder in section 25 is the archived text with HTML escaping restored, as recorded in the orchestrator notes above.
RISKS:
- reports/final-report.md is byte-identical to docs/report.md, as the ruling requires. Its relative links (evaluation.md, architecture.md, api-reference.md, runbook.md, threat-model.md) resolve from docs/, not from reports/.
- README.md and docs/autograder-response.md still describe the report as missing (README limitation 1, deliverable D18, the W01 row). Repair 02 authorizes no change to them; they belong to documentation-engineer.
MANUAL ACTION REQUIRED: none from this step
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: repair 02 step 2, code-reviewer (one round, limited)
BUILD OUTPUTS: none (scratch file only: /tmp/claude-1000/-home-rezas-ScholarChain/2eb1347a-873e-49a6-9514-d450cc33086f/scratchpad/archived-report.md)
```

# Repair 03 (docs/agent-runs/phase-17/repair-03.md)

Orchestrator: main session, 2026-11-29. R1 went to documentation-engineer in the foreground, with repair 03 and the Phase 17 work order pasted in full. The orchestrator then did R2 under the extended exception.

## R1: documentation-engineer (final report, verbatim)

```text
STATUS: COMPLETE

OWNER: documentation-engineer

WORK ORDER: Phase 17 repair 03, R1 (README.md and docs/autograder-response.md stop saying the report is missing)

FILES CREATED: none

FILES MODIFIED:
- /home/rezas/ScholarChain/README.md. I changed four places:
  - The "Links" paragraph now points to `docs/report.md` (canonical) and `reports/final-report.md` (identical copy), and notes that links in the copy resolve only from `docs/`.
  - Known limitation 1 is rewritten as "Final report placement". It says the orchestrator placed the report under the repair-02 exception.
  - Deliverable D18 now points to both report paths.
  - The repository-map row for `releases/` and `reports/` now says `releases/` is empty and `reports/final-report.md` is the identical copy.
- /home/rezas/ScholarChain/docs/autograder-response.md. The W01 row now says the final report exists at `report.md` and `../reports/final-report.md`, and the "except one path" and "stays open" wording is removed. The row still says the V1 check was not re-run.
- /home/rezas/ScholarChain/docs/demo-script.md. The closing line (line 40) now points to `docs/report.md` and notes the identical copy `reports/final-report.md`.

COMMANDS RUN:
- A grep across README.md and `docs/*.md` for wording that describes the report as missing or pending.
- A read-only `python3 -I` link checker over README.md and `docs/*.md` that tests whether each relative link target exists.
- `grep -n "PENDING"` filtered for "report".
- `diff -q docs/report.md reports/final-report.md`.

TEST RESULTS: not applicable. Only documentation changed, and I did not run `sbt check`.

VALIDATION RESULTS:
- The link check covered 57 relative links and found 1 broken: `docs/agent-runs/phase-17/submission-links.md` in README.md. That file is human-owned and does not exist yet, and the README already says so.
- The new report links resolve.
- No "PENDING" wording about the report is left in README.md or `docs/*.md`.
- `diff -q` printed nothing, so the two report files are identical.

ASSUMPTIONS:
- `docs/agent-runs/phase-17/repair-02.md` exists and describes the repair-02 exception. I cited it by path and did not open it.

RISKS:
- README.md still describes the Phase 17 Step 1 Write refusal as history, which matches the orchestrator's facts.
- The link check only tests that the target file exists. It does not test `#anchor` fragments.

MANUAL ACTION REQUIRED: the human creates `docs/agent-runs/phase-17/submission-links.md` with the video URL. This is the only broken link.

BLOCKED-ON OWNER: none

BLOCKED-ON EVIDENCE: none

NEXT GATE: R2 (orchestrator edit of "apparent" in section 5 of both report files), then the limited `code-reviewer` round.

BUILD OUTPUTS: none
```

## R2: orchestrator (repair-02 exception extended to this single edit)

```text
STATUS: COMPLETE
OWNER: orchestrator (main session), under the repair-02 exception as extended by repair 03 R2
WORK ORDER: docs/agent-runs/phase-17/repair-03.md, R2
FILES CREATED: none
FILES MODIFIED: docs/report.md, reports/final-report.md (section 5, last sentence, one Edit each); docs/agent-runs/phase-17/agent-report.md (this appended section)
EXACT EDIT: "Phase 16 recorded one apparent breach of that rule (section 21)." became "Phase 16 recorded one breach of that rule as an incident (section 21)." The word "apparent" was removed and "as an incident" added, matching section 21 ("recorded as incidents by human ruling"). No other change.
COMMANDS RUN: diff -q docs/report.md reports/final-report.md; grep -c '^## [0-9]' docs/report.md reports/final-report.md; grep -n 'apparent' docs/report.md reports/final-report.md
TEST RESULTS: not applicable (documentation only)
VALIDATION RESULTS:
- diff -q docs/report.md reports/final-report.md -> no output (exit 0)
- grep -c '^## [0-9]' -> docs/report.md:25, reports/final-report.md:25
- grep -n 'apparent' -> no match (exit 1)
ASSUMPTIONS: none
RISKS: Known limitation (no change, per repair 03): relative links in reports/final-report.md resolve only from docs/.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: repair 03 code-reviewer (one round, limited)
BUILD OUTPUTS: none
```
