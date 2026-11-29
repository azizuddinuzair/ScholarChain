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
#   python3 -I modules/core/src/test/resources/golden/ids.py \
#       --write-runtime-fixtures modules/core/src/test/resources/wire
#       writes only the Phase 9 runtime fixtures (query-plan-v3, query-plan-v3-spec-question,
#       resolution-result-v1, query-evidence-v1-*, query-evidence-bundle-v1, answer-draft-v1,
#       answer-claim-v2, answer-response-v2, answer-response-v2-planner-abstention,
#       answer-response-v2-provider-error, answer-response-v2-synthesis-truncated,
#       answer-response-v2-no-verified-claims, answer-response-v2-retrieval-stage-unavailable,
#       answer-response-v2-retrieval-stage-failed, query-audit-v4, query-audit-v4-unplanned,
#       query-audit-v4-provider-error, query-audit-v4-synthesis-truncated, query-audit-v2-requests
#       (the request inputs of the request and question hashes; the request shape did not change
#       since query-audit-v2, so the file keeps its name), llm-spend-ledger-v3,
#       llm-spend-ledger-v3-permanent-failure, llm-spend-ledger-v3-truncated, vector-subset-v1).
#       query-plan-v2.json (since query-plan-v3), query-audit-v1.json (since query-audit-v2),
#       llm-spend-ledger-v1.json (since llm-spend-ledger-v2, Phase 9 repair 04),
#       query-audit-v2.json and query-audit-v2-unplanned.json (since query-audit-v3, Phase 9
#       repair 04 part 2), llm-spend-ledger-v2.json and llm-spend-ledger-v2-permanent-failure.json
#       (since llm-spend-ledger-v3, Phase 9 repair 05), and query-audit-v3.json,
#       query-audit-v3-unplanned.json, and query-audit-v3-provider-error.json (since
#       query-audit-v4, Phase 9 repair 05) are never rewritten: they are frozen old-version
#       payloads that RuntimeContractsSuite and QueryAuditItemsSuite prove are rejected.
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

# ---- Phase 9 step 1: runtime contracts ------------------------------------------------------------
P9_QUERY = "qry-test-9"
T3 = "T3_METRICS_BY_RESEARCHER_AND_WINDOW"


def flat_sorted(m):
    out = []
    for k in sorted(m):
        out += [k, m[k]]
    return out


def template_parameter_hash(template_id, params):
    return "sha256:" + h("scholarchain:template-parameters",
                         [template_id, str(len(params))] + flat_sorted(params))


def query_evidence_content(graph, semantic, fields):
    g = ["graph", graph["graphPolicyVersion"], graph["windowId"] or "", graph["templateId"],
         graph["parameterHash"]] if graph else []
    s = ["semantic", semantic["index"], semantic["vectorKey"], semantic["textKey"],
         semantic["textHash"], semantic["windowId"]] if semantic else []
    return "sha256:" + h("scholarchain:query-evidence-content",
                         g + s + [str(len(fields))] + flat_sorted(fields))


def query_evidence_id(evidence_type, subjects, source_version, content):
    return "sc:evidence:" + h("scholarchain:query-evidence",
                              [evidence_type, source_version, content, str(len(subjects))] + subjects)


def selection_config_hash(settings):
    return "sha256:" + h("scholarchain:vector-subset-selection",
                         [str(len(settings))] + flat_sorted(settings))


GRAPH_HEX = GRAPH_RUN[len("sc:run:"):]
P9_TEXT_KEY = ("texts/researcher-profile-v1/run_id=" + GRAPH_HEX + "/" +
               SEMANTIC_TEXT_HASH[len("sha256:"):] + ".json")
P9_PARAM_HASH = template_parameter_hash(T3, {"researcherId": R1, "windowId": WINDOW_ID})
P9_METRIC_GRAPH = {"graphRunId": GRAPH_RUN, "graphPolicyVersion": GRAPH_POLICY,
                   "windowId": WINDOW_ID, "templateId": T3, "parameterHash": P9_PARAM_HASH}
P9_METRIC_FIELDS = {"distinctCoauthorCount": "2", "publicationCount": "2", "researcherId": R1,
                    "windowId": WINDOW_ID}
