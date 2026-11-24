#!/usr/bin/env python3
"""Deterministic, streaming DBLP slice tool (standard library only). Owner: dataset-engineer.

Subcommands:
  slice INPUT OUT_XML --works N --dtd DTD [--types T1,T2,...] [--max-record-bytes B]
        [--chunk-bytes C]
      Read INPUT (a DBLP release .xml.gz, a byte-range prefix of one (a truncated gzip
      stream is expected and accepted), or an uncompressed DBLP .xml file) as a stream and
      write OUT_XML holding the first N top-level records, in file order, whose element
      name is in --types (default: the record types the Hadoop reader accepts,
      pipeline.dblp.recordTypes in config/scholarchain.conf). Records of other types are
      skipped. The output is:
        the input prolog, byte for byte (XML declaration, DOCTYPE, <dblp> start tag)
        "\\n" + record bytes, for every selected record (byte-for-byte copies)
        "\\n</dblp>\\n"
      so every record start tag begins a line (`grep -c '^<article '` counts them).
      The output is written to a temporary file, parsed with expat against DTD (entities
      resolved), its record counts are compared with the selection, and only then is it
      renamed to OUT_XML. If fewer than N records of the types are available before the
      input ends (or before a truncated prefix ends), nothing is written and the exit
      status is 3. A summary (key: value lines) is printed on stdout.
  check XML --dtd DTD
      Stream-parse XML with expat against DTD and print the record count per type.

Determinism: the output depends only on the input bytes, N, and --types. No timestamps,
no randomness, no environment values are written.

Memory: bounded by --chunk-bytes of compressed input, the decompressed output of one
chunk, and the largest record (--max-record-bytes, default 16777216, equal to
pipeline.dblp.maxRecordBytes). A longer record aborts the run (exit 4).

Exit status: 0 ok, 2 usage, 3 not enough records, 4 malformed or unreadable input,
5 output failed validation.
"""
import argparse
import hashlib
import os
import re
import sys
import xml.parsers.expat as expat
import zlib

# Top-level element names: the <dblp> content model of the DTD (2023-06-28).
TOP_LEVEL = (
    "article", "inproceedings", "proceedings", "book", "incollection",
    "phdthesis", "mastersthesis", "www", "person", "data",
)
# Must equal pipeline.dblp.recordTypes in config/scholarchain.conf (checked by the tests).
DEFAULT_TYPES = ("article", "inproceedings", "incollection", "book", "phdthesis", "mastersthesis")

START_RE = re.compile(rb"<(" + "|".join(TOP_LEVEL).encode() + rb")[\s>/]")
DBLP_START_RE = re.compile(rb"<dblp[\s>]")
WS = b" \t\r\n"
MAX_PROLOG = 65536
DEFAULT_CHUNK = 1 << 20
DEFAULT_MAX_RECORD = 16777216


class SliceError(Exception):
    def __init__(self, code, msg):
        super().__init__(msg)
        self.code = code


def chunks(path, chunk_bytes, state):
    """Yield decompressed (or plain) byte chunks of path. Sets state['truncated'] when a
    gzip stream ends before its trailer (a byte-range prefix)."""
    with open(path, "rb") as f:
        head = f.read(2)
        f.seek(0)
        if head != b"\x1f\x8b":
            state["format"] = "xml"
            while True:
                b = f.read(chunk_bytes)
                if not b:
                    return
                yield b
        state["format"] = "gzip"
        d = zlib.decompressobj(16 + zlib.MAX_WBITS)
        while True:
            b = f.read(chunk_bytes)
            if not b:
                break
            while b:
                try:
                    # max_length bounds the decompressed output per call, so a highly
                    # compressible chunk never expands into memory at once.
                    out = d.decompress(b, chunk_bytes)
                except zlib.error as exc:
                    raise SliceError(4, f"gzip input could not be decompressed: {exc}") from exc
                if out:
                    yield out
                if d.eof:
                    # Next gzip member, if any (multi-member files).
                    b = d.unused_data
                    d = zlib.decompressobj(16 + zlib.MAX_WBITS)
                    state["member_end"] = not b
                else:
                    b = d.unconsumed_tail
                    state["member_end"] = False
        tail = d.flush()
        if tail:
            yield tail
        state["truncated"] = not state.get("member_end", False)


