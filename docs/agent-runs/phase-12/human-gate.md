# Phase 12 human gate: Create the AWS infrastructure in Terraform (run together with Phase 13)

Date: 2026-11-23. Human architect and ratifier: Uzair Azizuddin.
Mode: LIGHTWEIGHT. Owning agent: infra-engineer (step 1: foundation, network, data stores, Neptune, base IAM; step 2:
compute, ALB, scaling, observability, EMR configuration; resume step 2': Region, quotas, multi-node EMR, checkov;
repair 01 step A: graph-loader task and related changes). Reviewer: code-reviewer (read-only; resume step 5 APPROVE for
Phase 12 pending the human plan; repair 01 step B APPROVE). Constitutional files changed: none. Status: ACCEPTED.

## 1. Starting state
Phase 10 accepted commit (corrected) in docs/agent-runs/phase-10/commit.txt. Account facts checked by the human on
2026-11-22 23:05 and corrected on 2026-11-23 (section 3).

## 2. What was reviewed
docs/agent-runs/phase-12/prompt.md (with its human addendum on SQS long polling), resume-01.md, repair-01.md, the step
1, 2, 2' and repair step A reports, the step 5 and repair step B reviews, the human-run plan
(docs/agent-runs/phase-12/plan-human.txt) and the dry-run replays (docs/agent-runs/phase-13/dryrun-human.log).

## 3. Human rulings
- Launch (2026-11-23): no checkpoint stop; plan only; no aws CLI, push or apply by agents.
- Step 2 BLOCKED-ON human: the agent shell had no AWS credentials. The human ran the plan (13:00); it failed with
  explicit service-control-policy denials in us-east-1 (ec2:DescribeAvailabilityZones, rds:DescribeDBEngineVersions).
  The account was created with "Sign up for AWS (new)", which assigns US accounts to us-east-2; checks in us-east-2
  (14:59): EC2 standard vCPU 8 on-demand / 8 Spot, Fargate 4 on-demand / 4 Spot, EMR and Neptune read APIs allowed.
- resume-01.md R1-R8 (15:10): Region us-east-2 everywhere; Fargate maxima query-api 0.5 x 1-2, evidence-graph-api
  0.25 x 1-4, job-worker 0.25 x 1-2; EMR default multi-node (1 primary + 2 core, m5.large) with single-node as the
  switch fallback; the plan is human-run; Fargate scales out only during the load test; checkov run; LLM metric filters
  carried; agents never inspect credential locations.
- repair-01.md R1-R8 (19:45): cleanup ordering and checks, no AWS resource survives cleanup (local evidence copy with
  checksums), graph-loader task and load-graph.sh, one-line minors only, Q2 carried to Phase 11, pipeline input
  report.
- Cost: window estimate about $8.60 accepted against AWS <= $12; the real plan.sh run and checksum approval happen at
  the start of the window (Phase 14), because deploy.sh requires the plan commit to equal HEAD.

## 4. Manual changes (disclosure)
- checkov 3.4.7 installed with pipx; AWS CLI default Region for the scholarchain profile set to us-east-2.
- .claude/settings.local.json: 14 allow rules added for terraform init/fmt/validate/plan/show/version, the scanners,
  docker build/image ls/--version and bash scripts/check.sh (55 rules).
- No human edits to agent-owned files.

## 5. Process incidents
- I10. Step 2 ran `ls ~/.aws | wc -l` (counted entries, read no file); resume step 2' ran `find /`, which listed
  credential folders' entries. No content read or exposed. Recorded; agents told never to inspect credential
  locations; the guard does not block directory listings (known gap, carried).
- I11. Host crash about 20:05 CST (bugcheck 0x10E, graphics video-memory manager, third occurrence) during repair step
  A; the step was rerun in a new session from the partial edits (one further edit, nothing reverted) and the review
  followed.
- I12. Off-list read-only commands and parallel waits in several steps, reported honestly in the step reports.

## 6. Run results
- Human-run read-only plan (2026-11-23, after repair 01): docs/agent-runs/phase-12/plan-human.txt (add/change/destroy
  summary, no destroy or replacement).
- terraform fmt -check and validate pass; checkov 37 failed checks, each justified in infra/terraform/README.md;
  tflint, trivy and shellcheck not installed.

## 7. Decisions taken at the gate
- Accept Phase 12 at the commit in commit.txt.

## 8. Known limitations
- No CloudWatch metric filters for LLM calls and tokens (available from each service's /metrics and the cost ledger).
- Only one security scanner (checkov) ran.
- Open review questions carried into the window: Q-a (DynamoDB may keep a free system backup after table deletion),
  Q-b (the aws-cli image tag and Neptune loader flags), Q-c (EMR accepting both auto-termination settings).
- S3 Vectors is not deployable on this account (not offered to Sign up for AWS (new) accounts); the in-process vector
  substitute is used, as instructor-approved.

## Ratification statement
I, Uzair Azizuddin, reviewed the Phase 12 work order, resume-01 and repair-01, the step reports and reviews listed
above, my read-only plan and the dry-run replays. I accept the Phase 12 Terraform for the course environment at the
commit recorded below, with the rulings, incidents and limitations recorded in this file. Nothing has been applied.

## Accepted commit
4df5d200b907e9550f596a3e34a1be4be8572ed8 (also in commit.txt).

## Incident note (2026-11-29 23:35 CST, human-written)
After the repository was made public, a check found the 12-digit AWS account ID 36 times in plan-human.txt (the
human-saved Terraform plan output, committed in c11a77a). Masked to its last four digits in the current file. History
was not rewritten, because the gates and commit.txt files refer to the existing commit hashes; the ID remains in
c11a77a. An account ID is not a credential; the course account's only access key was deleted on 2026-11-29 and all
resources were torn down. Control: plan outputs are saved only through scripts/plan.sh records, which mask the ID.
