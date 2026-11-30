#!/usr/bin/env python3
"""Freezes existing run outputs into evaluation/raw/<group>/ (owner: experiment-engineer).

Copies each source file into a NEW destination directory and writes FROZEN-MANIFEST.json with
the source path, size, SHA-256 of the source and of the frozen copy, and the freeze time. Copies
are byte-exact unless the source contains a standalone 12-digit number (a possible AWS account
ID); such a file is masked to its last four digits, and the manifest records both hashes and the
number of masked values. Nothing is overwritten: an existing destination file or manifest is
refused. Standard library only.

  python3 evaluation/tools/freeze.py --dest-dir evaluation/raw/group-4/window2 \
      --src target/window2/demo-a01.json --src target/smoke/20261130T020726Z/job-result.body:d01-job-result.json

A source may carry ':<name>' to give the frozen copy another file name (needed when two sources
share a name).
"""

from __future__ import annotations

import argparse
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import common  # noqa: E402

REPO = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
MANIFEST = "FROZEN-MANIFEST.json"


def parse_src(spec: str):
    # Split on the last ':' only when what follows looks like a plain file name.
    if ":" in spec:
        path, name = spec.rsplit(":", 1)
        if name and "/" not in name and os.path.exists(path):
            return path, name
    return spec, os.path.basename(spec)


def freeze(dest_dir: str, sources, note: str | None = None) -> dict:
    man_path = os.path.join(dest_dir, MANIFEST)
    common.refuse_existing(man_path)
    plan = []
    names = set()
    for spec in sources:
        path, name = parse_src(spec)
        if not os.path.isfile(path):
            raise SystemExit(f"source is not a file: {path}")
        if name in names or name == MANIFEST:
            raise SystemExit(f"duplicate frozen name: {name}")
        names.add(name)
        dest = os.path.join(dest_dir, name)
        common.refuse_existing(dest)
        plan.append((path, dest, name))
    os.makedirs(dest_dir, exist_ok=True)
    entries = []
    for path, dest, name in plan:
        with open(path, "rb") as f:
            data = f.read()
        src_sha = _sha(data)
        masked = 0
        try:
            text = data.decode("utf-8")
            masked = common.count_account_ids(text)
            if masked:
                data = common.mask_account_ids(text).encode("utf-8")
        except UnicodeDecodeError:
            pass
        with open(dest, "xb") as f:
            f.write(data)
        entries.append({
            "name": name,
            "source": common.repo_relative(path, REPO),
            "sourceBytes": os.path.getsize(path),
            "sourceSha256": src_sha,
            "frozenSha256": _sha(data),
            "byteExact": masked == 0,
            "maskedTokens": masked,
        })
    manifest = {
        "schemaVersion": "phase16-frozen-manifest-v1",
        "tool": "evaluation/tools/freeze.py",
        "frozenAt": common.utc_now(),
        "git": common.git_state(REPO),
        "note": note,
        "files": entries,
    }
    common.write_json(man_path, manifest)
    return manifest


def _sha(data: bytes) -> str:
    import hashlib

    return hashlib.sha256(data).hexdigest()


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--dest-dir", required=True)
    ap.add_argument("--src", action="append", required=True)
    ap.add_argument("--note")
    a = ap.parse_args(argv)
    m = freeze(a.dest_dir, a.src, a.note)
    for e in m["files"]:
        print(f"{e['name']}\t{e['sourceBytes']}\t{e['frozenSha256']}\t{'exact' if e['byteExact'] else 'masked'}")
    print(f"wrote {os.path.join(a.dest_dir, MANIFEST)}")


if __name__ == "__main__":
    main()
