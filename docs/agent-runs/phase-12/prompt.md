# Phases 12-13 work order (one session): Terraform infrastructure (plan only) and reproducible automation

Human architect: Uzair Azizuddin. Date: 2026-11-23. Source: `docs/course-spec.md`, "Phase 12" and "Phase 13"; rubric
items R6 (Terraform) and R7 (scripts); account facts checked by the human on 2026-11-22.
Phases 12 and 13 run as one session; records go to both phase folders (see procedure item 5).
Human decision at launch: no checkpoint stop; continue through step 5, then stop.
Mode: LIGHTWEIGHT (one review round, one repair round at most).
Cost: $0. `terraform plan` makes read-only AWS API calls (free). Nothing is created: no apply, no image push, no AWS
CLI calls. Running total so far: about $0.31 (Anthropic); AWS $0. Window budget the plan must fit: AWS <= $12 for a
24-hour window.

## Orchestrator procedure
1. Run steps 1, 2, 3, 4, 5 strictly in order, one at a time, each delegated to the named agent. Paste this whole work
   order, plus the prior step reports a step lists under "Needs", into each subagent prompt. No summaries in their
   place. If a subagent runs in the background, wait for its final report before starting anything else; never two
   at once; never end the session while one runs.
2. No checkpoint stop. Stop only on BLOCKED-ON human, FAILED, or after step 5.
3. BLOCKED-ON: route to the named owner, then rerun the blocked step in a fresh context. Owner `human`: stop and
   present.
4. Long commands: nohup with a log under target/, bounded waits (timeout 160 tail --pid) with free -h; sbt check stops
   if available + free swap < 1 GiB; never run_in_background.
5. Records, written with the Write tool in every case (including BLOCKED-ON, FAILED, REQUEST_CHANGES):
   docs/agent-runs/phase-12/agent-report.md (steps 1 and 2 verbatim), docs/agent-runs/phase-13/agent-report.md
   (steps 3 and 4 verbatim), and the step 5 review verbatim in both docs/agent-runs/phase-12/review-report.md and
   docs/agent-runs/phase-13/review-report.md. Then stop.
6. REQUEST_CHANGES: stop and present; the human writes repair-01.md in docs/agent-runs/phase-12/. One repair round.
7. Evidence rule (decision 24): every implementation step pastes the observed output of its gate commands (terraform
   fmt -check, validate, plan summary, bash -n, and sbt check where it changed sbt-built files) run after its last
   edit.

## Command forms (unattended run, accept-edits with a pre-approved list)
Only these forms: `terraform init ...`, `terraform fmt ...`, `terraform validate ...`, `terraform plan ...`,
`terraform show ...`, `terraform version`, `shellcheck ...`, `tflint ...`, `checkov ...`, `trivy config ...`,
`docker build ...`, `docker image ls`, `docker --version`, `bash scripts/check.sh ...`, `sbt ...`, `nohup sbt ... &`,
`timeout 160 tail --pid=<PID> -f /dev/null`, `free -h`, `df -h`, `ls`, `find`, `grep`, `head`, `tail`, `wc`, `sort`,
`diff`, `sha256sum`, `du`, `pgrep`, `ps`, `date`, `git status`, `git diff`, `git log`, `mkdir -p`, `bash -n`,
`cd <dir> && <one of these>`. Anything else stops the run waiting for the human: do not run it; record it as NOT RUN
(needs human approval) with the exact command. In particular: no `aws` CLI calls, no `docker run` or `docker push`,
no `terraform apply` / `destroy` / `import` / `state` (the guard blocks them), never pass a state file path on a
command line (the guard blocks commands that name Terraform state), and never run scripts/plan.sh, deploy.sh,
smoke-test.sh, run-bounded-pipeline.sh, run-experiment.sh, archive-evidence.sh, rollback.sh or cleanup.sh: the human
replays plan.sh and the dry runs at the gate. If a scanner is not installed, record NOT INSTALLED and continue.

## Report rules
FILES CREATED / FILES MODIFIED with full repository-relative paths; target/ outputs in BUILD OUTPUTS. Never write the
AWS account ID into any file or report: use the aws_caller_identity data source in code and mask it in reports
(last four digits only).

