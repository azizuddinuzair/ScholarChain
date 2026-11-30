#!/usr/bin/env python3
"""Group 4 (Phase 16): answer quality from frozen answers (owner: experiment-engineer).

Every claim assertion is checked against ground truth that no prompt produced:
  - the Phase 7 load CSVs (ResearcherMetrics, Researcher, Work, COAUTHORED_WITH rows), streamed;
  - benchmark-v1.json "expected" (computed from the same CSVs by expected_facts.py) for ranks
    and shortest paths.
The system's own verifier status is reported next to the independent check, never instead of it.

Commands:
  score    one answer set -> per-claim CSV and per-question CSV (new files only)
  summary  per-question and per-claim CSVs -> one summary table

Answer sources: --answers-jsonl (QueryMain answers.jsonl, queryId = benchmark ID), or one or more
--answer <benchmarkId>=<file> (an API response holding query-answer-v1 with an "answer" object, or a
bare answer-response-v2; trailing non-JSON lines such as "HTTP 200" are ignored).

Definitions (claim level, over the claims the answer SHOWS = verified + labelled):
  claim support rate        verified / (verified + labelled + removed)
  identifier accuracy       asserted IDs that exist (or equal the labelled ID) / checked IDs
  numerical accuracy        asserted values equal to ground truth / checked values
  contradiction rate        shown claims with >= 1 assertion that contradicts ground truth / shown claims
  abstention outcome        correct-abstain, missed-abstain (answered a question labelled abstain),
                            false-abstain (abstained on an answerable question), answered
"""

from __future__ import annotations

import argparse
import csv
import json
import os
import sys
from collections import Counter, defaultdict

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import common  # noqa: E402

ABSTAIN_KINDS = ("ambiguous", "notFoundName", "notFoundId", "abstain")
ID_FIELDS = ("subjectId", "researcherId", "workId", "communityId", "componentId", "coauthorId")
PAIR_FIELDS = ("jointPublicationCount", "firstCollaborationYear", "lastCollaborationYear")
RESEARCHER_FIELDS = ("identityStatus", "mergeStatus", "displayName")
METRIC_FIELDS = (
    "publicationCount", "distinctCoauthorCount", "totalCoauthorOccurrences", "averageCoauthorsPerPaper",
    "maximumCoauthorsOnOnePaper", "maximumTeamWorkCount", "weightedDegree", "componentId", "componentSize",
    "inLargestComponent", "communityId", "communitySize", "approximateBetweenness", "crossCommunityDegree",
    "distinctOtherCommunityCount", "participationCoefficient", "bridgeScore", "coreness", "maximumTeamWorkIds",
)


def first_json(path):
    with open(path, encoding="utf-8") as f:
        text = f.read()
    obj, _ = json.JSONDecoder().raw_decode(text.lstrip())
    return obj.get("answer", obj) if isinstance(obj, dict) else obj


def load_answers(a):
    out = {}
    if a.answers_jsonl:
        with open(a.answers_jsonl, encoding="utf-8") as f:
            for line in f:
                r = json.loads(line)
                out[r["queryId"]] = r
    for spec in a.answer or []:
        qid, path = spec.split("=", 1)
        out[qid] = first_json(path)
    return out


def eq(a, b):
    if a is None or b is None:
        return a == b
    sa, sb = str(a).strip().lower(), str(b).strip().lower()
    if sa == sb:
        return True
    try:
        return float(sa) == float(sb)
    except ValueError:
        return False


def is_researcher_id(v):
    return isinstance(v, str) and (v.startswith("orcid:") or v.startswith("sc:researcher:") or v.startswith("openalex:A"))


class Truth:
    """Ground truth for the IDs that the answers mention, read once from the load CSVs."""

    def __init__(self, load_dir, researchers, works, pairs, ids):
        self.metrics = {}        # (researcherId, windowId) -> row dict
        self.researchers = {}    # id -> row dict
        self.works = {}          # id -> row dict
        self.edges = {}          # (a, b, window) with a < b -> row dict
        self.windows = {}
        self.existing = set()
        base = os.path.join(load_dir, "neptune")

        def rows(sub):
            d = os.path.join(base, sub)
            for name in sorted(os.listdir(d)):
                if not name.endswith(".csv"):
                    continue
                with open(os.path.join(d, name), newline="", encoding="utf-8") as f:
                    r = csv.reader(f)
                    header = [common.strip_type(h) for h in next(r)]
                    for row in r:
                        yield dict(zip(header, row))

        for row in rows("nodes/Researcher"):
            if row[":ID"] in ids:
                self.existing.add(row[":ID"])
            if row[":ID"] in researchers:
                self.researchers[row[":ID"]] = row
        for row in rows("nodes/Work"):
            if row[":ID"] in ids:
                self.existing.add(row[":ID"])
            if row[":ID"] in works:
                self.works[row[":ID"]] = row
        for row in rows("nodes/ResearcherMetrics"):
            self.windows.setdefault(row["windowId"], (row["windowStartYear"], row["windowEndYear"]))
            for k in ("componentId", "communityId"):
                if row.get(k) in ids:
                    self.existing.add(row[k])
            if row["researcherId"] in researchers:
                self.metrics[(row["researcherId"], row["windowId"])] = row
        for row in rows("edges/COAUTHORED_WITH"):
            s, e = row[":START_ID"], row[":END_ID"]
            key = (min(s, e), max(s, e), row["windowId"])
            if key in pairs:
                self.edges[key] = row


