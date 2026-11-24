# Phase 15 experiments: elasticity, failure recovery, performance

Owner: experiment-engineer (`experiments/**`, `load-tests/**`). Rubric R9 (scale-out and scale-in,
dashboard, failure recovery, UTC timestamps, cost) and R10 (timings at two dataset sizes).

The human runs everything below in the AWS window. Agents run none of it. The load never calls
`/v1/query` or any other route that can reach the LLM. It calls only `GET /v1/graph/nodes/{id}` and
`GET /v1/graph/nodes/{id}/neighbors` on evidence-graph-api.

## Files

| Path | What it is |
|---|---|
| `load-tests/graph-read-load.sh` | bash + curl load generator. It uses a stepped ramp and has hard caps (64 concurrency, 20 minutes, depth 3, limit 100). The token comes from `SCHOLARCHAIN_API_TOKEN` and is passed on stdin. It writes one CSV row per request. `--dry-run` prints the plan. |
| `load-tests/node-ids-v1.txt` | 33 real Researcher IDs from the Phase 7 load files. The selection rule is in the file header. |
| `experiments/elasticity-v1.json` | Manifest: load ramp 2,4,8,16,16 x 180 s, then 30 min with no load |
| `experiments/failure-recovery-v1.json` | Manifest: steady trickle of load (about 25 requests per minute) while the human stops one task |
| `experiments/performance-v1.json` | Manifest: derives the timings table for EMR 10k/50k and local 10k/50k |
| `experiments/bin/clocked-run.sh` | Wrapper used by elasticity-v1 and failure-recovery-v1. It samples the workstation-to-AWS clock offset into `<run dir>/clock/`, runs the program, then samples again. |
| `experiments/bin/elasticity-run.sh` | elasticity-v1 program. It runs the load, then the observation, and writes `phase-markers.csv`. |
| `experiments/bin/time-local.sh` | Times one local pipeline command and writes a new timing CSV |
| `experiments/tools/collect.py` | Collectors: `metrics` (CloudWatch `get-metric-data`), `poll` (ECS and ALB target health every 5 s), `emr` (cluster and step timelines of one cluster), all read-only; `clock` (offset from the HTTP `Date` header of an AWS HTTPS endpoint, with no credentials) |
| `experiments/tools/summarize.py` | Derivations from frozen raw files: `load`, `scaling`, `recovery`, `emr` |
| `experiments/tests/` | Unit tests on synthetic fixtures with hand-checked values |

## Conventions

- **Timestamps:** every timestamp is UTC ISO-8601 with a `Z` suffix. Request starts and poll times
  carry milliseconds (`2026-11-24T10:00:00.123Z`). CloudWatch datapoints are whole seconds and mark
  the start of their 60 s period. A timestamp without a zone is refused.
- **Percentiles:** nearest rank, so p95 is the `ceil(0.95 n)`-th smallest latency.
- **Errors:** an error is HTTP 5xx or no HTTP response (status `000`: timeout or connection
  failure). 429 (rate limited) and other 4xx responses are counted separately. `non_2xx_rate`
  covers everything that is not 2xx.
- **Raw results are never overwritten.** Every tool refuses an existing output file or a non-empty
  output directory. Derived files are named `derived-*.csv` and are rebuilt from the raw files with
  the commands below.
- **Account IDs:** raw AWS responses are saved with 12-digit numbers masked to their last four
  digits. CSV files hold task IDs and ARN suffixes, never ARNs.
- **Clock offset (two clocks).** Request times, phase markers, poll times, the stop time and the
  pipeline script's start and end times come from the workstation clock. CloudWatch datapoints, ECS
  `startedAt` and the EMR timelines come from AWS clocks. A WSL2 clock can drift after the host
  sleeps, so the offset is measured, not assumed:
  - `collect.py clock` sends 10 unauthenticated `GET /` requests, 1.1 s apart, to
    `https://monitoring.<region>.amazonaws.com/`. It sends no credentials and calls no API action.
    It reads the `Date` header of each response.
  - `offset_ms` = AWS time minus workstation time, so a workstation 40 s behind gives +40000. The
    `Date` header is truncated to the whole second. Each sample therefore bounds the offset between
    `D - receive` and `D + 1 s - send`. The estimate is the middle of the intersection of those
    intervals, and `uncertainty_ms` is half its width (about one round trip).
  - It is sampled at the start and the end of every experiment: by `clocked-run.sh` for
    elasticity-v1 and failure-recovery-v1, and by the human around each EMR run for performance-v1.
    The files are `clock-start.csv`, `clock-end.csv` and their `-samples.csv`.
  - The summaries use the mean of the two samples as the applied offset. The uncertainty is the
    larger sample uncertainty plus half the start-to-end drift. The summaries report the start,
    end, applied, uncertainty and status values.
  - It is applied only where two clocks meet: `scaling --metrics` moves the markers onto the AWS
    clock, and `recovery` moves the stop time onto the AWS clock for `seconds_to_ecs_started_at`,
    and also reports the uncorrected value.
  - Workstation-only comparisons need no correction: the load summary, `scaling --poll`, and the
    poll-based recovery times.
  - No row of the EMR timings mixes clocks, and its `clock_basis` column names the clock of each row.
  - If a sample fails, the run continues. The summary then labels the mixed values MIXED or uncorrected.

