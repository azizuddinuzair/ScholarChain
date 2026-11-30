#!/usr/bin/env python3
"""Group 6 (Phase 16): agentic-factory metrics from the phase records (owner: experiment-engineer).

Reads docs/agent-runs/phase-*/ read-only. Every count is a text rule over those records, and
every matched line is written out with file and line number, so a reviewer can audit each count.
The rules are heuristics over prose; they are stated in RULES and in the output.

  python3 experiments/tools/factory.py collect --runs-dir docs/agent-runs --out-dir evaluation/raw/group-6
  python3 experiments/tools/factory.py derive --raw evaluation/raw/group-6/factory-metrics.json \
      --out-dir evaluation/results/phase-16/group-6

Report blocks: an agent or reviewer report ends with the report contract, whose last field is
"NEXT GATE:". A block is the text up to and including a NEXT GATE line. Phase records hold several
blocks (repairs, re-reviews) in order.
"""

from __future__ import annotations

import argparse
import csv
import json
import os
import re
import sys
from collections import Counter, defaultdict

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, "..", ".."))

RULES = {
    "block": "a report block ends at a line starting 'NEXT GATE:'",
    "status": "first line in a block matching '^STATUS: (COMPLETE|BLOCKED-ON|FAILED)'",
    "owner": "first line in a block matching '^OWNER: <agent>'",
    "first_pass": "an agent's first block in a phase's agent-report*.md files (file order, then line order); first-pass accepted = that block's STATUS is COMPLETE",
    "verdict": "first line in a review-report*.md block matching 'verdict' followed within 6 non-word characters by APPROVE or REQUEST_CHANGES (any case, bold allowed)",
    "first_round_verdict": "the verdict of the first block of review-report.md in a phase",
    "blocked_on": "blocks whose STATUS is BLOCKED-ON, counted by the 'BLOCKED-ON OWNER:' value",
    "finding": "an ID such as M1, m3, C2, Q1, m-R1 directly followed by '(critical|major|minor' in a review-report*.md or test-report.md line; deduplicated per (file, block, ID, severity)",
    "ownership": "lines containing 'ownership violation' or 'ownership violations'; negated when the line also says no/none/not/zero/without before it",
    "repair_iterations": "files named repair-*.md, repair-retrieval-*.md or resume-*.md in the phase directory (human-written repair work orders)",
    "hook_block": "human-gate.md lines that name a guard or hook (guard, hook, guard-dangerous.sh, protect-constitution.sh) within 60 characters of 'block', 'blocked' or 'blocks'",
    "stop_hook_warning": "lines in any phase record containing 'stop-hook warning'",
    "manual_intervention": "human-gate.md lines matching 'by hand', 'human operational action', 'human-run', 'the human ran', 'finished by hand', 'manually'",
    "human_rewrite": "lines in any phase record matching 'rewrote', 'rewritten', 'recorded verbatim by the human', 'hand edit' or 'hand-edit'",
    "incident": "lines in any phase record containing the word 'incident' (any case)",
}

STATUS_RE = re.compile(r"^STATUS:\s*(COMPLETE|BLOCKED-ON|FAILED)\b")
OWNER_RE = re.compile(r"^OWNER:\s*([a-z][a-z-]+)")
BLOCKED_OWNER_RE = re.compile(r"^BLOCKED-ON OWNER:\s*(.+)$")
VERDICT_RE = re.compile(r"(?i)verdict\W{0,6}(APPROVE|REQUEST_CHANGES)")
FINDING_RE = re.compile(r"(?<![A-Za-z0-9])((?:C|M|m|Q|mR|MR|m-R|M-R)\d{1,2}[a-z]?)\b\*{0,2} ?\((critical|major|minor)", re.I)
OWNERSHIP_RE = re.compile(r"(?i)ownership violations?")
NEGATION_RE = re.compile(r"(?i)\b(no|none|not|zero|without|nor)\b[^.;]{0,60}ownership violation")
HOOK_RE = re.compile(r"(?i)(guard-dangerous\.sh|protect-constitution\.sh|\bguard\b|\bhooks?\b)[^\n]{0,60}\bblock(s|ed)?\b|\bblock(s|ed)?\b[^\n]{0,60}(guard-dangerous\.sh|protect-constitution\.sh|\bguard\b|\bhooks?\b)")
STOP_HOOK_RE = re.compile(r"(?i)stop-hook warning")
MANUAL_RE = re.compile(r"(?i)\bby hand\b|human operational action|\bhuman-run\b|\bthe human ran\b|\bmanually\b")
REWRITE_RE = re.compile(r"(?i)\brewrote\b|\brewritten\b|recorded verbatim by the human|\bhand[- ]edit")
INCIDENT_RE = re.compile(r"(?i)\bincidents?\b")
REPAIR_FILE_RE = re.compile(r"^(repair-\d+|repair-retrieval-\d+|resume-\d+)\.md$")


