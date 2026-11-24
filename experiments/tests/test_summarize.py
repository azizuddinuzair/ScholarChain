"""Unit tests for tools.summarize on the synthetic fixtures (expected values computed by hand; the
arithmetic is written out next to each assertion)."""

import contextlib
import io
import json
import os
import tempfile
import unittest

from tools import summarize
from tools.common import parse_utc, read_csv

FIX = os.path.join(os.path.dirname(os.path.abspath(__file__)), "fixtures")


def fx(name):
    return os.path.join(FIX, name)


class LoadSummaryTest(unittest.TestCase):
    def test_classify(self):
        self.assertEqual(summarize.classify("200"), "ok_2xx")
        self.assertEqual(summarize.classify("429"), "rate_limited_429")
        self.assertEqual(summarize.classify("404"), "other_4xx")
        self.assertEqual(summarize.classify("503"), "server_5xx")
        self.assertEqual(summarize.classify("000"), "no_response")

    def test_per_step_values(self):
        rows = summarize.summarize_load(read_csv(fx("requests.csv")), read_csv(fx("steps.csv")))
        h = summarize.LOAD_HEADER
        s1, s2, total = (dict(zip(h, r)) for r in rows)
        # Step 1: latencies 100,200,300,400,500 -> p50 = 3rd (ceil 2.5) = 300, p95 = p99 = 5th = 500.
        # 2xx: 100,300,400 -> p50 = 2nd = 300, p95 = 3rd = 400. Errors: one 503 of 5 -> 0.2;
        # non-2xx: 429 + 503 = 2 of 5 -> 0.4. Throughput 5 / 60 s = 0.083.
        self.assertEqual(
            (s1["requests"], s1["ok_2xx"], s1["rate_limited_429"], s1["server_5xx"], s1["no_response"]),
            ("5", "3", "1", "1", "0"),
        )
        self.assertEqual((s1["error_rate"], s1["non_2xx_rate"], s1["throughput_rps"]), ("0.2000", "0.4000", "0.083"))
        self.assertEqual((s1["p50_ms"], s1["p95_ms"], s1["p99_ms"]), ("300.000", "500.000", "500.000"))
        self.assertEqual((s1["p50_2xx_ms"], s1["p95_2xx_ms"]), ("300.000", "400.000"))
        # Step 2: 50,60,70,80,90,10000.123 -> p50 = 3rd = 70, p95 = 6th (ceil 5.7) = 10000.123.
        # Errors: one 000 of 6 -> 0.1667 (the 404 is not an error); non-2xx 2 of 6 -> 0.3333.
        self.assertEqual((s2["error_rate"], s2["non_2xx_rate"]), ("0.1667", "0.3333"))
        self.assertEqual((s2["p50_ms"], s2["p95_ms"]), ("70.000", "10000.123"))
        self.assertEqual((s2["p50_2xx_ms"], s2["p95_2xx_ms"], s2["p99_2xx_ms"]), ("70.000", "90.000", "90.000"))
        # All: 11 requests, errors 503 + 000 = 2 -> 0.1818; p50 = 6th of 11 = 100;
        # 2xx (7 values 50,70,80,90,100,300,400): p50 = 4th = 90, p95 = 7th = 400. 11 / 120 s = 0.092.
        self.assertEqual((total["step"], total["requests"], total["error_rate"]), ("all", "11", "0.1818"))
        self.assertEqual((total["p50_ms"], total["p50_2xx_ms"], total["p95_2xx_ms"]), ("100.000", "90.000", "400.000"))
        self.assertEqual(total["throughput_rps"], "0.092")

    def test_cli_output_matches_expected_file(self):
        with tempfile.TemporaryDirectory() as d:
            out = os.path.join(d, "summary.csv")
            with contextlib.redirect_stdout(io.StringIO()):
                summarize.main(["load", "--requests", fx("requests.csv"), "--steps", fx("steps.csv"), "--out", out])
            with open(out, encoding="utf-8") as a, open(fx("expected-load-summary.csv"), encoding="utf-8") as b:
                self.assertEqual(a.read(), b.read())
            with self.assertRaises(FileExistsError):
                summarize.main(["load", "--requests", fx("requests.csv"), "--out", out])