## Before the window (human)

1. Set the executable bit (agents cannot run chmod), then commit, because `run-experiment.sh`
   refuses a dirty tree:
   `chmod +x load-tests/graph-read-load.sh experiments/bin/*.sh experiments/tools/collect.py experiments/tools/summarize.py`
2. Approve the three manifests and the budget at the Phase 15 gate. Two decisions:
   - The rate limit was decided by ruling R2 (see "Rate limit" below). Confirm that the deployed
     evidence-graph-api task definition carries it.
   - The second EMR run: the 50k run happens only if the running window estimate is under $9 at
     that time (ruling R6).
3. Replay the dry runs. They make no request and call no AWS API:
   - `bash load-tests/graph-read-load.sh --base-url https://example.invalid --steps 2,4,8,16,16 --step-seconds 180 --dry-run`
   - `bash scripts/run-experiment.sh --manifest experiments/elasticity-v1.json --dry-run`
   - `bash scripts/run-experiment.sh --manifest experiments/failure-recovery-v1.json --dry-run`
   - `bash scripts/run-experiment.sh --manifest experiments/performance-v1.json --dry-run`
   - `python3 experiments/tools/collect.py metrics --region us-east-2 --cluster scholarchain-course --load-balancer-name scholarchain-course-alb --target-group-name scholarchain-course-evgraph --start 2026-11-24T10:00:00Z --end 2026-11-24T11:00:00Z --out-dir /tmp/x --dry-run`
   - `python3 experiments/tools/collect.py clock --phase start --region us-east-2 --out-dir /tmp/x --dry-run`
4. Run the tests: `python3 -m unittest discover -s experiments -v`
5. Optional check of the clock before the window. This sends 10 unauthenticated requests to the
   CloudWatch endpoint and needs no credentials:
   `python3 experiments/tools/collect.py clock --phase start --region us-east-2 --out-dir target/experiments/clock-check-<UTC stamp>`.
   If `offset_ms` is more than about 1000 in either direction, sync the WSL clock first, for
   example by restarting WSL with `wsl --shutdown`. Then measure again.

## Window commands, in order

Prerequisites: the environment is applied and deployed, the graph is loaded (`scripts/load-graph.sh`),
and the smoke test has passed. `SCHOLARCHAIN_API_TOKEN` is set in the shell. evidence-graph-api is at
1 running task. Use the names `R=us-east-2`, `C=scholarchain-course`, `TG=scholarchain-course-evgraph`
and `ALB=scholarchain-course-alb`.

Two directories:
- `<run dir>` is the `target/experiments/<id>/<stamp>/` folder that `run-experiment.sh` prints.
- `<poll dir>` is `target/experiments/<id>-poll-<UTC stamp>`. The poll has to start before
  `run-experiment.sh` creates `<run dir>`, so it cannot go inside it. The manifests use the same names.

### 1. elasticity-v1 (about 50 min)

1. Optional, for 5 s resolution. In a second terminal, start the poll just before you start the run
   (this is `<poll dir>`):
   `python3 experiments/tools/collect.py poll --region $R --cluster $C --service evidence-graph-api --target-group-name $TG --interval 5 --duration-minutes 55 --out-dir target/experiments/elasticity-v1-poll-<UTC stamp>`
2. Start the run: `bash scripts/run-experiment.sh --manifest experiments/elasticity-v1.json`
   - It samples the clock (up to 1 min), produces 15 min of load, waits 30 min with no requests,
     and then samples the clock again (up to 1 min).
   - Keep the CloudWatch dashboard (`terraform output dashboard_name`) open, and take screenshots
     of the scale-out and the scale-in.
3. Export the metrics. Use load_start minus 5 min and observe_end plus 5 min, from `<run dir>/phase-markers.csv`:
   `python3 experiments/tools/collect.py metrics --region $R --cluster $C --service evidence-graph-api --load-balancer-name $ALB --target-group-name $TG --start <T0>Z --end <T1>Z --out-dir <run dir>/metrics`
