#!/usr/bin/env python3
"""Bounded OpenAlex and Crossref REST fetches (standard library only). Owner: dataset-engineer.

Subcommands:
  openalex-works  DOI_TSV OUT_JSONL [--max N]
  openalex-authors WORKS_JSONL OUT_JSONL [--max N]
  openalex-snapshot-head PART_GZ OUT_JSONL [--max N]
  crossref-works  DOI_TSV OUT_JSONL [--max N]
  openalex-authors-minimise IN_JSONL OUT_JSONL   (offline; applies AUTHOR_KEEP)

DOI_TSV lines are "doi<TAB>dblp_key" as printed by dblp_tool.py dois.

Credentials and contact details are optional and are read only from these
environment variables, never from arguments or files, and never printed:
  OPENALEX_API_KEY  sent as an Authorization: Bearer header when set
  CROSSREF_MAILTO   sent as the Crossref polite-pool mailto parameter when set

Redistribution filter applied to every written record (see datasets/LICENSES.md):
  Crossref: the "abstract" field is removed (abstracts stay under publisher or
            author copyright per Crossref's licensing documentation).
  OpenAlex: "abstract_inverted_index" is removed (derived from publisher
            abstracts; removed conservatively and to keep samples small).
  OpenAlex authors: only the AUTHOR_KEEP fields are written (privacy
            minimisation, Phase 3 human decision 3): identifiers, names,
            affiliations, a works summary, and updated_date for provenance.
            Topics, concepts (keywords), citation metrics, and award fields
            are removed.
Every other field is written exactly as returned. Records are sorted by input
order. Requests are sequential with a pause to respect documented rate limits.
"""
import argparse
import gzip
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

UA = os.environ.get("SC_USER_AGENT", "ScholarChain-dataset-scripts/0.1 (bounded sample retrieval)")
AUTHOR_KEEP = (
    "id", "ids", "orcid", "observed_orcids",
    "display_name", "display_name_alternatives", "full_name", "raw_author_names",
    "affiliations", "last_known_institutions",
    "works_count", "works_api_url",
    "updated_date",
)
PAUSE_SECONDS = 1.1  # Crossref public pool: 5 requests/s, concurrency 1; OpenAlex keyless: 10 requests/s


def get_json(url, headers=None):
    h = {"User-Agent": UA, "Accept": "application/json"}
    h.update(headers or {})
    req = urllib.request.Request(url, headers=h)
    for attempt in range(4):
        try:
            with urllib.request.urlopen(req, timeout=60) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as exc:
            if exc.code == 404:
                return 404, None
            if exc.code in (429, 500, 502, 503, 504) and attempt < 3:
                time.sleep(2 ** (attempt + 1))
                continue
            raise
        except urllib.error.URLError:
            if attempt < 3:
                time.sleep(2 ** (attempt + 1))
                continue
            raise
    raise RuntimeError("unreachable")


def read_dois(path, limit):
    out = []
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if line:
                doi, _, key = line.partition("\t")
                out.append((doi, key))
    return out[:limit]


def openalex_headers():
    key = os.environ.get("OPENALEX_API_KEY")
    return {"Authorization": f"Bearer {key}"} if key else {}


def minimise_author(r):
    return {k: r[k] for k in AUTHOR_KEEP if k in r}


def write_jsonl(path, records):
    with open(path, "w", encoding="utf-8") as f:
        for r in records:
            f.write(json.dumps(r, ensure_ascii=False, sort_keys=True) + "\n")


def cmd_openalex_works(a):
    recs, missing = [], []
    for doi, key in read_dois(a.doi_tsv, a.max):
        url = "https://api.openalex.org/works/doi:" + urllib.parse.quote(doi, safe="/:")
        status, body = get_json(url, openalex_headers())
        time.sleep(PAUSE_SECONDS)
        if status == 404 or body is None:
            missing.append((doi, key))
            continue
        body.pop("abstract_inverted_index", None)
        recs.append(body)
    write_jsonl(a.out_jsonl, recs)
    print(f"openalex works written: {len(recs)}; not found: {len(missing)} {missing}")