class ScalingSummaryTest(unittest.TestCase):
    def test_from_metrics(self):
        series = summarize.running_series_from_metrics(read_csv(fx("metrics.csv")))
        mk = summarize.markers(read_csv(fx("phase-markers.csv")))
        r = summarize.summarize_scaling(series, mk["load_start"], mk["load_stop"], 4, 1)
        # The 09:58 value 4 is before load start and ignored; 4 is first reached at 10:05 -> 300 s.
        self.assertEqual(r["scale_out_reached"], parse_utc("2026-11-24T10:05:00Z"))
        self.assertEqual(r["scale_out_seconds"], 300.0)
        self.assertEqual(r["max_running"], 4.0)
        # The first value <= 1 at or after the 10:15 load stop is 10:33 -> 18 min = 1080 s
        # (1.5 at 10:30 does not count).
        self.assertEqual(r["scale_in_reached"], parse_utc("2026-11-24T10:33:00Z"))
        self.assertEqual(r["scale_in_seconds"], 1080.0)

    def test_not_reached(self):
        mk = summarize.markers(read_csv(fx("phase-markers.csv")))
        series = [(parse_utc("2026-11-24T10:01:00Z"), 2.0), (parse_utc("2026-11-24T10:20:00Z"), 1.0)]
        r = summarize.summarize_scaling(series, mk["load_start"], mk["load_stop"], 4, 1)
        self.assertIsNone(r["scale_out_seconds"])
        self.assertEqual(r["max_running"], 2.0)
        # Review m4: the count rose to 2 (> 1), so scale-in is still measured from load stop 10:15 to
        # the first sample <= 1 at or after max(10:15, peak 10:01): 10:20 -> 300 s.
        self.assertEqual(r["scale_in_seconds"], 300.0)
        self.assertEqual(r["scale_in_from"], "observed_max")

    def test_scale_in_after_peak_below_target(self):
        # Review m4 failing input: the series peaks at 3 (target 4) and returns to 1.
        mk = summarize.markers(read_csv(fx("phase-markers.csv")))
        series = [(parse_utc(t), v) for t, v in [
            ("2026-11-24T10:01:00Z", 1.0), ("2026-11-24T10:05:00Z", 3.0), ("2026-11-24T10:12:00Z", 3.0),
            ("2026-11-24T10:20:00Z", 2.0), ("2026-11-24T10:25:00Z", 1.0)]]
        r = summarize.summarize_scaling(series, mk["load_start"], mk["load_stop"], 4, 1)
        # peak 3 first at 10:05; first value <= 1 at or after max(10:15, 10:05) is 10:25 -> 600 s.
        self.assertIsNone(r["scale_out_reached"])
        self.assertEqual((r["max_running"], r["scale_in_seconds"], r["scale_in_from"]), (3.0, 600.0, "observed_max"))

    def test_no_rise_no_scale_in(self):
        mk = summarize.markers(read_csv(fx("phase-markers.csv")))
        series = [(parse_utc("2026-11-24T10:01:00Z"), 1.0), (parse_utc("2026-11-24T10:20:00Z"), 1.0)]
        r = summarize.summarize_scaling(series, mk["load_start"], mk["load_stop"], 4, 1)
        self.assertIsNone(r["scale_in_seconds"])
        self.assertEqual(r["scale_in_from"], "")

    def test_metrics_with_clock_offset(self):
        # Review M1: the workstation is 40.2 s behind AWS (fixtures/clock: mean of 40000 and 40400 ms).
        # Markers move onto the AWS clock: load start 10:00:40.2, load stop 10:15:40.2.
        # Scale-out: first CloudWatch sample >= 4 at or after 10:00:40.2 is 10:05:00 -> 259.8 s.
        # Scale-in: first sample <= 1 at or after 10:15:40.2 is 10:33:00 -> 1039.8 s.
        with tempfile.TemporaryDirectory() as d:
            out = os.path.join(d, "scaling.csv")
            with contextlib.redirect_stdout(io.StringIO()):
                summarize.main(["scaling", "--metrics", fx("metrics.csv"), "--markers", fx("phase-markers.csv"),
                                "--clock", fx("clock"), "--out", out])
            row = read_csv(out)[0]
        self.assertEqual((row["scale_out_seconds"], row["scale_in_seconds"]), ("259.800", "1039.800"))
        self.assertEqual(row["load_start_utc"], "2026-11-24T10:00:00.000Z")  # the recorded (workstation) marker
        self.assertTrue(row["clock_basis"].startswith("aws"))
        self.assertEqual(
            (row["clock_offset_applied_ms"], row["clock_offset_start_ms"], row["clock_offset_end_ms"],
             row["clock_uncertainty_ms"], row["clock_status"]),
            ("40200.000", "40000.000", "40400.000", "350.000", "start:ok;end:ok"),
        )

    def test_metrics_without_clock_is_labelled_mixed(self):
        with tempfile.TemporaryDirectory() as d:
            out = os.path.join(d, "scaling.csv")
            with contextlib.redirect_stdout(io.StringIO()):
                summarize.main(["scaling", "--metrics", fx("metrics.csv"), "--markers", fx("phase-markers.csv"), "--out", out])
            row = read_csv(out)[0]
        self.assertTrue(row["clock_basis"].startswith("MIXED"))
        self.assertEqual((row["clock_status"], row["clock_offset_applied_ms"]), ("not-measured", ""))

    def test_poll_with_clock_needs_no_correction(self):
        # Poll times and markers are both workstation clock: the offset is reported, not applied.
        series = summarize.running_series_from_poll(read_csv(fx("service.csv")))
        markers = os.path.join(FIX, "phase-markers.csv")
        with tempfile.TemporaryDirectory() as d:
            out = os.path.join(d, "scaling.csv")
            with contextlib.redirect_stdout(io.StringIO()):
                summarize.main(["scaling", "--poll", fx("service.csv"), "--markers", markers,
                                "--clock", fx("clock"), "--scale-out-target", "1", "--out", out])
            row = read_csv(out)[0]
        mk = summarize.markers(read_csv(markers))
        expect = summarize.summarize_scaling(series, mk["load_start"], mk["load_stop"], 1, 1)
        self.assertEqual(row["scale_out_seconds"], summarize.fmt_num(expect["scale_out_seconds"]))
        self.assertTrue(row["clock_basis"].startswith("workstation"))
        self.assertEqual(row["clock_offset_applied_ms"], "40200.000")

    def test_from_poll(self):
        series = summarize.running_series_from_poll(read_csv(fx("service.csv")))
        self.assertEqual([v for _, v in series], [1.0, 0.0, 1.0, 1.0, 1.0])

    def test_cli(self):
        with tempfile.TemporaryDirectory() as d:
            out = os.path.join(d, "scaling.csv")
            with contextlib.redirect_stdout(io.StringIO()):
                summarize.main(["scaling", "--metrics", fx("metrics.csv"), "--markers", fx("phase-markers.csv"), "--out", out])
            row = read_csv(out)[0]
            self.assertEqual((row["scale_out_seconds"], row["scale_in_seconds"]), ("300.000", "1080.000"))
            self.assertEqual(row["load_start_utc"], "2026-11-24T10:00:00.000Z")


