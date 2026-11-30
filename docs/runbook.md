# ScholarChain runbook

Owner: `documentation-engineer`. Date: 2026-11-29. Audience: the human operator. This runbook covers deployment, smoke tests, graph load,
the bounded data run, the demo, evidence archive, rollback, incident escalation and cleanup, with the lessons of AWS windows 1 and 2.

Replay status. The AWS account used in the windows is torn down and its access key is deleted, so no step that calls AWS can be
replayed now. Every script below was replayed with `--help` in Phase 17 and its usage line is quoted from that output.
`bash scripts/check.sh --dry-run` was also replayed (it prints every command and exits with `RESULT: DRY RUN (nothing was run)`).
The documentation agent did not run any deploy, pipeline, graph-load, archive or cleanup script. Sequences that ran in a real window are
marked **ran in window N** and cite the human's record; they are not replays.

Deployment is human-approved only (`docs/agents.md`, section 8). No agent applies Terraform. Environment variable names the scripts read:
`AWS_REGION` (or `--region`), `SCHOLARCHAIN_API_TOKEN` (smoke and experiments; read from the shell, never written to a file or a command line),
`SCHOLARCHAIN_EVIDENCE_LOCAL_ROOT` (optional local evidence root), `SCHOLARCHAIN_TAG_EXPIRATION_DATE` and `SCHOLARCHAIN_TAG_OWNER` (tags), and the
AWS credentials and profile of the bootstrap identity in the human's shell. Values are never written into the repository.

## 1. Preconditions

| Check | Command | Expectation |
|---|---|---|
| Clean tree at the approved commit | `git status --short` and `git rev-parse HEAD` | empty status; `deploy.sh` refuses a dirty tree |
| Local gate | `bash scripts/check.sh` | `[check] RESULT: PASS` (long: it contains `sbt check`, about 14 to 15 minutes) |
| Memory | `free -h` | available memory plus free swap at least 1 GiB (the check script refuses sbt otherwise) |
| Clock | compare `date -u` with a trusted source | window 2 failed at the ACM import because the WSL clock was ahead after a Windows restart (see section 9) |
| Docker MTU | `ip link` (MTU of the interface Docker uses) | window 2: image pushes failed with broken pipes at the default MTU; 1280 worked (section 9) |
| Variables file | `infra/terraform/environments/course/course.tfvars` (gitignored copy of `course.tfvars.example`) | human-edited; contains no secrets; the plan names its values |
| SSM parameters | the three SecureString parameters named by the `ssm_parameter_names` output | created by the human before the first full plan |

## 2. Local verification (no AWS)

```text
bash .claude/hooks/validate-agent-files.sh          # last line: RESULT: PASS
bash .claude/hooks/test-hooks.sh                    # RESULT: 392 passed, 0 failed, 392 total
bash scripts/check.sh --dry-run                     # prints the plan of the gate; runs nothing
sbt check                                           # definition of done; do not run sbt clean (local runtime assets live under target/)
python3 -m unittest discover -s evaluation          # 23 tests in Phase 16
python3 -m unittest discover -s experiments         # 71 tests in Phase 16
```

Observed in Phase 17: the first two commands, the third, and `sbt -batch check`; the observed output is in the Phase 17 report (README "Replay record" lists them).

## 3. Deploy

Order (from `infra/terraform/README.md`, "Scripts and the window workflow"). **Ran in windows 1 and 2.**

| Step | Command | Notes |
|---|---|---|
| 1 | `bash scripts/plan.sh --stage registries` | plan creating only the ECR repositories; records `target/terraform/<env>-<stamp>.plan-record` with the plan SHA-256 |
| 2 | `bash scripts/deploy.sh --approved-plan-sha256 <SHA-256>` | the human reads the plan and passes the SHA-256 it printed |
| 3 | `bash scripts/package.sh --push` | builds jars and three images, tags them with the full commit SHA, pushes, writes `target/release/<sha>/image-tags.tfvars.json` |
| 4 | `bash scripts/plan.sh` | full plan with the pushed image tags; refuses placeholder tags unless `--allow-placeholder-images` |
| 5 | `bash scripts/deploy.sh --approved-plan-sha256 <SHA-256>` | applies exactly that plan, then waits for ECS to stabilize (default 900 s) |

`deploy.sh` refuses (exit 3) a dirty tree, a checksum that differs from the recorded plan, a plan made at another commit, an account or Region that differs from the plan record, and any service running above its baseline task count. Record the plan SHA-256, commit and image digests (they are in `evidence/<stamp>/SUMMARY.txt` after the archive step).

Window 2 plan results: registries plan 6 add; full plan 174 add and 0 destroy; after the ACM clock failure, re-plan 49 add and 0 destroy; after the audit fix, 0 add, 3 change, 3 replace (task definitions only, stateful 0) (`docs/agent-runs/phase-14/human-gate.md`).

## 4. Load the data

