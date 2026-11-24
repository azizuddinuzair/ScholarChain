#!/usr/bin/env python3
"""Phase 15 summarizers: derive tables from frozen raw results (no AWS call, no network).

Owner: experiment-engineer. Standard library only. Each subcommand writes one new CSV (refusing to
overwrite) and prints it.

  load      latency p50/p95/p99 and error rates per ramp step, from requests.csv (+ steps.csv);
            durations on one clock (workstation), so no clock correction applies
  scaling   scale-out time (load start -> N running) and scale-in time (load stop -> M running),
            from a running-task series (collect.py metrics.csv or poll service.csv) + phase-markers.csv
            (+ --clock <run dir>/clock: with metrics, the markers are moved onto the AWS clock)
  recovery  task replacement times after a human-stopped task, from poll tasks.csv/service.csv
            (+ requests.csv for client-visible errors; + --clock for the ECS startedAt comparison)
  emr       EMR (and local) pipeline timings per dataset size, from run-record.txt, emr-hadoop/ and
            emr-spark/ (emr-cluster.json, emr-steps.json) and local timing CSVs; only completed runs
            of one commit, the others listed in <out>-excluded.csv; offsets in <out>-clock.csv

Definitions (also in experiments/README.md):
  percentiles  nearest rank: the ceil(q/100 * n)-th smallest latency (1-based)
  error        HTTP 5xx, or no HTTP response at all (status 000: timeout, connection failure)
  error_rate   errors / requests; 429 (rate limited) and other 4xx are counted separately, not as errors
  non_2xx_rate (requests - 2xx) / requests
  clock offset AWS time minus workstation time (collect.py clock); applied = mean of the start and end
               samples; uncertainty = largest sample uncertainty + half the start-to-end drift
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
from collections import OrderedDict
from datetime import datetime, timedelta, timezone
from typing import Any, Iterable, Sequence

if __package__ in (None, ""):
    sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from tools.common import (  # noqa: E402
    CLOCK_REPORT_HEADER,
    ClockOffsets,
    fmt_num,
    fmt_utc,
    parse_utc,
    parse_utc_strict_z,
    percentile_nearest_rank,
    read_csv,
    seconds_between,
    write_new_csv,
)

# --------------------------------------------------------------------------------------------------
# load
# --------------------------------------------------------------------------------------------------

LOAD_HEADER = [
    "step", "concurrency", "step_seconds", "requests", "throughput_rps", "ok_2xx", "rate_limited_429",
    "other_4xx", "server_5xx", "no_response", "error_rate", "non_2xx_rate",
    "p50_ms", "p95_ms", "p99_ms", "p50_2xx_ms", "p95_2xx_ms", "p99_2xx_ms",
]


def classify(status: str) -> str:
    if status == "000" or not status.isdigit():
        return "no_response"
    code = int(status)
    if 200 <= code < 300:
        return "ok_2xx"
    if code == 429:
        return "rate_limited_429"
    if 500 <= code < 600:
        return "server_5xx"
    if 400 <= code < 500:
        return "other_4xx"
    return "other"


def _step_stats(rows: Sequence[dict[str, str]], seconds: float | None) -> dict[str, Any]:
    counts = {"ok_2xx": 0, "rate_limited_429": 0, "other_4xx": 0, "server_5xx": 0, "no_response": 0, "other": 0}
    lat_all: list[float] = []
    lat_ok: list[float] = []
    for r in rows:
        kind = classify(r["http_status"].strip())
        counts[kind] += 1
        if r.get("latency_ms", "").strip():
            v = float(r["latency_ms"])
            lat_all.append(v)
            if kind == "ok_2xx":
                lat_ok.append(v)
    n = len(rows)
    errors = counts["server_5xx"] + counts["no_response"]
    return {
        "requests": n,
        "throughput_rps": (n / seconds) if seconds else None,
        **counts,
        "error_rate": (errors / n) if n else None,
        "non_2xx_rate": ((n - counts["ok_2xx"]) / n) if n else None,
        "p50_ms": percentile_nearest_rank(lat_all, 50),
        "p95_ms": percentile_nearest_rank(lat_all, 95),
        "p99_ms": percentile_nearest_rank(lat_all, 99),
        "p50_2xx_ms": percentile_nearest_rank(lat_ok, 50),
        "p95_2xx_ms": percentile_nearest_rank(lat_ok, 95),
        "p99_2xx_ms": percentile_nearest_rank(lat_ok, 99),
    }


def summarize_load(requests: Sequence[dict[str, str]], steps: Sequence[dict[str, str]] | None) -> list[list[str]]:
    """One row per step (in step order) and a final 'all' row."""
    step_seconds: dict[str, float] = {}
    step_conc: dict[str, str] = {}
    for s in steps or []:
        step_seconds[s["step"]] = seconds_between(parse_utc(s["start_utc"]), parse_utc(s["end_utc"]))
        step_conc[s["step"]] = s["concurrency"]
    groups: "OrderedDict[str, list[dict[str, str]]]" = OrderedDict()
    for r in sorted(requests, key=lambda r: (int(r["step"]), r["start_utc"])):
        parse_utc(r["start_utc"])  # every start time must be a zoned (UTC) timestamp
        groups.setdefault(r["step"], []).append(r)
    for s in step_seconds:
        groups.setdefault(s, [])
    out = []
    for step in sorted(groups, key=int):
        rows = groups[step]
        conc = step_conc.get(step) or (rows[0]["concurrency"] if rows else "")
        out.append(_format_load_row(step, conc, step_seconds.get(step), _step_stats(rows, step_seconds.get(step))))
    total_seconds = sum(step_seconds.values()) if step_seconds else None
    out.append(_format_load_row("all", "", total_seconds, _step_stats(list(requests), total_seconds)))
    return out


def _format_load_row(step: str, conc: str, seconds: float | None, st: dict[str, Any]) -> list[str]:
    return [
        step, conc, fmt_num(seconds, 0), str(st["requests"]), fmt_num(st["throughput_rps"], 3),
        str(st["ok_2xx"]), str(st["rate_limited_429"]), str(st["other_4xx"]), str(st["server_5xx"]),
        str(st["no_response"]), fmt_num(st["error_rate"], 4), fmt_num(st["non_2xx_rate"], 4),
        fmt_num(st["p50_ms"]), fmt_num(st["p95_ms"]), fmt_num(st["p99_ms"]),
        fmt_num(st["p50_2xx_ms"]), fmt_num(st["p95_2xx_ms"]), fmt_num(st["p99_2xx_ms"]),
    ]


# --------------------------------------------------------------------------------------------------
# scaling
# --------------------------------------------------------------------------------------------------

SCALING_HEADER = [
    "source", "load_start_utc", "load_stop_utc", "scale_out_target", "scale_out_reached_utc",
    "scale_out_seconds", "max_running", "scale_in_target", "scale_in_reached_utc", "scale_in_seconds",
    "scale_in_from", "clock_basis", *CLOCK_REPORT_HEADER,
]


def running_series_from_metrics(rows: Iterable[dict[str, str]]) -> list[tuple[datetime, float]]:
    return sorted(
        (parse_utc(r["timestamp_utc"]), float(r["value"])) for r in rows if r["metric_id"] == "running"
    )


def running_series_from_poll(rows: Iterable[dict[str, str]]) -> list[tuple[datetime, float]]:
    return sorted((parse_utc(r["poll_utc"]), float(r["running"])) for r in rows if r["running"].strip())


def markers(rows: Iterable[dict[str, str]]) -> dict[str, datetime]:
    return {r["event"]: parse_utc(r["utc"]) for r in rows}


def summarize_scaling(
    series: Sequence[tuple[datetime, float]], load_start: datetime, load_stop: datetime,
    out_target: float, in_target: float,
) -> dict[str, Any]:
    """scale-out: the first sample at or after load_start with running >= out_target;
    scale-in: the first sample at or after max(load_stop, peak sample) with running <= in_target,
    where the peak sample is the scale-out sample when the target was reached, else the first sample
    at the observed maximum (scale_in_from says which). Scale-in is measured whenever the running
    count rose above in_target after load_start, so a scale-out that stops short of the target (for
    example 1 -> 3 -> 1) still reports its scale-in time.
    With CloudWatch 1-minute averages a sample is the period's start time, so the resolution is the
    period (an average of exactly N over a minute means N for the whole minute)."""
    out_ts = next((t for t, v in series if t >= load_start and v >= out_target), None)
    during = [(t, v) for t, v in series if t >= load_start]
    max_running = max((v for _, v in during), default=None)
    if out_ts is not None:
        peak_ts, scale_in_from = out_ts, "target"
    elif max_running is not None and max_running > in_target:
        peak_ts = next(t for t, v in during if v == max_running)
        scale_in_from = "observed_max"
    else:
        peak_ts, scale_in_from = None, ""
    in_ts = None
    if peak_ts is not None:
        in_from = max(load_stop, peak_ts)
        in_ts = next((t for t, v in series if t >= in_from and v <= in_target), None)
    return {
        "scale_out_reached": out_ts,
        "scale_out_seconds": seconds_between(load_start, out_ts) if out_ts else None,
        "max_running": max_running,
        "scale_in_reached": in_ts,
        "scale_in_seconds": seconds_between(load_stop, in_ts) if in_ts else None,
        "scale_in_from": scale_in_from,
    }


def shift(t: datetime, offset_ms: float | None) -> datetime:
    """Moves a workstation timestamp onto the AWS clock (offset = AWS minus workstation)."""
    return t + timedelta(milliseconds=offset_ms) if offset_ms is not None else t


# --------------------------------------------------------------------------------------------------
# recovery
# --------------------------------------------------------------------------------------------------

RECOVERY_HEADER = [
    "stop_utc", "stopped_task_ids", "new_task_id", "new_task_first_seen_utc", "new_task_running_poll_utc",
    "seconds_to_running_poll", "new_task_ecs_started_at_utc", "seconds_to_ecs_started_at",
    "new_task_healthy_poll_utc", "seconds_to_healthy_target", "service_recovered_poll_utc",
    "seconds_to_service_recovered", "requests_in_window", "errors_in_window", "first_error_utc", "last_error_utc",
    "seconds_to_ecs_started_at_uncorrected", "clock_note", *CLOCK_REPORT_HEADER,
]

RECOVERY_CLOCK_NOTE = (
    "stop, poll and request times are workstation clock (same clock, no correction); "
    "seconds_to_ecs_started_at compares ECS startedAt (AWS clock) with the stop time moved onto the AWS clock "
    "by clock_offset_applied_ms"
)
RECOVERY_CLOCK_NOTE_UNMEASURED = (
    "stop, poll and request times are workstation clock; seconds_to_ecs_started_at MIXES ECS startedAt "
    "(AWS clock) with the workstation stop time, and the offset was not measured, so it is uncorrected"
)


def summarize_recovery(
    tasks: Sequence[dict[str, str]], service: Sequence[dict[str, str]], stop: datetime,
    requests: Sequence[dict[str, str]] | None = None, grace_s: float = 60.0,
    clock_offset_ms: float | None = None,
) -> dict[str, Any]:
    """Pre-stop tasks are the RUNNING tasks of the last poll at or before stop. The new task is the
    first task ID first seen after stop that was not a pre-stop task. Times are measured from stop.
    The client-visible window runs from stop to the healthy-target time + grace_s (or, if no healthy
    target is seen, to the last request).
    stop, polls and requests are on the workstation clock; ECS startedAt is on the AWS clock, so
    started_at_seconds measures it from stop + clock_offset_ms (AWS minus workstation) when given,
    and started_at_seconds_uncorrected from the raw stop time."""
    polls: "OrderedDict[datetime, list[dict[str, str]]]" = OrderedDict()
    for r in sorted(tasks, key=lambda r: parse_utc(r["poll_utc"])):
        polls.setdefault(parse_utc(r["poll_utc"]), []).append(r)
    before = [t for t in polls if t <= stop]
    pre = {r["task_id"] for r in polls[before[-1]] if r["last_status"] == "RUNNING"} if before else set()
    new_id = None
    first_seen = running_poll = healthy_poll = None
    started_at = None
    for t, rows in polls.items():
        if t <= stop:
            continue
        for r in rows:
            if new_id is None and r["task_id"] not in pre:
                new_id, first_seen = r["task_id"], t
            if r["task_id"] == new_id:
                if running_poll is None and r["last_status"] == "RUNNING":
                    running_poll = t
                if started_at is None and r.get("started_at_utc", "").strip():
                    started_at = parse_utc(r["started_at_utc"])
                if healthy_poll is None and r["target_state"] == "healthy":
                    healthy_poll = t
    recovered = None
    for r in sorted(service, key=lambda r: parse_utc(r["poll_utc"])):
        t = parse_utc(r["poll_utc"])
        if t > stop and (healthy_poll is None or t >= healthy_poll) and new_id is not None:
            if int(r["running"]) >= int(r["desired"]) and int(r["targets_healthy"]) >= int(r["desired"]):
                recovered = t
                break
    result: dict[str, Any] = {
        "stopped_task_ids": sorted(pre), "new_task_id": new_id, "first_seen": first_seen,
        "running_poll": running_poll, "started_at": started_at, "healthy_poll": healthy_poll,
        "recovered": recovered,
        "started_at_seconds": seconds_between(shift(stop, clock_offset_ms), started_at) if started_at else None,
        "started_at_seconds_uncorrected": seconds_between(stop, started_at) if started_at else None,
        "req_n": None, "err_n": None, "first_err": None, "last_err": None,
    }
    if requests is not None:
        if healthy_poll is not None:
            end = healthy_poll + timedelta(seconds=grace_s)
        else:
            end = max((parse_utc(r["start_utc"]) for r in requests), default=stop)
        window = [r for r in requests if stop <= parse_utc(r["start_utc"]) <= end]
        errs = sorted(parse_utc(r["start_utc"]) for r in window if classify(r["http_status"]) in ("server_5xx", "no_response"))
        result.update(req_n=len(window), err_n=len(errs), first_err=errs[0] if errs else None,
                      last_err=errs[-1] if errs else None)
    return result


def _secs(stop: datetime, t: datetime | None) -> str:
    return fmt_num(seconds_between(stop, t), 3) if t else ""


def _ts(t: datetime | None) -> str:
    return fmt_utc(t, millis=True) if t else ""


# --------------------------------------------------------------------------------------------------
# emr
# --------------------------------------------------------------------------------------------------

TIMINGS_HEADER = [
    "size_works", "platform", "run_label", "stage", "state", "start_utc", "end_utc", "seconds", "source", "clock_basis",
]
EXCLUDED_HEADER = ["record", "label", "commit", "works", "reason"]
CLOCK_TABLE_HEADER = ["clock_dir", *CLOCK_REPORT_HEADER]
HALVES = ("hadoop", "spark")

# Every timings row starts and ends on ONE clock, so no row mixes clocks: "workstation" rows are the
# script's own start and end times (scripts/run-bounded-pipeline.sh sc_utc) and the local runs;
# "aws" rows come from the EMR cluster and step timelines.
WS, AWS = "workstation", "aws"


def parse_run_record(text: str) -> dict[str, str]:
    out = {}
    for line in text.splitlines():
        if "=" in line and not line.startswith("#"):
            k, v = line.split("=", 1)
            out[k.strip()] = v.strip()
    return out


def _ts_any(value: Any) -> datetime | None:
    if value in (None, ""):
        return None
    if isinstance(value, (int, float)):  # AWS CLI with cli_timestamp_format=none: epoch seconds
        return datetime.fromtimestamp(float(value), tz=timezone.utc)
    return parse_utc(str(value))


_NO_START = datetime.max.replace(tzinfo=timezone.utc)


def _step_sort_key(step: dict[str, Any]) -> tuple[datetime, str]:
    """Steps by start time (ISO text or epoch number, normalized); steps that never started (for
    example cancelled after a failure) sort last, by name."""
    t = _ts_any(step.get("Status", {}).get("Timeline", {}).get("StartDateTime"))
    return (t or _NO_START, step.get("Name", ""))


def _timing_adder(rows: list[list[str]], size: str, label: str) -> Any:
    def add(stage: str, state: str, s: Any, e: Any, source: str, basis: str) -> None:
        ds = _ts_any(s)
        de = _ts_any(e)
        rows.append([size, "emr", label, stage, state, fmt_utc(ds) if ds else "", fmt_utc(de) if de else "",
                     fmt_num(seconds_between(ds, de), 0) if ds and de else "", source, basis])
    return add


def _cluster_and_step_rows(add: Any, prefix: str, cluster: dict[str, Any] | None, steps: dict[str, Any] | None,
                           cluster_src: str, steps_src: str) -> None:
    if cluster:
        c = cluster.get("Cluster", cluster)
        tl = c.get("Status", {}).get("Timeline", {})
        state = c.get("Status", {}).get("State", "")
        add(prefix + "cluster_provisioning", state, tl.get("CreationDateTime"), tl.get("ReadyDateTime"), cluster_src, AWS)
        add(prefix + "cluster_lifetime", state, tl.get("CreationDateTime"), tl.get("EndDateTime"), cluster_src, AWS)
    if steps:
        for s in sorted(steps.get("Steps", []), key=_step_sort_key):
            st = s.get("Status", {})
            tl = st.get("Timeline", {})
            add(prefix + "step:" + s.get("Name", ""), st.get("State", ""), tl.get("StartDateTime"), tl.get("EndDateTime"),
                steps_src, AWS)


def emr_timing_rows(record: dict[str, str], cluster: dict[str, Any] | None, steps: dict[str, Any] | None,
                    record_path: str) -> list[list[str]]:
    """A single-cluster run record (before the Phase 14 R1 split): one cluster, keys without a half prefix."""
    rows: list[list[str]] = []
    add = _timing_adder(rows, record.get("works", ""), record.get("label", ""))
    add("script_wall_clock", record.get("final_cluster_state", ""), record.get("start_utc"), record.get("end_utc"),
        record_path, WS)
    _cluster_and_step_rows(add, "", cluster, steps, "emr-cluster.json", "emr-steps.json")
    return rows


def record_halves(record: dict[str, str]) -> list[str]:
    return [h for h in record.get("halves", "").split() if h in HALVES]


def run_overall_state(record: dict[str, str]) -> str:
    halves = record_halves(record)
    if not halves:
        return record.get("final_cluster_state", "")
    results = [record.get(f"{h}_result", "MISSING") for h in halves]
    return "COMPLETED" if all(r == "COMPLETED" for r in results) else "FAILED(" + ";".join(
        f"{h}:{r}" for h, r in zip(halves, results)) + ")"


def split_run_rows(record: dict[str, str], clusters: dict[str, dict[str, Any] | None],
                   steps: dict[str, dict[str, Any] | None], record_path: str) -> list[list[str]]:
    """A two-cluster run record (scripts/run-bounded-pipeline.sh after Phase 14 R1): halves=, then
    hadoop_* and spark_* keys. clusters/steps map a half to its collect.py emr output."""
    rows: list[list[str]] = []
    add = _timing_adder(rows, record.get("works", ""), record.get("label", ""))
    add("script_wall_clock", run_overall_state(record), record.get("start_utc"), record.get("end_utc"), record_path, WS)
    for h in record_halves(record):
        add(f"{h}:half_wall_clock", record.get(f"{h}_final_cluster_state", ""), record.get(f"{h}_start_utc"),
            record.get(f"{h}_end_utc"), record_path, WS)
        _cluster_and_step_rows(add, f"{h}:", clusters.get(h), steps.get(h),
                               f"emr-{h}/emr-cluster.json", f"emr-{h}/emr-steps.json")
    return rows


def run_exclusion(record: dict[str, str], commit: str | None) -> str:
    """Why a run record is left out of the timings table ('' = kept). Kept: a two-cluster record
    whose every half has <half>_result=COMPLETED and, when commit is given, whose commit matches.
    A failed, interrupted or timed-out run (exit 5 or 6 leaves no COMPLETED result) is excluded and
    listed with its reason, never dropped silently."""
    halves = record_halves(record)
    if not halves:
        return "no halves= key (not a two-cluster run record of scripts/run-bounded-pipeline.sh)"
    bad = [f"{h}_result={record.get(f'{h}_result', 'missing')}" for h in halves if record.get(f"{h}_result") != "COMPLETED"]
    if bad:
        return "not completed: " + ", ".join(bad)
    if commit and not record.get("commit", "").startswith(commit):
        return f"commit {record.get('commit', 'missing')} is not the selected commit {commit}"
    return ""


def local_timing_rows(rows: Iterable[dict[str, str]], path: str) -> list[list[str]]:
    out = []
    for r in rows:
        ds, de = parse_utc(r["start_utc"]), parse_utc(r["end_utc"])
        out.append([r["size_works"], "local", r.get("label", ""), r["stage"], "exit=" + r.get("exit_code", ""),
                    fmt_utc(ds), fmt_utc(de), fmt_num(seconds_between(ds, de), 0), path, WS])
    return out


# --------------------------------------------------------------------------------------------------
# CLI
# --------------------------------------------------------------------------------------------------


def _emit(path: str, header: list[str], rows: list[list[str]]) -> None:
    write_new_csv(path, header, rows)
    print(",".join(header))
    for r in rows:
        print(",".join(str(x) for x in r))
    print(f"-> {path}")


def cmd_load(a: argparse.Namespace) -> int:
    steps = read_csv(a.steps) if a.steps else None
    _emit(a.out, LOAD_HEADER, summarize_load(read_csv(a.requests), steps))
    return 0


def cmd_scaling(a: argparse.Namespace) -> int:
    if bool(a.metrics) == bool(a.poll):
        raise SystemExit("give exactly one of --metrics (collect.py metrics.csv) or --poll (collect.py service.csv)")
    series = running_series_from_metrics(read_csv(a.metrics)) if a.metrics else running_series_from_poll(read_csv(a.poll))
    mk = markers(read_csv(a.markers))
    clock = ClockOffsets.from_dir(a.clock) if a.clock else ClockOffsets.none()
    off = clock.applied_ms()
    if a.poll:
        # Markers and poll times are both workstation clock: the offset cancels, no correction.
        start, stop = mk["load_start"], mk["load_stop"]
        basis = "workstation (markers and poll; same clock, no correction)"
    elif off is not None:
        start, stop = shift(mk["load_start"], off), shift(mk["load_stop"], off)
        basis = "aws (CloudWatch times; workstation markers moved onto the AWS clock by clock_offset_applied_ms)"
    else:
        start, stop = mk["load_start"], mk["load_stop"]
        basis = "MIXED (CloudWatch AWS clock vs workstation markers; offset not measured, uncorrected)"
    res = summarize_scaling(series, start, stop, a.scale_out_target, a.scale_in_target)
    row = [
        "metrics:" + a.metrics if a.metrics else "poll:" + a.poll, fmt_utc(mk["load_start"], True),
        fmt_utc(mk["load_stop"], True), fmt_num(a.scale_out_target, 0), _ts(res["scale_out_reached"]),
        fmt_num(res["scale_out_seconds"]), fmt_num(res["max_running"], 2), fmt_num(a.scale_in_target, 0),
        _ts(res["scale_in_reached"]), fmt_num(res["scale_in_seconds"]), res["scale_in_from"], basis,
        *clock.report(),
    ]
    _emit(a.out, SCALING_HEADER, [row])
    return 0


def cmd_recovery(a: argparse.Namespace) -> int:
    stop = parse_utc_strict_z(a.stop_utc)
    reqs = read_csv(a.requests) if a.requests else None
    clock = ClockOffsets.from_dir(a.clock) if a.clock else ClockOffsets.none()
    off = clock.applied_ms()
    r = summarize_recovery(read_csv(a.tasks), read_csv(a.service), stop, reqs, a.grace_seconds, off)
    row = [
        fmt_utc(stop, True), ";".join(r["stopped_task_ids"]), r["new_task_id"] or "", _ts(r["first_seen"]),
        _ts(r["running_poll"]), _secs(stop, r["running_poll"]), _ts(r["started_at"]),
        fmt_num(r["started_at_seconds"]),
        _ts(r["healthy_poll"]), _secs(stop, r["healthy_poll"]), _ts(r["recovered"]), _secs(stop, r["recovered"]),
        "" if r["req_n"] is None else str(r["req_n"]), "" if r["err_n"] is None else str(r["err_n"]),
        _ts(r["first_err"]), _ts(r["last_err"]),
        fmt_num(r["started_at_seconds_uncorrected"]),
        RECOVERY_CLOCK_NOTE if off is not None else RECOVERY_CLOCK_NOTE_UNMEASURED,
        *clock.report(),
    ]
    _emit(a.out, RECOVERY_HEADER, [row])
    return 0


def _load_json(path: str) -> dict[str, Any] | None:
    if not os.path.isfile(path):
        return None
    with open(path, encoding="utf-8") as fh:
        return json.load(fh)


def discover(root: str | None, pattern_name: str, suffix: bool = False) -> list[str]:
    """Files directly under root/*/ named pattern_name (run records), or root/*.csv (suffix=True)."""
    if not root:
        return []
    if not os.path.isdir(root):
        raise SystemExit(f"{root} is not a directory")
    found = []
    for name in sorted(os.listdir(root)):
        p = os.path.join(root, name)
        if suffix and os.path.isfile(p) and name.endswith(pattern_name):
            found.append(p)
        elif not suffix and os.path.isfile(os.path.join(p, pattern_name)):
            found.append(os.path.join(p, pattern_name))
    return found


def _sidecar(out: str, suffix: str) -> str:
    stem, ext = os.path.splitext(out)
    return f"{stem}-{suffix}{ext or '.csv'}"


def cmd_emr(a: argparse.Namespace) -> int:
    """Writes the timings table plus two sidecars beside it: <out>-excluded.csv (every run record
    left out, with its reason) and <out>-clock.csv (the workstation-to-AWS offset of each clock
    directory given). No timings row mixes clocks; clock_basis names the clock of each row."""
    rows: list[list[str]] = []
    a.record = (a.record or []) + discover(a.pipeline_root, "run-record.txt")
    a.local = (a.local or []) + discover(a.local_root, ".csv", suffix=True)
    if a.commit is not None and not re.fullmatch(r"[0-9a-f]{7,40}", a.commit):
        raise SystemExit("--commit must be 7 to 40 lower-case hex characters")
    if not a.record and not a.local:
        raise SystemExit("no input: give --record and/or --local")
    if not a.out:
        run_dir = os.environ.get("SCHOLARCHAIN_EXPERIMENT_RUN_DIR", "")
        if not run_dir:
            raise SystemExit("--out is required (or SCHOLARCHAIN_EXPERIMENT_RUN_DIR)")
        os.makedirs(run_dir, exist_ok=True)
        a.out = os.path.join(run_dir, "timings.csv")
    excluded_path, clock_path = _sidecar(a.out, "excluded"), _sidecar(a.out, "clock")
    for p in (a.out, excluded_path, clock_path):
        if os.path.exists(p):
            raise SystemExit(f"refused: {p} exists (derived results are rebuilt into new files)")

    records = []
    for rec in a.record:
        with open(rec, encoding="utf-8") as fh:
            records.append((rec, parse_run_record(fh.read())))
    if a.commit is None:
        commits = sorted({r.get("commit", "") for _, r in records if not run_exclusion(r, None)})
        if len(commits) > 1:
            raise SystemExit("the completed EMR runs name different commits (" + ", ".join(commits)
                             + "); choose one with --commit (performance-v1 needs one commit)")
    excluded = []
    for rec, record in records:
        reason = run_exclusion(record, a.commit)
        if reason:
            excluded.append([rec, record.get("label", ""), record.get("commit", ""), record.get("works", ""), reason])
            print(f"excluded {rec}: {reason}", file=sys.stderr)
            continue
        d = os.path.dirname(rec)
        clusters = {h: _load_json(os.path.join(d, f"emr-{h}", "emr-cluster.json")) for h in HALVES}
        steps = {h: _load_json(os.path.join(d, f"emr-{h}", "emr-steps.json")) for h in HALVES}
        rows += split_run_rows(record, clusters, steps, rec)
    for loc in a.local:
        rows += local_timing_rows(read_csv(loc), loc)
    rows.sort(key=lambda r: (int(r[0]) if r[0].isdigit() else 0, r[1], r[2], r[5], r[3]))

    clock_dirs = list(a.clock or [])
    if a.clock_root:
        if os.path.isdir(a.clock_root):
            clock_dirs += [os.path.join(a.clock_root, n) for n in sorted(os.listdir(a.clock_root))
                           if os.path.isdir(os.path.join(a.clock_root, n))]
        else:
            print(f"clock root {a.clock_root} not found: no clock offset measured for the EMR runs", file=sys.stderr)
    clock_rows = [[c, *ClockOffsets.from_dir(c).report()] for c in clock_dirs]

    _emit(a.out, TIMINGS_HEADER, rows)
    _emit(excluded_path, EXCLUDED_HEADER, excluded)
    _emit(clock_path, CLOCK_TABLE_HEADER, clock_rows)
    return 0


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)

    s = sub.add_parser("load")
    s.add_argument("--requests", required=True)
    s.add_argument("--steps")
    s.add_argument("--out", required=True)
    s.set_defaults(func=cmd_load)

    s = sub.add_parser("scaling")
    s.add_argument("--metrics")
    s.add_argument("--poll")
    s.add_argument("--markers", required=True)
    s.add_argument("--scale-out-target", type=float, default=4)
    s.add_argument("--scale-in-target", type=float, default=1)
    s.add_argument("--clock", help="clock directory with clock-start.csv / clock-end.csv (<run dir>/clock)")
    s.add_argument("--out", required=True)
    s.set_defaults(func=cmd_scaling)

    s = sub.add_parser("recovery")
    s.add_argument("--tasks", required=True)
    s.add_argument("--service", required=True)
    s.add_argument("--stop-utc", required=True)
    s.add_argument("--requests")
    s.add_argument("--grace-seconds", type=float, default=60.0)
    s.add_argument("--clock", help="clock directory with clock-start.csv / clock-end.csv (<run dir>/clock)")
    s.add_argument("--out", required=True)
    s.set_defaults(func=cmd_recovery)

    s = sub.add_parser("emr")
    s.add_argument("--record", action="append", help="target/pipeline/<label>/run-record.txt (repeatable)")
    s.add_argument("--local", action="append", help="local timing CSV from experiments/bin/time-local.sh (repeatable)")
    s.add_argument("--pipeline-root", help="every <root>/*/run-record.txt (e.g. target/pipeline)")
    s.add_argument("--local-root", help="every <root>/*.csv local timing file")
    s.add_argument("--commit", help="keep only EMR runs of this commit (full SHA or a prefix of 7+ characters)")
    s.add_argument("--clock", action="append", help="clock directory of an EMR run (repeatable)")
    s.add_argument("--clock-root", help="every <root>/*/ clock directory (a missing root is reported, not fatal)")
    s.add_argument("--out", help="default $SCHOLARCHAIN_EXPERIMENT_RUN_DIR/timings.csv")
    s.set_defaults(func=cmd_emr)

    a = p.parse_args(argv)
    return a.func(a)


if __name__ == "__main__":
    sys.exit(main())
