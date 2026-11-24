"""Unit tests for tools.common (hand-checked values)."""

import os
import tempfile
import unittest
from datetime import datetime, timezone

from tools.common import (
    fmt_utc,
    mask_account_ids,
    parse_utc,
    parse_utc_strict_z,
    percentile_nearest_rank,
    write_new_csv,
)


class ParseFormatUtcTest(unittest.TestCase):
    def test_offsets_convert_to_utc(self):
        self.assertEqual(parse_utc("2026-11-24T04:00:00-06:00"), datetime(2026, 11, 24, 10, 0, tzinfo=timezone.utc))
        self.assertEqual(parse_utc("2026-11-24T10:00:00+00:00"), datetime(2026, 11, 24, 10, 0, tzinfo=timezone.utc))

    def test_fractional_seconds(self):
        dt = parse_utc("2026-11-24T10:00:41.500000+00:00")
        self.assertEqual(fmt_utc(dt, millis=True), "2026-11-24T10:00:41.500Z")
        self.assertEqual(fmt_utc(parse_utc("2026-11-24T10:00:00.1Z"), millis=True), "2026-11-24T10:00:00.100Z")

    def test_naive_timestamp_refused(self):
        with self.assertRaises(ValueError):
            parse_utc("2026-11-24T10:00:00")

    def test_strict_z(self):
        with self.assertRaises(ValueError):
            parse_utc_strict_z("2026-11-24T10:00:00+00:00")
        self.assertEqual(fmt_utc(parse_utc_strict_z("2026-11-24T10:00:00Z")), "2026-11-24T10:00:00Z")


class PercentileTest(unittest.TestCase):
    def test_nearest_rank(self):
        self.assertEqual(percentile_nearest_rank([4, 1, 3, 2], 50), 2)
        values = list(range(1, 21))
        self.assertEqual(percentile_nearest_rank(values, 95), 19)
        self.assertEqual(percentile_nearest_rank(values, 99), 20)
        self.assertEqual(percentile_nearest_rank(values, 50), 10)
        self.assertEqual(percentile_nearest_rank([7.5], 99), 7.5)

    def test_empty(self):
        self.assertIsNone(percentile_nearest_rank([], 50))


class MaskTest(unittest.TestCase):
    def test_arn_account_masked(self):
        self.assertEqual(
            mask_account_ids("arn:aws:ecs:us-east-2:123456789012:task/c/abc"),
            "arn:aws:ecs:us-east-2:********9012:task/c/abc",
        )

    def test_other_digit_runs_kept(self):
        self.assertEqual(mask_account_ids("1234567890123 12345678901"), "1234567890123 12345678901")


class WriteNewCsvTest(unittest.TestCase):
    def test_refuses_overwrite(self):
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "x.csv")
            self.assertEqual(write_new_csv(p, ["a"], [[1], [2]]), 2)
            with self.assertRaises(FileExistsError):
                write_new_csv(p, ["a"], [[3]])
            with open(p, encoding="utf-8") as fh:
                self.assertEqual(fh.read(), "a\n1\n2\n")


if __name__ == "__main__":
    unittest.main()
