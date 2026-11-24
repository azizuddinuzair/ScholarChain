# Phases 12-13 review report (step 5)

Written by the orchestrator.

Step 5 (code-reviewer) NOT RUN. The session stopped after Step 2 returned STATUS: BLOCKED-ON, BLOCKED-ON OWNER: human (terraform plan failed: the agent shell has no AWS credentials). See docs/agent-runs/phase-12/agent-report.md, Step 2.

# Resume 01

Step 5 (code-reviewer) final report, verbatim (docs/agent-runs/phase-12/resume-01.md). The same review is recorded in docs/agent-runs/phase-12/review-report.md.

# Review: Phases 12-13, resume step 5 (one round, read-only)

Phase 12 infrastructure gets APPROVE, on the condition that your own `terraform plan` passes at the gate. Phase 13 automation gets REQUEST_CHANGES: I found 4 major findings, all in the scripts (one also needs storage-engineer), and none in the Terraform.

Everything below comes from reading files only. I ran no command and had no shell.

## Phase 12 infrastructure: APPROVE (conditional on your plan at the gate)

Work order items 2 to 7 and 9, plus rulings R1 to R3, all check out against the files:

- **IAM is scoped to real resources.**
  - Each service has its own execution role. It can read only that service's SSM parameters, by ARN (`modules/iam/ecs.tf:105-109`).
  - Graph access is `neptune-db:connect` plus `ReadDataViaQuery` only (`ecs.tf:175-179`, `234-237`, `280-284`).
  - The loader role reads only the `neptune-load/` prefix (`iam/neptune.tf:30-54`).
  - Every DynamoDB, SQS and S3 call the storage code makes is covered, and nothing more.
- **No secrets appear in source, the example tfvars or the outputs.** The private key exists only in the local state, as the fixed facts require.
- **Data stores are not public and are encrypted.**
  - Buckets: public access blocked, SSE-S3 and TLS-only policies (`data/s3.tf:35-98`).
  - SQS: SSE and TLS-only policies.
  - DynamoDB uses default encryption, Neptune has `storage_encrypted`, and ECR uses AES256.
  - The ALB CIDR list has no default and refuses `0.0.0.0/0` (`variables.tf:223-236`).
- **Capacity is bounded.**
  - Fargate maximum is 2.5 vCPU. A rolling deploy adds 1.0, for 3.5 of the 4 vCPU quota, and validation enforces this (`variables.tf:325-340`).
  - EMR: the shape is checked against the EC2 quota; there is no NAT gateway and logs keep 7 days.
- **Switches and S3 Vectors.** Every environment variable name matches `config/scholarchain.conf`, which I checked against all its `${?...}` overrides and the environment-only lists at lines 70-77 and 821-822. S3 Vectors creates nothing when off (`data/s3vectors.tf:8,20`).
- **Region (R1).** No `us-east-1` and no 12-digit account number appears anywhere in `infra/` or `scripts/`.
- **checkov.** `target/checkov/final.txt` shows 34 failures. Each has its own row in `infra/terraform/README.md:485-493`, and I counted them one by one.
- **Cost estimate.** The expected rows add up to $8.48. Every price is marked as an assumption, and no billable resource is missing.
- **Deletion settings and backups** are explained for each stateful resource (`README.md:57-83`).

**Gate condition:** the "no unexplained destroy or replacement" check (item 5) can only be confirmed by the plan you run (R4). It should show about 170 to add, 0 to change, 0 to destroy, and no replacement.

**Findings:** none.

## Phase 13 automation: REQUEST_CHANGES

### infra-engineer

**M1 (major). `scripts/cleanup.sh:221-223`: `--confirm` aborts whenever one of the run-record folders is missing.**
- **Cause:** `newest_record="$(find target/release target/pipeline target/smoke target/experiments ... 2>/dev/null | sort -n | tail -n 1)"` has no `|| true`. Under `set -Eeuo pipefail`, `find`'s exit 1 for a missing start folder makes the assignment fail, so the script exits through the ERR trap. Line 223 has the same problem with `evidence/`.
- **Failing input, at the gate:** your replay command `bash scripts/cleanup.sh --confirm 0000…0 --dry-run`. `target/release` does not exist today (I checked), so the dry run exits 1 with "unexpected error at line 221".
- **Failing input, in the window:** `--confirm <sha>` when no experiment ran, so `target/experiments` is missing.
- **Impact:** cleanup can't run, so the environment keeps billing past the window.

