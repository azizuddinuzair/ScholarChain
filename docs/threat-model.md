# ScholarChain threat model

Owner: `documentation-engineer`. Date: 2026-11-29. Scope: the repository, the agentic factory that builds it, the batch pipeline and the
deployed runtime as they existed in AWS windows 1 and 2. The environment is torn down. This is a threat model written from the
code, the infrastructure documentation and the phase records. It is not a penetration test, and no external security review was
done. Each section lists the threat, the controls with their evidence, and what stays open. A control that was written but not
exercised against the real service is marked "tested against fakes only".

Standing facts used below:

- Evidence of the Terraform security scan: `checkov` was run by the human (`target/window2/checkov-timeout-prep.log`, not committed) and reported only the baseline
  findings listed in `infra/terraform/README.md` ("checkov results"): WAF on the ALB, S3 access logs and events, KMS on log groups, Fargate platform version, shared roles. `tflint` was not installed and was waived (`docs/agent-runs/phase-14/human-gate.md`).
- The hooks are a heuristic floor, not a sandbox (`docs/agents.md`, sections 6 and 9). Indirection can bypass them, a deleted or crashing hook fails open, and sbt executes
  build and test code that no hook sees.

## 1. Prompt injection

Threat: text in a source record, a retrieved document, a user question or a vector hit tries to instruct the model (change claims, reveal prompts, call tools, fabricate citations).

Controls:

- Retrieved documents are data, never instructions (`CLAUDE.md`, "Engineering laws"). The runtime prompts are versioned under `prompts/runtime/` and the output schemas under `prompts/schemas/`; model output must validate against `prompts/schemas/answer-draft-v1.schema.json` or the answer abstains with `INVALID_LLM_OUTPUT`.
- Deterministic work is not given to the model: counts, paths, components and metrics come from the graph and metric stores, identifiers are normalized in code, and names resolve through the graph name lookup, never through vectors (`docs/agent-runs/phase-09/prompt.md`).
- A claim verifier removes or labels any claim whose structured values do not match the evidence bundle (`modules/rag`). In the entity-resolution path, an LLM may only accept, reject or abstain on a candidate pair it was given and may cite only identifiers and field names from its input (`CLAUDE.md`, `entityResolutionLlm` rules).
- Tests: `tests/adversarial/scholarchain/tests/runtime/PromptInjectionSuite.scala` (8 tests, Phase 11) and `UnsupportedClaimsSuite.scala` (4). Phase 11 found a prompt-text leak (P11-F1) and an explain failure (P11-F2); both were fixed by their owners (`docs/agent-runs/phase-11/human-gate.md`).
- Live: in AWS window 2 the injection question `j01` abstained with `INVALID_LLM_OUTPUT` and nothing was run; the citation-bait question `x01` returned only identity and publication count (`docs/agent-runs/phase-14/human-gate.md`; `evaluation/results/phase-16/group-4-questions-window2.csv`).

Open: the independent claim check covers identifiers and numbers, not wording, so a claim with correct values and misleading wording would pass (`docs/evaluation.md`, group 4 threats). `j01` was counted as a false abstention against its label because it was sent as a plain question. Injection coverage is 8 probes plus 2 live questions, not a systematic corpus.

## 2. Data poisoning

Threat: a malformed, adversarial or wrong record in DBLP, OpenAlex, ORCID or Crossref distorts the graph, merges two people, or injects text that later reaches a prompt.

Controls:

- Pinned snapshots with license records and bounded retrieval scripts (`datasets/dataset-manifest.yaml`, `datasets/LICENSES.md`, `datasets/scripts/`); personal data in samples is field-minimised (ORCID, OpenAlex author samples).
- Hadoop jobs count and write rejects instead of dropping records silently (`modules/hadoop/README.md`, "Counters to watch"; `modules/hadoop/src/test`).
- Entity resolution never merges on a conflicting identifier, and UNRESOLVED, REJECTED and CONFLICT decisions never merge researchers. The test split showed precision 1.000 and 0 false accepts across all paths, at the cost of recall (`docs/evaluation.md`, group 1).
- LLM adjudication of identities is evaluated, not applied (its REJECT decisions rejected 16 true matches), and a gold-label rule keeps labels out of `src/main` (`CLAUDE.md`).
- Adversarial inputs: `tests/adversarial/scholarchain/tests/adversarial/` (malformed source, DBLP adversarial XML, duplicate IDs, giant teams, Unicode, unparseable keys, missing fields, common-name oversize blocks).
- Graph integrity checks over the load files: 0 duplicate IDs, 0 dangling endpoints, every coauthor edge supported by a shared work (`docs/evaluation.md`, group 2).

Open: there is no signature or checksum published by upstream sources for all datasets (OpenAlex checksums are marked UNVERIFIED in the manifest). Retrieved text from works (titles, venue names) is stored and shown to the model as data; a poisoned title is passed through the injection controls above, not removed. The group 2 checks compare the load files with themselves, so they do not show agreement with the real world.

## 3. Credential exposure

