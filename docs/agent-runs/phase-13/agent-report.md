# Phase 13 agent report (Phases 12-13 session, steps 3 and 4)

Written by the orchestrator.

## Step 3: build-engineer (Phase 13a: container images)

NOT RUN. The session stopped after Step 2 returned STATUS: BLOCKED-ON, BLOCKED-ON OWNER: human (terraform plan failed: the agent shell has no AWS credentials). See docs/agent-runs/phase-12/agent-report.md, Step 2.

## Step 4: infra-engineer (Phase 13b: scripts)

NOT RUN, for the same reason.

# Resume 01

Assembled verbatim by the orchestrator from the subagent final reports (docs/agent-runs/phase-12/resume-01.md).

## Step 3: build-engineer (Phase 13a: container images)

I finished step 3: three service images build locally, and `sbt check` passed after my last edit. The first `sbt check` run failed on one test while memory was nearly exhausted; the rerun passed everything.

**Images** (observed in `docker image ls`; each is 699 MB on disk, 214 MB content, base Corretto image 541 MB / 142 MB):

| Image | Main class | Port |
|---|---|---|
| `scholarchain-query-api:local` | `scholarchain.services.queryapi.QueryApiMain` | 8080 |
| `scholarchain-evidence-graph-api:local` | `scholarchain.services.evidencegraph.EvidenceGraphApiMain` | 8081 |
| `scholarchain-job-worker:local` | `scholarchain.services.worker.JobWorkerMain` | 8082 |

`sbt "show services/Compile/discoveredMainClasses"` confirmed all three main class names.

**How the Dockerfile works:** there is one file, `/home/rezas/ScholarChain/docker/services/Dockerfile`, with a shared base stage and one final stage per service, chosen with `--target`.
- **Base image:** Amazon Corretto 17, pinned by tag and digest.
- **User:** non-root (UID/GID 10001). The jar and config file are owned by root and read-only.
- **Contents:** the services jar plus `config/scholarchain.conf`, in the working directory `/opt/scholarchain`.
- **Heap:** set from the container size (`MaxRAMPercentage=75`), never a fixed `-Xmx`. ECS replaces this default with its own `JAVA_TOOL_OPTIONS`.
- **Image contract from step 2 is met:** each stage starts its main class directly and sets no default arguments, so the ECS command (`--cap-dollars`, `--cap-calls`) is appended. Runtime output goes under `/tmp`.
- **No secrets:** none in any layer or build argument; secrets arrive only as environment variables at run time.

**Build context:** the new `.dockerignore` excludes everything except the services jar and `config/scholarchain.conf`, so the context is 43.11 MB. Docker here has no buildx and uses the legacy builder, which cannot match a wildcard in the middle of a re-included path. The jar path is therefore written literally (`scala-3.3.7`). If the Scala version changes, this line and the jar path default in the Dockerfile must change too, or the build fails with "file not found".

**`.gitignore`:** added the Terraform crash logs, override files and CLI config files. `.terraform/`, `*.tfstate*`, `*.tfplan` were already there. The lock file and `course.tfvars.example` stay tracked.

**Decision for you:** I also changed `build.sbt` and `project/DockerLocal.scala`, which are mine but outside this step's listed territory. `sbt dockerLocal` (a documented command) built one image from an older packaging layout whose start script never existed, so it would have broken with the new Dockerfile. It now builds the jar and then the three `scholarchain-<service>:local` images. If you'd rather keep this step to its listed files, those two edits can be reverted, and `sbt dockerLocal` stays broken.

**The first `sbt check` failure:** `QueryApiSuite` "idempotent repeat replays the stored response" got HTTP 504 instead of 200 after 11.6 s, with about 370 MiB of memory available and heavy swapping. The same suite passed 20/20 in the rerun. My changes touch no application source, test or library. I'm treating it as a timing flake under memory pressure, not proven; it may recur when the machine is loaded.

**Command for step 4's `package.sh`:**
`sbt services/assembly`, then for each service `docker build --file docker/services/Dockerfile --target <service> --tag <repo>:<git-sha> .` from the repository root.

