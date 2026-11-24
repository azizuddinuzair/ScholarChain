#!/usr/bin/env python3
"""Phase 15 collectors (read-only AWS CLI calls, run by the human in the AWS window).

Owner: experiment-engineer. Standard library only; every AWS call goes through
tools.common.aws_json, which allows only the read-only operations it lists.

Subcommands:
  metrics   CloudWatch get-metric-data for a UTC time range -> metrics.csv (long format)
  poll      ECS service, task and ALB target-health polling -> service.csv, tasks.csv
  emr       EMR describe-cluster and list-steps of one pipeline cluster -> emr-cluster.json, emr-steps.json
            (run once per cluster: the Hadoop half into <label>/emr-hadoop, the Spark half into <label>/emr-spark)
  clock     workstation-to-AWS clock offset from the HTTP Date header of an AWS HTTPS endpoint
            -> clock-<phase>.csv (offset_ms = AWS minus workstation) and clock-<phase>-samples.csv.
            No credentials and no AWS API action: one unauthenticated GET / per sample.

Every output directory must be new or empty; files are created, never overwritten. Raw AWS
responses are saved with account IDs masked to their last four digits; ARNs are never written to
CSV files (task IDs and ARN suffixes only).

Examples (UTC times must end in Z):
  python3 experiments/tools/collect.py metrics --region us-east-2 --cluster scholarchain-course \
      --service evidence-graph-api --load-balancer-name scholarchain-course-alb \
      --target-group-name scholarchain-course-evgraph \
      --start 2026-11-24T10:00:00Z --end 2026-11-24T11:00:00Z --out-dir target/experiments/.../metrics
  python3 experiments/tools/collect.py poll --region us-east-2 --cluster scholarchain-course \
      --service evidence-graph-api --target-group-name scholarchain-course-evgraph \
      --interval 5 --duration-minutes 20 --out-dir target/experiments/.../poll
  python3 experiments/tools/collect.py emr --region us-east-2 --cluster-id j-XXXXXXXX \
      --out-dir target/pipeline/<label>/emr-hadoop
  python3 experiments/tools/collect.py clock --phase start --region us-east-2 \
      --out-dir target/experiments/<id>/<stamp>/clock
"""

from __future__ import annotations

import argparse
import email.utils
import http.client
import json
import os
import re
import ssl
import sys
import time
from datetime import datetime, timedelta, timezone
from typing import Any, Callable, Sequence

if __package__ in (None, ""):
    sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from tools.common import (  # noqa: E402
    CLOCK_HEADER,
    CLOCK_SAMPLES_HEADER,
    aws_json,
    clock_sample_bounds,
    ensure_new_dir,
    estimate_clock_offset,
    fmt_num,
    fmt_utc,
    mask_account_ids,
    parse_utc,
    parse_utc_strict_z,
    write_new_csv,
    write_new_json_masked,
    write_new_text,
)

# --------------------------------------------------------------------------------------------------
# metrics
# --------------------------------------------------------------------------------------------------

METRICS_HEADER = ["timestamp_utc", "metric_id", "namespace", "metric_name", "stat", "dimensions", "value"]
MAX_RANGE = timedelta(hours=24)


def lb_suffix_from_arn(arn: str) -> str:
    """arn:aws:elasticloadbalancing:<region>:<acct>:loadbalancer/app/<name>/<id> -> app/<name>/<id>."""
    marker = ":loadbalancer/"
    if marker not in arn:
        raise ValueError("not a load balancer ARN")
    return arn.split(marker, 1)[1]


def tg_suffix_from_arn(arn: str) -> str:
    """arn:aws:elasticloadbalancing:<region>:<acct>:targetgroup/<name>/<id> -> targetgroup/<name>/<id>."""
    tail = arn.rsplit(":", 1)[-1]
    if not tail.startswith("targetgroup/"):
        raise ValueError("not a target group ARN")
    return tail


