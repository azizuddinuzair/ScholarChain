#!/usr/bin/env python3
"""ORCID public data file bounded-sample helper (standard library only). Owner: dataset-engineer.

Usage: orcid_tool.py PREFIX_GZ OUT_DIR [--max-records N] [--max-record-bytes B]

PREFIX_GZ is a byte-range prefix of ORCID_YYYY_MM_summaries.tar.gz (a truncated gzip
and tar stream is expected). Members are read in archive order. Selection rule:
  - regular files ending in .xml only;
  - skip any summary containing a public <email:email> element (privacy minimisation);
  - skip any summary larger than --max-record-bytes (default 65536);
  - keep the first N remaining summaries and write each as OUT_DIR/<iD>.xml after
    privacy minimisation (Phase 3 human decision 3; see minimise() below). The output
    is a field-minimised extract, not a complete ORCID record. Error documents (for
    example locked records) carry no personal fields and are written byte-for-byte.

Retained elements (everything else is removed):
  record:record
    common:orcid-identifier                     identifier
    person:person
      person:name                               names (given, family, credit name)
      other-name:other-names                    names
      external-identifier:external-identifiers  identifiers
      common:last-modified-date
    activities:activities-summary
      activities:employments                    affiliation / employment summaries
      activities:educations                     affiliation summaries
      activities:works                          work summaries (DOIs and other ids)
      common:last-modified-date
Removed include: preferences, history (email-verification flags), person:biography,
researcher-url:researcher-urls (personal URLs), email:emails, address:addresses
(country of residence), keyword:keywords, and the other activity sections
(distinctions, fundings, invited positions, memberships, peer reviews,
qualifications, research resources, services).
"""
import argparse
import io
import os
import re
import sys
import tarfile
import xml.etree.ElementTree as ET
import zlib

ORCID_RE = re.compile(r"^\d{4}-\d{4}-\d{4}-\d{3}[\dX]$")
NS = "http://www.orcid.org/ns/"
KEEP_RECORD = (NS + "common}orcid-identifier", NS + "person}person", NS + "activities}activities-summary")
KEEP_PERSON = (
    NS + "person}name",
    NS + "other-name}other-names",
    NS + "external-identifier}external-identifiers",
    NS + "common}last-modified-date",
)
KEEP_ACTIVITIES = (
    NS + "activities}employments",
    NS + "activities}educations",
    NS + "activities}works",
    NS + "common}last-modified-date",
)
# Namespaces that must never appear in a minimised summary (checked after pruning).
FORBIDDEN_NS = ("email", "researcher-url", "address", "keyword", "history", "preferences")


def _prune(parent, keep):
    for child in list(parent):
        if child.tag not in keep:
            parent.remove(child)


def minimise(body):
    """Return the privacy-minimised summary bytes, or body unchanged for error documents."""
    prefixes = []
    for _, (prefix, uri) in ET.iterparse(io.BytesIO(body), events=("start-ns",)):
        prefixes.append((prefix, uri))
    root = ET.fromstring(body)
    if root.tag != "{" + NS + "record}record":
        return body
    for prefix, uri in prefixes:
        ET.register_namespace(prefix, uri)
    _prune(root, ["{" + t for t in KEEP_RECORD])
    for child in root:
        if child.tag == "{" + NS + "person}person":
            _prune(child, ["{" + t for t in KEEP_PERSON])
        elif child.tag == "{" + NS + "activities}activities-summary":
            _prune(child, ["{" + t for t in KEEP_ACTIVITIES])
    for el in root.iter():
        for bad in FORBIDDEN_NS:
            if el.tag.startswith("{" + NS + bad + "}") or el.tag == "{" + NS + "person}biography":
                raise ValueError(f"minimisation left forbidden element {el.tag}")
    return ET.tostring(root, encoding="UTF-8", xml_declaration=True) + b"\n"


def main():
    p = argparse.ArgumentParser()
    p.add_argument("prefix_gz")
    p.add_argument("out_dir")
    p.add_argument("--max-records", type=int, default=10)
    p.add_argument("--max-record-bytes", type=int, default=65536)
    a = p.parse_args()
    raw = open(a.prefix_gz, "rb").read()
    data = zlib.decompressobj(16 + zlib.MAX_WBITS).decompress(raw)
    kept, seen, skipped_email, skipped_size = [], 0, 0, 0
    try:
        with tarfile.open(fileobj=io.BytesIO(data), mode="r|") as tf:
            for m in tf:
                if len(kept) >= a.max_records:
                    break
                if not m.isfile() or not m.name.endswith(".xml"):
                    continue
                seen += 1
                ident = os.path.basename(m.name)[: -len(".xml")]
                if not ORCID_RE.match(ident):
                    continue
                body = tf.extractfile(m).read()
                if m.size > a.max_record_bytes:
                    skipped_size += 1
                    continue
                if b"<email:email " in body or b"<email:email>" in body:
                    skipped_email += 1
                    continue
                kept.append((ident, minimise(body)))
    except (tarfile.ReadError, EOFError):
        pass  # expected at the truncated end of the prefix
    if len(kept) < a.max_records:
        print(f"warning: only {len(kept)} summaries available in prefix", file=sys.stderr)
    os.makedirs(a.out_dir, exist_ok=True)
    for ident, body in kept:
        with open(os.path.join(a.out_dir, ident + ".xml"), "wb") as f:
            f.write(body)
    print(f"summaries scanned: {seen}; kept: {len(kept)}; skipped (public email): {skipped_email}; skipped (size): {skipped_size}")


if __name__ == "__main__":
    main()