class Scanner:
    """Streams complete top-level records out of a DBLP document."""

    def __init__(self, source, max_record_bytes):
        self.src = source
        self.buf = bytearray()
        self.pos = 0
        self.eof = False
        self.offset = 0  # absolute offset of buf[0] in the decompressed stream
        self.max_record = max_record_bytes

    def fill(self):
        if self.eof:
            return False
        try:
            b = next(self.src)
        except StopIteration:
            self.eof = True
            return False
        self.buf += b
        return True

    def compact(self):
        # Only called between records, so no index into buf is held elsewhere.
        if self.pos > (1 << 20):
            del self.buf[: self.pos]
            self.offset += self.pos
            self.pos = 0

    def prolog(self):
        while True:
            m = DBLP_START_RE.search(self.buf)
            if m:
                end = self.buf.find(b">", m.start())
                if end >= 0:
                    p = bytes(self.buf[: end + 1])
                    if not p.startswith(b"<?xml") or b"<!DOCTYPE dblp" not in p:
                        raise SliceError(4, "input does not start with an XML declaration and a dblp DOCTYPE")
                    self.pos = end + 1
                    return p
            if len(self.buf) > MAX_PROLOG:
                raise SliceError(4, f"no <dblp> start tag within the first {MAX_PROLOG} bytes")
            if not self.fill():
                raise SliceError(4, "input ended before the <dblp> start tag")

    def records(self):
        """Yield (type, bytes). Stops silently at the end of the input or of a truncated
        prefix (an incomplete last record is dropped); stops at </dblp>."""
        while True:
            self.compact()
            while True:
                while self.pos < len(self.buf) and self.buf[self.pos] in WS:
                    self.pos += 1
                if self.pos < len(self.buf) and len(self.buf) - self.pos >= 16:
                    break
                if not self.fill():
                    break
            if self.pos >= len(self.buf):
                return
            if self.buf.startswith(b"</dblp>", self.pos):
                return
            m = START_RE.match(self.buf, self.pos)
            if not m:
                if self.eof and len(self.buf) - self.pos < 16 and b"</dblp>".startswith(
                    bytes(self.buf[self.pos:])
                ):
                    return  # a truncated </dblp>
                snippet = bytes(self.buf[self.pos : self.pos + 40])
                raise SliceError(
                    4, f"unexpected top-level content at decompressed offset {self.offset + self.pos}: {snippet!r}"
                )
            name = m.group(1)
            end_tag = b"</" + name + b">"
            start = self.pos
            search = start
            while True:
                e = self.buf.find(end_tag, search)
                if e >= 0:
                    break
                if len(self.buf) - start > self.max_record:
                    raise SliceError(
                        4, f"<{name.decode()}> record at decompressed offset {self.offset + start} "
                        f"exceeds {self.max_record} bytes"
                    )
                search = max(start, len(self.buf) - len(end_tag))
                if not self.fill():
                    return  # incomplete last record of a prefix: dropped
            stop = e + len(end_tag)
            if stop - start > self.max_record:
                raise SliceError(
                    4, f"<{name.decode()}> record at decompressed offset {self.offset + start} "
                    f"exceeds {self.max_record} bytes"
                )
            rec = bytes(self.buf[start:stop])
            self.pos = stop
            yield name.decode(), rec


def check_xml(xml_path, dtd_path):
    """Stream-parse with expat, resolving the DTD; return {type: count} of depth-1 elements."""
    p = expat.ParserCreate()
    p.SetParamEntityParsing(expat.XML_PARAM_ENTITY_PARSING_ALWAYS)

    def ext(context, base, sysid, pubid):
        sp = p.ExternalEntityParserCreate(context)
        with open(dtd_path, "rb") as f:
            sp.ParseFile(f)
        return 1

    p.ExternalEntityRefHandler = ext
    depth = [0]
    counts = {}
    root = [None]

    def start(name, attrs):
        if depth[0] == 0:
            root[0] = name
        elif depth[0] == 1:
            counts[name] = counts.get(name, 0) + 1
        depth[0] += 1

    def end(name):
        depth[0] -= 1

    p.StartElementHandler = start
    p.EndElementHandler = end
    with open(xml_path, "rb") as f:
        p.ParseFile(f)
    if root[0] != "dblp":
        raise SliceError(5, f"root element is {root[0]!r}, expected 'dblp'")
    return counts


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""):
            h.update(b)
    return h.hexdigest()