def metric_specs(cluster: str, service: str, lb_suffix: str, tg_suffix: str) -> list[dict[str, Any]]:
    """The elasticity-v1 metric set. ECS task counts come from Container Insights (enabled on the
    cluster by Terraform); CPU from AWS/ECS; ALB metrics for the evidence-graph-api target group."""
    ecs = [("ClusterName", cluster), ("ServiceName", service)]
    alb = [("TargetGroup", tg_suffix), ("LoadBalancer", lb_suffix)]
    return [
        {"id": "running", "ns": "ECS/ContainerInsights", "name": "RunningTaskCount", "stat": "Average", "dims": ecs},
        {"id": "desired", "ns": "ECS/ContainerInsights", "name": "DesiredTaskCount", "stat": "Average", "dims": ecs},
        {"id": "cpu", "ns": "AWS/ECS", "name": "CPUUtilization", "stat": "Average", "dims": ecs},
        {"id": "cpumax", "ns": "AWS/ECS", "name": "CPUUtilization", "stat": "Maximum", "dims": ecs},
        {"id": "reqpertarget", "ns": "AWS/ApplicationELB", "name": "RequestCountPerTarget", "stat": "Sum", "dims": alb},
        {"id": "requests", "ns": "AWS/ApplicationELB", "name": "RequestCount", "stat": "Sum", "dims": alb},
        {"id": "resptime", "ns": "AWS/ApplicationELB", "name": "TargetResponseTime", "stat": "Average", "dims": alb},
        {"id": "resptimep95", "ns": "AWS/ApplicationELB", "name": "TargetResponseTime", "stat": "p95", "dims": alb},
        {"id": "target5xx", "ns": "AWS/ApplicationELB", "name": "HTTPCode_Target_5XX_Count", "stat": "Sum", "dims": alb},
        {"id": "healthy", "ns": "AWS/ApplicationELB", "name": "HealthyHostCount", "stat": "Minimum", "dims": alb},
    ]


def build_queries(specs: list[dict[str, Any]], period: int) -> list[dict[str, Any]]:
    return [
        {
            "Id": s["id"],
            "Label": f'{s["name"]} {s["stat"]}',
            "ReturnData": True,
            "MetricStat": {
                "Metric": {
                    "Namespace": s["ns"],
                    "MetricName": s["name"],
                    "Dimensions": [{"Name": k, "Value": v} for k, v in s["dims"]],
                },
                "Period": period,
                "Stat": s["stat"],
            },
        }
        for s in specs
    ]


def metric_rows(response: dict[str, Any], specs: list[dict[str, Any]]) -> tuple[list[list[str]], dict[str, str]]:
    """Turns a get-metric-data response (possibly several pages merged by the CLI, with the same Id
    in several entries) into long-format rows sorted by metric_id then time, plus each Id's status."""
    by_id = {s["id"]: s for s in specs}
    points: dict[tuple[str, str], float] = {}
    status: dict[str, str] = {}
    for result in response.get("MetricDataResults", []):
        mid = result["Id"]
        if mid not in by_id:
            raise ValueError(f"unexpected metric id {mid!r}")
        st = result.get("StatusCode", "Complete")
        if status.get(mid, "Complete") == "Complete":
            status[mid] = st
        for ts, val in zip(result.get("Timestamps", []), result.get("Values", [])):
            points[(mid, fmt_utc(parse_utc(ts)))] = float(val)
    for s in specs:
        status.setdefault(s["id"], "NoData")
    rows = []
    for (mid, ts) in sorted(points):
        s = by_id[mid]
        dims = ";".join(f"{k}={v}" for k, v in s["dims"])
        rows.append([ts, mid, s["ns"], s["name"], s["stat"], dims, repr_value(points[(mid, ts)])])
    return rows, status


def repr_value(v: float) -> str:
    return f"{v:.6f}".rstrip("0").rstrip(".") if v != int(v) else str(int(v))