```text
STATUS: COMPLETE
OWNER: build-engineer
WORK ORDER: Phases 12-13 resume 01 (docs/agent-runs/phase-12/resume-01.md), resume step 3 = prompt.md step 3 unchanged (Phase 13a: container images)
FILES CREATED: none
FILES MODIFIED: docker/services/Dockerfile, .dockerignore, .gitignore, build.sbt (dockerLocalServices task and its description only), project/DockerLocal.scala
BUILD OUTPUTS: target/p13-step3-docker.log (first sbt dockerLocal: failed at COPY, .dockerignore wildcard), target/p13-step3-docker2.log (sbt dockerLocal: three images built and tagged), target/p13-step3-check.log (first sbt check: failed, QueryApiSuite 504), target/p13-step3-check2.log (sbt check: success), modules/services/target/scala-3.3.7/scholarchain-services-0.1.0.jar (43,052,468 bytes), local Docker images scholarchain-query-api:local (f597c1ca54ef), scholarchain-evidence-graph-api:local (a109a80630fd), scholarchain-job-worker:local (631ef8b1414d), .claude/.last-test-run (updated only by markTestRun)
COMMANDS RUN: ls, cat, grep, sed -n, find, git status, git check-ignore (inspection); docker --version (29.1.3); docker image ls (twice); free -h and df -h; nohup sbt -batch scalafmtSbt services/assembly "show services/Compile/discoveredMainClasses" dockerLocal > target/p13-step3-docker.log (assembly OK, three main classes listed, docker build failed at COPY: jar excluded by .dockerignore); nohup sbt -batch dockerLocal > target/p13-step3-docker2.log (success, 3 images); nohup sbt -batch check > target/p13-step3-check.log (FAILED: services/Test/test, QueryApiSuite 1 of 57 failed, 504 vs 200); nohup sbt -batch check > target/p13-step3-check2.log (success, 1013 s); timeout 160 tail --pid=<sbt JVM pid> -f /dev/null with free -h repeatedly (lowest point: 363 MiB available plus 3.5 GiB free swap, above the 1 GiB stop rule); pgrep, ps. Off-list: `sleep 0` twice (no effect), `docker buildx version` (read-only, reported buildx missing). Three tail waits were mistakenly issued in parallel and returned at once; no harm. No docker run or push, no AWS call, no terraform command, no script run, no credential location touched.
TEST RESULTS: Final sbt check (target/p13-step3-check2.log), run after the last edit: [success] Total time: 1013 s. Passed totals: 270 (1 ignored), 57, 268, 101, 62, 138, 509, 183, 120 = 1,708 tests, 0 failed. Earlier sbt check (target/p13-step3-check.log) FAILED: QueryApiSuite "idempotent repeat replays the stored response; a different body with the key is 409" obtained 504 instead of 200 (QueryApiSuite.scala:142) under memory pressure; all other suites passed; the marker was not updated by that run. No stop-hook "tests not verified" warning occurred.
VALIDATION RESULTS: verifyHadoopClasspath OK (entityResolution Compile 10 / Runtime 11, hadoop Compile 17 / Runtime 12 entries, 0 forbidden; no AWS SDK, hadoop-aws or LLM client libraries). verifySparkClasspath OK (Compile 196, Runtime 11, 0 forbidden). verifyPlatformPin OK (scala3 3.3.7, Spark 4.1.x <= 4.1.1, Hadoop 3.4.x <= 3.4.2; scalac -release 17 unchanged). markTestRun updated the marker. Build context 43.11 MB (jar plus config only). Module graph unchanged; no new internal edge; version ledger unchanged (no dependency or plugin change). Environment input surface of the build unchanged. Images were built only; they were not started (docker run is not on the allowed command list), so the ENTRYPOINT was not run inside a container.
ASSUMPTIONS: (1) Images are x86_64 (the build host's architecture), matching the task definition's runtime_platform X86_64. (2) Copying config/scholarchain.conf (versioned, secret-free; local-placeholders.conf excluded) into the image is the intended way to meet the step 2 contract "working directory holds config/". (3) Runtime prompts and schemas load from the classpath (Prompts.scala), so no prompts/ files are needed in the image. (4) Changing build.sbt and project/DockerLocal.scala, which are mine but outside this step's listed territory, is acceptable so that the documented sbt dockerLocal command matches the new Dockerfile.
RISKS: (1) The .dockerignore jar path and the SERVICES_JAR default name scala-3.3.7 literally; a Scala version change requires updating both (fails loudly, not silently). (2) The legacy builder has no COPY --chmod, so RUN chmod -R duplicates the jar layer (~43 MB uncompressed per image). (3) The legacy builder builds every earlier stage for each --target (cached, so only time). (4) The entrypoints are verified by build only, not by a container run; the first ECS deploy or a human docker run is the first execution. (5) QueryApiSuite's idempotent-repeat test returned 504 once under memory pressure; it may recur on a loaded machine (owner: service-engineer if it recurs). (6) JAVA_TOOL_OPTIONS makes the JVM print "Picked up JAVA_TOOL_OPTIONS" on stderr at start (cosmetic). (7) Off-list commands (sleep 0, docker buildx version) are listed under COMMANDS RUN.
MANUAL ACTION REQUIRED: none for this step. Optional at the gate: start an image locally (for example docker run --rm scholarchain-evidence-graph-api:local with the needed environment) to see the entrypoint run; this was not done because docker run is not on the allowed command list.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Resume step 4 (infra-engineer). package.sh builds with: sbt services/assembly (plus hadoop/assembly and sparkAnalytics/assembly, or sbt packageJobs), then for each service: docker build --file docker/services/Dockerfile --target <query-api|evidence-graph-api|job-worker> --tag <ECR repository URL>:<git sha> . from the repository root (optionally --build-arg SERVICES_JAR=<path>). Docker here has no buildx (legacy builder).
```