def fmt_counts(c):
    return ", ".join(f"{k}={c[k]}" for k in sorted(c)) or "none"


def do_slice(inp, out, works, dtd, types, max_record, chunk_bytes):
    if works < 1:
        raise SliceError(2, "--works must be a positive integer")
    bad = [t for t in types if t not in TOP_LEVEL]
    if bad:
        raise SliceError(2, f"--types names elements that are not DBLP top-level records: {bad}")
    state = {}
    sc = Scanner(chunks(inp, chunk_bytes, state), max_record)
    prolog = sc.prolog()
    out_dir = os.path.dirname(os.path.abspath(out))
    os.makedirs(out_dir, exist_ok=True)
    tmp = os.path.join(out_dir, f".{os.path.basename(out)}.tmp-{os.getpid()}")
    selected, scanned = {}, {}
    n = 0
    try:
        with open(tmp, "wb") as f:
            f.write(prolog)
            for rtype, rec in sc.records():
                scanned[rtype] = scanned.get(rtype, 0) + 1
                if rtype in types:
                    f.write(b"\n")
                    f.write(rec)
                    selected[rtype] = selected.get(rtype, 0) + 1
                    n += 1
                    if n == works:
                        break
            f.write(b"\n</dblp>\n")
        if n < works:
            raise SliceError(
                3, f"only {n} records of types {','.join(types)} before the input ended "
                f"({'truncated prefix' if state.get('truncated') else 'end of input'}); {works} requested"
            )
        try:
            parsed = check_xml(tmp, dtd)
        except expat.ExpatError as exc:
            raise SliceError(5, f"output is not well-formed XML: {exc}") from exc
        if parsed != selected:
            raise SliceError(5, f"parsed record counts {fmt_counts(parsed)} differ from selected {fmt_counts(selected)}")
        os.replace(tmp, out)
    finally:
        if os.path.exists(tmp):
            os.remove(tmp)
    return {
        "input": inp,
        "input_format": state.get("format"),
        "input_bytes": os.path.getsize(inp),
        "input_sha256": sha256_file(inp),
        "output": out,
        "works": works,
        "types": ",".join(types),
        "records_read_by_type_up_to_last_selected": fmt_counts(scanned),
        "selected_records": n,
        "selected_records_by_type": fmt_counts(selected),
        "output_bytes": os.path.getsize(out),
        "output_sha256": sha256_file(out),
        "well_formed": "yes (expat, DTD resolved)",
    }


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("slice")
    s.add_argument("input")
    s.add_argument("out_xml")
    s.add_argument("--works", type=int, required=True)
    s.add_argument("--dtd", required=True)
    s.add_argument("--types", default=",".join(DEFAULT_TYPES))
    s.add_argument("--max-record-bytes", type=int, default=DEFAULT_MAX_RECORD)
    s.add_argument("--chunk-bytes", type=int, default=DEFAULT_CHUNK)
    c = sub.add_parser("check")
    c.add_argument("xml")
    c.add_argument("--dtd", required=True)
    a = p.parse_args(argv)
    try:
        if a.cmd == "slice":
            if a.chunk_bytes < 1 or a.max_record_bytes < 1024:
                raise SliceError(2, "--chunk-bytes must be >= 1 and --max-record-bytes >= 1024")
            types = tuple(t for t in a.types.split(",") if t)
            res = do_slice(a.input, a.out_xml, a.works, a.dtd, types, a.max_record_bytes, a.chunk_bytes)
            for k, v in res.items():
                print(f"{k}: {v}")
        else:
            counts = check_xml(a.xml, a.dtd)
            print(f"records: {sum(counts.values())}")
            print(f"records_by_type: {fmt_counts(counts)}")
    except SliceError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return exc.code
    except expat.ExpatError as exc:
        print(f"ERROR: not well-formed: {exc}", file=sys.stderr)
        return 5
    except OSError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 4
    return 0


if __name__ == "__main__":
    sys.exit(main())