def cmd_metrics(a: argparse.Namespace) -> int:
    start = parse_utc_strict_z(a.start)
    end = parse_utc_strict_z(a.end)
    if not start < end or end - start > MAX_RANGE:
        raise SystemExit("refused: --start must be before --end, and the range at most 24 h")
    if a.period not in (60, 300):
        raise SystemExit("--period must be 60 or 300")
    if a.from_response:
        with open(a.from_response, encoding="utf-8") as fh:
            response = json.load(fh)
        lb, tg = a.load_balancer or "app/unknown/unknown", a.target_group or "targetgroup/unknown/unknown"
    else:
        lb = a.load_balancer
        tg = a.target_group
        if not lb and not a.load_balancer_name:
            raise SystemExit("--load-balancer (ARN suffix app/...) or --load-balancer-name is required")
        if not tg and not a.target_group_name:
            raise SystemExit("--target-group (ARN suffix targetgroup/...) or --target-group-name is required")
        if a.dry_run:
            lb = lb or f"<suffix of {a.load_balancer_name}>"
            tg = tg or f"<suffix of {a.target_group_name}>"
        else:
            if not lb:
                r = aws_json(a.region, "elbv2", "describe-load-balancers", ["--names", a.load_balancer_name])
                lb = lb_suffix_from_arn(r["LoadBalancers"][0]["LoadBalancerArn"])
            if not tg:
                r = aws_json(a.region, "elbv2", "describe-target-groups", ["--names", a.target_group_name])
                tg = tg_suffix_from_arn(r["TargetGroups"][0]["TargetGroupArn"])
    specs = metric_specs(a.cluster, a.service, lb, tg)
    queries = build_queries(specs, a.period)
    args = [
        "--metric-data-queries", json.dumps(queries, separators=(",", ":")),
        "--start-time", fmt_utc(start), "--end-time", fmt_utc(end), "--scan-by", "TimestampAscending",
    ]
    if a.dry_run:
        print("DRY RUN: would call (read-only):")
        print(f"  aws --region {a.region} --output json cloudwatch get-metric-data \\")
        print(f"    --start-time {fmt_utc(start)} --end-time {fmt_utc(end)} --scan-by TimestampAscending \\")
        print("    --metric-data-queries '<queries.json>'")
        print(json.dumps(queries, indent=2))
        return 0
    if not a.from_response:
        response = aws_json(a.region, "cloudwatch", "get-metric-data", args)
    ensure_new_dir(a.out_dir)
    write_new_json_masked(os.path.join(a.out_dir, "queries.json"), queries)
    write_new_json_masked(os.path.join(a.out_dir, "get-metric-data-response.json"), response)
    rows, status = metric_rows(response, specs)
    n = write_new_csv(os.path.join(a.out_dir, "metrics.csv"), METRICS_HEADER, rows)
    record = [
        "collector=experiments/tools/collect.py metrics",
        f"region={a.region}", f"cluster={a.cluster}", f"service={a.service}",
        f"load_balancer={lb}", f"target_group={tg}",
        f"start_utc={fmt_utc(start)}", f"end_utc={fmt_utc(end)}", f"period_s={a.period}",
        f"collected_utc={fmt_utc(datetime.now(timezone.utc))}", f"rows={n}",
        "status=" + ",".join(f"{k}:{v}" for k, v in sorted(status.items())),
        "source=" + ("saved response " + a.from_response if a.from_response else "aws cloudwatch get-metric-data"),
    ]
    write_new_text(os.path.join(a.out_dir, "export-record.txt"), mask_account_ids("\n".join(record)) + "\n")
    print(f"metrics.csv: {n} rows; status {status}")
    return 0


# --------------------------------------------------------------------------------------------------
# poll
# --------------------------------------------------------------------------------------------------

SERVICE_HEADER = [
    "poll_utc", "desired", "running", "pending",
    "targets_healthy", "targets_initial", "targets_unhealthy", "targets_draining", "targets_other",
]
TASKS_HEADER = [
    "poll_utc", "task_id", "last_status", "desired_status", "created_at_utc", "started_at_utc",
    "stopped_at_utc", "private_ip", "target_state",
]


def _opt_utc(value: Any) -> str:
    if value in (None, ""):
        return ""
    if isinstance(value, (int, float)):
        return fmt_utc(datetime.fromtimestamp(float(value), tz=timezone.utc), millis=True)
    return fmt_utc(parse_utc(str(value)), millis=True)


