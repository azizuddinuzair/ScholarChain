# ScholarChain Terraform

Owner: `infra-engineer`. Agents author and plan this code; they never apply it. Apply happens
only through `scripts/deploy.sh` after human approval of a recorded plan checksum (Phase 14).

**Region: us-east-2** (resume 01 ruling R1). The organization policy denies every other Region
for this account, so `aws_region` defaults to `us-east-2` and the subnets use the zone-ID
allowlist `availability_zone_ids = ["use2-az1", "use2-az2"]`. The services receive the Region as
`AWS_REGION` (`scholarchain.storage.region` is environment-only, `ConfigKeys.StorageRegion`), and
the scripts read it from the `region` output. No other Region literal appears in this
configuration.

## Layout

| Path | Contents |
|---|---|
| `environments/course/` | The course environment: version pins, local backend, provider with default tags, variables for every switch and bound, module wiring, outputs, `course.tfvars.example` (no secrets) |
| `modules/network/` | VPC across two AZs (zone-ID allowlist), public and private subnets, internet gateway, no NAT gateway, S3 and DynamoDB gateway endpoints, security groups, VPC flow logs to the logs bucket |
| `modules/data/` | S3 buckets, DynamoDB tables, SQS jobs queue and dead-letter queue, ECR repositories, S3 Vectors (behind the switch, off by default) |
| `modules/iam/` | Per-service ECS execution and task roles, the one-off graph-loader task and execution roles, the Neptune loader role, EMR service role, EMR EC2 role and instance profile |
| `modules/neptune/` | Neptune subnet group, cluster and instance parameter groups, cluster, one instance, audit log group |
| `modules/ingress/` | Internet-facing ALB (access logs to the logs bucket), self-signed certificate imported into ACM, HTTPS listener with path routing, HTTP-to-HTTPS redirect, two IP target groups (health on `/readyz`) |
| `modules/compute/` | ECS cluster (Fargate, Container Insights, its performance log group), one log group, task definition, and service per application service, target-tracking auto scaling, and the one-off graph-loader task definition and log group (no service) |
| `modules/observability/` | Log metric filters, one CloudWatch dashboard, alarms, alarm SNS topic, AWS Budgets budget (behind `budgets_enabled`) |
| `modules/emr/` | EMR security configuration for the transient clusters |

## Versions

- Terraform `>= 1.17.0, < 1.18.0` (installed: 1.17.2).
- `hashicorp/aws` pinned to exactly `6.73.0` in every module, and `hashicorp/tls` to exactly
  `4.4.2` (environment and ingress module); `.terraform.lock.hcl` records the checksums and is
  committed.

## State

**Course window: local backend.** The environment lives for one bounded window (about 24 hours), is
operated by one human from one workstation, and is removed by `scripts/cleanup.sh` at the end. A
remote backend would need its own bucket created outside this configuration's lifecycle and adds
no concurrency benefit for one operator. The local state is gitignored (`*.tfstate*`) and holds
sensitive values (for example the self-signed ALB private key added in step 2). It is never
printed, copied into a report, or named on an agent command line. Plan files and logs go under
`target/terraform/`.

**Persistent environment (designed, not used):** a separate bootstrap stack creates an S3 state
bucket with versioning, SSE-S3, public access blocked, and a TLS-only bucket policy. Each
environment uses `backend "s3"` with its own key, `use_lockfile = true` (S3 native locking, no
DynamoDB lock table), and `encrypt = true`. Only the deployment identity can read or write the
state prefix.

## Tags

The provider's `default_tags` put `Course`, `Project`, `Environment`, `Owner`, `CostCenter`,
`ExpirationDate`, and `ManagedBy` on every taggable resource. Resources add `Name` and, where
needed, functional tags (for example `for-use-with-amazon-emr-managed-policies` on the subnets
and EMR security groups that the managed EMR service policy requires).

## Stateful resources: deletion settings and backups

`cleanup_mode` (default `false`) selects the deletion behavior. Persistent-environment defaults are
protective; the course tfvars sets `cleanup_mode = true` from the first apply, because the course
window is a one-day environment (repair 01 ruling R2). `deletion_protection` and
`neptune_skip_final_snapshot` override the derived values when set. The outputs `cleanup_mode` and
`stateful_safety` record the applied values for `scripts/cleanup.sh`.

| Resource | `cleanup_mode = false` (default) | `cleanup_mode = true` (course) | Backup |
|---|---|---|---|
| Neptune cluster | deletion protection on; final snapshot `<prefix>-neptune-final` taken on deletion | deletion protection off; no final snapshot | automated backups, 1-day retention (`neptune_backup_retention_days`); graph data is reproducible from the load files in the data bucket |
| DynamoDB tables (7) | deletion protection on | deletion protection off | point-in-time recovery on for every table; run ledger and caches are reproducible from batch outputs; idempotency and job records expire by TTL |
| S3 data, rag, logs buckets | `force_destroy = false` always: a non-empty bucket cannot be destroyed | same | none (data is reproducible from datasets and batch runs); logs expire after 14 days |
| S3 evidence bucket | `force_destroy = false` | same | versioning on; noncurrent versions expire after 90 days. `scripts/archive-evidence.sh` runs before cleanup and keeps a verified local copy outside the repository (default `~/scholarchain-evidence/<stamp>/`, SHA-256 per file in the committed `evidence/<stamp>/MANIFEST.tsv`); `scripts/cleanup.sh` empties this bucket only after it verifies that local copy again (repair 01 ruling R3) |
| SQS queues | no deletion protection exists | same | none (messages are transient; the dead-letter queue keeps failures 14 days) |
| ECR repositories | `force_delete = false`: a repository with images cannot be destroyed | `force_delete = true` | images are rebuilt from the tagged commit by `scripts/package.sh` |
| CloudWatch log groups (3 services, graph-loader, Container Insights performance, Neptune audit) | no deletion protection exists; destroyed with the environment | same | none; 7-day retention (`log_retention_days`). `scripts/archive-evidence.sh` exports what the evidence needs first. The Neptune audit and Container Insights groups would otherwise be created by AWS outside Terraform and survive the destroy; Terraform creates them first so they have a retention and are destroyed with the environment (repair 01 ruling R3) |
| S3 logs bucket contents (EMR logs, ALB access logs, VPC flow logs) | as the logs bucket above | same | none; expire after 14 days; `scripts/cleanup.sh` empties the bucket before destroy |
| ALB | deletion protection on | deletion protection off | none needed (no data) |
| ACM certificate and its private key | destroyed with the environment | same | none; a new self-signed key and certificate are generated on the next apply. The private key exists only in the local state |

