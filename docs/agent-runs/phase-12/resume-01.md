# Phases 12-13 resume 01

Date: 2026-11-23, about 15:10 CST. Human architect: Uzair Azizuddin.
Source: step 2 returned BLOCKED-ON human (the agent shell had no AWS credentials). The human then ran the plan
(2026-11-23 13:00): it failed with explicit service-control-policy denials in us-east-1 (ec2:DescribeAvailabilityZones,
rds:DescribeDBEngineVersions). Human checks in us-east-2 (14:59): EC2 standard vCPU quota 8 on-demand / 8 Spot,
Fargate vCPU 4 on-demand / 4 Spot, EMR and Neptune read APIs not denied. The account was created with "Sign up for
AWS (new)", which assigns US accounts to us-east-2; other Regions are denied by the organization policy.

## Human rulings
R1. Region: us-east-2 everywhere: Terraform Region variable default and course tfvars; services receive the Region
    through their environment; scripts take the Region from a variable or Terraform output; no literal us-east-1 left
    in infra/** or scripts/**. S3 Vectors stays off (not available to this account).
R2. Fargate quota 4 vCPU: maxima query-api 0.5 vCPU x 1-2 tasks, evidence-graph-api 0.25 x 1-4, job-worker 0.25 x 1-2
    (sum 2.5); deployment settings such that a rolling deploy of one service never takes the total above 4 vCPU.
    evidence-graph-api remains the elasticity subject.
R3. EC2 quota 8 vCPU: emr_mode default multi-node: 1 primary + 2 core instances, all m5.large on-demand (6 vCPU,
    2 vCPU headroom); instance types and core count are variables; single-node (one m5.xlarge) stays as the switch
    fallback. Transient-cluster rules (auto-termination after the last step, idle timeout) unchanged.
R4. terraform plan is run by the human, not the agent shell: a read-only plan under the human's identity is recorded
    as human-run evidence at the gate. Step 2' ends at fmt, validate and checkov. Steps 3-5 need no AWS access.
R5. Cost: Fargate scales out only during the load test (under one hour). Step 2' updates the per-resource window
    estimate for R2, R3 and us-east-2 (prices marked as assumptions) against AWS <= $12.
R6. checkov 3.4.7 is installed (~/.local/bin/checkov): run it on infra/terraform, report the findings, fix cheap
    high-severity ones, and justify the rest in infra/terraform/README.md. tflint and trivy stay NOT INSTALLED.
R7. LLM metric filters: carried as a known limitation (LLM calls and tokens via each service's /metrics and the cost
    ledger).
R8. Step 2 ran `ls ~/.aws | wc -l`: recorded as an incident at the gate. Agents never list, count or inspect ~/.aws,
    ~/.ssh or any other credential location.

## Resume steps (fresh session; prompt.md procedure, command forms, report rules, evidence rule and its human
## addendum all apply)
2'. infra-engineer: R1, R2, R3, R5 and R6 on the step 1-2 Terraform. Contract check: whether the three services read
    the Region from an environment variable (AWS_REGION or a config environment override); if config/ needs a change
    for that, return BLOCKED-ON domain-engineer with the exact key. Validation: fmt -check, validate, checkov. No plan.
3.  build-engineer: step 3 of prompt.md, unchanged.
4.  infra-engineer: step 4 of prompt.md, with R1 (Region from a variable or Terraform output) and R3
    (run-bounded-pipeline.sh creates the cluster shape selected by emr_mode).
5.  code-reviewer: step 5 of prompt.md, covering the full Phase 12 Terraform (steps 1, 2 and 2') and Phase 13, plus
    R1-R3 and the checkov results.
Paste prompt.md, this file and the step 1 and 2 reports (docs/agent-runs/phase-12/agent-report.md) into each subagent
prompt, together with the reports of earlier resume steps.

## Records
Append with the Edit tool, never overwrite: the step 2' report to docs/agent-runs/phase-12/agent-report.md under
"# Resume 01"; the step 3 and 4 reports to docs/agent-runs/phase-13/agent-report.md under "# Resume 01"; the step 5
review to both review-report.md files under "# Resume 01". Then stop.