def blocks(lines):
    """Splits lines into report blocks ending at a NEXT GATE line; yields (start_line, [lines])."""
    cur, start = [], 1
    for i, line in enumerate(lines, 1):
        cur.append(line)
        if line.startswith("NEXT GATE:"):
            yield start, cur
            cur, start = [], i + 1
    if any(x.strip() for x in cur):
        yield start, cur


def first(regex, lines):
    for ln in lines:
        m = regex.search(ln)
        if m:
            return m
    return None


def collect(a):
    runs = os.path.abspath(a.runs_dir)
    phases = sorted(d for d in os.listdir(runs) if re.match(r"^phase-\d\d$", d))
    matches = []
    per_phase = {}
    first_pass = []
    verdicts = []
    blocked = []
    findings = set()

    def rec(phase, path, lineno, rule, text, extra=None):
        matches.append({"phase": phase, "file": os.path.relpath(path, REPO), "line": lineno, "rule": rule,
                        "text": text.strip()[:300], **(extra or {})})

    for ph in phases:
        pdir = os.path.join(runs, ph)
        files = sorted(f for f in os.listdir(pdir) if f.endswith(".md"))
        repairs = [f for f in files if REPAIR_FILE_RE.match(f)]
        seen_agents = set()
        reports = sorted(f for f in files if f.startswith("agent-report"))
        reports = ["agent-report.md"] * ("agent-report.md" in reports) + [f for f in reports if f != "agent-report.md"]
        for fname in files:
            path = os.path.join(pdir, fname)
            with open(path, encoding="utf-8", errors="replace") as f:
                lines = f.read().split("\n")
            for i, ln in enumerate(lines, 1):
                if OWNERSHIP_RE.search(ln):
                    rec(ph, path, i, "ownership", ln, {"negated": bool(NEGATION_RE.search(ln))})
                if STOP_HOOK_RE.search(ln):
                    rec(ph, path, i, "stop_hook_warning", ln)
                if REWRITE_RE.search(ln):
                    rec(ph, path, i, "human_rewrite", ln)
                if INCIDENT_RE.search(ln):
                    rec(ph, path, i, "incident", ln)
                if fname == "human-gate.md":
                    if HOOK_RE.search(ln):
                        rec(ph, path, i, "hook_block", ln)
                    if MANUAL_RE.search(ln):
                        rec(ph, path, i, "manual_intervention", ln)
            is_review = fname.startswith("review-report") or fname == "test-report.md"
            for bi, (start, blk) in enumerate(blocks(lines)):
                st, ow = first(STATUS_RE, blk), first(OWNER_RE, blk)
                status = st.group(1) if st else None
                owner = ow.group(1) if ow else None
                if status == "BLOCKED-ON":
                    bo = first(BLOCKED_OWNER_RE, blk)
                    who = bo.group(1).strip() if bo else "unstated"
                    blocked.append({"phase": ph, "file": os.path.relpath(path, REPO), "line": start,
                                    "owner": owner, "blockedOn": who})
                if fname.startswith("review-report"):
                    v = first(VERDICT_RE, blk)
                    if v:
                        verdicts.append({"phase": ph, "file": os.path.relpath(path, REPO), "block": bi,
                                         "line": start, "verdict": v.group(1).upper()})
                if is_review:
                    for off, ln in enumerate(blk):
                        for m in FINDING_RE.finditer(ln):
                            key = (os.path.relpath(path, REPO), bi, m.group(1), m.group(2).lower())
                            if key not in findings:
                                findings.add(key)
                                rec(ph, path, start + off, "finding", ln,
                                    {"findingId": m.group(1), "severity": m.group(2).lower(), "block": bi})
        for fname in reports:
            path = os.path.join(pdir, fname)
            with open(path, encoding="utf-8", errors="replace") as f:
                lines = f.read().split("\n")
            for bi, (start, blk) in enumerate(blocks(lines)):
                st, ow = first(STATUS_RE, blk), first(OWNER_RE, blk)
                if not ow or not st or ow.group(1) in seen_agents:
                    continue
                seen_agents.add(ow.group(1))
                first_pass.append({"phase": ph, "agent": ow.group(1), "status": st.group(1),
                                   "file": os.path.relpath(path, REPO), "line": start})
        per_phase[ph] = {"repairFiles": repairs, "repairIterations": len(repairs)}

    first_round = {}
    for v in verdicts:
        if v["file"].endswith("/review-report.md") and v["phase"] not in first_round:
            first_round[v["phase"]] = v
    out_matches = os.path.join(a.out_dir, "factory-matches.jsonl")
    out_metrics = os.path.join(a.out_dir, "factory-metrics.json")
    for p in (out_matches, out_metrics):
        if os.path.exists(p):
            raise SystemExit(f"{p} exists; raw files are never overwritten")
    os.makedirs(a.out_dir, exist_ok=True)
    with open(out_matches, "x", encoding="utf-8") as f:
        for m in matches:
            f.write(json.dumps(m, sort_keys=True, ensure_ascii=False) + "\n")
    rule_counts = Counter(m["rule"] for m in matches)
    metrics = {
        "schemaVersion": "phase16-factory-metrics-v1",
        "tool": "experiments/tools/factory.py collect",
        "runsDir": os.path.relpath(runs, REPO),
        "phases": phases,
        "rules": RULES,
        "firstPass": first_pass,
        "verdicts": verdicts,
        "firstRoundVerdictByPhase": {k: v["verdict"] for k, v in sorted(first_round.items())},
        "blockedOn": blocked,
        "perPhase": per_phase,
        "matchCountsByRule": dict(sorted(rule_counts.items())),
        "ownershipMentions": {"total": rule_counts["ownership"],
                              "negated": sum(1 for m in matches if m["rule"] == "ownership" and m["negated"])},
        "findingsBySeverity": dict(Counter(m["severity"] for m in matches if m["rule"] == "finding")),
        "matchesFile": os.path.relpath(out_matches, REPO),
    }
    with open(out_metrics, "x", encoding="utf-8") as f:
        json.dump(metrics, f, indent=2, sort_keys=True, ensure_ascii=False)
        f.write("\n")
    print(f"wrote {out_matches} and {out_metrics}")