def task_private_ip(task: dict[str, Any]) -> str:
    for att in task.get("attachments", []):
        for d in att.get("details", []):
            if d.get("name") == "privateIPv4Address":
                return str(d.get("value", ""))
    return ""


def poll_rows(
    poll_utc: str, services: dict[str, Any], tasks: dict[str, Any], health: dict[str, Any]
) -> tuple[list[Any], list[list[Any]]]:
    """One poll -> one service.csv row and one tasks.csv row per task. Task ARNs are reduced to the
    task ID (the last path segment), so no account ID is written."""
    svc = (services.get("services") or [{}])[0]
    states: dict[str, str] = {}
    counts = {"healthy": 0, "initial": 0, "unhealthy": 0, "draining": 0, "other": 0}
    for d in health.get("TargetHealthDescriptions", []):
        state = d.get("TargetHealth", {}).get("State", "unknown")
        states[str(d.get("Target", {}).get("Id", ""))] = state
        counts[state if state in counts else "other"] += 1
    service_row = [
        poll_utc, svc.get("desiredCount", ""), svc.get("runningCount", ""), svc.get("pendingCount", ""),
        counts["healthy"], counts["initial"], counts["unhealthy"], counts["draining"], counts["other"],
    ]
    task_rows = []
    for t in sorted(tasks.get("tasks", []), key=lambda t: t.get("taskArn", "")):
        ip = task_private_ip(t)
        task_rows.append([
            poll_utc, t.get("taskArn", "").rsplit("/", 1)[-1], t.get("lastStatus", ""), t.get("desiredStatus", ""),
            _opt_utc(t.get("createdAt")), _opt_utc(t.get("startedAt")), _opt_utc(t.get("stoppedAt")),
            ip, states.get(ip, "not-registered"),
        ])
    return service_row, task_rows


def cmd_poll(a: argparse.Namespace) -> int:
    if not 2 <= a.interval <= 60:
        raise SystemExit("--interval must be 2..60 seconds")
    if not 1 <= a.duration_minutes <= 60:
        raise SystemExit("--duration-minutes must be 1..60")
    if not a.target_group_name:
        raise SystemExit("--target-group-name is required")
    if a.dry_run:
        print("DRY RUN: every poll would call (read-only): ecs describe-services, ecs list-tasks, "
              "ecs describe-tasks, elbv2 describe-target-health "
              f"every {a.interval} s for {a.duration_minutes} min; out-dir {a.out_dir}")
        return 0
    ensure_new_dir(a.out_dir)
    tg = aws_json(a.region, "elbv2", "describe-target-groups", ["--names", a.target_group_name])
    tg_arn = tg["TargetGroups"][0]["TargetGroupArn"]  # kept in memory only, never written
    service_rows: list[list[Any]] = []
    task_rows: list[list[Any]] = []
    deadline = time.monotonic() + a.duration_minutes * 60
    last_services: dict[str, Any] = {}
    service_path = os.path.join(a.out_dir, "service.csv")
    tasks_path = os.path.join(a.out_dir, "tasks.csv")
    print(f"polling every {a.interval} s for {a.duration_minutes} min (Ctrl-C stops early; rows are kept)")
    try:
        while time.monotonic() < deadline:
            started = time.monotonic()
            poll_utc = fmt_utc(datetime.now(timezone.utc), millis=True)
            services = aws_json(a.region, "ecs", "describe-services", ["--cluster", a.cluster, "--services", a.service])
            listed = aws_json(a.region, "ecs", "list-tasks", ["--cluster", a.cluster, "--service-name", a.service])
            arns = listed.get("taskArns", [])
            tasks = (
                aws_json(a.region, "ecs", "describe-tasks", ["--cluster", a.cluster, "--tasks", *arns])
                if arns else {"tasks": []}
            )
            health = aws_json(a.region, "elbv2", "describe-target-health", ["--target-group-arn", tg_arn])
            srow, trows = poll_rows(poll_utc, services, tasks, health)
            service_rows.append(srow)
            task_rows.extend(trows)
            last_services = services
            print(f"{poll_utc} desired={srow[1]} running={srow[2]} pending={srow[3]} healthy={srow[4]}", flush=True)
            time.sleep(max(0.0, a.interval - (time.monotonic() - started)))
    except KeyboardInterrupt:
        print("stopped by Ctrl-C; writing the rows collected so far")
    write_new_csv(service_path, SERVICE_HEADER, service_rows)
    write_new_csv(tasks_path, TASKS_HEADER, task_rows)
    events = (last_services.get("services") or [{}])[0].get("events", [])
    write_new_json_masked(os.path.join(a.out_dir, "service-events.json"), events)
    write_new_text(
        os.path.join(a.out_dir, "poll-record.txt"),
        mask_account_ids("\n".join([
            "collector=experiments/tools/collect.py poll", f"region={a.region}", f"cluster={a.cluster}",
            f"service={a.service}", f"target_group_name={a.target_group_name}", f"interval_s={a.interval}",
            f"polls={len(service_rows)}",
            f"first_poll_utc={service_rows[0][0] if service_rows else ''}",
            f"last_poll_utc={service_rows[-1][0] if service_rows else ''}",
        ])) + "\n",
    )
    print(f"service.csv {len(service_rows)} rows, tasks.csv {len(task_rows)} rows in {a.out_dir}")
    return 0