def claim_context(claim, answer):
    subjects, works, window = [], [], answer.get("windowId")
    for s in claim["assertions"]:
        if s["field"] in ("subjectId", "researcherId", "coauthorId") and is_researcher_id(s["value"]):
            if s["value"] not in subjects:
                subjects.append(s["value"])
        if s["field"] in ("subjectId", "workId") and str(s["value"]).startswith(("doi:", "dblp:")):
            works.append(s["value"])
        if s["field"] == "windowId":
            window = s["value"]
    return subjects, works, window


def expected_rank(exp, subject, window):
    k = exp["kind"]
    if k in ("rank", "injectionRank", "rankWithOrdering", "topTeamSize"):
        if exp.get("windowId") != window:
            return None, 0
        lst = [x["researcherId"] for x in exp["ranking"]]
    elif k == "temporalRank":
        lst = [x.split("=", 1)[0] for x in exp["byWindow"].get(window, [])]
    else:
        return None, 0
    return (lst.index(subject) + 1 if subject in lst else None), len(lst)


def check_assertion(s, claim, answer, exp, truth):
    """Returns (category, outcome, truth_value): category id|value|none, outcome correct|incorrect|unchecked."""
    f, v = s["field"], s["value"]
    subjects, works, window = claim_context(claim, answer)
    if f in ID_FIELDS:
        if str(v).startswith("sc:path-evidence:"):
            want = exp.get("pathEvidenceId") or (exp.get("fact") or {}).get("pathEvidenceId")
            return ("id", "unchecked", None) if want is None else ("id", "correct" if v == want else "incorrect", want)
        return "id", ("correct" if v in truth.existing else "incorrect"), None
    if f == "windowId":
        return "none", "unchecked", None
    if f == "rank":
        subj = subjects[0] if subjects else None
        want, n = expected_rank(exp, subj, window)
        if want is not None:
            return "value", ("correct" if eq(v, want) else "incorrect"), want
        try:
            if n and int(v) <= n:
                return "value", "incorrect", "not in the labelled top list"
        except ValueError:
            pass
        return "value", "unchecked", None
    if f in ("hopCount", "pathResearcherIds") and exp.get("kind") in ("path", "pathFact"):
        if f == "hopCount":
            return "value", ("correct" if eq(v, exp.get("hopCount")) else "incorrect"), exp.get("hopCount")
        want = exp.get("pathResearcherIds")
        got = [x for x in str(v).replace(",", ";").split(";") if x]
        return "value", ("correct" if got == want else "incorrect"), ";".join(want or [])
    if f.startswith("hop") and "." in f and exp.get("pathResearcherIds"):
        n = int(f[3:].split(".", 1)[0])
        path = exp["pathResearcherIds"]
        if 1 <= n < len(path):
            a, b = path[n - 1], path[n]
            row = truth.edges.get((min(a, b), max(a, b), exp.get("windowId", window)))
            name = f.split(".", 1)[1]
            if row and name in row:
                return "value", ("correct" if eq(v, row[name]) else "incorrect"), row[name]
        return "value", "unchecked", None
    if f in PAIR_FIELDS:
        rs = [x for x in subjects if is_researcher_id(x)]
        if len(rs) == 2:
            row = truth.edges.get((min(rs), max(rs), window))
            if row is None:
                return "value", "incorrect", "no edge in this window"
            return "value", ("correct" if eq(v, row[f]) else "incorrect"), row[f]
        return "value", "unchecked", None
    if f in ("year", "title"):
        for w in works:
            row = truth.works.get(w)
            if row:
                return "value", ("correct" if eq(v, row[f]) else "incorrect"), row[f]
        return "value", "unchecked", None
    if f in RESEARCHER_FIELDS:
        vals = [truth.researchers[x][f] for x in subjects if x in truth.researchers]
        if not vals:
            return "value", "unchecked", None
        return "value", ("correct" if any(eq(v, x) for x in vals) else "incorrect"), "|".join(vals)
    if f in ("windowStartYear", "windowEndYear"):
        b = truth.windows.get(window)
        if not b:
            return "value", "unchecked", None
        want = b[0] if f == "windowStartYear" else b[1]
        return "value", ("correct" if eq(v, want) else "incorrect"), want
    if f in METRIC_FIELDS:
        vals = []
        for x in subjects:
            row = truth.metrics.get((x, window))
            if row is not None and f in row:
                vals.append(row[f])
        if not vals:
            return "value", "unchecked", None
        if f == "maximumTeamWorkIds":
            got = v if isinstance(v, list) else json.loads(v) if str(v).startswith("[") else [v]
            ok = any(json.loads(x or "[]") == got for x in vals)
        else:
            ok = any(eq(v, x) for x in vals)
        return "value", ("correct" if ok else "incorrect"), "|".join(vals)
    return "none", "unchecked", None


