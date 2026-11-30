# Phase 17 work order: documentation, final review, and release

Human architect: Uzair Azizuddin. Date: 2026-11-29. Source: docs/course-spec.md, "Phase 17" (read its work order and
create every document at exactly the paths it names), "Final report structure", "Demonstration requirements" and
"Submission". LIGHTWEIGHT. Cost $0. Same orchestrator procedure, safety and report rules as phase-16/prompt.md; write
docs/agent-runs/phase-17/agent-report.md and review-report.md at the end, then stop.

## Step 1: documentation-engineer (README.md and docs/** except docs/agents.md, docs/agent-runs/**, docs/incidents/**)
From verified repository state and committed evidence only; never invent results; every claim links to its evidence.
1. README.md: student Uzair Azizuddin, university email uaziz2@uic.edu; summary; architecture; prerequisites; exact
   build, local test, Terraform plan, deployment, bounded data-run, query, archive and cleanup commands (each must exist:
   check with --help or --dry-run, which are allowed); "Reproducing the agentic workflow" (start Claude Code, validate
   the agent system, invoke agents through the orchestrator, replay one bounded phase, test and review gates, compare
   with the archived run); a DELIVERABLE INDEX pointing to every artifact by exact path (agents, hooks, phase records,
   evaluation, evidence manifests, report, diagrams, runbook, demo script, autograder response); links to the video and
   final report via docs/agent-runs/phase-17/submission-links.md (human-owned; the human adds the video URL);
   deployed application: not available (torn down 2026-11-29 20:36 CST, inventory in the window-2 gate); resource
   inventory and cleanup date; instructor-approved deviations; known limitations.
2. docs/report.md: the 25 sections of "Final report structure", coherent paragraphs, explaining why each technology is
   used, using docs/evaluation.md for results and the phase gates for process. Include: cost table per provider;
   incidents (window 1 Terraform state lines printed by agent greps, credential-location listing, DEBUG wire logging in
   AWS, host crashes, off-list commands) with remediation; failures (window 1 empty evidence, window 2 audit/ledger,
   ACM clock skew, upload resets); threats to validity; limitations (single core node EMR; in-process vector substitute
   for S3 Vectors approved 2026-11-19; us-east-2; emulator suite blocked on authentication, emulator bonus not pursued;
   27 advisory hook shellcheck findings; known minors from the gates; not-fully-evaluated items).
3. docs/architecture.md (build-time and runtime diagrams in Mermaid), docs/data-lineage.md (DBLP and enrichment ->
   Hadoop -> ER -> Spark -> load files -> Neptune / DynamoDB / S3 / vector subset -> evidence -> answer, with schema
   versions and run IDs), docs/runbook.md (deploy, smoke, load, demo, archive, cleanup, with the window lessons: MTU,
   clock check, upload retries, force-new-deployment after data loads), docs/demo-script.md (the demonstration
   requirements in order with the exact command or file for each), and any other path the Phase 17 work order names.
4. docs/testing-matrix.md: three-way table per store (local fakes / AWS Emulator: blocked on authentication / real AWS
   in windows 1-2), each cell pointing to evidence.
5. docs/autograder-response.md: one line per V1 1.0.8 finding (P01 fixed by gates; E02 false positive: phase 0 created
   the first agent; E03 historical format, see docs/agent-runs/report-conventions.md; K01/K02 synthetic fixtures;
   V01 docstring ARN formats; helper-assertion warnings; C03 TaskForge only in the course spec; W01 fixed by this phase),
   plus V2 (dataset 8/8, Hadoop 10 met 2 partial, Spark 11/11) and V3 (factory 10/10) summaries.
Run a link check on README.md and docs/*.md (relative links resolve). Done when every required path exists.

## Step 2: code-reviewer (final review, one round)
Check: every README command exists in the repository; every number in report and README matches evaluation or gate
records; no invented results; no secret, account ID or private IP in docs; required Phase 17 paths exist; deliverable
index complete; limitations honest. APPROVE or REQUEST_CHANGES.