P9_METRIC_CONTENT = query_evidence_content(P9_METRIC_GRAPH, None, P9_METRIC_FIELDS)
P9_METRIC_ID = query_evidence_id("METRIC_RECORD", [R1], GRAPH_RUN, P9_METRIC_CONTENT)
P9_SEMANTIC_REF = {"score": 0.75, "index": "researcher-profile-v1",
                   "vectorKey": SEMANTIC_VECTOR_KEY, "textKey": P9_TEXT_KEY,
                   "embeddingModelVersion": VOYAGE_MODEL_VERSION, "textHash": SEMANTIC_TEXT_HASH,
                   "windowId": WINDOW_ID}
P9_SEMANTIC_CONTENT = query_evidence_content(None, P9_SEMANTIC_REF, {})
P9_SEMANTIC_ID = query_evidence_id("SEMANTIC_CONTEXT", [R1], VOYAGE_MODEL_VERSION,
                                   P9_SEMANTIC_CONTENT)
P9_BUNDLE = "sc:evidence-bundle:" + h("scholarchain:evidence-bundle",
                                      [P9_QUERY, "2"] + sorted([P9_METRIC_ID, P9_SEMANTIC_ID]))
P9_SELECTION = {"maxVectors": "10", "windowIds": "all-years"}
P9_SELECTION_HASH = selection_config_hash(P9_SELECTION)


# query-audit-v2 (pre-emptive routing before step 5): request and raw-question hashes.
def canonical_json(value):
    # Compact, object keys sorted at every depth, non-ASCII written as itself (the Scala
    # QueryAuditContract.canonicalJson form for strings, small integers, booleans, null).
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False)


def request_hash(request):
    return "sha256:" + h("scholarchain:query-request", [canonical_json(request)])


def question_hash(question):
    return "sha256:" + h("scholarchain:query-question", [question])


P9_UNPLANNED_QUERY = "qry-test-9-abstain"
P9_REQUESTS = {
    "planned": {
        "queryId": P9_QUERY,
        "question": "Who did Josiah Carberry work with in y2021-2025, and is Jürgen "
                    "Carberry the same person?",
        "researcherNames": ["Josiah Carberry"], "windowId": WINDOW_ID, "k": 10,
        "analysis": {"rankingMetric": None, "includePaths": False},
    },
    "unplanned": {
        "queryId": P9_UNPLANNED_QUERY,
        "question": "Rank the most connected researchers of the 1990s.",
    },
}
P9_REQUEST_HASH = request_hash(P9_REQUESTS["planned"])
P9_QUESTION_HASH = question_hash(P9_REQUESTS["planned"]["question"])
P9_UNPLANNED_REQUEST_HASH = request_hash(P9_REQUESTS["unplanned"])
P9_UNPLANNED_QUESTION_HASH = question_hash(P9_REQUESTS["unplanned"]["question"])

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


