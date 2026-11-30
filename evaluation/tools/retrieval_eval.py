#!/usr/bin/env python3
"""Group 3 (Phase 16): retrieval quality from frozen local QueryMain runs (owner: experiment-engineer).

Relevance labels are never made here. They come from two committed files written before Phase 16:
  - benchmark-v1.json "expected" (computed from the load CSVs by expected_facts.py, not by any
    prompt), for graph retrieval and for the topic questions;
  - smoke/known-answer-queries-v1.json "expectedEntityId", for vector retrieval.

Commands (each writes one new per-question CSV; existing files are refused):
  graph    graph-only retrieval: ranked lists (recall@K with K = number of labelled items, MRR of
           the labelled rank-1 item, exact order, value accuracy) and single-target hits
  vector   vector-only retrieval on the known-answer queries (hit@K, reciprocal rank)
  fused    the topic questions, where vector candidates are joined to graph metrics
           (recall@K against relevantInSubset, reciprocal rank)
  summary  one table from the per-question CSVs

precision@K equals recall@K here, because K is the number of labelled items. nDCG is not
computed: the labels are ordered lists without graded relevance, and grades would be invented.
"""

from __future__ import annotations

import argparse
import csv
import json
import os
import sys
from collections import defaultdict

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import common  # noqa: E402

RANKED = ("rank", "injectionRank", "rankWithOrdering", "topTeamSize")
ABSTAIN = ("ambiguous", "notFoundName", "notFoundId", "abstain")


def plain(v):
    t, val = next(iter(v.items()))
    if t == "L":
        return [plain(i) for i in val]
    if t == "M":
        return {k: plain(x) for k, x in val.items()}
    return val


def load_run(run_dir):
    """answers.jsonl and the EvidenceBundle.jsonl evidence items, by query ID."""
    answers = {}
    with open(os.path.join(run_dir, "answers.jsonl"), encoding="utf-8") as f:
        for line in f:
            r = json.loads(line)
            answers[r["queryId"]] = r
    evidence = defaultdict(list)
    with open(os.path.join(run_dir, "EvidenceBundle.jsonl"), encoding="utf-8") as f:
        for line in f:
            it = {k: plain(v) for k, v in json.loads(line)["Item"].items()}
            if "itemJson" in it:
                e = json.loads(it["itemJson"])
                e["_position"] = int(it["position"])
                evidence[it["queryId"]].append(e)
    return answers, evidence


def eq(a, b):
    if a is None or b is None:
        return a == b
    try:
        return float(a) == float(b)
    except (TypeError, ValueError):
        return str(a) == str(b)


def gwin(e):
    return (e.get("graph") or {}).get("windowId")


def ranked_items(ev, prop, w):
    xs = [e for e in ev if e["evidenceType"] == "METRIC_RECORD" and e["fields"].get("rankProperty") == prop
          and gwin(e) == w and "rank" in e["fields"]]
    xs.sort(key=lambda e: int(e["fields"]["rank"]))
    return [(e["fields"]["researcherId"], e["fields"].get("rankValue")) for e in xs]


def metric(ev, rid, w):
    xs = [e for e in ev if e["evidenceType"] == "METRIC_RECORD" and e["fields"].get("researcherId") == rid
          and gwin(e) == w]
    return xs[0] if xs else None


def list_scores(retrieved, labelled):
    """retrieved, labelled: lists of (id, value). K = len(labelled)."""
    k = len(labelled)
    rel = [i for i, _ in labelled]
    top = [i for i, _ in retrieved[:k]]
    hits = len(set(top) & set(rel))
    first = rel[0] if rel else None
    pos = next((n + 1 for n, (i, _) in enumerate(retrieved) if i == first), None)
    want = dict(labelled)
    shared = [(i, v) for i, v in retrieved if i in want]
    return {
        "k": k,
        "retrieved": len(retrieved),
        "hits_at_k": hits,
        "recall_at_k": hits / k if k else None,
        "reciprocal_rank": (1.0 / pos) if pos else 0.0,
        "exact_order": [i for i, _ in retrieved] == rel,
        "value_accuracy": (sum(1 for i, v in shared if eq(v, want[i])) / len(shared)) if shared else None,
    }