1. Vector subset and texts (**ran in window 2**, 11 snapshot files and 10,000 texts, 0 failed). Command form, from the program's own usage text (`modules/storage/src/main/scala/scholarchain/storage/vector/SubsetUploadMain.scala`):
   `SCHOLARCHAIN_ENVIRONMENT=course sbt -batch "storage/runMain scholarchain.storage.vector.SubsetUploadMain --bucket <RAG bucket> --region us-east-2 --manifest-key <key>/vector-subset-manifest.json --snapshot-dir <local snapshot directory> --text-root <local rag directory> --expect-manifest-sha256 <64 hex> --ledger-dir <local RunLedger folder>`; use `--dry-run` instead of `--ledger-dir` for a no-network check.
   Lesson: window 1 uploaded the snapshot with `aws s3 sync` only, so the 10,000 text objects were missing, which probably caused the semantic-stage failures; the real uploader sends both.
2. Neptune bulk load: `bash scripts/load-graph.sh --run-dir target/load-v2/run=<hex> --parallelism LOW` (usage: `bash scripts/load-graph.sh --help`). **Ran in window 2** with LOW parallelism on `db.r6g.large`: nodes 10,661,816 and edges 10,496,456 loader records, 0 errors, about 42 minutes including one upload retry.
   Only `neptune-load-v2` files are accepted.
3. Run the force-new-deployment of the ECS services after the data loads (**ran in window 2**), so services that started before the data existed re-read their stores and become ready.

## 5. Smoke test

`bash scripts/smoke-test.sh` (usage: `[--env NAME] [--base-url URL] [--question-id ID] [--probe-researcher-id ID] [--probe-window-id ID] [--request-timeout SECONDS] [--dry-run]`).
It needs `SCHOLARCHAIN_API_TOKEN` in the shell. It sends exactly one live query (a paid LLM call). Checks: health and readiness of both APIs, an unauthenticated call (401), the graph probe, one known-answer query (200, or 202 then the job), the evidence fetch, an idempotent repeat, a conflicting repeat (409), and metrics before and after. Results go to `target/smoke/<stamp>/results.tsv`.
Observed: window 1 smoke 9 of 11 PASS as counted by the archive script (manifest `evidence/20261126T072326Z/SUMMARY.txt`), while the human gate records "smoke 10/11 (evidence check failed, as expected)" (`docs/agent-runs/phase-14/human-gate.md`, line 50); both sources are given and the counts differ; window 2 smoke 11 of 14 PASS (`evidence/20261130T021338Z/SUMMARY.txt`). The check-by-check record of the successful window-2 run is `evaluation/raw/group-4/window2/d01-results.tsv` (14 of 15 rows PASS-prefixed, 0 FAIL, one POLL row); the summary's "11 of 14" is the archive script's own count (see `docs/testing-matrix.md`, last section).

## 6. Bounded data run (EMR)

`bash scripts/run-bounded-pipeline.sh --works 10000|50000 [--er-run-id HEX | --er-run-local DIR] [--hadoop-only | --spark-only] [--dry-run]` (usage from `--help`). It uploads the jars and the prepared DBLP slice, runs a transient Hadoop cluster on `emr-7.14.0`, then a transient Spark cluster on `emr-spark-8.1.0`, never both at once (EC2 quota 8 vCPU). Cluster shape in the windows: 1 primary + 1 core `m5.xlarge`.
**Ran in window 1**: Hadoop 10k, Hadoop 50k and Spark (results in `docs/evaluation.md`, group 5). Lessons:

- `m5.large` is not supported by EMR in this account; use `m5.xlarge`.
- The Spark half needs the ER decisions run in S3 and the Hadoop run it names; window 1 uploaded the local Hadoop run to satisfy that and the human recorded the disclosure.
- Three Hadoop 10k attempts never started a cluster (`NOT_STARTED`; `evaluation/results/phase-16/group-5-emr-crosscheck.csv`). The repairs of window 1 are listed in `docs/agent-runs/phase-14/human-gate.md`, "Repairs inside the window".
- One Spark attempt failed (FAILED after 54.4 s) and a second completed (same CSV).

## 7. Demo

Use [demo-script.md](demo-script.md). Start from the smoke-test question, then the evidence and explain routes, then a second query (path), the partially supported claim, the ambiguous-name abstention and the injection probe. The deployed API is gone, so the final demonstration shows the frozen window-2 evidence and the local services (README, "Starting the three services locally").

## 8. Archive evidence

`bash scripts/archive-evidence.sh` (usage: `[--env NAME] [--region REGION] [--metrics-hours N] [--no-metrics] [--no-upload] [--local-dir DIR] [--dry-run]`). It stages copies, masks account IDs, writes `evidence/<stamp>/MANIFEST.tsv` and `SUMMARY.txt`, uploads to the versioned evidence bucket, and downloads a verified local copy outside the repository. Run it after the last deploy, graph load, pipeline, smoke and experiment, and before cleanup (cleanup refuses otherwise). The human commits the manifests; bulk files stay in S3 and in the local copy.
Window 1: the script failed at line 191 with metrics on and was rerun with `--no-metrics` (CloudWatch exports missing; fixed in the retrieval repair). Window 2: manifests `evidence/20261130T021338Z/` with CloudWatch exports, 601 files verified.

