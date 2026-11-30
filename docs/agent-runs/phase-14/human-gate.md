# Phase 14 human gate: Apply and deploy through human approval

Date: 2026-11-24. Human architect and ratifier: Uzair Azizuddin. Status: IN PROGRESS (pre-flight; nothing applied).

## Pre-flight step 0: DBLP slices (dataset-engineer; code-reviewer)
- The first run was BLOCKED-ON human because the work order allowed no script other than check.sh (a work-order error
  by the human architect). repair-01.md authorized exactly the slice, test and validator scripts.
- Repair step A: 10000 and 50000 slices built from the cached prefix (R2 not needed), exact counts by grep -c, well
  formed, byte-identical rerun, manifest validator passes, 14/14 fixture tests (one faulty test rewritten, judged sound
  by the reviewer). Step B: APPROVE with minors m1-m3 (dataset-engineer), carried.
- Ruling 2026-11-24 01:10: slice composition accepted for the window (10000 slice 99.5% incollection; 50000 slice 3
  articles and 472 inproceedings, because the first records in file order are encyclopedia entries). The EMR runs prove
  distributed execution, counters and timings at two sizes; the demo graph in Neptune comes from the Phase 7 load files.
  Recorded as a limitation.
- Incidents: off-list read-only commands in both agent runs (disclosed); the orchestrator first launched step B with a
  file reference instead of the pasted reports, stopped it before it reported, and relaunched it correctly.

## Pre-flight amendment 8: Hadoop target release (factory-engineer; code-reviewer APPROVE with minors)
- Evidence (human-run, 2026-11-23 21:57, us-east-2): emr-spark-8.1.0 has no Hadoop application; emr-7.14.0 provides
  Hadoop 3.4.2. Decision 22 now names two releases: Hadoop MapReduce on emr-7.14.0 (Hadoop 3.4.2, Java 17) and Spark on
  emr-spark-8.1.0 (Spark 4.1.1, Java 17); CLAUDE.md "Target platform" updated; no owner, hook or permission changed.
- Validation: validate-agent-files.sh PASS; settings.json and .mcp.json parse; test-hooks.sh 392/392.
- Pins in project/Versions.scala already satisfy the amended rule (spark 4.1.1, hadoop 3.4.2, scala3 3.3.7).
- Carried minors: m1 stale Versions.scala comment (dependency-updater); m2 dependency-updater role file says "the
  target EMR release" (factory-engineer, later amendment). Incident: the guard blocked one read-only grep whose pattern
  contained a blocked phrase; no workaround (Read tool used).
- Open check scheduled in the pre-flight repairs: the Scala 3 Hadoop job jar must bundle its Scala libraries and load
  them first on emr-7.14.0.

### Amendment 8 ratification
I, Uzair Azizuddin, reviewed the amendment 8 work order, the factory-engineer report, the code-reviewer review and the
validation output. I ratify amendment 8 at the commit recorded on the next line. It takes effect after a Claude Code
restart.
Amendment 8 commit: c227a3f43655d9cdf700aa8584a2cb4abd5b1694

## AWS window 1 record (Wed 2026-11-25 17:46 CST to Thu 2026-11-26 02:40 CST), human-written

Account: course account "Sign up for AWS (new)", Region us-east-2 (us-east-1 denied by SCP), profile scholarchain.
Deployed from the approved plan via scripts/deploy.sh; images pushed by scripts/package.sh --push at the plan commit.

### What ran (evidence: committed manifests in 208c68e, logs under target/)
- Hadoop on EMR emr-7.14.0, 1 primary + 1 core m5.xlarge (m5.large unsupported by EMR): 10k slice run 2b6bdece...
  (step about 14.7 min) and 50k slice run 1d8ad6b1... (step 23:44:37 to 00:02:27, about 17.8 min).
- Spark on EMR emr-spark-8.1.0 (amendment 8): run 5756dd4f... (about 22 min). Disclosure: its input was the local
  Hadoop run 7288987e..., uploaded by the human to s3://<data bucket>/hadoop/snapshot=dblp-2026-11-01/run=7288987e.../,
  because the ER decisions, vector subset and load files were pinned to that run. The EMR Hadoop runs above are
  separate evidence that the MapReduce jobs run on EMR.
- Neptune: bulk load OOM on db.t4g.medium; resized to db.r6g.large (repair 04, tfvars); openCypher loader rejected
  array headers, fixed by neptune-load-v2 (repair 05); full load LOADED, exit 0, --mode NEW.
