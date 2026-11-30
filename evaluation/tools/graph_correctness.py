#!/usr/bin/env python3
"""Group 2 (Phase 16): graph correctness on the Phase 7 load files (neptune-load-v2).

Owner: experiment-engineer. Standard library only. Reads the load files read-only and streams
every CSV row by row; memory holds node IDs as small integers plus one work set per researcher.

Commands:
  collect      checks referential integrity, duplicates, orphans, coauthor-edge support against
               AUTHORED, degree agreement with ResearcherMetrics, and traces a seeded random
               sample of COAUTHORED_WITH edges to their works (raw output, written once).
  spark-tests  lists the Spark known-graph test cases (names from the test sources) and their
               pass/fail lines from an observed sbt log (raw output, written once).
  derive       turns graph-checks.json into the summary table (derived CSV, written once).

Example:
  python3 evaluation/tools/graph_correctness.py collect \
      --load-dir target/load-v2/run=<hex> --out-dir evaluation/raw/group-2 --sample 20 --seed 16
"""

from __future__ import annotations

import argparse
import csv
import json
import os
import random
import re
import sys
from collections import Counter, defaultdict

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import common  # noqa: E402

REPO = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))

NODE_ORDER = ["Institution", "Topic", "Venue", "Researcher", "Work", "ResearcherMetrics"]
EDGE_ORDER = ["AUTHORED", "PUBLISHED_IN", "AFFILIATED_WITH", "HAS_METRICS", "HAS_TOPIC", "COAUTHORED_WITH"]
EDGE_ENDPOINTS = {
    "AUTHORED": ("Researcher", "Work"),
    "PUBLISHED_IN": ("Work", "Venue"),
    "AFFILIATED_WITH": ("Researcher", "Institution"),
    "HAS_METRICS": ("Researcher", "ResearcherMetrics"),
    "HAS_TOPIC": (None, "Topic"),
    "COAUTHORED_WITH": ("Researcher", "Researcher"),
}
EXAMPLES = 10  # at most this many example IDs per failure class
EMPTY = frozenset()


def open_csv(path):
    f = open(path, newline="", encoding="utf-8")
    r = csv.reader(f)
    header = [common.strip_type(h) for h in next(r)]
    return f, r, {h: i for i, h in enumerate(header)}


def manifest_files(load_dir):
    man_path = os.path.join(load_dir, "load-files-manifest.json")
    man = common.read_json(man_path)
    base = os.path.dirname(os.path.abspath(load_dir))
    by_element = defaultdict(list)
    for e in man["files"]:
        e = dict(e)
        e["abs"] = os.path.join(base, e["path"])
        by_element[e["element"]].append(e)
    for v in by_element.values():
        v.sort(key=lambda e: e["path"])
    return man, man_path, by_element


def add_example(store, key, value):
    lst = store.setdefault(key, [])
    if len(lst) < EXAMPLES:
        lst.append(value)


def parse_year(text):
    text = (text or "").strip()
    return int(text) if text else None


