# Phase 15 prep work order: elasticity, failure-recovery and performance experiment tooling

Human architect: Uzair Azizuddin. Date: 2026-11-23. Source: `docs/course-spec.md`, "Phase 15"; rubric R9 (measured
scale-out and scale-in, dashboard, failure recovery, synchronized timestamps, cost evidence; the load test never calls
the LLM) and R10 (timings at 2-3 dataset sizes). Prepared before the AWS window; nothing here touches AWS.
Mode: LIGHTWEIGHT. Cost: $0. Command forms and report rules as in docs/agent-runs/phase-12/prompt.md, plus
`python3 -m py_compile ...` and `python3 -m unittest discover -s load-tests|experiments ...`. No aws CLI, no docker,
no running of load-tests or experiments scripts (bash -n only); anything else is NOT RUN for the human. Never inspect
credential locations. Never run sbt clean.

## Orchestrator procedure
Step 1 experiment-engineer, then step 2 code-reviewer, one at a time; paste this work order (and the step 1 report into
step 2). Write docs/agent-runs/phase-15/agent-report.md (step 1 verbatim) and review-report.md (step 2 verbatim) with
the Write tool in every case, then stop. BLOCKED-ON another owner: route it and rerun in a fresh context; human: stop.

## Step 1: experiment-engineer
Territory: experiments/**, load-tests/**. Read scripts/run-experiment.sh and the experiment-manifest-v1 contract from
the Phase 13 step 4 report, the Terraform outputs and dashboard names (infra/terraform), and the evidence-graph-api
routes (Phase 10 report).
1. load-tests/: a load generator using only bash and curl (concurrency with xargs -P or background workers) that calls
   only evidence-graph-api read routes (GET /v1/graph/nodes/{id}/neighbors with bounded depth and limit, and GET
   /v1/graph/nodes/{id}) on a fixed list of real node IDs taken from the Phase 7 load files; base URL and node list as
   arguments; bearer token read from the environment variable named in config, never printed; HTTPS with -k (the ALB
   uses a self-signed certificate); a stepped ramp (concurrency steps and step duration as arguments) with hard caps
   (maximum concurrency 64, maximum total duration 20 minutes); one CSV row per request (UTC ISO-8601 start time,
   latency ms, HTTP status, route) under an output directory; --dry-run prints the plan and exits. It never calls
   /v1/query or any route that reaches the LLM.
2. experiments/: manifests in the experiment-manifest-v1 format: elasticity-v1 (load profile chosen so 0.25-vCPU
   evidence-graph-api tasks scale 1 -> 4, then a 30-minute observation after the load stops for scale-in; metrics to
   export: ECS RunningTaskCount, DesiredTaskCount, CPUUtilization, ALB RequestCountPerTarget, TargetResponseTime and
   HTTPCode_Target_5XX, all with UTC timestamps), failure-recovery-v1 (the exact human-run command to stop one
   evidence-graph-api task, and what to measure: time to a new RUNNING task and to a healthy target), performance-v1
   (EMR 10k and 50k timings from run-bounded-pipeline outputs plus the local runs' timings).
3. Collectors and summarizers (python3 standard library only): export CloudWatch metrics for a UTC time range to CSV
   (aws cloudwatch get-metric-data, run by the human in the window), and summarize: scale-out time (load start to 4
   running), scale-in time (load stop to 1 running), latency p50/p95/p99 and error rate per ramp step, task replacement
   time, and EMR timings per size. Unit tests on small synthetic CSV fixtures with hand-checked expected values.
4. A short experiments/README.md with the exact window commands in order, the expected outputs, and the cost bound.
Validation: bash -n on every script, python3 -m py_compile on every Python file, the unit tests, observed output pasted.
Done when: all validation passes.

## Step 2: code-reviewer (one round, read-only)
Check: no load path can reach the LLM; load is bounded (caps enforced, not just documented); the token is never
printed or written; timestamps are UTC and consistent across load CSVs and metric exports; manifests match the
contract; the stop-task command appears only as a human-run step; summarizer arithmetic matches the fixtures.
APPROVE or REQUEST_CHANGES with severity, file:line, failing input and owner.