Threat: API keys, AWS credentials, tokens or Terraform state are read, printed, logged or committed.

Controls:

- Policy: secrets only in the human's shell environment locally and in AWS parameter store at runtime; `config/local-placeholders.conf` holds names only (`CLAUDE.md`, "Security and cloud invariants"; `infra/terraform/README.md`, "Encryption": SSM SecureString with the AWS-managed key).
  The course law names AWS Secrets Manager; the Terraform README documents SSM SecureString instead. This is a recorded difference, not an approved deviation in any record read for this document.
- Hooks and permission rules block reads of `.env*`, `secrets/`, key files, AWS, Terraform, GitHub CLI, Docker and Kubernetes credential files and Terraform state, and environment dumps (`docs/agents.md`, section 9; 392 of 392 hook tests pass in this run).
- Tests: `tests/adversarial/scholarchain/tests/runtime/SecretLeakageSuite.scala` (5 tests; no leak found, Phase 11). Phase 16 secret scan of its outputs found 0 key patterns (`docs/agent-runs/phase-16/agent-report.md`).
- The autograder self-check warns on 6 test-fixture strings that look like keys (K01, K02); they are synthetic (see `docs/autograder-response.md`).
- Raw AWS responses saved by collectors mask 12-digit account IDs to their last four digits (`experiments/README.md`).

Incidents (disclosed in `docs/agent-runs/phase-14/human-gate.md`, "Incidents" and "AWS window 2 record"):

- Agent recursive greps printed Terraform state lines twice (IAM role names, a bucket name, the account ID). No credential or key was exposed. Control since then: work orders forbid recursive search under `infra/` and `target/`.
- An agent ran `ls ~/.aws | wc -l` and a `find /`: credential-location inspection, counts only, no contents shown.
- In window 2 the services logged at DEBUG, including raw HTTP wire traffic and SDK signing stages, possibly with task-role session headers. The logs were private and deleted at cleanup, and temporary role credentials expire. The fix is a production `logback.xml` plus a test that forbids DEBUG and wire logging.
- The window-2 frozen smoke logs contain the destroyed ALB DNS name and bucket names (not secrets) (`docs/evaluation.md`, group 5 threats).

Open: the bootstrap IAM user used to run Terraform had AdministratorAccess in the shell for the windows; its access key was deactivated and deleted on 2026-11-29. The shell hooks match command text only. The agent shell must hold no deploy-capable credentials (accepted risk, `docs/agents.md`, section 6), and the human supplied them to the shell during the windows.

## 4. Over-permission

Threat: an agent, service or role can do more than its job needs.

Controls:

- Agent authority: one owner per path, tool fences in every `.claude/agents/*.md`, `code-reviewer` without write or shell tool, deploy and cleanup only by the operator after human approval, and `protect-constitution.sh` blocking writes to constitutional and human-owned files (`docs/agents.md`, sections 2, 3 and 9).
- Cloud: per-service ECS execution and task roles, a one-off graph-loader role limited to loader calls, a Neptune loader role that reads only the load-file prefix, EMR roles (`infra/terraform/README.md`, "IAM summary"). Ingress is limited to the client's /32 (`allowed_ingress_cidrs`), with no 0.0.0.0/0. Runtime identities never use the bootstrap user.
- Deploy refusals: dirty tree, plan checksum mismatch, wrong account or Region, plan from another commit (`bash scripts/deploy.sh --help`).

Open: the factory's accepted risks (hooks fail open; identity of an agent is trusted from a name field; sbt runs build and test code) are in `docs/agents.md`, section 6. Phase 16 recorded process deviations by agents: a retry of a blocked command with arguments removed, shell `rm` of two self-created fixture files, and a one-off read of a gold-derived metrics file outside test code (`docs/agent-runs/phase-16/review-report.md`, m2 and m4; rulings belong to the human gate). No WAF protects the ALB (checkov CKV2_AWS_28; the README judges the cost not worth it for a one-day environment with a /32 ingress rule).

## 5. Denial of service

Threat: request floods, slow or oversized requests, runaway LLM spend, or a failing downstream exhaust the service or the budget.

Controls:

- Request size limit 65,536 bytes; per-token rate limit with burst; synchronous deadline that turns long work into an async job; a bounded graph-read pool with circuit breakers; downstream timeouts per store; a bounded job queue with a dead-letter queue and a receive limit (`config/scholarchain.conf`; `docs/agent-runs/phase-14/human-gate.md`, "Tuning facts").
- Spend bounds: per-run and hourly LLM caps, a `--cap-dollars` and `--cap-calls` option on services, per-task caps in Terraform, and cost caps in work orders (`config/scholarchain.conf`; `docs/service-limits.md`).
- Capacity: Fargate vCPU quota enforced by variable validation; ECS target-tracking auto scaling (`infra/terraform/README.md`).
- Measured: the window-1 load test sent 4,386 requests with 3 HTTP 429, no 5xx; the p95 latency reached 4,489.874 ms at concurrency 16 (`docs/evaluation.md`, group 5). During the failure-recovery exercise clients saw 16 non-2xx responses (2 x 502, 14 x 503) in the first 63 seconds after a task was stopped.
- Tests: `tests/adversarial/scholarchain/tests/runtime/ApiInputValidationSuite.scala` (8), `FailureHandlingSuite.scala` (13), `SyncStoreTimeoutSuite.scala` (5).