def collect(args):
    started = common.utc_now()
    load_dir = os.path.abspath(args.load_dir)
    man, man_path, files = manifest_files(load_dir)
    graph_run = man["graphRunId"]
    out_checks = os.path.join(args.out_dir, "graph-checks.json")
    out_sample = os.path.join(args.out_dir, "provenance-sample.json")
    common.refuse_existing(out_checks)
    common.refuse_existing(out_sample)

    file_checks = []
    examples = {}
    # ---- nodes -------------------------------------------------------------------------------
    node_label = {}        # id -> label
    idx = {}               # researcher id -> int
    rid_list = []
    work_idx = {}          # work id -> int
    work_year = []
    work_venue = []
    venue_ids = set()
    inst_ids = set()
    topic_ids = set()
    metrics_info = {}      # metrics id -> (researcher int or -1, window id)
    metrics_values = {}    # (researcher int, window) -> (distinctCoauthorCount, weightedDegree)
    windows = {}           # window id -> (start, end)
    window_conflicts = []
    nodes = {}
    for label in NODE_ORDER:
        st = Counter()
        for fe in files.get(label, []):
            f, r, h = open_csv(fe["abs"])
            n = 0
            with f:
                for row in r:
                    n += 1
                    nid = row[h[":ID"]]
                    st["rows"] += 1
                    if row[h[":LABEL"]] != label:
                        st["wrongLabelColumn"] += 1
                    if nid in node_label:
                        if node_label[nid] == label:
                            st["duplicateIdSameLabel"] += 1
                            add_example(examples, f"duplicateNodeId:{label}", nid)
                        else:
                            st["duplicateIdOtherLabel"] += 1
                            add_example(examples, f"crossLabelNodeId:{label}", nid)
                        continue
                    node_label[nid] = label
                    if label == "Venue":
                        venue_ids.add(nid)
                    elif label == "Institution":
                        inst_ids.add(nid)
                    elif label == "Topic":
                        topic_ids.add(nid)
                    elif label == "Researcher":
                        idx[nid] = len(rid_list)
                        rid_list.append(nid)
                        if row[h["graphRunId"]] != graph_run:
                            st["graphRunIdMismatch"] += 1
                        st["identityStatus=" + row[h["identityStatus"]]] += 1
                        st["mergeStatus=" + row[h["mergeStatus"]]] += 1
                        if not row[h["externalIds"]] or row[h["externalIds"]] == "[]":
                            st["noExternalIds"] += 1
                    elif label == "Work":
                        work_idx[nid] = len(work_year)
                        y = parse_year(row[h["year"]])
                        work_year.append(y)
                        v = row[h["venueId"]]
                        work_venue.append(v)
                        if y is None:
                            st["noYear"] += 1
                        if not row[h["doi"]] and not row[h["dblpKey"]]:
                            st["noDoiAndNoDblpKey"] += 1
                            add_example(examples, "workWithoutSourceKey", nid)
                        if not row[h["dblpKey"]]:
                            st["noDblpKey"] += 1
                        if v and v not in venue_ids:
                            st["venueIdNotAVenueNode"] += 1
                            add_example(examples, "workVenueMissing", nid)
                        if not v:
                            st["noVenueId"] += 1
                    elif label == "ResearcherMetrics":
                        rid = row[h["researcherId"]]
                        w = row[h["windowId"]]
                        bounds = (int(row[h["windowStartYear"]]), int(row[h["windowEndYear"]]))
                        if w not in windows:
                            windows[w] = bounds
                        elif windows[w] != bounds:
                            window_conflicts.append([w, list(windows[w]), list(bounds)])
                        ri = idx.get(rid, -1)
                        if ri < 0:
                            st["researcherIdNotAResearcher"] += 1
                            add_example(examples, "metricsResearcherMissing", nid)
                        key = (ri, w)
                        if ri >= 0 and key in metrics_values:
                            st["duplicateResearcherWindow"] += 1
                            add_example(examples, "metricsDuplicateResearcherWindow", nid)
                        metrics_info[nid] = (ri, w)
                        if ri >= 0:
                            metrics_values[key] = (
                                int(row[h["distinctCoauthorCount"]]),
                                int(row[h["weightedDegree"]]),
                            )
                        if row[h["graphRunId"]] != graph_run:
                            st["graphRunIdMismatch"] += 1
            file_checks.append(_file_check(fe, n, args.verify_sha256))
        nodes[label] = dict(st)

    # ---- edges -------------------------------------------------------------------------------
    edge_ids = set()
    researcher_works = defaultdict(set)
    authored_r = set()
    authored_w = set()
    venue_with_pub = set()
    work_with_pub = set()
    inst_with_aff = set()
    metrics_with_hm = set()
    researcher_with_hm = set()
    researcher_in_coauthor = set()
    edges = {}
    support = Counter()
    degree = Counter()     # (researcher int, window) -> distinct partners
    weight = Counter()     # (researcher int, window) -> sum of jointPublicationCount
    window_code = {}
    coauthor_keys = set()
    reservoir = []
    rng = random.Random(args.seed)
    seen_coauthor = 0
    cache = {m: (it.get("researcherId"), it.get("workId")) for m, it in read_entity_links(files).items()}
    cache_matched = set()
    for etype in EDGE_ORDER:
        st = Counter()
        want_s, want_e = EDGE_ENDPOINTS[etype]
        pair_seen = set()
        for fe in files.get(etype, []):
            f, r, h = open_csv(fe["abs"])
            n = 0
            with f:
                for row in r:
                    n += 1
                    st["rows"] += 1
                    eid = row[h[":ID"]]
                    s, e = row[h[":START_ID"]], row[h[":END_ID"]]
                    if row[h[":TYPE"]] != etype:
                        st["wrongTypeColumn"] += 1
                    if eid in edge_ids:
                        st["duplicateEdgeId"] += 1
                        add_example(examples, f"duplicateEdgeId:{etype}", eid)
                    else:
                        edge_ids.add(eid)
                    sl, el = node_label.get(s), node_label.get(e)
                    if sl is None:
                        st["startMissing"] += 1
                        add_example(examples, f"startMissing:{etype}", eid)
                    elif want_s and sl != want_s:
                        st["startWrongLabel"] += 1
                        add_example(examples, f"startWrongLabel:{etype}", eid)
                    if el is None:
                        st["endMissing"] += 1
                        add_example(examples, f"endMissing:{etype}", eid)
                    elif el != want_e:
                        st["endWrongLabel"] += 1
                        add_example(examples, f"endWrongLabel:{etype}", eid)
                    if etype == "AUTHORED":
                        ri, wi = idx.get(s), work_idx.get(e)
                        if ri is not None and wi is not None:
                            if wi in researcher_works[ri]:
                                st["duplicateResearcherWorkPair"] += 1
                                add_example(examples, "duplicateAuthoredPair", eid)
                            researcher_works[ri].add(wi)
                            authored_r.add(ri)
                            authored_w.add(wi)
                        st["matchOutcome=" + row[h["matchOutcome"]]] += 1
                        mid = row[h["mentionId"]]
                        if not mid:
                            st["noMentionId"] += 1
                        link = cache.get(mid)
                        if link is not None:
                            cache_matched.add(mid)
                            st["mentionWithEntityLinkItem"] += 1
                            if link == (s, e):
                                st["entityLinkAgrees"] += 1
                            else:
                                add_example(examples, "entityLinkDisagrees", eid)
                    elif etype == "PUBLISHED_IN":
                        wi = work_idx.get(s)
                        if wi is not None:
                            if wi in work_with_pub:
                                st["workWithTwoVenues"] += 1
                            work_with_pub.add(wi)
                            if work_venue[wi] != e:
                                st["venueDiffersFromWorkVenueId"] += 1
                                add_example(examples, "publishedInVenueMismatch", eid)
                        venue_with_pub.add(e)
                    elif etype == "AFFILIATED_WITH":
                        inst_with_aff.add(e)
                    elif etype == "HAS_METRICS":
                        info = metrics_info.get(e)
                        metrics_with_hm.add(e)
                        ri = idx.get(s)
                        if ri is not None:
                            researcher_with_hm.add(ri)
                        if info is not None:
                            if info[0] != ri:
                                st["metricsResearcherDiffers"] += 1
                                add_example(examples, "hasMetricsResearcherMismatch", eid)
                            if info[1] != row[h["windowId"]]:
                                st["metricsWindowDiffers"] += 1
                                add_example(examples, "hasMetricsWindowMismatch", eid)
                        if (s, e) in pair_seen:
                            st["duplicatePair"] += 1
                        pair_seen.add((s, e))
                    elif etype == "COAUTHORED_WITH":
                        seen_coauthor += 1
                        w = row[h["windowId"]]
                        ui, vi = idx.get(s), idx.get(e)
                        if s == e:
                            st["selfLoop"] += 1
                            add_example(examples, "coauthorSelfLoop", eid)
                        if s > e:
                            st["nonCanonicalOrder"] += 1
                        if ui is None or vi is None:
                            continue
                        researcher_in_coauthor.add(ui)
                        researcher_in_coauthor.add(vi)
                        wc = window_code.setdefault(w, len(window_code))
                        a, b = (ui, vi) if ui < vi else (vi, ui)
                        key = (a * (1 << 20) + b) * 16 + wc
                        if key in coauthor_keys:
                            st["duplicatePairInWindow"] += 1
                            add_example(examples, "coauthorDuplicatePairInWindow", eid)
                        coauthor_keys.add(key)
                        jpc = int(row[h["jointPublicationCount"]])
                        first = int(row[h["firstCollaborationYear"]])
                        last = int(row[h["lastCollaborationYear"]])
                        reps = json.loads(row[h["representativeWorkIds"]] or "[]")
                        src = int(row[h["supportRowCount"]])
                        bounds = windows.get(w)
                        if bounds is None:
                            support["windowUnknown"] += 1
                            add_example(examples, "coauthorWindowUnknown", eid)
                            continue
                        lo, hi = bounds
                        shared = [
                            wi for wi in researcher_works.get(ui, EMPTY) & researcher_works.get(vi, EMPTY)
                            if work_year[wi] is not None and lo <= work_year[wi] <= hi
                        ]
                        support["edges"] += 1
                        if shared:
                            support["supportedBySharedWork"] += 1
                        else:
                            add_example(examples, "coauthorUnsupported", eid)
                        if len(shared) == jpc:
                            support["jointCountEqualsSharedWorks"] += 1
                        else:
                            add_example(examples, "coauthorCountDiffers", eid)
                            support["jointCountDiffersBy=" + _bucket(len(shared) - jpc)] += 1
                        years = [work_year[wi] for wi in shared]
                        if years and min(years) == first and max(years) == last:
                            support["yearsEqualSharedWorks"] += 1
                        elif shared:
                            add_example(examples, "coauthorYearsDiffer", eid)
                        rep_idx = [work_idx.get(x) for x in reps]
                        if reps and all(x is not None for x in rep_idx):
                            support["representativeWorksAllExist"] += 1
                        shared_set = set(shared)
                        if reps and all(x is not None and x in shared_set for x in rep_idx):
                            support["representativeWorksAllShared"] += 1
                        elif reps:
                            add_example(examples, "coauthorRepresentativeNotShared", eid)
                        if not reps:
                            support["noRepresentativeWorks"] += 1
                        if len(reps) <= jpc:
                            support["representativeCountAtMostJoint"] += 1
                        if src == jpc:
                            support["supportRowCountEqualsJoint"] += 1
                        if not (first <= last and lo <= first and last <= hi):
                            support["yearsOutsideWindow"] += 1
                            add_example(examples, "coauthorYearsOutsideWindow", eid)
                        degree[(ui, w)] += 1
                        degree[(vi, w)] += 1
                        weight[(ui, w)] += jpc
                        weight[(vi, w)] += jpc
                        item = {
                            "edgeId": eid, "startId": s, "endId": e, "windowId": w,
                            "jointPublicationCount": jpc, "firstCollaborationYear": first,
                            "lastCollaborationYear": last, "representativeWorkIds": reps,
                            "supportRowCount": src,
                        }
                        k = support["edges"] - 1
                        if k < args.sample:
                            reservoir.append(item)
                        else:
                            j = rng.randrange(k + 1)
                            if j < args.sample:
                                reservoir[j] = item
            file_checks.append(_file_check(fe, n, args.verify_sha256))
        edges[etype] = dict(st)

    # ---- orphans and degree agreement --------------------------------------------------------
    n_res = len(rid_list)
    orphans = {
        "researcherWithoutAuthored": n_res - len(authored_r),
        "researcherWithoutCoauthorEdge": n_res - len(researcher_in_coauthor),
        "researcherWithoutHasMetrics": n_res - len(researcher_with_hm),
        "workWithoutAuthored": len(work_year) - len(authored_w),
        "workWithVenueIdWithoutPublishedIn": sum(
            1 for i, v in enumerate(work_venue) if v and i not in work_with_pub
        ),
        "venueWithoutPublishedIn": len(venue_ids - venue_with_pub),
        "institutionWithoutAffiliatedWith": len(inst_ids - inst_with_aff),
        "researcherMetricsWithoutHasMetrics": len(set(metrics_info) - metrics_with_hm),
        "topicNodes": len(topic_ids),
    }
    deg = Counter()
    for key, (dcc, wd) in metrics_values.items():
        deg["metricsRows"] += 1
        d, wt = degree.get(key, 0), weight.get(key, 0)
        if d == dcc:
            deg["distinctCoauthorCountEqualsEdgeDegree"] += 1
        else:
            add_example(examples, "degreeDiffers", f"{rid_list[key[0]]}|{key[1]}|metrics={dcc}|edges={d}")
        if wt == wd:
            deg["weightedDegreeEqualsEdgeWeightSum"] += 1
        else:
            add_example(examples, "weightDiffers", f"{rid_list[key[0]]}|{key[1]}|metrics={wd}|edges={wt}")
    edge_keys_without_metrics = sum(1 for key in degree if key not in metrics_values)
    deg["researcherWindowsWithEdgesButNoMetricsRow"] = edge_keys_without_metrics
    entity_links = {"items": len(cache), "itemsMatchingAnAuthoredMention": len(cache_matched),
                    "itemsWithoutAuthoredMention": len(cache) - len(cache_matched)}

    finished = common.utc_now()
    checks = {
        "schemaVersion": "phase16-graph-checks-v1",
        "tool": "evaluation/tools/graph_correctness.py collect",
        "startedAt": started,
        "finishedAt": finished,
        "git": common.git_state(REPO),
        "graphRunId": graph_run,
        "loadDir": common.repo_relative(load_dir, REPO),
        "loadManifest": {"path": common.repo_relative(man_path, REPO), "sha256": common.sha256_file(man_path),
                         "contractVersions": man.get("contractVersions")},
        "sampleSize": args.sample,
        "seed": args.seed,
        "windows": {w: list(b) for w, b in sorted(windows.items())},
        "windowBoundConflicts": window_conflicts,
        "files": file_checks,
        "nodes": nodes,
        "edges": edges,
        "orphans": orphans,
        "coauthorSupport": dict(support),
        "degreeAgreement": dict(deg),
        "entityLinkCache": entity_links,
        "examples": examples,
        "definitions": {
            "supportedBySharedWork": "COAUTHORED_WITH edge whose two endpoints both have an AUTHORED edge to at least one Work whose year lies in the edge's window",
            "jointCountEqualsSharedWorks": "jointPublicationCount equals the number of such shared works",
            "yearsEqualSharedWorks": "first/lastCollaborationYear equal the min/max year of the shared works",
            "orphan": "node with no incident relationship of the named type in the load files",
            "duplicatePairInWindow": "two COAUTHORED_WITH rows for the same unordered researcher pair and window",
            "degreeAgreement": "ResearcherMetrics distinctCoauthorCount (weightedDegree) equals the number of COAUTHORED_WITH edges (sum of jointPublicationCount) at that researcher in that window",
            "yearlessWorks": "works without a year support no edge in any window (Spark rule, CoauthorBreadthSuite)",
        },
    }
    sample = trace_sample(reservoir, files, idx, args, graph_run)
    common.write_json(out_checks, checks)
    common.write_json(out_sample, sample)
    print(f"wrote {out_checks} and {out_sample}")
    print(json.dumps({"coauthorSupport": checks["coauthorSupport"], "orphans": orphans,
                      "degreeAgreement": checks["degreeAgreement"]}, indent=1))