## Fixed facts and rulings (checked by the human 2026-11-22 23:05; all steps)
- Account: a single IAM user (bootstrap identity with AdministratorAccess) runs Terraform locally through the AWS
  profile in the launch shell; Region us-east-1. Runtime and pipeline identities are least-privilege roles defined in
  Terraform; nothing at runtime uses the bootstrap user.
- EC2 vCPU quota 5 on-demand / 5 Spot: emr_mode = single-node (one 4-vCPU instance, m5.xlarge on-demand),
  instructor-approved. EMR clusters are transient: created by scripts/run-bounded-pipeline.sh with steps,
  auto-termination after the last step and an idle-timeout auto-termination policy; Terraform defines the roles,
  instance profile, security configuration, buckets and log prefixes, not a long-running cluster. Release label: the
  one pinned in docs/agents.md decision 22.
- Fargate vCPU quota 6 on-demand / 6 Spot: ECS Fargate elasticity. Bounded maximums: query-api 0.5 vCPU x 1-4 tasks,
  evidence-graph-api 0.25 vCPU x 1-4, job-worker 0.25 vCPU x 1-2 (sum of max tasks x vCPU = 3.5 <= 6). The services
  need about -Xmx1536m (Phase 10 smoke): give each task 2048 MiB or more within Fargate's valid CPU/memory pairs and
  set the JVM heap from the task size (for example MaxRAMPercentage), not a hardcoded -Xmx.
- S3 Vectors is denied by an organization service control policy: vector_backend = inprocess is final. Terraform keeps
  S3 Vectors resources behind the switch, default off, creating nothing when off.
- budgets_enabled defaults to false; the $10/$15/$20 budget with alerts exists behind the switch. The human sets it in
  the window's tfvars only if the Budgets API works for the account.
- Terraform and Docker Engine are installed in WSL. Images are built here only to check the Dockerfiles; they are
  pushed only by scripts/package.sh in the window.
- The five switches (vector_backend, llm_provider, embedding_provider, emr_mode, budgets_enabled) plus graph_backend,
  stores and queue are Terraform variables whose values reach the services as environment variables matching the
  config/ keys (read config/ and the Phase 10 report for exact names; never invent keys; anything missing in config is
  BLOCKED-ON domain-engineer).
- Secrets: the Anthropic and Voyage keys and the API token live in SSM Parameter Store SecureString parameters that
  the human creates in the window; Terraform references them by name only, never by value, and the task execution
  role may read only those parameters. No secret value in source, tfvars, state or plan output.
- Encryption: AWS-managed keys only (no customer-managed KMS keys: their deletion needs a 7-day wait and the guard
  blocks key deletion). S3 SSE, DynamoDB default encryption, Neptune storage_encrypted, ECR AES256, SQS SSE, CloudWatch
  logs default. In transit: TLS-only bucket policies (aws:SecureTransport), Neptune TLS, HTTPS ALB listener with a
  self-signed certificate imported into ACM (no domain is available; clients use curl -k; the private key exists only
  in local state, documented), HTTP redirected to HTTPS.
- Network: no NAT gateway. VPC across two Availability Zones; ECS tasks in public subnets with public IPs (to reach
  ECR, CloudWatch, SQS and the LLM/embedding APIs) and security groups that accept traffic only from the ALB; ALB
  ingress limited to a variable allowed_ingress_cidrs with no 0.0.0.0/0 default; Neptune in private subnets reachable
  only from the task and EMR security groups; S3 and DynamoDB gateway endpoints.
- Neptune: the smallest burstable instance class supported by the pinned engine version (record which and why),
  one instance, IAM database authentication on, the runtime roles read-only (neptune-db:connect and read-data
  actions only), a bulk-loader role that reads only the load-file prefix, backup retention 1 day.
- Stateful safety: deletion protection and final snapshots are variables; persistent-environment defaults are
  protective, the course environment's tfvars sets an explicit cleanup_mode. Explain each stateful resource's deletion
  setting and backup in infra/terraform/README.md (R6).
- State: local backend for the course window (document the remote S3 + locking design and why it is not used for a
  one-day course environment). Plan files and logs go under target/terraform/.