4. Derive the tables:
   - `python3 experiments/tools/summarize.py load --requests <run dir>/load/requests.csv --steps <run dir>/load/steps.csv --out <run dir>/derived-load-summary.csv`
   - `python3 experiments/tools/summarize.py scaling --metrics <run dir>/metrics/metrics.csv --markers <run dir>/phase-markers.csv --clock <run dir>/clock --out <run dir>/derived-scaling-metrics.csv`
   - If you ran the poll: `python3 experiments/tools/summarize.py scaling --poll <poll dir>/service.csv --markers <run dir>/phase-markers.csv --clock <run dir>/clock --out <run dir>/derived-scaling-poll.csv`

Expected outputs:
- `load/requests.csv`, `load/steps.csv`, `load/load-record.txt`, `load/parts/`
- `clock/clock-start.csv`, `clock/clock-end.csv`, and their `-samples.csv` files
- `phase-markers.csv`, `metrics/metrics.csv`, `metrics/get-metric-data-response.json`, `metrics/export-record.txt`
- `run-record.txt` and `run.log`
- The derived CSVs:
  - **Load summary:** per step, requests, throughput, the 2xx, 429, other 4xx, 5xx and `000`
    counts, `error_rate`, `non_2xx_rate`, and p50, p95 and p99 latency for all requests and for
    2xx only.
  - **Scaling summary:** `scale_out_seconds` (load start until 4 tasks are running) and
    `scale_in_seconds` (load stop until 1 task is running). If scale-out stops short of 4 tasks
    (for example 1, then 3, then 1), `scale_out_seconds` is empty. `scale_in_seconds` is still
    measured, from the observed maximum, and `scale_in_from` is `observed_max` instead of `target`.
    A cell stays empty only if its target was never reached.
  - **Clock columns:** `clock_basis` and the clock columns: the applied offset, the start and end
    offsets, the uncertainty and the status (see "Clock offset" above).

### 2. failure-recovery-v1 (about 20 min), after evidence-graph-api is back at 1 task

1. In a second terminal, start the poll (this is `<poll dir>`):
   `python3 experiments/tools/collect.py poll --region $R --cluster $C --service evidence-graph-api --target-group-name $TG --interval 5 --duration-minutes 20 --out-dir target/experiments/failure-recovery-v1-poll-<UTC stamp>`
2. Start the steady load: `bash scripts/run-experiment.sh --manifest experiments/failure-recovery-v1.json`.
   It samples the clock before and after the load.
3. **HUMAN-RUN STEP, about 5 min after the start, in your own shell.** Stop the one running
   evidence-graph-api task:
   ```
   TASK_ID="$(aws ecs list-tasks --region us-east-2 --cluster scholarchain-course --service-name evidence-graph-api --desired-status RUNNING --query 'taskArns[0]' --output text)"; TASK_ID="${TASK_ID##*/}"; echo "$TASK_ID"
   date -u +%Y-%m-%dT%H:%M:%S.%3NZ > <run dir>/stop-utc.txt; cat <run dir>/stop-utc.txt
   aws ecs stop-task --region us-east-2 --cluster scholarchain-course --task "$TASK_ID" --reason 'phase15 failure-recovery-v1 (human-run)' --query 'task.lastStatus' --output text
   ```
4. After the run, export the metrics for its time range (as in elasticity, `--out-dir <run dir>/metrics`).
5. Derive the recovery table:
   `python3 experiments/tools/summarize.py recovery --tasks <poll dir>/tasks.csv --service <poll dir>/service.csv --stop-utc "$(cat <run dir>/stop-utc.txt)" --requests <run dir>/load/requests.csv --clock <run dir>/clock --out <run dir>/derived-recovery.csv`

Expected output: `derived-recovery.csv` with these columns:
- `seconds_to_running_poll`: stop until the new task is RUNNING, at 5 s resolution
- `seconds_to_ecs_started_at`: stop until ECS `startedAt`, after the stop time is moved onto the
  AWS clock. It is exact up to `clock_uncertainty_ms`. `seconds_to_ecs_started_at_uncorrected`
  and `clock_note` are next to it.
- `seconds_to_healthy_target`: stop until the ALB target is healthy
- `seconds_to_service_recovered`
- `errors_in_window`, with the first and last error times

The stopped task and the new task are identified by task ID.

### 3. performance-v1 (EMR and local timings)

