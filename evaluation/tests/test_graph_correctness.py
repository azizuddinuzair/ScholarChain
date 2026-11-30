"""Tests for evaluation/tools/graph_correctness.py on a hand-built 4-researcher load fixture.

Hand-checked expectations (fixtures/load-small/run=fx):
  E1 R1-R2 all-years jpc 2, reps W1,W2: shared works W1(2010), W2(2012) -> supported, count and years agree
  E2 R1-R3 jpc 1, rep W2: shared W2 and the yearless W3 -> only W2 counts -> agrees
  E3 R2-R3 jpc 2, rep W2: shared W2 only -> supported, count differs by -1
  E4 R2-R4 jpc 1, rep W4: R4 authored nothing -> unsupported, count differs by -1, rep not shared
  E5 R2-R1 duplicates E1 in the same window (non-canonical order)
  Degrees from edges: R1 3/5, R2 4/7, R3 2/3, R4 1/1; metrics say R1 2/3, R2 3/5, R3 2/3, R4 1/1,
  and R3 in y2005-2014 0/0 -> 3 of 5 rows agree on both.
"""

import json
import os
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "tools"))
import graph_correctness  # noqa: E402

FIX = os.path.join(HERE, "fixtures", "load-small", "run=fx")


class GraphCorrectnessTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        out = os.path.join(cls.tmp.name, "raw")
        graph_correctness.main(["collect", "--load-dir", FIX, "--out-dir", out, "--sample", "20",
                                "--seed", "16", "--no-sha256"])
        with open(os.path.join(out, "graph-checks.json"), encoding="utf-8") as f:
            cls.c = json.load(f)
        with open(os.path.join(out, "provenance-sample.json"), encoding="utf-8") as f:
            cls.s = json.load(f)
        cls.out = out

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def test_file_row_counts_against_manifest(self):
        bad = [f["path"] for f in self.c["files"] if not f["rowCountMatches"]]
        self.assertEqual(bad, ["run=fx/neptune/nodes/Venue/part-00000.csv"])  # manifest says 3, file has 2
        self.assertEqual(len(self.c["files"]), 8)

    def test_nodes(self):
        n = self.c["nodes"]
        self.assertEqual(n["Work"]["rows"], 5)
        self.assertEqual(n["Work"]["duplicateIdSameLabel"], 1)
        self.assertEqual(n["Work"]["noYear"], 1)
        self.assertEqual(n["Work"]["noDoiAndNoDblpKey"], 1)
        self.assertEqual(n["Researcher"]["graphRunIdMismatch"], 1)
        self.assertEqual(self.c["windows"], {"all-years": [1000, 9999], "y2005-2014": [2005, 2014]})

    def test_referential_integrity(self):
        e = self.c["edges"]
        self.assertEqual(e["AUTHORED"]["startMissing"], 1)  # R9
        self.assertNotIn("endMissing", e["AUTHORED"])
        self.assertNotIn("duplicateEdgeId", e["COAUTHORED_WITH"])
        self.assertEqual(e["COAUTHORED_WITH"]["duplicatePairInWindow"], 1)
        self.assertEqual(e["COAUTHORED_WITH"]["nonCanonicalOrder"], 1)
        self.assertNotIn("selfLoop", e["COAUTHORED_WITH"])

    def test_orphans(self):
        o = self.c["orphans"]
        self.assertEqual(o["researcherWithoutAuthored"], 1)
        self.assertEqual(o["workWithoutAuthored"], 1)
        self.assertEqual(o["workWithVenueIdWithoutPublishedIn"], 1)
        self.assertEqual(o["venueWithoutPublishedIn"], 1)
        self.assertEqual(o["researcherMetricsWithoutHasMetrics"], 1)
        self.assertEqual(o["researcherWithoutCoauthorEdge"], 0)

    def test_coauthor_support(self):
        s = self.c["coauthorSupport"]
        self.assertEqual(s["edges"], 5)
        self.assertEqual(s["supportedBySharedWork"], 4)
        self.assertEqual(s["jointCountEqualsSharedWorks"], 3)
        self.assertEqual(s["jointCountDiffersBy=-1"], 2)
        self.assertEqual(s["yearsEqualSharedWorks"], 4)
        self.assertEqual(s["representativeWorksAllShared"], 4)
        self.assertEqual(self.c["examples"]["coauthorUnsupported"], ["E4"])

    def test_degree_agreement(self):
        d = self.c["degreeAgreement"]
        self.assertEqual(d["metricsRows"], 5)
        self.assertEqual(d["distinctCoauthorCountEqualsEdgeDegree"], 3)
        self.assertEqual(d["weightedDegreeEqualsEdgeWeightSum"], 3)

    def test_provenance_sample(self):
        self.assertEqual(self.s["sampled"], 5)
        traced = sorted(x["edge"]["edgeId"] for x in self.s["edges"] if x["traced"])
        # E2 and E3 cite mention m5, whose entity link names R1 instead of R3; E4 has no AUTHORED rows.
        # E1 and E5 cite m2, which has no cache item: counted as absent, not failed (traced-v2).
        self.assertEqual(traced, ["E1", "E5"])
        self.assertEqual(self.s["tracedCount"], 2)
        self.assertTrue(self.s["rule"].startswith("traced-v2"))
        e1 = next(x for x in self.s["edges"] if x["edge"]["edgeId"] == "E1")
        w1 = next(t for t in e1["works"] if t["workId"] == "W1")
        self.assertEqual((w1["mentionLinksPresent"], w1["mentionLinksAgreeing"]), (1, 1))

    def test_entity_link_cache_agreement(self):
        a = self.c["edges"]["AUTHORED"]
        self.assertEqual(a["mentionWithEntityLinkItem"], 4)  # m1, m3, m4, m5
        self.assertEqual(a["entityLinkAgrees"], 3)  # m5 names R1, the AUTHORED row says R3
        self.assertEqual(self.c["entityLinkCache"], {"items": 5, "itemsMatchingAnAuthoredMention": 4,
                                                     "itemsWithoutAuthoredMention": 1})

    def test_reservoir_is_seeded(self):
        out2 = os.path.join(self.tmp.name, "raw2")
        graph_correctness.main(["collect", "--load-dir", FIX, "--out-dir", out2, "--sample", "2",
                                "--seed", "16", "--no-sha256"])
        out3 = os.path.join(self.tmp.name, "raw3")
        graph_correctness.main(["collect", "--load-dir", FIX, "--out-dir", out3, "--sample", "2",
                                "--seed", "16", "--no-sha256"])
        ids = []
        for o in (out2, out3):
            with open(os.path.join(o, "provenance-sample.json"), encoding="utf-8") as f:
                ids.append([x["edge"]["edgeId"] for x in json.load(f)["edges"]])
        self.assertEqual(ids[0], ids[1])
        self.assertEqual(len(ids[0]), 2)

    def test_refuses_to_overwrite(self):
        with self.assertRaises(SystemExit):
            graph_correctness.main(["collect", "--load-dir", FIX, "--out-dir", self.out, "--seed", "16",
                                    "--no-sha256"])

    def test_derive_table(self):
        out = os.path.join(self.tmp.name, "derived.csv")
        graph_correctness.main(["derive", "--raw", os.path.join(self.out, "graph-checks.json"),
                                "--sample", os.path.join(self.out, "provenance-sample.json"), "--out", out])
        import csv
        with open(out, encoding="utf-8") as f:
            rows = {r["metric"]: r for r in csv.DictReader(f)}
        r = rows["coauthor edges backed by a shared work in the window (support rate)"]
        self.assertEqual((r["count"], r["denominator"], r["rate"]), ("4", "5", "0.800000"))
        r = rows["relationship endpoints missing (dangling references)"]
        self.assertEqual((r["count"], r["denominator"]), ("1", str(2 * (8 + 2 + 4 + 5))))

    def test_spark_tests(self):
        out = os.path.join(self.tmp.name, "spark.json")
        graph_correctness.main(["spark-tests", "--test-root", os.path.join(HERE, "fixtures", "spark-tests"),
                                "--sbt-log", os.path.join(HERE, "fixtures", "spark-tests", "sbt.log"),
                                "--out", out])
        with open(out, encoding="utf-8") as f:
            t = json.load(f)
        self.assertEqual(list(t["suites"]), ["ComponentsSuite"])  # SettingsSuite names no graph property
        self.assertEqual(t["results"]["ComponentsSuite"]["failed"], 0)
        self.assertEqual(t["results"]["ComponentsSuite"]["total"], 2)
        self.assertEqual(t["casesByProperty"]["k-core"], ["ComponentsSuite: coreness of a star is 1 everywhere"])
        self.assertTrue(t["sbtLog"]["lastSuccessLine"].startswith("[success] Total time: 9 s"))


if __name__ == "__main__":
    unittest.main()