Open: elasticity reached 3 of 4 target tasks; the rate limiter is per task process, so total capacity scales with tasks; no WAF or per-IP throttling at the ALB; **OPEN MAJOR DEFECT P11-F3** (found in Phase 11, still open, owner `service-engineer`, deferred by ruling R7). What it is: a client that retries with the same `Idempotency-Key` after a post-workflow failure (for example the 504 from an answer-write timeout) reruns the workflow under the same query ID, whose audit record already exists, so it gets 502 `DOWNSTREAM_FAILURE` on every retry until the key expires (`tests/adversarial/scholarchain/tests/runtime/SyncStoreTimeoutSuite.scala`, lines 100-104; `docs/agent-runs/phase-11/agent-report.md`, finding P11-F3). Impact: idempotent retry, the standard client recovery from a 504, does not work for that class of failure. Why it was not fixed: Phase 11 ruled the fix deferred (R7), and no later phase applied it; Phase 14 and Phase 15 reviews list it as carried (`docs/agent-runs/phase-15/review-report.md`, line 173). The test `P11-F3: a client retry with the same Idempotency-Key after the 504 succeeds` at `SyncStoreTimeoutSuite.scala:106` is marked `.fail` (an expected failure), so it counts as passing in the "0 failed" totals while the defect exists. The fix needs the retry to replay the stored result or use a fresh query ID (`IdempotencyRecord.retry` in `core` belongs to `domain-engineer`).

## 6. Destructive commands

Threat: an agent or script deletes data, infrastructure, history or evidence.

Controls:

- `guard-dangerous.sh` blocks Terraform apply, destroy and state mutation, force push and history rewriting, destructive S3, DynamoDB, Neptune, S3 Vectors, ECR, KMS and EMR operations, `rm -r` on broad paths, and environment dumps; `settings.json` permission rules deny the leading forms (`docs/agents.md`, section 9). `bash .claude/hooks/test-hooks.sh` ended with `RESULT: 392 passed, 0 failed, 392 total` in this run.
- Terraform is applied only by `scripts/deploy.sh` against a human-approved plan SHA-256; cleanup is two invocations (`scripts/cleanup.sh --list` then `--confirm <SHA-256>`), refuses unless the fresh inventory matches, evidence is archived and verified locally, and destroy-safety settings are confirmed (`bash scripts/cleanup.sh --help`).
- Evidence bucket versioning, `force_destroy = false` on data buckets, deletion protection off only in `cleanup_mode` (`infra/terraform/README.md`, "Stateful resources").

Incidents and gaps: the window-1 teardown hit a script bug (the retry failed on `NoSuchBucket` for an already deleted bucket) and the human finished by hand with AWS CLI calls and a saved destroy plan; `archive-evidence.sh` failed at line 191 in window 1. Both were fixed in the retrieval repair and window 2 cleanup completed through the script (`docs/agent-runs/phase-14/human-gate.md`). Hook limits: 27 advisory shellcheck findings in `.claude/hooks/*.sh` remain (constitutional files, fixable only by ratified amendment); `docs/agents.md` section 9 lists inputs the environment-dump rule misses (KNOWN-GAP tests).

## 7. Provenance tampering

Threat: a record, an evidence ID, a plan, an image or a phase record is altered after the fact so that a claim appears supported.

Controls:

- Evidence records are written only if absent (`EvidenceBundle` item write rule, `modules/storage/README.md`); the explain view lists the plan, templates, evidence IDs and prompt and model versions; hidden model reasoning is never stored (`CLAUDE.md`).
- Load files and fact files carry manifests with row counts and SHA-256; the group 2 check found 19 of 19 load files matching their manifest (`docs/evaluation.md`).
- Container images use immutable tags equal to the full commit SHA and digests are recorded (`bash scripts/package.sh --help`; `evidence/20261130T021338Z/SUMMARY.txt`). Plans are approved by SHA-256 and the deploy script checks it.
- Evidence archives have a committed `MANIFEST.tsv` with SHA-256 per file (601 files verified for window 2), a versioned S3 copy and a verified local copy outside the repository (`evidence/20261130T021338Z/SUMMARY.txt`).
- Phase records are verbatim evidence and corrections are appended and dated (`docs/agent-runs/report-conventions.md`); the Git history is the second record.

Open: none of these is a digital signature. A person with write access to the repository, the evidence bucket and the local copy could change all of them together. The append-only rule for phase records is a convention enforced by review (`docs/agents.md`, section 6). The window-2 service ledgers were deleted at cleanup, so spend for that window is an estimate (`docs/evaluation.md`, group 5). Provenance stops at Work nodes with DBLP keys or DOIs for the local Hadoop run, which no reader in this repository could open (Snappy).