def _bucket(diff):
    if diff == 0:
        return "0"
    if abs(diff) <= 2:
        return f"{diff:+d}"
    return "<-2" if diff < 0 else ">+2"


def _file_check(fe, counted, verify_sha):
    out = {"path": fe["path"], "element": fe["element"], "manifestRowCount": fe["rowCount"],
           "countedRows": counted, "rowCountMatches": fe["rowCount"] == counted}
    if verify_sha:
        sha = common.sha256_file(fe["abs"])
        out["sha256Matches"] = sha == fe["sha256"]
    return out


def read_entity_links(files):
    """mentionId -> plain EntityLinkCache item (DynamoDB JSON lines)."""
    out = {}
    for fe in files.get("EntityLinkCache", []):
        with open(fe["abs"], encoding="utf-8") as f:
            for line in f:
                if '"mentionId"' not in line:
                    continue
                item = json.loads(line)["Item"]
                mid = item.get("mentionId", {}).get("S")
                if mid:
                    out[mid] = {k: next(iter(v.values())) for k, v in item.items()}
    return out


def trace_sample(reservoir, files, idx, args, graph_run):
    """Traces each sampled edge: endpoints -> Researcher rows; representative works -> Work rows;
    AUTHORED rows of both endpoints to those works; AUTHORED mention IDs -> EntityLinkCache items."""
    reservoir = sorted(reservoir, key=lambda x: x["edgeId"])
    want_r = {x["startId"] for x in reservoir} | {x["endId"] for x in reservoir}
    want_w = {w for x in reservoir for w in x["representativeWorkIds"]}
    researchers, works, authored = {}, {}, defaultdict(list)
    for fe in files.get("Researcher", []):
        f, r, h = open_csv(fe["abs"])
        with f:
            for row in r:
                if row[h[":ID"]] in want_r:
                    researchers[row[h[":ID"]]] = {
                        "displayName": row[h["displayName"]], "externalIds": json.loads(row[h["externalIds"]] or "[]"),
                        "identityStatus": row[h["identityStatus"]], "mergeStatus": row[h["mergeStatus"]],
                        "graphRunId": row[h["graphRunId"]],
                    }
    for fe in files.get("Work", []):
        f, r, h = open_csv(fe["abs"])
        with f:
            for row in r:
                if row[h[":ID"]] in want_w:
                    works[row[h[":ID"]]] = {
                        "title": row[h["title"]], "year": parse_year(row[h["year"]]),
                        "venueId": row[h["venueId"]], "doi": row[h["doi"]], "dblpKey": row[h["dblpKey"]],
                    }
    for fe in files.get("AUTHORED", []):
        f, r, h = open_csv(fe["abs"])
        with f:
            for row in r:
                s, e = row[h[":START_ID"]], row[h[":END_ID"]]
                if s in want_r and e in want_w:
                    authored[(s, e)].append({
                        "relId": row[h[":ID"]], "authorPosition": int(row[h["authorPosition"]]),
                        "mentionId": row[h["mentionId"]], "matchConfidence": float(row[h["matchConfidence"]]),
                        "matchOutcome": row[h["matchOutcome"]],
                    })
    want_m = {a["mentionId"] for lst in authored.values() for a in lst}
    links = {}
    for mid, item in read_entity_links(files).items():
        if mid in want_m:
            links[mid] = {k: v for k, v in item.items()
                          if k in ("researcherId", "workId", "dblpPersonName", "resolutionStatus",
                                   "resolutionPath", "policyVersion", "graphRunId", "authorPosition")}
    out = []
    for x in reservoir:
        traced_works = []
        for wid in x["representativeWorkIds"]:
            wrow = works.get(wid)
            a_s, a_e = authored.get((x["startId"], wid), []), authored.get((x["endId"], wid), [])
            pairs = [(rid, a) for rid, lst in ((x["startId"], a_s), (x["endId"], a_e)) for a in lst]
            present = [(rid, a) for rid, a in pairs if a["mentionId"] in links]
            agree = [(rid, a) for rid, a in present
                     if links[a["mentionId"]].get("researcherId") == rid and links[a["mentionId"]].get("workId") == wid]
            traced_works.append({
                "workId": wid, "work": wrow,
                "startAuthored": a_s, "endAuthored": a_e,
                "mentionLinks": {a["mentionId"]: links.get(a["mentionId"]) for a in a_s + a_e},
                "workExists": wrow is not None,
                "workHasSourceKey": bool(wrow and (wrow["dblpKey"] or wrow["doi"])),
                "bothEndpointsAuthored": bool(a_s) and bool(a_e),
                "everyAuthoredHasMentionId": bool(pairs) and all(a["mentionId"] for _, a in pairs),
                "mentionLinksPresent": len(present),
                "mentionLinksAgreeing": len(agree),
                "mentionLinksAgree": len(agree) == len(present),
            })
        verdict = bool(traced_works) and all(
            t["workExists"] and t["workHasSourceKey"] and t["bothEndpointsAuthored"]
            and t["everyAuthoredHasMentionId"] and t["mentionLinksAgree"]
            for t in traced_works
        )
        out.append({
            "edge": x,
            "start": researchers.get(x["startId"]),
            "end": researchers.get(x["endId"]),
            "works": traced_works,
            "traced": verdict,
        })
    return {
        "schemaVersion": "phase16-provenance-sample-v1",
        "graphRunId": graph_run,
        "selection": f"reservoir sample of {args.sample} COAUTHORED_WITH edges over all load-file rows, random.Random({args.seed}), file order as in the load manifest",
        "rule": "traced-v2: every representative work exists as a Work node with a DBLP key or DOI, both endpoints have an AUTHORED edge to it, every such AUTHORED row carries a mentionId, and every mentionId that has an EntityLinkCache item names the same researcher and work (a missing item is counted, not failed, because the cache holds only part of the mentions)",
        "mentionLinksPresent": sum(t["mentionLinksPresent"] for o in out for t in o["works"]),
        "mentionLinksAgreeing": sum(t["mentionLinksAgreeing"] for o in out for t in o["works"]),
        "authoredRowsInSample": sum(len(t["startAuthored"]) + len(t["endAuthored"]) for o in out for t in o["works"]),
        "tracedCount": sum(1 for o in out if o["traced"]),
        "sampled": len(out),
        "edges": out,
    }