**M2 (major). `scripts/cleanup.sh:304-316`: the buckets are emptied before the script checks that the destroy can succeed.**
- **Failing input:** an environment applied with the variable default `cleanup_mode = false` (`variables.tf:584-588`), followed by `--list` and then `--confirm <sha>`.
- **What happens:**
  1. `empty_all` deletes every object version and delete marker in the data, rag, evidence and logs buckets.
  2. Both destroy attempts then fail on Neptune `deletion_protection` (`neptune/main.tf:94`), DynamoDB (`dynamodb.tf:67`), ALB deletion protection and ECR `force_delete = false`.
  3. The script exits 6.
- **Impact:** irreversible data loss, and the infrastructure keeps running.
- **Expected:** read `deletion_protection`, `enable_deletion_protection` and `force_delete` from the state (`terraform show -json`, in memory) and refuse before deleting anything.

**M3 (major). `scripts/cleanup.sh:269-276,348` together with `scripts/archive-evidence.sh:19-23,196-197,216-222`: cleanup deletes the S3 copy of the evidence.**
- **What happens:** `archive-evidence.sh` uploads the bulk evidence to the evidence bucket and writes those S3 URIs into the committed `evidence/<stamp>/MANIFEST.tsv`. `cleanup.sh` then deletes every version in that bucket.
- **Why it matters:** decision 6 says bulk evidence goes to S3. Escalation rule 2 lists deleting evidence as data destruction. Afterwards the committed manifests point at deleted objects, and the bulk copy survives only in gitignored `target/`.
- **README contradicts itself:** line 68 says only that archiving runs before cleanup, while line 401 admits the bucket is emptied.
- **Expected:** keep the evidence bucket out of the emptying and destroy, or put it behind an explicit opt-in flag that gets recorded. Either way this needs your decision.

**m1 (minor). `scripts/deploy.sh:130-132`, `scripts/plan.sh:116-123`: the image tags are not tied to the commit.**
- **Failing input:** `plan.sh --image-tags-file target/release/<older SHA A>/image-tags.tfvars.json` while HEAD is B, then `deploy.sh`.
- **Impact:** images built from A are deployed, but `deploy-record.txt` says commit B, so the provenance is wrong.
- **Expected:** refuse when the tags in the file differ from the plan's commit.

**m2 (minor). `scripts/lib/common.sh:83-93`, `infra/terraform/README.md:367-369`: the dry-run safety net is weaker than claimed.**
- **Cause:** the shell functions that replace `aws` and `terraform` in a dry run don't catch calls made as `timeout … aws`, `sc_retry … aws` or `aws_q`, because those run the real program.
- **Impact today:** none. Every dry-run path I read goes through `sc_run` or `sc_aws_capture`. But the net would not catch a future mistake, and the README overstates it.

**m3 (minor). `scripts/run-bounded-pipeline.sh:52`: "one EMR run per window" is a comment, not a check.**
- **Failing input:** a second `--works 10000` run in the default multi-node shape. That reaches about $12.97, over the $12 limit (`README.md:459`).

**m4 (minor). `scripts/archive-evidence.sh:107-119`: evidence can be silently left out.**
- **Cause:** the `{ find …; }` group runs in a subshell that inherits `set -e`. If one start folder is missing (for example `target/release`, or `releases/`), every later source is skipped without a message.
- **Impact:** low in the normal window order, but the failure is silent.

### build-engineer

**m5 (minor, build-file review under the human ruling). `project/DockerLocal.scala:25-47`, called from `build.sbt:190-204`.**
- `sbt dockerLocal` runs `docker build`, a process. That process makes a network call (it pulls the base image, pinned by digest at `Dockerfile:20`) and writes to the Docker image store, outside `target/`.
- There is no `.claude/**` write and no use of credentials or cloud. The arguments are passed as a list with no shell, so there is no injection path.
- This is the documented purpose of `sbt dockerLocal` in `CLAUDE.md`, and your ruling accepted it. I'm recording it as a finding because reviewer rule 6 requires that, not asking for a repair.

