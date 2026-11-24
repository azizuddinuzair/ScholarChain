"""Unit tests for tools.collect: query building, response parsing, poll rows, ARN handling.
No AWS call is made: aws_json is never reached in these tests (it is also patched to fail)."""

import contextlib
import io
import json
import os
import tempfile
import unittest
from unittest import mock

from tools import collect
from tools.common import read_csv

SPECS = collect.metric_specs("scholarchain-course", "evidence-graph-api", "app/scholarchain-course-alb/abc", "targetgroup/scholarchain-course-evgraph/def")

RESPONSE = {
    "MetricDataResults": [
        {"Id": "running", "Label": "RunningTaskCount Average",
         "Timestamps": ["2026-11-24T10:00:00+00:00", "2026-11-24T10:01:00+00:00"], "Values": [1.0, 2.5],
         "StatusCode": "PartialData"},
        {"Id": "cpu", "Timestamps": ["2026-11-24T10:00:00Z"], "Values": [61.25], "StatusCode": "Complete"},
        {"Id": "running", "Timestamps": ["2026-11-24T04:02:00-06:00"], "Values": [4.0], "StatusCode": "Complete"},
    ]
}


class ArnSuffixTest(unittest.TestCase):
    def test_suffixes(self):
        self.assertEqual(
            collect.lb_suffix_from_arn("arn:aws:elasticloadbalancing:us-east-2:123456789012:loadbalancer/app/x-alb/50dc6c495c0c9188"),
            "app/x-alb/50dc6c495c0c9188",
        )
        self.assertEqual(
            collect.tg_suffix_from_arn("arn:aws:elasticloadbalancing:us-east-2:123456789012:targetgroup/x-evgraph/73e2d6bc24d8a067"),
            "targetgroup/x-evgraph/73e2d6bc24d8a067",
        )
        with self.assertRaises(ValueError):
            collect.tg_suffix_from_arn("arn:aws:ecs:us-east-2:123456789012:task/c/abc")


class QueryTest(unittest.TestCase):
    def test_required_metrics_present(self):
        q = collect.build_queries(SPECS, 60)
        names = {(x["MetricStat"]["Metric"]["Namespace"], x["MetricStat"]["Metric"]["MetricName"]) for x in q}
        for required in [
            ("ECS/ContainerInsights", "RunningTaskCount"), ("ECS/ContainerInsights", "DesiredTaskCount"),
            ("AWS/ECS", "CPUUtilization"), ("AWS/ApplicationELB", "RequestCountPerTarget"),
            ("AWS/ApplicationELB", "TargetResponseTime"), ("AWS/ApplicationELB", "HTTPCode_Target_5XX_Count"),
        ]:
            self.assertIn(required, names)
        self.assertTrue(all(x["MetricStat"]["Period"] == 60 for x in q))
        self.assertEqual(len({x["Id"] for x in q}), len(q))
        running = next(x for x in q if x["Id"] == "running")
        self.assertEqual(running["MetricStat"]["Metric"]["Dimensions"], [
            {"Name": "ClusterName", "Value": "scholarchain-course"},
            {"Name": "ServiceName", "Value": "evidence-graph-api"},
        ])