# ---- spark-tests ---------------------------------------------------------------------------
# ANSI colour codes; the escape byte is optional so that logs whose escape bytes were lost still parse.
_ANSI = re.compile(r"\x1b?\[[0-9;]*m")
_TEST = re.compile(r'^\s*test\("(.*)"\)\s*\{')
PROPERTY_WORDS = {
    "degree": ["breadth", "degree", "weights", "support rows"],
    "components": ["component", "union-find"],
    "paths": ["path", "bfs", "hop", "distance"],
    "communities": ["communit", "label propagation"],
    "bridges": ["bridge", "participation coefficient", "cross-community"],
    "k-core": ["coreness"],
}


def spark_tests(args):
    out = args.out
    common.refuse_existing(out)
    suites = {}
    for name in sorted(os.listdir(args.test_root)):
        # Test fixtures use the .scala.txt suffix so that they never count as Scala sources.
        if not (name.endswith("Suite.scala") or name.endswith("Suite.scala.txt")):
            continue
        cases = []
        with open(os.path.join(args.test_root, name), encoding="utf-8") as f:
            for lineno, line in enumerate(f, 1):
                m = _TEST.match(line)
                if m:
                    low = m.group(1).lower()
                    props = sorted(p for p, ws in PROPERTY_WORDS.items() if any(w in low for w in ws))
                    cases.append({"line": lineno, "name": m.group(1), "properties": props})
        if any(c["properties"] for c in cases):
            suites[name.split(".")[0]] = {"file": common.repo_relative(os.path.join(args.test_root, name), REPO), "cases": cases}
    results = {}
    with open(args.sbt_log, encoding="utf-8", errors="replace") as f:
        lines = [_ANSI.sub("", ln.rstrip("\n")) for ln in f]
    for ln in lines:
        m = re.match(r"^Test run scholarchain\.spark\.(\w+) finished: (\d+) failed, (\d+) ignored, (\d+) total", ln)
        if m and m.group(1) in suites:
            results[m.group(1)] = {"failed": int(m.group(2)), "ignored": int(m.group(3)), "total": int(m.group(4)),
                                   "line": ln}
    success = [ln for ln in lines if ln.startswith("[success] Total time")]
    by_prop = defaultdict(list)
    for s, v in suites.items():
        for c in v["cases"]:
            for p in c["properties"]:
                by_prop[p].append(f"{s}: {c['name']}")
    common.write_json(out, {
        "schemaVersion": "phase16-spark-known-graph-tests-v1",
        "tool": "evaluation/tools/graph_correctness.py spark-tests",
        "collectedAt": common.utc_now(),
        "git": common.git_state(REPO),
        "sbtLog": {"path": common.repo_relative(args.sbt_log, REPO), "sha256": common.sha256_file(args.sbt_log),
                   "lastSuccessLine": success[-1] if success else None},
        "propertyRule": "a test case counts for a property when its name contains one of the listed words",
        "propertyWords": PROPERTY_WORDS,
        "suites": suites,
        "results": results,
        "casesByProperty": {p: sorted(v) for p, v in sorted(by_prop.items())},
    })
    print(f"wrote {out}")


