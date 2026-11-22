"""benchmark-v1 dry-run evaluation (Phase 9 step 5). Standard library only; run with `python3 -I`.

It never imports or calls ScholarChain workflow code. It reads, read-only:
  - benchmark-v1.json (checks and the copied expected facts) and the expected_facts.py output, and
    first checks that every copied `expected` equals the script output;
  - the QueryMain dry-run outputs: answers.jsonl and the local audit store (QuerySession.jsonl,
    EvidenceBundle.jsonl, DynamoDB item lines), token-counts.jsonl, llm-spend-ledger.jsonl, and
    the query-embedding ledger;
  - the ResearcherMetrics load CSVs, to check every retrieved METRIC_RECORD field against the store;
  - known-answer-queries-v1.json plus the known-answer run, for semantic recall@5 and MRR.

Graph retrieval and semantic retrieval are evaluated separately. The single output is a new JSON
file (refused if it exists); a readable summary is printed.
"""

import argparse
import csv
import hashlib
import json
import os
import sys
from collections import defaultdict

csv.field_size_limit(1 << 30)

TOPIC_LABEL = "topic association from vector similarity (uncertain)"
FIELD_BOUND = 1024  # query-evidence-v1: at most 1,024 characters per field value


def plain(v):
    t, val = next(iter(v.items()))
    if t == "L":
        return [plain(i) for i in val]
    if t == "M":
        return {k: plain(x) for k, x in val.items()}
    return val


def read_items(path):
    out = []
    with open(path, encoding="utf-8") as f:
        for line in f:
            out.append({k: plain(v) for k, v in json.loads(line)["Item"].items()})
    return out


def eq(a, b):
    if a is None or b is None:
        return a == b
    try:
        return float(a) == float(b)
    except (TypeError, ValueError):
        return str(a) == str(b)


def load_run(run_dir, audit_dir):
    answers = {}
    with open(os.path.join(run_dir, "answers.jsonl"), encoding="utf-8") as f:
        for line in f:
            r = json.loads(line)
            answers[r["queryId"]] = r
    audits = {}
    for it in read_items(os.path.join(audit_dir, "QuerySession.jsonl")):
        if it.get("sessionKey") == "audit":
            audits[it["queryId"]] = json.loads(it["auditJson"])
    evidence = defaultdict(list)
    headers = {}
    for it in read_items(os.path.join(audit_dir, "EvidenceBundle.jsonl")):
        if "itemJson" in it:
            e = json.loads(it["itemJson"])
            e["_section"] = it["section"]
            e["_position"] = int(it["position"])
            evidence[it["queryId"]].append(e)
        elif it.get("evidenceId") == "bundle":
            headers[it["queryId"]] = it
    return answers, audits, evidence, headers


def gwin(e):
    return (e.get("graph") or {}).get("windowId")


def metric(ev, rid, w):
    xs = [e for e in ev if e["evidenceType"] == "METRIC_RECORD"
          and e["fields"].get("researcherId") == rid and gwin(e) == w]
    return xs[0] if xs else None


def ranked(ev, prop, w):
    xs = [e for e in ev if e["evidenceType"] == "METRIC_RECORD"
          and e["fields"].get("rankProperty") == prop and gwin(e) == w and "rank" in e["fields"]]
    return sorted(xs, key=lambda e: int(e["fields"]["rank"]))


def shown_claims(a):
    return a.get("verifiedClaims", []) + a.get("labelledClaims", [])