class RecoverySummaryTest(unittest.TestCase):
    def test_replacement_times(self):
        stop = parse_utc("2026-11-24T11:00:00.000Z")
        r = summarize.summarize_recovery(
            read_csv(fx("tasks.csv")), read_csv(fx("service.csv")), stop, read_csv(fx("recovery-requests.csv"))
        )
        self.assertEqual(r["stopped_task_ids"], ["aaa111"])
        self.assertEqual(r["new_task_id"], "bbb222")
        # first seen 11:00:10 (10 s), RUNNING at the 11:00:45 poll (45 s), ECS startedAt 11:00:41.500
        # (41.5 s), healthy target at 11:01:30 (90 s); service recovered at 11:01:30 (90 s).
        self.assertEqual((r["first_seen"] - stop).total_seconds(), 10.0)
        self.assertEqual((r["running_poll"] - stop).total_seconds(), 45.0)
        self.assertEqual((r["started_at"] - stop).total_seconds(), 41.5)
        self.assertEqual((r["healthy_poll"] - stop).total_seconds(), 90.0)
        self.assertEqual((r["recovered"] - stop).total_seconds(), 90.0)
        # Window 11:00:00 .. 11:02:30 (healthy + 60 s): 5 requests (10:59:59 and 11:02:31 are outside);
        # errors 503 at 11:00:06, 000 at 11:00:20, 503 at 11:01:00 -> 3.
        self.assertEqual((r["req_n"], r["err_n"]), (5, 3))
        self.assertEqual(r["first_err"], parse_utc("2026-11-24T11:00:06Z"))
        self.assertEqual(r["last_err"], parse_utc("2026-11-24T11:01:00Z"))

    def test_cli(self):
        with tempfile.TemporaryDirectory() as d:
            out = os.path.join(d, "recovery.csv")
            with contextlib.redirect_stdout(io.StringIO()):
                summarize.main([
                    "recovery", "--tasks", fx("tasks.csv"), "--service", fx("service.csv"),
                    "--stop-utc", "2026-11-24T11:00:00.000Z", "--requests", fx("recovery-requests.csv"), "--out", out,
                ])
            row = read_csv(out)[0]
            self.assertEqual(
                (row["seconds_to_running_poll"], row["seconds_to_ecs_started_at"], row["seconds_to_healthy_target"]),
                ("45.000", "41.500", "90.000"),
            )
            self.assertEqual((row["errors_in_window"], row["requests_in_window"]), ("3", "5"))
            self.assertEqual(row["clock_status"], "not-measured")
            self.assertIn("uncorrected", row["clock_note"])

    def test_clock_offset_corrects_only_the_ecs_started_at_time(self):
        # Review M1: workstation 1.5 s behind AWS (fixtures/clock-small: mean of 1400 and 1600 ms,
        # uncertainty 50 + 200/2 = 150 ms). The stop (workstation 11:00:00.000) is 11:00:01.500 on
        # the AWS clock, so ECS startedAt 11:00:41.500 is 40.0 s after it (41.5 s uncorrected).
        # Poll-based times (workstation vs workstation) are unchanged: 45 s, 90 s, 90 s.
        with tempfile.TemporaryDirectory() as d:
            out = os.path.join(d, "recovery.csv")
            with contextlib.redirect_stdout(io.StringIO()):
                summarize.main([
                    "recovery", "--tasks", fx("tasks.csv"), "--service", fx("service.csv"),
                    "--stop-utc", "2026-11-24T11:00:00.000Z", "--requests", fx("recovery-requests.csv"),
                    "--clock", fx("clock-small"), "--out", out,
                ])
            row = read_csv(out)[0]
        self.assertEqual((row["seconds_to_ecs_started_at"], row["seconds_to_ecs_started_at_uncorrected"]), ("40.000", "41.500"))
        self.assertEqual((row["seconds_to_running_poll"], row["seconds_to_healthy_target"], row["seconds_to_service_recovered"]),
                         ("45.000", "90.000", "90.000"))
        self.assertEqual((row["clock_offset_applied_ms"], row["clock_uncertainty_ms"], row["clock_status"]),
                         ("1500.000", "150.000", "start:ok;end:ok"))
        self.assertNotIn("uncorrected", row["clock_note"])

    def test_stop_time_must_be_utc_z(self):
        with tempfile.TemporaryDirectory() as d:
            with self.assertRaises(ValueError):
                summarize.main([
                    "recovery", "--tasks", fx("tasks.csv"), "--service", fx("service.csv"),
                    "--stop-utc", "2026-11-24T05:00:00", "--out", os.path.join(d, "r.csv"),
                ])


