# Phase 14 work order: deploy-time timeout settings before window 2

Human architect: Uzair Azizuddin. Date: 2026-11-29. Mode: LIGHTWEIGHT. Cost $0. No AWS calls, no terraform plan or
apply (the human plans in the window). All safety rules of prompt-retrieval-repair.md apply: never read credential
locations, Terraform state or *.tfvars; inside infra/ grep only with --include='*.tf' --include='*.md' --include='*.sh'.

Reports: write nothing under docs/agent-runs/. Save each report verbatim in your scratchpad and print the paths at
the end; the human records them. Unattended; checkpoints waived. Allow-listed command forms only.

Background: docs/agent-runs/phase-14/agent-report-retrieval-repair.md, section repair01-R4-report.md (the config keys
and environment variable names for the graph read timeouts, the sync deadline and the graph pool; none are set in
the ECS task definitions today).

## Step 1: infra-engineer
1. Add Terraform variables to the course environment and the ECS service module for the per-read graph query
   timeout(s), the sync query deadline and the graph pool size, passed as container environment variables using the
   exact names from the R4 report, to every service that reads them. Defaults equal today's values (5000 ms,
   15000 ms, 16), so an unchanged tfvars changes nothing. Validation blocks: graph timeout 1000-30000 ms; sync
   deadline 5000-50000 ms and below the ALB idle timeout in ms; pool 4-64.
2. Document the variables in the environment README and in course.tfvars.example (if it exists), with the
   window-2 suggestion: graph timeout 12000 ms, sync deadline 25000 ms.
3. terraform fmt -check, terraform validate (no state is read), tflint and checkov on the changed directories;
   paste the tails. Add or update a Terraform test or script test if one covers task-definition environment variables.
Done when: validation passes and the report lists every changed file.

## Step 2: code-reviewer (one round)
Check: variable names match the R4 environment names exactly; defaults reproduce today's behaviour; validation
blocks are correct; no secret moves into plain environment variables; nothing else in the infra changed.
APPROVE or REQUEST_CHANGES (majors only).