def cmd_openalex_authors(a):
    ids = []
    with open(a.works_jsonl, encoding="utf-8") as f:
        for line in f:
            w = json.loads(line)
            for au in w.get("authorships", []):
                aid = (au.get("author") or {}).get("id")
                if aid and aid not in ids and (au.get("author") or {}).get("orcid"):
                    ids.append(aid)
    ids = ids[: a.max]
    if not ids:
        write_jsonl(a.out_jsonl, [])
        print("openalex authors written: 0 (no authorships with ORCID)")
        return
    short = [i.rsplit("/", 1)[-1] for i in ids]
    url = (
        "https://api.openalex.org/authors?per-page=" + str(len(short))
        + "&filter=openalex_id:" + urllib.parse.quote("|".join(short), safe="|")
    )
    status, body = get_json(url, openalex_headers())
    found = {r["id"]: r for r in (body or {}).get("results", [])}
    recs = [minimise_author(found[i]) for i in ids if i in found]
    write_jsonl(a.out_jsonl, recs)
    print(f"openalex authors written: {len(recs)} of {len(ids)} requested")


def cmd_openalex_snapshot_head(a):
    recs = []
    with gzip.open(a.part_gz, "rt", encoding="utf-8") as f:
        for line in f:
            if len(recs) >= a.max:
                break
            r = json.loads(line)
            r.pop("abstract_inverted_index", None)
            recs.append(r)
    write_jsonl(a.out_jsonl, recs)
    print(f"openalex snapshot records written: {len(recs)}")


def cmd_openalex_authors_minimise(a):
    with open(a.in_jsonl, encoding="utf-8") as f:
        recs = [minimise_author(json.loads(line)) for line in f if line.strip()]
    write_jsonl(a.out_jsonl, recs)
    print(f"openalex authors minimised: {len(recs)}; fields kept: {', '.join(AUTHOR_KEEP)}")


def cmd_crossref_works(a):
    mailto = os.environ.get("CROSSREF_MAILTO")
    recs, missing = [], []
    for doi, key in read_dois(a.doi_tsv, a.max):
        url = "https://api.crossref.org/works/" + urllib.parse.quote(doi, safe="/")
        if mailto:
            url += "?mailto=" + urllib.parse.quote(mailto, safe="@")
        status, body = get_json(url)
        time.sleep(PAUSE_SECONDS)
        if status == 404 or body is None:
            missing.append((doi, key))
            continue
        msg = body.get("message", {})
        msg.pop("abstract", None)
        recs.append({"message-version": body.get("message-version"), "message": msg})
    write_jsonl(a.out_jsonl, recs)
    print(f"crossref works written: {len(recs)}; not found: {len(missing)} {missing}")


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)
    for name, fn, first in (
        ("openalex-works", cmd_openalex_works, "doi_tsv"),
        ("openalex-authors", cmd_openalex_authors, "works_jsonl"),
        ("openalex-snapshot-head", cmd_openalex_snapshot_head, "part_gz"),
        ("crossref-works", cmd_crossref_works, "doi_tsv"),
    ):
        s = sub.add_parser(name)
        s.add_argument(first)
        s.add_argument("out_jsonl")
        s.add_argument("--max", type=int, default=8)
        s.set_defaults(fn=fn)
    s = sub.add_parser("openalex-authors-minimise")
    s.add_argument("in_jsonl")
    s.add_argument("out_jsonl")
    s.add_argument("--max", type=int, default=8)
    s.set_defaults(fn=cmd_openalex_authors_minimise)
    a = p.parse_args()
    if a.max < 1 or a.max > 200:
        sys.exit("--max must be between 1 and 200 for a bounded sample")
    a.fn(a)


if __name__ == "__main__":
    main()
