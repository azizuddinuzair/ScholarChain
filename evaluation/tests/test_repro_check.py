"""Tests for evaluation/tools/repro_check.py on generated fixtures (hand-checked)."""

import csv
import json
import os
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "tools"))
import repro_check  # noqa: E402


class ReproCheckTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.d = self.tmp.name

    def tearDown(self):
        self.tmp.cleanup()

    def write(self, name, text):
        p = os.path.join(self.d, name)
        with open(p, "w", encoding="utf-8") as f:
            f.write(text)
        return p

    def test_collect_and_derive(self):
        dep = self.write("deploy.log", "noise\n[deploy] working tree: clean\nApply complete! Resources: 3 added, 0 changed, 0 destroyed.\n"
                         "[deploy] RESULT: DEPLOYED plan abc at commit def. account 123456789012\n")
        bad = self.write("sbt.log", "[info] Passed: Total 5, Failed 0\n[error] boom\n[success] Total time: 9 s\n")
        g1 = self.write("g1.json", json.dumps({"nodes": {"a": 1}, "edges": {}, "orphans": {}, "coauthorSupport": {},
                                               "degreeAgreement": {}, "windows": {}, "startedAt": "x"}))
        g2 = self.write("g2.json", json.dumps({"nodes": {"a": 1}, "edges": {}, "orphans": {}, "coauthorSupport": {},
                                               "degreeAgreement": {}, "windows": {}, "startedAt": "y"}))
        hdr = ",".join(["mode", "run"] + list(repro_check.RETRIEVAL_COLUMNS)) + "\n"
        r1 = self.write("r1.csv", hdr + "g,a,q1,ranked,10,10,10,1,1,true,1,,false\n")
        r2 = self.write("r2.csv", hdr + "g,b,q1,ranked,10,10,9,0.9,1,false,1,,false\n")
        led = self.write("l.jsonl", json.dumps({"operation": "MESSAGES", "costUsd": 0.1}) + "\n"
                         + json.dumps({"operation": "MESSAGES", "costUsd": 0.2}) + "\n")
        out = os.path.join(self.d, "raw.json")
        repro_check.main(["collect", "--logs", f"deploy={dep}", f"sbt={bad}", "--graph-checks", g1, g2,
                          "--retrieval", r1, r2, "--ledger-sum", led, "--quoted-total", "0.3",
                          "--quoted-source", "x", "--out", out])
        with open(out, encoding="utf-8") as f:
            raw = json.load(f)
        texts = [x["text"] for x in raw["logs"][0]["lines"]]
        self.assertIn("[deploy] RESULT: DEPLOYED plan abc at commit def. account ********9012", texts)
        comps = {c["name"]: c for c in raw["comparisons"]}
        self.assertTrue(comps["graph-checks"]["equal"])  # startedAt differs but is not compared
        self.assertEqual(comps["retrieval"]["differingQuestions"], ["q1"])
        self.assertTrue(comps["ledger-sum"]["equal"])
        tab = os.path.join(self.d, "t.csv")
        repro_check.main(["derive", "--raw", out, "--pending", "fresh clone=human, 2026-11-30", "--out", tab])
        with open(tab, encoding="utf-8") as f:
            rows = {r["item"]: r["status"] for r in csv.DictReader(f)}
        self.assertEqual(rows["deploy"], "verified")
        self.assertEqual(rows["sbt"], "not shown")  # an [error] line is present
        self.assertEqual(rows["reproduction: retrieval"], "differs")
        self.assertEqual(rows["fresh clone"], "pending")


if __name__ == "__main__":
    unittest.main()
