"""Shared helpers: UTC timestamps, percentiles, account-ID masking, write-once CSV and JSON files,
and the read-only AWS CLI call used by the collectors.

Owner: experiment-engineer. Standard library only.

Timestamp convention (every file the load generator, collectors and summarizers write):
UTC, ISO-8601, "Z" suffix. Request start times and poll times carry milliseconds
(2026-11-24T10:00:00.123Z); CloudWatch datapoints are whole seconds (2026-11-24T10:00:00Z).
"""

from __future__ import annotations

import csv
import json
import math
import os
import re
import subprocess
from datetime import datetime, timedelta, timezone
from typing import Iterable, Sequence

_ISO_RE = re.compile(
    r"^(\d{4})-(\d{2})-(\d{2})[T ](\d{2}):(\d{2}):(\d{2})(?:\.(\d{1,9}))?(Z|[+-]\d{2}:?\d{2})$"
)


def parse_utc(text: str) -> datetime:
    """Parses an ISO-8601 timestamp with an explicit zone (Z or +HH:MM) into an aware UTC datetime.

    A timestamp without a zone is refused, so local times can never be mistaken for UTC.
    """
    m = _ISO_RE.match(text.strip())
    if not m:
        raise ValueError(f"not an ISO-8601 timestamp with a zone: {text!r}")
    year, month, day, hh, mm, ss, frac, zone = m.groups()
    micros = int((frac or "0").ljust(6, "0")[:6])
    if zone == "Z":
        tz = timezone.utc
    else:
        sign = 1 if zone[0] == "+" else -1
        digits = zone[1:].replace(":", "")
        tz = timezone(sign * timedelta(hours=int(digits[:2]), minutes=int(digits[2:])))
    dt = datetime(int(year), int(month), int(day), int(hh), int(mm), int(ss), micros, tzinfo=tz)
    return dt.astimezone(timezone.utc)


def parse_utc_strict_z(text: str) -> datetime:
    """Like parse_utc, but the text must end in Z (command-line arguments)."""
    if not text.strip().endswith("Z"):
        raise ValueError(f"a UTC timestamp ending in Z is required: {text!r}")
    return parse_utc(text)


def fmt_utc(dt: datetime, millis: bool = False) -> str:
    """Formats an aware datetime as UTC ISO-8601 with a Z suffix."""
    if dt.tzinfo is None:
        raise ValueError("naive datetime")
    u = dt.astimezone(timezone.utc)
    if millis:
        return u.strftime("%Y-%m-%dT%H:%M:%S.") + f"{u.microsecond // 1000:03d}Z"
    return u.strftime("%Y-%m-%dT%H:%M:%SZ")


def seconds_between(start: datetime, end: datetime) -> float:
    return (end - start).total_seconds()


def percentile_nearest_rank(values: Sequence[float], q: float) -> float | None:
    """Nearest-rank percentile: the ceil(q/100 * n)-th smallest value (1-based); None when empty.

    q=50 of [1,2,3,4] is 2; q=95 of 20 values is the 19th; q=99 of 20 values is the 20th.
    """
    if not 0 < q <= 100:
        raise ValueError("q must be in (0, 100]")
    if not values:
        return None
    ordered = sorted(values)
    rank = max(1, math.ceil(q / 100.0 * len(ordered)))
    return ordered[rank - 1]


# Account IDs: 12-digit AWS account numbers appear inside ARNs (arn:aws:ecs:us-east-2:123456789012:...).
# Every raw AWS response a collector saves goes through mask_account_ids first. Any standalone run of
# exactly 12 digits is masked to its last four digits (********9012).
_TWELVE_DIGITS = re.compile(r"(?<!\d)(\d{8})(\d{4})(?!\d)")


def mask_account_ids(text: str) -> str:
    return _TWELVE_DIGITS.sub(lambda m: "********" + m.group(2), text)


def fmt_num(value: float | None, places: int = 3) -> str:
    if value is None:
        return ""
    return f"{value:.{places}f}"