## Orchestrator note (resume 01)

Human ruling (2026-11-23, this session, verbatim): "build-engineer's edits to build.sbt and project/DockerLocal.scala in step 3 are accepted (its own territory; they fix sbt dockerLocal for the new images); in step 5, code-reviewer must also review those two files and step 3's first sbt check failure (QueryApiSuite 504 under memory pressure, passed on rerun)."

## Step 4: infra-engineer (Phase 13b: scripts)

I've written the Step 4 (Phase 13b) scripts, and `bash scripts/check.sh` passed after my last edit. That run includes the full `sbt check`: 1,708 tests, 0 failed. I ran no other script, no `aws` CLI call, no `docker` command and no `terraform plan`, and I didn't touch any credential location.

**`check.sh` tail, observed after the last edit** (log `target/p13-step4-check.log`, per-check logs in `target/check/20261124T005136Z/`):
```
agent-file validation        PASS
settings JSON parse          PASS
bash -n                      PASS
hook tests                   PASS      (RESULT: 392 passed, 0 failed, 392 total)
scalafmt check               PASS
sbt check                    PASS      ([success] Total time: 1062 s, completed Nov 23, 2026, 7:10:21 PM;
                                        markTestRun: updated .claude/.last-test-run)
terraform fmt -check         PASS
terraform validate           PASS      (Success! The configuration is valid.)
shellcheck                   SKIPPED (NOT INSTALLED)
[check] RESULT: PASS
```
I also ran `bash -n` on all 12 shell files directly: all OK. `terraform fmt -check` exited 0 and `terraform validate` succeeded. There are no `us-east-1` literals and no 12-digit numbers in `scripts/` or `infra/`.

**How the rulings are met:**
- **R1 (Region):** every script takes the Region from `--region` or the Terraform `region` output, and fails if the two differ.
  - `plan.sh` reads `aws_region` from the variables file and checks it against the plan's own value.
  - `deploy.sh` uses the plan record's Region and refuses if the applied environment's Region differs.
- **R3 (EMR shape):** `run-bounded-pipeline.sh` builds the instance groups from the `emr` output.
  - In multi-node mode it creates 1 primary plus `core_instance_count` core instances; in single-node mode it creates no core group. All instances are on-demand.
  - It refuses if `total_vcpus` is above `ec2_vcpu_quota`.
  - It sets `--auto-terminate` and an `IdleTimeout` policy. If the bounded wait times out or the run is interrupted, it terminates only the cluster it created.

**Choices you should know about:**
- **Registries stage.** Images can't be pushed before the ECR repositories exist, so `plan.sh` has `--stage registries`, which targets only the repositories and their lifecycle policies. The order is: registries plan, deploy, `package.sh --push`, full plan, deploy. A full plan without pushed image tags is refused, unless you pass `--allow-placeholder-images` for a review-only plan, which `deploy.sh` then refuses.
- **Deploy guards.** `deploy.sh` applies exactly the recorded plan file. It refuses a dirty tree, a plan commit other than HEAD, a plan made on a dirty tree, or a checksum mismatch. It also refuses a different account (compared on the last four digits) or any service running above `min_tasks`. At baseline all three services rolling at once need 2.0 of the 4 vCPU quota (R2). Terraform can't deploy one service at a time from one plan file, so the baseline check is the guard instead.
- **Rollback.** I added two small Terraform changes. `skip_destroy = true` on the task definitions keeps old revisions ACTIVE, so `rollback.sh` can go back to them; `cleanup.sh` deregisters the leftovers. New outputs `default_tags` and `name_prefix` supply the EMR cluster tags and the cleanup filter. Neither adds a resource, so the expected plan is still 170 to add.
- **Account IDs.** Records hold `family:revision` and `repository:tag@digest`, never ARNs. Output and records are masked to the last four digits. `plan.sh` reads `terraform show -json` in memory only, because that form can contain secret values in clear text.
- **Smoke test.** The API has no per-request call cap. The script sends exactly one live query (a structured benchmark request, so no planner call); the per-task `--cap-calls` stays the hard limit. It saves `/metrics` before and after the query so you can compare LLM counts. The token goes to curl on stdin, never on a command line.
- **Cleanup.** `--confirm` also refuses if a fresh inventory differs from the listed one. It destroys through a destroy plan whose output is shown. It empties the evidence bucket too, so after cleanup the bulk evidence exists only in `target/evidence/<stamp>/bulk/` and the manifests under `evidence/`.
- **`emr-smoke-run.sh` is kept.** I added a SUPERSEDED note at the top and changed nothing else.

