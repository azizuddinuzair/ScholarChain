#!/usr/bin/env python3
"""Group 5 (Phase 16): performance and cost tables from frozen raw files (owner: experiment-engineer).

Commands (each writes one new CSV; existing files are refused):
  recovery  failure recovery seen by the client: errors and gaps around the human stop time in the
            frozen requests.csv, and the 60 s CloudWatch running-task and healthy-target series
  neptune   Neptune bulk-load records (load-record.txt): status, records, seconds per element
  latency   window-2 smoke results.tsv files: latency of each recorded API call
  llm-cost  LLM spend ledgers (llm-spend-ledger-v3): calls, tokens and USD per ledger
  emr       EMR timelines from run-record.txt files (one row per half: provisioning, step, lifetime)

EMR rows here are a cross-check; the Phase 15 derivation experiments/tools/summarize.py emr is the
primary EMR table. AWS costs are not measured by any tool (no billing access in Phase 16); they are
transcribed with their sources in evaluation/raw/group-5/cost-sources.json.
"""

from __future__ import annotations

import argparse
import csv
import json
import os
import sys
from datetime import datetime, timezone

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import common  # noqa: E402


def ts(text):
    text = text.strip()
    if text.endswith("Z"):
        text = text[:-1] + "+00:00"
    return datetime.fromisoformat(text).astimezone(timezone.utc)


def kv(path):
    out = {}
    with open(path, encoding="utf-8") as f:
        for line in f:
            if "=" in line:
                k, v = line.rstrip("\n").split("=", 1)
                out[k] = v
    return out


def cmd_recovery(a):
    stop = ts(open(a.stop_utc, encoding="utf-8").read())
    with open(a.requests, encoding="utf-8") as f:
        reqs = sorted(csv.DictReader(f), key=lambda r: r["start_utc"])
    rows = []
    before = [r for r in reqs if ts(r["start_utc"]) < stop]
    after = [r for r in reqs if ts(r["start_utc"]) >= stop]

    def ok(r):
        return r["http_status"].startswith("2")

    errors = [r for r in after if r["http_status"] == "000" or r["http_status"].startswith("5")]
    non2xx = [r for r in after if not ok(r)]
    last_bad = max((ts(r["start_utc"]) for r in non2xx), default=None)
    first_ok_after_bad = next((r for r in after if ok(r) and last_bad and ts(r["start_utc"]) > last_bad), None)
    gaps = [(ts(b["start_utc"]) - ts(x["start_utc"])).total_seconds() for x, b in zip(reqs, reqs[1:])]
    lat_after = sorted(float(r["latency_ms"]) for r in after[:20] if ok(r))
    rows += [
        ["stop_utc (human, workstation clock)", stop.strftime("%Y-%m-%dT%H:%M:%SZ"), a.stop_utc],
        ["requests total", len(reqs), a.requests],
        ["requests before stop / after stop", f"{len(before)}/{len(after)}", a.requests],
        ["errors after stop (5xx or no response)", len(errors), a.requests],
        ["non-2xx after stop", len(non2xx), a.requests],
        ["status counts after stop", ";".join(f"{s}={n}" for s, n in sorted(_count(r["http_status"] for r in after).items())), a.requests],
        ["seconds from stop to last non-2xx", f"{(last_bad - stop).total_seconds():.3f}" if last_bad else "", a.requests],
        ["seconds from stop to first 2xx after the last non-2xx", f"{(ts(first_ok_after_bad['start_utc']) - stop).total_seconds():.3f}" if first_ok_after_bad else "", a.requests],
        ["largest gap between request starts (s)", f"{max(gaps):.3f}" if gaps else "", a.requests],
        ["max latency of requests after stop (ms)", f"{max(float(r['latency_ms']) for r in after):.3f}" if after else "", a.requests],
    ]
    if a.metrics:
        with open(a.metrics, encoding="utf-8") as f:
            m = list(csv.DictReader(f))
        for mid in ("running", "desired", "healthy", "target5xx"):
            series = [(r["timestamp_utc"], r["value"]) for r in m if r["metric_id"] == mid]
            window = [f"{t[11:16]}={float(v):g}" for t, v in series
                      if -180 <= (ts(t) - stop).total_seconds() <= 300]
            rows.append([f"CloudWatch {mid} (60 s periods, minute start, AWS clock) around the stop", " ".join(window), a.metrics])
    common.write_csv(a.out, ["metric", "value", "source"], rows)
    print(f"wrote {a.out}")


def _count(xs):
    out = {}
    for x in xs:
        out[x] = out.get(x, 0) + 1
    return out


