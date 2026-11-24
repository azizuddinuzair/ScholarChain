"""Unit tests for the workstation-to-AWS clock offset (Phase 14 pre-flight R5; Phase 15 prep review
M1): the pure estimator in tools.common, the clock collector in tools.collect (with a fake HTTPS
probe: no network, no AWS), and the clock files the summarizers read. Expected values are
computed by hand next to each assertion."""

import contextlib
import email.utils
import io
import os
import tempfile
import unittest
from datetime import datetime, timezone
from unittest import mock

from tools import collect
from tools.common import ClockOffsets, clock_sample_bounds, estimate_clock_offset, read_csv

FIX = os.path.join(os.path.dirname(os.path.abspath(__file__)), "fixtures")

# A workstation 40.25 s behind AWS. Each sample: (send, receive, Date-header second).
#   1: s=1000.0 r=1000.1, server 1040.25..1040.35 -> D=1040 -> bounds [1040-1000.1, 1041-1000.0] = [39.9, 41.0]
#   2: s=1001.7 r=1001.8, server stamped at 1041.98 -> D=1041 -> [1041-1001.8, 1042-1001.7] = [39.2, 40.3]
#   3: s=1002.8 r=1002.9, server 1043.05..1043.15 -> D=1043 -> [1043-1002.9, 1044-1002.8] = [40.1, 41.2]
# Intersection [40.1, 40.3] -> offset 40.2 s = 40200 ms, uncertainty 0.1 s = 100 ms (true 40.25 inside).
SAMPLES = [(1000.0, 1000.1, 1040), (1001.7, 1001.8, 1041), (1002.8, 1002.9, 1043)]


class EstimatorTest(unittest.TestCase):
    def test_bounds(self):
        lo, hi = clock_sample_bounds(1000.0, 1000.1, 1040)
        self.assertAlmostEqual(lo, 39.9, places=6)
        self.assertAlmostEqual(hi, 41.0, places=6)
        with self.assertRaises(ValueError):
            clock_sample_bounds(1000.1, 1000.0, 1040)

    def test_interval_intersection(self):
        e = estimate_clock_offset(SAMPLES)
        self.assertEqual((e["status"], e["method"], e["samples_used"]), ("ok", "interval-intersection", 3))
        self.assertAlmostEqual(e["offset_ms"], 40200.0, places=3)
        self.assertAlmostEqual(e["uncertainty_ms"], 100.0, places=3)
        self.assertAlmostEqual(e["lower_ms"], 40100.0, places=3)
        self.assertAlmostEqual(e["upper_ms"], 40300.0, places=3)

    def test_workstation_ahead_gives_negative_offset(self):
        # Workstation 3 s ahead: s=1000.0 r=1000.2, server 997.0..997.2 -> D=997 -> [-3.2, -2.0];
        # s=1001.5 r=1001.6, server 998.5..998.6 -> D=998 -> [-3.6, -2.5]. Intersection [-3.2, -2.5]
        # -> offset -2.85 s, uncertainty 0.35 s.
        e = estimate_clock_offset([(1000.0, 1000.2, 997), (1001.5, 1001.6, 998)])
        self.assertAlmostEqual(e["offset_ms"], -2850.0, places=3)
        self.assertAlmostEqual(e["uncertainty_ms"], 350.0, places=3)

    def test_inconsistent_intervals_fall_back_to_median(self):
        # [39.9, 41.0] and [1050-1001.1, 1051-1001.0] = [48.9, 50.0] do not intersect.
        # Midpoints: 1040.5 - 1000.05 = 40.45 and 1050.5 - 1001.05 = 49.45 -> median 44.95 s;
        # uncertainty 0.5 s + 0.1 s / 2 = 0.55 s.
        e = estimate_clock_offset([(1000.0, 1000.1, 1040), (1001.0, 1001.1, 1050)])
        self.assertEqual((e["status"], e["method"]), ("inconsistent-intervals", "median-midpoint"))
        self.assertAlmostEqual(e["offset_ms"], 44950.0, places=3)
        self.assertAlmostEqual(e["uncertainty_ms"], 550.0, places=3)
        self.assertIsNone(e["lower_ms"])

    def test_no_samples(self):
        e = estimate_clock_offset([])
        self.assertEqual((e["status"], e["offset_ms"], e["samples_used"]), ("failed", None, 0))