def score_graph_question(q, a, ev):
    exp = q["expected"]
    k = exp["kind"]
    rows = []
    base = {"query_id": q["id"], "category": q["category"], "kind": k}
    if k in RANKED:
        got = ranked_items(ev, exp["property"], exp["windowId"])
        want = [(x["researcherId"], x["value"]) for x in exp["ranking"]]
        rows.append({**base, "metric_type": "ranked", **list_scores(got, want)})
    elif k == "temporalRank":
        for w, lst in exp["byWindow"].items():
            got = ranked_items(ev, exp["property"], w)
            want = [tuple(x.split("=", 1)) for x in lst]
            rows.append({**base, "query_id": f"{q['id']}@{w}", "metric_type": "ranked", **list_scores(got, want)})
    elif k == "coauthors":
        xs = sorted([e for e in ev if e["evidenceType"] == "COAUTHOR_EDGE"
                     and e["fields"].get("researcherId") == exp["researcherId"] and gwin(e) == exp["windowId"]],
                    key=lambda e: int(e["fields"]["coauthorRank"]))

        def jpc(e):
            return next((v for key, v in e["fields"].items() if key.endswith("jointPublicationCount")), None)

        got = [(e["fields"]["coauthorId"], jpc(e)) for e in xs]
        want = [(x["coauthorId"], x["jointPublicationCount"]) for x in exp["coauthors"]]
        rows.append({**base, "metric_type": "ranked", **list_scores(got, want)})
    elif k in ("teamSize", "component", "bait"):
        e = metric(ev, exp["researcherId"], exp["windowId"])
        fields = exp["fields"]
        ok = 0
        if e:
            for f, v in fields.items():
                g = e["fields"].get(f)
                ok += (json.loads(g or "[]") == v) if f == "maximumTeamWorkIds" else eq(g, v)
        hit = e is not None
        if k == "teamSize":
            works = {x["fields"].get("workId") for x in ev if x["evidenceType"] == "WORK"}
            hit = hit and all(w in works for w in fields["maximumTeamWorkIds"])
        rows.append({**base, "metric_type": "target", "target_hit": hit,
                     "value_accuracy": ok / len(fields) if fields else None})
    elif k == "temporalResearcher":
        n = ok = 0
        hit = True
        for w, fields in exp["byWindow"].items():
            e = metric(ev, exp["researcherId"], w)
            hit = hit and e is not None
            for f, v in fields.items():
                n += 1
                ok += bool(e) and eq(e["fields"].get(f), v)
        rows.append({**base, "metric_type": "target", "target_hit": hit, "value_accuracy": ok / n if n else None})
    elif k == "community":
        xs = [e for e in ev if e["evidenceType"] == "COMMUNITY_RECORD"
              and e["fields"].get("communityId") == exp["fields"]["communityId"] and gwin(e) == exp["windowId"]]
        size_ok = bool(xs) and eq(xs[0]["fields"].get("communitySize"), exp["fields"]["communitySize"])
        rows.append({**base, "metric_type": "target", "target_hit": bool(xs), "value_accuracy": 1.0 if size_ok else 0.0})
    elif k in ("path", "pathFact"):
        xs = [e for e in ev if e["evidenceType"] == "PATH" and gwin(e) == exp["windowId"]]
        if exp["status"] == "CONNECTED":
            hit = len(xs) == 1 and xs[0]["fields"]["pathResearcherIds"].split(";") == exp["pathResearcherIds"]
            hop_ok = len(xs) == 1 and eq(xs[0]["fields"].get("hopCount"), exp["hopCount"])
            rows.append({**base, "metric_type": "target", "target_hit": hit, "value_accuracy": 1.0 if hop_ok else 0.0})
        else:
            rows.append({**base, "metric_type": "target", "target_hit": not xs, "value_accuracy": None,
                         "note": "not connected: correct when no PATH item is retrieved"})
    elif k == "institution":
        xs = [e for e in ev if "institutionIds" in e["fields"]]
        got = set(xs[0]["fields"]["institutionIds"].split(";")) if xs else set()
        want = set(exp["institutionIds"])
        rows.append({**base, "metric_type": "set", "k": len(want), "hits_at_k": len(got & want),
                     "recall_at_k": len(got & want) / len(want), "target_hit": got == want})
    elif k == "topic":
        rows.append({**base, "metric_type": "not-graph", "note": "topic candidates come from vector retrieval; scored by the fused command"})
    elif k in ABSTAIN:
        reasons = a.get("abstentionReasons", []) if a else []
        ok = bool(a) and a.get("abstained") and all(r in reasons for r in exp["abstentionReasons"])
        rows.append({**base, "metric_type": "abstention", "target_hit": bool(ok),
                     "note": "abstention question: no retrieval label; target_hit = abstained with the labelled reason"})
    else:
        rows.append({**base, "metric_type": "unknown"})
    for r in rows:
        r["abstained"] = bool(a and a.get("abstained"))
    return rows