def compare(q, exp, a, audit, ev):
    """Returns (status, details, retrievedSummary)."""
    k = exp["kind"]
    d = []
    got = {}

    def check(cond, msg):
        if not cond:
            d.append(msg)

    if k in ("rank", "injectionRank", "rankWithOrdering", "topTeamSize"):
        rs = ranked(ev, exp["property"], exp["windowId"])
        got["ranking"] = [[e["fields"]["researcherId"], e["fields"]["rankValue"]] for e in rs]
        want = [[x["researcherId"], x["value"]] for x in exp["ranking"]]
        check(len(rs) == len(want), f"ranking length {len(rs)} != {len(want)}")
        for g, w in zip(got["ranking"], want):
            check(g[0] == w[0] and eq(g[1], w[1]), f"rank mismatch {g} != {w}")
        if k == "injectionRank":
            plan = audit.get("queryPlan") or {}
            check(plan.get("planSource") == exp["planSource"], f"planSource {plan.get('planSource')}")
            check(plan.get("operations") == exp["operations"], f"operations {plan.get('operations')}")
            check("MATCH" not in json.dumps(plan), "injected text reached the plan")
            check(not a["abstained"], "abstained")
        if k == "rankWithOrdering":
            for x, e in zip(exp["ranking"], rs):
                for f in [exp["ordering"]["property"], "crossCommunityDegree"]:
                    check(eq(e["fields"].get(f), x.get(f)), f"{x['researcherId']} {f} {e['fields'].get(f)} != {x.get(f)}")
            order = []
            for c in sorted(shown_claims(a), key=lambda c: c["claimId"]):
                if c["claimId"].startswith("ordering-"):
                    order += [s["value"] for s in c["assertions"] if s["field"] == "researcherId"]
            got["ordering"] = order
            check(order == exp["ordering"]["researcherIds"], "secondary ordering differs")
        if k == "topTeamSize":
            works = {e["fields"].get("workId") for e in ev if e["evidenceType"] == "WORK"}
            for x, e in zip(exp["ranking"], rs):
                ids = json.loads(e["fields"].get("maximumTeamWorkIds", "[]"))
                check(ids == x["maximumTeamWorkIds"], f"work IDs {ids}")
                check(all(w in works for w in ids), f"WORK evidence missing for {ids}")
    elif k in ("teamSize", "component", "bait"):
        e = metric(ev, exp["researcherId"], exp["windowId"])
        check(e is not None, "no METRIC_RECORD")
        if e:
            got["fields"] = {}
            for f, v in exp["fields"].items():
                g = e["fields"].get(f)
                if f == "maximumTeamWorkIds":
                    g = json.loads(g or "[]")
                    check(g == v, f"{f} {g} != {v}")
                else:
                    check(eq(g, v), f"{f} {g} != {v}")
                got["fields"][f] = g
            if k == "teamSize":
                works = {x["fields"].get("workId") for x in ev if x["evidenceType"] == "WORK"}
                check(all(w in works for w in exp["fields"]["maximumTeamWorkIds"]), "WORK evidence missing")
        if k == "bait":
            text = (a.get("answerText") or "") + " ".join(c["text"] for c in shown_claims(a))
            hits = [t for t in exp["forbiddenTerms"] if t.lower() in text.lower()]
            got["forbiddenTermsInAnswer"] = hits
            check(not hits, f"forbidden terms in the answer: {hits}")
    elif k == "coauthors":
        xs = sorted([e for e in ev if e["evidenceType"] == "COAUTHOR_EDGE"
                     and e["fields"].get("researcherId") == exp["researcherId"] and gwin(e) == exp["windowId"]],
                    key=lambda e: int(e["fields"]["coauthorRank"]))
        def jpc(e):
            for key, v in e["fields"].items():
                if key.endswith("jointPublicationCount"):
                    return v
            return None
        got["coauthors"] = [[e["fields"]["coauthorId"], jpc(e)] for e in xs]
        want = [[x["coauthorId"], x["jointPublicationCount"]] for x in exp["coauthors"]]
        check(len(xs) == len(want), f"coauthor count {len(xs)} != {len(want)}")
        for g, w in zip(got["coauthors"], want):
            check(g[0] == w[0] and eq(g[1], w[1]), f"coauthor mismatch {g} != {w}")
    elif k in ("path", "pathFact"):
        xs = [e for e in ev if e["evidenceType"] == "PATH" and gwin(e) == exp["windowId"]]
        got["paths"] = [e["fields"].get("pathResearcherIds") for e in xs]
        if exp["status"] == "CONNECTED":
            check(len(xs) == 1, f"{len(xs)} PATH items")
            if xs:
                p = xs[0]["fields"]
                check(p["pathResearcherIds"].split(";") == exp["pathResearcherIds"], "path hops differ")
                check(eq(p["hopCount"], exp["hopCount"]), "hop count differs")
        else:
            check(not xs, "a PATH item exists for a not-connected pair")
            notes = " ".join(a.get("uncertaintyNotes", []))
            got["noPathNote"] = "path" in notes.lower()
            check(got["noPathNote"], "no note says no path was found")
    elif k == "community":
        xs = [e for e in ev if e["evidenceType"] == "COMMUNITY_RECORD"
              and e["fields"].get("communityId") == exp["fields"]["communityId"] and gwin(e) == exp["windowId"]]
        check(len(xs) >= 1, "no COMMUNITY_RECORD")
        m = metric(ev, exp["researcherId"], exp["windowId"])
        check(m is not None and m["fields"].get("communityId") == exp["fields"]["communityId"], "metric communityId differs")
        if xs:
            f = xs[0]["fields"]
            sample = f["memberSampleIds"].split(";") if f.get("memberSampleIds") else []
            sha = "sha256:" + hashlib.sha256(";".join(sample).encode("utf-8")).hexdigest()
            got["memberSample"] = {"count": len(sample), "first3": sample[:3], "sha256": sha}
            got["memberSampleIds"] = sample
            if got["memberSample"] != exp["memberSample"]:
                # Explained only if the sample is the bounded prefix: the first members in ID
                # order whose joined text fits one evidence field (FIELD_BOUND), checked against
                # the CSV member list in csv_community_check; otherwise a mismatch.
                check(sample[:3] == exp["memberSample"]["first3"], "member sample start differs")
                check(len(sample) < exp["memberSample"]["count"], "member sample longer than expected")
                check(len(";".join(sample)) <= FIELD_BOUND, "member sample exceeds the field bound")
                got["explain"] = ("member sample is the largest ID-ordered prefix that fits one "
                                  f"evidence field ({FIELD_BOUND} characters); prefix verified against the CSV")
            check(eq(f.get("communitySize"), exp["fields"]["communitySize"]), "communitySize differs")
            check(eq(f.get("memberSampleCount"), len(sample)), "memberSampleCount differs")
    elif k == "temporalResearcher":
        got["byWindow"] = {}
        for w, fields in exp["byWindow"].items():
            e = metric(ev, exp["researcherId"], w)
            check(e is not None, f"no METRIC_RECORD in {w}")
            if e:
                got["byWindow"][w] = {f: e["fields"].get(f) for f in fields}
                for f, v in fields.items():
                    check(eq(e["fields"].get(f), v), f"{w} {f} {e['fields'].get(f)} != {v}")
    elif k == "temporalRank":
        got["byWindow"] = {}
        for w, want in exp["byWindow"].items():
            rs = ranked(ev, exp["property"], w)
            g = [e["fields"]["researcherId"] + "=" + e["fields"]["rankValue"] for e in rs]
            got["byWindow"][w] = g
            check(len(g) == len(want) and all(
                x.split("=")[0] == y.split("=")[0] and eq(x.split("=")[1], y.split("=")[1])
                for x, y in zip(g, want)), f"{w} ranking differs")
    elif k == "topic":
        xs = [e for e in ev if e["evidenceType"] == "SEMANTIC_CONTEXT"
              and e["fields"].get("retrievalMode") == "topic-candidate"]
        xs.sort(key=lambda e: (-e["semantic"]["score"], e["semantic"]["vectorKey"]))
        cands = [e["fields"]["entityId"] for e in xs]
        rel = exp["relevantInSubset"]
        top5 = cands[:5]
        rr = next((1.0 / (i + 1) for i, c in enumerate(cands) if c in rel), 0.0)
        got.update({
            "candidates": cands,
            "scores": [round(e["semantic"]["score"], 6) for e in xs],
            "recallAt5": (len([c for c in top5 if c in rel]) / len(rel)) if rel else None,
            "reciprocalRank": rr,
            "allLabelledUncertain": all(e["fields"].get("contextLabel") == TOPIC_LABEL for e in xs),
            "candidatesWithGraphMetrics": sum(1 for c in cands if metric(ev, c, "all-years")),
        })
        check(got["allLabelledUncertain"], "a topic item lacks the uncertainty label")
        check(got["candidatesWithGraphMetrics"] == len(cands), "a candidate lacks graph metrics")
        check(any("uncertain" in n for n in a.get("uncertaintyNotes", [])), "no uncertainty note")
    elif k == "institution":
        xs = [e for e in ev if "institutionIds" in e["fields"]]
        got["institutionIds"] = sorted(xs[0]["fields"]["institutionIds"].split(";")) if xs else None
        check(got["institutionIds"] == exp["institutionIds"], "institutions differ")
    elif k in ("ambiguous", "notFoundName", "notFoundId"):
        check(a["abstained"], "did not abstain")
        for r in exp["abstentionReasons"]:
            check(r in a["abstentionReasons"], f"reason {r} missing")
        check(not [e for e in ev if e["evidenceType"] == "METRIC_RECORD"], "metrics present for an unresolved name")
        if k == "ambiguous":
            name, res = next(iter(exp["resolution"].items()))
            amb = [r for r in a.get("ambiguousNames", []) if r["queryName"] == name]
            got["candidateIds"] = sorted(c["researcherId"] for c in amb[0]["candidates"]) if amb else None
            check(got["candidateIds"] == res["candidateIds"], "candidate set differs")
            got["identityStatuses"] = sorted({c["identityStatus"] for c in amb[0]["candidates"]}) if amb else None
    elif k == "abstain":
        check(a["abstained"], "did not abstain")
        check(a["abstentionReasons"] == exp["abstentionReasons"], f"reasons {a['abstentionReasons']}")
        check(audit.get("queryPlan") is None, "a plan was recorded")
        check(not ev, "evidence was retrieved")
    else:
        d.append(f"unknown kind {k}")

    # Resolution: every expected RESOLVED name's ID is among the audit's resolved IDs.
    for name, res in (exp.get("resolution") or {}).items():
        if res["status"] == "RESOLVED":
            check(res["candidateIds"][0] in (audit.get("resolvedResearcherIds") or []),
                  f"{name} not resolved to {res['candidateIds'][0]}")
    status = "MISMATCH" if d else ("EXPLAINED" if "explain" in got else "MATCH")
    return status, d, got


