---
description: Route a ScholarChain rollback to the prior approved revision through scripts/rollback.sh, with autonomy limited to that script. Performs no rollback itself.
argument-hint: <environment> <target-revision> <reason>
---

# /rollback

Responsible agent: `deploy-engineer` is the only agent that executes `scripts/rollback.sh`, and only after the human approves it. `incident-responder` diagnoses, recommends a rollback with evidence, and records the incident under `docs/incidents/`. It never executes `scripts/rollback.sh`. You, the orchestrator, route. You do not run rollback scripts, Terraform, or AWS commands yourself, and you never send a rollback execution work order to `incident-responder`.

Arguments: `$ARGUMENTS` (environment, target revision or image digest, reason).

## Prerequisites

1. `scripts/rollback.sh` exists and is ratified. If not, report `BLOCKED-ON infra-engineer`.
2. The target revision is a previously deployed, approved revision recorded in an archived deployment report.
3. Evidence of the failure exists (smoke-test output, alarm, or incident record).

## Limits on autonomous action

- Allowed, for `deploy-engineer` only: `scripts/rollback.sh` to the named prior revision, followed by `scripts/smoke-test.sh`.
- Not allowed without a new human decision: Terraform changes, data repair or deletion, schema changes, scaling beyond approved bounds, secret or IAM changes, or rolling forward to an unapproved revision.
- Destructive or data-integrity questions escalate to the human.

## Human gates

1. The human confirms the environment, account, Region, and target revision.
2. The human approves running `scripts/rollback.sh` (the permission layer also asks).

## Routing

1. If no incident record exists, first invoke `incident-responder` to collect read-only evidence, write the incident record, and state its rollback recommendation.
2. After the human approves, invoke `deploy-engineer` with the approved rollback work order.
3. Present both reports unedited. Route code defects to the module owner and infrastructure defects to `infra-engineer`.
