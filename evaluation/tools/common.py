"""Shared helpers for the Phase 16 evaluation tools (owner: experiment-engineer).

Standard library only. Every tool writes its raw output once: an existing output file is refused,
so frozen raw results are never overwritten. Timestamps are UTC ISO-8601 with a Z suffix.
"""

from __future__ import annotations

import csv
import hashlib
import json
import os
import re
import subprocess
from datetime import datetime, timezone
from typing import Iterable, Sequence

csv.field_size_limit(1 << 30)

# A 12-digit number that is not part of a longer alphanumeric token (so hex hashes are untouched).
_ACCOUNT_RE = re.compile(r"(?<![0-9A-Za-z])(\d{8})(\d{4})(?![0-9A-Za-z])")


def utc_now() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def mask_account_ids(text: str) -> str:
    """Masks every standalone 12-digit number to its last four digits (********1234)."""
    return _ACCOUNT_RE.sub(lambda m: "********" + m.group(2), text)


def count_account_ids(text: str) -> int:
    return sum(1 for _ in _ACCOUNT_RE.finditer(text))


def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def sha256_text(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def refuse_existing(path: str) -> None:
    if os.path.exists(path):
        raise SystemExit(f"{path} exists; raw and derived files are never overwritten")


def ensure_parent(path: str) -> None:
    parent = os.path.dirname(os.path.abspath(path))
    os.makedirs(parent, exist_ok=True)


def write_json(path: str, obj) -> None:
    refuse_existing(path)
    ensure_parent(path)
    with open(path, "x", encoding="utf-8") as f:
        json.dump(obj, f, indent=2, sort_keys=True, ensure_ascii=False)
        f.write("\n")


def write_csv(path: str, header: Sequence[str], rows: Iterable[Sequence]) -> None:
    refuse_existing(path)
    ensure_parent(path)
    with open(path, "x", newline="", encoding="utf-8") as f:
        w = csv.writer(f, lineterminator="\n")
        w.writerow(header)
        for r in rows:
            w.writerow(["" if v is None else v for v in r])


def read_json(path: str):
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def git_state(repo: str) -> dict:
    """Commit SHA and whether the working tree has uncommitted changes (read-only git calls)."""
    try:
        sha = subprocess.run(
            ["git", "-C", repo, "rev-parse", "HEAD"], capture_output=True, text=True, check=True
        ).stdout.strip()
        status = subprocess.run(
            ["git", "-C", repo, "status", "--porcelain"], capture_output=True, text=True, check=True
        ).stdout
        return {"commit": sha, "workingTreeDirty": bool(status.strip())}
    except (OSError, subprocess.CalledProcessError):
        return {"commit": None, "workingTreeDirty": None}


def strip_type(name: str) -> str:
    """Neptune CSV header 'year:Int' -> 'year'; system columns (':ID') stay as they are."""
    if name.startswith(":"):
        return name
    return name.rsplit(":", 1)[0] if ":" in name else name


def ratio(num: int, den: int):
    return None if den == 0 else num / den


def repo_relative(path: str, repo: str) -> str:
    ap, ar = os.path.abspath(path), os.path.abspath(repo)
    return os.path.relpath(ap, ar) if ap.startswith(ar + os.sep) else ap