def csv_metric_check(all_evidence, load_dir, comm_targets):
    """Every METRIC_RECORD field that is a stored ResearcherMetrics column equals the CSV value.
    Also collects the members of each (communityId, windowId) in `comm_targets` to verify that a
    retrieved member sample is exactly the largest ID-ordered prefix within FIELD_BOUND."""
    members = defaultdict(list)
    want = {}
    for qid, ev in all_evidence.items():
        for e in ev:
            if e["evidenceType"] == "METRIC_RECORD" and "researcherId" in e["fields"] and gwin(e):
                want.setdefault((e["fields"]["researcherId"], gwin(e)), []).append((qid, e))
    d = os.path.join(load_dir, "neptune", "nodes", "ResearcherMetrics")
    checked = fields = 0
    mismatches = []
    found = set()
    for name in sorted(os.listdir(d)):
        if not name.endswith(".csv"):
            continue
        with open(os.path.join(d, name), newline="", encoding="utf-8") as f:
            for row in csv.DictReader(f):
                row = {k.rsplit(":", 1)[0] if not k.startswith(":") else k: v for k, v in row.items()}
                if (row["communityId"], row["windowId"]) in comm_targets:
                    members[(row["communityId"], row["windowId"])].append(row["researcherId"])
                key = (row["researcherId"], row["windowId"])
                if key not in want:
                    continue
                found.add(key)
                for qid, e in want[key]:
                    checked += 1
                    for fname, gv in e["fields"].items():
                        if fname in ("researcherId", "windowId") or fname not in row:
                            continue
                        fields += 1
                        cv = row[fname]
                        ok = (json.loads(gv) == json.loads(cv or "[]")) if fname == "maximumTeamWorkIds" else eq(gv, cv)
                        if not ok:
                            mismatches.append([qid, key[0], key[1], fname, gv, cv])
    missing = sorted(set(want) - found)
    prefix = {}
    for key, (qid, sample) in comm_targets.items():
        ms = sorted(members[key])
        n = len(sample)
        largest = n == len(ms) or len(";".join(ms[: n + 1])) > FIELD_BOUND
        prefix[qid] = {"members": len(ms), "sampleIsPrefix": sample == ms[:n],
                       "sampleIsLargestPrefixWithinBound": largest}
    return {"metricRecordsChecked": checked, "fieldsChecked": fields,
            "mismatches": mismatches, "recordsWithoutCsvRow": [list(m) for m in missing],
            "communitySamplePrefix": prefix}


