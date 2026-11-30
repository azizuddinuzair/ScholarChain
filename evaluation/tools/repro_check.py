#!/usr/bin/env python3
"""Group 7 (Phase 16): reproducibility evidence (owner: experiment-engineer).

collect  extracts result lines (never whole logs) from deploy logs, sbt logs and evidence
         SUMMARY.txt files, with each source's SHA-256, and runs the Phase 16 reproduction
         comparisons; writes one raw JSON (written once)
derive   raw JSON + a pending-items list -> table (written once)

Comparisons (each passes only on exact equality):
  graph-checks   two collections of evaluation/tools/graph_correctness.py on the same load files:
                 nodes, edges, orphans, coauthorSupport, degreeAgreement and windows sections
  retrieval      two per-question graph retrieval CSVs (current code vs Phase 9): every metric column
  ledger-sum     sum of costUsd over named ledgers vs a quoted total
"""

from __future__ import annotations

import argparse
import csv
import json
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import common  # noqa: E402

REPO = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
PATTERNS = [
    re.compile(r"^\[deploy\] working tree: .*"),
    re.compile(r"^Apply complete! Resources: .*"),
    re.compile(r"^\[deploy\] RESULT: .*"),
    re.compile(r"^\[success\] Total time: .*"),
    re.compile(r"^\[error\] .*"),
    re.compile(r"^\[info\] Passed: Total .*"),
    re.compile(r"^\[info\] (verifyHadoopClasspath|verifyPlatformPin|markTestRun): .*"),
    re.compile(r"^(commit|created_utc|latest_plan_sha256|latest_plan_counts|smoke_results|experiment_runs|files|local_copy_files_verified)=.*"),
    re.compile(r"^RESULT: .*"),
]
GRAPH_SECTIONS = ("nodes", "edges", "orphans", "coauthorSupport", "degreeAgreement", "windows")
RETRIEVAL_COLUMNS = ("query_id", "metric_type", "k", "retrieved", "hits_at_k", "recall_at_k", "reciprocal_rank",
                     "exact_order", "value_accuracy", "target_hit", "abstained")


def extract(path):
    out = []
    with open(path, encoding="utf-8", errors="replace") as f:
        for i, line in enumerate(f, 1):
            line = line.rstrip("\n")
            if any(p.match(line) for p in PATTERNS):
                out.append({"line": i, "text": common.mask_account_ids(line)[:400]})
    return out


def cmd_collect(a):
    common.refuse_existing(a.out)
    logs = []
    for spec in a.logs or []:
        label, path = spec.split("=", 1)
        logs.append({"label": label, "source": common.repo_relative(path, REPO), "sha256": common.sha256_file(path),
                     "lines": extract(path)})
    comps = []
    if a.graph_checks:
        x, y = (common.read_json(p) for p in a.graph_checks)
        diff = [s for s in GRAPH_SECTIONS if x.get(s) != y.get(s)]
        comps.append({"name": "graph-checks", "inputs": a.graph_checks, "equal": not diff, "differingSections": diff})
    if a.retrieval:
        rows = []
        for p in a.retrieval:
            with open(p, encoding="utf-8") as f:
                rows.append([[r[c] for c in RETRIEVAL_COLUMNS] for r in csv.DictReader(f)])
        diff = [r1[0] for r1, r2 in zip(*rows) if r1 != r2] + (["row count"] if len(rows[0]) != len(rows[1]) else [])
        comps.append({"name": "retrieval", "inputs": a.retrieval, "equal": not diff, "differingQuestions": diff})
    if a.ledger_sum:
        total = 0.0
        for p in a.ledger_sum:
            with open(p, encoding="utf-8") as f:
                for line in f:
                    r = json.loads(line)
                    if r.get("operation") == "MESSAGES":
                        total += float(r.get("costUsd") or 0)
        comps.append({"name": "ledger-sum", "inputs": a.ledger_sum, "sum": round(total, 7),
                      "quoted": a.quoted_total, "quotedSource": a.quoted_source,
                      "equal": a.quoted_total is not None and abs(total - a.quoted_total) < 5e-8})
    common.write_json(a.out, {"schemaVersion": "phase16-repro-evidence-v1", "tool": "evaluation/tools/repro_check.py collect",
                              "collectedAt": common.utc_now(), "git": common.git_state(REPO),
                              "logs": logs, "comparisons": comps})
    print(f"wrote {a.out}")


def cmd_derive(a):
    raw = common.read_json(a.raw)
    rows = []
    for lg in raw["logs"]:
        keep = [x["text"] for x in lg["lines"] if x["text"].startswith(("[deploy] RESULT", "Apply complete", "[success]", "RESULT:", "latest_plan_sha256", "commit=", "[info] markTestRun"))]
        errors = [x["text"] for x in lg["lines"] if x["text"].startswith("[error]")]
        rows.append([lg["label"], "verified" if keep and not errors else "not shown", " | ".join(keep)[:600],
                     f"{lg['source']} (sha256 {lg['sha256'][:16]})"])
    for c in raw["comparisons"]:
        detail = {k: v for k, v in c.items() if k not in ("name", "inputs", "equal")}
        rows.append([f"reproduction: {c['name']}", "verified" if c["equal"] else "differs", json.dumps(detail),
                     "; ".join(c["inputs"])])
    for p in a.pending or []:
        item, why = p.split("=", 1)
        rows.append([item, "pending", why, ""])
    common.write_csv(a.out, ["item", "status", "evidence", "source"], rows)
    print(f"wrote {a.out}")


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    c = sub.add_parser("collect")
    c.add_argument("--logs", nargs="*", help="<label>=<log path>")
    c.add_argument("--graph-checks", nargs=2)
    c.add_argument("--retrieval", nargs=2)
    c.add_argument("--ledger-sum", nargs="*")
    c.add_argument("--quoted-total", type=float)
    c.add_argument("--quoted-source")
    c.add_argument("--out", required=True)
    d = sub.add_parser("derive")
    d.add_argument("--raw", required=True)
    d.add_argument("--pending", nargs="*", help="<item>=<reason>")
    d.add_argument("--out", required=True)
    a = ap.parse_args(argv)
    {"collect": cmd_collect, "derive": cmd_derive}[a.cmd](a)


if __name__ == "__main__":
    main()
