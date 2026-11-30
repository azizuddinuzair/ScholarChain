"""Tests for evaluation/tools/retrieval_eval.py on a generated miniature run (hand-checked values)."""

import csv
import json
import os
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "tools"))
import retrieval_eval  # noqa: E402


def item(qid, pos, ev):
    return {"Item": {"queryId": {"S": qid}, "section": {"S": "GRAPH"}, "position": {"N": str(pos)},
                     "itemJson": {"S": json.dumps(ev)}}}


def metric_rank(rid, rank, value, prop="distinctCoauthorCount", w="all-years"):
    return {"evidenceType": "METRIC_RECORD", "graph": {"windowId": w},
            "fields": {"researcherId": rid, "rankProperty": prop, "rank": str(rank), "rankValue": str(value)}}


def semantic(eid, score, doc="researcher-profile", mode="topic-candidate", key=None):
    return {"evidenceType": "SEMANTIC_CONTEXT", "graph": None,
            "fields": {"entityId": eid, "documentType": doc, "retrievalMode": mode},
            "semantic": {"score": score, "vectorKey": key or eid}}


BENCH = {"questions": [
    {"id": "b01", "category": "breadth", "expected": {
        "kind": "rank", "property": "distinctCoauthorCount", "windowId": "all-years",
        "ranking": [{"rank": 1, "researcherId": "A", "value": "9"}, {"rank": 2, "researcherId": "B", "value": "8"},
                    {"rank": 3, "researcherId": "C", "value": "7"}, {"rank": 4, "researcherId": "D", "value": "6"}]}},
    {"id": "d01", "category": "direct-coauthors", "expected": {
        "kind": "coauthors", "researcherId": "A", "windowId": "all-years",
        "coauthors": [{"coauthorId": "B", "jointPublicationCount": "3"}, {"coauthorId": "C", "jointPublicationCount": "2"}]}},
    {"id": "t01", "category": "team-size", "expected": {
        "kind": "teamSize", "researcherId": "A", "windowId": "all-years",
        "fields": {"maximumCoauthorsOnOnePaper": "5", "maximumTeamWorkIds": ["W1"]}}},
    {"id": "p03", "category": "shortest-path", "expected": {
        "kind": "pathFact", "windowId": "all-years", "status": "NOT_CONNECTED_WITHIN_MAX_DEPTH"}},
    {"id": "a01", "category": "ambiguous-name", "expected": {
        "kind": "ambiguous", "abstentionReasons": ["AMBIGUOUS_NAME"]}},
    {"id": "s01", "category": "topic", "expected": {
        "kind": "topic", "workId": "W7", "relevantInSubset": ["X", "Y"]}},
]}


class RetrievalEvalTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        d = self.tmp.name
        self.run = os.path.join(d, "run")
        os.makedirs(self.run)
        answers = [
            {"queryId": "b01", "abstained": False, "abstentionReasons": []},
            {"queryId": "d01", "abstained": False, "abstentionReasons": []},
            {"queryId": "t01", "abstained": False, "abstentionReasons": []},
            {"queryId": "p03", "abstained": False, "abstentionReasons": []},
            {"queryId": "a01", "abstained": True, "abstentionReasons": ["AMBIGUOUS_NAME"]},
            {"queryId": "s01", "abstained": False, "abstentionReasons": []},
            {"queryId": "ka-r01", "abstained": False, "abstentionReasons": []},
            {"queryId": "ka-r02", "abstained": False, "abstentionReasons": []},
        ]
        items = [
            # b01: retrieved B, A, C, E -> top-4 holds A, B, C (3 of 4); A at position 2; B's value is wrong
            item("b01", 0, metric_rank("B", 1, 7)), item("b01", 1, metric_rank("A", 2, 9)),
            item("b01", 2, metric_rank("C", 3, 7)), item("b01", 3, metric_rank("E", 4, 5)),
            # a ranked item of another window must be ignored
            item("b01", 4, metric_rank("D", 5, 6, w="y2015-2026")),
            # d01: exact
            item("d01", 0, {"evidenceType": "COAUTHOR_EDGE", "graph": {"windowId": "all-years"},
                            "fields": {"researcherId": "A", "coauthorId": "C", "coauthorRank": "2", "all-years.jointPublicationCount": "2"}}),
            item("d01", 1, {"evidenceType": "COAUTHOR_EDGE", "graph": {"windowId": "all-years"},
                            "fields": {"researcherId": "A", "coauthorId": "B", "coauthorRank": "1", "all-years.jointPublicationCount": "3"}}),
            # t01: metric present, one of two fields right, WORK present
            item("t01", 0, {"evidenceType": "METRIC_RECORD", "graph": {"windowId": "all-years"},
                            "fields": {"researcherId": "A", "maximumCoauthorsOnOnePaper": "4", "maximumTeamWorkIds": "[\"W1\"]"}}),
            item("t01", 1, {"evidenceType": "WORK", "graph": None, "fields": {"workId": "W1"}}),
            # s01: Z (0.9), Y (0.8), X (0.1): Y at 2 -> RR 0.5; top-2 holds one of two relevant
            item("s01", 0, semantic("Z", 0.9)), item("s01", 1, semantic("X", 0.1)), item("s01", 2, semantic("Y", 0.8)),
            # ka-r01: expected Q at rank 1 of its type; a paper item with a higher score is ignored
            item("ka-r01", 0, semantic("P", 0.99, doc="paper-abstract", mode="similarity")),
            item("ka-r01", 1, semantic("Q", 0.5)), item("ka-r01", 2, semantic("R", 0.4)),
            # ka-r02: expected S is absent
            item("ka-r02", 0, semantic("T", 0.5)),
        ]
        with open(os.path.join(self.run, "answers.jsonl"), "w", encoding="utf-8") as f:
            for a in answers:
                f.write(json.dumps(a) + "\n")
        with open(os.path.join(self.run, "EvidenceBundle.jsonl"), "w", encoding="utf-8") as f:
            f.write(json.dumps({"Item": {"queryId": {"S": "b01"}, "evidenceId": {"S": "bundle"}}}) + "\n")
            for it in items:
                f.write(json.dumps(it) + "\n")
        self.bench = os.path.join(d, "bench.json")
        with open(self.bench, "w", encoding="utf-8") as f:
            json.dump(BENCH, f)
        self.ka = os.path.join(d, "ka.json")
        with open(self.ka, "w", encoding="utf-8") as f:
            json.dump({"queries": [
                {"id": "r01", "documentType": "researcher-profile", "expectedEntityId": "Q"},
                {"id": "r02", "documentType": "researcher-profile", "expectedEntityId": "S"},
                {"id": "i01", "documentType": "topic-institution-summary", "expectedEntityId": "I"},
            ]}, f)

    def tearDown(self):
        self.tmp.cleanup()

    def rows(self, path):
        with open(path, encoding="utf-8") as f:
            return {r["query_id"]: r for r in csv.DictReader(f)}

    def test_graph(self):
        out = os.path.join(self.tmp.name, "g.csv")
        retrieval_eval.main(["graph", "--benchmark", self.bench, "--run-dir", self.run, "--run-label", "fx", "--out", out])
        r = self.rows(out)
        b = r["b01"]
        self.assertEqual((b["k"], b["retrieved"], b["hits_at_k"]), ("4", "4", "3"))
        self.assertEqual(b["recall_at_k"], "0.750000")
        self.assertEqual(b["reciprocal_rank"], "0.500000")
        self.assertEqual(b["exact_order"], "false")
        self.assertEqual(b["value_accuracy"], "0.666667")  # A 9 ok, C 7 ok, B 7 != 8
        d = r["d01"]
        self.assertEqual((d["recall_at_k"], d["reciprocal_rank"], d["exact_order"], d["value_accuracy"]),
                         ("1.000000", "1.000000", "true", "1.000000"))
        t = r["t01"]
        self.assertEqual((t["metric_type"], t["target_hit"], t["value_accuracy"]), ("target", "true", "0.500000"))
        self.assertEqual(r["p03"]["target_hit"], "true")
        self.assertEqual((r["a01"]["metric_type"], r["a01"]["target_hit"]), ("abstention", "true"))
        self.assertEqual(r["s01"]["metric_type"], "not-graph")

    def test_vector(self):
        out = os.path.join(self.tmp.name, "v.csv")
        retrieval_eval.main(["vector", "--known-answer", self.ka, "--run-dir", self.run, "--run-label", "fx", "--out", out])
        r = self.rows(out)
        self.assertEqual((r["r01"]["reciprocal_rank"], r["r01"]["target_hit"]), ("1.000000", "true"))
        self.assertEqual((r["r02"]["reciprocal_rank"], r["r02"]["target_hit"]), ("0.000000", "false"))
        self.assertEqual(r["i01"]["metric_type"], "not-evaluated")

    def test_fused_and_summary(self):
        out = os.path.join(self.tmp.name, "f.csv")
        retrieval_eval.main(["fused", "--benchmark", self.bench, "--run-dir", self.run, "--run-label", "fx",
                             "--k", "2", "--out", out])
        r = self.rows(out)
        s = r["s01"]
        self.assertEqual((s["hits_at_k"], s["recall_at_k"], s["reciprocal_rank"]), ("1", "0.500000", "0.500000"))
        g = os.path.join(self.tmp.name, "g.csv")
        retrieval_eval.main(["graph", "--benchmark", self.bench, "--run-dir", self.run, "--run-label", "fx", "--out", g])
        summ = os.path.join(self.tmp.name, "s.csv")
        retrieval_eval.main(["summary", "--inputs", g, out, "--out", summ])
        with open(summ, encoding="utf-8") as f:
            rows = list(csv.DictReader(f))
        ranked = next(x for x in rows if x["mode"] == "graph-only" and x["metric_type"] == "ranked")
        self.assertEqual(ranked["questions"], "2")
        self.assertEqual(ranked["mean_recall_at_k"], "0.875000")
        self.assertEqual(ranked["mrr"], "0.750000")
        self.assertEqual(ranked["exact_order_count"], "1")

    def test_refuses_overwrite(self):
        out = os.path.join(self.tmp.name, "g.csv")
        retrieval_eval.main(["graph", "--benchmark", self.bench, "--run-dir", self.run, "--run-label", "fx", "--out", out])
        with self.assertRaises(SystemExit):
            retrieval_eval.main(["graph", "--benchmark", self.bench, "--run-dir", self.run, "--run-label", "fx", "--out", out])


if __name__ == "__main__":
    unittest.main()