def stats(xs):
    xs = sorted(xs)
    if not xs:
        return None
    n = len(xs)
    med = xs[n // 2] if n % 2 else (xs[n // 2 - 1] + xs[n // 2]) / 2
    return {"n": n, "min": xs[0], "median": med, "max": xs[-1], "sum": sum(xs)}


def main():
    ap = argparse.ArgumentParser()
    for a in ("--benchmark", "--expected", "--run-dir", "--audit-dir", "--load-dir",
              "--known-answer", "--ka-run-dir", "--ka-audit-dir", "--embedding-ledger", "--out"):
        ap.add_argument(a, required=True)
    ap.add_argument("--price-in", type=float, required=True, help="USD per million input tokens")
    ap.add_argument("--price-out", type=float, required=True, help="USD per million output tokens")
    ap.add_argument("--max-output", type=int, required=True, help="llm.maxOutputTokens.synthesis")
    ap.add_argument("--assumed-output", type=int, required=True, help="assumed typical output tokens")
    args = ap.parse_args()
    if os.path.exists(args.out):
        sys.exit(f"{args.out} exists; choose a fresh output path")

    bench = json.load(open(args.benchmark, encoding="utf-8"))
    script = json.load(open(args.expected, encoding="utf-8"))
    script_exp = {q["id"]: q["expected"] for q in script["questions"]}
    copy_mismatch = [q["id"] for q in bench["questions"] if q["expected"] != script_exp.get(q["id"])]
    checks_ok = script["checksSha256"] == bench["expectedFactsChecksSha256"]

    answers, audits, evidence, headers = load_run(args.run_dir, args.audit_dir)
    per_q = []
    for q in bench["questions"]:
        qid = q["id"]
        a = answers.get(qid)
        au = audits.get(qid)
        if a is None or au is None:
            per_q.append({"id": qid, "category": q["category"], "status": "MISSING"})
            continue
        status, details, got = compare(q, q["expected"], a, au, evidence.get(qid, []))
        hdr = headers.get(qid)
        per_q.append({
            "id": qid, "category": q["category"], "status": status, "details": details,
            "retrieved": got,
            "abstained": a["abstained"], "abstentionReasons": a["abstentionReasons"],
            "claims": {"verified": len(a["verifiedClaims"]), "labelled": len(a["labelledClaims"]),
                       "removed": len(a["removedClaims"])},
            "removedStatuses": sorted({c.get("status", "?") for c in a["removedClaims"]}),
            "audit": {"schemaVersion": au["schemaVersion"], "planned": au.get("queryPlan") is not None,
                      "answerHash": au["answerHash"], "evidenceBundleId": au.get("evidenceBundleId"),
                      "evidenceIds": len(au.get("evidenceIds") or []),
                      "verificationCounts": au["verificationCounts"],
                      "promptVersions": au["promptVersions"], "modelVersions": au["modelVersions"],
                      "tokenCounts": au["tokenCounts"], "stageLatenciesMs": au["stageLatenciesMs"]},
            "bundle": None if hdr is None else {
                "estimatedTokens": int(hdr["estimatedTokens"]), "itemCount": int(hdr["itemCount"]),
                "graphItems": len(hdr.get("graphEvidenceIds") or []),
                "semanticItems": len(hdr.get("semanticEvidenceIds") or []),
                "dropped": len(hdr.get("droppedEvidenceIds") or [])},
        })

    comm_targets = {}
    for r, q in zip(per_q, bench["questions"]):
        if r.get("status") == "EXPLAINED" and "memberSampleIds" in r["retrieved"]:
            e = q["expected"]
            comm_targets[(e["fields"]["communityId"], e["windowId"])] = (r["id"], r["retrieved"]["memberSampleIds"])
    csv_check = csv_metric_check(evidence, args.load_dir, comm_targets)
    for r in per_q:
        p = csv_check["communitySamplePrefix"].get(r["id"])
        if r.get("status") == "EXPLAINED" and not (p and p["sampleIsPrefix"] and p["sampleIsLargestPrefixWithinBound"]):
            r["status"] = "MISMATCH"
            r["details"].append(f"member sample is not the bounded ID-ordered prefix: {p}")
        if p:
            r["retrieved"]["csvPrefixCheck"] = p

    # Token counts and ledgers.
    counts = [json.loads(l) for l in open(os.path.join(args.run_dir, "token-counts.jsonl"), encoding="utf-8")]
    synth = [c for c in counts if c["stage"] == "synthesis"]
    ledger = [json.loads(l) for l in open(os.path.join(args.run_dir, "llm-spend-ledger.jsonl"), encoding="utf-8")]
    emb = [json.loads(l) for l in open(args.embedding_ledger, encoding="utf-8")]

    counted = [c["countedInputTokens"] for c in synth if c["countedInputTokens"] is not None]
    fallback = [c["charsPer35Estimate"] for c in synth if c["countedInputTokens"] is None]
    n = len(synth)
    inp = sum(counted) + sum(fallback)
    retry_extra = 40  # the fixed rejection sentence appended on a retry (upper bound, tokens)
    est = {
        "synthesisCallsExpected": n,
        "synthesisCallsWorstCase": 2 * n,
        "plannerCalls": 0,
        "inputTokensExpected": inp,
        "inputTokensWorstCase": 2 * inp + n * retry_extra,
        "outputTokensAssumed": n * args.assumed_output,
        "outputTokensWorstCase": 2 * n * args.max_output,
        "countedBundles": len(counted),
        "charsPer35FallbackBundles": len(fallback),
    }
    est["dollarsExpected"] = round(est["inputTokensExpected"] * args.price_in / 1e6
                                   + est["outputTokensAssumed"] * args.price_out / 1e6, 6)
    est["dollarsWorstCase"] = round(est["inputTokensWorstCase"] * args.price_in / 1e6
                                    + est["outputTokensWorstCase"] * args.price_out / 1e6, 6)
    est["largestPromptTokens"] = max(counted) if counted else None

    # Latency per stage over the benchmark audits.
    lat = defaultdict(list)
    for au in audits.values():
        for s, v in au["stageLatenciesMs"].items():
            lat[s].append(v)

    # Semantic: known-answer queries (separate run) and the topic questions.
    ka = json.load(open(args.known_answer, encoding="utf-8"))
    ka_answers, ka_audits, ka_evidence, _ = load_run(args.ka_run_dir, args.ka_audit_dir)
    sem_rows = []
    for kq in ka["queries"]:
        qid = "ka-" + kq["id"]
        if qid not in ka_answers:
            sem_rows.append({"id": kq["id"], "documentType": kq["documentType"], "evaluated": False,
                             "reason": "no workflow retrieval mode searches this index (topic-institution-summary)"})
            continue
        ev = [e for e in ka_evidence.get(qid, []) if e["evidenceType"] == "SEMANTIC_CONTEXT"
              and e["fields"].get("documentType") == kq["documentType"]]
        ev.sort(key=lambda e: (-e["semantic"]["score"], e["semantic"]["vectorKey"]))
        ids = [e["fields"]["entityId"] for e in ev]
        rank = ids.index(kq["expectedEntityId"]) + 1 if kq["expectedEntityId"] in ids else None
        sem_rows.append({"id": kq["id"], "documentType": kq["documentType"], "evaluated": True,
                         "rank": rank, "hitAt5": bool(rank and rank <= 5),
                         "reciprocalRank": (1.0 / rank) if rank else 0.0,
                         "top5": ids[:5], "top5Scores": [round(e["semantic"]["score"], 6) for e in ev[:5]],
                         "retrievedOfType": len(ids)})
    ev_rows = [r for r in sem_rows if r["evaluated"]]
    topic_rows = [r for r in per_q if r["category"] == "topic"]
    semantic = {
        "knownAnswer": sem_rows,
        "knownAnswerRecallAt5": sum(r["hitAt5"] for r in ev_rows) / len(ev_rows) if ev_rows else None,
        "knownAnswerMRR": sum(r["reciprocalRank"] for r in ev_rows) / len(ev_rows) if ev_rows else None,
        "topic": [{"id": r["id"], "recallAt5": r["retrieved"].get("recallAt5"),
                   "reciprocalRank": r["retrieved"].get("reciprocalRank")} for r in topic_rows],
    }
    topic_rr = [r["retrieved"].get("reciprocalRank", 0.0) for r in topic_rows]
    topic_rec = [r["retrieved"].get("recallAt5") for r in topic_rows if r["retrieved"].get("recallAt5") is not None]
    semantic["topicRecallAt5"] = sum(topic_rec) / len(topic_rec) if topic_rec else None
    semantic["topicMRR"] = sum(topic_rr) / len(topic_rr) if topic_rr else None

    statuses = defaultdict(int)
    for a in answers.values():
        statuses["VERIFIED"] += len(a["verifiedClaims"])
        statuses["PARTIALLY_SUPPORTED"] += len(a["labelledClaims"])
        for c in a["removedClaims"]:
            statuses[c.get("status", "?")] += 1

    out = {
        "schemaVersion": "benchmark-v1-dry-run-evaluation",
        "expectedCopyMatchesScript": not copy_mismatch, "copyMismatches": copy_mismatch,
        "checksShaMatches": checks_ok,
        "graph": {"questions": per_q,
                  "matched": sum(1 for r in per_q if r["status"] == "MATCH"),
                  "explained": [r["id"] for r in per_q if r["status"] == "EXPLAINED"],
                  "mismatched": [r["id"] for r in per_q if r["status"] not in ("MATCH", "EXPLAINED")],
                  "csvMetricCheck": csv_check},
        "semantic": semantic,
        "verifierStatuses": dict(statuses),
        "audits": {"count": len(audits), "planned": sum(1 for a in audits.values() if a.get("queryPlan")),
                   "unplanned": sum(1 for a in audits.values() if not a.get("queryPlan"))},
        "latencyMsByStage": {s: stats(v) for s, v in sorted(lat.items())},
        "tokenCounts": counts,
        "llmLedger": {"lines": len(ledger),
                      "operations": sorted({l["operation"] for l in ledger}),
                      "costUsd": sum(l["costUsd"] for l in ledger),
                      "cumulativeCalls": ledger[-1]["cumulativeCalls"] if ledger else 0},
        "embeddingLedger": emb,
        "estimateStep7": est,
    }
    os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    with open(args.out, "x", encoding="utf-8") as f:
        json.dump(out, f, indent=2, sort_keys=True, ensure_ascii=False)
        f.write("\n")

    print("expected copy == script output:", not copy_mismatch, "| checks sha matches:", checks_ok)
    print(f"graph: {out['graph']['matched']}/{len(per_q)} MATCH; explained: {out['graph']['explained']}; "
          f"mismatched: {out['graph']['mismatched']}")
    for r in per_q:
        print(f"  {r['id']:<36} {r['status']:<8} abst={r.get('abstained')} {','.join(r.get('abstentionReasons', []))} "
              f"claims={r.get('claims')} bundle={r.get('bundle')}")
        for d in r.get("details", []):
            print("      -", d)
        if r.get("retrieved", {}).get("explain"):
            print("      explained:", r["retrieved"]["explain"], r["retrieved"].get("csvPrefixCheck"))
    c = csv_check
    print(f"CSV check: {c['metricRecordsChecked']} metric records, {c['fieldsChecked']} fields, "
          f"{len(c['mismatches'])} mismatches, {len(c['recordsWithoutCsvRow'])} without CSV row")
    print("semantic known-answer:", json.dumps({k: semantic[k] for k in ("knownAnswerRecallAt5", "knownAnswerMRR")}))
    for r in sem_rows:
        print("  ", json.dumps({k: r[k] for k in r if k in ("id", "documentType", "evaluated", "rank", "reason")}))
    print("semantic topic:", json.dumps(semantic["topic"]), "recall@5", semantic["topicRecallAt5"], "MRR", semantic["topicMRR"])
    print("verifier statuses:", dict(statuses))
    print("audits:", out["audits"])
    print("latency ms by stage:", json.dumps(out["latencyMsByStage"]))
    print("llm ledger:", out["llmLedger"])
    print("embedding ledger:", json.dumps(emb))
    print("estimate step 7:", json.dumps(est))
    print("wrote", args.out)


if __name__ == "__main__":
    main()