**Commands for you to replay at the gate** (not run by me; the scripts are mode 644, so call them through `bash`):
```
bash scripts/package.sh --help
bash scripts/package.sh --dry-run
bash scripts/package.sh --push --dry-run
bash scripts/plan.sh --help
bash scripts/plan.sh --stage registries --dry-run
bash scripts/plan.sh --dry-run --allow-placeholder-images
bash scripts/deploy.sh --help
bash scripts/deploy.sh --dry-run --approved-plan-sha256 0000000000000000000000000000000000000000000000000000000000000000
bash scripts/rollback.sh --help
bash scripts/rollback.sh --dry-run --approved-by-human "Uzair Azizuddin"
bash scripts/smoke-test.sh --help
bash scripts/smoke-test.sh --dry-run
bash scripts/run-bounded-pipeline.sh --help
bash scripts/run-bounded-pipeline.sh --works 10000 --hadoop-only --dry-run
bash scripts/run-bounded-pipeline.sh --works 50000 --er-run-id 0123456789abcdef --dry-run
bash scripts/run-experiment.sh --help
bash scripts/run-experiment.sh --manifest experiments/example.json --dry-run   (fails with exit 4 until experiment-engineer writes a manifest)
bash scripts/archive-evidence.sh --help
bash scripts/archive-evidence.sh --dry-run
bash scripts/cleanup.sh --help
bash scripts/cleanup.sh --list --dry-run
bash scripts/cleanup.sh --confirm 0000000000000000000000000000000000000000000000000000000000000000 --dry-run
bash scripts/check.sh --help
```