## 9. Common failures and the window lessons

| Failure | Where seen | Cause | Remedy |
|---|---|---|---|
| Docker push: broken pipe on one large layer | window 2 | network MTU | lower the MTU (1400, then 1280 worked) and use a direct `docker push` |
| ACM import: "certificate is valid in the future" | window 2 deploy | WSL clock ahead after a Windows restart | check and correct the clock, then re-plan (49 add, 0 destroy) |
| Upload resets during the graph load upload | window 2 | dropped connections on large uploads | the upload step retries; rerun the script |
| Every query 500 `AUDIT_RECORD_INVALID` | window 2 | Fargate mounts `/tmp` root-owned 0755 while the image runs as uid 10001, so the ledger write failed and was misreported | image fix: runtime directory owned by 10001, `/tmp` 1777, `VOLUME ["/tmp"]`; ledger failure now abstains with a valid audit |
| Services log wire traffic at DEBUG | window 2 | logging configuration | production `logback.xml` (INFO), tested |
| Graph reads time out | window 1 | Neptune reads slower than the 5,000 ms default | graph probe route; timeouts raised for window 2 (12,000 / 12,000 / 25,000 ms) and passed as environment variables by Terraform |
| Bulk load `OUT_OF_MEMORY_ERROR` | window 1 | `db.t4g.medium` too small | `db.r6g.large`, LOW parallelism |
| Loader error "Array is not supported in opencypher" | window 1 | array header in the load CSV | `neptune-load-v2` (scalar headers) |
| Neptune unreachable from the loader | window 1 | security-group egress | repair 02 (Neptune SG egress) |
| Semantic stage failed, texts missing | window 1 | only the snapshot was uploaded | real subset uploader |
| ECS services not ready after a data load | windows 1 and 2 | services started before data existed | force-new-deployment |
| Cleanup: `BucketNotEmpty` on the logs bucket | window 1 | ALB and flow logs kept writing | script now empties the logs bucket before destroy and retries; window 2 finished through the script |
| Cleanup retry: `NoSuchBucket` | window 1 | script bug on retry | fixed in the retrieval repair |
| `terraform destroy` leaves a Container Insights log group | window 2 | ECS created it outside Terraform | the human deleted `/aws/ecs/containerinsights/scholarchain-course/performance` |
| Stop-hook warning after an edit | any session | `verify-tests-ran.sh` (decision 24) | run `sbt check`; record it in the report |

## 10. Rollback

Prepare: the previous task definition revisions are recorded by `deploy.sh` under `target/release/deploy-<stamp>/previous.json`. Execute: `bash scripts/rollback.sh --approved-by-human <name> [--env NAME] [--deploy-record DIR] [--timeout-seconds N] [--dry-run]`. Only `deploy-engineer` runs it, only after human approval (`/rollback`, `docs/agents.md` decision 19). It updates one service at a time and waits for stability; it runs no Terraform. Afterwards the state still names the newer revisions, so fix forward with a new commit, package, plan and deploy.
No rollback was executed in either window; the rollback script was replayed only as `--help` in Phase 17.

## 11. Incident escalation

1. Stop the action. Do not retry a blocked command another way (guard rule, `CLAUDE.md`).
2. Collect read-only evidence: logs under `target/`, CloudWatch, smoke results. Never read credential files or Terraform state.
3. Route through the orchestrator to `incident-responder` (`/incident`), which diagnoses, recommends and writes `docs/incidents/**` (the folder does not exist yet because no formal incident record was written; the windows' incidents are in `docs/agent-runs/phase-14/human-gate.md`).
4. A rollback recommendation goes to the human; `deploy-engineer` executes it after approval.
5. Cost or security surprises (unexpected resources, a forecast alert, exposed credentials): the human decides; rotate or delete credentials first.

## 12. Cleanup

```text
bash scripts/cleanup.sh --list                       # read-only; writes target/cleanup/<env>-<stamp>.inventory.txt and prints its SHA-256
bash scripts/cleanup.sh --confirm <SHA-256 of that inventory>
```

Run only by explicit human invocation. `--confirm` refuses unless a fresh inventory matches, `archive-evidence.sh` ran after the latest record, no EMR cluster is active, and the destroy-safety settings are confirmed. It then empties the buckets, destroys the environment, deregisters leftover task definitions and deletes the SSM parameters (usage: `bash scripts/cleanup.sh --help`).
**Ran in window 2** (CLEANED), then the human verified that no buckets, Neptune clusters, ECS clusters, load balancers, VPCs, network interfaces, Elastic IPs, log groups, ECR repositories, SSM parameters or active EMR clusters remained, and deactivated and deleted the bootstrap access key. The cleanup date is 2026-11-29 (20:36 CST end of window 2). The inventory hash recorded in the gate begins `b0e2b0ff`.