class EmrSummaryTest(unittest.TestCase):
    RECORD = (
        "label=w10000-abc-20261124T095800Z\nworks=10000\ncluster_id=j-ABC\nfinal_cluster_state=TERMINATED\n"
        "start_utc=2026-11-24T09:58:00Z\nend_utc=2026-11-24T10:52:10Z\n"
    )
    CLUSTER = {"Cluster": {"Status": {"State": "TERMINATED", "Timeline": {
        "CreationDateTime": "2026-11-24T10:00:00+00:00", "ReadyDateTime": "2026-11-24T10:08:30+00:00",
        "EndDateTime": "2026-11-24T10:50:00+00:00"}}}}
    STEPS = {"Steps": [
        {"Name": "spark", "Status": {"State": "COMPLETED", "Timeline": {
            "StartDateTime": "2026-11-24T10:30:20+00:00", "EndDateTime": "2026-11-24T10:48:00+00:00"}}},
        {"Name": "hadoop", "Status": {"State": "COMPLETED", "Timeline": {
            "StartDateTime": "2026-11-24T10:09:00+00:00", "EndDateTime": "2026-11-24T10:30:15+00:00"}}},
    ]}

    def test_timings(self):
        rows = summarize.emr_timing_rows(summarize.parse_run_record(self.RECORD), self.CLUSTER, self.STEPS, "rec")
        got = {r[3]: r[7] for r in rows}
        # 09:58:00 -> 10:52:10 = 54 min 10 s = 3250 s; 10:00:00 -> 10:08:30 = 510 s; -> 10:50:00 = 3000 s;
        # hadoop 10:09:00 -> 10:30:15 = 1275 s; spark 10:30:20 -> 10:48:00 = 1060 s.
        self.assertEqual(got, {
            "script_wall_clock": "3250", "cluster_provisioning": "510", "cluster_lifetime": "3000",
            "step:hadoop": "1275", "step:spark": "1060",
        })
        self.assertEqual([r[3] for r in rows][-2:], ["step:hadoop", "step:spark"])  # ordered by start
        self.assertTrue(all(r[0] == "10000" and r[1] == "emr" for r in rows))

    def test_epoch_timestamps(self):
        cluster = {"Cluster": {"Status": {"State": "TERMINATED", "Timeline": {
            "CreationDateTime": 1795514400.0, "ReadyDateTime": 1795514910.0}}}}
        rows = summarize.emr_timing_rows(summarize.parse_run_record(self.RECORD), cluster, None, "rec")
        prov = [r for r in rows if r[3] == "cluster_provisioning"][0]
        self.assertEqual(prov[7], "510")

    def test_steps_with_epoch_times_and_a_step_that_never_started(self):
        # Review m3 failing input: an epoch StartDateTime next to a cancelled step with no start time
        # raised TypeError ('<' between str and float). Now: started steps by time (the ISO 2026-01-01
        # step is before epoch 1795514400.0, which is in November 2026), never-started steps last.
        steps = {"Steps": [
            {"Name": "cancelled", "Status": {"State": "CANCELLED", "Timeline": {}}},
            {"Name": "epoch", "Status": {"State": "COMPLETED", "Timeline": {
                "StartDateTime": 1795514400.0, "EndDateTime": 1795514460.0}}},
            {"Name": "iso", "Status": {"State": "COMPLETED", "Timeline": {
                "StartDateTime": "2026-01-01T00:00:00+00:00", "EndDateTime": "2026-01-01T00:01:30+00:00"}}},
        ]}
        rows = summarize.emr_timing_rows(summarize.parse_run_record(self.RECORD), None, steps, "rec")
        step_rows = [r for r in rows if r[3].startswith("step:")]
        self.assertEqual([r[3] for r in step_rows], ["step:iso", "step:epoch", "step:cancelled"])
        self.assertEqual([r[7] for r in step_rows], ["90", "60", ""])

    def test_local_rows(self):
        rows = summarize.local_timing_rows([{
            "size_works": "50000", "label": "w50000-local", "stage": "hadoop-local",
            "start_utc": "2026-11-24T08:00:00Z", "end_utc": "2026-11-24T08:12:34Z", "exit_code": "0"}], "x.csv")
        self.assertEqual(rows[0][:4] + rows[0][7:8], ["50000", "local", "w50000-local", "hadoop-local", "754"])