Neptune instance class change (window repair 04, ruling R2). Switching
`neptune_preferred_instance_classes` between `db.t4g.medium` and `db.r6g.large` changes
`instance_class` on the one Neptune instance in place (the provider modifies it; no ForceNew).
The cluster, its storage volume, the subnet group, both parameter groups, the loader role
attachment, and the deletion settings above are unchanged, and graph data lives in the cluster
volume, so it survives the change. Because the module sets `apply_immediately = true`, the
instance restarts during the apply: Neptune is unavailable for several minutes (assumption,
verify in the window), so the services' readiness checks fail and graph queries error until it is
back. Change the class only when no bulk load job is running and before or after the load test,
never during it. A plan that shows a destroy or replacement of the instance or cluster is refused
at the gate. If the human reverts to `db.t4g.medium` after the load, it is the same in-place
update in reverse.

Stateless step 2 resources (ECS cluster, services, task definitions, target groups, listeners,
scaling policies, dashboard, alarms, SNS topic, metric filters, EMR security configuration) hold no
data and need no deletion setting. Superseded service revisions stay ACTIVE (`skip_destroy`) so
`scripts/rollback.sh` can use them; `scripts/cleanup.sh` deregisters them and then deletes every
INACTIVE revision of the project families.

`scripts/cleanup.sh` (human-invoked only) works in this order, and refuses (exit 3) before it
deletes anything if a check fails:

1. `--list` writes the inventory (Terraform addresses, project-tagged resources, active EMR
   clusters, ACTIVE task definition revisions, the window's SSM parameter names) and its SHA-256.
2. `--confirm <sha256>`: a SHA-256 that matches no inventory file exits 3 at once, also with
   `--dry-run` (ruling R1). The inventory must be unchanged, evidence archived after the newest run
   record (a missing record folder counts as no record), and no EMR cluster active.
3. Destroy safety (ruling R2): the applied outputs show `cleanup_mode = true` and the derived
   settings; the state shows deletion protection off and `skip_final_snapshot` on for Neptune,
   deletion protection off for every DynamoDB table and the ALB, and `force_delete` on for every ECR
   repository; read-only describe calls confirm deletion protection off on the Neptune cluster,
   every DynamoDB table and the ALB.
4. Evidence (ruling R3): every object in the evidence bucket is covered by a committed
   `evidence/<stamp>/MANIFEST.tsv`, and the local copy recorded in that stamp's `SUMMARY.txt`
   matches every SHA-256.
5. It empties the buckets (all versions), applies a shown destroy plan, deregisters and deletes the
   leftover task definition revisions, deletes the SSM parameters by name (values never read),
   and writes the after inventory with "S3 copy removed at cleanup; local copy verified" and the
   times.

No AWS resource of the environment survives. Remaining account-level traces that are not resources
and cost nothing: terminated EMR clusters stay listed for about two months, CloudWatch metric
history expires on its own, and the service-linked roles AWS created on first use stay (shared by
the account). Repeating a destroy with `cleanup_mode = false` is refused by step 3.

## Encryption

AWS-managed keys only (no customer-managed KMS key: its deletion needs a 7-day wait and the guard
blocks key deletion).

- At rest: S3 SSE-S3 (AES256) on every bucket; DynamoDB default encryption (AWS-owned key);
  Neptune `storage_encrypted` (aws/rds); SQS-managed SSE; ECR AES256; S3 Vectors SSE-S3 when on;
  CloudWatch Logs default encryption; Fargate task storage encrypted by AWS; EMRFS SSE-S3 through
  the EMR security configuration; SSM SecureString with aws/ssm.
- In transit: TLS-only bucket and queue policies (`aws:SecureTransport`); Neptune accepts
  HTTPS/TLS only on engine versions from 1.0.4.0 on (assumption, verify); HTTPS ALB listener
  (`ELBSecurityPolicy-TLS13-1-2-2021-06`) with a self-signed certificate and an HTTP-to-HTTPS 301
  redirect. TLS terminates at the ALB; ALB-to-task traffic is HTTP inside the VPC, on the task port
  only, from the ALB security group only.
- Not encrypted, by design:
  - The alarm SNS topic. CloudWatch alarms cannot publish to a topic encrypted with the
    AWS-managed `aws/sns` key, and customer-managed keys are excluded. Notifications carry alarm
    names and values only.
  - EMR local disks. EMR local-disk encryption needs a customer-managed key or a custom provider.
    The nodes' EBS volumes are encrypted only if the account's EBS encryption-by-default setting
    is on, which the human checks in the window.
  - EMR in-transit encryption (accepted risk, resume 01). It needs TLS certificates with their
    private key as a PEM bundle in S3 or from a custom provider, which would put key material in S3
    or source. With the default multi-node shape (1 primary + 2 core, ruling R3), node-to-node
    traffic (HDFS block transfer, YARN, Spark shuffle) is therefore not encrypted. It stays inside
    the VPC, between the EMR-managed security groups in one subnet, for the hours of a transient
    cluster, and carries only the public DBLP slice and data derived from it. EMRFS and EMR
    service calls use HTTPS, and the buckets deny non-TLS requests.

## Self-signed certificate (no domain)

`tls_private_key` and `tls_self_signed_cert` generate an RSA 2048 key and a certificate (CN
`<prefix>-alb`, SAN the ALB DNS name, 720 hours), which `aws_acm_certificate` imports. The private
key is a sensitive value: it appears as `(sensitive value)` in plan output, is never an output, and
exists only in the local state file. Clients call `https://<alb_dns_name>` with `curl -k`. A
persistent environment would use a real domain with an ACM-issued certificate instead.

## Network

No NAT gateway. ECS tasks run in the public subnets with public IPs so they can reach ECR,
CloudWatch Logs, SQS, SSM, and the LLM and embedding APIs; their security groups accept traffic
only from the ALB security group (job-worker accepts none). The ALB accepts 443 and 80 only from
`allowed_ingress_cidrs`, which has no default and refuses `0.0.0.0/0`. Neptune sits in the private
subnets (no internet route) and accepts port 8182 only from the three service security groups and
the two EMR security groups. S3 and DynamoDB gateway endpoints serve both route tables. The
transient EMR nodes run in a public subnet (EMR needs an outbound path to its service without a
NAT gateway); EMR manages the rules of its own security groups, including primary-to-core
traffic in multi-node mode.

Security-group egress (Phase 14 window repair 02 audit). Security groups are stateful, so replies
to accepted inbound connections need no egress rule; only connections a component opens itself
do. Destinations on `0.0.0.0/0` are public AWS or third-party endpoints with no fixed addresses
(no NAT gateway, no interface endpoints).

| Group | Egress | Why |
|---|---|---|
| `<prefix>-alb` | TCP task port to the query-api and evidence-graph-api groups | forwarding and `/readyz` health checks (`traffic-port`) |
| `<prefix>-query-api`, `<prefix>-evidence-graph-api`, `<prefix>-job-worker` | TCP 443 to `0.0.0.0/0`; TCP 8182 to the Neptune group | ECR (and its S3 layers), CloudWatch Logs, SSM, SQS, S3 and DynamoDB (through the gateway endpoints, whose prefix-list ranges the rule covers), Anthropic and Voyage APIs; Neptune queries |
| `<prefix>-graph-loader` | TCP 443 to `0.0.0.0/0`; TCP 8182 to the Neptune group | public ECR image pull, CloudWatch Logs; Neptune loader API |
| `<prefix>-neptune` | TCP 443 to the Region's S3 managed prefix list (data source `aws_prefix_list`, name `com.amazonaws.<region>.s3`) | bulk-load file reads through the S3 gateway endpoint (added by repair 02; before it the group had no egress and `POST /loader` timed out) |
| `<prefix>-emr-primary`, `<prefix>-emr-core` | all traffic to `0.0.0.0/0` | EMR's documented default for its managed groups: EMR service, S3, EMR software buckets, CloudWatch, node-to-node, Neptune |
| default security group | none | unused |

The two Availability Zones are chosen by zone ID (`availability_zone_ids`, a `zone-id` filter on
the data source), so the set never grows when AWS adds a zone, and the plan fails if a listed
zone is not available. VPC flow logs record all traffic (10-minute aggregation) to the logs
bucket under `vpc-flow-logs/`, delivered by `delivery.logs.amazonaws.com` (no IAM role, no
CloudWatch Logs ingestion).

## Compute and ingress

- **Cluster.** One ECS cluster (`<prefix>`), Fargate only, Container Insights on.
- **Services.** Three services (`query-api`, `evidence-graph-api`, `job-worker`). Each starts with
  1 task, uses rolling deployment (100 % minimum healthy, 200 % maximum), and has the deployment
  circuit breaker with automatic rollback. After creation, auto scaling owns the desired count
  (Terraform ignores it). 200 % is the smallest maximum that lets a one-task service roll, because
  ECS rounds the maximum down.
- **Tasks.** Each task runs in the public subnets with a public IP and its own security group. It
  uses x86_64 and the image `<ECR repository URL>:<Git SHA>`. The root file system is read-only;
  `/tmp` is a writable task volume.
- **Task sizes** (`fargate_services`):

  | Service | Task size | Tasks | Heap |
  |---|---|---|---|
  | query-api | 0.5 vCPU, 2048 MiB | 1 to 2 | 1536 MiB |
  | evidence-graph-api | 0.25 vCPU, 2048 MiB | 1 to 4 | 1536 MiB |
  | job-worker | 0.25 vCPU, 2048 MiB | 1 to 2 | 1536 MiB |

  The heap is `-XX:MaxRAMPercentage=75` through `JAVA_TOOL_OPTIONS`, not a hardcoded `-Xmx`.
- **Fargate quota (resume 01 ruling R2).** The us-east-2 on-demand Fargate quota is 4 vCPU
  (`fargate_vcpu_quota = 4`). At maximum scale the tasks use 2.5 vCPU. Two variable validations
  enforce the quota: the sum of `max_tasks x cpu` is at most the quota, and that sum plus the
  largest single service at its maximum (the extra copy a 200 % rolling deployment can start) is
  also at most the quota: 2.5 + 1.0 = 3.5 vCPU. So a rolling deploy of any one service, even at
  maximum scale, stays within 4 vCPU. Deploying all three services at once at maximum scale could
  reach 5 vCPU; `scripts/deploy.sh` deploys at baseline (scale-out happens only during the load
  test, ruling R5), where all three rolling at once need 2.0 vCPU. The `fargate_bounds` output
  shows the totals.
- **Scaling.** Target tracking on average CPU (60 %) for every service. The two API services also
  track ALB requests per target per minute: query-api 30, evidence-graph-api 300. Scale-out
  cooldown is 60 s and scale-in cooldown 120 s, and the target deregistration delay is 30 s, so
  scale-in is visible within the window. evidence-graph-api is the elasticity subject, because its
  routes never call the LLM.
- **ALB routing** (HTTPS 443):

  | Path | Service |
  |---|---|
  | `/v1/query*`, `/v1/jobs*`, `/v1/explain*`, `/v1/queries*` | query-api |
  | `/v1/evidence*`, `/v1/graph*` | evidence-graph-api |
  | `/healthz`, `/readyz`, `/metrics` | query-api, or evidence-graph-api with header `X-ScholarChain-Service: evidence-graph-api` |
  | anything else | fixed 404 |

  Target health is `GET /readyz`, 200 only, with a 180 s grace period for start-up loading.
  job-worker has no ingress.

### Image contract for the Dockerfiles (Phase 13 step 3)

- **Entrypoint.** The image ENTRYPOINT starts its service's main class, for example
  `java -cp <jar> scholarchain.services.queryapi.QueryApiMain`, with no CMD arguments. The task
  definitions pass `--cap-dollars <d> --cap-calls <n>` as the ECS `command` to query-api and
  job-worker; ECS appends these to the entrypoint. evidence-graph-api gets no command, because it
  takes no arguments.
- **Writes.** The container writes only under `/tmp`, because the root file system is read-only.
  `SCHOLARCHAIN_RUNTIME_OUTPUT_ROOT=/tmp/scholarchain/runtime` is set.
- **Working directory.** It must contain `config/scholarchain.conf`, which is loaded from a
  relative path, and must not be `/tmp`.
- **Heap.** The task definition sets `JAVA_TOOL_OPTIONS`. An image default of the same option is
  overridden.

### Service environment

The task definitions set the switch variables in the table below, and also these:

- `SCHOLARCHAIN_ENVIRONMENT`, `AWS_REGION`, `SCHOLARCHAIN_API_BIND_HOST=0.0.0.0`, and the three port
  variables;
- the four bucket variables, `SCHOLARCHAIN_NEPTUNE_ENDPOINT` and `_PORT`, and the seven DynamoDB
  table variables;
- `SCHOLARCHAIN_VECTOR_SUBSET_SOURCE=s3` and `SCHOLARCHAIN_VECTOR_SUBSET_S3_KEY`;
- `SCHOLARCHAIN_RUNTIME_OUTPUT_ROOT` and `JAVA_TOOL_OPTIONS`.

query-api and job-worker also get `SCHOLARCHAIN_LLM_MODEL_ID`, `SCHOLARCHAIN_EMBEDDING_MODEL_ID`
(the paid-call confirmation), and the two queue names. job-worker also gets
`SCHOLARCHAIN_JOBS_RECEIVE_WAIT_SECONDS=20`.

evidence-graph-api alone also gets `SCHOLARCHAIN_API_RATE_LIMIT_PER_MINUTE`, from the variable
`evidence_graph_api_rate_limit_per_minute` (course default 6000; Phase 14 pre-flight ruling R2).
This is the environment override of `api.rateLimit.requestsPerMinutePerToken` in
`config/scholarchain.conf`, raised for the load test. The limiter is per task process. query-api
gets no override and keeps the config default and its LLM budget. Changing the variable changes
only the evidence-graph-api task definition, which gets a new revision.

All three services also get four timeout and pool overrides (Phase 14 timeout prep, from the
repair01-R4 report). The compute module adds them through its `runtime_tuning` input. All three get
all four, because every service runs the config startup cross-checks.

| Variable | Environment variable | Config key | Default (= config) | Window-2 suggestion | Validation |
|---|---|---|---|---|---|
| `retrieval_graph_timeout_ms` | `SCHOLARCHAIN_RETRIEVAL_GRAPH_TIMEOUT_MS` | `retrieval.graphTimeoutMs` | `5000` | `12000` | 1000..30000; at most `neptune_client_query_timeout_ms` and `api_synchronous_deadline_ms` |
| `neptune_client_query_timeout_ms` | `SCHOLARCHAIN_NEPTUNE_QUERY_TIMEOUT_MS` | `storage.neptune.queryTimeoutMs` | `5000` | `12000` | 1000..30000; at most `api_synchronous_deadline_ms` and the server-side `neptune_query_timeout_ms` (default 20000) |
| `api_synchronous_deadline_ms` | `SCHOLARCHAIN_SYNCHRONOUS_DEADLINE_MS` | `api.synchronousDeadlineMs` | `15000` | `25000` | 5000..50000; below `alb_idle_timeout_seconds` x 1000 |
| `api_max_threads` | `SCHOLARCHAIN_API_MAX_THREADS` | `api.threadPool.maxThreads` | `16` | unchanged | 4..64 |

- **Two graph timeouts.** `retrieval_graph_timeout_ms` is the outer wait per graph call.
  `neptune_client_query_timeout_ms` is the Neptune client timeout per query. It is not the existing
  `neptune_query_timeout_ms`, which sets the server-side DB parameter `neptune_query_timeout`. The T5 shortest-path search
  runs all its depths inside one such budget. The services refuse to start if the outer value is
  above the inner value or above the deadline, so the variable validations refuse that plan too.
  To lengthen reads, raise both timeouts together (the window-2 suggestion uses 12000 for both).
- **The deadline is the 202 threshold.** A synchronous query not finished by the deadline is
  handed to a job and answered with 202. The deadline must stay below the ALB idle timeout
  (`alb_idle_timeout_seconds`, default 60 s). A deadline at or above it could let the ALB close the
  request before the handoff.
- **`api_max_threads` is not graph-only.** It also sizes the store, vector, workflow and HTTP pools.
  The queue length (`api.threadPool.maxQueuedRequests`, 64) is not exposed.
- **First apply after this change.** Unchanged values keep today's behaviour. The container
  environment still gains four entries, so the first plan after this change shows a new task
  definition revision for each of the three services and a rolling service update. Changing any of
  these values later does the same. No image rebuild is needed.

Secrets are injected by ECS from SSM by ARN:

- query-api and job-worker: Anthropic key, Voyage key, API token;
- evidence-graph-api: API token only.

No loader role ARN is passed: the services only read the graph.

## Observability

- **Dashboard `<prefix>`.**
  - ECS: CPU, memory, and running and desired tasks per service.
  - ALB: requests (total and per target), target response time p50, p95 and p99, target and ELB
    5xx, and healthy targets.
  - SQS: jobs queue depth, messages in flight, age of the oldest message, and DLQ depth.
  - DynamoDB: consumed read and write capacity, and throttle events per table.
  - Neptune: CPU, CPU credits, requests/s, client and server errors/s, and pending requests.
  - EMR: metrics found by a `SEARCH` over `AWS/ElasticMapReduce`, shown only while a cluster
    exists.
  - Log-derived metrics and an alarm panel.
- **Log metric filters** (namespace `ScholarChain/<environment>`, dimension `Service`). They read
  the JSON log events:
  - `workflow`: WorkflowAnswers, Abstentions, VerifiedClaims, LabelledClaims (partially supported),
    and RemovedClaims (unsupported or conflicting);
  - `workflow-failed` and `workflow-exception`: WorkflowFailures;
  - `llm-disabled`: LlmDisabled;
  - `request` with status >= 500: Requests5xx.

  LLM call and token counts are not in the logs today. They are only in each service's
  `GET /metrics` (`llm.calls`, `llm.inputTokens`, `llm.outputTokens`), so no filter exists for
  them.
- **Audit and access logs (resume 01, checkov fixes).** ALB access logs go to the logs bucket under
  `alb/`; VPC flow logs under `vpc-flow-logs/`; both expire after 14 days. The Neptune audit log
  (`neptune_enable_audit_log = 1`) is exported to the log group
  `/aws/neptune/<prefix>-neptune/audit` with 7-day retention, which Terraform creates.
- **Alarms** (SNS topic `<prefix>-alarms`, with optional e-mail subscriptions):
  - ALB 5xx rate above 5 % in 2 of 3 minutes, when there are at least 5 requests a minute;
  - jobs DLQ depth above 0;
  - per service, running tasks below desired for 5 minutes.

  When `budgets_enabled`, an AWS Budgets monthly cost budget of $20 sends e-mails at $10, $15 and
  $20 actual spend, and when forecast spend passes 100 %.

## EMR cluster shape (transient clusters)

Terraform defines no cluster. `scripts/run-bounded-pipeline.sh` creates transient clusters from
the `emr` output, with auto-termination after the last step and an idle-timeout auto-termination
policy (`emr_idle_timeout_seconds`).

Cluster tags are the `default_tags` output (which includes `ManagedBy`) plus the script's own
tags; its provenance tag is `LaunchedBy=scripts/run-bounded-pipeline.sh`, never a second
`ManagedBy`, because EMR rejects RunJobFlow when two tags share a key (window repair 03, R3). The
script refuses to call the CLI if any key repeats, and `--dry-run` prints the final tag list.

Two EMR releases (amendment 8, `docs/agents.md` decision 22; Phase 14 pre-flight ruling R1):

- The Hadoop half runs on `hadoop_release_label` with `Applications=Hadoop`. Its one step runs the
  D68 `PipelineDriver` with the user classpath first (`HADOOP_USER_CLASSPATH_FIRST=true` for the
  driver JVM, `-D mapreduce.job.user.classpath.first=true` for the tasks), so the Scala libraries
  bundled in the job jar win over anything on the cluster.
- The Spark half runs on `spark_release_label` with `Applications=Spark`. Its first step is the D71
  spark-submit with an uncompressed event log on the cluster's HDFS. A second step copies the
  event logs to `<emr log prefix><label>-spark/spark-events/` before auto-termination. The script
  then downloads them and writes `stage-metrics.tsv`.
- The two clusters never run at the same time, because the EC2 quota is 8 vCPU. The Hadoop cluster
  terminates before the Spark cluster is created, and the script refuses to create a cluster while
  any EMR cluster in the Region is active. `--hadoop-only` and `--spark-only` run one half.
- The two variables, with their defaults and validations in `variables.tf`, are the only place in
  `infra/` and `scripts/` that names a release label. The script reads them from the `emr` output
  (`hadoop_release_label`, `spark_release_label`).
- The run record `target/pipeline/<label>/run-record.txt` has one section per half, with keys
  prefixed `hadoop_` and `spark_`: cluster ID, name, release, applications, shape, final state,
  cluster timeline, step states with step start and end times, run IDs, outputs, log URI, and start
  and end times.

Both clusters use the same shape. It follows the `emr_mode` switch (resume 01 ruling R3), with
on-demand instances only:

| `emr_mode` | Shape | vCPU | Variables |
|---|---|---|---|
| `multi-node` (default) | 1 primary + 2 core, all `m5.large` | 6 of the 8 vCPU EC2 quota | `emr_primary_instance_type`, `emr_core_instance_type`, `emr_core_instance_count` (1..3) |
| `single-node` (fallback) | one `m5.xlarge` | 4 | `emr_single_node_instance_type` |

A variable validation checks the selected shape against `ec2_vcpu_quota` (default 8, the
us-east-2 on-demand standard quota). The `emr` output gives `primary_instance_type`,
`core_instance_type` (null in single-node mode), `core_instance_count`, `total_vcpus`, and
`market = ON_DEMAND`, together with the roles, security configuration, subnet, security groups,
log URI and bucket prefixes. EMR logs go to the logs bucket under `emr-logs/`.

## Workflow: SQS instead of Step Functions

query-api enqueues a job message on the SQS jobs queue; job-worker long-polls it (20 s), runs the
workflow, and records the job; after `jobs_max_receives` deliveries a message moves to the
dead-letter queue, which job-worker drains to mark jobs FAILED. This covers the one asynchronous
workflow the services have with one queue and the existing worker, so Step Functions and
EventBridge would add resources and IAM surface without adding behavior.

## Neptune instance class

The smallest Neptune classes are the burstable `db.t4g.medium` and `db.t3.medium` (2 vCPU,
4 GiB). `db.t4g.medium` is preferred for its lower hourly price (assumption, verify in the Neptune
pricing page); the plan-time data source `aws_neptune_orderable_db_instance` picks the first class
that the pinned engine version (`1.4.5.0`, checked by `aws_neptune_engine_version`) offers in the
Region, and fails the plan if neither is orderable.

**Load-time sizing: `db.r6g.large` (Phase 14 window repair 04, ruling R1).** The window's bulk
load failed with `OUT_OF_MEMORY_ERROR` on `neptune/nodes/ResearcherMetrics/part-00000.csv`
(77 MB, 153,168 rows, 26 columns) on `db.t4g.medium` (4 GiB), at `--parallelism MEDIUM` and again
at `LOW` with `--mode RESUME`, and AWS advises against bulk loads on burstable t classes. The
variable validation therefore also allows `db.r6g.large` (2 vCPU, 16 GiB, memory-optimized,
about $0.35/hour versus about $0.09 for `db.t4g.medium`; assumption, verify in the Neptune pricing
page). It is load-time sizing for the bounded course window only; the default stays
`["db.t4g.medium", "db.t3.medium"]`, and no other class is allowed. The human selects it in the
gitignored `course.tfvars` with `neptune_preferred_instance_classes = ["db.r6g.large"]` and goes
through `scripts/plan.sh` and `scripts/deploy.sh` as usual. The plan must show exactly one in-place
update (`~`) of `module.neptune.aws_neptune_cluster_instance.this`, changing only
`instance_class`, with 0 to destroy and 0 to replace; any other result is refused at the gate.
Teardown by `scripts/cleanup.sh` follows the window as before.

## IAM summary

| Role | Trusted by | Grants |
|---|---|---|
| `<prefix>-<service>-execution` (x3) | ecs-tasks | pull its own ECR repository (`ecr:GetAuthorizationToken` needs `*`), write its own log group, `ssm:GetParameters` on only the parameters it needs (evidence-graph-api: API token only) |
| `<prefix>-query-api-task` | ecs-tasks | idempotency and jobs tables GetItem/PutItem; QuerySession and EvidenceBundle read and write; SendMessage to the jobs queue; queue attribute reads; RAG bucket read; Neptune `connect` and `ReadDataViaQuery` |
| `<prefix>-job-worker-task` | ecs-tasks | same tables; receive and delete on the jobs queue and dead-letter queue; RAG bucket read; Neptune read-only |
| `<prefix>-evidence-graph-api-task` | ecs-tasks | QuerySession and EvidenceBundle read only; RAG bucket read (subset manifest); Neptune read-only |
| `<prefix>-neptune-load-task` (graph-loader task role) | ecs-tasks | Neptune `connect`, `StartLoaderJob`, `GetLoaderJobStatus` on the cluster only (repair 01 ruling R4: no S3, no DynamoDB) |
| `<prefix>-graph-loader-execution` | ecs-tasks | write the graph-loader log group only (the public ECR image needs no ECR permission; no SSM parameter) |
| `<prefix>-neptune-loader` | rds (Neptune) | read only the load-file prefix of the data bucket |
| `<prefix>-emr-service` | elasticmapreduce | AWS-managed `AmazonEMRServicePolicy_v2` (tag-scoped); PassRole for the EMR EC2 role only (unchanged for multi-node) |
| `<prefix>-emr-ec2` (instance profile) | ec2 | read `raw/`, `artifacts/`, `er-decisions/`, `hadoop/`, `graph/`; write `hadoop/` and `graph/`; write the EMR log prefix; read the Region's AWS-owned EMR software buckets; read-only EMR describe and list on clusters in the account |

Conditional grants: `bedrock:InvokeModel` on the configured model only when `llm_provider =
bedrock`; `s3vectors:QueryVectors` and `GetVectors` only when `vector_backend = s3vectors`.

Logs bucket policy (resource policy, resume 01): besides the TLS-only deny, it allows
`s3:PutObject` under `alb/AWSLogs/<account>/` to the Region's Elastic Load Balancing account
(from the `aws_elb_service_account` data source, no literal account) and to
`logdelivery.elasticloadbalancing.amazonaws.com`, and allows `s3:PutObject` under
`vpc-flow-logs/AWSLogs/<account>/` plus `s3:GetBucketAcl` on the bucket to
`delivery.logs.amazonaws.com`, only for sources in this account (`aws:SourceAccount`) and Region
(`aws:SourceArn`). No principal can read the logs through these statements.

Step 2 adds no IAM role or policy. On first use, AWS creates these service-linked roles in the
account, outside Terraform: `AWSServiceRoleForECS`,
`AWSServiceRoleForApplicationAutoScaling_ECSService`, and `AWSServiceRoleForElasticLoadBalancing`
(if they do not exist yet). The bootstrap identity is allowed to create them.

## Switches and service environment names

Every switch is a variable; its value reaches the services as the environment variable that
`config/scholarchain.conf` (config-v8) names:

| Variable | Environment variable | Course value |
|---|---|---|
| `vector_backend` | `SCHOLARCHAIN_VECTOR_BACKEND` | `inprocess` (final; S3 Vectors denied by SCP) |
| `llm_provider` | `SCHOLARCHAIN_LLM_PROVIDER` | `anthropic` |
| `embedding_provider` | `SCHOLARCHAIN_QUERY_EMBEDDING_PROVIDER` | `voyage` |
| `emr_mode` | `SCHOLARCHAIN_EMR_MODE` | `multi-node` |
| `budgets_enabled` | `SCHOLARCHAIN_BUDGETS_ENABLED` | `false` |
| `graph_backend` | `SCHOLARCHAIN_GRAPH_BACKEND` | `neptune` |
| `stores` | `SCHOLARCHAIN_STORES` | `aws` |
| `queue` | `SCHOLARCHAIN_QUEUE` | `sqs` |
| `jobs_receive_wait_seconds` | `SCHOLARCHAIN_JOBS_RECEIVE_WAIT_SECONDS` (job-worker) | `20` |
| `jobs_visibility_timeout_seconds` | `SCHOLARCHAIN_JOBS_VISIBILITY_TIMEOUT_SECONDS` | `300` |
| `jobs_max_receives` | `SCHOLARCHAIN_JOBS_MAX_RECEIVES` | `3` |

Resource names reach the services through `AWS_REGION`, `SCHOLARCHAIN_RAW_BUCKET`,
`SCHOLARCHAIN_CURATED_BUCKET`, `SCHOLARCHAIN_GRAPH_BUCKET` (all the data bucket),
`SCHOLARCHAIN_RAG_BUCKET`, `SCHOLARCHAIN_NEPTUNE_ENDPOINT`, `SCHOLARCHAIN_NEPTUNE_LOADER_ROLE_ARN`,
the seven `SCHOLARCHAIN_DYNAMODB_*_TABLE` variables, `SCHOLARCHAIN_JOBS_QUEUE_NAME`, and
`SCHOLARCHAIN_JOBS_DEAD_LETTER_QUEUE_NAME`. Secrets reach them as `SCHOLARCHAIN_ANTHROPIC_API_KEY`,
`SCHOLARCHAIN_VOYAGE_API_KEY`, and `SCHOLARCHAIN_API_TOKEN` from SSM SecureString parameters
referenced by name.

## Commands (agents run only the non-mutating ones)

```text
cd infra/terraform/environments/course
terraform fmt -check -recursive ../..
terraform init -input=false
terraform validate
terraform plan -var-file=course.tfvars -out=../../../../target/terraform/course.tfplan   # read-only AWS calls
terraform show -no-color ../../../../target/terraform/course.tfplan > ../../../../target/terraform/course-plan.txt
```

`terraform plan` needs AWS credentials for its read-only calls (caller identity, Region,
Availability Zones, Neptune engine version and orderable instance, ELB service account). The
human runs it (resume 01 ruling R4) in their own shell with the bootstrap profile, and it is
recorded as human-run evidence at the gate. The agent shell holds no AWS credentials, and agents
never list or inspect credential locations.

## Scripts and the window workflow (Phase 13)

Every script under `scripts/` uses bash strict mode, prints `[<script>] STEP NN:` markers, takes
`--help` and `--dry-run` (prints every command and exits 0 without calling AWS, Docker, Terraform
or sbt), wraps each AWS call in `timeout` with CLI connect and read timeouts, retries only
idempotent reads and uploads, masks account IDs to the last four digits in output and records,
and never prints a secret. The dry-run guard functions in `scripts/lib/common.sh` catch only
direct `aws`, `docker`, `curl`, `sbt` or `terraform` calls from a script body; a call through
`timeout` or `sc_retry` runs the real program, so every dry-run path goes through `sc_run`,
`sc_aws` or `sc_aws_capture`, or checks `SC_DRY_RUN` itself (review m2). One deliberate exception
to "exits 0": `cleanup.sh --confirm <sha256> --dry-run` exits 3 when the SHA-256 matches no
inventory file (repair 01 ruling R1). The Region comes from the `region` output or `--region` (ruling R1);
`plan.sh` reads `aws_region` from the variables file and checks it against the plan. Shared
helpers and the exit-code convention are in `scripts/lib/common.sh`.

| Order | Command | What it changes |
|---|---|---|
| 1 | `scripts/plan.sh --stage registries` | nothing (records a plan that creates only the ECR repositories) |
| 2 | `scripts/deploy.sh --approved-plan-sha256 <sha>` | applies that plan |
| 3 | `scripts/package.sh --push` | builds the jars and images, pushes `<repo>:<git sha>`, writes `target/release/<sha>/image-tags.tfvars.json` |
| 4 | `scripts/plan.sh` | nothing (full plan with the pushed image tags; refuses placeholder tags unless `--allow-placeholder-images`) |
| 5 | `scripts/deploy.sh --approved-plan-sha256 <sha>` | applies exactly the recorded plan (clean tree, plan commit = HEAD, checksum match, same account and Region, services at baseline), waits for ECS |
| 6 | `scripts/load-graph.sh` | uploads the Phase 7 Neptune load files to `<load prefix>run_id=<hex>/neptune/`, runs the one-off graph-loader task (nodes job, then relationships job), records the load IDs, counts and status under `target/release/graph-load-<stamp>/` |
| 7 | `scripts/smoke-test.sh` | one live query (see the script header) |
| 8 | `scripts/run-bounded-pipeline.sh --works 10000 --er-run-id <hex>` | uploads inputs, then runs a transient Hadoop cluster (`hadoop_release_label`) and after it terminates a transient Spark cluster (`spark_release_label`), both in the `emr_mode` shape; `--hadoop-only` or `--spark-only` runs one half |
| 9 | `scripts/run-experiment.sh --manifest experiments/...` | runs one experiment-engineer manifest |
| 10 | `scripts/archive-evidence.sh` | writes `evidence/<stamp>/` manifests, uploads bulk evidence, downloads a verified local copy outside the repository |
| 11 | `scripts/cleanup.sh --list`, then `--confirm <inventory sha256>` | after the safety and evidence checks, empties the buckets, destroys the environment, deletes leftover task definition revisions and the SSM parameters (human invocation only) |
| any | `scripts/rollback.sh --approved-by-human <name>` | redeploys the previous recorded task definition revisions |

Notes:

- Task definitions use `skip_destroy = true`, so a replaced revision stays ACTIVE for
  `rollback.sh`; `cleanup.sh` deregisters the leftovers after the destroy. After a rollback the
  Terraform state still names the newer revisions; fix forward with a new plan.
- `deploy.sh` refuses while any service runs above `min_tasks`. At baseline every service rolling
  at once needs at most 2.0 vCPU of the 4 vCPU Fargate quota (ruling R2).
- `run-bounded-pipeline.sh` uploads a prepared DBLP slice
  (`datasets/downloads/dblp/release-<date>/slices/dblp-<date>-works-<N>.xml`); no slicing tool
  exists yet (dataset-engineer). The Spark step needs the ER decisions run in
  `er-decisions/run=<hex>/` (ER runs locally against loopback Ollama), and its Hadoop run ID must
  be the one the EMR Hadoop step computes (same code version and inputs).
- `cleanup.sh` empties the evidence bucket as well, but only after it verifies the local copy
  that `archive-evidence.sh` downloaded (repair 01 ruling R3). The graded evidence is the
  committed `evidence/<stamp>/` manifests and the demo video; the local copy keeps the bulk files.
- `load-graph.sh` uses the Phase 7 loader options (openCypher, fail on error, queued requests,
  user-provided relationship IDs). Window repair 03 (R5) made mode and parallelism flags that apply
  to both the node and edge jobs: `--parallelism LOW|MEDIUM|HIGH` (default LOW, the safe value for
  the db.t4g.medium instance; MEDIUM ended the window's first node load with
  `OUT_OF_MEMORY_ERROR`, and LOW with RESUME failed the same way, which led to the `db.r6g.large`
load-time sizing of window repair 04, see "Neptune instance class") and `--mode NEW|RESUME` (default NEW; RESUME retries only the failed or
  unloaded files of the previous load from the same source, as Neptune recommends after such an
  error). `--dry-run` prints the final `start-loader-job` commands. The graph-loader task (0.25 vCPU)
  plus every service at maximum during a rolling deploy is 3.75 vCPU of the 4 vCPU quota (variable
  validation); the script also checks the services' current tasks before it starts the task.
- Window repair 05: `load-graph.sh` accepts only a load-files manifest whose
  `contractVersions.neptune-load` is exactly `neptune-load-v2`. That contract uses openCypher
  scalar header types only, and `Researcher.nameKeys` is one `;`-joined String. The script refuses
  `neptune-load-v1` runs, because their `nameKeys:String[]` header fails the openCypher loader with
  "Array is not supported in opencypher". Every other check is unchanged. The regenerated run
  lives under a fresh local root, so pass it with `--run-dir`, for example
  `--run-dir target/load-v2/run=<hex>`. The S3 destination `<load prefix>run_id=<hex>/` depends
  only on the graph run hex. A v2 run with the same graph run ID therefore uploads to the same
  prefix as the earlier v1 upload and overwrites objects with the same key; the uploaded object
  count check fails if any v1-only key remains.
- `scripts/emr-smoke-run.sh` (Phase 4, dry-run only) is superseded by `run-bounded-pipeline.sh`
  and kept as a record.

## Human actions in the window

1. Copy `course.tfvars.example` to the gitignored `course.tfvars` and set these values:
   - `aws_region = "us-east-2"` and `availability_zone_ids` (keep the defaults unless a listed zone
     is unavailable; the plan fails if one is);
   - the tag values, `bucket_name_suffix`, and `allowed_ingress_cidrs` (the client's /32);
   - `vector_subset_s3_key`, `image_tags` (from `scripts/package.sh`), and optionally
     `alert_email_addresses`;
   - `budgets_enabled = true`, only if the Budgets API works for the account.
2. Create the three SSM SecureString parameters with the `aws/ssm` key, under the names in
   `ssm_parameter_names`.
3. Create the ECR repositories (`scripts/plan.sh --stage registries`, review, `scripts/deploy.sh`),
   build and push the images (`scripts/package.sh --push`), then plan, review, and apply through
   `scripts/plan.sh` and `scripts/deploy.sh` (see "Scripts and the window workflow").
4. Upload the vector subset snapshot and the RAG texts to the RAG bucket.
5. Run `scripts/load-graph.sh` (after the deploy, before the smoke test): it uploads the Phase 7
   load files (neptune-load-v2; pass `--run-dir` when they are not the only run under
   `target/load/`) and runs the bulk load from inside the VPC through the graph-loader task. Before the
   window, check that the `graph_loader_image` tag exists in the public ECR gallery.
6. Confirm the SNS e-mail subscriptions, and check whether the account's EBS
   encryption-by-default setting is on in us-east-2 (EMR local disks).
7. Run the EMR pipeline once in the default multi-node shape (6 vCPU); a rerun should use
   `emr_mode = single-node` to stay within the $12 window (see the cost estimate). The Hadoop and
   Spark clusters of one run follow each other, so they add one extra cluster start-up (about
   10 to 15 minutes of node time, an assumption) over a single cluster. Window cost rule (Phase 14
   pre-flight R6): the 50,000-work runs happen only if the running window estimate is under $9 at
   that time. This is a human decision, not a check in the script.

## Window cost estimate (us-east-2)

Every price below is an assumption: verify it on the AWS pricing pages. The estimate covers one
24-hour window in us-east-2 (resume 01 ruling R5). EMR runs for about 4 hours in the default
multi-node shape. Fargate runs at baseline except during the load test (under one hour at
maximum scale). The hourly prices are assumed list prices for us-east-2 (assumption, verify in the
AWS pricing pages).

| Resource | Hourly (assumption) | 24-hour window |
|---|---|---|
| Neptune db.t4g.medium (db.t3.medium price as upper bound), 1 instance | <= $0.098 | $2.35 |
| (load-time sizing, window repair 04) Neptune db.r6g.large instead of db.t4g.medium | about $0.35 (about +$0.26 over db.t4g.medium) | +$0.26 per hour on db.r6g.large; about +$6.24 if kept all 24 h |
| Neptune storage, I/O, backup (about 1 GB) | | $0.05 |
| Neptune audit log ingestion (about 0.1 GB at $0.50/GB) | | $0.05 |
| Neptune bulk-load I/O (repair 01: about 2 million I/O requests at $0.20 per million; the I/O count of the 2.6 million-element load is unverified) | | $0.40 |
| Graph-loader task (0.25 vCPU, 0.5 GB) plus its public IPv4, at most 2 h (repair 01) | $0.012 + $0.005 | $0.04 |
| ALB (hour + about 1 LCU) | $0.0225 + $0.008 | $0.74 |
| ALB access logs (S3 storage only) | | $0.01 |
| Fargate baseline (0.5 + 0.25 + 0.25 vCPU, 3 x 2 GB; $0.04048 per vCPU-h, $0.004445 per GB-h) | $0.067 | $1.61 |
| Fargate at maximum (2.5 vCPU, 8 tasks x 2 GB) during the load test, 1 h | $0.172 (+$0.105 over baseline) | +$0.11 ($4.14 if at maximum all 24 h) |
| Public IPv4 (2 ALB + 3 tasks; +5 tasks for 1 h; 3 EMR nodes for 4 h) | $0.005 each | $0.69 ($1.26 at maximum all 24 h) |
| EMR multi-node: 3 x m5.large on-demand + EMR uplift, 4 h | 3 x ($0.096 + $0.024) | $1.44 |
| EMR EBS volumes (3 nodes), 4 h | | $0.06 |
| (fallback) EMR single-node m5.xlarge + uplift, 4 h | $0.192 + $0.048 | ($0.96 instead of $1.44) |
| VPC flow logs to S3 (vended logs, about 0.2 GB at $0.25/GB) | | $0.05 |
| CloudWatch (dashboard, about 60 custom metrics incl. Container Insights, 5 alarms, logs < 0.5 GB) | | $1.00 |
| DynamoDB on demand, 7 tables, PITR | | $0.10 |
| S3 (a few GB, uploads) | | $0.10 |
| SQS (long polling, about 20,000 requests) | | $0.01 |
| ECR (about 1 GB of images) | | $0.01 |
| Data transfer out (small API responses, LLM calls) | | $0.10 |
| ACM import, SNS, SSM standard parameters, gateway endpoints, Budgets (2 free) | free | $0.00 |
| **Expected total** | | **about $8.92 (fits AWS <= $12)** |
| Worst case: Fargate and IPv4 at maximum all 24 h | | about $11.91 (fits $12) |
| Worst case plus a second 4-hour multi-node EMR run | | about $13.41 (over $12; run the pipeline once. A single-node rerun is about $12.93, also over $12 in the worst case) |

Repair 01 added the bulk-load I/O and graph-loader rows (+$0.44); earlier totals were $8.48,
$11.47 and $12.97.

Window repair 04 (ruling R2): the totals above assume `db.t4g.medium` all window. Each hour on
`db.r6g.large` adds about $0.26 (assumption, verify in the Neptune pricing page). Running it for
the bulk load and the queries that follow, for example 6 hours, adds about $1.56 (expected total
about $10.48, still under $12); keeping it for all 24 hours adds about $6.24 (expected about
$15.16, over $12). In the worst cases above, even a few hours of `db.r6g.large` push the total
further past $12. Teardown follows the window, so the larger class runs only until
`scripts/cleanup.sh`; to stay near the expected total, the human either tears down soon after the
load and the load test or switches back to `db.t4g.medium` (an in-place update and restart, see
"Stateful resources"). That is a human decision tracked against the running window estimate
(Phase 14 pre-flight R6), not a check in any script. The one-EMR-run-per-window rule is still a documented rule, not a check in
`run-bounded-pipeline.sh` (review m3, carried).

Anthropic and Voyage spend is not AWS cost. It is bounded per task process by `llm_task_caps`
($0.25 and 50 calls by default). With up to 2 query-api and 2 job-worker processes, the worst case
is $1.00, and caps reset when a task restarts.

## checkov results (resume 01 ruling R6)

checkov 3.4.7 (`checkov -d infra/terraform --framework terraform --skip-download`). Before the
resume 01 changes: 370 passed, 38 failed. After: 387 passed, 34 failed. After repair 01 (graph-loader
task, Container Insights log group): 424 passed, 37 failed; the three new failures are CKV_AWS_158
on the graph-loader and Container Insights log groups and CKV2_AWS_5 on the graph-loader security
group, each covered by an existing row below. After Phase 14 window repair 02 (Neptune egress to
the S3 prefix list): 426 passed, 37 failed, the same 37 findings. checkov reports no severities without a Prisma Cloud
API key, so the severity column below is our own assessment.

Fixed (cheap, no customer-managed key, cents of cost):

| Check | Fix |
|---|---|
| CKV2_AWS_11 VPC flow logging | flow logs (all traffic) to the logs bucket, `vpc-flow-logs/` |
| CKV_AWS_91 ALB access logging | access logs to the logs bucket, `alb/` |
| CKV_AWS_101 Neptune logging | audit log on and exported to a 7-day log group |
| CKV_AWS_394 AZ data source not pinned | `zone-id` allowlist (`availability_zone_ids`) |
| CKV_AWS_65 Container Insights | false positive (checkov cannot resolve the module variable); now the literal `enabled` |

Accepted, with reasons:

| Check (count) | Our severity | Reason |
|---|---|---|
| CKV_AWS_119 DynamoDB CMK (7), CKV_AWS_136 ECR KMS (3), CKV_AWS_347 Neptune CMK (1), CKV_AWS_171 EMR SSE-KMS (1), CKV_AWS_158 log group KMS (4: service groups, graph-loader, Container Insights, Neptune audit), CKV_AWS_145 S3 KMS (4 buckets, 1 finding) | low | Fixed fact: AWS-managed keys only. A customer-managed key needs a 7-day deletion wait and the guard blocks key deletion. Everything is encrypted at rest with AWS-managed or AWS-owned keys (see Encryption). |
| CKV_AWS_26 SNS topic encryption (1) | low | CloudWatch alarms cannot publish to an `aws/sns`-encrypted topic, and customer-managed keys are excluded. The topic carries alarm names and values only. |
| CKV_AWS_130 public IP on public subnets (2), CKV_AWS_333 ECS public IP (1) | medium | Fixed fact: no NAT gateway. Tasks and the transient EMR nodes need public IPs to reach AWS APIs and the LLM and embedding APIs. Task security groups accept traffic only from the ALB (job-worker none); EMR-managed groups get only EMR's rules. |
| CKV_AWS_378 HTTP target groups (2) | medium | TLS terminates at the ALB (self-signed certificate, no domain). ALB-to-task traffic is HTTP inside the VPC, only from the ALB security group, on the task port. Task-side TLS would need a key in every image. |
| CKV2_AWS_28 WAF on the public ALB (1) | medium | Ingress is limited to `allowed_ingress_cidrs` (the client's /32, no 0.0.0.0/0); a web ACL adds about $5 a month plus rule fees for no reachable attacker. |
| CKV2_AWS_5 security groups not attached (8) | none | False positive: the groups are attached through module outputs (ALB, ECS services, Neptune) or by `scripts/run-bounded-pipeline.sh` (EMR primary and core) and `scripts/load-graph.sh` (graph-loader), which checkov cannot follow. |
| CKV_AWS_332 Fargate platform `LATEST` (1) | low | `platform_version = "1.4.0"` is pinned for reproducibility; it is the version `LATEST` resolves to today. |
| CKV_AWS_21 S3 versioning (data, rag, logs; 1 finding) | low | Contents are reproducible from datasets, batch runs and logs; versioning would keep deleted versions and complicate cleanup. The evidence bucket is versioned. |
| CKV_AWS_18 S3 access logging, CKV2_AWS_62 event notifications, CKV_AWS_144 cross-Region replication (1 finding each) | low | One-day course environment in a single allowed Region (other Regions are denied by the organization policy, so replication is impossible). Access to the buckets is limited by IAM and TLS-only policies; CloudTrail management events cover bucket changes. |

`terraform apply` and `terraform destroy` run only through `scripts/deploy.sh` and
`scripts/cleanup.sh` after human approval.