- Services in AWS mode: readyz all ok after repair 03; smoke 10/11 (evidence check failed, as expected).
- Elasticity: 1 -> 3 tasks under load, scale-in to 1 after 1,137 s; 4,386 requests, 0 errors, 3 x 429; p50 0.55 s
  rising to 3.1 s at peak; throughput plateau about 5.4 rps; client/server clock offset 320 ms +/- 143 ms.
- Failure recovery: task stopped 07:07:02Z (human, aws ecs stop-task); replacement pending +33 s, running
  07:08:09Z (+67 s).
- Runtime queries: a01 (ambiguous name) abstained correctly with MULTIPLE_CANDIDATES via EXACT_NAME_KEY.
  FAILED: other benchmark queries abstained EMPTY_EVIDENCE after planner and resolver only; d01/p01 went async
  (202); t01/x01 returned 502. No evidence-backed answer was produced in AWS. Carried to the retrieval repair
  (prompt-retrieval-repair.md) and AWS window 2.

### Repairs inside the window
repair-02 (Neptune SG egress; EMR Market field R5), repair-03 (graph run ID from the S3 manifest; services start in
AWS mode; LaunchedBy tag; load-graph parallelism and RESUME), repair-04 (db.r6g.large allowed), repair-05
(neptune-load-v2). repair-03.md contains an accidental duplicate paste of one section; left verbatim.

### Human operational actions (recorded; no other hand edits to AWS resources)
- course.tfvars edits: EMR m5.xlarge x1 core, health_check_grace_period_seconds 600, Neptune class db.r6g.large,
  API rate limit 6000/min, bucket suffix and owner tags fixed.
- Re-uploaded the vector-subset snapshot objects with the four required metadata keys (sc-sha256, sc-run-id,
  sc-schema-version, sc-source).
- Uploaded the local Hadoop run 7288987e... to S3 (above).
- ECS force-new-deployment after repair 03; ecs stop-task for the failure-recovery exercise.
- Spend limit raised to $400 after a forecast-based stop, then lowered to $100 (the minimum AWS allowed after
  raising; the $20 target was refused).
- Teardown: scripts/cleanup.sh --list/--confirm destroyed everything except the logs bucket (BucketNotEmpty: ALB and
  flow logs kept writing; the retry then failed on NoSuchBucket for the already-deleted data bucket, a script bug).
  Finished by hand: emptied the logs bucket (AWS CLI delete-objects on versions and delete markers), then a saved
  terraform plan -destroy (1 resource: the logs bucket) applied. Deleted the three SSM parameters by hand.
  Verified afterwards: no buckets, VPCs, ENIs, log groups, Elastic IPs, ECR repositories or active EMR clusters;
  Neptune, ECS and ELB empty; EMR cluster TERMINATED. Old ECS task-definition revisions may remain ACTIVE (free).
- archive-evidence.sh failed at line 191 (`p: unbound variable`); rerun with --no-metrics, so CloudWatch metric
  exports are missing from the archive (script bug carried to the retrieval repair, step 5).