# --------------------------------------------------------------------------------------------------
# emr
# --------------------------------------------------------------------------------------------------


def cmd_emr(a: argparse.Namespace) -> int:
    if not a.cluster_id.startswith("j-"):
        raise SystemExit("--cluster-id must look like j-XXXXXXXX (from run-record.txt hadoop_cluster_id= or spark_cluster_id=)")
    if a.dry_run:
        print(f"DRY RUN: would call (read-only): aws emr describe-cluster --cluster-id {a.cluster_id}; "
              f"aws emr list-steps --cluster-id {a.cluster_id}; out-dir {a.out_dir}")
        return 0
    cluster = aws_json(a.region, "emr", "describe-cluster", ["--cluster-id", a.cluster_id])
    steps = aws_json(a.region, "emr", "list-steps", ["--cluster-id", a.cluster_id])
    ensure_new_dir(a.out_dir)
    write_new_json_masked(os.path.join(a.out_dir, "emr-cluster.json"), cluster)
    write_new_json_masked(os.path.join(a.out_dir, "emr-steps.json"), steps)
    print(f"emr-cluster.json and emr-steps.json written to {a.out_dir}")
    return 0


# --------------------------------------------------------------------------------------------------
# clock
# --------------------------------------------------------------------------------------------------

_CLOCK_URL_RE = re.compile(r"^https://([a-z0-9-]+(?:\.[a-z0-9-]+)*\.amazonaws\.com)/?$")
_REGION_RE = re.compile(r"^[a-z]{2}(?:-[a-z]+)+-\d$")
_PHASE_RE = re.compile(r"^[a-z][a-z0-9-]{0,31}$")


def clock_url(url: str | None, region: str | None) -> tuple[str, str]:
    """The AWS HTTPS endpoint whose Date header is read: --url, or the regional CloudWatch endpoint
    (the clock CloudWatch timestamps come from). Only https://<host>.amazonaws.com/ is accepted."""
    if not url:
        if not region or not _REGION_RE.match(region):
            raise SystemExit("--region (for example us-east-2) or --url is required")
        url = f"https://monitoring.{region}.amazonaws.com/"
    m = _CLOCK_URL_RE.match(url)
    if not m:
        raise SystemExit(f"refused: --url must be https://<host>.amazonaws.com/ with no path (got {url})")
    return url, m.group(1)


def parse_date_header(value: str) -> int:
    """RFC 7231 HTTP Date (always GMT) -> epoch seconds."""
    dt = email.utils.parsedate_to_datetime(value)
    if dt is None or dt.tzinfo is None or dt.utcoffset() != timedelta(0):
        raise ValueError(f"not a GMT HTTP date: {value!r}")
    return int(dt.timestamp())