GOOD_COMMIT = "abcdef1234567890abcdef1234567890abcdef12"
OTHER_COMMIT = "0123456789abcdef0123456789abcdef01234567"


def split_record(commit=GOOD_COMMIT, hadoop_result="COMPLETED", spark_result="COMPLETED", label="w10000-good"):
    """A run record in the format scripts/run-bounded-pipeline.sh writes after Phase 14 R1."""
    lines = [
        f"label={label}", f"commit={commit}", "halves=hadoop spark", "start_utc=2026-11-24T09:58:00Z", "works=10000",
        "hadoop_cluster_id=j-H", "hadoop_final_cluster_state=TERMINATED",
        "hadoop_start_utc=2026-11-24T09:58:30Z", "hadoop_end_utc=2026-11-24T10:31:00Z",
    ]
    if hadoop_result is not None:
        lines.append(f"hadoop_result={hadoop_result}")
    lines += ["spark_cluster_id=j-S", "spark_final_cluster_state=TERMINATED",
              "spark_start_utc=2026-11-24T10:31:30Z", "spark_end_utc=2026-11-24T11:05:00Z"]
    if spark_result is not None:
        lines.append(f"spark_result={spark_result}")
    lines.append("end_utc=2026-11-24T11:05:10Z")
    return "\n".join(lines) + "\n"


