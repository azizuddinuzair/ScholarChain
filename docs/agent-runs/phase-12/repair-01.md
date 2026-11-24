# Phases 12-13 repair 01

Date: 2026-11-23, about 19:45 CST. Human architect: Uzair Azizuddin.
Source: step 5 review under "# Resume 01" (Phase 12 APPROVE pending the human plan; Phase 13 REQUEST_CHANGES with
majors M1-M4, minors m1-m6, question Q2). Work order: docs/agent-runs/phase-12/prompt.md with
docs/agent-runs/phase-12/resume-01.md (procedure, command forms, report and evidence rules apply). This file sits in
phase-12/ as prompt.md procedure item 6 says, although the findings are in Phase 13.

## Human rulings
R1. M1: scripts/cleanup.sh must not fail when a run-record folder is missing; it reports it and continues. The gate
    replay `bash scripts/cleanup.sh --confirm 0000000000000000000000000000000000000000000000000000000000000000 --dry-run`
    must exit with the documented refusal code for a wrong checksum, not an error at line 221.
R2. M2: before emptying any bucket, cleanup.sh verifies that the destroy can succeed: cleanup_mode = true in the
    applied variables, and deletion protection off on the Neptune cluster and every DynamoDB table (read-only describe
    calls). Otherwise it refuses and changes nothing. The course tfvars sets cleanup_mode = true from the start (a
    one-day environment); persistent-environment defaults stay protective.
R3. M3: no AWS resource survives cleanup. archive-evidence.sh also downloads the bulk evidence to a local folder
    outside the repository (path from a variable, default ~/scholarchain-evidence/<timestamp>/) and records SHA-256
    checksums in the committed evidence/ manifest. cleanup.sh deletes the S3 copy only after verifying the local copy
    against those checksums, and records "S3 copy removed at cleanup; local copy verified" with the time in the
    after-inventory. The committed manifests and the demo video are the graded evidence.
R4. M4: in scope, infrastructure only, no new application code. Add a graph-loader ECS task definition (public AWS CLI
    v2 image from public ECR, in the VPC with the task security group allowed to reach Neptune, 0.25 vCPU) with a task
    role limited to neptune-db:StartLoaderJob, GetLoaderJobStatus and connect on the cluster; the Neptune cluster keeps
    the loader role that reads only the load-file prefix. Add scripts/load-graph.sh: uploads the Phase 7 load files
    (paths and format from the Phase 7 records) to the load prefix, runs the task with `neptunedata start-loader-job`
    (endpoint from Terraform output), polls get-loader-job-status with a bounded timeout, and records the load ID,
    counts and status under target/release/; strict mode, markers, --help, --dry-run, no prompts. Fargate total stays
    within 4 vCPU while it runs.
R5. Minors m1-m6: fix only those that are one-line changes in scripts/**; carry the rest as known limitations. m5 (the
    accepted build.sbt and project/DockerLocal.scala change) needs nothing.
R6. Q2 (tests that may use the AWS SDK default credential chain, which can read ~/.aws): carried to Phase 11
    (test-engineer: prove no test can reach real AWS).
R7. Step 2' ran `find /`, which listed credential folders' entries: recorded as an incident with resume-01 R8; guard
    gap carried. Agents never search from / or the home directory.
R8. Pipeline inputs: infra-engineer states in its report the exact DBLP slice files run-bounded-pipeline.sh expects for
    --works 10000 and 50000 and whether they exist in the repository's data paths (ls only); if missing, it names what
    dataset-engineer must produce. No new data work in this repair.

## Repair steps (fresh context each, one at a time)
A. infra-engineer (infra/**, scripts/**): R1-R5 and R8. Validation: terraform fmt -check, validate, checkov (new
   findings justified), bash -n and shellcheck (if installed) on changed scripts, `bash scripts/check.sh` once with its
   tail pasted; list the exact --help and --dry-run lines for every changed or new script for the human gate replay.
B. code-reviewer (read-only, one round): the repair diff against R1-R5 and R8, plus a re-check that the Phase 12
   approval still holds after the infra/** changes. APPROVE or REQUEST_CHANGES with severity, file:line, failing input,
   owner.
Paste prompt.md, resume-01.md, this file and the step 5 review into both prompts, and the step A report into step B.

## Records
Append with the Edit tool, never overwrite: the step A report to docs/agent-runs/phase-13/agent-report.md under
"# Repair 01"; the step B review to both docs/agent-runs/phase-12/review-report.md and
docs/agent-runs/phase-13/review-report.md under "# Repair 01". Then stop.
Loop limit: this is the only repair round; remaining findings become known limitations in the gate.