**m6 (minor). `docker/services/Dockerfile:23` and `.dockerignore:12` hard-code `scala-3.3.7` and `0.1.0`.**
- A change to the Scala version breaks the image build: it fails with "file not found" rather than silently. The step 3 report already discloses this.

### storage-engineer and infra-engineer

**M4 (major). There is no way to run the Neptune bulk load.**
- **What exists:** only a task role (`modules/iam/ecs.tf:303-351`).
- **What's missing:** no task definition, no script, and no loader entry point. The only `main` methods in storage are `LocalGraphMain`, `Preflight` and `VectorSubsetBuilder`. `README.md:421-422` lists the load as an open human action.
- **Failing input:** a fresh window deploy (`graph_backend = neptune`, an empty graph), then `smoke-test.sh`. Step 06 is expected to record "FAIL (no evidence ID in the answer)" (`smoke-test.sh:231-234`), and the graph routes return nothing.
- **Your call:** you may rule this a carried item outside Phases 12-13.

### Ownership

No violations. `infra/**` and `scripts/**` were changed by infra-engineer. `docker/**`, `.dockerignore`, `.gitignore`, `build.sbt` and `project/DockerLocal.scala` were changed by build-engineer, which owns them; your ruling accepted the two files outside that step's listed scope.

### Process items for the gate (no file repair)

- Step 2's `ls ~/.aws | wc -l` (R8 incident) is already recorded.
- Step 2' ran `find /`, which went to the background after a timeout. That breaks procedure item 4, and it walked through credential folders' directory entries; the output was not used. Please record it.
- Steps 1, 2', 3 and 4 ran commands that are not on the allowed list instead of stopping. All of them were reported honestly.
- Step 3 started three waits in parallel.

### Questions (not findings)

