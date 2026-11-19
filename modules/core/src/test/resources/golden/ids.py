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
#       also (re)writes the current frozen wire examples (the current *-v2.json files,
#       run-manifest-v1.json, match-candidate-v3.json, the Phase 4 mention-level v1 records:
#       author-paper, mention-team, mention-pair-candidate, source-author-profile, work-text,
#       reject, and the Phase 6 graph records: canonical-researcher-v3, coauthor-edge-v3,
#       researcher-metrics-v3, and the graph v1 records). The retired data-record fixtures
#       (work-v1.json, coauthor-edge-v1.json, researcher-metrics-v1.json, match-decision-v1.json,
#       evidence-v1.json, match-candidate-v2.json, and since Phase 6 canonical-researcher-v2.json,
#       coauthor-edge-v2.json, researcher-metrics-v2.json) are never rewritten: they are frozen
#       old-version payloads that WireSuite proves are rejected.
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

# ---- Phase 4 step 3d: mention-level contracts ---------------------------------------------------
DBLP_KEY_2024 = "conf/example/Example2024"
MENTION_2024_0 = "sc:mention:" + h("scholarchain:mention", ["DBLP", DBLP_KEY_2024, "0"])
ORCID_ID = "0000-0002-1825-0097"
OPENALEX_AUTHOR = "A5023888391"
PROFILE_ORCID = "sc:source-author-profile:" + h("scholarchain:source-author-profile",
                                                ["ORCID", ORCID_ID])
PROFILE_OPENALEX = "sc:source-author-profile:" + h("scholarchain:source-author-profile",
                                                   ["OPENALEX", OPENALEX_AUTHOR])
OPENALEX_WORK_RECORD = "W1000001"
ABSTRACT = "An example abstract for contract tests."
ABSTRACT_HASH = "sha256:" + plain(ABSTRACT)
WORK_TEXT_ID = "sc:work-text:" + h("scholarchain:work-text",
                                   [WORK_DOI, "ABSTRACT", "OPENALEX", OPENALEX_WORK_RECORD,
                                    ABSTRACT_HASH])
REJECT_RAW = "<inproceedings key=\"conf/example/Broken2023\"><author>Example</author>"
REJECT_RAW_HASH = "sha256:" + plain(REJECT_RAW)
# Mention-to-mention candidate across two works, stored in canonical order.
CANDIDATE_PAIR = sorted([MENTIONS[0], MENTION_2024_0])

# ---- Phase 6 step 1: graph contracts --------------------------------------------------------------
# CanonicalResearcherId: the sc:researcher anchor is "dblp-person:" + the smallest DBLP person name.
R3 = "sc:researcher:sc-id-v1:" + h("scholarchain:researcher-identity",
                                   ["sc-id-v1", "dblp-person:Example Author Two"])
WINDOW_ID = "y2021-2025"
EDGE_23 = "sc:coauthor-edge:" + h("scholarchain:coauthor-edge",
                                  sorted([R2, R3]) + ["2021", "2025", GRAPH_POLICY])
# Component and community IDs: (start, end, policy, smallest member / label researcher ID).
COMPONENT = "sc:component:" + h("scholarchain:component", ["2021", "2025", GRAPH_POLICY, R1])
COMMUNITY = "sc:community:" + h("scholarchain:community", ["2021", "2025", GRAPH_POLICY, R1])
COMMUNITY_3 = "sc:community:" + h("scholarchain:community", ["2021", "2025", GRAPH_POLICY, R3])
PATH = "sc:path-evidence:" + h("scholarchain:path-evidence",
                               ["2021", "2025", GRAPH_POLICY, R1, R3, "6"])
RUN_ID_2 = run_id(RUN_INPUTS, 2)
GRAPH_INPUT_RUNS = {"hadoop": RUN_ID, "entityResolution": RUN_ID_2}
GRAPH_RUN = "sc:run:" + h("scholarchain:graph-run",
                          [GRAPH_POLICY, CONFIG_HASH] + smap(GRAPH_INPUT_RUNS))
PARQUET_SHA = plain("example parquet bytes")