# ---- derive --------------------------------------------------------------------------------
def derive(args):
    c = common.read_json(args.raw)
    s = common.read_json(args.sample) if args.sample else None
    rows = []

    def add(metric, num, den, note=""):
        rows.append([metric, num, den, "" if den in (0, None) or num is None else f"{num / den:.6f}", note])

    n, e = c["nodes"], c["edges"]
    total_nodes = sum(v.get("rows", 0) for v in n.values())
    total_edges = sum(v.get("rows", 0) for v in e.values())
    dup_nodes = sum(v.get("duplicateIdSameLabel", 0) + v.get("duplicateIdOtherLabel", 0) for v in n.values())
    dup_edges = sum(v.get("duplicateEdgeId", 0) for v in e.values())
    dangling = sum(v.get("startMissing", 0) + v.get("endMissing", 0) for v in e.values())
    wrong = sum(v.get("startWrongLabel", 0) + v.get("endWrongLabel", 0) for v in e.values())
    files_ok = sum(1 for f in c["files"] if f["rowCountMatches"] and f.get("sha256Matches", True))
    add("load files whose row count (and SHA-256) match the manifest", files_ok, len(c["files"]))
    add("node rows with a duplicate :ID", dup_nodes, total_nodes)
    add("relationship rows with a duplicate :ID", dup_edges, total_edges)
    add("relationship endpoints missing (dangling references)", dangling, 2 * total_edges)
    add("relationship endpoints with the wrong node label", wrong, 2 * total_edges)
    co = e.get("COAUTHORED_WITH", {})
    add("COAUTHORED_WITH rows duplicating a pair in the same window", co.get("duplicatePairInWindow", 0), co.get("rows", 0))
    add("COAUTHORED_WITH self-loops", co.get("selfLoop", 0), co.get("rows", 0))
    au = e.get("AUTHORED", {})
    add("AUTHORED rows duplicating a researcher-work pair", au.get("duplicateResearcherWorkPair", 0), au.get("rows", 0))
    sup = c["coauthorSupport"]
    add("coauthor edges backed by a shared work in the window (support rate)", sup.get("supportedBySharedWork", 0), sup.get("edges", 0))
    add("coauthor edges whose jointPublicationCount equals the shared works", sup.get("jointCountEqualsSharedWorks", 0), sup.get("edges", 0))
    add("coauthor edges whose first/last year equal the shared works", sup.get("yearsEqualSharedWorks", 0), sup.get("edges", 0))
    add("coauthor edges whose representative works are all shared works", sup.get("representativeWorksAllShared", 0), sup.get("edges", 0))
    o = c["orphans"]

    def distinct(label):  # distinct node IDs of a label (duplicate rows are not nodes of their own)
        v = n.get(label, {})
        return v.get("rows", 0) - v.get("duplicateIdSameLabel", 0) - v.get("duplicateIdOtherLabel", 0)

    add("Researcher nodes without AUTHORED (orphan)", o["researcherWithoutAuthored"], distinct("Researcher"))
    add("Researcher nodes without COAUTHORED_WITH", o["researcherWithoutCoauthorEdge"], distinct("Researcher"),
        "solo authors are expected here")
    add("Work nodes without AUTHORED (orphan)", o["workWithoutAuthored"], distinct("Work"))
    add("Work nodes with a venueId but without PUBLISHED_IN", o["workWithVenueIdWithoutPublishedIn"], distinct("Work"))
    add("Venue nodes without PUBLISHED_IN (orphan)", o["venueWithoutPublishedIn"], distinct("Venue"))
    add("ResearcherMetrics nodes without HAS_METRICS (orphan)", o["researcherMetricsWithoutHasMetrics"],
        distinct("ResearcherMetrics"))
    add("Institution nodes without AFFILIATED_WITH (orphan)", o["institutionWithoutAffiliatedWith"],
        distinct("Institution"))
    d = c["degreeAgreement"]
    add("metrics rows whose distinctCoauthorCount equals the edge degree", d.get("distinctCoauthorCountEqualsEdgeDegree", 0), d.get("metricsRows", 0))
    add("metrics rows whose weightedDegree equals the edge weight sum", d.get("weightedDegreeEqualsEdgeWeightSum", 0), d.get("metricsRows", 0))
    if "mentionWithEntityLinkItem" in au or "entityLinkCache" in c:
        add("AUTHORED rows whose mention has an EntityLinkCache item", au.get("mentionWithEntityLinkItem", 0),
            au.get("rows", 0), "the DynamoDB cache holds only part of the mentions")
        add("EntityLinkCache items that agree with their AUTHORED row (researcher and work)",
            au.get("entityLinkAgrees", 0), au.get("mentionWithEntityLinkItem", 0))
    if s:
        version = "traced-v2" if s.get("rule", "").startswith("traced-v2") else "traced-v1"
        add(f"sampled coauthor edges traced ({version})", s["tracedCount"], s["sampled"], s["selection"])
    common.write_csv(args.out, ["metric", "count", "denominator", "rate", "note"], rows)
    print(f"wrote {args.out}")


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    c = sub.add_parser("collect")
    c.add_argument("--load-dir", required=True)
    c.add_argument("--out-dir", required=True)
    c.add_argument("--sample", type=int, default=20)
    c.add_argument("--seed", type=int, required=True)
    c.add_argument("--no-sha256", dest="verify_sha256", action="store_false")
    t = sub.add_parser("spark-tests")
    t.add_argument("--test-root", required=True)
    t.add_argument("--sbt-log", required=True)
    t.add_argument("--out", required=True)
    d = sub.add_parser("derive")
    d.add_argument("--raw", required=True)
    d.add_argument("--sample")
    d.add_argument("--out", required=True)
    a = ap.parse_args(argv)
    {"collect": collect, "spark-tests": spark_tests, "derive": derive}[a.cmd](a)


if __name__ == "__main__":
    main()
