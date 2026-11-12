---
description: Route a controlled ScholarChain experiment or evaluation to experiment-engineer, which runs only approved manifests through approved scripts and preserves immutable raw results. Performs no experiment itself.
argument-hint: <experiment-id or manifest path>
---

# /experiment

Responsible agent: `experiment-engineer`. You, the orchestrator, route. You do not run load generators, scripts, or cloud commands yourself, and nobody changes production algorithms to improve a result.

Experiment: `$ARGUMENTS`

## Prerequisites

1. A committed manifest exists under `experiments/` (or `load-tests/`) recording commit SHA, dataset snapshot, configuration, resource limits, Region, and expected run IDs. If not, the first step is for `experiment-engineer` to author it.
2. The approved runner exists (`scripts/run-experiment.sh` or the manifest-driven equivalent). If not, report `BLOCKED-ON infra-engineer`.
3. The target environment is deployed and healthy (see `/deploy`).

## Human gates

1. The human approves the manifest, the budget, and the capacity bounds (EMR, ECS maximums, SQS workers, model-call concurrency and token budgets).
2. Failure-injection experiments must be safe and non-destructive; the human approves the exact failure to inject.
3. The human approves running cloud-facing scripts (the permission layer also asks).

## Routing

Invoke `experiment-engineer` with the approved manifest and gates. It runs the experiment, freezes raw results, derives tables and plots with committed scripts, and reports failures as well as successes. After raw outputs are frozen, route write-up work to `documentation-engineer`. Route any production defect found to its owner from `docs/agents.md`.