def write_new_csv(path: str, header: Sequence[str], rows: Iterable[Sequence[object]]) -> int:
    """Writes a CSV that must not exist yet (raw and derived results are never overwritten)."""
    n = 0
    with open(path, "x", newline="", encoding="utf-8") as fh:
        w = csv.writer(fh, lineterminator="\n")
        w.writerow(header)
        for row in rows:
            w.writerow(row)
            n += 1
    return n


def write_new_text(path: str, text: str) -> None:
    with open(path, "x", encoding="utf-8") as fh:
        fh.write(text)


def write_new_json_masked(path: str, obj: object) -> None:
    write_new_text(path, mask_account_ids(json.dumps(obj, indent=2, sort_keys=True)) + "\n")


def read_csv(path: str) -> list[dict[str, str]]:
    with open(path, newline="", encoding="utf-8") as fh:
        return list(csv.DictReader(fh))


def ensure_new_dir(path: str) -> None:
    """Creates an output directory; refuses one that already has files in it."""
    if os.path.isdir(path) and os.listdir(path):
        raise SystemExit(f"refused: {path} is not empty (results are never overwritten)")
    os.makedirs(path, exist_ok=True)


# --------------------------------------------------------------------------------------------------
# Workstation-to-AWS clock offset (Phase 14 pre-flight ruling R5; Phase 15 prep review M1)
# --------------------------------------------------------------------------------------------------
# Sign convention: offset = AWS time - workstation time. A workstation 40 s behind AWS has
# offset_ms = +40000, and a workstation timestamp t is moved onto the AWS clock as t + offset.
#
# Method: each sample sends one HTTPS request to an AWS endpoint and reads the HTTP Date header,
# which has whole-second resolution and is truncated (the server time is in [D, D + 1 s)). The
# server stamped D somewhere between the workstation send time s and receive time r, so
#   D - r <= offset < D + 1 - s.
# The samples are spaced at 1 + 1/n seconds, so their send times fall at different fractions of a
# second, and the intersection of the intervals narrows to about one round trip. The estimate is the
# middle of the intersection and the uncertainty its half width. If the intervals do not intersect
# (a server clock step, or a cached Date header), the estimate falls back to the median of the
# per-sample midpoints, with uncertainty 500 ms + half the largest round trip, and the status says so.

CLOCK_HEADER = [
    "phase", "url", "status", "method", "samples", "samples_used", "first_send_utc", "last_recv_utc",
    "mid_utc", "offset_ms", "uncertainty_ms", "lower_ms", "upper_ms",
]
CLOCK_SAMPLES_HEADER = [
    "sample", "send_utc", "recv_utc", "rtt_ms", "http_status", "date_header", "server_date_utc",
    "lower_ms", "upper_ms", "error",
]


def clock_sample_bounds(send: float, recv: float, server_second: int) -> tuple[float, float]:
    """Offset bounds in seconds for one sample (epoch seconds; server_second from the Date header)."""
    if recv < send:
        raise ValueError("receive time before send time")
    return server_second - recv, server_second + 1 - send