class MetricRowsTest(unittest.TestCase):
    def test_merge_pages_normalize_utc_and_status(self):
        rows, status = collect.metric_rows(RESPONSE, SPECS)
        self.assertEqual([(r[0], r[1], r[6]) for r in rows], [
            ("2026-11-24T10:00:00Z", "cpu", "61.25"),
            ("2026-11-24T10:00:00Z", "running", "1"),
            ("2026-11-24T10:01:00Z", "running", "2.5"),
            ("2026-11-24T10:02:00Z", "running", "4"),  # 04:02 -06:00 == 10:02 UTC
        ])
        self.assertEqual(status["running"], "PartialData")
        self.assertEqual(status["cpu"], "Complete")
        self.assertEqual(status["desired"], "NoData")

    def test_unknown_id_refused(self):
        with self.assertRaises(ValueError):
            collect.metric_rows({"MetricDataResults": [{"Id": "zzz", "Timestamps": [], "Values": []}]}, SPECS)

    def test_from_response_cli_writes_new_files_without_aws(self):
        with tempfile.TemporaryDirectory() as d, mock.patch.object(collect, "aws_json", side_effect=AssertionError("no AWS")):
            resp = os.path.join(d, "resp.json")
            with open(resp, "w", encoding="utf-8") as fh:
                json.dump(RESPONSE, fh)
            out = os.path.join(d, "metrics")
            with contextlib.redirect_stdout(io.StringIO()):
                collect.main(["metrics", "--region", "us-east-2", "--cluster", "scholarchain-course",
                              "--start", "2026-11-24T09:55:00Z", "--end", "2026-11-24T10:30:00Z",
                              "--out-dir", out, "--from-response", resp])
            rows = read_csv(os.path.join(out, "metrics.csv"))
            self.assertEqual(len(rows), 4)
            with self.assertRaises(SystemExit):  # the directory is no longer empty
                collect.main(["metrics", "--region", "us-east-2", "--cluster", "c",
                              "--start", "2026-11-24T09:55:00Z", "--end", "2026-11-24T10:30:00Z",
                              "--out-dir", out, "--from-response", resp])

    def test_range_and_zone_checks(self):
        base = ["metrics", "--region", "us-east-2", "--cluster", "c", "--out-dir", "unused", "--dry-run",
                "--load-balancer", "app/a/b", "--target-group", "targetgroup/a/b"]
        with self.assertRaises(SystemExit):
            collect.main(base + ["--start", "2026-11-24T10:00:00Z", "--end", "2026-11-25T10:00:01Z"])
        with self.assertRaises(ValueError):
            collect.main(base + ["--start", "2026-11-24T10:00:00", "--end", "2026-11-24T11:00:00Z"])


class PollRowsTest(unittest.TestCase):
    def test_rows(self):
        services = {"services": [{"desiredCount": 1, "runningCount": 1, "pendingCount": 1, "events": []}]}
        tasks = {"tasks": [
            {"taskArn": "arn:aws:ecs:us-east-2:123456789012:task/scholarchain-course/bbb222", "lastStatus": "PENDING",
             "desiredStatus": "RUNNING", "createdAt": "2026-11-24T11:00:08.250000+00:00",
             "attachments": [{"details": [{"name": "privateIPv4Address", "value": "10.0.1.20"}]}]},
            {"taskArn": "arn:aws:ecs:us-east-2:123456789012:task/scholarchain-course/aaa111", "lastStatus": "RUNNING",
             "desiredStatus": "RUNNING", "createdAt": "2026-11-24T10:29:00+00:00", "startedAt": "2026-11-24T10:30:00+00:00",
             "attachments": [{"details": [{"name": "privateIPv4Address", "value": "10.0.1.10"}]}]},
        ]}
        health = {"TargetHealthDescriptions": [
            {"Target": {"Id": "10.0.1.10", "Port": 8081}, "TargetHealth": {"State": "healthy"}},
            {"Target": {"Id": "10.0.1.99", "Port": 8081}, "TargetHealth": {"State": "draining"}},
        ]}
        srow, trows = collect.poll_rows("2026-11-24T11:00:10.000Z", services, tasks, health)
        self.assertEqual(srow, ["2026-11-24T11:00:10.000Z", 1, 1, 1, 1, 0, 0, 1, 0])
        self.assertEqual(trows[0], ["2026-11-24T11:00:10.000Z", "aaa111", "RUNNING", "RUNNING",
                                    "2026-11-24T10:29:00.000Z", "2026-11-24T10:30:00.000Z", "", "10.0.1.10", "healthy"])
        self.assertEqual(trows[1][1], "bbb222")
        self.assertEqual(trows[1][4], "2026-11-24T11:00:08.250Z")
        self.assertEqual(trows[1][8], "not-registered")
        self.assertNotIn("123456789012", json.dumps([srow, trows]))  # task IDs only, never ARNs


class ReadOnlyGuardTest(unittest.TestCase):
    def test_mutating_call_refused_before_any_process(self):
        from tools import common
        with mock.patch.object(common.subprocess, "run", side_effect=AssertionError("no process")):
            for svc, op in [("ecs", "stop-task"), ("ecs", "update-service"), ("emr", "terminate-job-flows"),
                            ("cloudwatch", "put-metric-data")]:
                with self.assertRaises(SystemExit):
                    common.aws_json("us-east-2", svc, op, [])


if __name__ == "__main__":
    unittest.main()