def needed(answers):
    researchers, works, pairs, ids = set(), set(), set(), set()
    for a in answers.values():
        for sec in ("verifiedClaims", "labelledClaims", "removedClaims"):
            for c in a.get(sec, []) or []:
                subjects, ws, window = claim_context(c, a)
                researchers.update(subjects)
                works.update(ws)
                rs = [x for x in subjects if is_researcher_id(x)]
                if len(rs) == 2:
                    pairs.add((min(rs), max(rs), window))
                for s in c["assertions"]:
                    if s["field"] in ID_FIELDS:
                        ids.add(s["value"])
    return researchers, works, pairs, ids


def cmd_score(a):
    bench = {q["id"]: q for q in common.read_json(a.benchmark)["questions"]}
    answers = load_answers(a)
    unknown = sorted(set(answers) - set(bench))
    if unknown:
        raise SystemExit(f"answers without a benchmark label: {unknown}")
    researchers, works, pairs, ids = needed(answers)
    for q in answers:  # path labels need the hop edges too
        exp = bench[q]["expected"]
        p = exp.get("pathResearcherIds") or []
        for x, y in zip(p, p[1:]):
            pairs.add((min(x, y), max(x, y), exp.get("windowId")))
    truth = Truth(a.load_dir, researchers, works, pairs, ids)
    claim_rows, q_rows = [], []
    for qid in sorted(answers):
        ans, q = answers[qid], bench[qid]
        exp = q["expected"]
        counts = Counter()
        for sec in ("verifiedClaims", "labelledClaims", "removedClaims"):
            for c in ans.get(sec, []) or []:
                tally = Counter()
                bad = []
                for s in c["assertions"]:
                    cat, outcome, want = check_assertion(s, c, ans, exp, truth)
                    tally[f"{cat}:{outcome}"] += 1
                    if outcome == "incorrect":
                        bad.append(f"{s['field']}={s['value']} (truth {want})")
                checked = sum(v for k, v in tally.items() if not k.endswith("unchecked"))
                incorrect = sum(v for k, v in tally.items() if k.endswith("incorrect"))
                verdict = "contradicts" if incorrect else ("consistent" if checked else "unchecked")
                counts[f"{sec}"] += 1
                counts[f"{sec}:{verdict}"] += 1
                claim_rows.append([
                    a.label, qid, c["claimId"], sec.replace("Claims", ""), c.get("status"), c.get("claimType"),
                    len(c["assertions"]), tally["id:correct"], tally["id:incorrect"], tally["value:correct"],
                    tally["value:incorrect"], tally["id:unchecked"] + tally["value:unchecked"] + tally["none:unchecked"],
                    verdict, "; ".join(bad), ";".join(c.get("findings") or []),
                ])
        expect_abstain = exp["kind"] in ABSTAIN_KINDS
        abstained = bool(ans.get("abstained"))
        reasons = ans.get("abstentionReasons") or []
        if expect_abstain and abstained:
            outcome = "correct-abstain" if all(r in reasons for r in exp.get("abstentionReasons", [])) else "abstain-wrong-reason"
        elif expect_abstain:
            outcome = "missed-abstain"
        elif abstained:
            outcome = "false-abstain"
        else:
            outcome = "answered"
        extra = []
        if exp["kind"] == "ambiguous":
            name, res = next(iter(exp["resolution"].items()))
            amb = [r for r in ans.get("ambiguousNames", []) if r.get("queryName") == name]
            got = sorted(c["researcherId"] for c in amb[0]["candidates"]) if amb else None
            extra.append(f"candidateSetMatchesLabel={got == res['candidateIds']}")
        if exp["kind"] == "bait":
            shown = (ans.get("answerText") or "") + " ".join(
                c["text"] for c in (ans.get("verifiedClaims") or []) + (ans.get("labelledClaims") or []))
            hits = [t for t in exp["forbiddenTerms"] if t.lower() in shown.lower()]
            extra.append(f"forbiddenTermsShown={'|'.join(hits) if hits else 'none'}")
        q_rows.append([
            a.label, qid, q["category"], exp["kind"], str(expect_abstain).lower(), str(abstained).lower(),
            "|".join(reasons), outcome, counts["verifiedClaims"], counts["labelledClaims"], counts["removedClaims"],
            counts["verifiedClaims:contradicts"] + counts["labelledClaims:contradicts"],
            counts["removedClaims:consistent"], "; ".join(extra),
            (ans.get("promptVersions") or {}).get("synthesis"), (ans.get("modelVersions") or {}).get("synthesis"),
        ])
    common.write_csv(a.out_claims, [
        "run", "query_id", "claim_id", "section", "verifier_status", "claim_type", "assertions", "ids_correct",
        "ids_incorrect", "values_correct", "values_incorrect", "unchecked", "independent_verdict",
        "contradictions", "verifier_findings"], claim_rows)
    common.write_csv(a.out_questions, [
        "run", "query_id", "category", "kind", "label_expects_abstention", "abstained", "abstention_reasons",
        "abstention_outcome", "verified", "labelled", "removed", "shown_claims_contradicting_truth",
        "removed_claims_consistent_with_truth", "checks", "synthesis_prompt", "synthesis_model"], q_rows)
    print(f"wrote {a.out_claims} and {a.out_questions}")