- **Q1. QueryApiSuite 504 root cause.** The 504 is real: `target/p13-step3-check.log:225-236` shows the replay at `QueryApiSuite.scala:142` returned 504 after the first call returned 200. The replay is a store read with a 2 s timeout (`config:751`), so a timeout while the machine was swapping is plausible, but I haven't confirmed it. Two later full runs passed. No application or test source changed, so it is not attributable to build-engineer. The same replay path is smoke-test step 07; route to service-engineer if it recurs.
- **Q2. A test may be reading `~/.aws`.** The step 3 log shows the AWS SDK's `ProfileFileSupplier` refreshing (lines 237-238 and 386-390). Some existing test appears to build SDK clients with the default credential chain, which reads `~/.aws/config` and `~/.aws/credentials` if they exist. This predates this change. Your decision; owners would be storage-engineer or test-engineer.
- **Q3. EMR flags.** Whether `create-cluster` accepts `--auto-terminate` together with `--auto-termination-policy` (`run-bounded-pipeline.sh:320`) is not verified. The first live run will show it.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phases 12-13 resume 01 (docs/agent-runs/phase-12/resume-01.md), resume step 5 = prompt.md step 5: one read-only review round of the Phase 12 Terraform (steps 1, 2, 2' and step 4's Terraform changes) and Phase 13 (steps 3 and 4), rulings R1-R3, checkov results, plus the 2026-11-23 human ruling (build.sbt, project/DockerLocal.scala, step 3's first sbt check failure)
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep and Glob only)
TEST RESULTS: Evidence given and checked against the logs: step 3's final sbt check run after its last edit (target/p13-step3-check2.log, 1,708 tests, 0 failed); step 3's first sbt check failed (target/p13-step3-check.log:225-236 and 330-334: QueryApiSuite.scala:142 got 504 instead of 200; Failed: Total 57, Failed 1); step 4's bash scripts/check.sh run after its last edit (target/p13-step4-check.log:70-79: RESULT: PASS, sbt check [success] 1062 s, hook tests 392/392, terraform fmt -check and validate PASS, shellcheck SKIPPED NOT INSTALLED). This supports the sbt-built changes (build.sbt, project/DockerLocal.scala). terraform plan: NOT RUN (ruling R4, human runs it at the gate). Script --help and --dry-run replays: NOT RUN (human at the gate). Docker images built but never started (docker run not on the allowed list). tflint, trivy and shellcheck: NOT INSTALLED.
VALIDATION RESULTS: Phase 12 infrastructure: APPROVE, conditional on the human-run plan showing 0 to change, 0 to destroy and no replacement; no findings. Phase 13 automation: REQUEST_CHANGES. Major: M1 scripts/cleanup.sh:221-223 (infra-engineer), M2 scripts/cleanup.sh:304-316 (infra-engineer), M3 scripts/cleanup.sh:269-276,348 with scripts/archive-evidence.sh:216-222 (infra-engineer; needs a human decision), M4 no Neptune bulk-load path (storage-engineer and infra-engineer; human may rule it carried). Minor: m1 deploy.sh:130-132 (infra-engineer), m2 lib/common.sh:83-93 (infra-engineer), m3 run-bounded-pipeline.sh:52 (infra-engineer), m4 archive-evidence.sh:107-119 (infra-engineer), m5 project/DockerLocal.scala:25-47 (build-engineer; recorded under reviewer rule 6, accepted by the human ruling), m6 Dockerfile:23 and .dockerignore:12 (build-engineer). Ownership violations: none. Questions: Q1 QueryApiSuite 504 root cause (service-engineer if it recurs), Q2 SDK default credential chain in existing tests, Q3 EMR auto-terminate flag combination.
ASSUMPTIONS: (1) Bash behaviour: an assignment from a failing command substitution exits under errexit with pipefail inherited (M1); subshells in pipelines and process substitution inherit errexit (m4). (2) R4 makes the human-run plan the gate evidence for item 5. (3) The empty-graph smoke failure in M4 is expected from reading the code, not observed.
RISKS: (1) None of the operational scripts has been executed, even in --dry-run; the first live run is the first real test of the AWS CLI argument forms. (2) No successful terraform plan exists yet. (3) EMR traffic between nodes is unencrypted in the multi-node default (documented, accepted). (4) QueryApiSuite's replay 504 could recur under memory pressure and in smoke step 07. (5) No hook sees code that sbt executes; this review of the build files is the second layer.
MANUAL ACTION REQUIRED: Human: run the read-only plan (R4) and check 170 to add, 0 to change, 0 to destroy; replay the --help and --dry-run lines from the step 4 report (expect cleanup.sh --confirm … --dry-run to fail at line 221 until M1 is fixed); decide M3 (evidence retention) and whether M4 is in scope; record the step 2' find / and step 2 ~/.aws incidents; decide Q2; optionally chmod +x scripts/*.sh before committing.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human writes docs/agent-runs/phase-12/repair-01.md (one repair round): infra-engineer repairs M1, M2, M3 (per the human decision) and the minors it accepts; storage-engineer and infra-engineer take M4 if ruled in scope. Then bash -n, check.sh, and a re-review of the repaired scripts.
```

# Repair 01

Step B (code-reviewer) final report, verbatim (docs/agent-runs/phase-12/repair-01.md). The same review is recorded in docs/agent-runs/phase-12/review-report.md.

Session crashed about 20:05 CST; step rerun in a new session

# Review: Phases 12-13 repair 01, step B (one round, read-only)

**Verdict: APPROVE, both phases.** The repair meets rulings R1 to R5 and R8. The Phase 12 approval still holds after the `infra/**` changes. It stays conditional on the plan you run at the gate. I found only minor findings and no critical or major ones.

I only read files. I ran no command, so every script behaviour below comes from reading the code.

## Phase 13 automation: rulings R1 to R5 and R8

**R1 (M1): met.**
- `scripts/cleanup.sh:272-275`: both `find` substitutions now end in `|| true`, so a missing record folder no longer goes through the ERR trap.
- `cleanup.sh:249-256`: a `--confirm` checksum that matches no inventory exits through `sc_die 3`. That happens before any other check, in a dry run too.
- I traced the gate replay `--confirm 0000…0 --dry-run`:
  1. Preflight is all dry-run helpers.
  2. `target/cleanup/course-*.inventory.txt` does not match, so the loop finds nothing.
  3. The script exits 3 with "refused: no inventory file …", not "unexpected error".

**R2 (M2): met.** The safety check (`cleanup.sh:356-408`) runs before both the evidence check (410-466) and `empty_all` (469).
- **What it checks:**
  - the `cleanup_mode` output is `true`;
  - the `stateful_safety` output has the safe values;
  - an in-memory pass over `terraform show -json`, which flags Neptune `deletion_protection` or `skip_final_snapshot`, DynamoDB `deletion_protection_enabled`, ALB `enable_deletion_protection` and ECR `force_delete`;
  - live read-only describe calls for Neptune, every DynamoDB table and the ALB. An unreadable result counts as unsafe.
- **Outcome:** any problem refuses with exit 3 before anything is deleted.
- **Terraform side:**
  - the outputs exist (`outputs.tf:164-176`);
  - `cleanup_mode` drives deletion protection for Neptune, DynamoDB and the ALB, the Neptune final snapshot, and ECR `force_delete` (`locals.tf:46-47`, `main.tf:44-45,88-89,102`);
  - `course.tfvars.example:81` sets `cleanup_mode = true`; the variable default stays `false` (`variables.tf:628`).
- **The original M2 case:** an environment applied with `cleanup_mode = false` now refuses at the first check.

**R3 (M3): met.**
- **archive-evidence.sh, local copy:** it downloads the S3 copy to a folder outside the repo and refuses a folder inside it (`archive-evidence.sh:107-116,240-270`). It checks every MANIFEST row's SHA-256 and exits 6 on any difference. It records `local_copy_dir` with `~` in place of the home path (`:289-290`).
- **cleanup.sh, before deleting the S3 copy:** it maps every evidence-bucket key to a manifest row or a `manifest/` copy, and re-checks every local file (`cleanup.sh:418-464`). An uncovered key refuses.
- **Key formats:** I checked that the manifest's `s3_uri` column and the cleanup key mapping use the same format (`archive-evidence.sh:228` against `cleanup.sh:429`).
- **After-inventory:** it carries the exact phrase and the times (`cleanup.sh:539-540`).
- **Log groups:** Terraform now creates the Neptune audit and Container Insights log groups before the resources that write to them (`neptune/main.tf:72-77,103`; `compute/main.tf:25-35`), so the destroy removes them.

**R4 (M4): met.**
- **Task definition (`compute/main.tf:215-277`):** pinned public AWS CLI v2 image, 256 CPU / 512 MiB, `/bin/sh -c`, read-only root with a `/tmp` volume, 7-day log group.
- **Network:** its own security group, with egress HTTPS plus the Neptune port and a matching Neptune ingress rule (`network/main.tf:195-201,298-323`).
- **IAM:**
  - The task role has only `connect`, `StartLoaderJob` and `GetLoaderJobStatus`, on the cluster resource ARN (`iam/ecs.tf:318-324`, `:27`).
  - The execution role can write only its own log group (`:336-342`).
  - The cluster keeps only the loader role (`neptune/main.tf:88`).
- **Fargate:** the variable check enforces 2.5 + 1.0 + 0.25 = 3.75 ≤ 4 vCPU (`variables.tf:344-351`). The script also checks live headroom. ECS service names are the bare keys (`compute/main.tf:159`), so the per-service CPU lookup at `load-graph.sh:226-227` works.
- **load-graph.sh:**
  - strict mode, step markers, `--help`, no prompts;
  - in a dry run every AWS call goes through `sc_run`, `sc_aws_capture` or `run_masked`;
  - `run-task` is not retried, and a wait timeout stops only the task it started;
  - the log stream name `ecs/graph-loader/<id>` matches `awslogs-stream-prefix = "ecs"`.
- **Manifest fields:** the fields the script reads match the real Phase 7 manifest (`target/load/run=e45b…/load-files-manifest.json`).

**R5: met.**
- **m1:** `plan.sh:123` refuses a tags file whose tags are not all HEAD's SHA. It reads the `{image_tags:{…}}` shape that `package.sh:202` writes.
- **m2:** the comment (`lib/common.sh:85-87`) and the README (`README.md:396-399`) now state the dry-run limit honestly.
- **m4:** each `find` at `archive-evidence.sh:140-148` ends in `|| true`.
- **m3:** carried as a known limitation (`README.md:500-502`).
- **m5, m6:** need nothing.

**R8: confirmed.** `run-bounded-pipeline.sh:72,171` expects `datasets/downloads/dblp/release-2026-11-01/slices/dblp-2026-11-01-works-{10000,50000}.xml`. That release folder holds only the `.xml.gz.prefix-16777216`, the DTD and its `.md5`, and there is no `slices/` folder. The report is correct: dataset-engineer must produce both slice files.

### Findings (all minor, owner infra-engineer; one repair round is used, so they become known limitations)

**r1 (minor). `scripts/cleanup.sh:272-276,281-282`: a missing record folder is not named.**
- **Failing input:** `--confirm <sha>` when `target/experiments` is missing but `target/release` exists.
- **What happens:** the script continues correctly, but it never says which folder was missing. It only logs the newest record, or warns "no run records found" when none exist.
- **Ruling:** R1 says "reports it and continues". The continuing is done; the reporting is only partial.
- **Impact:** cosmetic.

**r2 (minor). `scripts/cleanup.sh:30-31,425` and `infra/terraform/README.md:70,97`: the docs say "committed" manifests, but the script reads the working tree.**
- **Failing input:** run `archive-evidence.sh`, don't commit `evidence/<stamp>/`, then run `cleanup.sh --confirm`.
- **What happens:** cleanup accepts the uncommitted manifests and deletes the S3 copy.
- **Impact:** if the manifests are then lost before your commit, only the unbacked local folder remains.
- **Expected:** a gate step "commit evidence/ before cleanup", or a check (for example `git ls-files --error-unmatch`). For now it's a documented limitation.

**r3 (minor). `scripts/archive-evidence.sh:236-268` together with `scripts/cleanup.sh:435-441`: a half-finished archive run blocks cleanup until you fix it by hand.**
- **Failing input:** the upload succeeds, but the local download or check then fails (exit 6 at line 268).
- **What it leaves:** `evidence/<stamp>/MANIFEST.tsv` with S3 URIs, objects in S3, and no `SUMMARY.txt`.
- **What cleanup does:** every later `--confirm` refuses on that stamp ("no local copy folder"). Deleting the stamp folder doesn't help, because its keys then become "uncovered".
- **Impact:** safe (nothing is deleted), but the environment keeps billing until you re-download that stamp by hand and pass `--evidence-local-root`.
- **Recommendation:** add a gate note on how to recover.

### Ownership
No violations. Every repair file is under `infra/**` or `scripts/**`, which infra-engineer owns.

### Process items for the gate (no file repair)
- **Step A ran commands outside the work order's allowed list without stopping:**
  - `sed -n` to read files;
  - `command -v shellcheck`;
  - `nohup bash scripts/check.sh > target/p13-repair01-check.log 2>&1 &` (the list allows `bash scripts/check.sh ...` and `nohup sbt ... &`);
  - `checkov ... > target/checkov/repair01.txt`.
  
  All of them were reported honestly. The two redirections wrote only under `target/`.
- **Parallel waits:** step A sent four `timeout 160 tail --pid` waits in one batch, and they ran in parallel. It reported this itself.
- **Crash recovery:** most of the repaired files are untracked, so neither step A nor I had a git baseline. I reviewed the files as they are now, not a diff.

### Questions (not findings)
- **Q-a. DynamoDB system backups.** When a table with point-in-time recovery is deleted, AWS may keep a system backup for up to 35 days at no charge. If so, `README.md:105` ("No AWS resource of the environment survives") overstates the result. I couldn't verify this from files.
- **Q-b. Unverified until the window:** whether the `aws-cli:2.22.0` image tag exists and has the `neptunedata` flags used. It's already in the step A risks and `README.md:459`.
- **Q-c. Carried from the step 5 review:** Q3, whether EMR accepts `--auto-terminate` together with `--auto-termination-policy`, is still unverified.

## Phase 12 infrastructure: re-check after the repair

**The approval still holds, conditional on your plan.**
- **What the repair adds:** resources only.
  - two log groups (graph-loader, Container Insights performance);
  - the graph-loader task definition;
  - a security group with two egress rules and one Neptune ingress rule;
  - two IAM roles with inline policies;
  - two outputs (`cleanup_mode`, `stateful_safety`), plus the `neptune_cluster_identifier` and `graph_loader` outputs.
- **Nothing loosened:**
  - Graph access for the three services is still read-only.
  - The only new wildcard is the graph-loader's HTTPS egress to `0.0.0.0/0`. It is justified in a comment (`network/main.tf:295-297`), like the services' egress rule.
  - Neptune is still reachable only from the task, graph-loader and EMR security groups.
  - No secret was added.
  - No `us-east-1` or account number appears in the files I read.
- **checkov:** `target/checkov/repair01.txt` shows 424 passed and 37 failed. The README rows at `README.md:529-539` add up to 37, and the three new failures (CKV_AWS_158 x2, CKV2_AWS_5 x1) are covered.
- **Cost:** the new rows add +$0.44. The expected total is $8.92 and the worst case $11.91, both marked as assumptions and within $12.
- **Gate condition:** your plan should now show about 11 more resources than the roughly 170 I expected in step 5, with 0 to change, 0 to destroy and no replacement.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phases 12-13 repair 01, step B (docs/agent-runs/phase-12/repair-01.md): read-only review of the step A repair against rulings R1-R5 and R8, and a re-check of the Phase 12 approval after the infra/** changes; on prompt.md and resume-01.md
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep and Glob only)
TEST RESULTS: Evidence given and checked against the log: bash scripts/check.sh (target/p13-repair01-check.log:70-79): RESULT: PASS; agent-file validation, settings JSON, bash -n, hook tests 392/392, scalafmt, sbt check ([success] 931 s, completed 8:35:52 PM), terraform fmt -check and validate all PASS; shellcheck SKIPPED (NOT INSTALLED). checkov: target/checkov/repair01.txt, 424 passed / 37 failed, all justified. This supports the change. Not run, by the work order: terraform plan (human, resume-01 R4) and every script's --help and --dry-run (human gate replay). tflint, trivy, shellcheck: NOT INSTALLED. I could not confirm from files that check.sh started after step A's last edit; the report says it did.
VALIDATION RESULTS: APPROVE, both phases. Phase 13: R1, R2, R3, R4, R5 and R8 met; minor findings only: r1 scripts/cleanup.sh:272-282 (missing folder not named), r2 scripts/cleanup.sh:30-31,425 and infra/terraform/README.md:70,97 ("committed" manifests not checked), r3 scripts/archive-evidence.sh:236-268 with scripts/cleanup.sh:435-441 (a half-finished archive run blocks cleanup until fixed by hand); owner infra-engineer for all three; known limitations after the single repair round. Phase 12: approval still holds, conditional on the human-run plan showing 0 to change, 0 to destroy, no replacement (about 11 more resources than in step 5); no new findings. Ownership violations: none. Questions: Q-a DynamoDB system backup after table deletion versus the README's "no resource survives"; Q-b aws-cli 2.22.0 tag and neptunedata flags; Q-c EMR auto-terminate flags (carried).
ASSUMPTIONS: (1) The files I read are the final state after the crash and the rerun; there is no git baseline for the untracked files, so I reviewed whole files, not a diff. (2) Bash: `a | b | c || true` applies to the whole pipeline under pipefail; an unmatched glob without nullglob leaves the literal word, and `-f` rejects it. (3) Neptune loader, ECS run-task and CloudWatch Logs behave as documented (log stream prefix/container/task-id; the loader role must be listed in the cluster's iam_roles). (4) R4's wording "the task security group" is met by a dedicated graph-loader security group that may reach Neptune.
RISKS: (1) No operational script has run, even with --dry-run; the first live run is the first real test of the CLI argument forms, including the loader script inside the task. (2) After cleanup the bulk evidence exists only in an unbacked local folder, by design (R3). (3) The DynamoDB load file from Phase 7 (EntityLinkCache.jsonl) still has no load path (outside R4). (4) The run-once EMR rule is documented, not enforced (m3 carried). (5) Q2 (SDK default credential chain in tests) is carried to Phase 11 (R6). (6) The R8 DBLP slices and an ER decisions run are missing, so run-bounded-pipeline.sh cannot run yet.
MANUAL ACTION REQUIRED: Human: run the read-only terraform plan (R4); replay the step A --help and --dry-run lines, and the step 4 lines for the other scripts because lib/common.sh changed (cleanup.sh --confirm 000…0 --dry-run must exit 3); record step A's commands outside the allowed list and its parallel waits; commit evidence/<stamp>/ before running cleanup.sh in the window (r2); route the R8 slice files to dataset-engineer; record r1-r3 and Q-a to Q-c as known limitations; optionally chmod +x scripts/*.sh before committing.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human gate for Phases 12-13: the human-run plan, the dry-run replays, the known limitations, ratification and commit.
```
