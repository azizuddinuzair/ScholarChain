#!/usr/bin/env python3
"""DBLP bounded-sample helper (standard library only). Owner: dataset-engineer.

Subcommands:
  sample  PREFIX_GZ OUT_XML [--max-records N] [--head H] [--large L]
      Decompress a byte-range prefix of a DBLP dblp-YYYY-MM-DD.xml.gz release
      (a truncated gzip stream is expected), keep only complete top-level records,
      select records deterministically, and write a well-formed DBLP XML file whose
      records are byte-for-byte copies of the release (ISO-8859-1, entities kept).
  dois    SAMPLE_XML [--max N]
      Print DOIs from a DBLP sample in linkage-priority order: large-team publication
      records first (author count descending), then multi-author records in document
      order. Only DOIs taken from <ee>https://doi.org/...</ee> links are printed.

Selection rule for `sample` (documented in datasets/dataset-manifest.yaml):
  1. large: the L publication records (article, inproceedings, incollection, book)
     with the most <author> elements, plus the single `data` record with the most
     authors; ties break by document order.
  2. head: the first H records of any type, in document order.
  3. multi: further publication records with >= 2 authors and at least one DOI
     <ee> link, taken round-robin over record types and, within a type,
     round-robin over venue streams (the first two key segments, e.g.
     conf/igarss) in order of first appearance, until N records are selected.
  Output keeps document order. The run is deterministic for a fixed prefix.
"""
import argparse
import re
import sys
import zlib

RECORD_TYPES = "article|inproceedings|proceedings|book|incollection|phdthesis|mastersthesis|www|person|data"
PUB_TYPES = ("article", "inproceedings", "incollection", "book")
RECORD_RE = re.compile(
    rb"<(" + RECORD_TYPES.encode() + rb")\s[^>]*?key=\"([^\"]+)\"[^>]*>.*?</\1>", re.S
)
AUTHOR_RE = re.compile(rb"<author[\s>]")
DOI_RE = re.compile(rb"<ee[^>]*>https?://doi\.org/(10\.[^<\s]+)</ee>")

HEADER = b'<?xml version="1.0" encoding="ISO-8859-1"?>\n<!DOCTYPE dblp SYSTEM "dblp.dtd">\n<dblp>\n'
FOOTER = b"\n</dblp>\n"


def decompress_prefix(path):
    raw = open(path, "rb").read()
    d = zlib.decompressobj(16 + zlib.MAX_WBITS)
    try:
        return d.decompress(raw)
    except zlib.error as exc:  # corrupt, not merely truncated
        sys.exit(f"gzip prefix could not be decompressed: {exc}")


def parse_records(data):
    out = []
    for i, m in enumerate(RECORD_RE.finditer(data)):
        body = m.group(0)
        out.append(
            {
                "idx": i,
                "type": m.group(1).decode(),
                "key": m.group(2).decode("latin-1"),
                "bytes": body,
                "authors": len(AUTHOR_RE.findall(body)),
                "dois": [x.decode("latin-1") for x in DOI_RE.findall(body)],
            }
        )
    return out


def cmd_sample(a):
    data = decompress_prefix(a.prefix_gz)
    recs = parse_records(data)
    if not recs:
        sys.exit("no complete DBLP records found in prefix")
    chosen = {}

    def take(r):
        if len(chosen) < a.max_records and r["idx"] not in chosen:
            chosen[r["idx"]] = r

    pubs = [r for r in recs if r["type"] in PUB_TYPES]
    for r in sorted(pubs, key=lambda r: (-r["authors"], r["idx"]))[: a.large]:
        take(r)
    data_recs = [r for r in recs if r["type"] == "data"]
    if data_recs:
        take(sorted(data_recs, key=lambda r: (-r["authors"], r["idx"]))[0])
    for r in recs[: a.head]:
        take(r)
    # Round-robin over record types (article, inproceedings, incollection, book),
    # and within each type round-robin over venue streams (first two key segments,
    # e.g. conf/igarss) in order of first appearance, so no single type or stream
    # dominates the sample.
    per_type = {t: {} for t in PUB_TYPES}
    for r in pubs:
        if r["authors"] >= 2 and r["dois"]:
            per_type[r["type"]].setdefault("/".join(r["key"].split("/")[:2]), []).append(r)
    cursors = {t: 0 for t in PUB_TYPES}
    progress = True
    while len(chosen) < a.max_records and progress:
        progress = False
        for t in PUB_TYPES:
            queues = [q for q in per_type[t].values() if q]
            if not queues:
                continue
            q = queues[cursors[t] % len(queues)]
            cursors[t] += 1
            take(q.pop(0))
            progress = True
    sel = [chosen[k] for k in sorted(chosen)]
    with open(a.out_xml, "wb") as f:
        f.write(HEADER)
        f.write(b"\n".join(r["bytes"] for r in sel))
        f.write(FOOTER)
    by_type = {}
    for r in sel:
        by_type[r["type"]] = by_type.get(r["type"], 0) + 1
    print(f"complete records in prefix: {len(recs)}")
    print(f"selected records: {len(sel)} by type: {dict(sorted(by_type.items()))}")
    print(f"records with >=2 authors: {sum(1 for r in sel if r['authors'] >= 2)}")
    print(f"records with a DOI: {sum(1 for r in sel if r['dois'])}")
    print(f"records with orcid attributes: {sum(1 for r in sel if b'orcid=' in r['bytes'])}")
    top = max(sel, key=lambda r: r["authors"])
    toppub = max((r for r in sel if r["type"] in PUB_TYPES), key=lambda r: r["authors"])
    print(f"largest team: {top['key']} ({top['type']}, {top['authors']} authors)")
    print(f"largest publication team: {toppub['key']} ({toppub['authors']} authors, DOI {toppub['dois'][:1]})")


def cmd_dois(a):
    data = open(a.sample_xml, "rb").read()
    recs = parse_records(data)
    pubs = [r for r in recs if r["type"] in PUB_TYPES and r["dois"]]
    ordered = sorted([r for r in pubs if r["authors"] >= 10], key=lambda r: (-r["authors"], r["idx"]))
    ordered += [r for r in pubs if 2 <= r["authors"] < 10]
    seen = {}
    for r in ordered:
        doi = r["dois"][0]
        if doi.lower() not in seen:
            seen[doi.lower()] = True
            print(f"{doi}\t{r['key']}")
        if len(seen) >= a.max:
            break


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("sample")
    s.add_argument("prefix_gz")
    s.add_argument("out_xml")
    s.add_argument("--max-records", type=int, default=120)
    s.add_argument("--head", type=int, default=20)
    s.add_argument("--large", type=int, default=3)
    s.set_defaults(fn=cmd_sample)
    d = sub.add_parser("dois")
    d.add_argument("sample_xml")
    d.add_argument("--max", type=int, default=8)
    d.set_defaults(fn=cmd_dois)
    a = p.parse_args()
    a.fn(a)


if __name__ == "__main__":
    main()