def write_csv(path, header, rows):
    if os.path.exists(path):
        raise SystemExit(f"{path} exists; derived files are rebuilt into new files")
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    with open(path, "x", newline="", encoding="utf-8") as f:
        w = csv.writer(f, lineterminator="\n")
        w.writerow(header)
        w.writerows(rows)


def derive(a):
    with open(a.raw, encoding="utf-8") as f:
        m = json.load(f)
    matches = []
    with open(os.path.join(REPO, m["matchesFile"]), encoding="utf-8") as f:
        for line in f:
            matches.append(json.loads(line))
    d = a.out_dir
    by_agent = defaultdict(Counter)
    for fp in m["firstPass"]:
        by_agent[fp["agent"]][fp["status"]] += 1
    write_csv(os.path.join(d, "first-pass-by-agent.csv"),
              ["agent", "phases_with_reports", "first_pass_complete", "first_pass_blocked_on", "first_pass_failed",
               "first_pass_complete_rate"],
              [[ag, sum(c.values()), c["COMPLETE"], c["BLOCKED-ON"], c["FAILED"],
                f"{c['COMPLETE'] / sum(c.values()):.3f}"] for ag, c in sorted(by_agent.items())])
    verdict_counts = Counter(v["verdict"] for v in m["verdicts"])
    fr = Counter(m["firstRoundVerdictByPhase"].values())
    sev = Counter((x["phase"], x["severity"]) for x in matches if x["rule"] == "finding")
    blk = Counter(b["phase"] for b in m["blockedOn"])
    per_rule = defaultdict(Counter)
    for x in matches:
        if x["rule"] == "ownership":
            per_rule["ownership_positive" if not x["negated"] else "ownership_negated"][x["phase"]] += 1
        else:
            per_rule[x["rule"]][x["phase"]] += 1
    rows = []
    for ph in m["phases"]:
        rows.append([ph, m["firstRoundVerdictByPhase"].get(ph, ""),
                     sum(1 for v in m["verdicts"] if v["phase"] == ph),
                     m["perPhase"][ph]["repairIterations"], blk[ph],
                     sev[(ph, "critical")], sev[(ph, "major")], sev[(ph, "minor")],
                     per_rule["ownership_positive"][ph], per_rule["hook_block"][ph],
                     per_rule["stop_hook_warning"][ph], per_rule["manual_intervention"][ph],
                     per_rule["human_rewrite"][ph], per_rule["incident"][ph]])
    tot = ["TOTAL", f"APPROVE={fr['APPROVE']};REQUEST_CHANGES={fr['REQUEST_CHANGES']}", len(m["verdicts"])] + \
          [sum(r[i] for r in rows) for i in range(3, 14)]
    write_csv(os.path.join(d, "per-phase.csv"),
              ["phase", "first_round_verdict", "review_verdicts", "repair_iterations", "blocked_on_events",
               "findings_critical", "findings_major", "findings_minor", "ownership_violation_mentions_not_negated",
               "hook_block_lines_in_gate", "stop_hook_warning_lines", "manual_intervention_lines",
               "human_rewrite_lines", "incident_lines"], rows + [tot])
    bo = Counter(b["blockedOn"] for b in m["blockedOn"])
    write_csv(os.path.join(d, "blocked-on-by-owner.csv"), ["blocked_on_owner", "events"],
              sorted(bo.items(), key=lambda x: (-x[1], x[0])))
    write_csv(os.path.join(d, "verdicts.csv"), ["verdict", "count"], sorted(verdict_counts.items()))
    print(f"wrote {d}/first-pass-by-agent.csv, per-phase.csv, blocked-on-by-owner.csv, verdicts.csv")


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    c = sub.add_parser("collect")
    c.add_argument("--runs-dir", required=True)
    c.add_argument("--out-dir", required=True)
    dv = sub.add_parser("derive")
    dv.add_argument("--raw", required=True)
    dv.add_argument("--out-dir", required=True)
    a = ap.parse_args(argv)
    {"collect": collect, "derive": derive}[a.cmd](a)


if __name__ == "__main__":
    main()
