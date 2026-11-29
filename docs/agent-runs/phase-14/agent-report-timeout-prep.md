]633;E;echo "# Phase 14 timeout prep: agent reports (recorded verbatim by the human from the orchestrator's scratchpad)";03600dc1-a810-4e2f-a8a7-0b2c7fb8a3f1]633;C# Phase 14 timeout prep: agent reports (recorded verbatim by the human from the orchestrator's scratchpad)

## step1-infra-engineer-report.md

STATUS: BLOCKED-ON
OWNER: infra-engineer
WORK ORDER: Phase 14 work order "deploy-time timeout settings before window 2" (2026-11-29), Step 1 only
FILES CREATED: none
FILES MODIFIED:
- /home/rezas/ScholarChain/infra/terraform/modules/compute/variables.tf (new input runtime_tuning with bounds and cross-check validations; validation on environment that refuses the four tuning names)
- /home/rezas/ScholarChain/infra/terraform/modules/compute/main.tf (local runtime_tuning_env merged into every service container environment)
- /home/rezas/ScholarChain/infra/terraform/environments/course/variables.tf (four new variables; alb_idle_timeout_seconds description now points at the deadline variable)
- /home/rezas/ScholarChain/infra/terraform/environments/course/main.tf (module "compute" gets runtime_tuning)
- /home/rezas/ScholarChain/infra/terraform/environments/course/locals.tf (comment only)
- /home/rezas/ScholarChain/infra/terraform/environments/course/course.tfvars.example (four entries at the defaults plus the window-2 suggestion)
- /home/rezas/ScholarChain/infra/terraform/README.md ("Service environment": table, rules, first-apply note)
COMMANDS RUN:
- terraform fmt -check -recursive -no-color infra/terraform -> exit 0 (final run; two earlier runs failed on alignment I introduced in main.tf, now fixed)
- terraform -chdir=infra/terraform/environments/course validate -no-color -> "Success! The configuration is valid." exit 0 (no state read, no init needed). The first run failed with "Duplicate variable declaration" for neptune_query_timeout_ms, see ASSUMPTIONS.
- command -v tflint -> not installed
- checkov -d <course env> and -d <modules/compute> --framework terraform with skip paths for the Terraform state files -> BLOCKED by guard-dangerous.sh before it ran (see BLOCKED-ON EVIDENCE)
- read-only greps with --include='*.tf' --include='*.md' --include='*.sh' over infra/ and scripts/; read-only reads of config/scholarchain.conf and ConfigLoader.scala:1800-1872
- no terraform plan, no apply, no AWS call; no *.tfvars, state or credential file read
TEST RESULTS: No Terraform test or script test covers task-definition environment variables (scripts/tests/test-scripts.sh does not cover them; there are no *.tftest.hcl files). None added or updated. sbt check not run: nothing it covers was touched. bash -n not applicable: no script changed.
VALIDATION RESULTS:
- terraform fmt -check: PASS (exit 0)
- terraform validate (course, which includes modules/compute): PASS
- tflint: SKIPPED (not installed)
- checkov: NOT RUN (hook block, see BLOCKED-ON EVIDENCE)
- Mapping of variable -> container env (all three services: query-api, evidence-graph-api, job-worker):
  retrieval_graph_timeout_ms (default 5000) -> SCHOLARCHAIN_RETRIEVAL_GRAPH_TIMEOUT_MS
  neptune_client_query_timeout_ms (default 5000) -> SCHOLARCHAIN_NEPTUNE_QUERY_TIMEOUT_MS
  api_synchronous_deadline_ms (default 15000) -> SCHOLARCHAIN_SYNCHRONOUS_DEADLINE_MS
  api_max_threads (default 16) -> SCHOLARCHAIN_API_MAX_THREADS
- Validation blocks: graph timeout 1000..30000 and <= client timeout and <= deadline; client timeout 1000..30000 and <= deadline and <= server-side neptune_query_timeout_ms; deadline 5000..50000 and < alb_idle_timeout_seconds * 1000; pool 4..64; all whole numbers. The compute module re-checks the bounds and the graph-timeout cross-checks.
ASSUMPTIONS:
- The name neptune_query_timeout_ms already exists in the course environment for the Neptune server-side DB parameter neptune_query_timeout (default 20000, range 10000..120000). The client-side variable is therefore named neptune_client_query_timeout_ms. The environment variable name is still exactly SCHOLARCHAIN_NEPTUNE_QUERY_TIMEOUT_MS. I added a check that the client timeout is at or below the server-side one, so the server does not end queries first. This check is not in the work order.
- "Graph timeout 12000 ms" for window 2 applies to both graph timeouts. ConfigLoader refuses graphTimeoutMs above queryTimeoutMs, so the documented suggestion is retrieval_graph_timeout_ms = 12000, neptune_client_query_timeout_ms = 12000, api_synchronous_deadline_ms = 25000.
- All three services get all four values. Every service runs the ConfigLoader cross-checks (graphTimeoutMs <= queryTimeoutMs and <= synchronousDeadlineMs). If one service were left out, it would keep the config defaults and could refuse to start once the timeout is raised above 15000.
- "Graph pool size" maps only to SCHOLARCHAIN_API_MAX_THREADS. SCHOLARCHAIN_API_MAX_QUEUED_REQUESTS (64) is not exposed, because the work order did not ask for it.
- The "environment README" is infra/terraform/README.md. environments/course has no README, and I did not create one.
- neptune_client_query_timeout_ms <= deadline follows the R4 tuning guidance. ConfigLoader does not enforce it.
RISKS:
- Plan effect: unchanged tfvars keep today's runtime values, but each container environment gains four entries. The first plan after this change will therefore show the three aws_ecs_task_definition resources replaced (new revisions; stateless) and in-place updates of the three ECS services (rolling deploy). No stateful resource is touched. No IAM change, no new resource, no cost change.
- api_max_threads is not graph-only. It also sizes the store, vector, workflow and HTTP pools in every service.
- checkov was not run on the changed directories, so there is no security scan evidence for this change.
- Config files edited later (domain-engineer) no longer change these four values in ECS, because the task environment overrides them.
MANUAL ACTION REQUIRED:
- Human: run checkov on infra/terraform/environments/course and infra/terraform/modules/compute outside the agent session, or authorize a specific checkov command in a repair record. Install tflint if a tflint result is wanted.
- Human, in window 2: set the four values in course.tfvars if tuning is wanted, then plan through scripts/plan.sh and expect the three task-definition replacements described above.
BLOCKED-ON OWNER: human
BLOCKED-ON EVIDENCE: The blocked command was a loop over the two changed directories running `timeout 600 checkov -d "$d" --framework terraform --skip-path terraform.tfstate --skip-path terraform.tfstate.backup --skip-path '.*\.tfvars$' --compact --quiet`. Hook message: "BLOCKED by .claude/hooks/guard-dangerous.sh / What: command referencing secret material (... Terraform state) / Why: Secret values must never be read into an agent transcript, printed, or copied ...". The command named the state files only to exclude them. Under the guard rule, I did not retry checkov in any other form.
NEXT GATE: Step 2 code-reviewer (one round), after the human resolves or waives the checkov block
