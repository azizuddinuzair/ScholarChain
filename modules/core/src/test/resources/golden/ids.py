# Independent golden-value generator for modules/core stable IDs and frozen wire examples.
#
# This script reimplements the documented formulas in plain Python (standard library only). It
# never calls the Scala code under test, so the golden values in TestData.scala and the frozen
# fixtures under modules/core/src/test/resources/wire/ are checked against a second
# implementation.
#
# Run it from the repository root, in isolated mode so no site or user module can shadow the
# standard library:
#
#   python3 -I modules/core/src/test/resources/golden/ids.py
#       prints every golden value (compare with the GOLDEN constants in TestData.scala).
#
#   python3 -I modules/core/src/test/resources/golden/ids.py \
#       --write-fixtures modules/core/src/test/resources/wire
#       also (re)writes the current frozen wire examples (the *-v2.json files and
#       run-manifest-v1.json). The retired *-v1.json data-record fixtures are never rewritten:
#       they are frozen old-version payloads that WireSuite proves are rejected.
#
# Formulas (see StableIds.scala):
#   hash(tag, c1..cn) = lowercase hex SHA-256 of frame(tag) ++ frame(c1) ++ ... ++ frame(cn),
#   frame(s) = 4-byte big-endian length of UTF-8(s) ++ UTF-8(s).
#   Case conversion is locale-independent (Python str.lower/str.upper never use the process
#   locale), matching the Scala Locale.ROOT rule (finding M2).

import hashlib
import json
import os
import struct
import sys


def h(tag, comps):
    d = hashlib.sha256()
    for c in [tag] + comps:
        b = c.encode("utf-8")
        d.update(struct.pack(">I", len(b)))
        d.update(b)
    return d.hexdigest()


def plain(t):
    return hashlib.sha256(t.encode("utf-8")).hexdigest()


def orcid_ok(o):
    ds = o.replace("-", "")
    t = 0
    for ch in ds[:15]:
        t = (t + int(ch)) * 2
    r = (12 - t % 11) % 11
    return ds[15] == ("X" if r == 10 else str(r))


def smap(m):
    out = [str(len(m))]
    for k in sorted(m):
        out += [k, m[k]]
    return out


def run_id(inputs, attempt):
    if attempt < 1:
        raise ValueError("attempt must be >= 1")
    comps = [inputs["schemaVersion"], inputs["pipeline"], inputs["codeVersion"],
             inputs["configHash"], str(attempt)]
    comps += smap(inputs["inputSnapshots"]) + smap(inputs["policyVersions"])
    comps += smap(inputs["parameters"])
    return "sc:run:" + h("scholarchain:run", comps)


def doi_work_id(raw):
    lower = raw.strip().lower()
    for p in ["https://doi.org/", "http://doi.org/", "https://dx.doi.org/", "http://dx.doi.org/",
              "doi:"]:
        if lower.startswith(p):
            lower = lower[len(p):]
    return "doi:" + lower


# ---- constants (mirror TestData.scala) ----------------------------------------------------------
SNAPSHOT = "2026-11-01"
ORCID_SNAPSHOT = "2026-10-13"
DBLP_KEY = "conf/example/Example2023"
WORK_DOI = "doi:10.5555/scholarchain.test.0001"
WORK_DBLP_2024 = "dblp:conf/example/Example2024"
R1 = "orcid:0000-0002-1825-0097"
GRAPH_POLICY = "graph-v1"
EXCERPT = "Example excerpt for contract tests."
QUERY_ID = "qry-test-1"

CONFIG_HASH = "sha256:" + plain("scholarchain-test-config")
RUN_INPUTS = {
    "schemaVersion": "run-manifest-v1",
    "pipeline": "hadoop-ingest-dblp",
    "codeVersion": "4812d682ff6843cd813cc9983bf114b5460f31a3",
    "configHash": CONFIG_HASH,
    "inputSnapshots": {"dblp": SNAPSHOT},
    "policyVersions": {"er": "er-v1"},
    "parameters": {"sample": "true"},
}
RUN_ID = run_id(RUN_INPUTS, 1)
R2 = "sc:researcher:sc-id-v1:" + h("scholarchain:researcher-identity",
                                   ["sc-id-v1", "dblp:homepages/example/1"])
