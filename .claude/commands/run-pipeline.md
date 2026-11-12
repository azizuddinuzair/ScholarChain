---
description: Route a bounded ScholarChain Hadoop and Spark data pipeline run through the approved scripts/run-bounded-pipeline.sh, executed by deploy-engineer after human gates. Performs no cloud action itself.
argument-hint: <environment> <dataset-snapshot> <bounded-manifest>
---

# /run-pipeline

Responsible agent: `deploy-engineer` executes `scripts/run-bounded-pipeline.sh`. Pipeline code belongs to `hadoop-engineer`, `entity-resolution-engineer`, and `spark-engineer`; the script belongs to `infra-engineer`. You, the orchestrator, route. You do not submit EMR steps, create clusters, or run the script yourself.

Arguments: `$ARGUMENTS` (environment, dataset snapshot, bounded manifest or subset rule).

## Prerequisites

1. `scripts/run-bounded-pipeline.sh` exists and is ratified. If not, report `BLOCKED-ON infra-engineer`.
2. The dataset snapshot and subset rule appear in `datasets/dataset-manifest.yaml`. If not, report `BLOCKED-ON dataset-engineer`.
3. `sbt check` passed for the commit, and job artifacts were packaged from that commit.
4. The working tree is clean.

## Human gates

1. The human confirms environment, account, Region, dataset snapshot, and the EMR capacity bounds (minimum, maximum, instance types) in the manifest.
2. The human confirms the cost bound and that ephemeral clusters terminate after the run.
3. The human approves running the script (the permission layer also asks).

## Routing

Invoke `deploy-engineer` with the approved work order. It records commit SHA, dataset snapshot, run IDs, configuration, output locations, counters, and duration. Present the report unedited. Route job failures to the owning engineer from `docs/agents.md`. Elasticity measurements are experiments: use `/experiment` instead.