class ClockFilesTest(unittest.TestCase):
    def test_both_phases(self):
        c = ClockOffsets.from_dir(os.path.join(FIX, "clock"))
        # start 40000 (+-100), end 40400 (+-150): applied = mean = 40200; uncertainty = 150 + (40400-40000)/2 = 350.
        self.assertEqual(c.applied_ms(), 40200.0)
        self.assertEqual(c.uncertainty_ms(), 350.0)
        self.assertEqual(c.status(), "start:ok;end:ok")
        self.assertEqual(c.report(), ["40200.000", "40000.000", "40400.000", "350.000", "start:ok;end:ok"])

    def test_failed_phase_is_not_used(self):
        c = ClockOffsets.from_dir(os.path.join(FIX, "clock-start-failed"))
        # Only the end sample is usable: applied -2500, uncertainty 80 + 0 drift.
        self.assertEqual(c.applied_ms(), -2500.0)
        self.assertEqual(c.uncertainty_ms(), 80.0)
        self.assertEqual(c.status(), "start:failed;end:ok")

    def test_missing_phase_and_none(self):
        with tempfile.TemporaryDirectory() as d:
            c = ClockOffsets.from_dir(d)
            self.assertIsNone(c.applied_ms())
            self.assertEqual(c.status(), "not-measured")
        self.assertEqual(ClockOffsets.none().report(), ["", "", "", "", "not-measured"])
        with self.assertRaises(SystemExit):
            ClockOffsets.from_dir(os.path.join(FIX, "no-such-clock-dir"))


def date_header(epoch_second):
    return email.utils.formatdate(epoch_second, usegmt=True)