MENTIONS = ["sc:mention:" + h("scholarchain:mention", ["DBLP", DBLP_KEY, str(p)])
            for p in range(3)]
EDGE_ID = "sc:coauthor-edge:" + h("scholarchain:coauthor-edge",
                                  [R1, R2, "2021", "2025", GRAPH_POLICY])
TEXT_HASH = "sha256:" + plain(EXCERPT)
CHUNK = "sc:chunk:" + h("scholarchain:chunk", [WORK_DOI, SNAPSHOT, "abstract", "0", TEXT_HASH])
CHUNK_NO_ORDINAL = "sc:chunk:" + h("scholarchain:chunk",
                                   [WORK_DOI, SNAPSHOT, "abstract", "", TEXT_HASH])
EVIDENCE = "sc:evidence:" + h("scholarchain:evidence",
                              ["TEXT_CHUNK", SNAPSHOT, TEXT_HASH, "2", WORK_DOI, CHUNK])
GRAPH_EDGE = "sc:graph-edge:" + h("scholarchain:graph-edge",
                                  ["COAUTHORED_WITH", R1, R2, GRAPH_POLICY, "2"] +
                                  sorted(["dblp:conf/example/Example2023", WORK_DOI]))
BUNDLE = "sc:evidence-bundle:" + h("scholarchain:evidence-bundle", [QUERY_ID, "1", EVIDENCE])


def source_ref(dataset, record_id, snapshot):
    return {"dataset": dataset, "sourceRecordId": record_id, "snapshot": snapshot}


def canonical(refs):
    unique = []
    for r in refs:
        if r not in unique:
            unique.append(r)
    return sorted(unique, key=lambda r: (r["dataset"], r["sourceRecordId"], r["snapshot"]))


def prov(schema, policy=None, record_id=DBLP_KEY, sources=None):
    return {
        "sources": canonical(sources or [source_ref("DBLP", record_id, SNAPSHOT)]),
        "runId": RUN_ID,
        "policyVersion": policy,
        "modelVersion": None,
        "promptVersion": None,
        "schemaVersion": schema,
    }


def mention(i, raw, norm, orcid, source_author):
    return {"mentionId": MENTIONS[i], "position": i, "rawName": raw, "normalizedName": norm,
            "orcid": orcid, "sourceAuthorId": source_author, "affiliationRaw": None}