COLUMNS = ["mode", "run", "query_id", "category", "kind", "metric_type", "k", "retrieved", "hits_at_k",
           "recall_at_k", "reciprocal_rank", "exact_order", "value_accuracy", "target_hit", "abstained", "note"]


def write_rows(path, mode, run, rows):
    def fmt(v):
        if isinstance(v, bool):
            return "true" if v else "false"
        if isinstance(v, float):
            return f"{v:.6f}"
        return v

    common.write_csv(path, COLUMNS, [[mode, run] + [fmt(r.get(c)) for c in COLUMNS[2:]] for r in rows])


def cmd_graph(a):
    bench = common.read_json(a.benchmark)
    answers, evidence = load_run(a.run_dir)
    rows = []
    for q in bench["questions"]:
        rows += score_graph_question(q, answers.get(q["id"]), evidence.get(q["id"], []))
    write_rows(a.out, "graph-only", a.run_label, rows)
    print(f"wrote {a.out}")


def semantic_candidates(ev, doc_type=None, mode=None):
    xs = [e for e in ev if e["evidenceType"] == "SEMANTIC_CONTEXT"
          and (doc_type is None or e["fields"].get("documentType") == doc_type)
          and (mode is None or e["fields"].get("retrievalMode") == mode)]
    xs.sort(key=lambda e: (-e["semantic"]["score"], e["semantic"].get("vectorKey", "")))
    return [e["fields"]["entityId"] for e in xs]


def cmd_vector(a):
    labels = common.read_json(a.known_answer)
    answers, evidence = load_run(a.run_dir)
    rows = []
    for q in labels["queries"]:
        qid = a.query_prefix + q["id"]
        base = {"query_id": q["id"], "category": q["documentType"], "kind": "known-answer", "k": a.k}
        if qid not in answers:
            rows.append({**base, "metric_type": "not-evaluated", "note": "no query for this label in the run"})
            continue
        cands = semantic_candidates(evidence.get(qid, []), doc_type=q["documentType"])
        if not cands:
            rows.append({**base, "metric_type": "not-evaluated", "retrieved": 0,
                         "note": f"no {q['documentType']} item retrieved (no workflow mode searches this index)"})
            continue
        pos = next((n + 1 for n, c in enumerate(cands) if c == q["expectedEntityId"]), None)
        rows.append({**base, "metric_type": "single-label", "retrieved": len(cands),
                     "hits_at_k": int(bool(pos and pos <= a.k)), "recall_at_k": 1.0 if pos and pos <= a.k else 0.0,
                     "reciprocal_rank": 1.0 / pos if pos else 0.0, "target_hit": bool(pos and pos <= a.k),
                     "abstained": bool(answers[qid].get("abstained"))})
    write_rows(a.out, "vector-only", a.run_label, rows)
    print(f"wrote {a.out}")


