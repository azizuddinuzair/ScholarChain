"""Tests for evaluation/tools/perf_cost.py on generated fixtures (hand-checked values)."""

import csv
import json
import os
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "tools"))
import perf_cost  # noqa: E402


class PerfCostTest(unittest.TestCase):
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

    def read(self, path, delim=","):
        with open(path, encoding="utf-8") as f:
            return list(csv.DictReader(f, delimiter=delim))

    def test_recovery(self):
        req = self.write("requests.csv", "start_utc,latency_ms,http_status,route\n"
                         "2026-11-26T07:06:50.000Z,100,200,r\n"
                         "2026-11-26T07:07:05.000Z,900,502,r\n"
                         "2026-11-26T07:07:20.000Z,5000,000,r\n"
                         "2026-11-26T07:07:40.000Z,120,200,r\n"
                         "2026-11-26T07:07:45.000Z,110,200,r\n")
        stop = self.write("stop.txt", "2026-11-26T07:07:02Z\n")
        met = self.write("metrics.csv", "timestamp_utc,metric_id,namespace,metric_name,stat,dimensions,value\n"
                         "2026-11-26T07:06:00Z,running,x,y,z,d,1\n"
                         "2026-11-26T07:07:00Z,running,x,y,z,d,0\n"
                         "2026-11-26T07:08:00Z,running,x,y,z,d,1\n"
                         "2026-11-26T07:30:00Z,running,x,y,z,d,1\n")
        out = os.path.join(self.d, "rec.csv")
        perf_cost.main(["recovery", "--requests", req, "--stop-utc", stop, "--metrics", met, "--out", out])
        r = {x["metric"]: x["value"] for x in self.read(out)}
        self.assertEqual(r["requests before stop / after stop"], "1/4")
        self.assertEqual(r["errors after stop (5xx or no response)"], "2")
        self.assertEqual(r["seconds from stop to last non-2xx"], "18.000")
        self.assertEqual(r["seconds from stop to first 2xx after the last non-2xx"], "38.000")
        self.assertEqual(r["largest gap between request starts (s)"], "20.000")
        self.assertEqual(r["CloudWatch running (60 s periods, minute start, AWS clock) around the stop"],
                         "07:06=1 07:07=0 07:08=1")  # 07:30 is outside the -180 s .. +300 s window

    def test_emr(self):
        rec = self.write("run-record.txt", "label=w1\ncommit=abcdef1234567890\nworks=10000\nhalves=spark\n"
                         "spark_cluster_timeline=2026-11-25T20:00:00.000000-06:00 2026-11-25T20:05:00.000000-06:00 2026-11-25T20:30:00.000000-06:00\n"
                         "spark_steps=02-collect-spark-event-logs:COMPLETED:2026-11-25T20:28:00.000000-06:00:2026-11-25T20:28:06.000000-06:00;"
                         "01-spark-graph-pipeline:COMPLETED:2026-11-25T20:05:01.000000-06:00:2026-11-25T20:27:01.000000-06:00\n"
                         "spark_result=COMPLETED\nspark_shape=1 x m5.xlarge\n")
        none = self.write("run-record-2.txt", "label=w0\ncommit=1234\nworks=10000\nhalves=hadoop\n")
        out = os.path.join(self.d, "emr.csv")
        perf_cost.main(["emr", "--records", rec, none, "--out", out])
        rows = self.read(out)
        done = next(r for r in rows if r["label"] == "w1")
        self.assertEqual((done["provisioning_s"], done["step_s"], done["cluster_lifetime_s"]), ("300.0", "1320.0", "1800.0"))
        self.assertEqual(next(r for r in rows if r["label"] == "w0")["half_result"], "NOT_STARTED")

    def test_neptune_latency_cost(self):
        rec = self.write("load-record.txt", "started_utc=2026-11-26T05:39:38Z\nloader_options=format opencypher, mode NEW\n"
                         "run_dir=target/load-v2/run=x\nnodes_status=LOAD_COMPLETED\nnodes_total_records=10\nnodes_seconds=416\n"
                         "edges_status=LOAD_COMPLETED\nedges_total_records=20\nedges_seconds=1286\n")
        out = os.path.join(self.d, "nep.csv")
        perf_cost.main(["neptune", "--records", rec, "--out", out])
        rows = self.read(out)
        self.assertEqual([(r["element"], r["seconds"]) for r in rows], [("nodes", "416"), ("edges", "1286")])
        tsv = self.write("results.tsv", "check\tmethod\tpath\texpected\tstatus\tlatency_ms\ttrace_id\tresult\n"
                         "query\tPOST\t/v1/query\t200,202\t202\t27093\tt\tPASS\n"
                         "known-answer\t-\t/v1/query\t-\t-\t0\tnone\tPASS\n"
                         "graph-probe\tGET\t/v1/query/graph-probe?researcherId=x\t200\t200\t5488\tt\tPASS\n")
        out = os.path.join(self.d, "lat.csv")
        perf_cost.main(["latency", "--results", f"d01={tsv}", "--out", out])
        rows = self.read(out)
        self.assertEqual([(r["check"], r["path"], r["latency_ms"]) for r in rows],
                         [("query", "/v1/query", "27093"), ("graph-probe", "/v1/query/graph-probe", "5488")])
        led = self.write("ledger.jsonl", "\n".join(json.dumps(x) for x in [
            {"operation": "MESSAGES", "inputTokens": 100, "outputTokens": 10, "costUsd": 0.01, "status": "SUCCEEDED"},
            {"operation": "COUNT_TOKENS", "inputTokens": 999, "outputTokens": 0, "costUsd": 0, "status": "SUCCEEDED"},
            {"operation": "MESSAGES", "inputTokens": 50, "outputTokens": 5, "costUsd": 0.0025, "status": "PERMANENT_FAILURE"},
        ]) + "\n")
        out = os.path.join(self.d, "cost.csv")
        perf_cost.main(["llm-cost", "--ledgers", f"x={led}", "--out", out])
        r = self.read(out)[0]
        self.assertEqual((r["messages_calls"], r["input_tokens"], r["output_tokens"], r["cost_usd"]),
                         ("2", "150", "15", "0.0125000"))
        self.assertEqual(r["statuses"], "PERMANENT_FAILURE=1;SUCCEEDED=1")


if __name__ == "__main__":
    unittest.main()