def open_date_probe(host: str, timeout: float) -> Callable[[], tuple[float, float, int, str]]:
    """Returns fetch() -> (send epoch s, receive epoch s, HTTP status, Date header). One keep-alive
    HTTPS connection with certificate verification; no credentials, no body, no redirects followed,
    no proxy. The connection is opened before the send time is taken, so the TLS handshake is not
    inside the interval."""
    ctx = ssl.create_default_context()
    conn = http.client.HTTPSConnection(host, 443, timeout=timeout, context=ctx)

    def fetch() -> tuple[float, float, int, str]:
        if conn.sock is None:
            conn.connect()
        send = time.time()
        try:
            conn.request("GET", "/", headers={"User-Agent": "scholarchain-clock-probe/1", "Accept": "*/*"})
            resp = conn.getresponse()
            recv = time.time()
            resp.read()
        except Exception:
            conn.close()
            raise
        if resp.will_close:
            conn.close()
        return send, recv, resp.status, resp.getheader("Date") or ""

    return fetch


def sample_clock(
    fetch: Callable[[], tuple[float, float, int, str]], n: int, max_seconds: float,
    sleep: Callable[[float], None] | None = None, monotonic: Callable[[], float] | None = None,
) -> tuple[list[list[str]], list[tuple[float, float, int]]]:
    """Takes up to n samples spaced 1 + 1/n s apart, stopping at max_seconds. Returns the
    clock-<phase>-samples.csv rows and the usable (send, recv, Date second) tuples."""
    sleep = sleep or time.sleep
    monotonic = monotonic or time.monotonic
    rows: list[list[str]] = []
    usable: list[tuple[float, float, int]] = []
    spacing = 1.0 + 1.0 / n
    t_end = monotonic() + max_seconds
    for i in range(1, n + 1):
        if monotonic() >= t_end:
            break
        started = monotonic()
        try:
            send, recv, status, header = fetch()
        except Exception as exc:  # network failure: recorded, never fatal for the sample set
            rows.append([str(i), "", "", "", "", "", "", "", "", type(exc).__name__ + ": " + str(exc)[:200]])
        else:
            def utc(t: float) -> str:
                return fmt_utc(datetime.fromtimestamp(t, tz=timezone.utc), millis=True)
            base = [str(i), utc(send), utc(recv), f"{(recv - send) * 1000:.3f}", str(status), header]
            try:
                d = parse_date_header(header)
                lo, hi = clock_sample_bounds(send, recv, d)
            except (ValueError, TypeError) as exc:
                rows.append(base + ["", "", "", "bad Date header: " + str(exc)[:200]])
            else:
                rows.append(base + [fmt_utc(datetime.fromtimestamp(d, tz=timezone.utc)), f"{lo * 1000:.3f}", f"{hi * 1000:.3f}", ""])
                usable.append((send, recv, d))
        if i < n:
            sleep(max(0.0, spacing - (monotonic() - started)))
    return rows, usable


def clock_record(phase: str, url: str, n: int, usable: Sequence[tuple[float, float, int]]) -> list[str]:
    est = estimate_clock_offset(usable)

    def utc(t: float) -> str:
        return fmt_utc(datetime.fromtimestamp(t, tz=timezone.utc), millis=True)

    first = min((s for s, _, _ in usable), default=None)
    last = max((r for _, r, _ in usable), default=None)
    mid = (first + last) / 2 if usable else None
    return [
        phase, url, est["status"], est["method"], str(n), str(est["samples_used"]),
        utc(first) if first is not None else "", utc(last) if last is not None else "",
        utc(mid) if mid is not None else "",
        fmt_num(est["offset_ms"]), fmt_num(est["uncertainty_ms"]), fmt_num(est["lower_ms"]), fmt_num(est["upper_ms"]),
    ]