### Incidents (disclosed)
- An agent ran `ls ~/.aws | wc -l` and a `find /`: credential-location inspection, counts only, no contents shown.
- Recursive greps by agents printed Terraform state lines twice (IAM role names, bucket name, account ID). No
  credentials or keys were exposed; the account ID is not a secret but is masked in reports. Control since then:
  work orders forbid recursive search under infra/ and target/ and restrict greps to *.tf/*.md/*.sh.
- Off-list commands and orchestrator paste-protocol slips; stop-hook warnings (decision 24 behaviour).
- [check] add the host crash here if it happened during the window.

### Cost
Billing console (2026-11-28): AWS $3 for November to date (charges can lag up to 24 h); Anthropic $0.32; Voyage $0 (free allowance). Project total about $3.32 of the $25 budget. Nothing billable running after 02:40 CST.

### Decision
Phase 14 window 1: ACCEPTED WITH A CARRIED FAILURE. Accepted commit 5fe5114 (last phase-14 agent commit); evidence
manifests 208c68e (phase-15). The evidence-backed query is not yet demonstrated in AWS; it is the first goal of
window 2 after the retrieval repair.
Uzair Azizuddin, 2026-11-28.

## Retrieval repair before window 2 (2026-11-28 19:40 to 2026-11-29 02:02 CST), human-written

Work order: prompt-retrieval-repair.md; repair record: repair-retrieval-01.md. Reports recorded verbatim by the human
from the orchestrator's scratchpad into agent-report-retrieval-repair.md and review-report-retrieval-repair.md,
because protect-constitution.sh correctly blocked agent writes to those non-standard names (the work order named
them wrongly; my error). Run unattended with acceptEdits and the allow list.

Outcome: step 1 found that every window-1 query shape answers with evidence IDs when Neptune responds well, so the
live failures were failed or slow calls whose error text was discarded at every layer; the exact live cause remains
unproven and is measured in window 2 by the graph probe (likely timeouts on T7/T6/T2). Delivered: typed graph
errors, rewritten top-N and community queries, local/Neptune parity suite, GraphQueryProbe at the authenticated
GET /v1/query/graph-probe (moved from /v1/admin because the ALB does not route it), typed stage-failure reasons
instead of a swallowed EMPTY_EVIDENCE, no bare 502s, async jobs complete, script fixes (cleanup NoSuchBucket, logs
bucket emptied before each destroy, guidance when outputs are missing, task-definition deregistration;
archive-evidence line 191), smoke probe and known-answer checks. Review REQUEST_CHANGES (M1 probe unroutable, M2
shellcheck not run), repaired; re-review APPROVE. Final evidence: bash scripts/check.sh RESULT: PASS, full sbt check
finished 2026-11-29 01:52 with 0 failures, after the last code edit. shellcheck clean on all 17 scripts.

Ratified: answer-response-v2 kept (two additive abstention reasons, no field changes). Accepted: T5 shortest path
stays on Gremlin; the window-2 probe tests it first. Ruling: shellcheck on .claude/hooks is advisory in check.sh
(27 findings, constitutional files, fix only by ratified amendment); shellcheck on scripts/** blocks.

Known limitations: m2 printed cleanup guidance takes its prefix from tags; m4 INVALID_REQUEST detail may hold user
input (not output by any caller); m5 later analysis reads still run after one fails; m6 transient embedding
failures classified non-retryable; m7 FailureHandlingSuite graph-timeout test accepts either reason; q1 golden
ids.py not rerun; mR1 services test copies the ALB path patterns; mR3 advisory hook step reports advisory even if
shellcheck crashes; 27 hook shellcheck findings.

Tuning facts (R4): graph read timeouts 5000 ms, sync deadline 15000 ms (also the 202 threshold), graph pool 16
threads, queue 64; ALB idle timeout default 60 s (not set in course.tfvars). The environment variables are not set in
the task definitions, so changing them needs a Terraform change, not an image rebuild.

Process deviations (all read-only, self-reported): off-list sed -n, awk, pgrep, `&` with `echo $!`, the forbidden
`$(pgrep ...)` (step 4), terraform fmt/validate (step 5; neither reads state), `timeout 590 sbt` with `cd &&` (R1),
`tail -f` waits (R3), check.sh run twice (the first printed a false FAIL line, fixed). The orchestrator passed
labelled excerpts of earlier reports as background. One stop-hook warning after R1 (tests unverified until R3; R3
then passed). The human removed target/retrieval-repair-inputs/target/full-plan-console.log (a Terraform plan log)
after launch; none of the reports mention reading it.

Decision: retrieval repair ACCEPTED. Accepted commit: see commit.txt (last phase-14 agent commit, infra-engineer).
Uzair Azizuddin, 2026-11-29.

## Pre-window-2 orders (2026-11-29 14:45 to 16:15 CST), human-written
- prompt-timeout-prep.md (infra-engineer): retrieval_graph_timeout_ms, neptune_client_query_timeout_ms,
  api_synchronous_deadline_ms and api_max_threads passed to all three services as environment variables, defaults
  unchanged, with cross-checks between them. guard-dangerous.sh blocked the agent's checkov command (it named
  terraform.tfstate in --skip-path); the human ran checkov with --framework terraform
  (target/window2/checkov-timeout-prep.log): only the existing baseline findings (WAF, S3 access logs and events,
  KMS on log groups, Fargate platform version, shared roles), none about environment variables. tflint not installed;
  waived. Review: see review-report-timeout-prep.md. Window-2 values in the human-owned course.tfvars: 12000 /
  12000 / 25000 / 16.
- prompt-subset-upload-main.md (storage-engineer): SubsetUploadMain runs the real uploader (snapshot files and the
  10,000 text objects under their textKeys), and the S3 adapter now retries dropped connections. Finding: window 1
  uploaded only the snapshot with aws s3 sync, so the text objects were missing, the likely cause of the semantic
  stage failures. Dry run: 11 snapshot files (47.3 MB), 10,000 texts (8.9 MB). Review APPROVE (two minors: the
  networkCalls counter is not measured; a retried put can count as skipped).
- Deviation: the subset order was sent before the timeout review ran (human); the review ran afterwards.

## AWS window 2 record (Sun 2026-11-29 16:05 to 20:36 CST), human-written

Goal met: an evidence-backed collaboration query through the deployed API in AWS.
Sequence: SSM parameters -> registries plan (6 add) and deploy -> package/push (two broken-pipe failures on one large
layer; fixed by MTU 1280 and a direct docker push) -> full plan (174 add, 0 destroy) -> deploy failed on the ACM
import ("certificate is valid in the future": WSL clock ahead after the Windows restart; clock checked, re-plan 49 add,
0 destroy) -> deploy -> cleanup --list (inventory b0e2b0ff...) -> SubsetUploadMain (11 snapshot files and 10,000 texts,
0 failed) -> load-graph (upload retried; nodes 10,661,816 and edges 10,496,456 records, 0 errors, about 42 min, LOW
parallelism, db.r6g.large) -> force-new-deployment -> smoke.
Live timeouts verified on the task definitions: 12000 / 12000 / 25000 ms.

Findings and fixes inside the window:
- Graph probe 10/10 reads ok (window-1 retrieval failure fixed live).
- Every query then failed with AUDIT_RECORD_INVALID (HTTP 500). Root cause (prompt-audit-fix.md): the LLM spend
  ledger could not be written because Fargate mounts /tmp as a root-owned 0755 bind mount while the image runs as uid
  10001; the failed ledger write was misreported and the audit rejected the record. Fixes: rag-engineer (a ledger
  failure abstains with a valid audit), service-engineer (logback INFO, wire loggers off), build-engineer
  (prompt-runtime-dir-fix.md: runtime directory owned by 10001, /tmp 1777, VOLUME ["/tmp"] so ECS copies the
  ownership). Local check as uid 10001 on a read-only root: WRITABLE. Rebuilt at 45453216, plan 0 add / 3 change /
  3 replace (task definitions only, stateful 0), deployed, services stable.
- Security incident: the services had logged at DEBUG in AWS including raw HTTP wire traffic and SDK signing stages
  (possibly task-role session headers). Logs were private and deleted at cleanup; temporary role credentials expire.
  Fixed by the production logback.xml (test enforces no DEBUG or wire logging).
- Stop-hook warnings: tests unverified after the audit-fix steps 1-2 (one full sbt check at step 4 covered them) and
  after the Dockerfile change (not covered by sbt; the docker run check is the test).

Live demo results (all through the ALB, recorded):
- smoke-test d01: PASS on every check: 202 then answered with verified evidence ID sc:evidence:cc0b9bb3...; evidence
  endpoint 200; idempotent repeat 202; conflicting repeat 409; 401 without token.
- p01 (path, T5 Gremlin): answered with verified evidence.
- t01: the verifier labelled the claim partially supported and kept it out of the verified claims (unsupported-claim
  behaviour, live); explain-view-v2 shows the plan, templates T2/T3/T8, evidence IDs and versions.
- x01 (citation bait): answered only identity and publication count; no invented citation or h-index.
- a01: abstained AMBIGUOUS_NAME with candidates. j01 (prompt injection): abstained INVALID_LLM_OUTPUT; nothing run.
Archive: archive-evidence.sh with CloudWatch exports (line-191 fix works); manifests evidence/20261130T021338Z/
committed; verified local copy ~/scholarchain-evidence/20261130T021338Z/.
Cleanup: cleanup.sh --list/--confirm CLEANED (logs bucket emptied and retried automatically; task definitions
deregistered and deleted; 3/3 ECR repositories destroyed; SSM parameters deleted). Human: deleted the Container
Insights log group /aws/ecs/containerinsights/scholarchain-course/performance (created by ECS outside Terraform).
Verified: no buckets, Neptune, ECS clusters, load balancers, VPCs, ENIs, Elastic IPs, log groups, ECR repositories, SSM
parameters or active EMR clusters. Bootstrap access key deactivated and deleted in the console; sts call now fails
with InvalidClientTokenId.
Human operational actions: course.tfvars timeout values; MTU 1400 then 1280; clock check; direct docker push; ECS
force-new-deployment; log-group delete; access-key deletion.
Cost: window 2 estimated about $3 (Neptune db.r6g.large about 4 h, Fargate, ALB, LLM about $0.10); confirm in Billing.

Decision: Phase 14 ACCEPTED. The core path (resolution, graph metrics and paths, semantic context, synthesis,
verification, evidence and explain endpoints, abstention, idempotency) is demonstrated live in AWS.
Accepted commit: see commit.txt.
Uzair Azizuddin, 2026-11-29.