```text
STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: Phases 12-13 resume 01 (docs/agent-runs/phase-12/resume-01.md), resume step 4 = prompt.md step 4 (Phase 13b: scripts) with rulings R1 (Region from a variable or Terraform output) and R3 (run-bounded-pipeline.sh creates the cluster shape selected by emr_mode)
FILES CREATED: scripts/lib/common.sh, scripts/check.sh, scripts/package.sh, scripts/plan.sh, scripts/deploy.sh, scripts/rollback.sh, scripts/smoke-test.sh, scripts/run-bounded-pipeline.sh, scripts/run-experiment.sh, scripts/archive-evidence.sh, scripts/cleanup.sh
FILES MODIFIED: scripts/emr-smoke-run.sh (SUPERSEDED note in the header only; kept, not removed), infra/terraform/environments/course/outputs.tf (new outputs name_prefix and default_tags), infra/terraform/modules/compute/main.tf (skip_destroy = true on aws_ecs_task_definition, for rollback.sh), infra/terraform/README.md (new section "Scripts and the window workflow (Phase 13)"; human action 3 now includes the registries stage)
BUILD OUTPUTS: target/p13-step4-check.log (check.sh run, RESULT: PASS); target/check/20261124T005136Z/01-validate-agent-files.log, 02-json.log, 03-bash-n.log, 04-test-hooks.log, 05-scalafmt.log, 06-sbt-check.log, 07-terraform-fmt.log, 08-terraform-validate.log; .claude/.last-test-run (updated only by markTestRun inside sbt check); infra/terraform/environments/course/.terraform/ (refreshed by check.sh's terraform init -backend=false; gitignored)
COMMANDS RUN: Inspection: ls, grep, find, head, wc, git status, git check-ignore, plus Read-tool reads (scripts/emr-smoke-run.sh, the Terraform outputs, variables, locals and compute module, the infra README, the Phase 10 D68 and D71 report sections, the services HTTP code, core QueryApi.scala, benchmark-v1-requests.json, the hadoop README, build.sbt, the Dockerfile). bash -n on all 12 shell files (all OK). cd infra/terraform && terraform fmt -check -recursive (exit 0); terraform validate (success). bash scripts/check.sh --dry-run (exit 0). nohup bash scripts/check.sh > target/p13-step4-check.log 2>&1 & (procedure item 4 nohup form around the allowed `bash scripts/check.sh`), then timeout 160 tail --pid=<PID> -f /dev/null with free -h eight times (lowest point 817 MiB available plus 4.6 GiB free swap, above the 1 GiB stop rule). pgrep. Off-list, read-only and local: `which shellcheck tflint trivy checkov terraform`, `cat`/`sed -n` reads of the README, logs and the D68/D71 sections, `echo` of exit codes, and a `for` loop around bash -n. Not run (forbidden or reserved for the human): every other script, including their --dry-run and --help; aws; docker; terraform plan/apply/destroy/state; chmod.
TEST RESULTS: sbt check inside scripts/check.sh, run after my last edit: [success] Total time: 1062 s (0:17:42.0), completed Nov 23, 2026, 7:10:21 PM. Passed totals 270 (1 ignored), 268, 57, 101, 509, 138, 62, 183, 120 = 1,708 tests, 0 failed, 0 errors. markTestRun updated the marker. scalafmt check passed. Hook tests: 392 passed, 0 failed. No stop-hook "tests not verified" warning occurred.
VALIDATION RESULTS: check.sh RESULT: PASS. Its checks: agent-file validation RESULT: PASS (it now finds scripts/run-experiment.sh and the other scripts that the commands reference); settings.json and .mcp.json parse OK; bash -n OK on 18 hook and script files; hook tests 392/392; scalafmt check; sbt check; terraform fmt -check; terraform validate. shellcheck, tflint, trivy: NOT INSTALLED (skipped, not passed). verifyHadoopClasspath, verifySparkClasspath and verifyPlatformPin all OK inside sbt check. terraform plan: NOT RUN (ruling R4); expected plan unchanged at 170 to add, 0 to change, 0 to destroy (new outputs and skip_destroy add no resource). us-east-1 literals in scripts/ and infra/: 0. 12-digit numbers: 0. Dry runs of the operational scripts: NOT RUN (the human replays them at the gate; command lines are listed above).
ASSUMPTIONS: (1) EMR accepts --auto-terminate together with --auto-termination-policy IdleTimeout on create-cluster. UNVERIFIED; the first live run shows it. (2) The emr primary/core security groups from the network module can be passed as EmrManagedMasterSecurityGroup and EmrManagedSlaveSecurityGroup in a public subnet, so no service-access group is needed. (3) The EMR nodes have the aws CLI, so the Hadoop step can copy the jar and config to the node before running the D68 command; SCHOLARCHAIN_ENVIRONMENT=<env> is set for both steps (D71 sets it for Spark). (4) The enrichment snapshot labels (2026-10-14, api-2026-11-13, 2026-10-13) are those of the earlier local bounded runs. (5) The experiment manifest format (experiment-manifest-v1, JSON, a command under experiments/ or load-tests/, limits.maxMinutes) is a proposal for experiment-engineer to adopt in Phase 15. (6) The services accept the stdin curl config form for the bearer header, and a token contains no double quote or backslash. (7) In the plan JSON, -target registries plans resolve the ECR repositories under module.data.aws_ecr_repository.service and aws_ecr_lifecycle_policy.service (names taken from modules/data/ecr.tf).
RISKS: (1) No DBLP slicing tool exists. run-bounded-pipeline.sh uploads a prepared slice (datasets/downloads/dblp/release-<date>/slices/dblp-<date>-works-<N>.xml) and refuses if it is missing. The slice has to come from dataset-engineer (for example a slice subcommand in datasets/scripts/lib/dblp_tool.py) or the human before the window. (2) The Spark step reads ER decisions made locally (loopback Ollama), whose Hadoop run ID must match the run ID the EMR Hadoop step computes; otherwise use --hadoop-only. (3) The smoke test cannot enforce "call cap 1" per request (no such API field): it sends one live query and records /metrics before and after; the per-task --cap-calls remains the limit. (4) cleanup.sh empties the evidence bucket with the rest, so bulk evidence survives only in target/evidence/<stamp>/bulk/ (local) plus the committed evidence/ manifests; copy it elsewhere if it must outlive the workstation. (5) skip_destroy leaves task definition revisions ACTIVE after any replacement or destroy (no cost); cleanup.sh deregisters them. After a rollback the Terraform state differs from the running revisions until a fix-forward deploy. (6) The plan file and plan text under target/terraform/ contain ARNs with the account ID and (in the plan file) state values. They are gitignored and archive-evidence never copies them, but they are not masked. (7) The scripts are mode 644 (chmod is not on the allowed command list), so invoke them as `bash scripts/<name>.sh`, or the human sets the executable bit before the commit. (8) shellcheck is not installed, so only bash -n checked the scripts; none of the operational scripts has been executed, even in --dry-run. (9) If deploy.sh times out waiting for stability, it exits 5 without rolling back; recovery goes through incident-responder and rollback.sh after human approval.
MANUAL ACTION REQUIRED: At the gate: replay the --help and --dry-run command lines listed above and record the output; optionally chmod +x scripts/*.sh before committing. Before the window: provide the DBLP slice files for --works 10000 and 50000 (dataset-engineer or human). In the window, in order: plan.sh --stage registries, deploy.sh, package.sh --push, plan.sh, deploy.sh, smoke-test.sh (with SCHOLARCHAIN_API_TOKEN set in the shell), run-bounded-pipeline.sh once, archive-evidence.sh, then cleanup.sh --list and --confirm by explicit human invocation.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Resume step 5 (code-reviewer): Phase 12 Terraform (steps 1, 2, 2' and this step's outputs.tf and compute skip_destroy change) and Phase 13 automation (this report and step 3, plus build.sbt and project/DockerLocal.scala and step 3's first sbt check failure, per the human ruling). Follow-ups to route: dataset-engineer (DBLP slice tool), experiment-engineer (adopt or replace the experiment-manifest-v1 contract in Phase 15).
```

