# ScholarChain service limits and Region availability

Owner: `documentation-engineer`. Date: 2026-11-29. This file records the limits the implementation was built against, and says
for each whether it was observed in the AWS windows or only read from documentation. The AWS account is torn down and the access
key is deleted, so nothing here was re-verified in Phase 17. Anything marked "documented" is as of the date next to its source and
must be re-checked before reuse.

Status words: **observed** (seen in a window, with a record), **configured** (a value in this repository), **documented** (taken
from AWS documentation by an agent, not seen in a window).

## 1. Region and account

| Item | Value | Status | Source |
|---|---|---|---|
| Region used | `us-east-2` | observed | `infra/terraform/README.md` (header), `docs/agent-runs/phase-14/human-gate.md` ("AWS window 1 record") |
| `us-east-1` | denied by an organization policy (SCP) for this account | observed | `docs/agent-runs/phase-14/human-gate.md` |
| Availability zones | zone-ID allowlist `use2-az1`, `use2-az2` | configured | `infra/terraform/README.md` |
| Amazon S3 Vectors | recorded as denied by an organization policy (SCP) for this account; the deployment uses an in-process vector store (`vector_backend = inprocess`, "final" in the Terraform README). The human's own record, dated 2026-11-22 and kept outside the repository (`~/scholarchain-evidence/s3vectors-scp-deny-2026-11-22.txt`), is an `AccessDeniedException` for `ListVectorBuckets` in `us-east-1`. That Region is denied for every service in this account, so the record does not by itself show that S3 Vectors is denied in `us-east-2`; no S3 Vectors call in `us-east-2` appears in the files read for this document | observed in `us-east-1`; the `us-east-2` status is the Terraform README's statement | `infra/terraform/README.md`, "Switches and service environment names" |
| EMR `m5.large` | not supported by EMR in this account and Region; the runs used `m5.xlarge` | observed | `docs/agent-runs/phase-14/human-gate.md` (window 1, "What ran") |

## 2. Compute quotas

| Limit | Value | Status | Source |
|---|---|---|---|
| Fargate on-demand vCPU quota | 4 vCPU (`fargate_vcpu_quota = 4`); maximum tasks use 2.5 vCPU, a rolling deploy at maximum scale 3.5 vCPU | configured, from the quota the infra author recorded | `infra/terraform/README.md`, "Compute and ingress" |
| Fargate task sizes | query-api 0.5 vCPU / 2048 MiB (1 to 2 tasks); evidence-graph-api 0.25 vCPU / 2048 MiB (1 to 4); job-worker 0.25 vCPU / 2048 MiB (1 to 2) | configured | same |
| EC2 on-demand standard vCPU quota (EMR) | 8 vCPU (`ec2_vcpu_quota`); the Hadoop and Spark clusters never run together | configured | `infra/terraform/README.md`, "EMR cluster shape" |
| EMR shape used | 1 primary + 1 core `m5.xlarge`, on-demand | observed | `evaluation/results/phase-16/group-5-emr-crosscheck.csv` |
| EMR release labels | Hadoop MapReduce `emr-7.14.0` (Hadoop 3.4.2); Spark `emr-spark-8.1.0` (Spark 4.1.1); `emr-spark-8.1.0` has no Hadoop application | observed (human-run read-only checks 2026-11-23, us-east-2) | `docs/agents.md` decision 22; `docs/agent-runs/phase-14/prompt-amendment-08.md` |
| Neptune instance class | `db.r6g.large`; the bulk load ran out of memory on `db.t4g.medium` | observed | `docs/agent-runs/phase-14/human-gate.md` (window 1, repair 04) |

## 3. Data-store limits the code obeys

Source: `modules/storage/README.md`, "Service limits (AWS documentation, checked 2026-11-17; re-verify in the AWS window)". These were
documented limits when checked. They were not re-verified by an agent in a window; the items the README lists as unverified stayed
unverified except where a window observation is named.

