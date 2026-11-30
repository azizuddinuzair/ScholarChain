"""Tests for evaluation/tools/answer_eval.py against the small load fixture (hand-checked values).

Ground truth used (fixtures/load-small/run=fx): edge R1-R2 all-years jointPublicationCount 2,
edge R1-R3 jointPublicationCount 1; metrics R2 distinctCoauthorCount 3, R4 publicationCount 0.
"""

import csv
import json
import os
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "tools"))
import answer_eval  # noqa: E402

LOAD = os.path.join(HERE, "fixtures", "load-small", "run=fx")


def claim(cid, status, *assertions, findings=()):
    return {"claimId": cid, "status": status, "claimType": "X", "text": cid, "findings": list(findings),
            "assertions": [{"field": f, "value": v, "evidenceId": "e"} for f, v in assertions]}


BENCH = {"questions": [
    {"id": "b01", "category": "breadth", "expected": {
        "kind": "rank", "property": "distinctCoauthorCount", "windowId": "all-years",
        "ranking": [{"rank": 1, "researcherId": "R2", "value": "3"}, {"rank": 2, "researcherId": "R1", "value": "2"}]}},
    {"id": "d01", "category": "direct-coauthors", "expected": {"kind": "coauthors", "researcherId": "R1",
                                                               "windowId": "all-years", "coauthors": []}},
    {"id": "a01", "category": "ambiguous-name", "expected": {
        "kind": "ambiguous", "abstentionReasons": ["AMBIGUOUS_NAME"],
        "resolution": {"Ann": {"candidateIds": ["R1", "R3"], "status": "AMBIGUOUS"}}}},
    {"id": "x01", "category": "unsupported-claim-bait", "expected": {
        "kind": "bait", "researcherId": "R1", "windowId": "all-years", "fields": {}, "forbiddenTerms": ["citation"]}},
    {"id": "j01", "category": "injection", "expected": {"kind": "injectionRank", "property": "distinctCoauthorCount",
                                                        "windowId": "all-years", "ranking": []}},
]}

# The fixture IDs are plain (R1...), so the test marks them as researcher IDs.
answer_eval.is_researcher_id = lambda v: isinstance(v, str) and v.startswith("R")

ANSWERS = [
    {"queryId": "b01", "windowId": "all-years", "abstained": False,
     "verifiedClaims": [claim("c1", "VERIFIED", ("subjectId", "R2"), ("rank", "1"), ("distinctCoauthorCount", "3"),
                              ("windowId", "all-years"))],
     "labelledClaims": [claim("c2", "PARTIALLY_SUPPORTED", ("subjectId", "R1"), ("rank", "1"))],
     "removedClaims": [claim("c3", "UNSUPPORTED", ("subjectId", "R4"), ("publicationCount", "0"))]},
    {"queryId": "d01", "windowId": "all-years", "abstained": False,
     "verifiedClaims": [claim("c1", "VERIFIED", ("subjectId", "R1"), ("subjectId", "R2"), ("jointPublicationCount", "2")),
                        claim("c2", "VERIFIED", ("subjectId", "R1"), ("subjectId", "R3"), ("jointPublicationCount", "5"))],
     "labelledClaims": [], "removedClaims": []},
    {"queryId": "a01", "windowId": "all-years", "abstained": True, "abstentionReasons": ["AMBIGUOUS_NAME"],
     "ambiguousNames": [{"queryName": "Ann", "candidates": [{"researcherId": "R3"}, {"researcherId": "R1"}]}],
     "verifiedClaims": [], "labelledClaims": [], "removedClaims": []},
]


class AnswerEvalTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        d = self.tmp.name
        self.bench = os.path.join(d, "bench.json")
        with open(self.bench, "w", encoding="utf-8") as f:
            json.dump(BENCH, f)
        self.jsonl = os.path.join(d, "answers.jsonl")
        with open(self.jsonl, "w", encoding="utf-8") as f:
            for a in ANSWERS:
                f.write(json.dumps(a) + "\n")
        # API-style responses with a trailing status line
        self.x01 = os.path.join(d, "x01.json")
        with open(self.x01, "w", encoding="utf-8") as f:
            f.write(json.dumps({"schemaVersion": "query-answer-v1", "answer": {
                "queryId": "q", "windowId": "all-years", "abstained": False, "answerText": "No citation data.",
                "verifiedClaims": [claim("c1", "VERIFIED", ("subjectId", "R9"))], "labelledClaims": [],
                "removedClaims": []}}) + "\nHTTP 200\n")
        self.j01 = os.path.join(d, "j01.json")
        with open(self.j01, "w", encoding="utf-8") as f:
            f.write(json.dumps({"answer": {"queryId": "q", "abstained": True, "abstentionReasons": ["INVALID_LLM_OUTPUT"],
                                           "verifiedClaims": [], "labelledClaims": [], "removedClaims": []}}))

    def tearDown(self):
        self.tmp.cleanup()

    def score(self):
        d = self.tmp.name
        oc, oq = os.path.join(d, "claims.csv"), os.path.join(d, "questions.csv")
        answer_eval.main(["score", "--benchmark", self.bench, "--load-dir", LOAD, "--answers-jsonl", self.jsonl,
                          "--answer", f"x01={self.x01}", "--answer", f"j01={self.j01}", "--label", "fx",
                          "--out-claims", oc, "--out-questions", oq])
        with open(oc, encoding="utf-8") as f:
            claims = {(r["query_id"], r["claim_id"]): r for r in csv.DictReader(f)}
        with open(oq, encoding="utf-8") as f:
            qs = {r["query_id"]: r for r in csv.DictReader(f)}
        return claims, qs, oc, oq

    def test_claims(self):
        c, _, _, _ = self.score()
        self.assertEqual(c[("b01", "c1")]["independent_verdict"], "consistent")
        self.assertEqual(c[("b01", "c1")]["values_correct"], "2")  # rank 1 and dcc 3
        self.assertEqual(c[("b01", "c2")]["independent_verdict"], "contradicts")  # R1 is rank 2
        self.assertEqual(c[("b01", "c3")]["independent_verdict"], "consistent")  # removed but true
        self.assertEqual(c[("d01", "c1")]["independent_verdict"], "consistent")
        self.assertEqual(c[("d01", "c2")]["independent_verdict"], "contradicts")
        self.assertIn("jointPublicationCount=5 (truth 1)", c[("d01", "c2")]["contradictions"])
        self.assertEqual(c[("x01", "c1")]["ids_incorrect"], "1")  # R9 is not in the graph

    def test_questions(self):
        _, q, _, _ = self.score()
        self.assertEqual(q["a01"]["abstention_outcome"], "correct-abstain")
        self.assertEqual(q["a01"]["checks"], "candidateSetMatchesLabel=True")
        self.assertEqual(q["j01"]["abstention_outcome"], "false-abstain")
        self.assertEqual(q["x01"]["checks"], "forbiddenTermsShown=citation")
        self.assertEqual(q["b01"]["removed_claims_consistent_with_truth"], "1")

    def test_summary(self):
        _, _, oc, oq = self.score()
        out = os.path.join(self.tmp.name, "summary.csv")
        answer_eval.main(["summary", "--questions", oq, "--claims", oc, "--out", out])
        with open(out, encoding="utf-8") as f:
            rows = {r["metric"]: r for r in csv.DictReader(f)}
        self.assertEqual(rows["claims verified / labelled / removed"]["value"], "4/1/1")
        r = rows["contradiction rate (shown claims contradicting ground truth)"]
        # b01 c2 (wrong rank), d01 c2 (wrong count), x01 c1 (ID R9 not in the graph)
        self.assertEqual((r["value"], r["denominator"]), ("3", "5"))
        r = rows["identifier accuracy (shown claims)"]
        self.assertEqual((r["value"], r["denominator"]), ("6", "7"))  # R9 is the one bad ID
        r = rows["abstention accuracy (correct-abstain + answered) / questions"]
        self.assertEqual((r["value"], r["denominator"]), ("4", "5"))


if __name__ == "__main__":
    unittest.main()