# Repair 01

Step A (infra-engineer) final report, verbatim (docs/agent-runs/phase-12/repair-01.md).

Session crashed about 20:05 CST; step rerun in a new session

## Repair 01 step A summary (infra-engineer)

R1 to R5 and R8 are done. All the required gates passed after my last edit, including `bash scripts/check.sh` (RESULT: PASS, sbt check 1,708 tests, 0 failed). No live command ran: no AWS call, no `terraform plan`, no operational script.

**Crash recovery.**
- The interrupted run had already written most of the repair. Files modified after 19:41 CST:
  - Scripts: `scripts/cleanup.sh`, `scripts/archive-evidence.sh`, `scripts/plan.sh`, `scripts/lib/common.sh`, and the new `scripts/load-graph.sh`.
  - Terraform: environment and module files under `infra/terraform/` (network, compute, iam), plus `README.md`.
- Most of these paths are untracked, so there is no git baseline. I checked them by reading each file against R1 to R5, and by checking every Terraform output the scripts read.
- Everything was consistent. I made one small edit (below) and reverted nothing.

**R1 (M1).** `cleanup.sh` tolerates missing run-record folders (`find … || true`). A missing folder is reported as "no record" and the script continues.
- A `--confirm` checksum that matches no inventory now stops with exit 3 before any other check, also in a dry run.
- By reading the code, the gate replay `--confirm 0000…0 --dry-run` exits 3 with "refused: no inventory file …". I did not run it.

**R2 (M2).** Before any bucket is emptied, `cleanup.sh` checks:
- the Terraform outputs `cleanup_mode` (must be true) and `stateful_safety`;
- the state, in memory, for the Neptune cluster, every DynamoDB table, the ALB and every ECR repository;
- read-only describe calls for deletion protection on Neptune, every DynamoDB table and the ALB.

Any protective value refuses with exit 3 and nothing is changed. `course.tfvars.example` sets `cleanup_mode = true`; the variable default stays `false`.

**R3 (M3).**
- `archive-evidence.sh` downloads the S3 copy into a local folder outside the repository and verifies each file's SHA-256 against `MANIFEST.tsv`. The folder is `--local-dir`, else `SCHOLARCHAIN_EVIDENCE_LOCAL_ROOT`, else `~/scholarchain-evidence/<stamp>/`. It refuses a folder inside the repository.
- `cleanup.sh` empties the evidence bucket only after every object in it is covered by a committed manifest and the local copy verifies again.
- My one edit: the after-inventory line now carries R3's exact phrase, followed by the times: `# evidence: S3 copy removed at cleanup; local copy verified (removed_utc=… verified_utc=… files=… manifests=…)`.
- Terraform also creates the Neptune audit and Container Insights log groups, so no AWS-created log group survives the destroy.

**R4 (M4).**
- **Task definition:** a graph-loader ECS task (no service). Image `public.ecr.aws/aws-cli/aws-cli:2.22.0`, 256 CPU units / 512 MiB, entry point `/bin/sh -c`, read-only root filesystem, 7-day log group.
- **Network:** its own security group, with egress to HTTPS and the Neptune port, and a matching Neptune ingress rule.
- **IAM:** the task role allows only `neptune-db:connect`, `StartLoaderJob` and `GetLoaderJobStatus` on the cluster. The execution role can write only its own log group. The Neptune loader role is unchanged and still reads only `neptune-load/`.
- **Fargate:** validation now requires services at maximum, plus one rolling deploy, plus the loader to fit 4 vCPU (2.5 + 1.0 + 0.25 = 3.75).
- **Script:** `scripts/load-graph.sh` checks the Phase 7 manifest (bytes, SHA-256, no unlisted files), checks Fargate headroom, and uploads to `neptune-load/run_id=<hex>/neptune/`. It then runs the task: a nodes loader job, then a relationships job that depends on it, polled until a bounded deadline. It records results under `target/release/graph-load-<stamp>/`.
- **Records:** archive-evidence picks up those load records, and cleanup counts them as run records.