# ---- Phase 7 step 1: storage contracts --------------------------------------------------------
# ResearcherMetrics node: (researcherId, windowId).
METRICS_NODE = "sc:researcher-metrics:" + h("scholarchain:researcher-metrics", [R1, WINDOW_ID])
# Neptune relationship: (type, start, end, n) ++ discriminator, n = 0 or 1.
AUTHORED_REL = "sc:neptune-rel:" + h("scholarchain:neptune-relationship",
                                     ["AUTHORED", R1, WORK_DOI, "1", MENTIONS[0]])
HAS_METRICS_REL = "sc:neptune-rel:" + h("scholarchain:neptune-relationship",
                                        ["HAS_METRICS", R1, METRICS_NODE, "0"])
PUBLISHED_IN_REL = "sc:neptune-rel:" + h("scholarchain:neptune-relationship",
                                         ["PUBLISHED_IN", WORK_DOI, "dblp-venue:conf/example", "0"])
# Vector key: (documentType, entityId, windowId, embeddingModelVersion, textHash).
VECTOR_KEY = "sc:vector:" + h("scholarchain:vector",
                              ["researcher-profile", R1, WINDOW_ID, "test-embedding-v1", TEXT_HASH])

# ---- Phase 8 step 1: semantic-context and embedding contracts -----------------------------------
# Embedding run: (graphRunId, factFilesManifestSha256, templateVersion, embeddingModelVersion).
TEMPLATE_VERSION = "semantic-templates-v1"
VOYAGE_MODEL_VERSION = "voyage-4/1024/float"
EMBEDDING_RUN = "sc:run:" + h("scholarchain:embedding-run",
                              [GRAPH_RUN, PARQUET_SHA, TEMPLATE_VERSION, VOYAGE_MODEL_VERSION])
SEMANTIC_TEXT = ("Researcher profile: Josiah Carberry (ORCID 0000-0002-1825-0097), 2021-2025. "
                 "2 publications, 2 distinct coauthors. Identity not fully resolved: this name "
                 "may cover more than one person.")
SEMANTIC_TEXT_HASH = "sha256:" + plain(SEMANTIC_TEXT)
SEMANTIC_VECTOR_KEY = "sc:vector:" + h("scholarchain:vector",
                                       ["researcher-profile", R1, WINDOW_ID, VOYAGE_MODEL_VERSION,
                                        SEMANTIC_TEXT_HASH])

# NameKey (name-key-v1), reimplemented with the standard library unicodedata module.
import unicodedata

_FOLDS = {"ø": "o", "ł": "l", "đ": "d", "ð": "d", "ħ": "h", "ŧ": "t", "ı": "i", "ŀ": "l",
          "ß": "ss", "æ": "ae", "œ": "oe", "þ": "th"}
_APOSTROPHES = set("'‘’ʼ`´′")


def _strip_marks(s):
    return "".join(c for c in unicodedata.normalize("NFKD", s)
                   if unicodedata.category(c) not in ("Mn", "Mc", "Me"))


def name_key(name):
    s = _strip_marks(_strip_marks(name).lower())
    out = []
    for c in s:
        if c in _APOSTROPHES or unicodedata.category(c) == "Cf":
            continue
        if c in _FOLDS:
            out.append(_FOLDS[c])
        elif unicodedata.category(c).startswith("L") or unicodedata.category(c) == "Nd":
            out.append(c)
        else:
            out.append(" ")
    collapsed = " ".join(p for p in "".join(out).split(" ") if p)
    parts = collapsed.rsplit(" ", 1)
    if len(parts) == 2 and len(parts[1]) == 4 and all("0" <= d <= "9" for d in parts[1]):
        return parts[0]
    return collapsed


NAME_KEY_CASES = [
    "Wei Wang 0001", "Wei Wang", "José García-Márquez", "Jean-Pierre O'Brien",
    "Søren Kierkegaard", "Łukasz Żuk", "  Müller,   Hans ", "Ｗｅｉ　Ｗａｎｇ",
    "A;B", "İsmail Yılmaz", "Wei Wang 001", "Wei 0001 Wang", "0001", "---", "Zoë​Smith",
    "Æsir Straße", "Dvořák, Antonín 0042",
]


