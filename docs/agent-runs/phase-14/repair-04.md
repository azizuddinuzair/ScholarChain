# Phase 14 window repair 04: Neptune instance class for the bulk load

Date: 2026-11-25, about 20:15 CST. Human architect: Uzair Azizuddin.
Source (human-run evidence): with Neptune egress fixed, load-graph.sh fails with OUT_OF_MEMORY_ERROR on
neptune/nodes/ResearcherMetrics/part-00000.csv (recordNum 0), at --parallelism MEDIUM (first run) and again at LOW
with --mode RESUME. The file is normal (77 MB, 153,168 rows, 26 columns, longest line 960 characters); the instance is
db.t4g.medium (4 GB). AWS advises against bulk loads on burstable t classes. The course variable
neptune_preferred_instance_classes only allows db.t4g.medium and db.t3.medium (validation, variables.tf:472-481); the
module applies instance changes immediately (modules/neptune/main.tf apply_immediately = true).

## Human rulings
R1. Allow db.r6g.large in neptune_preferred_instance_classes (validation and description), documented as load-time
    sizing for the bounded course window (cost about $0.35/hour versus about $0.09; teardown follows the window); keep
    db.t4g.medium as the default. No other Neptune, IAM or stateful change; the plan must show only an in-place update
    of the Neptune instance's instance class (0 destroy, 0 replace).
R2. Update infra/terraform/README.md's cost and stateful-safety notes for the larger class.

## Steps (fresh context each)
A. infra-engineer (infra/**): R1-R2. Validation: terraform fmt -check, validate, checkov. No plan.
B. code-reviewer (read-only, one round): R1-R2 met, nothing else changed; APPROVE or REQUEST_CHANGES with file:line.
Paste docs/agent-runs/phase-12/prompt.md (command forms, report rules), this file and the step A report as needed.

## Records
Append to docs/agent-runs/phase-14/agent-report.md and review-report.md under "# Window repair 04" with the Edit tool.
Then stop.