**R5 (minors).**
- m1 fixed: `plan.sh` refuses an image-tags file whose tags are not all the plan's commit.
- m2 fixed: the comment in `common.sh` and the README now state the dry-run limit honestly.
- m4 fixed: each `find` in archive-evidence tolerates a missing folder.
- m3 carried as a known limitation: a real one-EMR-run check needs an override flag, which is more than one line. It is in README lines 500-502.
- m5 and m6 are build-engineer's and need nothing here.

**R8 (pipeline inputs).** `run-bounded-pipeline.sh` expects:
- `datasets/downloads/dblp/release-2026-11-01/slices/dblp-2026-11-01-works-10000.xml`
- `datasets/downloads/dblp/release-2026-11-01/slices/dblp-2026-11-01-works-50000.xml`

Neither exists, and the `slices/` folder is missing (ls). That release folder holds only `dblp-2026-11-01.xml.gz.prefix-16777216` and `dblp-2023-06-28.dtd` (+ .md5). No slicing tool exists under `datasets/`. dataset-engineer must produce both slice files: the first N complete records of the 2026-11-01 release, well-formed with the DTD, with the tool and checksums in the dataset manifest.

The other inputs exist: the OpenAlex, Crossref and ORCID samples and `datasets/samples/dblp/dblp.dtd`. The Spark step also needs an entity-resolution decisions run (`--er-run-id` or `--er-run-local`); none exists locally (`target/er` is missing). The jars need `sbt packageJobs`. One Phase 7 load run exists (`target/load/run=e45b5aee…`), and its manifest matches what load-graph.sh expects.

**Gate replay lines (for the human; not run by me):**
```
bash scripts/cleanup.sh --help
bash scripts/cleanup.sh --list --dry-run
bash scripts/cleanup.sh --confirm 0000000000000000000000000000000000000000000000000000000000000000 --dry-run   # expect exit 3
bash scripts/archive-evidence.sh --help
bash scripts/archive-evidence.sh --dry-run
bash scripts/archive-evidence.sh --no-metrics --no-upload --dry-run
bash scripts/load-graph.sh --help
bash scripts/load-graph.sh --dry-run
bash scripts/plan.sh --help
bash scripts/plan.sh --env course --allow-placeholder-images --dry-run
```
Because `scripts/lib/common.sh` changed, the step 4 `--help` and `--dry-run` lines for the other scripts should be replayed too.