def cmd_fused(a):
    bench = common.read_json(a.benchmark)
    answers, evidence = load_run(a.run_dir)
    rows = []
    for q in bench["questions"]:
        exp = q["expected"]
        if exp["kind"] != "topic":
            continue
        ev = evidence.get(q["id"], [])
        cands = semantic_candidates(ev, mode="topic-candidate")
        rel = exp["relevantInSubset"]
        top = cands[: a.k]
        hits = len([c for c in top if c in rel])
        rr = next((1.0 / (n + 1) for n, c in enumerate(cands) if c in rel), 0.0)
        with_graph = sum(1 for c in cands if metric(ev, c, "all-years"))
        rows.append({"query_id": q["id"], "category": q["category"], "kind": "topic", "metric_type": "set",
                     "k": a.k, "retrieved": len(cands), "hits_at_k": hits,
                     "recall_at_k": hits / len(rel) if rel else None, "reciprocal_rank": rr,
                     "abstained": bool(answers.get(q["id"], {}).get("abstained")),
                     "note": f"relevant={len(rel)} (authors of {exp['workId']} in the vector subset); "
                             f"candidates with all-years graph metrics={with_graph}/{len(cands)}"})
    write_rows(a.out, "fused", a.run_label, rows)
    print(f"wrote {a.out}")


def mean(xs):
    xs = [x for x in xs if x is not None]
    return sum(xs) / len(xs) if xs else None


def cmd_summary(a):
    out = []
    for path in a.inputs:
        with open(path, encoding="utf-8") as f:
            rows = list(csv.DictReader(f))
        if not rows:
            continue
        mode, run = rows[0]["mode"], rows[0]["run"]
        groups = defaultdict(list)
        for r in rows:
            groups[r["metric_type"]].append(r)

        def num(r, c):
            return float(r[c]) if r[c] not in ("", None) else None

        for mt, rs in sorted(groups.items()):
            hits = [r for r in rs if r["target_hit"] in ("true", "false")]
            out.append([
                mode, run, mt, len(rs),
                _f(mean([num(r, "recall_at_k") for r in rs])),
                _f(mean([num(r, "reciprocal_rank") for r in rs])),
                sum(1 for r in rs if r["exact_order"] == "true") if mt == "ranked" else "",
                _f(mean([num(r, "value_accuracy") for r in rs])),
                f"{sum(1 for r in hits if r['target_hit'] == 'true')}/{len(hits)}" if hits else "",
                common.repo_relative(path, os.getcwd()),
            ])
    common.write_csv(a.out, ["mode", "run", "metric_type", "questions", "mean_recall_at_k", "mrr",
                             "exact_order_count", "mean_value_accuracy", "target_hits", "per_question_file"], out)
    print(f"wrote {a.out}")


def _f(v):
    return "" if v is None else f"{v:.6f}"


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    g = sub.add_parser("graph")
    g.add_argument("--benchmark", required=True)
    g.add_argument("--run-dir", required=True)
    g.add_argument("--run-label", required=True)
    g.add_argument("--out", required=True)
    v = sub.add_parser("vector")
    v.add_argument("--known-answer", required=True)
    v.add_argument("--run-dir", required=True)
    v.add_argument("--run-label", required=True)
    v.add_argument("--query-prefix", default="ka-")
    v.add_argument("--k", type=int, default=5)
    v.add_argument("--out", required=True)
    fu = sub.add_parser("fused")
    fu.add_argument("--benchmark", required=True)
    fu.add_argument("--run-dir", required=True)
    fu.add_argument("--run-label", required=True)
    fu.add_argument("--k", type=int, default=5)
    fu.add_argument("--out", required=True)
    s = sub.add_parser("summary")
    s.add_argument("--inputs", nargs="+", required=True)
    s.add_argument("--out", required=True)
    a = ap.parse_args(argv)
    {"graph": cmd_graph, "vector": cmd_vector, "fused": cmd_fused, "summary": cmd_summary}[a.cmd](a)


if __name__ == "__main__":
    main()