def runtime_fixtures():
    """Phase 9 runtime contracts (mirror RuntimeTestData.scala)."""
    plan = {
        "schemaVersion": "query-plan-v3", "queryId": P9_QUERY,
        "operations": ["RESEARCHER_PROFILE", "SEMANTIC_EXPLANATION"],
        "researcherNames": ["Josiah Carberry"], "researcherIds": [], "windowId": WINDOW_ID,
        "comparisonWindowIds": [], "metric": None, "secondaryOrderings": [],
        "includeTeamSize": False, "includeBridgeMetrics": False, "includeCommunities": False,
        "includePaths": False, "k": None, "maxDepth": None,
        "topicText": None, "institutionText": None, "venueText": None, "planSource": "MERGED",
        "plannerPromptVersion": "planner-v1", "plannerModelVersion": "claude-haiku-5-5",
    }
    # The course spec's representative POST /v1/query request (docs/course-spec.md) as a
    # structured plan: yearFrom 2015 / yearTo 2026 -> window y2015-2026, topics -> topicText,
    # analysis.rankingMetric -> metric, the four analysis.include* flags as given, team size and
    # bridge strength as secondary orderings, retrieval.graphLimit -> k, maxPathDepth -> maxDepth.
    spec_plan = {
        "schemaVersion": "query-plan-v3", "queryId": "qry-spec-1",
        "operations": ["RANK_RESEARCHERS", "SEMANTIC_TOPIC_CANDIDATES"],
        "researcherNames": [], "researcherIds": [], "windowId": "y2015-2026",
        "comparisonWindowIds": [], "metric": "DISTINCT_COAUTHOR_COUNT",
        "secondaryOrderings": ["MAXIMUM_COAUTHORS_ON_ONE_PAPER", "PARTICIPATION_COEFFICIENT"],
        "includeTeamSize": True, "includeBridgeMetrics": True, "includeCommunities": True,
        "includePaths": True, "k": 100, "maxDepth": 6,
        "topicText": "distributed systems", "institutionText": None, "venueText": None,
        "planSource": "STRUCTURED", "plannerPromptVersion": None, "plannerModelVersion": None,
    }
    resolution = {
        "schemaVersion": "resolution-result-v1", "queryName": "Josiah Carberry",
        "nameKey": name_key("Josiah Carberry"), "status": "AMBIGUOUS",
        "candidates": [
            {"researcherId": R1, "displayName": "Josiah Carberry", "mergeStatus": "UNMERGED",
             "identityStatus": "ACCEPTED", "orcid": ORCID_ID, "institution": None,
             "topCoauthors": [{"researcherId": R2, "displayName": "Example Author",
                               "jointPublicationCount": 2}],
             "publicationCount": 2, "matchBasis": "EXACT_NAME_KEY"},
            {"researcherId": R3, "displayName": "Josiah Carberry 0002",
             "mergeStatus": "REJECTED_HOMONYM", "identityStatus": "UNRESOLVED", "orcid": None,
             "institution": None, "topCoauthors": [], "publicationCount": 1,
             "matchBasis": "EXACT_NAME_KEY"},
        ],
        "reasonCodes": ["MULTIPLE_CANDIDATES", "IDENTITY_UNCERTAIN"], "graphRunId": GRAPH_RUN,
    }
    metric = {
        "schemaVersion": "query-evidence-v1", "evidenceId": P9_METRIC_ID,
        "evidenceType": "METRIC_RECORD", "subjectIds": [R1], "fields": P9_METRIC_FIELDS,
        "graph": P9_METRIC_GRAPH, "semantic": None, "text": None,
        "provenance": prov("query-evidence-v1", GRAPH_POLICY, R1, run=GRAPH_RUN),
    }
    semantic_prov = prov("query-evidence-v1", None, R1, run=EMBEDDING_RUN)
    semantic_prov["modelVersion"] = VOYAGE_MODEL_VERSION
    semantic = {
        "schemaVersion": "query-evidence-v1", "evidenceId": P9_SEMANTIC_ID,
        "evidenceType": "SEMANTIC_CONTEXT", "subjectIds": [R1], "fields": {}, "graph": None,
        "semantic": P9_SEMANTIC_REF, "text": SEMANTIC_TEXT, "provenance": semantic_prov,
    }
    bundle = {
        "schemaVersion": "query-evidence-bundle-v1", "bundleId": P9_BUNDLE, "queryId": P9_QUERY,
        "graphRunId": GRAPH_RUN, "graphEvidence": [metric], "semanticEvidence": [semantic],
        "queryEmbeddingInputType": "QUERY", "contextTokenBudget": 12000, "estimatedTokens": 420,
        "truncationPolicyVersion": "truncation-v1", "droppedEvidenceIds": [],
        "provenance": prov("query-evidence-bundle-v1", GRAPH_POLICY, R1, run=GRAPH_RUN),
    }
    claim_text = "Josiah Carberry has 2 distinct coauthors in window y2021-2025."
    assertions = [
        {"field": "distinctCoauthorCount", "value": "2", "evidenceId": P9_METRIC_ID},
        {"field": "windowId", "value": WINDOW_ID, "evidenceId": P9_METRIC_ID},
    ]
    draft = {
        "schemaVersion": "answer-draft-v1",
        "claims": [{"text": claim_text, "evidenceIds": [P9_METRIC_ID], "claimType": "METRIC",
                    "assertions": assertions}],
        "missingEvidence": ["No institution evidence exists for this researcher."],
    }
    claim = {
        "schemaVersion": "answer-claim-v2", "claimId": "claim-1", "text": claim_text,
        "claimType": "METRIC", "evidenceIds": [P9_METRIC_ID], "assertions": assertions,
        "status": "VERIFIED", "label": None, "findings": [],
    }
    removed = {
        "schemaVersion": "answer-claim-v2", "claimId": "claim-2",
        "text": "Josiah Carberry has 9 distinct coauthors.", "claimType": "METRIC",
        "evidenceIds": [P9_METRIC_ID],
        "assertions": [{"field": "distinctCoauthorCount", "value": "9",
                        "evidenceId": P9_METRIC_ID}],
        "status": "CONFLICTING", "label": None, "findings": ["ASSERTION_VALUE_MISMATCH"],
    }
    response = {
        "schemaVersion": "answer-response-v2", "queryId": P9_QUERY, "windowId": WINDOW_ID,
        "answerText": claim_text, "verifiedClaims": [claim], "labelledClaims": [],
        "removedClaims": [removed], "abstained": False, "abstentionReasons": [],
        "ambiguousNames": [], "uncertaintyNotes": ["One homonym candidate is unresolved."],
        "availableWindowIds": [], "evidenceBundleId": P9_BUNDLE, "graphRunId": GRAPH_RUN,
        "promptVersions": {"planner": "planner-v1", "synthesis": "synthesis-v1"},
        "modelVersions": {"llm": "claude-haiku-5-5", "embedding": VOYAGE_MODEL_VERSION},
    }
    # The answer hash: SHA-256 of the compact JSON (keys in declared order, uPickle's form).
    answer_hash = "sha256:" + plain(json.dumps(response, separators=(",", ":"),
                                               ensure_ascii=False))
    audit = {
        "schemaVersion": "query-audit-v2", "queryId": P9_QUERY,
        "requestHash": P9_REQUEST_HASH, "questionHash": P9_QUESTION_HASH,
        "queryPlan": plan,
        "resolvedResearcherIds": [R1], "evidenceBundleId": P9_BUNDLE,
        "evidenceIds": [P9_METRIC_ID, P9_SEMANTIC_ID],
        "metricVersions": {"graphPolicyVersion": GRAPH_POLICY}, "graphRunId": GRAPH_RUN,
        "promptVersions": {"planner": "planner-v1", "synthesis": "synthesis-v1"},
        "schemaVersions": {"QueryPlan": "query-plan-v3", "AnswerDraft": "answer-draft-v1"},
        "modelVersions": {"llm": "claude-haiku-5-5", "embedding": VOYAGE_MODEL_VERSION},
        "tokenCounts": [
            {"stage": "planner", "calls": 1, "inputTokens": 2000, "outputTokens": 200},
            {"stage": "synthesis", "calls": 1, "inputTokens": 12000, "outputTokens": 2500},
        ],
        "stageLatenciesMs": {"plan": 812, "retrieve": 140, "synthesize": 2210, "verify": 3},
        "verificationCounts": {"verified": 1, "partiallySupported": 0, "unsupported": 0,
                               "conflicting": 1},
        "abstained": False, "abstentionReasons": [], "answerHash": answer_hash,
        "recordedAt": "2026-11-19T12:00:00Z",
    }
    # A planner abstention: the planner LLM output stayed invalid after the retry, so there is no
    # plan, no retrieval, and no synthesis.
    planner_abstention = {
        "schemaVersion": "answer-response-v2", "queryId": P9_UNPLANNED_QUERY, "windowId": None,
        "answerText": "", "verifiedClaims": [], "labelledClaims": [], "removedClaims": [],
        "abstained": True, "abstentionReasons": ["INVALID_LLM_OUTPUT"], "ambiguousNames": [],
        "uncertaintyNotes": ["the planner output stayed invalid after the allowed retry"],
        "availableWindowIds": [], "evidenceBundleId": None, "graphRunId": GRAPH_RUN,
        "promptVersions": {"planner": "planner-v2", "synthesis": "not-used"},
        "modelVersions": {"planner": "claude-haiku-5-5", "synthesis": "not-used",
                          "embedding": "not-used"},
    }
    unplanned_answer_hash = "sha256:" + plain(json.dumps(planner_abstention,
                                                         separators=(",", ":"),
                                                         ensure_ascii=False))
    unplanned_audit = {
        "schemaVersion": "query-audit-v2", "queryId": P9_UNPLANNED_QUERY,
        "requestHash": P9_UNPLANNED_REQUEST_HASH, "questionHash": P9_UNPLANNED_QUESTION_HASH,
        "queryPlan": None, "resolvedResearcherIds": [], "evidenceBundleId": None, "evidenceIds": [],
        "metricVersions": {"graphPolicyVersion": GRAPH_POLICY}, "graphRunId": GRAPH_RUN,
        "promptVersions": {"planner": "planner-v2", "synthesis": "not-used"},
        "schemaVersions": {"QueryPlan": "query-plan-v3", "PlanProposal": "plan-proposal-v2",
                           "QueryAudit": "query-audit-v2"},
        "modelVersions": {"planner": "claude-haiku-5-5", "synthesis": "not-used",
                          "embedding": "not-used"},
        "tokenCounts": [
            {"stage": "planner", "calls": 2, "inputTokens": 3100, "outputTokens": 410},
        ],
        "stageLatenciesMs": {"planner": 1530},
        "verificationCounts": {"verified": 0, "partiallySupported": 0, "unsupported": 0,
                               "conflicting": 0},
        "abstained": True, "abstentionReasons": ["INVALID_LLM_OUTPUT"],
        "answerHash": unplanned_answer_hash, "recordedAt": "2026-11-20T09:30:00Z",
    }
    # llm-spend-ledger-v2 (Phase 9 repair 04): `failure` is null on a line that did not fail.
    ledger = {
        "schemaVersion": "llm-spend-ledger-v2", "ledgerRunId": "p09-test-run", "sequence": 2,
        "time": "2026-11-19T12:00:05Z", "provider": "ANTHROPIC", "model": "claude-haiku-5-5",
        "operation": "MESSAGES", "stage": "synthesis", "queryId": P9_QUERY,
        "inputTokens": 12000, "outputTokens": 2500, "priceTier": "STANDARD",
        "costUsd": 0.00245, "cumulativeCalls": 2, "cumulativeCostUsd": 0.00275,
        "status": "SUCCEEDED", "failure": None,
    }
    # A permanent provider failure: the request was sent (counted), no usage, $0, and the
    # redacted reason (HTTP status, provider error type, provider message).
    failure_line = {
        "schemaVersion": "llm-spend-ledger-v2", "ledgerRunId": "p09-test-run", "sequence": 3,
        "time": "2026-11-19T12:00:09Z", "provider": "ANTHROPIC", "model": "claude-haiku-5-5",
        "operation": "MESSAGES", "stage": "planner", "queryId": P9_UNPLANNED_QUERY,
        "inputTokens": 0, "outputTokens": 0, "priceTier": "STANDARD",
        "costUsd": 0.0, "cumulativeCalls": 3, "cumulativeCostUsd": 0.00275,
        "status": "PERMANENT_FAILURE",
        "failure": {"kind": "HTTP_ERROR_STATUS", "httpStatus": 400,
                    "providerErrorType": "invalid_request_error",
                    "message": "messages.0.content: text content blocks must be non-empty"},
    }
    # query-audit-v3 (Phase 9 repair 04, part 2): the v2 records above plus `llmFailures` after
    # `abstentionReasons`. The v2 dicts stay here as the record of what the frozen v2 fixtures hold;
    # they are no longer written (see the module comment).
    def audit_v3(v2, failures, **changes):
        out = {}
        for key, value in v2.items():
            out[key] = changes.get(key, value)
            if key == "abstentionReasons":
                out["llmFailures"] = failures
        out["schemaVersion"] = "query-audit-v3"
        return out
    audit_v3_planned = audit_v3(audit, [])
    unplanned_v3_versions = dict(unplanned_audit["schemaVersions"])
    unplanned_v3_versions["QueryAudit"] = "query-audit-v3"
    unplanned_audit_v3 = audit_v3(unplanned_audit, [], schemaVersions=unplanned_v3_versions)
    # A planner abstention on a provider error (no plan; the reason is not INVALID_LLM_OUTPUT).
    provider_error = {
        "schemaVersion": "answer-response-v2", "queryId": P9_UNPLANNED_QUERY, "windowId": None,
        "answerText": "", "verifiedClaims": [], "labelledClaims": [], "removedClaims": [],
        "abstained": True, "abstentionReasons": ["LLM_PROVIDER_ERROR"], "ambiguousNames": [],
        "uncertaintyNotes": ["the planner request failed with a provider error (HTTP 400, "
                             "invalid_request_error); no retry was made"],
        "availableWindowIds": [], "evidenceBundleId": None, "graphRunId": GRAPH_RUN,
        "promptVersions": {"planner": "planner-v2", "synthesis": "not-used"},
        "modelVersions": {"planner": "claude-haiku-5-5", "synthesis": "not-used",
                          "embedding": "not-used"},
    }
    provider_error_answer_hash = "sha256:" + plain(json.dumps(provider_error,
                                                              separators=(",", ":"),
                                                              ensure_ascii=False))
    # Its audit: one planner request was sent (counted) and failed permanently with no usage, so
    # the planner versions are recorded and `llmFailures` names the failure, with the same
    # redacted detail as the ledger line above.
    provider_error_audit = audit_v3(
        unplanned_audit,
        [{"stage": "planner", "status": "PERMANENT_FAILURE", "detail": failure_line["failure"]}],
        schemaVersions=unplanned_v3_versions,
        tokenCounts=[{"stage": "planner", "calls": 1, "inputTokens": 0, "outputTokens": 0}],
        stageLatenciesMs={"planner": 240},
        abstentionReasons=["LLM_PROVIDER_ERROR"],
        answerHash=provider_error_answer_hash,
        recordedAt="2026-11-20T09:31:00Z",
    )
    # llm-spend-ledger-v3 (Phase 9 repair 05): the v2 lines above plus `stopReason` and
    # `rejectionReason` after `failure`. The v2 dicts stay here as the record of what the frozen v2
    # fixtures hold; they are no longer written (see the module comment).
    def ledger_v3(v2, stop, rejection, **changes):
        out = {key: changes.get(key, value) for key, value in v2.items()}
        out["schemaVersion"] = "llm-spend-ledger-v3"
        out["stopReason"] = stop
        out["rejectionReason"] = rejection
        return out
    ledger_v3_line = ledger_v3(ledger, "end_turn", None)
    failure_line_v3 = ledger_v3(failure_line, None, None)
    # A synthesis reply cut off at the 8,000-token output limit: charged, MALFORMED_OUTPUT, with
    # the provider's stop reason and the redacted parser rejection reason.
    # 12,000 x $0.10 + 8,000 x $0.50 per million = $0.0052; running sum $0.00275 + $0.0052.
    truncated_line = ledger_v3(
        ledger, "max_tokens",
        "answer draft is not complete JSON: the input ended inside claims[7]",
        sequence=4, time="2026-11-19T12:00:20Z", outputTokens=8000, costUsd=0.0052,
        cumulativeCalls=4, cumulativeCostUsd=0.00795, status="MALFORMED_OUTPUT",
    )
    # query-audit-v4 (Phase 9 repair 05): the v3 records above plus `llmCalls` after
    # `llmFailures` (and, where recorded, the QueryAudit version in `schemaVersions`).
    def audit_v4(v3, calls, **changes):
        out = {}
        for key, value in v3.items():
            out[key] = changes.get(key, value)
            if key == "llmFailures":
                out["llmCalls"] = calls
        out["schemaVersion"] = "query-audit-v4"
        if "QueryAudit" in out["schemaVersions"]:
            versions = dict(out["schemaVersions"])
            versions["QueryAudit"] = "query-audit-v4"
            out["schemaVersions"] = versions
        return out
    def call(stage, status, stop, rejection):
        return {"stage": stage, "status": status, "stopReason": stop,
                "rejectionReason": rejection}
    audit_v4_planned = audit_v4(audit_v3_planned, [
        call("planner", "SUCCEEDED", "end_turn", None),
        call("synthesis", "SUCCEEDED", "end_turn", None),
    ])
    unplanned_audit_v4 = audit_v4(unplanned_audit_v3, [
        call("planner", "MALFORMED_OUTPUT", "end_turn",
             "plan proposal: operation 'listVenues' is not in the allowlist"),
        call("planner", "MALFORMED_OUTPUT", "end_turn",
             "plan proposal: operation 'listVenues' is not in the allowlist"),
    ])
    provider_error_audit_v4 = audit_v4(provider_error_audit, [
        call("planner", "PERMANENT_FAILURE", None, None),
    ])
    # A synthesis abstention on truncation (SYNTHESIS_TRUNCATED, answer-response-v2 unchanged):
    # both synthesis replies stopped at max_tokens, so no claim is shown.
    truncated_response = {
        "schemaVersion": "answer-response-v2", "queryId": P9_QUERY, "windowId": WINDOW_ID,
        "answerText": "", "verifiedClaims": [], "labelledClaims": [], "removedClaims": [],
        "abstained": True, "abstentionReasons": ["SYNTHESIS_TRUNCATED"], "ambiguousNames": [],
        "uncertaintyNotes": ["the answer writer reply was cut off at its output limit after the "
                             "allowed retry; no claim is shown"],
        "availableWindowIds": [], "evidenceBundleId": P9_BUNDLE, "graphRunId": GRAPH_RUN,
        "promptVersions": {"planner": "planner-v1", "synthesis": "synthesis-v4"},
        "modelVersions": {"llm": "claude-haiku-5-5", "embedding": VOYAGE_MODEL_VERSION},
    }
    truncated_answer_hash = "sha256:" + plain(json.dumps(truncated_response,
                                                         separators=(",", ":"),
                                                         ensure_ascii=False))
    truncated_audit = audit_v4(
        audit_v3_planned,
        [
            call("planner", "SUCCEEDED", "end_turn", None),
            call("synthesis", "MALFORMED_OUTPUT", "max_tokens",
                 "answer draft is not complete JSON: the input ended inside claims[7]"),
            call("synthesis", "MALFORMED_OUTPUT", "max_tokens",
                 "answer draft is not complete JSON: the input ended inside claims[5]"),
        ],
        promptVersions={"planner": "planner-v1", "synthesis": "synthesis-v4"},
        tokenCounts=[
            {"stage": "planner", "calls": 1, "inputTokens": 2000, "outputTokens": 200},
            {"stage": "synthesis", "calls": 2, "inputTokens": 24000, "outputTokens": 16000},
        ],
        stageLatenciesMs={"plan": 812, "retrieve": 140, "synthesize": 41800, "verify": 0},
        verificationCounts={"verified": 0, "partiallySupported": 0, "unsupported": 0,
                            "conflicting": 0},
        abstained=True, abstentionReasons=["SYNTHESIS_TRUNCATED"],
        answerHash=truncated_answer_hash, recordedAt="2026-11-21T10:00:00Z",
    )
    # An answer whose every drafted claim was removed by the verifier: it abstains with
    # NO_VERIFIED_CLAIMS instead of returning empty text (answer-response-v2 unchanged).
    no_verified_response = dict(
        response, answerText="", verifiedClaims=[], labelledClaims=[], removedClaims=[removed],
        abstained=True, abstentionReasons=["NO_VERIFIED_CLAIMS"],
        uncertaintyNotes=["no drafted claim passed verification, so no claim is shown"],
    )
    # Phase 14 retrieval repair: a retrieval stage failed, so no evidence was gathered and
    # synthesis was not reached (answer-response-v2 unchanged). UNAVAILABLE is retryable
    # (timeout, throttling, unavailable); FAILED is not.
    stage_unavailable_response = dict(
        response, answerText="", verifiedClaims=[], labelledClaims=[], removedClaims=[],
        abstained=True, abstentionReasons=["RETRIEVAL_STAGE_UNAVAILABLE"],
        uncertaintyNotes=["the metrics retrieval stage failed with TIMEOUT (retryable); no "
                          "evidence was gathered, so no claim is shown"],
        evidenceBundleId=None, promptVersions={"planner": "planner-v1"},
    )
    stage_failed_response = dict(
        stage_unavailable_response, abstentionReasons=["RETRIEVAL_STAGE_FAILED"],
        uncertaintyNotes=["the path retrieval stage failed with BAD_QUERY (not retryable); no "
                          "evidence was gathered, so no claim is shown"],
    )
    subset = {
        "schemaVersion": "vector-subset-v1", "sourceEmbeddingRunId": EMBEDDING_RUN,
        "sourceEmbeddingManifestSha256": PARQUET_SHA, "graphRunId": GRAPH_RUN,
        "embeddingModelVersion": VOYAGE_MODEL_VERSION, "dimension": 4,
        "vectorEncoding": "float32-le", "metadataContract": "s3-vectors-metadata-v2",
        "selectionPolicyVersion": "vector-subset-selection-v1",
        "selectionConfigHash": P9_SELECTION_HASH, "maxVectors": 10, "totalVectors": 3,
        "indexes": [
            {"index": "collaboration-path-v1", "documentType": "collaboration-path", "count": 2,
             "vectorsFile": {"path": "collaboration-path-v1/vectors.f32",
                             "sha256": plain("vectors-a"), "bytes": 32},
             "metadataFile": {"path": "collaboration-path-v1/metadata.jsonl",
                              "sha256": plain("metadata-a"), "bytes": 900}},
            {"index": "researcher-profile-v1", "documentType": "researcher-profile", "count": 1,
             "vectorsFile": {"path": "researcher-profile-v1/vectors.f32",
                             "sha256": plain("vectors-b"), "bytes": 16},
             "metadataFile": {"path": "researcher-profile-v1/metadata.jsonl",
                              "sha256": plain("metadata-b"), "bytes": 450}},
        ],
        "createdAt": "2026-11-19T12:00:00Z",
    }
    return {
        "query-plan-v3.json": plan,
        "query-plan-v3-spec-question.json": spec_plan,
        "resolution-result-v1.json": resolution,
        "query-evidence-v1-metric.json": metric,
        "query-evidence-v1-semantic.json": semantic,
        "query-evidence-bundle-v1.json": bundle,
        "answer-draft-v1.json": draft,
        "answer-claim-v2.json": claim,
        "answer-response-v2.json": response,
        "answer-response-v2-planner-abstention.json": planner_abstention,
        "answer-response-v2-provider-error.json": provider_error,
        "answer-response-v2-synthesis-truncated.json": truncated_response,
        "answer-response-v2-no-verified-claims.json": no_verified_response,
        "answer-response-v2-retrieval-stage-unavailable.json": stage_unavailable_response,
        "answer-response-v2-retrieval-stage-failed.json": stage_failed_response,
        "query-audit-v4.json": audit_v4_planned,
        "query-audit-v4-unplanned.json": unplanned_audit_v4,
        "query-audit-v4-provider-error.json": provider_error_audit_v4,
        "query-audit-v4-synthesis-truncated.json": truncated_audit,
        "query-audit-v2-requests.json": P9_REQUESTS,
        "llm-spend-ledger-v3.json": ledger_v3_line,
        "llm-spend-ledger-v3-permanent-failure.json": failure_line_v3,
        "llm-spend-ledger-v3-truncated.json": truncated_line,
        "vector-subset-v1.json": subset,
    }, answer_hash, unplanned_answer_hash, provider_error_answer_hash, truncated_answer_hash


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
    (runtime, answer_hash, unplanned_answer_hash, provider_error_answer_hash,
     truncated_answer_hash) = runtime_fixtures()
    print("P9TextKey", P9_TEXT_KEY)
    print("P9ParameterHash", P9_PARAM_HASH)
    print("P9MetricEvidenceId", P9_METRIC_ID)
    print("P9SemanticEvidenceId", P9_SEMANTIC_ID)
    print("P9BundleId", P9_BUNDLE)
    print("P9SelectionHash", P9_SELECTION_HASH)
    print("P9AnswerHash", answer_hash)
    print("P9RequestHash", P9_REQUEST_HASH)
    print("P9QuestionHash", P9_QUESTION_HASH)
    print("P9UnplannedRequestHash", P9_UNPLANNED_REQUEST_HASH)
    print("P9UnplannedQuestionHash", P9_UNPLANNED_QUESTION_HASH)
    print("P9UnplannedAnswerHash", unplanned_answer_hash)
    print("P9ProviderErrorAnswerHash", provider_error_answer_hash)
    print("P9TruncatedAnswerHash", truncated_answer_hash)
    if len(argv) == 2 and argv[0] == "--write-runtime-fixtures":
        # Phase 9: writes only the runtime fixtures (runtime_fixtures()).
        out = argv[1]
        for name, record in runtime.items():
            path = os.path.join(out, name)
            with open(path, "w", encoding="utf-8", newline="\n") as f:
                f.write(json.dumps(record, indent=2, ensure_ascii=False) + "\n")
            print("wrote", path)
    elif len(argv) == 2 and argv[0] == "--write-fixtures":
        out = argv[1]
        for name, record in fixtures().items():
            path = os.path.join(out, name)
            with open(path, "w", encoding="utf-8", newline="\n") as f:
                f.write(json.dumps(record, indent=2, ensure_ascii=False) + "\n")
            print("wrote", path)
    elif argv:
        print("usage: python3 -I ids.py [--write-fixtures DIR | --write-runtime-fixtures DIR]",
              file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
