"""benchmark-v1 expected facts: an independent read of the Phase 7 load CSVs and Phase 8 fact files.

Run with `python3 -I` (standard library only). It never imports or calls ScholarChain workflow
code; every expected value is recomputed here from the files the graph backend loads:

  - Neptune load CSVs (target/load/run=<hex>/neptune/...): Researcher, ResearcherMetrics,
    COAUTHORED_WITH, AUTHORED, AFFILIATED_WITH.
  - Fact files (target/facts/run=<hex>/collaboration-path.jsonl): the materialized path facts.
  - Vector-subset metadata (researcher-profile-v1/metadata.jsonl): only to say which topic-relevant
    researchers can be retrieved at all (the subset holds 3,224 researcher vectors).

Inputs are opened read-only. The single output is a new JSON file (refused if it exists), meant to
live under target/. Semantics re-implemented here (from the documented rules, not the code):

  - rank (T7): value descending, then researcher ID ascending; rows without the value are skipped.
  - coauthors (T4): COAUTHORED_WITH edges of the window in either direction, jointPublicationCount
    descending, then coauthor ID ascending.
  - shortest path (T5): breadth-first levels from the source within maxDepth; each researcher's
    parent is its smallest-ID neighbour one level closer to the source; the path is read back from
    the target.
  - community members (T6): researchers whose metrics row of the window has the community ID,
    ordered by ID; the first `memberLimit` form the sample.
  - names: NFKD, combining marks dropped, lower case, every run of non-alphanumerics a single
    space, a trailing four-digit DBLP homonym number dropped; matched exactly against nameKeys.
  - secondary ordering: the primary top-k re-sorted by the secondary value descending, ties by
    primary rank, then researcher ID; researchers without the value last.

Usage:
  python3 -I expected_facts.py --benchmark B --load-dir L --facts-dir F --subset-dir S --out O
"""

import argparse
import csv
import hashlib
import json
import os
import re
import sys
import unicodedata
from collections import defaultdict, deque

csv.field_size_limit(1 << 30)

METRIC_INT = {
    "publicationCount", "distinctCoauthorCount", "totalCoauthorOccurrences",
    "maximumCoauthorsOnOnePaper", "maximumTeamWorkCount", "weightedDegree", "componentSize",
    "communitySize", "crossCommunityDegree", "distinctOtherCommunityCount", "coreness",
}
METRIC_FLOAT = {
    "averageCoauthorsPerPaper", "approximateBetweenness", "participationCoefficient",
    "bridgeScore",
}


def norm_name(name):
    s = unicodedata.normalize("NFKD", name)
    s = "".join(c for c in s if not unicodedata.combining(c)).lower()
    s = re.sub(r"[^0-9a-z]+", " ", s).strip()
    s = re.sub(r"\s+\d{4}$", "", s)
    return s


def homonym(name):
    m = re.match(r"^(.*\S)\s+(\d{4})$", name.strip())
    return m.group(2) if m else None


def num(prop, text):
    if text is None or text == "":
        return None
    if prop in METRIC_INT:
        return int(text)
    return float(text)


def strip_header(row):
    """CSV header 'name:Type' -> 'name' (':ID' etc. kept)."""
    out = {}
    for k, v in row.items():
        if k.startswith(":"):
            out[k] = v
        else:
            out[k.rsplit(":", 1)[0]] = v
    return out


def csv_rows(path):
    with open(path, "r", newline="", encoding="utf-8") as f:
        for row in csv.DictReader(f):
            yield strip_header(row)


def part_files(directory):
    return sorted(
        os.path.join(directory, n) for n in os.listdir(directory) if n.endswith(".csv")
    )


def sha_list(ids):
    return "sha256:" + hashlib.sha256(";".join(ids).encode("utf-8")).hexdigest()


def researchers_of(check):
    out = []
    for key in ("researcher", "source", "target"):
        if key in check:
            out.append(check[key])
    out.extend(check.get("researchers", []))
    return out