SPARK_CLUSTER = {"Cluster": {"Status": {"State": "TERMINATED", "Timeline": {
    "CreationDateTime": "2026-11-24T10:32:00+00:00", "ReadyDateTime": "2026-11-24T10:39:00+00:00",
    "EndDateTime": "2026-11-24T11:04:00+00:00"}}}}
SPARK_STEPS = {"Steps": [
    {"Name": "collect-event-logs", "Status": {"State": "COMPLETED", "Timeline": {
        "StartDateTime": "2026-11-24T11:00:05+00:00", "EndDateTime": "2026-11-24T11:00:45+00:00"}}},
    {"Name": "spark-graph", "Status": {"State": "COMPLETED", "Timeline": {
        "StartDateTime": "2026-11-24T10:39:10+00:00", "EndDateTime": "2026-11-24T11:00:00+00:00"}}},
]}
HADOOP_STEPS = {"Steps": [EmrSummaryTest.STEPS["Steps"][1]]}


def write_run(root, name, record_text, with_emr=True):
    d = os.path.join(root, name)
    os.makedirs(d)
    with open(os.path.join(d, "run-record.txt"), "w", encoding="utf-8") as fh:
        fh.write(record_text)
    if with_emr:
        for half, cluster, steps in (("hadoop", EmrSummaryTest.CLUSTER, HADOOP_STEPS), ("spark", SPARK_CLUSTER, SPARK_STEPS)):
            os.makedirs(os.path.join(d, f"emr-{half}"))
            for fname, obj in (("emr-cluster.json", cluster), ("emr-steps.json", steps)):
                with open(os.path.join(d, f"emr-{half}", fname), "w", encoding="utf-8") as fh:
                    json.dump(obj, fh)
    return os.path.join(d, "run-record.txt")