- Workflow: SQS queue + dead-letter queue + job-worker replace Step Functions (justified consolidation, documented);
  no EventBridge.
- Never run `sbt clean`.

## Step 1: infra-engineer (Phase 12a: foundation, network, data stores, base IAM)
Territory: infra/**. Contract check first (report only): the config keys and environment variables the three services
read (config/, Phase 10 step 1 and 4 reports), the Hadoop driver and spark-submit commands (Phase 10 steps 5 and 6),
the local runtime assets the window must upload (Phase 9 and 10 reports), and the existing scripts/emr-smoke-run.sh.
Then, under infra/terraform/ (environments/course/ plus modules/):
1. Foundation: pinned Terraform and provider versions, default tags (project, environment, owner, cost-center), the
   aws_caller_identity and region data sources, variables for every switch and bound, a course tfvars example with no
   secrets.
2. Network as in the fixed facts.
3. Data: S3 buckets (data, rag texts and vector subset, evidence/archive, EMR logs) with public access blocked, TLS-only
   policies, SSE, lifecycle where useful, versioning on the evidence bucket; DynamoDB tables the storage module uses
   (names and keys from storage code and config: EntityLinkCache, idempotency, jobs, audit, any other), on-demand,
   point-in-time recovery on; SQS jobs queue and dead-letter queue with redrive from config values; ECR repositories
   (one per service, immutable tags, scan on push); Neptune cluster, instance, subnet group, parameter group and
   loader role (created last in dependency order).
4. Base IAM: ECS task execution role (ECR pull, logs, the named SSM parameters only), one task role per service scoped
   to the exact resources and actions it uses, the Neptune loader role, the EMR service role and EC2 instance profile
   scoped to the project buckets. No wildcard resources where a resource ARN is known; any remaining wildcard is
   justified in a comment.
Validation: terraform fmt -check, terraform init (local backend) and validate. No plan yet.
Done when: fmt and validate pass.

## Step 2: infra-engineer (Phase 12b: compute, ingress, scaling, observability, plan)
Territory: infra/**. Needs: step 1 report.
1. ECS cluster (Container Insights on), three task definitions and services (image URIs from variables set by
   package.sh with Git SHA tags; environment from the switches; secrets from SSM by name; awslogs to one log group per
   service with retention 7 days), desired count 1 each, deployment circuit breaker with rollback.
2. ALB with HTTPS listener as in the fixed facts; path routing: /v1/query*, /v1/jobs*, /v1/explain*, /v1/queries* to
   query-api; /v1/evidence*, /v1/graph* to evidence-graph-api; target health on /readyz; job-worker has no ingress.
3. Auto scaling within the fixed maximums: target tracking on CPU (and ALB request count per target for the two API
   services), scale-out and scale-in cooldowns from variables, so scale-in is observable within the window. The
   elasticity subject is evidence-graph-api (its routes never call the LLM).
4. Observability: one CloudWatch dashboard (ECS CPU, memory and running task count per service; ALB request count,
   latency p50/p95/p99 and 5xx; SQS depth, age of oldest message and DLQ depth; DynamoDB consumed capacity and
   throttles; Neptune CPU and query metrics; EMR cluster metrics when a cluster exists; log metric filters for LLM
   calls, LLM tokens, verification status and abstentions from the JSON log fields in the Phase 10 step 4 report);
   alarms for 5xx rate, DLQ depth > 0, running task count below desired, and the budget when enabled.
5. EMR: security configuration (EMRFS SSE-S3 at rest; record what in-transit encryption is not configured and why),
   log URI, and outputs the pipeline script needs.
6. Outputs: ALB DNS name, cluster and service names, queue URLs, table names, bucket names, Neptune endpoints, role
   ARNs, ECR repository URLs, dashboard name. No secrets in outputs.
7. Validation: fmt -check, validate, tflint, checkov and trivy config (each if installed), then
   `terraform plan -out=target/terraform/course.tfplan` with the course tfvars example values (placeholders for the
   ingress CIDR and image tags are acceptable for plan) and `terraform show -no-color` of it to
   target/terraform/course-plan.txt.
Report: add/change/destroy counts; every resource by type; high-cost resources with an hourly price estimate and a
24-hour window estimate per resource (Neptune instance and storage, ALB, Fargate at baseline and at maximum scale,
EMR m5.xlarge on-demand plus EMR uplift for about 4 hours, public IPv4 addresses, CloudWatch dashboard and logs,
DynamoDB, S3, SQS, ECR) with the source of each price stated as "assumption, verify in the AWS pricing pages"; the
total against AWS <= $12; IAM changes; stateful resources and their deletion settings; required human actions in the
window (create SSM parameters, set allowed_ingress_cidrs, build and push images, Neptune bulk load, budgets switch).
Done when: plan succeeds with 0 to change and 0 to destroy (a fresh environment) and the estimate fits $12.

## Step 3: build-engineer (Phase 13a: container images)
Territory: docker/**, .dockerignore, .gitignore. Needs: steps 1 and 2 reports, the Phase 10 step 2 report (jar path,
main classes).
1. One Dockerfile per service (or one parameterized Dockerfile with a build argument) that copies the services jar
   built by sbt, runs as a non-root user on a pinned Java 17 runtime base image (pinned tag, digest if known), sets the
   heap from the container size, exposes the configured port, and has no secrets or keys in layers.
2. .dockerignore that keeps target/ caches, data, .git, keys and local settings out of the build context except the
   jar; .gitignore rules for .terraform/, *.tfstate*, *.tfplan, crash.log and terraform override files.
3. Build each image locally with `docker build` (tag scholarchain-<service>:local) after `sbt` packaging, and report
   image sizes from `docker image ls`. If docker needs privileges the session lacks, record NOT RUN.
Done when: the images build (or NOT RUN is recorded with the reason) and sbt check passes if any sbt-built file
changed.

## Step 4: infra-engineer (Phase 13b: scripts)
Territory: scripts/**, infra/**. Needs: steps 1-3 reports.
All scripts: bash strict mode, no interactive prompts, greppable step markers ("[<script>] STEP NN:"), explicit exit
codes, timeouts on cloud operations, retries only for idempotent reads, no secret values printed, commands work from
a clean checkout after documented prerequisites, `--help` and `--dry-run` (prints every command it would run and
exits 0 without calling AWS or Docker). Required:
1. scripts/check.sh: agent-file validation, JSON parse of settings, bash -n on hooks and scripts, test-hooks.sh,
   scalafmt check, sbt check (with its guards), terraform fmt -check and validate (init -backend=false), shellcheck if
   installed; non-zero on any failure.
2. scripts/package.sh: sbt packaging of the Hadoop jobs jar, the Spark jar and the services jar; docker build of the
   three images tagged with the Git commit SHA; push to ECR only with --push; record checksums and image digests
   under target/release/ (refuses a dirty tree when pushing).
3. scripts/plan.sh: terraform plan for the selected environment to target/terraform/, recording plan file, plan
   SHA-256, commit SHA, masked account and Region, and a summary of add/change/destroy, IAM and stateful actions; never
   applies; never hides plan output.
4. scripts/deploy.sh: refuses a dirty tree; requires --approved-plan-sha256 equal to the recorded plan's SHA-256 and
   the plan's commit equal to HEAD; then applies exactly that plan file, waits for ECS services to stabilize with a
   bounded timeout, and records deployed image digests and task definition revisions under target/release/.
5. scripts/rollback.sh: redeploys the previous recorded task definition revisions (no Terraform destroy); requires
   --approved-by-human.
6. scripts/smoke-test.sh: healthz and readyz on both API services through the ALB; one bounded researcher query (a
   question from benchmark-v1, live LLM, call cap 1); evidence fetch for one returned claim; one idempotent repeat and
   one conflicting repeat (409); one expected error (401 without token); records status codes, latencies and trace IDs.
7. scripts/run-bounded-pipeline.sh: uploads the selected DBLP snapshot slice and jars to S3, creates the transient
   single-node EMR cluster with the Hadoop driver step (D68 command) and the Spark step (D71 command), auto-termination
   after the last step and an idle timeout, waits with a bounded timeout, downloads counters and run outputs, and
   records snapshot, run IDs, configuration, cluster ID and output locations; size selected by --works (10000, 50000).
   It supersedes scripts/emr-smoke-run.sh (keep it or remove it and say which; if removed, list it in the report).
8. scripts/run-experiment.sh: runs only experiment manifests under experiments/ (experiment-engineer owns them;
   refuse a manifest outside experiments/), recording commit SHA, resource limits, start and end times (UTC, ISO-8601),
   Region and metric locations.
9. scripts/archive-evidence.sh: gathers test reports, plan checksum, image digests, run manifests, selected CloudWatch
   metric exports, experiment outputs and release metadata into evidence/<timestamp>/ manifests plus an S3 prefix for
   bulk files.
10. scripts/cleanup.sh: --list prints every project-tagged resource it would remove and writes an inventory file with
    its SHA-256; deletion requires --confirm <that SHA-256> from a prior --list run; runs terraform destroy for the
    environment, empties project buckets first (versions included) after archive-evidence has run, and writes a
    before/after inventory; it is run only by the human.
Validation: bash -n and shellcheck (if installed) on every script; run `bash scripts/check.sh` once (it runs sbt check,
about 10 minutes) and paste its tail; for every other script, write in the report the exact --dry-run and --help
command lines for the human to replay at the gate (do not run them).
Done when: syntax checks pass and check.sh passes.

## Step 5: code-reviewer (one round, read-only)
Needs: all prior reports. Report in two sections, "Phase 12 infrastructure" and "Phase 13 automation". APPROVE or
REQUEST_CHANGES; each finding with severity, file:line, concrete failing input, owner. Check in this order:
1. No apply path except deploy.sh behind a matching plan checksum and clean tree; cleanup only with the inventory
   checksum; no script runs destructive actions in --dry-run.
2. IAM scoped to actual resources and actions; runtime graph access read-only; no secret values in source, tfvars,
   outputs or plan text; SSM parameters referenced by name only.
3. Buckets and databases not public; TLS-only policies; encryption at rest everywhere with AWS-managed keys; ALB
   ingress not open to the world by default.
4. Default capacity bounded: Fargate maxima sum <= 6 vCPU, EMR single node with auto-termination, Neptune one small
   instance, no NAT gateway, log retention set.
5. Stateful resources: deletion settings and backups explained; no unexplained destroy or replacement in the plan.
6. Switches wired from variables to service environment names that match config/; S3 Vectors off creates nothing.
7. The cost estimate covers every billable resource and fits $12; prices marked as assumptions.
8. Scripts: strict mode, markers, timeouts, no prompts, dirty-tree refusal, Git SHA tags, no hidden plan output, dry
   runs that call nothing.
9. Account ID not hardcoded anywhere; no region or bucket names hardcoded outside variables with defaults.
10. Reports claim only commands that ran; NOT RUN items listed.

## Out of scope
terraform apply, image push, any AWS call other than terraform plan's reads, experiment manifests and load tests
(experiment-engineer, Phase 15), README updates for deployment (documentation-engineer, Phase 17), the emulator suite
(Phase 11), S3 Vectors deployment (denied by policy).

## Acceptance criteria
1. terraform fmt, validate and a non-destructive plan pass; plan summary, counts, IAM changes, stateful resources and a
   per-resource window cost estimate within $12 are reported.
2. Security: least-privilege roles, no public data stores, encryption at rest and in transit as specified, no secrets.
3. Bounded capacity and transient EMR as specified; elasticity configuration present (scale-out and scale-in).
4. All required scripts exist with strict mode, markers, dry runs and the human-approval mechanisms; check.sh passes.
5. Dockerfiles build (or NOT RUN with reason).
6. code-reviewer returns APPROVE, or REQUEST_CHANGES with only minors left after one repair.

## Human addendum (2026-11-23, from the Phase 10 gate)
- job-worker idle polling: the Phase 10 repair review found receiveWaitSeconds = 0, which lets a worker on an empty
  queue poll with no pause. In the course environment, set the job-worker's SQS receive wait to 20 seconds (long
  polling) through the environment variable that overrides that config key, so idle workers do not burn CPU and
  distort the elasticity metrics. If config/ has no environment override for it, return BLOCKED-ON domain-engineer
  (a one-line config change) instead of hardcoding it.