def cmd_clock(a: argparse.Namespace) -> int:
    url, host = clock_url(a.url, a.region)
    if not _PHASE_RE.match(a.phase):
        raise SystemExit("--phase must be lower-case letters, digits and hyphens (start or end)")
    if not 3 <= a.samples <= 30:
        raise SystemExit("--samples must be 3..30")
    if not 10 <= a.max_seconds <= 120:
        raise SystemExit("--max-seconds must be 10..120")
    summary_path = os.path.join(a.out_dir, f"clock-{a.phase}.csv")
    samples_path = os.path.join(a.out_dir, f"clock-{a.phase}-samples.csv")
    if a.dry_run:
        print(f"DRY RUN: would send {a.samples} unauthenticated HTTPS GET / requests to {url} "
              f"(no credentials, no body), {1 + 1 / a.samples:.3f} s apart, at most {a.max_seconds} s, read the "
              f"Date header, and write {summary_path} and {samples_path}")
        return 0
    for p in (summary_path, samples_path):
        if os.path.exists(p):
            raise SystemExit(f"refused: {p} exists (raw results are never overwritten)")
    os.makedirs(a.out_dir, exist_ok=True)
    fetch = open_date_probe(host, a.timeout)
    rows, usable = sample_clock(fetch, a.samples, a.max_seconds)
    write_new_csv(samples_path, CLOCK_SAMPLES_HEADER, rows)
    record = clock_record(a.phase, url, len(rows), usable)
    write_new_csv(summary_path, CLOCK_HEADER, [record])
    rec = dict(zip(CLOCK_HEADER, record))
    print(f"clock {a.phase}: offset_ms={rec['offset_ms'] or 'n/a'} (AWS minus workstation) "
          f"uncertainty_ms={rec['uncertainty_ms'] or 'n/a'} status={rec['status']} "
          f"samples {rec['samples_used']}/{rec['samples']} -> {summary_path}")
    return 0 if rec["status"] != "failed" else 1


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)

    k = sub.add_parser("clock", help="workstation-to-AWS clock offset from the HTTP Date header")
    k.add_argument("--phase", required=True, help="start or end (the file name is clock-<phase>.csv)")
    k.add_argument("--region", default=os.environ.get("AWS_REGION", ""))
    k.add_argument("--url", help="default https://monitoring.<region>.amazonaws.com/")
    k.add_argument("--samples", type=int, default=10)
    k.add_argument("--max-seconds", type=int, default=60)
    k.add_argument("--timeout", type=float, default=5.0)
    k.add_argument("--out-dir", required=True)
    k.add_argument("--dry-run", action="store_true")
    k.set_defaults(func=cmd_clock)

    m = sub.add_parser("metrics", help="CloudWatch metrics for a UTC range to CSV")
    m.add_argument("--region", required=True)
    m.add_argument("--cluster", required=True)
    m.add_argument("--service", default="evidence-graph-api")
    m.add_argument("--load-balancer", help="ALB ARN suffix app/<name>/<id>")
    m.add_argument("--load-balancer-name")
    m.add_argument("--target-group", help="target group ARN suffix targetgroup/<name>/<id>")
    m.add_argument("--target-group-name")
    m.add_argument("--start", required=True)
    m.add_argument("--end", required=True)
    m.add_argument("--period", type=int, default=60)
    m.add_argument("--out-dir", required=True)
    m.add_argument("--from-response", help="convert a saved get-metric-data response instead of calling AWS")
    m.add_argument("--dry-run", action="store_true")
    m.set_defaults(func=cmd_metrics)

    q = sub.add_parser("poll", help="poll ECS tasks and ALB target health")
    q.add_argument("--region", required=True)
    q.add_argument("--cluster", required=True)
    q.add_argument("--service", default="evidence-graph-api")
    q.add_argument("--target-group-name", required=True)
    q.add_argument("--interval", type=int, default=5)
    q.add_argument("--duration-minutes", type=int, default=20)
    q.add_argument("--out-dir", required=True)
    q.add_argument("--dry-run", action="store_true")
    q.set_defaults(func=cmd_poll)

    e = sub.add_parser("emr", help="EMR cluster and step timelines of one pipeline run")
    e.add_argument("--region", required=True)
    e.add_argument("--cluster-id", required=True)
    e.add_argument("--out-dir", required=True)
    e.add_argument("--dry-run", action="store_true")
    e.set_defaults(func=cmd_emr)

    a = p.parse_args(argv)
    return a.func(a)


if __name__ == "__main__":
    sys.exit(main())
