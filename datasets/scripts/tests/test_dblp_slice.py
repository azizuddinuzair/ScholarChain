#!/usr/bin/env python3
"""Tests for datasets/scripts/lib/dblp_slice.py on a small synthetic fixture.

Owner: dataset-engineer. Standard library only; run with
  bash datasets/scripts/test-dblp-slice.sh
The fixture (tests/fixtures/dblp-slice-fixture.xml) is synthetic: no real person or record.
"""
import gzip
import hashlib
import importlib.util
import os
import re
import resource
import shutil
import subprocess
import sys
import tempfile
import unittest
import zlib

HERE = os.path.dirname(os.path.abspath(__file__))
DATASETS = os.path.dirname(os.path.dirname(HERE))
REPO = os.path.dirname(DATASETS)
TOOL = os.path.join(DATASETS, "scripts", "lib", "dblp_slice.py")
FIXTURE = os.path.join(HERE, "fixtures", "dblp-slice-fixture.xml")
DTD = os.path.join(DATASETS, "samples", "dblp", "dblp.dtd")
CONFIG = os.path.join(REPO, "config", "scholarchain.conf")

spec = importlib.util.spec_from_file_location("dblp_slice", TOOL)
dblp_slice = importlib.util.module_from_spec(spec)
spec.loader.exec_module(dblp_slice)

ACCEPTED_KEYS = [
    "journals/fx/A01", "conf/fx/B02", "reference/fx/D04", "books/fx/E05",
    "phd/fx/F06", "ms/fx/G07", "journals/fx/H08",
]
START_LINE = re.compile(rb"^<(article|inproceedings|incollection|book|phdthesis|mastersthesis)[ >]", re.M)


def fixture_bytes():
    with open(FIXTURE, "rb") as f:
        return f.read()


def read_bytes(path):
    with open(path, "rb") as f:
        return f.read()


def write_bytes(path, data):
    with open(path, "wb") as f:
        f.write(data)


def source_records():
    """(type, bytes) of every top-level record of the fixture, found independently."""
    data = fixture_bytes()
    rx = re.compile(rb"<(" + "|".join(dblp_slice.TOP_LEVEL).encode() + rb")\s[^>]*>.*?</\1>", re.S)
    return [(m.group(1).decode(), m.group(0)) for m in rx.finditer(data)]


def run_tool(*args, preexec=None):
    return subprocess.run(
        [sys.executable, "-I", TOOL, *args], capture_output=True, preexec_fn=preexec, check=False
    )


def sha(path):
    with open(path, "rb") as f:
        return hashlib.sha256(f.read()).hexdigest()


class SliceTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="dblp-slice-test-")
        shutil.copy(DTD, os.path.join(self.tmp, "dblp.dtd"))

    def tearDown(self):
        shutil.rmtree(self.tmp)

    def path(self, name):
        return os.path.join(self.tmp, name)

    def slice(self, inp, out, n, *extra):
        r = run_tool("slice", inp, out, "--works", str(n), "--dtd", DTD, *extra)
        return r

    def gz(self, name, data):
        p = self.path(name)
        with open(p, "wb") as f:
            f.write(gzip.compress(data, mtime=0))
        return p

    def test_exact_n_first_records_in_file_order(self):
        for n in range(1, len(ACCEPTED_KEYS) + 1):
            out = self.path(f"s{n}.xml")
            r = self.slice(FIXTURE, out, n)
            self.assertEqual(r.returncode, 0, r.stderr.decode())
            data = read_bytes(out)
            keys = re.findall(rb'key="([^"]+)"', data)
            self.assertEqual([k.decode() for k in keys], ACCEPTED_KEYS[:n])
            self.assertEqual(len(START_LINE.findall(data)), n)  # what grep -c counts
            self.assertIn(f"selected_records: {n}", r.stdout.decode())

    def test_skips_types_the_reader_does_not_accept(self):
        out = self.path("all.xml")
        r = self.slice(FIXTURE, out, 7)
        self.assertEqual(r.returncode, 0, r.stderr.decode())
        data = read_bytes(out)
        for t in (b"<www ", b"<proceedings ", b"<data "):
            self.assertNotIn(t, data)
        self.assertIn(
            "selected_records_by_type: article=2, book=1, incollection=1, inproceedings=1, "
            "mastersthesis=1, phdthesis=1",
            r.stdout.decode(),
        )

    def test_records_and_prolog_are_byte_for_byte_copies(self):
        out = self.path("s.xml")
        self.assertEqual(self.slice(FIXTURE, out, 7).returncode, 0)
        src = fixture_bytes()
        prolog = src[: src.index(b"<dblp>") + len(b"<dblp>")]
        accepted = [b for t, b in source_records() if t in dblp_slice.DEFAULT_TYPES]
        expected = prolog + b"".join(b"\n" + r for r in accepted) + b"\n</dblp>\n"
        self.assertEqual(read_bytes(out), expected)

    def test_output_is_well_formed_with_entities_resolved(self):
        out = self.path("s.xml")
        self.assertEqual(self.slice(FIXTURE, out, 7).returncode, 0)
        counts = dblp_slice.check_xml(out, DTD)
        self.assertEqual(sum(counts.values()), 7)
        r = run_tool("check", out, "--dtd", DTD)
        self.assertEqual(r.returncode, 0, r.stderr.decode())
        self.assertIn("records: 7", r.stdout.decode())

    def test_deterministic_same_bytes_twice_and_across_inputs_and_chunk_sizes(self):
        a, b, c, d = (self.path(x) for x in ("a.xml", "b.xml", "c.xml", "d.xml"))
        gz = self.gz("fixture.xml.gz", fixture_bytes())
        self.assertEqual(self.slice(FIXTURE, a, 5).returncode, 0)
        self.assertEqual(self.slice(FIXTURE, b, 5).returncode, 0)
        self.assertEqual(self.slice(gz, c, 5).returncode, 0)
        self.assertEqual(self.slice(gz, d, 5, "--chunk-bytes", "7").returncode, 0)
        self.assertEqual(read_bytes(a), read_bytes(b))
        self.assertEqual({sha(a), sha(b), sha(c), sha(d)}, {sha(a)})

    def test_rerun_over_existing_output_is_idempotent(self):
        out = self.path("s.xml")
        self.assertEqual(self.slice(FIXTURE, out, 3).returncode, 0)
        first = sha(out)
        self.assertEqual(self.slice(FIXTURE, out, 3).returncode, 0)
        self.assertEqual(sha(out), first)
        self.assertEqual(sorted(os.listdir(self.tmp)), ["dblp.dtd", "s.xml"])  # no temp files left

    def test_truncated_gzip_prefix_drops_the_incomplete_record(self):
        # A byte-range read of a .xml.gz release is a prefix of the compressed bytes. For
        # several cut points, an independent oracle decompresses the same prefix with zlib
        # and counts the complete accepted records; the tool must select exactly that many
        # (the first ones, in file order), and one more must exit 3 and write nothing.
        full = gzip.compress(fixture_bytes(), mtime=0)
        rx = re.compile(rb"<(" + "|".join(dblp_slice.DEFAULT_TYPES).encode() + rb")\s[^>]*>.*?</\1>", re.S)
        cuts = sorted({len(full) * k // 10 for k in (5, 6, 7, 8, 9)} | {len(full) - 8, len(full) - 1})
        meaningful = 0
        for cut in cuts:
            prefix = full[:cut]
            plain = zlib.decompressobj(16 + zlib.MAX_WBITS).decompress(prefix)
            if b"<dblp>" not in plain:
                continue
            avail = len(rx.findall(plain))
            p = self.path(f"dblp-prefix-{cut}.xml.gz")
            with open(p, "wb") as f:
                f.write(prefix)
            if avail >= 1:
                out = self.path(f"p{cut}.xml")
                r = self.slice(p, out, avail)
                self.assertEqual(r.returncode, 0, f"cut {cut}: {r.stderr.decode()}")
                with open(out, "rb") as f:
                    keys = re.findall(rb'key="([^"]+)"', f.read())
                self.assertEqual([k.decode() for k in keys], ACCEPTED_KEYS[:avail], f"cut {cut}")
            if avail < len(ACCEPTED_KEYS):
                meaningful += 1
                more = self.path(f"q{cut}.xml")
                r = self.slice(p, more, avail + 1)
                self.assertEqual(r.returncode, 3, f"cut {cut}: {r.stderr.decode()}")
                self.assertIn(f"only {avail} records", r.stderr.decode())
                self.assertIn("truncated prefix", r.stderr.decode())
                self.assertFalse(os.path.exists(more))
        self.assertGreaterEqual(meaningful, 2, "too few cut points fall inside the records")

    def test_n_larger_than_available_fails_and_writes_nothing(self):
        out = self.path("s8.xml")
        r = self.slice(FIXTURE, out, 8)
        self.assertEqual(r.returncode, 3)
        self.assertIn("only 7 records", r.stderr.decode())
        self.assertEqual(sorted(os.listdir(self.tmp)), ["dblp.dtd"])

    def test_zero_or_unknown_type_is_a_usage_error(self):
        self.assertEqual(self.slice(FIXTURE, self.path("z.xml"), 0).returncode, 2)
        r = self.slice(FIXTURE, self.path("t.xml"), 1, "--types", "article,thesis")
        self.assertEqual(r.returncode, 2)

    def test_record_above_the_size_limit_fails(self):
        r = self.slice(FIXTURE, self.path("big.xml"), 7, "--max-record-bytes", "1024", "--chunk-bytes", "64")
        self.assertEqual(r.returncode, 0, r.stderr.decode())  # every fixture record is < 1024 bytes
        data = fixture_bytes().replace(b"<title>Another synthetic article.</title>",
                                       b"<title>" + b"x" * 2000 + b"</title>")
        p = self.path("dblp-big.xml")
        write_bytes(p, data)
        r = self.slice(p, self.path("big2.xml"), 7, "--max-record-bytes", "1024", "--chunk-bytes", "64")
        self.assertEqual(r.returncode, 4)
        self.assertIn("exceeds 1024 bytes", r.stderr.decode())

    def test_unknown_top_level_content_fails(self):
        data = fixture_bytes().replace(b"<book mdate", b"<pamphlet/>\n<book mdate", 1)
        p = self.path("dblp-odd.xml")
        write_bytes(p, data)
        r = self.slice(p, self.path("o.xml"), 7)
        self.assertEqual(r.returncode, 4)
        self.assertIn("unexpected top-level content", r.stderr.decode())

    def test_missing_doctype_fails(self):
        data = fixture_bytes().replace(b'<!DOCTYPE dblp SYSTEM "dblp.dtd">\n', b"")
        p = self.path("dblp-nodoctype.xml")
        write_bytes(p, data)
        self.assertEqual(self.slice(p, self.path("n.xml"), 1).returncode, 4)

    def test_default_types_equal_the_configured_reader_types(self):
        with open(CONFIG, encoding="utf-8") as f:
            m = re.search(r'^\s*recordTypes\s*=\s*"([^"]*)"', f.read(), re.M)
        self.assertIsNotNone(m, "pipeline.dblp.recordTypes not found in config/scholarchain.conf")
        self.assertEqual(tuple(m.group(1).split(",")), dblp_slice.DEFAULT_TYPES)

    def test_bounded_memory_on_a_larger_generated_input(self):
        # About 120 MB of uncompressed, highly compressible records (a gzip file of a few
        # hundred KB). A tool that read or decompressed the whole input at once would need
        # well over 120 MB; the streaming tool must stay under 96 MiB peak resident memory
        # and also runs under a 1 GiB address-space limit (the work-order bound).
        src = fixture_bytes()
        prolog = src[: src.index(b"<dblp>") + len(b"<dblp>")]
        rec = [b for t, b in source_records() if t == "article"][0]
        body = rec.replace(b"A synthetic article", b"y" * 300)
        total = 220000
        p = self.path("dblp-large.xml.gz")
        with gzip.GzipFile(p, "wb", compresslevel=1, mtime=0) as g:
            g.write(prolog + b"\n")
            for _ in range(total):
                g.write(body + b"\n")
            g.write(b"</dblp>\n")

        def limit():
            resource.setrlimit(resource.RLIMIT_AS, (1 << 30, 1 << 30))

        out = self.path("large.xml")
        # Slice all but one record, so nearly the whole input is streamed.
        r = run_tool("slice", p, out, "--works", str(total - 1), "--dtd", DTD, preexec=limit)
        self.assertEqual(r.returncode, 0, r.stderr.decode())
        peak_kib = resource.getrusage(resource.RUSAGE_CHILDREN).ru_maxrss  # KiB on Linux
        self.assertLess(peak_kib, 96 * 1024, f"peak RSS {peak_kib} KiB")
        with open(out, "rb") as f:
            n = sum(1 for line in f if START_LINE.match(line))
        self.assertEqual(n, total - 1)


if __name__ == "__main__":
    unittest.main(verbosity=2)