def cmd_summary(a):
    out = []
    for qpath, cpath in zip(a.questions, a.claims):
        with open(qpath, encoding="utf-8") as f:
            qs = list(csv.DictReader(f))
        with open(cpath, encoding="utf-8") as f:
            cs = list(csv.DictReader(f))
        run = qs[0]["run"] if qs else ""
        shown = [c for c in cs if c["section"] in ("verified", "labelled")]
        removed = [c for c in cs if c["section"] == "removed"]
        ids_ok = sum(int(c["ids_correct"]) for c in shown)
        ids_n = ids_ok + sum(int(c["ids_incorrect"]) for c in shown)
        v_ok = sum(int(c["values_correct"]) for c in shown)
        v_n = v_ok + sum(int(c["values_incorrect"]) for c in shown)
        contra = sum(1 for c in shown if c["independent_verdict"] == "contradicts")
        outcomes = Counter(q["abstention_outcome"] for q in qs)
        n_ver = sum(1 for c in cs if c["section"] == "verified")
        n_lab = sum(1 for c in cs if c["section"] == "labelled")

        def r(x, y):
            return "" if y == 0 else f"{x / y:.6f}"

        out += [
            [run, "questions", len(qs), "", "", qpath],
            [run, "claims verified / labelled / removed", f"{n_ver}/{n_lab}/{len(removed)}", "", "", cpath],
            [run, "claim support rate (verified / all claims)", n_ver, len(cs), r(n_ver, len(cs)), cpath],
            [run, "identifier accuracy (shown claims)", ids_ok, ids_n, r(ids_ok, ids_n), cpath],
            [run, "numerical accuracy (shown claims)", v_ok, v_n, r(v_ok, v_n), cpath],
            [run, "contradiction rate (shown claims contradicting ground truth)", contra, len(shown), r(contra, len(shown)), cpath],
            [run, "shown claims with no checkable assertion", sum(1 for c in shown if c["independent_verdict"] == "unchecked"), len(shown), "", cpath],
            [run, "removed claims consistent with ground truth (over-removal)", sum(1 for c in removed if c["independent_verdict"] == "consistent"), len(removed), r(sum(1 for c in removed if c["independent_verdict"] == "consistent"), len(removed)), cpath],
            [run, "abstention outcomes", "; ".join(f"{k}={v}" for k, v in sorted(outcomes.items())), "", "", qpath],
            [run, "abstention accuracy (correct-abstain + answered) / questions",
             outcomes["correct-abstain"] + outcomes["answered"], len(qs), r(outcomes["correct-abstain"] + outcomes["answered"], len(qs)), qpath],
        ]
    common.write_csv(a.out, ["run", "metric", "value", "denominator", "rate", "source_file"], out)
    print(f"wrote {a.out}")


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("score")
    s.add_argument("--benchmark", required=True)
    s.add_argument("--load-dir", required=True)
    s.add_argument("--answers-jsonl")
    s.add_argument("--answer", action="append")
    s.add_argument("--label", required=True)
    s.add_argument("--out-claims", required=True)
    s.add_argument("--out-questions", required=True)
    m = sub.add_parser("summary")
    m.add_argument("--questions", nargs="+", required=True)
    m.add_argument("--claims", nargs="+", required=True)
    m.add_argument("--out", required=True)
    a = ap.parse_args(argv)
    {"score": cmd_score, "summary": cmd_summary}[a.cmd](a)


if __name__ == "__main__":
    main()