def estimate_clock_offset(samples: Sequence[tuple[float, float, int]]) -> dict:
    """samples: (send epoch s, receive epoch s, Date-header epoch second). Returns offset_ms,
    uncertainty_ms, lower_ms, upper_ms (None when undefined), method, status and samples_used."""
    if not samples:
        return {"offset_ms": None, "uncertainty_ms": None, "lower_ms": None, "upper_ms": None,
                "method": "none", "status": "failed", "samples_used": 0}
    bounds = [clock_sample_bounds(s, r, d) for s, r, d in samples]
    lo = max(b[0] for b in bounds)
    hi = min(b[1] for b in bounds)
    if lo <= hi:
        return {"offset_ms": (lo + hi) / 2 * 1000.0, "uncertainty_ms": (hi - lo) / 2 * 1000.0,
                "lower_ms": lo * 1000.0, "upper_ms": hi * 1000.0, "method": "interval-intersection",
                "status": "ok", "samples_used": len(samples)}
    mids = sorted(d + 0.5 - (s + r) / 2 for s, r, d in samples)
    k = len(mids)
    median = mids[k // 2] if k % 2 else (mids[k // 2 - 1] + mids[k // 2]) / 2
    max_rtt = max(r - s for s, r, _ in samples)
    return {"offset_ms": median * 1000.0, "uncertainty_ms": (0.5 + max_rtt / 2) * 1000.0,
            "lower_ms": None, "upper_ms": None, "method": "median-midpoint",
            "status": "inconsistent-intervals", "samples_used": len(samples)}


def _opt_float(text: str) -> float | None:
    return float(text) if text.strip() else None


class ClockOffsets:
    """The clock-<phase>.csv records of one clock directory (start and end of an experiment).

    applied_ms is the mean of the usable phase offsets; uncertainty_ms is the largest phase
    uncertainty plus half the start-to-end drift, so the applied value is within it of each phase."""

    PHASES = ("start", "end")

    def __init__(self, source: str, rows: dict[str, dict[str, str]]):
        self.source = source
        self.rows = rows

    @classmethod
    def from_dir(cls, path: str) -> "ClockOffsets":
        if not os.path.isdir(path):
            raise SystemExit(f"clock directory {path} not found")
        rows = {}
        for phase in cls.PHASES:
            p = os.path.join(path, f"clock-{phase}.csv")
            if os.path.isfile(p):
                got = read_csv(p)
                if len(got) != 1 or got[0].get("phase") != phase:
                    raise SystemExit(f"{p}: expected one row with phase={phase}")
                rows[phase] = got[0]
        return cls(path, rows)

    @classmethod
    def none(cls) -> "ClockOffsets":
        return cls("", {})

    def phase_ms(self, phase: str) -> float | None:
        r = self.rows.get(phase)
        return _opt_float(r["offset_ms"]) if r else None

    def _usable(self) -> list[dict[str, str]]:
        return [self.rows[p] for p in self.PHASES if p in self.rows and _opt_float(self.rows[p]["offset_ms"]) is not None]

    def applied_ms(self) -> float | None:
        u = self._usable()
        return sum(float(r["offset_ms"]) for r in u) / len(u) if u else None

    def uncertainty_ms(self) -> float | None:
        u = self._usable()
        if not u:
            return None
        offs = [float(r["offset_ms"]) for r in u]
        return max(float(r["uncertainty_ms"] or 0) for r in u) + (max(offs) - min(offs)) / 2

    def status(self) -> str:
        if not self.rows:
            return "not-measured"
        return ";".join(f"{p}:{self.rows[p]['status']}" if p in self.rows else f"{p}:missing" for p in self.PHASES)

    def report(self) -> list[str]:
        """clock_offset_applied_ms, clock_offset_start_ms, clock_offset_end_ms, clock_uncertainty_ms,
        clock_status, as CSV cells."""
        return [fmt_num(self.applied_ms()), fmt_num(self.phase_ms("start")), fmt_num(self.phase_ms("end")),
                fmt_num(self.uncertainty_ms()), self.status()]


CLOCK_REPORT_HEADER = [
    "clock_offset_applied_ms", "clock_offset_start_ms", "clock_offset_end_ms", "clock_uncertainty_ms", "clock_status",
]


_READ_ONLY_CALLS = {
    ("cloudwatch", "get-metric-data"),
    ("ecs", "describe-services"),
    ("ecs", "list-tasks"),
    ("ecs", "describe-tasks"),
    ("elbv2", "describe-target-health"),
    ("elbv2", "describe-target-groups"),
    ("elbv2", "describe-load-balancers"),
    ("emr", "describe-cluster"),
    ("emr", "list-steps"),
}


def aws_json(region: str, service: str, operation: str, args: Sequence[str], timeout: int = 90) -> dict:
    """Runs one read-only AWS CLI call and returns its JSON. Only the operations in
    _READ_ONLY_CALLS are allowed; anything else is refused before a process starts.
    Credentials come from the human's shell; nothing here reads or prints them."""
    if (service, operation) not in _READ_ONLY_CALLS:
        raise SystemExit(f"refused: {service} {operation} is not an allowed read-only call")
    cmd = ["aws", "--region", region, "--output", "json", service, operation, *args]
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout, check=False)
    if proc.returncode != 0:
        raise SystemExit(
            f"aws {service} {operation} failed (exit {proc.returncode}): "
            + mask_account_ids(proc.stderr.strip())[:500]
        )
    return json.loads(proc.stdout or "{}")