class CollectorTest(unittest.TestCase):
    def test_parse_date_header(self):
        self.assertEqual(collect.parse_date_header("Tue, 24 Nov 2026 10:00:40 GMT"),
                         int(datetime(2026, 11, 24, 10, 0, 40, tzinfo=timezone.utc).timestamp()))
        with self.assertRaises(ValueError):
            collect.parse_date_header("Tue, 24 Nov 2026 12:00:40 +0200")
        with self.assertRaises((ValueError, TypeError)):
            collect.parse_date_header("yesterday")

    def test_clock_url(self):
        self.assertEqual(collect.clock_url(None, "us-east-2"),
                         ("https://monitoring.us-east-2.amazonaws.com/", "monitoring.us-east-2.amazonaws.com"))
        self.assertEqual(collect.clock_url("https://sts.us-east-2.amazonaws.com", None)[1], "sts.us-east-2.amazonaws.com")
        for bad in ("http://monitoring.us-east-2.amazonaws.com/", "https://example.com/",
                    "https://monitoring.us-east-2.amazonaws.com/x", "https://amazonaws.com.evil.example/",
                    "https://user@monitoring.us-east-2.amazonaws.com/"):
            with self.subTest(url=bad), self.assertRaises(SystemExit):
                collect.clock_url(bad, "us-east-2")
        with self.assertRaises(SystemExit):
            collect.clock_url(None, "")

    def test_sample_clock_with_fake_probe(self):
        responses = iter([(s, r, 403, date_header(d)) for s, r, d in SAMPLES])
        sleeps = []
        rows, usable = collect.sample_clock(lambda: next(responses), 3, 60, sleep=sleeps.append)
        self.assertEqual(usable, SAMPLES)
        self.assertEqual([r[0] for r in rows], ["1", "2", "3"])
        self.assertEqual(rows[0][3], "100.000")  # rtt
        self.assertEqual(rows[0][7:10], ["39900.000", "41000.000", ""])
        self.assertEqual(len(sleeps), 2)  # spaced, no sleep after the last sample
        self.assertTrue(all(0 <= s <= 1.0 + 1 / 3 for s in sleeps))

    def test_errors_are_recorded_not_fatal(self):
        calls = iter([OSError("connection reset"), (1000.0, 1000.1, 200, "not a date"), (1001.7, 1001.8, 200, date_header(1041))])

        def fetch():
            v = next(calls)
            if isinstance(v, Exception):
                raise v
            return v

        rows, usable = collect.sample_clock(fetch, 3, 60, sleep=lambda s: None)
        self.assertEqual(usable, [(1001.7, 1001.8, 1041)])
        self.assertIn("OSError: connection reset", rows[0][9])
        self.assertTrue(rows[1][9].startswith("bad Date header"))

    def test_cli_writes_new_files_without_network(self):
        responses = iter([(s, r, 403, date_header(d)) for s, r, d in SAMPLES])
        with tempfile.TemporaryDirectory() as d, \
                mock.patch.object(collect, "open_date_probe", return_value=lambda: next(responses)) as probe, \
                mock.patch.object(collect, "aws_json", side_effect=AssertionError("no AWS CLI")), \
                mock.patch.object(collect.time, "sleep", lambda s: None):
            out = os.path.join(d, "clock")
            with contextlib.redirect_stdout(io.StringIO()):
                rc = collect.main(["clock", "--phase", "start", "--region", "us-east-2", "--samples", "3", "--out-dir", out])
            self.assertEqual(rc, 0)
            probe.assert_called_once_with("monitoring.us-east-2.amazonaws.com", 5.0)
            rec = read_csv(os.path.join(out, "clock-start.csv"))[0]
            self.assertEqual((rec["phase"], rec["status"], rec["offset_ms"], rec["uncertainty_ms"]),
                             ("start", "ok", "40200.000", "100.000"))
            self.assertEqual((rec["first_send_utc"], rec["last_recv_utc"]),
                             ("1970-01-01T00:16:40.000Z", "1970-01-01T00:16:42.900Z"))
            self.assertEqual(len(read_csv(os.path.join(out, "clock-start-samples.csv"))), 3)
            self.assertEqual(ClockOffsets.from_dir(out).applied_ms(), 40200.0)
            with contextlib.redirect_stdout(io.StringIO()), self.assertRaises(SystemExit):
                collect.main(["clock", "--phase", "start", "--region", "us-east-2", "--out-dir", out])

    def test_cli_all_samples_fail(self):
        def fetch():
            raise OSError("no route")

        with tempfile.TemporaryDirectory() as d, \
                mock.patch.object(collect, "open_date_probe", return_value=fetch), \
                mock.patch.object(collect.time, "sleep", lambda s: None):
            with contextlib.redirect_stdout(io.StringIO()):
                rc = collect.main(["clock", "--phase", "end", "--region", "us-east-2", "--samples", "3", "--out-dir", d])
            self.assertEqual(rc, 1)
            rec = read_csv(os.path.join(d, "clock-end.csv"))[0]
            self.assertEqual((rec["status"], rec["offset_ms"], rec["samples"], rec["samples_used"]), ("failed", "", "3", "0"))

    def test_cli_dry_run_and_bounds(self):
        with mock.patch.object(collect, "open_date_probe", side_effect=AssertionError("no network")):
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                collect.main(["clock", "--phase", "start", "--region", "us-east-2", "--out-dir", "unused", "--dry-run"])
            self.assertIn("https://monitoring.us-east-2.amazonaws.com/", buf.getvalue())
            for extra in (["--samples", "2"], ["--samples", "31"], ["--max-seconds", "500"], ["--phase", "Start!"]):
                with self.subTest(extra=extra), self.assertRaises(SystemExit):
                    collect.main(["clock", "--phase", "start", "--region", "us-east-2", "--out-dir", "unused", "--dry-run", *extra])


if __name__ == "__main__":
    unittest.main()