| Store | Limit | Status |
|---|---|---|
| Neptune openCypher bulk-load CSV | RFC 4180, UTF-8; separate node and relationship files; one job may depend on an earlier one | documented |
| Neptune openCypher | no `shortestPath()` or `allShortestPaths()`; shortest paths use Gremlin (template T5) | documented; the window-2 probe tested T5 first and the p01 path query answered with verified evidence (`docs/agent-runs/phase-14/human-gate.md`) |
| Neptune loader headers | the openCypher loader rejects array headers (`String[]`); `neptune-load-v2` uses scalar types and a `;`-joined `nameKeys` string | observed (window repair 05) |
| S3 Vectors | PutVectors at most 500 vectors and 20 MiB per call; filterable metadata at most 2 KB; dimension 1 to 4,096; QueryVectors top-K at most 30 (changelog hint of larger pagination not verified) | documented; the service itself was denied in this account |
| DynamoDB BatchWriteItem | at most 25 items per call | documented |

## 4. API and runtime limits (configured)

Source: `config/scholarchain.conf` (config-v8) unless another file is named. Course values passed by Terraform are in `infra/terraform/README.md`.

| Limit | Value | Notes |
|---|---|---|
| Request body | `api.maxRequestBytes = 65536` | |
| Synchronous deadline | 15,000 ms in the file; 25,000 ms in the window-2 course values | a synchronous `POST /v1/query` not finished by then is queued and answered with HTTP 202 |
| Graph read timeout | 5,000 ms default; 12,000 ms in window 2 (also the Neptune client query timeout) | `docs/agent-runs/phase-14/human-gate.md`, "Pre-window-2 orders" |
| Per-token rate limit | `api.rateLimit.requestsPerMinutePerToken = 60`, burst 10; evidence-graph-api raised to 6,000 per minute for the load test | per task process |
| LLM run caps | `llm.runCaps.maxDollars = 1.00`, `maxCalls = 200`; hourly service budget 60 calls and 0.25 USD per process | `config/scholarchain.conf` |
| LLM output tokens | planner 1,500; synthesis 8,000; at most 30,000 input tokens per call | `config/scholarchain.conf` |
| ALB idle timeout | AWS default 60 s (not set in the tfvars) | `docs/agent-runs/phase-14/human-gate.md` ("Tuning facts") |
| Idempotency and jobs | records expire by TTL; QuerySession TTL 7 days | `modules/storage/README.md` |

## 5. Third-party service limits

| Provider | Limit used | Status |
|---|---|---|
| Anthropic API | model `claude-haiku-5-5`; spend bounded by the caps above; Billing reading USD 0.32 up to 2026-11-28, excluding the Phase 16 4c run | observed from the human's Billing console (`docs/agent-runs/phase-14/human-gate.md`, "Cost") |
| Voyage AI | model `voyage-4`, 1,024 dimensions; no charge (free allowance) | observed from the human's Billing record |
| Crossref REST API | polite pool via the `mailto` parameter (`CROSSREF_MAILTO`); documented rates: public 5, polite 10 requests per second | documented (`datasets/LICENSES.md`) |
| Local LLM (entity-resolution adjudication) | Ollama on a loopback address, model `qwen2.5:3b`, temperature 0 | configured and measured offline (`docs/evaluation.md`, group 1) |

## 6. Window time and cost bounds

| Item | Value | Source |
|---|---|---|
| Course budget | USD 25 | `docs/agent-runs/phase-14/human-gate.md` ("Cost") |
| AWS spend limit set by the human | raised to USD 400 after a forecast-based stop, then lowered to USD 100 (the minimum AWS allowed after raising; the USD 20 target was refused) | same, "Human operational actions" |
| Window length | window 1: 2026-11-25 17:46 to 2026-11-26 02:40 CST; window 2: 2026-11-29 16:05 to 20:36 CST | same |