def cmd_neptune(a):
    rows = []
    for path in sorted(a.records):
        r = kv(path)
        for el in ("nodes", "edges"):
            rows.append([
                os.path.basename(path), r.get("started_utc"), r.get("loader_options", "").replace(",", ";"),
                common.repo_relative(r.get("run_dir", ""), os.getcwd()), el, r.get(f"{el}_status"), r.get(f"{el}_total_records"),
                r.get(f"{el}_duplicates"), r.get(f"{el}_parsing_errors"), r.get(f"{el}_insert_errors"),
                r.get(f"{el}_seconds"), r.get("task_exit_code", ""),
            ])
    common.write_csv(a.out, ["record", "started_utc", "loader_options", "load_files", "element", "status",
                             "total_records", "duplicates", "parsing_errors", "insert_errors", "seconds",
                             "task_exit_code"], rows)
    print(f"wrote {a.out}")


def cmd_latency(a):
    rows = []
    for spec in a.results:
        label, path = spec.split("=", 1)
        with open(path, encoding="utf-8") as f:
            for r in csv.DictReader(f, delimiter="\t"):
                if r["latency_ms"] in ("", "0") and r["status"] in ("-", "none"):
                    continue
                rows.append([label, r["check"], r["method"], r["path"].split("?")[0], r["status"], r["latency_ms"],
                             r["result"], path])
    common.write_csv(a.out, ["run", "check", "method", "path", "status", "latency_ms", "result", "source"], rows)
    print(f"wrote {a.out}")


def cmd_llm_cost(a):
    rows = []
    for spec in a.ledgers:
        label, path = spec.split("=", 1)
        calls = tin = tout = 0
        cost = 0.0
        status = {}
        with open(path, encoding="utf-8") as f:
            for line in f:
                r = json.loads(line)
                if r.get("operation") != "MESSAGES":
                    continue
                calls += 1
                tin += int(r.get("inputTokens") or 0)
                tout += int(r.get("outputTokens") or 0)
                cost += float(r.get("costUsd") or 0)
                status[r.get("status")] = status.get(r.get("status"), 0) + 1
        rows.append([label, calls, tin, tout, f"{cost:.7f}", ";".join(f"{k}={v}" for k, v in sorted(status.items())), path])
    common.write_csv(a.out, ["ledger", "messages_calls", "input_tokens", "output_tokens", "cost_usd", "statuses", "source"], rows)
    print(f"wrote {a.out}")


def cmd_emr(a):
    rows = []
    for path in sorted(a.records):
        r = kv(path)
        label = r.get("label")
        for half in ("hadoop", "spark"):
            if f"{half}_cluster_timeline" not in r:
                if half in r.get("halves", ""):
                    rows.append([label, r.get("commit", "")[:12], r.get("works"), half, "NOT_STARTED", "", "", "", "",
                                 "", "record has no cluster timeline", path])
                continue
            created, ready, ended = (ts(x) for x in r[f"{half}_cluster_timeline"].split())
            steps = []
            for s in r.get(f"{half}_steps", "").split(";"):
                if not s:
                    continue
                name, state, rest = s.split(":", 2)
                start, end = rest[:32], rest[33:]
                steps.append((name, state, (ts(end) - ts(start)).total_seconds()))
            main = [s for s in steps if not s[0].startswith("02-collect")]
            for name, state, secs in main:
                rows.append([label, r.get("commit", "")[:12], r.get("works"), half, r.get(f"{half}_result"),
                             f"{(ready - created).total_seconds():.1f}", name, state, f"{secs:.1f}",
                             f"{(ended - created).total_seconds():.1f}", r.get(f"{half}_shape", ""), path])
    common.write_csv(a.out, ["label", "commit", "works", "half", "half_result", "provisioning_s", "step", "step_state",
                             "step_s", "cluster_lifetime_s", "shape", "source"], rows)
    print(f"wrote {a.out}")


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    r = sub.add_parser("recovery")
    r.add_argument("--requests", required=True)
    r.add_argument("--stop-utc", required=True)
    r.add_argument("--metrics")
    r.add_argument("--out", required=True)
    n = sub.add_parser("neptune")
    n.add_argument("--records", nargs="+", required=True)
    n.add_argument("--out", required=True)
    l = sub.add_parser("latency")
    l.add_argument("--results", nargs="+", required=True, help="<label>=<results.tsv>")
    l.add_argument("--out", required=True)
    c = sub.add_parser("llm-cost")
    c.add_argument("--ledgers", nargs="+", required=True, help="<label>=<llm-spend-ledger.jsonl>")
    c.add_argument("--out", required=True)
    e = sub.add_parser("emr")
    e.add_argument("--records", nargs="+", required=True)
    e.add_argument("--out", required=True)
    a = ap.parse_args(argv)
    {"recovery": cmd_recovery, "neptune": cmd_neptune, "latency": cmd_latency, "llm-cost": cmd_llm_cost,
     "emr": cmd_emr}[a.cmd](a)


if __name__ == "__main__":
    main()