1. Run the EMR pipeline at each size. Each run uses two transient clusters, one after the other:
   Hadoop, then Spark. Collect both timelines right after the run, because EMR keeps a terminated
   cluster's description for a limited time. Let `K=target/experiments/performance-v1-clock/w10000-<UTC stamp>`:
   - `python3 experiments/tools/collect.py clock --phase start --region $R --out-dir $K`
   - `bash scripts/run-bounded-pipeline.sh --works 10000 --er-run-id <hex>` (or `--hadoop-only`)
   - `python3 experiments/tools/collect.py emr --region $R --cluster-id <hadoop_cluster_id from target/pipeline/<label>/run-record.txt> --out-dir target/pipeline/<label>/emr-hadoop`
   - `python3 experiments/tools/collect.py emr --region $R --cluster-id <spark_cluster_id> --out-dir target/pipeline/<label>/emr-spark` (skip this if the Spark half did not start)
   - `python3 experiments/tools/collect.py clock --phase end --region $R --out-dir $K`
   - Then repeat the same commands with `--works 50000` and a new `K`, only if the running window
     estimate is under $9 at that time (ruling R6).
2. Run the local timings on the workstation, with no AWS. Use the same slices and the arguments in
   `modules/hadoop/JOBS.md`:
   `bash experiments/bin/time-local.sh --size 10000 --stage hadoop-local --label w10000-local --out target/experiments/performance-v1-local/w10000-hadoop-local.csv -- sbt "hadoop/Test/runMain scholarchain.hadoop.pipeline.LocalBoundedPipeline ..."`
   Repeat with 50000.
3. Derive the table: `bash scripts/run-experiment.sh --manifest experiments/performance-v1.json`.
   It writes `<run dir>/timings.csv`, with one row per size, platform and stage, and a
   `clock_basis` column:
   - script wall clock
   - for each half (`hadoop:` and `spark:`): the half's wall clock, cluster provisioning, cluster
     lifetime, and each EMR step
   - each local run (including sbt start-up)

   Only completed runs are included, meaning every half of the run record has
   `<half>_result=COMPLETED`, and they must all come from one commit.
   - `<run dir>/timings-excluded.csv` lists every other run record (failed, interrupted, timed out,
     or from another commit) with the reason. Failed runs are never dropped silently.
   - If the completed runs name more than one commit, the derivation refuses. Rerun it with
     `python3 experiments/tools/summarize.py emr --pipeline-root target/pipeline --local-root target/experiments/performance-v1-local --clock-root target/experiments/performance-v1-clock --commit <sha> --out <new dir>/timings.csv`.
   - `<run dir>/timings-clock.csv` holds the offset measured around each EMR run.

### 4. Evidence and cleanup

Run `bash scripts/archive-evidence.sh`, then `scripts/cleanup.sh` (deploy-engineer, by explicit
human invocation).

## Cost bound

Assumed us-east-2 list prices. They come from `infra/terraform/README.md`, "Window cost estimate";
verify them on the AWS pricing pages.

| Item | Bound |
|---|---|
| elasticity-v1: up to 3 extra 0.25 vCPU / 2 GB Fargate tasks for at most about 50 min ($0.0101 + $0.0089 per task-hour), plus their public IPv4 ($0.005 per hour each) | <= $0.08 |
| failure-recovery-v1: one replacement task, under 20 min | <= $0.01 |
| ALB LCUs for the load (at most 16 concurrent small GET requests for 15 min) | <= $0.05 |
| CloudWatch `get-metric-data` (10 metrics per export, a few exports; $0.01 per 1,000 metrics requested) | <= $0.01 |
| ECS and ELB describe calls (poll) | $0.00 (no charge) |
| performance-v1, EMR: one multi-node run is already in the window estimate ($1.44 for 4 h, the upper bound). A second run (10k) adds up to $1.44 (multi-node) or $0.96 (single-node). | +$0.00 to +$1.44 |
| LLM spend | $0.00 (no route that reaches the LLM is called) |
| **Total added by Phase 15, beyond the window estimate** | **about $0.15 without the second EMR run; at most about $1.60 with it** |

The infra README's window bound is $12 AWS, with an expected total of about $8.92. A second
4-hour multi-node EMR run is over $12 in the README's worst case, so it needs explicit human
approval. A 10k run is expected to take well under 4 hours.

## Rate limit

Ruling R2 (Phase 14 pre-flight) raised the course environment's evidence-graph-api limit to 6000
requests per minute per token. It is set through `SCHOLARCHAIN_API_RATE_LIMIT_PER_MINUTE` from the
Terraform variable `evidence_graph_api_rate_limit_per_minute`, which defaults to 6000. The config
default is 60. The burst stays at 10, and the limit is per task process. query-api keeps its
defaults and is never called.

At 100 requests per second refill per task, some requests can still get 429 at concurrency 16
before scale-out. In that case:
- 429 responses still count in the ALB's `RequestCountPerTarget`, so they still drive scale-out.
- The summaries report 429 separately from errors.
- Latency of served requests is also reported over 2xx only.

The experiment never changes the limit. If the deployed value differs from 6000, a new manifest
version (for example `elasticity-v2`) records the value in force.
