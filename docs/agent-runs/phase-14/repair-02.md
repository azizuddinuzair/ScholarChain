# Phase 14 window repair 02: security-group egress

Date: 2026-11-25, about 18:35 CST. Human architect: Uzair Azizuddin.
Source (human-run evidence in the window): the full deploy applied (173 add, 3 change, 0 destroy); load-graph.sh
failed with exit 6, the loader log shows `Read timeout on endpoint URL: .../neptune.amazonaws.com:8182/loader` (the
connection opened, Neptune never answered). The Neptune instance is available and the loader role ACTIVE; the S3
gateway endpoint is on the private route table; the load files are in S3 (20 objects, 812,528,678 bytes). The Neptune
security group sg-0acc2cfd89fd672c6 has NO egress rules (`IpPermissionsEgress` = []), so Neptune cannot reach S3 when a
bulk load starts. Both API services return 503 on /readyz with an empty graph (readiness depends on the graph).

## Human rulings
R1. Add egress from the Neptune security group: HTTPS 443 to the S3 gateway endpoint's managed prefix list for the
    Region (looked up by data source, never a literal ID). No other change to Neptune.
R2. Audit every security group in infra/** for the egress each component needs (Neptune -> S3; ECS tasks and the
    graph-loader task -> Neptune 8182, S3, DynamoDB, SQS, ECR, CloudWatch Logs, SSM and the LLM/embedding APIs over
    443; EMR primary and core -> what EMR requires, including S3 and the EMR service; ALB -> task ports). Fix any group
    that has none or lacks a needed path; report each group's egress before and after. Least privilege: prefix lists
    and security-group references where possible, 0.0.0.0/0 on 443 only where the destination is the public internet
    (ECR, logs, LLM APIs without endpoints), justified in a comment.
R3. No change to ECS services, task definitions, images, IAM or stateful resources; the plan must show only
    security-group rule additions or changes (0 destroy, 0 replace).
R4. Readiness: report (read-only, from modules/services and modules/storage) exactly what /readyz checks for each API,
    so the human knows whether the APIs become ready once the graph is loaded. No code change.

## Steps (fresh context each)
A. infra-engineer (infra/**): R1-R4. Validation: terraform fmt -check, validate, checkov (new findings justified).
   No plan (the human runs plan.sh). Report full repository-relative paths and the expected plan delta.
B. code-reviewer (read-only, one round): R1-R3 met, least privilege, nothing else changed; APPROVE or
   REQUEST_CHANGES with severity, file:line, failing input and owner.
Paste docs/agent-runs/phase-12/prompt.md (command forms and report rules), this file and the step A report into the
prompts as needed.

## Records
Append step A to docs/agent-runs/phase-14/agent-report.md and step B to docs/agent-runs/phase-14/review-report.md under
"# Window repair 02" with the Edit tool. Then stop.

## Addendum (2026-11-25 18:36): EMR create-cluster parameter error
Human-run evidence: `bash scripts/run-bounded-pipeline.sh --works 10000 --hadoop-only --env course` failed at STEP 06
with `ParamValidation: Unknown parameter in [0]: "Market", must be one of: Name, InstanceGroupType, BidPrice,
InstanceType, InstanceCount, CustomAmiId, EbsConfiguration, AutoScalingPolicy, Configurations` (the same for [1]).
Nothing was created (client-side validation); uploads to S3 had completed.
R5. In scripts/run-bounded-pipeline.sh, generate instance-groups.json in the AWS CLI's --instance-groups format (no
    "Market"; on-demand is the default; Spot only through BidPrice, which this course does not use). Check every other
    JSON the script passes to the CLI (the Hadoop and Spark step files for --steps, the auto-termination policy,
    configurations) against the CLI's documented formats for `aws emr create-cluster`, and fix any API-format field.
    Validation: bash -n; and the script's --dry-run (with AWS_PROFILE=dryrun-noop) must print the corrected JSON files,
    listed in the report for the human.