class SplitRunTimingsTest(unittest.TestCase):
    def test_split_record_rows(self):
        record = summarize.parse_run_record(split_record())
        rows = summarize.split_run_rows(record, {"hadoop": EmrSummaryTest.CLUSTER, "spark": SPARK_CLUSTER},
                                        {"hadoop": HADOOP_STEPS, "spark": SPARK_STEPS}, "rec")
        got = {r[3]: (r[7], r[9]) for r in rows}
        # script 09:58:00 -> 11:05:10 = 4030 s; hadoop half 09:58:30 -> 10:31:00 = 1950 s;
        # spark half 10:31:30 -> 11:05:00 = 2010 s; hadoop cluster 510 s / 3000 s; hadoop step 1275 s;
        # spark cluster 10:32:00 -> 10:39:00 = 420 s, -> 11:04:00 = 1920 s; spark-graph 10:39:10 -> 11:00:00
        # = 1250 s; collect-event-logs 40 s.
        self.assertEqual(got, {
            "script_wall_clock": ("4030", "workstation"),
            "hadoop:half_wall_clock": ("1950", "workstation"),
            "hadoop:cluster_provisioning": ("510", "aws"), "hadoop:cluster_lifetime": ("3000", "aws"),
            "hadoop:step:hadoop": ("1275", "aws"),
            "spark:half_wall_clock": ("2010", "workstation"),
            "spark:cluster_provisioning": ("420", "aws"), "spark:cluster_lifetime": ("1920", "aws"),
            "spark:step:spark-graph": ("1250", "aws"), "spark:step:collect-event-logs": ("40", "aws"),
        })
        self.assertEqual(rows[0][4], "COMPLETED")

    def test_exclusion_reasons(self):
        p = summarize.parse_run_record
        self.assertEqual(summarize.run_exclusion(p(split_record()), None), "")
        self.assertEqual(summarize.run_exclusion(p(split_record()), "abcdef1"), "")
        self.assertIn("hadoop_result=FAILED", summarize.run_exclusion(
            p(split_record(hadoop_result="FAILED", spark_result="NOT STARTED (the Hadoop half failed)")), None))
        # A timed-out run (exit 5) writes no result line for the half that was running.
        self.assertIn("spark_result=missing", summarize.run_exclusion(p(split_record(spark_result=None)), None))
        self.assertIn("not the selected commit", summarize.run_exclusion(p(split_record(commit=OTHER_COMMIT)), "abcdef1"))
        self.assertIn("no halves=", summarize.run_exclusion(p(EmrSummaryTest.RECORD), None))

    def run_emr(self, root, *extra):
        out = os.path.join(root, "derived", "timings.csv")
        os.makedirs(os.path.dirname(out))
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            summarize.main(["emr", "--pipeline-root", os.path.join(root, "pipeline"), "--out", out, *extra])
        return (read_csv(out), read_csv(os.path.join(root, "derived", "timings-excluded.csv")),
                read_csv(os.path.join(root, "derived", "timings-clock.csv")))

    def test_failed_runs_are_listed_not_mixed_in(self):
        # Review m2 failing input: a failed attempt's run-record.txt sits next to the good run.
        with tempfile.TemporaryDirectory() as d:
            write_run(os.path.join(d, "pipeline"), "w10000-good", split_record())
            write_run(os.path.join(d, "pipeline"), "w10000-failed",
                      split_record(hadoop_result="FAILED", spark_result="NOT STARTED (the Hadoop half failed)",
                                   label="w10000-failed"), with_emr=False)
            timings, excluded, clock = self.run_emr(d, "--clock", fx("clock"), "--clock-root", os.path.join(d, "nope"))
        self.assertEqual({r["run_label"] for r in timings}, {"w10000-good"})
        self.assertEqual(len(timings), 10)
        self.assertEqual([(r["label"], r["reason"]) for r in excluded], [
            ("w10000-failed", "not completed: hadoop_result=FAILED, spark_result=NOT STARTED (the Hadoop half failed)")])
        self.assertEqual(len(clock), 1)
        self.assertEqual((clock[0]["clock_offset_applied_ms"], clock[0]["clock_status"]), ("40200.000", "start:ok;end:ok"))

    def test_mixed_commits_refused_unless_selected(self):
        with tempfile.TemporaryDirectory() as d:
            write_run(os.path.join(d, "pipeline"), "w10000-good", split_record())
            write_run(os.path.join(d, "pipeline"), "w50000-other", split_record(commit=OTHER_COMMIT, label="w50000-other"))
            with self.assertRaises(SystemExit) as cm, contextlib.redirect_stdout(io.StringIO()):
                summarize.main(["emr", "--pipeline-root", os.path.join(d, "pipeline"), "--out", os.path.join(d, "t.csv")])
            self.assertIn("--commit", str(cm.exception))
            self.assertFalse(os.path.exists(os.path.join(d, "t.csv")))
            timings, excluded, clock = self.run_emr(d, "--commit", "abcdef1")
        self.assertEqual({r["run_label"] for r in timings}, {"w10000-good"})
        self.assertEqual([r["label"] for r in excluded], ["w50000-other"])
        self.assertIn("not the selected commit abcdef1", excluded[0]["reason"])
        self.assertEqual(clock, [])

    def test_sidecars_are_write_once(self):
        with tempfile.TemporaryDirectory() as d:
            write_run(os.path.join(d, "pipeline"), "w10000-good", split_record())
            self.run_emr(d)
            with self.assertRaises(SystemExit), contextlib.redirect_stdout(io.StringIO()):
                summarize.main(["emr", "--pipeline-root", os.path.join(d, "pipeline"),
                                "--out", os.path.join(d, "derived", "timings.csv")])


if __name__ == "__main__":
    unittest.main()