def fixtures():
    window = {"startYear": 2021, "endYear": 2025}
    work = {
        "schemaVersion": "work-v2", "workId": WORK_DOI, "source": "DBLP",
        "sourceRecordId": DBLP_KEY, "title": "An Example Work for Contract Tests",
        "normalizedTitle": "an example work for contract tests", "year": 2023,
        "venueId": "dblp-venue:conf/example", "doi": "10.5555/scholarchain.test.0001",
        "arxivId": None, "publicationType": "inproceedings",
        "authors": [
            mention(0, "Josiah Carberry", "josiah carberry", "0000-0002-1825-0097", None),
            mention(1, "Example Author One", "example author one", None, "homepages/example/1"),
            mention(2, "Example Author Two", "example author two", None, None),
        ],
        "topicIds": [], "abstractTextRef": None, "provenance": prov("work-v2"),
    }
    researcher = {
        "schemaVersion": "canonical-researcher-v2", "researcherId": R1,
        "displayName": "Josiah Carberry", "orcid": "0000-0002-1825-0097",
        "openAlexAuthorId": None, "dblpPersonKey": None, "mentionIds": [MENTIONS[0]],
        "institutionIds": ["ror:example-institution"], "identityConfidence": 0.99,
        "identityStatus": "ACCEPTED",
        "provenance": prov("canonical-researcher-v2", "er-v1", sources=[
            source_ref("ORCID", "0000-0002-1825-0097", ORCID_SNAPSHOT),
            source_ref("DBLP", "homepages/example/carberry", SNAPSHOT),
        ]),
    }
    edge = {
        "schemaVersion": "coauthor-edge-v2", "edgeId": EDGE_ID, "researcherA": R1,
        "researcherB": R2, "window": window, "jointPublicationCount": 2,
        "firstCollaborationYear": 2023, "lastCollaborationYear": 2024,
        "representativeWorkIds": [WORK_DOI, WORK_DBLP_2024],
        "provenance": prov("coauthor-edge-v2", GRAPH_POLICY, EDGE_ID),
    }
    metrics = {
        "schemaVersion": "researcher-metrics-v2", "researcherId": R1, "window": window,
        "publicationCount": 2, "distinctCoauthorCount": 2, "totalCoauthorOccurrences": 4,
        "averageCoauthorsPerPaper": 2.0, "maximumCoauthorsOnOnePaper": 2,
        "maximumTeamWorkIds": [WORK_DOI], "weightedDegree": 3, "componentId": "cc-1",
        "componentSize": 3, "communityId": "community-17", "approximateBetweenness": 0.5,
        "crossCommunityDegree": 1, "participationCoefficient": 0.5, "coreness": 2,
        "provenance": prov("researcher-metrics-v2", GRAPH_POLICY, R1),
    }
    decision = {
        "schemaVersion": "match-decision-v2", "entityKind": "RESEARCHER",
        "sourceId": MENTIONS[0], "targetId": R1,
        "features": {"orcidExact": 1.0, "nameSimilarity": 0.97}, "rulesFired": ["ORCID_EXACT"],
        "decision": "ACCEPTED", "confidence": 0.99, "reasonCodes": ["ORCID_MATCH"],
        "decidedAt": "2026-11-12T18:00:00Z", "provenance": prov("match-decision-v2", "er-v1"),
    }
    evidence = {
        "schemaVersion": "evidence-v2", "evidenceId": EVIDENCE, "evidenceType": "TEXT_CHUNK",
        "workId": WORK_DOI, "researcherIds": [R1], "edgeIds": [],
        "sourceUri": "https://doi.org/10.5555/scholarchain.test.0001", "chunkId": CHUNK,
        "graphPath": None, "metric": None, "score": 0.842, "text": EXCERPT,
        "textHash": TEXT_HASH, "provenance": prov("evidence-v2"),
    }
    manifest = {
        "schemaVersion": RUN_INPUTS["schemaVersion"], "runId": RUN_ID,
        "pipeline": RUN_INPUTS["pipeline"], "codeVersion": RUN_INPUTS["codeVersion"],
        "configHash": CONFIG_HASH, "inputSnapshots": RUN_INPUTS["inputSnapshots"],
        "policyVersions": RUN_INPUTS["policyVersions"], "parameters": RUN_INPUTS["parameters"],
        "attempt": 1,
    }
    return {
        "work-v2.json": work,
        "canonical-researcher-v2.json": researcher,
        "coauthor-edge-v2.json": edge,
        "researcher-metrics-v2.json": metrics,
        "match-decision-v2.json": decision,
        "evidence-v2.json": evidence,
        "run-manifest-v1.json": manifest,
    }


def main(argv):
    for o in ["0000-0002-1825-0097", "0000-0002-1694-233X", "0000-0002-1825-0098"]:
        print("orcidChecksumValid", o, orcid_ok(o))
    print("ConfigHash", CONFIG_HASH)
    print("RunIdValue (attempt 1)", RUN_ID)
    print("runId (attempt 2)", run_id(RUN_INPUTS, 2))
    print("R2", R2)
    for i, m in enumerate(MENTIONS):
        print("Mention%d" % i, m)
    print("EdgeId", EDGE_ID)
    print("ExcerptHash", TEXT_HASH)
    print("ChunkIdValue", CHUNK)
    print("ChunkIdNoOrdinal", CHUNK_NO_ORDINAL)
    print("EvidenceIdValue", EVIDENCE)
    print("GraphEdgeIdValue", GRAPH_EDGE)
    print("EvidenceBundleId", BUNDLE)
    # M2: locale-independent DOI lowercasing (the reviewer's Turkish-locale failure input).
    print("doiWorkId(10.1109/IGARSS52108.2023.10281729)",
          doi_work_id("10.1109/IGARSS52108.2023.10281729"))
    if len(argv) == 2 and argv[0] == "--write-fixtures":
        out = argv[1]
        for name, record in fixtures().items():
            path = os.path.join(out, name)
            with open(path, "w", encoding="utf-8", newline="\n") as f:
                f.write(json.dumps(record, indent=2, ensure_ascii=False) + "\n")
            print("wrote", path)
    elif argv:
        print("usage: python3 -I ids.py [--write-fixtures DIR]", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
