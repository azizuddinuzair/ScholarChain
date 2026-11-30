"""Tests for experiments/tools/factory.py on a generated two-phase record set (hand-checked)."""

import csv
import json
import os
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "tools"))
import factory  # noqa: E402

CONTRACT = "STATUS: {status}\nOWNER: {owner}\nWORK ORDER: x\nBLOCKED-ON OWNER: {bo}\nNEXT GATE: y\n"

FILES = {
    "phase-01/agent-report.md":
        "Report one\n" + CONTRACT.format(status="BLOCKED-ON", owner="build-engineer", bo="dependency-updater")
        + "Report two\n" + CONTRACT.format(status="COMPLETE", owner="build-engineer", bo="none")
        + CONTRACT.format(status="COMPLETE", owner="domain-engineer", bo="none"),
    "phase-01/review-report.md":
        "**Verdict: REQUEST_CHANGES.** One major finding.\n- **M1 (major).** a defect\n- **m1 (minor).** a nit\n"
        "Again: M1 (major) restated in the same block\nNo ownership violations found.\n"
        + CONTRACT.format(status="COMPLETE", owner="code-reviewer", bo="none")
        + "VERDICT: APPROVE\nm-R1 (minor, owner x) test gap\n"
        + CONTRACT.format(status="COMPLETE", owner="code-reviewer", bo="none"),
    "phase-01/repair-01.md": "human repair order\n",
    "phase-01/human-gate.md":
        "Incident: guard-dangerous.sh blocked one read-only grep; no workaround.\n"
        "Finished by hand: emptied the bucket.\n"
        "The reports were recorded verbatim by the human.\n"
        "An ownership violation was caught: the agent wrote another owner's file.\n",
    "phase-02/agent-report.md": CONTRACT.format(status="FAILED", owner="spark-engineer", bo="none"),
    "phase-02/human-gate.md": "One stop-hook warning after R1.\n",
}


class FactoryTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.runs = os.path.join(self.tmp.name, "agent-runs")
        for rel, text in FILES.items():
            p = os.path.join(self.runs, rel)
            os.makedirs(os.path.dirname(p), exist_ok=True)
            with open(p, "w", encoding="utf-8") as f:
                f.write(text)
        self.raw = os.path.join(self.tmp.name, "raw")
        factory.main(["collect", "--runs-dir", self.runs, "--out-dir", self.raw])
        with open(os.path.join(self.raw, "factory-metrics.json"), encoding="utf-8") as f:
            self.m = json.load(f)

    def tearDown(self):
        self.tmp.cleanup()

    def test_first_pass(self):
        fp = {(x["phase"], x["agent"]): x["status"] for x in self.m["firstPass"]}
        self.assertEqual(fp, {("phase-01", "build-engineer"): "BLOCKED-ON", ("phase-01", "domain-engineer"): "COMPLETE",
                              ("phase-02", "spark-engineer"): "FAILED"})

    def test_verdicts_findings_blocked(self):
        self.assertEqual(self.m["firstRoundVerdictByPhase"], {"phase-01": "REQUEST_CHANGES"})
        self.assertEqual([v["verdict"] for v in self.m["verdicts"]], ["REQUEST_CHANGES", "APPROVE"])
        self.assertEqual(self.m["findingsBySeverity"], {"major": 1, "minor": 2})  # M1 once per block; m1; m-R1
        self.assertEqual([(b["owner"], b["blockedOn"]) for b in self.m["blockedOn"]],
                         [("build-engineer", "dependency-updater")])
        self.assertEqual(self.m["perPhase"]["phase-01"]["repairIterations"], 1)

    def test_text_rules(self):
        c = self.m["matchCountsByRule"]
        self.assertEqual(c["hook_block"], 1)
        self.assertEqual(c["manual_intervention"], 1)
        self.assertEqual(c["human_rewrite"], 1)
        self.assertEqual(c["stop_hook_warning"], 1)
        self.assertEqual(c["incident"], 1)
        self.assertEqual(self.m["ownershipMentions"], {"total": 2, "negated": 1})

    def test_derive_and_refuse(self):
        out = os.path.join(self.tmp.name, "derived")
        factory.main(["derive", "--raw", os.path.join(self.raw, "factory-metrics.json"), "--out-dir", out])
        with open(os.path.join(out, "first-pass-by-agent.csv"), encoding="utf-8") as f:
            rows = {r["agent"]: r for r in csv.DictReader(f)}
        self.assertEqual(rows["build-engineer"]["first_pass_blocked_on"], "1")
        with open(os.path.join(out, "per-phase.csv"), encoding="utf-8") as f:
            pp = {r["phase"]: r for r in csv.DictReader(f)}
        self.assertEqual((pp["phase-01"]["findings_major"], pp["phase-01"]["ownership_violation_mentions_not_negated"]),
                         ("1", "1"))
        self.assertEqual(pp["TOTAL"]["first_round_verdict"], "APPROVE=0;REQUEST_CHANGES=1")
        with self.assertRaises(SystemExit):
            factory.main(["collect", "--runs-dir", self.runs, "--out-dir", self.raw])


if __name__ == "__main__":
    unittest.main()