```text
STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: Phases 12-13 repair 01, step A (docs/agent-runs/phase-12/repair-01.md rulings R1-R5 and R8, on prompt.md and resume-01.md), resumed after the ~20:05 CST host crash on top of the existing partial edits
FILES CREATED: scripts/load-graph.sh (created by the interrupted run of this step; finished and verified in this run)
FILES MODIFIED: scripts/cleanup.sh (by the interrupted run, plus this run's edit to the after-inventory evidence line and its dry-run message); by the interrupted run of this step, read and verified in this run, no edit needed: scripts/archive-evidence.sh, scripts/plan.sh, scripts/lib/common.sh, infra/terraform/README.md, infra/terraform/environments/course/main.tf, infra/terraform/environments/course/variables.tf, infra/terraform/environments/course/outputs.tf, infra/terraform/environments/course/locals.tf, infra/terraform/environments/course/course.tfvars.example, infra/terraform/modules/network/main.tf, infra/terraform/modules/network/outputs.tf, infra/terraform/modules/compute/main.tf, infra/terraform/modules/compute/variables.tf, infra/terraform/modules/compute/outputs.tf, infra/terraform/modules/iam/ecs.tf, infra/terraform/modules/iam/variables.tf, infra/terraform/modules/iam/outputs.tf. BUILD OUTPUTS: target/checkov/repair01.txt, target/p13-repair01-check.log, target/check/20261124T021859Z/*
COMMANDS RUN: git status; ls (scripts, datasets paths, target/load); find infra -newermt (changed files); grep, sed -n, head (reading files); terraform version; terraform fmt -check -recursive -diff (exit 0); terraform init -backend=false -input=false (environments/course); terraform validate -no-color (Success); checkov -d infra/terraform --framework terraform --skip-download --compact --quiet > target/checkov/repair01.txt (exit 1 = findings present); bash -n on scripts/*.sh and scripts/lib/*.sh; command -v shellcheck (not installed); free -h; df -h; pgrep and ps (no leftover sbt or java); nohup bash scripts/check.sh > target/p13-repair01-check.log 2>&1 & with bounded waits timeout 160 tail --pid. Process notes: (1) the first waits watched PID 6862, the short-lived wrapper shell, and returned at once; I then watched the real PID 6863. (2) Once I sent four waits in one batch and they ran in parallel; after that I sent one at a time. Nothing ran in parallel with check.sh except these waits and read-only ps, free and tail. No aws, no terraform plan, no operational script, no git write, nothing under ~/.aws or the home directory searched.
TEST RESULTS: bash scripts/check.sh after the last edit: RESULT: PASS. Summary: agent-file validation PASS; settings JSON parse PASS; bash -n PASS; hook tests PASS (RESULT: 392 passed, 0 failed, 392 total); scalafmt check PASS; sbt check PASS ([success] Total time: 931 s (0:15:31.0), completed Nov 23, 2026, 8:35:52 PM; test totals 57+270+268+101+509+62+138+120+183 = 1708 passed, 0 failed, 1 ignored); terraform fmt -check PASS; terraform validate PASS; shellcheck SKIPPED (NOT INSTALLED). No script was executed, not even with --help or --dry-run (work order: the human replays them at the gate).
VALIDATION RESULTS: terraform fmt -check: exit 0 (no diff). terraform validate: "Success! The configuration is valid." checkov 3.4.7: Passed checks: 424, Failed checks: 37, Skipped checks: 0. No new failures. Each failure is covered row by row in infra/terraform/README.md lines 508-539 (CKV_AWS_119 x7, CKV_AWS_136 x3, CKV_AWS_347, CKV_AWS_171, CKV_AWS_158 x4, CKV_AWS_145, CKV_AWS_26, CKV_AWS_130 x2, CKV_AWS_333, CKV_AWS_378 x2, CKV2_AWS_28, CKV2_AWS_5 x8, CKV_AWS_332, CKV_AWS_21, CKV_AWS_18, CKV2_AWS_62, CKV_AWS_144). bash -n: OK on all 13 shell files. shellcheck, tflint, trivy: NOT INSTALLED. terraform plan: NOT RUN (resume-01 ruling R4: the human runs it). Plan summary, add/change/destroy and replacement: not available until the human's plan. The repair adds resources only (graph-loader task definition, log groups, security group and rules, two IAM roles and policies); no existing stateful resource is changed by design. Cross-check: every Terraform output the scripts read exists in environments/course/outputs.tf.
ASSUMPTIONS: (1) The files changed between 19:41 and 19:56 CST are this step's interrupted work, since step 4 ended at about 18:50. (2) Image tag public.ecr.aws/aws-cli/aws-cli:2.22.0 exists and its CLI has the neptunedata commands with the flags used (--user-provided-edge-ids, --queue-request, --fail-on-error, --dependencies). The image's /bin/sh is available. Both are unverified until the window. (3) Neptune loader payload fields (payload.loadId, payload.overallStatus.*) follow the documented response shape (unverified). (4) The evidence local copy lives on the same workstation that later runs cleanup.sh, or the human passes --evidence-local-root.
RISKS: (1) No operational script has run, even in --dry-run; the first live run is the first real test of the CLI argument forms, including the loader command inside the task. (2) load-graph.sh loads Neptune only; the DynamoDB file in the same Phase 7 run (dynamodb/EntityLinkCache.jsonl, 28,765 rows) has no load path in scripts/** (outside R4; storage-engineer or a later ruling). (3) The bulk-load I/O cost ($0.40) and what totalRecords counts are unverified; the expected total is about $8.92 against $12 and the worst case $11.91, with one EMR run (m3 carried). (4) cleanup.sh deletes the evidence S3 copy by design (ruling R3). After that the bulk evidence exists only in the local folder outside the repository, which nothing backs up. (5) Q3 (EMR --auto-terminate with --auto-termination-policy) is still unverified. (6) Q2 (SDK default credential chain in tests) carried to Phase 11 per R6. (7) Hook-suite and sbt runs used up to 3.1 GiB of swap; available memory plus free swap never fell below about 5 GiB.
MANUAL ACTION REQUIRED: Human: run the read-only terraform plan (R4) and check 0 to change, 0 to destroy, no replacement; replay the --help and --dry-run lines above (cleanup --confirm 000…0 --dry-run must exit 3), plus step 4's lines for the other scripts (common.sh changed); have dataset-engineer produce the two DBLP slice files and their slicing tool (R8); verify the aws-cli image tag in the public ECR gallery before the window; create the three SSM SecureString parameters, set allowed_ingress_cidrs, and keep cleanup_mode = true in course.tfvars; optionally chmod +x scripts/*.sh before committing.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none (R8 slice files are missing and need dataset-engineer before the window run; this repair needs no new data work)
NEXT GATE: Repair step B: code-reviewer (read-only, one round) reviews the repair diff against R1-R5 and R8 and re-checks the Phase 12 approval after the infra/** changes; then the human gate with the human-run plan and the dry-run replays.
```
