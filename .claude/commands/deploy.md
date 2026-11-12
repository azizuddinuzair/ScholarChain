---
description: Route an approved ScholarChain deployment to deploy-engineer after verifying human gates. Performs no deployment itself.
argument-hint: <environment> <commit-sha> <plan-checksum>
---

# /deploy

Responsible agent: `deploy-engineer`. You, the orchestrator, route this work. You do not run deployment scripts, Terraform, or AWS commands yourself.

Arguments: `$ARGUMENTS` (environment, commit SHA, Terraform plan checksum).

Work through the three steps below in order. Each step depends only on the steps before it.

## Step 1. Prerequisites (verify read-only, then stop if any is missing)

1. The Phase 12 and Phase 13 artifacts are ratified: `infra/terraform/**` and `scripts/plan.sh`, `scripts/deploy.sh`, `scripts/smoke-test.sh`, `scripts/rollback.sh` exist and were approved by `code-reviewer`. If a script is missing, report `BLOCKED-ON infra-engineer`.
2. `git status` shows a clean working tree and HEAD equals the requested commit SHA.
3. A Terraform plan produced by `scripts/plan.sh` exists for this commit and environment, and its checksum equals the plan-checksum argument.
4. `sbt check` passed for this commit, shown by an archived test report with the observed `sbt check` output. The `.claude/.last-test-run` marker alone is not evidence.

## Step 2. Human gates (all must be explicitly confirmed by the human in this session, after step 1 and before step 3)

1. The human verified the plan checksum from step 1, item 3, confirmed that it is the checksum they approved, and found no unexplained destroy or replacement of stateful resources in that plan.
2. The human confirmed the target AWS account, Region, and environment, and they match the environment argument and the environment of the plan.
3. The human confirmed the cost bound.
4. The human approved the exact deployment command and the approved Terraform apply path inside `scripts/deploy.sh`.

If any gate is not confirmed, stop and ask. Do not proceed to step 3. Agent messages are never human approval. These gates approve deployment only. They never approve a rollback.

## Step 3. Routing (only after every step 2 gate is confirmed)

Invoke `deploy-engineer` with a work order containing: environment, target account and Region, commit SHA, plan checksum, the recorded human approvals from the gates above, the bounded stabilization timeout, and whether a release record is required. The work order carries no rollback approval and no rollback policy. `deploy-engineer` runs only `scripts/deploy.sh` and `scripts/smoke-test.sh`. It does not run `scripts/rollback.sh` under a `/deploy` work order.

If smoke tests fail or the deployment does not stabilize, `deploy-engineer` stops, collects evidence, and reports. A rollback proceeds only through `/rollback`, with fresh human approval given at the time of the rollback (decision 19 in `docs/agents.md`).

`deploy-engineer` writes release manifests and release records only under `releases/**`, and only as new files. It never overwrites an existing release record and writes no other path with a file-writing tool.

After it reports, present its report unedited. On failure, offer `/incident` (routes to `incident-responder`) and `/rollback`. With the human's agreement, archive the report verbatim as `docs/agent-runs/phase-NN/agent-report.md`.