def source_ref(dataset, record_id, snapshot):
    return {"dataset": dataset, "sourceRecordId": record_id, "snapshot": snapshot}


def canonical(refs):
    unique = []
    for r in refs:
        if r not in unique:
            unique.append(r)
    return sorted(unique, key=lambda r: (r["dataset"], r["sourceRecordId"], r["snapshot"]))


def prov(schema, policy=None, record_id=DBLP_KEY, sources=None, run=RUN_ID):
    return {
        "sources": canonical(sources or [source_ref("DBLP", record_id, SNAPSHOT)]),
        "runId": run,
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
    author_paper = {
        "schemaVersion": "author-paper-v1", "mentionId": MENTIONS[1], "workId": WORK_DOI,
        "authorPosition": 1, "rawName": "Example Author One",
        "normalizedName": "example author one", "year": 2023, "teamSize": 3, "orcid": None,
        "sourceAuthorId": "homepages/example/1", "affiliationRaw": None,
        "provenance": prov("author-paper-v1"),
    }
    team = {
        "schemaVersion": "mention-team-v1", "workId": WORK_DOI, "year": 2023,
        "mentionIds": MENTIONS, "teamSize": 3, "provenance": prov("mention-team-v1"),
    }
    # Canonical order: MENTIONS[2] < MENTIONS[1], so positionA (2) > positionB (1).
    assert MENTIONS[2] < MENTIONS[1]
    pair = {
        "schemaVersion": "mention-pair-candidate-v1", "workId": WORK_DOI, "year": 2023,
        "teamSize": 3, "mentionA": MENTIONS[2], "positionA": 2, "mentionB": MENTIONS[1],
        "positionB": 1, "provenance": prov("mention-pair-candidate-v1"),
    }
    profile = {
        "schemaVersion": "source-author-profile-v1", "profileId": PROFILE_ORCID,
        "sourceType": "ORCID", "sourceAuthorId": ORCID_ID, "displayName": "Josiah Carberry",
        "givenNames": "Josiah", "familyName": "Carberry", "nameVariants": ["J. S. Carberry"],
        "orcid": ORCID_ID, "openAlexAuthorId": None,
        "affiliations": [
            {"kind": "EMPLOYMENT", "organizationName": "Example Institution",
             "institutionId": "ror:example-institution",
             "department": "Department of Example Studies", "role": "Professor",
             "startYear": 2015, "endYear": None},
            {"kind": "EDUCATION", "organizationName": "Example University",
             "institutionId": None, "department": None, "role": "PhD",
             "startYear": 2008, "endYear": 2013},
        ],
        "externalIds": [{"idType": "Scopus Author ID", "value": "0000000001"}],
        "provenance": prov("source-author-profile-v1",
                           sources=[source_ref("ORCID", ORCID_ID, ORCID_SNAPSHOT)]),
    }
    work_text = {
        "schemaVersion": "work-text-v1", "workTextId": WORK_TEXT_ID, "workId": WORK_DOI,
        "textType": "ABSTRACT", "text": ABSTRACT, "textHash": ABSTRACT_HASH,
        "sourceType": "OPENALEX", "sourceRecordId": OPENALEX_WORK_RECORD, "reuseAllowed": False,
        "reuseBasis": "synthetic contract-test value; no reuse decision recorded",
        "provenance": prov("work-text-v1",
                           sources=[source_ref("OPENALEX", OPENALEX_WORK_RECORD, SNAPSHOT)]),
    }
    reject = {
        "schemaVersion": "reject-v1", "stageId": "J01-dblp-works", "sourceType": "DBLP",
        "sourceRecordKey": "conf/example/Broken2023", "inputName": "dblp-sample.xml",
        "byteOffset": 1048576, "reasonCode": "MISSING_REQUIRED_FIELD",
        "detail": "title is missing", "excerpt": REJECT_RAW[:48], "rawHash": REJECT_RAW_HASH,
        "runId": RUN_ID, "snapshot": SNAPSHOT,
    }
    candidate = {
        "schemaVersion": "match-candidate-v3", "entityKind": "RESEARCHER",
        "sourceKind": "MENTION", "sourceId": CANDIDATE_PAIR[0], "targetKind": "MENTION",
        "targetId": CANDIDATE_PAIR[1], "blockingKey": "RN|carberry|j",
        "features": {"nameSimilarity": 0.97}, "score": 0.8,
        "provenance": prov("match-candidate-v3", "er-v1"),
    }
    current = {
        "author-paper-v1.json": author_paper,
        "mention-team-v1.json": team,
        "mention-pair-candidate-v1.json": pair,
        "source-author-profile-v1.json": profile,
        "work-text-v1.json": work_text,
        "reject-v1.json": reject,
        "match-candidate-v3.json": candidate,
        "work-v2.json": work,
        "match-decision-v2.json": decision,
        "evidence-v2.json": evidence,
        "run-manifest-v1.json": manifest,
    }
    # canonical-researcher-v2, coauthor-edge-v2, and researcher-metrics-v2 were retired in Phase 6:
    # their fixtures are frozen old-version payloads and are no longer written (the dicts above stay
    # as the record of their shape).
    del researcher, edge, metrics
    current.update(graph_fixtures(window))
    return current


def graph_prov(schema, record_id, sources=None):
    return prov(schema, GRAPH_POLICY, record_id, sources, run=GRAPH_RUN)


def graph_fixtures(window):
    """Phase 6 graph contracts (mirror TestData.scala)."""
    dated = {"windowId": WINDOW_ID, "window": window}
    researcher = {
        "schemaVersion": "canonical-researcher-v3", "researcherId": R1,
        "displayName": "Josiah Carberry", "orcid": ORCID_ID, "openAlexAuthorId": OPENALEX_AUTHOR,
        "dblpPersonKey": None, "mentionIds": [MENTIONS[0], MENTION_2024_0],
        "institutionIds": ["ror:example-institution"], "identityConfidence": 0.99,
        "identityStatus": "UNRESOLVED",
        "dblpPersonNames": ["Josiah Carberry", "Josiah Carberry 0001"],
        "externalIds": [{"idType": "OPENALEX", "value": OPENALEX_AUTHOR},
                        {"idType": "ORCID", "value": ORCID_ID}],
        "mergeStatus": "MERGED", "mergeClusterSize": 2, "internalRejectedPairCount": 0,
        "acceptedDecisionCount": 3, "unresolvedDecisionCount": 1, "conflictDecisionCount": 0,
        "rejectedDecisionCount": 2,
        "provenance": graph_prov("canonical-researcher-v3", DBLP_KEY, sources=[
            source_ref("DBLP", DBLP_KEY, SNAPSHOT),
            source_ref("DBLP", DBLP_KEY_2024, SNAPSHOT),
            source_ref("ORCID", ORCID_ID, ORCID_SNAPSHOT),
        ]),
    }
    resolution = {
        "schemaVersion": "mention-resolution-v1", "mentionId": MENTIONS[0], "workId": WORK_DOI,
        "authorPosition": 0, "researcherId": R1, "dblpPersonName": "Josiah Carberry",
        "resolutionPath": "ACCEPTED_LINK_MERGE", "mergeStatus": "MERGED",
        "acceptedMatchPaths": ["EXACT_ID", "PROBABILISTIC"], "confidence": 1.0,
        "resolutionStatus": "ACCEPTED", "acceptedDecisionCount": 2,
        "unresolvedDecisionCount": 0, "conflictDecisionCount": 0, "rejectedDecisionCount": 1,
        "provenance": graph_prov("mention-resolution-v1", DBLP_KEY),
    }
    edge = {
        "schemaVersion": "coauthor-edge-v3", "edgeId": EDGE_ID, "researcherA": R1,
        "researcherB": R2, **dated, "jointPublicationCount": 2,
        "firstCollaborationYear": 2023, "lastCollaborationYear": 2024,
        "representativeWorkIds": [WORK_DOI, WORK_DBLP_2024], "supportRowCount": 2,
        "provenance": graph_prov("coauthor-edge-v3", EDGE_ID),
    }
    support = {
        "schemaVersion": "coauthor-edge-support-v1", "edgeId": EDGE_ID, "researcherA": R1,
        "researcherB": R2, **dated, "workId": WORK_DOI, "year": 2023,
        "provenance": graph_prov("coauthor-edge-support-v1", EDGE_ID),
    }
    metrics = {
        "schemaVersion": "researcher-metrics-v3", "researcherId": R1, **dated,
        "publicationCount": 2, "distinctCoauthorCount": 2, "totalCoauthorOccurrences": 4,
        "averageCoauthorsPerPaper": 2.0, "maximumCoauthorsOnOnePaper": 2,
        "maximumTeamWorkIds": sorted([WORK_DOI, WORK_DBLP_2024]), "maximumTeamWorkCount": 2,
        "weightedDegree": 3, "componentId": COMPONENT, "componentSize": 3,
        "inLargestComponent": True, "communityId": COMMUNITY, "communitySize": 2,
        "approximateBetweenness": None, "crossCommunityDegree": 1,
        "distinctOtherCommunityCount": 1, "participationCoefficient": 0.5, "bridgeScore": 0.5,
        "coreness": 2, "provenance": graph_prov("researcher-metrics-v3", R1),
    }
    components = {
        "schemaVersion": "component-summary-v1", **dated, "researcherCount": 4,
        "componentCount": 2, "largestComponentId": COMPONENT, "largestComponentSize": 3,
        "largestComponentFraction": 0.75, "singletonCount": 1,
        "sizeHistogram": [{"minSize": 1, "maxSize": 1, "count": 1},
                          {"minSize": 2, "maxSize": 5, "count": 1},
                          {"minSize": 6, "maxSize": None, "count": 0}],
        "iterations": 3, "converged": True,
        "provenance": graph_prov("component-summary-v1", WINDOW_ID),
    }
    community = {
        "schemaVersion": "community-v1", "communityId": COMMUNITY, **dated,
        "labelResearcherId": R1, "componentId": COMPONENT, "memberCount": 2,
        "internalEdgeCount": 1, "internalJointPublicationCount": 2, "crossCommunityEdgeCount": 1,
        "provenance": graph_prov("community-v1", COMMUNITY),
    }
    link_pair = sorted([COMMUNITY, COMMUNITY_3])
    link = {
        "schemaVersion": "community-link-v1", "communityA": link_pair[0],
        "communityB": link_pair[1], **dated, "edgeCount": 1, "jointPublicationCount": 1,
        "provenance": graph_prov("community-link-v1", link_pair[0]),
    }
    path = {
        "schemaVersion": "path-evidence-v1", "pathEvidenceId": PATH, **dated,
        "sourceResearcherId": R1, "targetResearcherId": R3, "selections": ["TOP_K", "EXPLICIT"],
        "maxDepth": 6, "status": "CONNECTED", "hopCount": 2, "researcherIds": [R1, R2, R3],
        "hops": [
            {"fromResearcherId": R1, "toResearcherId": R2, "edgeId": EDGE_ID,
             "jointPublicationCount": 2, "firstCollaborationYear": 2023,
             "lastCollaborationYear": 2024, "representativeWorkIds": [WORK_DOI, WORK_DBLP_2024]},
            {"fromResearcherId": R2, "toResearcherId": R3, "edgeId": EDGE_23,
             "jointPublicationCount": 1, "firstCollaborationYear": 2024,
             "lastCollaborationYear": 2024, "representativeWorkIds": [WORK_DBLP_2024]},
        ],
        "provenance": graph_prov("path-evidence-v1", PATH),
    }
    distance = {
        "schemaVersion": "distance-estimate-v1", **dated, "componentId": COMPONENT,
        "componentSize": 3, "requestedSources": 2, "sourcesUsed": 2, "seed": 441, "depthCap": 12,
        "distanceHistogram": [{"distance": 1, "pairCount": 3}, {"distance": 2, "pairCount": 1}],
        "unreachedWithinCap": 0, "estimatedAveragePathLength": 1.25, "effectiveDiameter90": 2,
        "truncated": False, "provenance": graph_prov("distance-estimate-v1", COMPONENT),
    }
    trend = {
        "schemaVersion": "temporal-trend-v1", **dated, "researcherCount": 4, "workCount": 2,
        "authoredEdgeCount": 5, "coauthorEdgeCount": 3, "meanTeamSize": 2.5, "maxTeamSize": 3,
        "largestComponentFraction": 0.75, "communityCount": 2, "meanCoreness": 1.25,
        "yearlessWorksExcluded": 1, "provenance": graph_prov("temporal-trend-v1", WINDOW_ID),
    }
    delta = {
        "schemaVersion": "researcher-temporal-delta-v1", "researcherId": R1, "allYearsRank": 1,
        "fromWindowId": "y2005-2014", "fromWindow": {"startYear": 2005, "endYear": 2014},
        "toWindowId": "y2015-2026", "toWindow": {"startYear": 2015, "endYear": 2026},
        "from": {"distinctCoauthorCount": 1, "averageCoauthorsPerPaper": 1.0,
                 "maximumCoauthorsOnOnePaper": 1, "coreness": 1,
                 "participationCoefficient": 0.0, "inLargestComponent": True},
        "to": {"distinctCoauthorCount": 2, "averageCoauthorsPerPaper": 2.0,
               "maximumCoauthorsOnOnePaper": 2, "coreness": 1,
               "participationCoefficient": 0.5, "inLargestComponent": True},
        "provenance": graph_prov("researcher-temporal-delta-v1", R1),
    }
    researcher_fact = {
        "schemaVersion": "researcher-fact-v1", "researcherId": R1, **dated,
        "displayName": "Josiah Carberry",
        "dblpPersonNames": ["Josiah Carberry", "Josiah Carberry 0001"],
        "externalIds": [{"idType": "ORCID", "value": ORCID_ID}],
        "publicationCount": 2, "distinctCoauthorCount": 2, "averageCoauthorsPerPaper": 2.0,
        "maximumCoauthorsOnOnePaper": 2, "weightedDegree": 3, "componentId": COMPONENT,
        "componentSize": 3, "communityId": COMMUNITY, "coreness": 2,
        "participationCoefficient": 0.5,
        "topCoauthors": [{"researcherId": R2, "jointPublicationCount": 2},
                         {"researcherId": R3, "jointPublicationCount": 1}],
        "topVenues": [{"id": "dblp-venue:conf/example", "count": 2}],
        "representativeWorkIds": [WORK_DOI, WORK_DBLP_2024], "topicIds": ["openalex:T10001"],
        "institutionIds": ["ror:example-institution"],
        "provenance": graph_prov("researcher-fact-v1", R1),
    }
    community_fact = {
        "schemaVersion": "community-fact-v1", "communityId": COMMUNITY, **dated,
        "memberCount": 2,
        "topMembers": [{"researcherId": R1, "distinctCoauthorCount": 2},
                       {"researcherId": R2, "distinctCoauthorCount": 1}],
        "topVenues": [{"id": "dblp-venue:conf/example", "count": 2}], "topicIds": [],
        "representativeWorkIds": [WORK_DOI], "crossCommunityEdgeCount": 1,
        "provenance": graph_prov("community-fact-v1", COMMUNITY),
    }
    path_fact = {
        "schemaVersion": "path-fact-v1", "pathEvidenceId": PATH, **dated,
        "sourceResearcherId": R1, "targetResearcherId": R3, "status": "CONNECTED", "hopCount": 2,
        "researcherIds": [R1, R2, R3],
        "displayNames": ["Josiah Carberry", "Example Author One", "Example Author Two"],
        "totalJointPublicationCount": 3, "firstCollaborationYear": 2023,
        "lastCollaborationYear": 2024, "representativeWorkIds": [WORK_DOI, WORK_DBLP_2024],
        "provenance": graph_prov("path-fact-v1", PATH),
    }
    work_fact = {
        "schemaVersion": "work-fact-v1", "workId": WORK_DOI, **dated,
        "title": "An Example Work for Contract Tests", "year": 2023,
        "venueId": "dblp-venue:conf/example", "authorResearcherIds": [R1, R2, R3],
        "teamSize": 3, "topicIds": [], "provenance": graph_prov("work-fact-v1", WORK_DOI),
    }
    run_manifest = {
        "schemaVersion": "graph-run-manifest-v1", "graphRunId": GRAPH_RUN,
        "graphPolicyVersion": GRAPH_POLICY,
        "codeVersion": "4812d682ff6843cd813cc9983bf114b5460f31a3", "configHash": CONFIG_HASH,
        "inputRuns": GRAPH_INPUT_RUNS,
        "inputSchemaVersions": {"matchDecision": "match-decision-v4",
                                "mentionTeam": "mention-team-v1"},
        "inputPolicyVersions": {"entityResolution": "er-v1"},
        "windows": [{"windowId": "all-years", "window": {"startYear": 1000, "endYear": 9999}},
                    dated],
        "parameters": {"maxMergeClusterSize": "25"},
        "counters": {"selfPairsDropped": 3, "yearlessWorks": 1},
        "invariants": [{"name": "authoredEndpointsExist", "passed": True,
                        "detail": "0 dangling AUTHORED edges"}],
        "stageMetrics": [{"stageId": 0, "attemptId": 0, "name": "parquet at GraphPipeline",
                          "numTasks": 16, "shuffleReadBytes": 0, "shuffleWriteBytes": 1024,
                          "durationMs": 1500}],
    }
    load_manifest = {
        "schemaVersion": "load-manifest-v1", "graphRunId": GRAPH_RUN, "target": "NEPTUNE",
        "tables": [{
            "tableName": "coauthor-edges", "path": "edges/type=COAUTHORED_WITH",
            "schemaVersion": "coauthor-edge-v3", "partitionColumns": ["window"], "rowCount": 3,
            "files": [{"path": "edges/type=COAUTHORED_WITH/window=y2021-2025/part-00000.parquet",
                       "sha256": PARQUET_SHA, "bytes": 2048}],
        }],
    }
    return {
        "canonical-researcher-v3.json": researcher,
        "mention-resolution-v1.json": resolution,
        "coauthor-edge-v3.json": edge,
        "coauthor-edge-support-v1.json": support,
        "researcher-metrics-v3.json": metrics,
        "component-summary-v1.json": components,
        "community-v1.json": community,
        "community-link-v1.json": link,
        "path-evidence-v1.json": path,
        "distance-estimate-v1.json": distance,
        "temporal-trend-v1.json": trend,
        "researcher-temporal-delta-v1.json": delta,
        "researcher-fact-v1.json": researcher_fact,
        "community-fact-v1.json": community_fact,
        "path-fact-v1.json": path_fact,
        "work-fact-v1.json": work_fact,
        "graph-run-manifest-v1.json": run_manifest,
        "load-manifest-v1.json": load_manifest,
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
    print("Mention2024_0", MENTION_2024_0)
    print("ProfileOrcid", PROFILE_ORCID)
    print("ProfileOpenAlex", PROFILE_OPENALEX)
    print("AbstractHash", ABSTRACT_HASH)
    print("WorkTextIdValue", WORK_TEXT_ID)
    print("RejectRawHash", REJECT_RAW_HASH)
    print("CandidatePair", CANDIDATE_PAIR)
    print("R3", R3)
    print("Edge23", EDGE_23)
    print("ComponentIdValue", COMPONENT)
    print("CommunityIdValue", COMMUNITY)
    print("CommunityId3", COMMUNITY_3)
    print("PathEvidenceIdValue", PATH)
    print("GraphRunIdValue", GRAPH_RUN)
    print("ParquetSha", PARQUET_SHA)
    print("MetricsNodeId", METRICS_NODE)
    print("AuthoredRelId", AUTHORED_REL)
    print("HasMetricsRelId", HAS_METRICS_REL)
    print("PublishedInRelId", PUBLISHED_IN_REL)
    print("VectorKeyValue", VECTOR_KEY)
    print("EmbeddingRunIdValue", EMBEDDING_RUN)
    print("SemanticTextHash", SEMANTIC_TEXT_HASH)
    print("SemanticVectorKey", SEMANTIC_VECTOR_KEY)
    for n in NAME_KEY_CASES:
        print("nameKey", json.dumps(n), "->", json.dumps(name_key(n), ensure_ascii=False))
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