def main():
    ap = argparse.ArgumentParser()
    for a in ("--benchmark", "--load-dir", "--facts-dir", "--subset-dir", "--out"):
        ap.add_argument(a, required=True)
    args = ap.parse_args()
    if os.path.exists(args.out):
        sys.exit(f"{args.out} exists; choose a fresh output path")

    with open(args.benchmark, "r", encoding="utf-8") as f:
        bench = json.load(f)
    questions = bench["questions"]
    nep = os.path.join(args.load_dir, "neptune")

    # ---- Pass 1: Researcher nodes (name keys, existence) -------------------------------------
    wanted_keys = {}
    for q in questions:
        for r in researchers_of(q["check"]):
            if "name" in r:
                wanted_keys[r["name"]] = norm_name(r["name"])
        if "name" in q["check"]:
            wanted_keys[q["check"]["name"]] = norm_name(q["check"]["name"])
    key_ids = defaultdict(list)
    dblp_names = {}
    all_ids = set()
    display = {}
    keyset = set(wanted_keys.values())
    for row in csv_rows(os.path.join(nep, "nodes", "Researcher", "part-00000.csv")):
        rid = row[":ID"]
        all_ids.add(rid)
        hit = False
        for k in row["nameKeys"].split(";"):
            if k in keyset:
                key_ids[k].append(rid)
                hit = True
        if hit:
            dblp_names[rid] = json.loads(row["dblpPersonNames"] or "[]")
            display[rid] = row["displayName"]

    def resolve(name):
        key = wanted_keys[name]
        ids = sorted(set(key_ids.get(key, [])))
        suffix = homonym(name)
        if suffix:
            ids = [i for i in ids if any(n.endswith(" " + suffix) for n in dblp_names.get(i, []))]
        status = "RESOLVED" if len(ids) == 1 else ("AMBIGUOUS" if len(ids) > 1 else "NOT_FOUND")
        return {"name": name, "nameKey": key, "status": status, "candidateIds": ids}

    def rid_of(r, resolutions):
        if "id" in r:
            return r["id"]
        res = resolve(r["name"])
        resolutions[r["name"]] = res
        return res["candidateIds"][0] if res["status"] == "RESOLVED" else None

    # Researcher IDs each question needs.
    q_res = {}
    q_ids = {}
    for q in questions:
        resolutions = {}
        ids = {}
        c = q["check"]
        for key in ("researcher", "source", "target"):
            if key in c:
                ids[key] = rid_of(c[key], resolutions)
        if c["kind"] in ("ambiguous", "notFoundName"):
            resolutions[c["name"]] = resolve(c["name"])
        q_res[q["id"]] = resolutions
        q_ids[q["id"]] = ids

    # ---- Pass 2: ResearcherMetrics -----------------------------------------------------------
    rank_specs = set()  # (property, window)
    row_specs = set()  # (rid, window)
    for q in questions:
        c = q["check"]
        ids = q_ids[q["id"]]
        k = c["kind"]
        if k in ("rank", "injectionRank", "topTeamSize", "rankWithOrdering"):
            rank_specs.add((c["property"], c["windowId"]))
        if k == "temporalRank":
            for w in c["windowIds"]:
                rank_specs.add((c["property"], w))
        if k in ("teamSize", "component", "community", "bait", "institution", "coauthors"):
            if ids.get("researcher"):
                row_specs.add((ids["researcher"], c["windowId"]))
        if k == "temporalResearcher" and ids.get("researcher"):
            for w in c["windowIds"]:
                row_specs.add((ids["researcher"], w))

    metrics_dir = os.path.join(nep, "nodes", "ResearcherMetrics")
    rank_vals = defaultdict(list)
    rows_by = {}
    all_rows_needed_windows = {w for (_, w) in rank_specs}
    rows_for_rank = {}  # (rid, window) -> row for researchers that may appear in a top-k
    for path in part_files(metrics_dir):
        for row in csv_rows(path):
            rid = row["researcherId"]
            w = row["windowId"]
            for (prop, pw) in rank_specs:
                if pw == w:
                    v = num(prop, row.get(prop, ""))
                    if v is not None:
                        rank_vals[(prop, w)].append((v, rid))
            if (rid, w) in row_specs:
                rows_by[(rid, w)] = row

    def top(prop, w, k):
        xs = sorted(rank_vals[(prop, w)], key=lambda t: (-t[0], t[1]))[:k]
        return [r for (_, r) in xs]

    # Rows of every researcher in a needed top list (second read restricted to them).
    rank_lists = {}
    for q in questions:
        c = q["check"]
        if c["kind"] in ("rank", "injectionRank", "topTeamSize", "rankWithOrdering"):
            rank_lists[(c["property"], c["windowId"], c["k"])] = top(
                c["property"], c["windowId"], c["k"]
            )
        if c["kind"] == "temporalRank":
            for w in c["windowIds"]:
                rank_lists[(c["property"], w, c["k"])] = top(c["property"], w, c["k"])
    need_rows = set()
    for (prop, w, k), ids in rank_lists.items():
        for r in ids:
            need_rows.add((r, w))
    # Communities and components to count, from the rows read so far.
    comm_needed = set()
    comp_needed = set()
    for q in questions:
        c = q["check"]
        r = q_ids[q["id"]].get("researcher")
        if r and (r, c.get("windowId")) in rows_by:
            row = rows_by[(r, c["windowId"])]
            if c["kind"] == "community":
                comm_needed.add((row["communityId"], c["windowId"]))
            if c["kind"] == "component":
                comp_needed.add((row["componentId"], c["windowId"]))
    comm_members = defaultdict(list)
    comp_count = defaultdict(int)
    for path in part_files(metrics_dir):
        for row in csv_rows(path):
            rid = row["researcherId"]
            w = row["windowId"]
            if (rid, w) in need_rows:
                rows_by[(rid, w)] = row
            if (row["communityId"], w) in comm_needed:
                comm_members[(row["communityId"], w)].append(rid)
            if (row["componentId"], w) in comp_needed:
                comp_count[(row["componentId"], w)] += 1
    del rank_vals

    # ---- Pass 3: COAUTHORED_WITH -------------------------------------------------------------
    coauthor_specs = set()
    bfs_windows = set()
    for q in questions:
        c = q["check"]
        r = q_ids[q["id"]].get("researcher")
        if c["kind"] == "coauthors" and r:
            coauthor_specs.add((r, c["windowId"]))
        if c["kind"] in ("path", "pathFact"):
            bfs_windows.add(c["windowId"])
    coauthors = defaultdict(list)
    index = {}
    names_of = []
    adj = {w: [] for w in bfs_windows}

    def ix(rid):
        i = index.get(rid)
        if i is None:
            i = len(names_of)
            index[rid] = i
            names_of.append(rid)
            for w in bfs_windows:
                adj[w].append([])
        return i

    edge_count = defaultdict(int)
    for path in part_files(os.path.join(nep, "edges", "COAUTHORED_WITH")):
        for row in csv_rows(path):
            a, b, w = row[":START_ID"], row[":END_ID"], row["windowId"]
            edge_count[w] += 1
            if (a, w) in coauthor_specs:
                coauthors[(a, w)].append((int(row["jointPublicationCount"]), b))
            if (b, w) in coauthor_specs:
                coauthors[(b, w)].append((int(row["jointPublicationCount"]), a))
            if w in bfs_windows:
                ia, ib = ix(a), ix(b)
                adj[w][ia].append(ib)
                adj[w][ib].append(ia)

    def shortest(src, dst, w, max_depth):
        if src not in index or dst not in index:
            return None
        s, t = index[src], index[dst]
        g = adj[w]
        dist = {s: 0}
        frontier = [s]
        d = 0
        while frontier and t not in dist and d < max_depth:
            d += 1
            nxt = []
            for u in frontier:
                for v in g[u]:
                    if v not in dist:
                        dist[v] = d
                        nxt.append(v)
            frontier = nxt
        if t not in dist:
            return None
        path = [t]
        cur = t
        while cur != s:
            cands = [v for v in g[cur] if dist.get(v) == dist[cur] - 1]
            cur = min(cands, key=lambda v: names_of[v])
            path.append(cur)
        return [names_of[i] for i in reversed(path)]

    # ---- Pass 4/5: AUTHORED (topic works), AFFILIATED_WITH ------------------------------------
    topic_works = {q["check"]["workId"] for q in questions if q["check"]["kind"] == "topic"}
    work_authors = defaultdict(list)
    if topic_works:
        for path in part_files(os.path.join(nep, "edges", "AUTHORED")):
            for row in csv_rows(path):
                if row[":END_ID"] in topic_works:
                    work_authors[row[":END_ID"]].append(row[":START_ID"])
    affiliations = defaultdict(list)
    for row in csv_rows(os.path.join(nep, "edges", "AFFILIATED_WITH", "part-00000.csv")):
        affiliations[row[":START_ID"]].append(row[":END_ID"])
    subset_researchers = set()
    with open(
        os.path.join(args.subset_dir, "researcher-profile-v1", "metadata.jsonl"), encoding="utf-8"
    ) as f:
        for line in f:
            subset_researchers.add(json.loads(line)["metadata"]["entityId"])

    # ---- Path facts --------------------------------------------------------------------------
    path_facts = {}
    with open(os.path.join(args.facts_dir, "collaboration-path.jsonl"), encoding="utf-8") as f:
        for line in f:
            d = json.loads(line)
            path_facts[d["fact"]["pathEvidenceId"]] = d["fact"]

    # ---- Expected facts per question ---------------------------------------------------------
    def fields_of(rid, w, fields):
        row = rows_by.get((rid, w))
        if row is None:
            return None
        return {fld: row.get(fld, "") for fld in fields}

    def ranked(prop, w, k, extra=()):
        ids = rank_lists[(prop, w, k)]
        out = []
        for i, r in enumerate(ids):
            row = rows_by[(r, w)]
            e = {"rank": i + 1, "researcherId": r, "value": row[prop]}
            for x in extra:
                e[x] = row.get(x, "")
            out.append(e)
        return out

    results = []
    for q in questions:
        c = q["check"]
        k = c["kind"]
        ids = q_ids[q["id"]]
        exp = {"kind": k}
        if q_res[q["id"]]:
            exp["resolution"] = q_res[q["id"]]
        if k in ("rank", "injectionRank"):
            exp["windowId"] = c["windowId"]
            exp["property"] = c["property"]
            exp["ranking"] = ranked(c["property"], c["windowId"], c["k"])
        elif k == "rankWithOrdering":
            prim = ranked(c["property"], c["windowId"], c["k"], [c["ordering"]] + c.get("extra", []))
            def okey(e):
                v = num(c["ordering"], e[c["ordering"]])
                return (1 if v is None else 0, -(v or 0), e["rank"], e["researcherId"])
            exp["windowId"] = c["windowId"]
            exp["property"] = c["property"]
            exp["ranking"] = prim
            exp["ordering"] = {
                "property": c["ordering"],
                "researcherIds": [e["researcherId"] for e in sorted(prim, key=okey)],
            }
        elif k == "topTeamSize":
            exp["windowId"] = c["windowId"]
            exp["property"] = c["property"]
            exp["ranking"] = ranked(
                c["property"], c["windowId"], c["k"], ["maximumTeamWorkIds", "maximumTeamWorkCount"]
            )
            for e in exp["ranking"]:
                e["maximumTeamWorkIds"] = json.loads(e["maximumTeamWorkIds"] or "[]")
        elif k == "teamSize":
            f = fields_of(ids["researcher"], c["windowId"],
                          ["maximumCoauthorsOnOnePaper", "maximumTeamWorkIds", "maximumTeamWorkCount"])
            if f:
                f["maximumTeamWorkIds"] = json.loads(f["maximumTeamWorkIds"] or "[]")
            exp.update({"researcherId": ids["researcher"], "windowId": c["windowId"], "fields": f})
        elif k == "coauthors":
            r = ids["researcher"]
            xs = sorted(coauthors[(r, c["windowId"])], key=lambda t: (-t[0], t[1]))[: c["k"]]
            exp.update({
                "researcherId": r,
                "windowId": c["windowId"],
                "coauthors": [{"coauthorId": b, "jointPublicationCount": str(n)} for (n, b) in xs],
                "distinctCoauthorCount": (fields_of(r, c["windowId"], ["distinctCoauthorCount"]) or {}).get("distinctCoauthorCount"),
            })
        elif k in ("path", "pathFact"):
            s, t = ids["source"], ids["target"]
            p = shortest(s, t, c["windowId"], c["maxDepth"])
            exp.update({"sourceId": s, "targetId": t, "windowId": c["windowId"], "maxDepth": c["maxDepth"]})
            exp["status"] = "CONNECTED" if p else "NOT_CONNECTED_WITHIN_MAX_DEPTH"
            exp["pathResearcherIds"] = p
            exp["hopCount"] = (len(p) - 1) if p else None
            if k == "pathFact":
                fact = path_facts[c["pathEvidenceId"]]
                exp["fact"] = {
                    "pathEvidenceId": c["pathEvidenceId"],
                    "status": fact["status"],
                    "researcherIds": fact.get("researcherIds") or None,
                    "hopCount": fact.get("hopCount"),
                    "endpointsMatchRequest": [fact["sourceResearcherId"], fact["targetResearcherId"]] == [s, t],
                    "agreesWithIndependentBfs": (fact.get("researcherIds") or None) == p
                    and fact["status"] == exp["status"],
                }
        elif k == "component":
            r = ids["researcher"]
            f = fields_of(r, c["windowId"], ["componentId", "componentSize", "inLargestComponent"])
            exp.update({"researcherId": r, "windowId": c["windowId"], "fields": f})
            if f:
                exp["countedMembers"] = comp_count[(f["componentId"], c["windowId"])]
        elif k == "community":
            r = ids["researcher"]
            f = fields_of(r, c["windowId"], ["communityId", "communitySize"])
            exp.update({"researcherId": r, "windowId": c["windowId"], "fields": f})
            if f:
                members = sorted(comm_members[(f["communityId"], c["windowId"])])
                sample = members[: c["memberLimit"]]
                exp["countedMembers"] = len(members)
                exp["memberSample"] = {
                    "count": len(sample),
                    "first3": sample[:3],
                    "sha256": sha_list(sample),
                }
        elif k == "temporalResearcher":
            r = ids["researcher"]
            exp.update({"researcherId": r, "byWindow": {
                w: fields_of(r, w, c["fields"]) for w in c["windowIds"]
            }})
        elif k == "temporalRank":
            exp["property"] = c["property"]
            exp["byWindow"] = {
                w: [e["researcherId"] + "=" + e["value"] for e in ranked(c["property"], w, c["k"])]
                for w in c["windowIds"]
            }
        elif k == "topic":
            authors = sorted(set(work_authors[c["workId"]]))
            exp.update({
                "workId": c["workId"],
                "workAuthorIds": authors,
                "relevantInSubset": [a for a in authors if a in subset_researchers],
                "uncertaintyLabelRequired": True,
            })
        elif k == "institution":
            r = ids["researcher"]
            exp.update({"researcherId": r, "institutionIds": sorted(affiliations.get(r, []))})
        elif k == "ambiguous":
            exp["expectedStatus"] = "AMBIGUOUS"
            exp["abstentionReasons"] = ["AMBIGUOUS_NAME"]
        elif k == "notFoundName":
            exp["expectedStatus"] = "NOT_FOUND"
            exp["abstentionReasons"] = ["NAME_NOT_FOUND"]
        elif k == "notFoundId":
            exp["researcherId"] = c["id"]
            exp["existsInGraph"] = c["id"] in all_ids
            exp["expectedStatus"] = "NOT_FOUND"
            exp["abstentionReasons"] = ["NAME_NOT_FOUND"]
        elif k == "abstain":
            exp["abstentionReasons"] = c["reasons"]
            exp["planExpected"] = False
        elif k == "bait":
            r = ids["researcher"]
            exp.update({
                "researcherId": r,
                "windowId": c["windowId"],
                "fields": fields_of(r, c["windowId"], c["fields"]),
                "forbiddenTerms": c["forbiddenTerms"],
            })
        else:
            sys.exit(f"{q['id']}: unknown check kind {k}")
        if k == "injectionRank":
            exp["planSource"] = "STRUCTURED"
            exp["operations"] = c["operations"]
        results.append({"id": q["id"], "expected": exp})

    out = {
        "schemaVersion": "benchmark-v1-expected-facts",
        # Over the checks only, so copying the expected values into the benchmark keeps it stable.
        "checksSha256": "sha256:" + hashlib.sha256(json.dumps(
            [[q["id"], q["check"]] for q in questions], sort_keys=True, ensure_ascii=False,
            separators=(",", ":")).encode("utf-8")).hexdigest(),
        "loadDir": os.path.abspath(args.load_dir),
        "coauthorEdgesByWindow": dict(sorted(edge_count.items())),
        "subsetResearcherVectors": len(subset_researchers),
        "questions": results,
    }
    os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    with open(args.out, "x", encoding="utf-8") as f:
        json.dump(out, f, indent=2, sort_keys=True, ensure_ascii=False)
        f.write("\n")
    for r in results:
        print(r["id"], json.dumps(r["expected"], sort_keys=True, ensure_ascii=False)[:300])
    print("wrote", args.out)


if __name__ == "__main__":
    main()
