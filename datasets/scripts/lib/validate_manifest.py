#!/usr/bin/env python3
"""Validate datasets/dataset-manifest.yaml and datasets/samples/ (standard library only).

Owner: dataset-engineer. PyYAML is not installed, so this reads the strict YAML subset
the manifest is written in: block mappings, block sequences (of scalars or mappings),
double-quoted or plain scalars, full-line comments. Anchors, flow collections other
than [], block scalars, and inline comments are rejected.

Checks:
  1. every required dataset (dblp, openalex, orcid, crossref) is present;
  2. every required field and sub-field is present and non-empty;
  3. s3_raw_prefix is a template under s3://{raw_bucket}/ (no real bucket name);
  4. retrieval scripts exist and are bash strict-mode scripts;
  5. every sample listed exists, matches its recorded SHA-256 and byte size, is at
     most 1,000,000 bytes, and all samples total at most 5,000,000 bytes;
  6. every file under datasets/samples/ is listed in the manifest;
  7. sample content parses: JSON Lines, ORCID XML, DBLP XML against the local DTD;
  8. fields marked UNVERIFIED are listed (they are allowed, but reported);
  9. privacy minimisation (Phase 3 human decision 3): ORCID samples contain no
     email, researcher-url, address, keyword, history, preferences, or biography
     element and no activity section other than employments, educations, and works
     (repair 01 human ruling), and OpenAlex author samples contain only
     ALLOWED_AUTHOR_FIELDS. README.md files under samples/ are listed but not parsed.
 10. optional `slices` entries (Phase 14 pipeline inputs, gitignored) have every
     SLICE_FIELDS value, lie under datasets/downloads/ or datasets/raw/, and, when the
     file is present locally and the values are recorded, match their SHA-256 and size.
Exit status 0 only when every check passes.
"""
import hashlib
import json
import os
import re
import sys
import xml.parsers.expat as expat

REQUIRED_DATASETS = ("dblp", "openalex", "orcid", "crossref")
REQUIRED_FIELDS = {
    "name": None,
    "purpose": None,
    "required": None,
    "owning_agent": None,
    "official_source": ("landing_page", "documentation"),
    "license": ("name", "url", "reuse_terms", "terms_source"),
    "snapshot": ("snapshot_date", "retrieval_date"),
    "retrieval": ("script", "sample_command", "full_command"),
    "format": ("file_format", "compression"),
    "size": ("expected", "observed"),
    "s3_raw_prefix": None,
    "integrity": ("upstream_checksum", "etag_policy", "sample_checksums"),
    "schema_version": None,
    "subset_rule": None,
    "incremental_update_strategy": None,
    "linkage_fields": None,
    "privacy": None,
    "limitations": None,
    "validation_commands": None,
    "samples": None,
}
SAMPLE_FIELDS = ("path", "sha256", "bytes", "records", "description")
SLICE_FIELDS = ("path", "selection_rule", "input", "records", "records_by_type", "sha256", "bytes",
                "command", "validation")
MAX_FILE_BYTES = 1_000_000
MAX_TOTAL_BYTES = 5_000_000
# Must equal AUTHOR_KEEP in lib/api_tool.py (duplicated: python3 -I does not put lib/ on sys.path).
ALLOWED_AUTHOR_FIELDS = (
    "id", "ids", "orcid", "observed_orcids",
    "display_name", "display_name_alternatives", "full_name", "raw_author_names",
    "affiliations", "last_known_institutions",
    "works_count", "works_api_url",
    "updated_date",
)
ORCID_NS = "http://www.orcid.org/ns/"
ORCID_FORBIDDEN_NS = ("email", "researcher-url", "address", "keyword", "history", "preferences")
# Human ruling (repair 01): ORCID keeps employments and educations only among affiliation
# types, plus work summaries; every other activity section must be absent.
ORCID_ALLOWED_ACTIVITIES = ("activities-summary", "employments", "educations", "works",
                            "affiliation-group", "group")
ORCID_FORBIDDEN_ACTIVITY_NS = ("distinction", "invited-position", "membership", "qualification",
                               "service", "funding", "peer-review", "research-resource")
KEY_RE = re.compile(r"^([A-Za-z0-9_.-]+):(?: (.*))?$")


class ManifestError(Exception):
    pass


def parse_scalar(s, lineno):
    s = s.strip()
    if s.startswith('"'):
        if not s.endswith('"') or len(s) < 2:
            raise ManifestError(f"line {lineno}: unterminated double-quoted string")
        try:
            return json.loads(s)
        except json.JSONDecodeError as exc:
            raise ManifestError(f"line {lineno}: bad double-quoted string: {exc}")
    if s.startswith(("'", "&", "*", "{", "|", ">")) or (s.startswith("[") and s != "[]"):
        raise ManifestError(f"line {lineno}: unsupported YAML construct: {s[:20]}")
    if " #" in s:
        raise ManifestError(f"line {lineno}: inline comments are not supported; quote the value")
    if s == "[]":
        return []
    if s in ("true", "false"):
        return s == "true"
    if s in ("null", "~", ""):
        return None
    if re.fullmatch(r"-?\d+", s):
        return int(s)
    return s


def load(path):
    lines = []
    with open(path, encoding="utf-8") as f:
        for n, raw in enumerate(f, 1):
            if "\t" in raw[: len(raw) - len(raw.lstrip())]:
                raise ManifestError(f"line {n}: tab indentation")
            stripped = raw.strip()
            if not stripped or stripped.startswith("#") or stripped == "---":
                continue
            lines.append([len(raw) - len(raw.lstrip(" ")), stripped, n])

    def block(i, indent):
        if lines[i][1] == "-" or lines[i][1].startswith("- "):
            return seq(i, indent)
        return mapping(i, indent)

    def mapping(i, indent):
        out = {}
        while i < len(lines) and lines[i][0] == indent and not lines[i][1].startswith("- "):
            ind, text, n = lines[i]
            m = KEY_RE.match(text)
            if not m:
                raise ManifestError(f"line {n}: expected 'key: value'")
            key, rest = m.group(1), m.group(2)
            if key in out:
                raise ManifestError(f"line {n}: duplicate key {key}")
            i += 1
            if rest is not None and rest.strip() != "":
                out[key] = parse_scalar(rest, n)
            elif i < len(lines) and lines[i][0] > indent:
                out[key], i = block(i, lines[i][0])
            elif i < len(lines) and lines[i][0] == indent and lines[i][1].startswith("- "):
                out[key], i = seq(i, indent)
            else:
                out[key] = None
        if i < len(lines) and lines[i][0] > indent:
            raise ManifestError(f"line {lines[i][2]}: unexpected indentation")
        return out, i

    def seq(i, indent):
        out = []
        while i < len(lines) and lines[i][0] == indent and (lines[i][1] == "-" or lines[i][1].startswith("- ")):
            ind, text, n = lines[i]
            item = text[1:].strip()
            if KEY_RE.match(item) and not item.startswith('"'):
                lines[i] = [indent + 2, item, n]
                val, i = mapping(i, indent + 2)
                out.append(val)
            else:
                out.append(parse_scalar(item, n))
                i += 1
        return out, i

    if not lines:
        raise ManifestError("empty manifest")
    doc, i = block(0, lines[0][0])
    if i != len(lines):
        raise ManifestError(f"line {lines[i][2]}: content after end of document")
    return doc


def empty(v):
    return v is None or (isinstance(v, (str, list, dict)) and len(v) == 0)


def walk_unverified(prefix, v, acc):
    if isinstance(v, dict):
        for k, x in v.items():
            walk_unverified(f"{prefix}.{k}", x, acc)
    elif isinstance(v, list):
        for j, x in enumerate(v):
            walk_unverified(f"{prefix}[{j}]", x, acc)
    elif isinstance(v, str) and "UNVERIFIED:" in v:
        acc.append(f"{prefix}: {v}")


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 16), b""):
            h.update(chunk)
    return h.hexdigest()


def check_dblp_xml(xml_path, dtd_path):
    p = expat.ParserCreate()
    p.SetParamEntityParsing(expat.XML_PARAM_ENTITY_PARSING_ALWAYS)

    def ext(context, base, sysid, pubid):
        sp = p.ExternalEntityParserCreate(context)
        with open(dtd_path, "rb") as f:
            sp.ParseFile(f)
        return 1

    p.ExternalEntityRefHandler = ext
    count = [0]

    def start(name, attrs):
        if "key" in attrs:
            count[0] += 1

    p.StartElementHandler = start
    with open(xml_path, "rb") as f:
        p.ParseFile(f)
    return count[0]


def check_content(abs_path, root):
    name = os.path.basename(abs_path)
    if name.endswith(".jsonl"):
        n = 0
        authors = "/openalex/authors" in abs_path.replace(os.sep, "/")
        with open(abs_path, encoding="utf-8") as f:
            for line in f:
                rec = json.loads(line)
                n += 1
                if authors:
                    extra = sorted(k for k in rec if k not in ALLOWED_AUTHOR_FIELDS)
                    if extra:
                        raise ManifestError(f"privacy: record {n} has non-allowed author fields {extra}")
        return n
    if name.endswith(".dtd") or name == "README.md":
        return None
    if name.endswith(".xml") and "/dblp/" in abs_path.replace(os.sep, "/"):
        return check_dblp_xml(abs_path, os.path.join(os.path.dirname(abs_path), "dblp.dtd"))
    if name.endswith(".xml"):
        p = expat.ParserCreate(namespace_separator=" ")
        bad = []

        def start(tag, attrs):
            uri, _, local = tag.rpartition(" ")
            if uri.startswith(ORCID_NS):
                ns = uri[len(ORCID_NS):]
                if (ns in ORCID_FORBIDDEN_NS or ns in ORCID_FORBIDDEN_ACTIVITY_NS
                        or (ns == "person" and local == "biography")
                        or (ns == "activities" and local not in ORCID_ALLOWED_ACTIVITIES)):
                    bad.append(f"{ns}:{local}")

        p.StartElementHandler = start
        with open(abs_path, "rb") as f:
            p.ParseFile(f)
        if bad:
            raise ManifestError(f"privacy: forbidden ORCID elements {bad[:5]}")
        return 1
    raise ManifestError(f"no content check defined for {abs_path}")


def check_slices(root, ds, entry, errors):
    """Optional `slices` list (prepared pipeline inputs in gitignored data paths, Phase 14).

    Each entry needs SLICE_FIELDS; its path must lie under datasets/downloads/ or
    datasets/raw/. When the file exists locally and sha256 and bytes are recorded values,
    they are checked; a slice that is absent on this machine is reported, not failed,
    because slices are not committed.
    """
    for j, s in enumerate(entry.get("slices") or []):
        tag = f"{ds}.slices[{j}]"
        if not isinstance(s, dict):
            errors.append(f"{tag}: not a mapping")
            continue
        for sf in SLICE_FIELDS:
            if empty(s.get(sf)):
                errors.append(f"{tag}.{sf}: missing or empty")
        rel = s.get("path") or ""
        if not (rel.startswith("datasets/downloads/") or rel.startswith("datasets/raw/")):
            errors.append(f"{tag}.path: must be under datasets/downloads/ or datasets/raw/ (gitignored)")
            continue
        ap = os.path.join(root, rel)
        want_sha, want_bytes = s.get("sha256"), s.get("bytes")
        if not os.path.isfile(ap):
            print(f"slice not present locally (not checked): {rel}")
            continue
        if isinstance(want_sha, str) and re.fullmatch(r"[0-9a-f]{64}", want_sha):
            digest = sha256(ap)
            if digest != want_sha:
                errors.append(f"{tag}: SHA-256 mismatch for {rel}: recorded {want_sha}, actual {digest}")
        if isinstance(want_bytes, int) and os.path.getsize(ap) != want_bytes:
            errors.append(f"{tag}: byte size mismatch for {rel}: recorded {want_bytes}, actual {os.path.getsize(ap)}")
        print(f"ok slice {rel} bytes={os.path.getsize(ap)}")


def main():
    if len(sys.argv) != 3:
        sys.exit("usage: validate_manifest.py REPO_ROOT MANIFEST")
    root, manifest_path = sys.argv[1], sys.argv[2]
    errors, unverified = [], []
    try:
        doc = load(manifest_path)
    except (ManifestError, OSError) as exc:
        print(f"FAIL manifest parse: {exc}")
        return 1
    if empty(doc.get("manifest_version")):
        errors.append("manifest_version missing")
    datasets = doc.get("datasets") or {}
    listed = {}
    total = 0
    for ds in REQUIRED_DATASETS:
        if ds not in datasets:
            errors.append(f"{ds}: dataset entry missing")
    for ds, entry in datasets.items():
        if not isinstance(entry, dict):
            errors.append(f"{ds}: entry is not a mapping")
            continue
        for field, subs in REQUIRED_FIELDS.items():
            if field not in entry or empty(entry[field]):
                errors.append(f"{ds}.{field}: missing or empty")
                continue
            if subs:
                if not isinstance(entry[field], dict):
                    errors.append(f"{ds}.{field}: must be a mapping with {subs}")
                    continue
                for sub in subs:
                    if empty(entry[field].get(sub)):
                        errors.append(f"{ds}.{field}.{sub}: missing or empty")
        walk_unverified(ds, entry, unverified)
        prefix = entry.get("s3_raw_prefix") or ""
        if not (isinstance(prefix, str) and prefix.startswith("s3://{raw_bucket}/") and prefix.endswith("/")):
            errors.append(f"{ds}.s3_raw_prefix: must be a template starting with s3://{{raw_bucket}}/ and ending with /")
        script = ((entry.get("retrieval") or {}).get("script")) or ""
        spath = os.path.join(root, script)
        if not os.path.isfile(spath):
            errors.append(f"{ds}.retrieval.script: {script} does not exist")
        else:
            with open(spath, encoding="utf-8") as f:
                if "set -euo pipefail" not in f.read():
                    errors.append(f"{ds}.retrieval.script: {script} lacks bash strict mode")
        for j, s in enumerate(entry.get("samples") or []):
            tag = f"{ds}.samples[{j}]"
            if not isinstance(s, dict):
                errors.append(f"{tag}: not a mapping")
                continue
            for sf in SAMPLE_FIELDS:
                if empty(s.get(sf)):
                    errors.append(f"{tag}.{sf}: missing or empty")
            rel = s.get("path") or ""
            if not rel.startswith("datasets/samples/"):
                errors.append(f"{tag}.path: must be under datasets/samples/")
                continue
            ap = os.path.join(root, rel)
            if not os.path.isfile(ap):
                errors.append(f"{tag}: {rel} does not exist")
                continue
            listed[os.path.normpath(ap)] = ds
            size = os.path.getsize(ap)
            total += size
            digest = sha256(ap)
            if digest != s.get("sha256"):
                errors.append(f"{tag}: SHA-256 mismatch for {rel}: recorded {s.get('sha256')}, actual {digest}")
            if size != s.get("bytes"):
                errors.append(f"{tag}: byte size mismatch for {rel}: recorded {s.get('bytes')}, actual {size}")
            if size > MAX_FILE_BYTES:
                errors.append(f"{tag}: {rel} is {size} bytes, above {MAX_FILE_BYTES}")
            try:
                n = check_content(ap, root)
                if n is not None and isinstance(s.get("records"), int) and n != s["records"]:
                    errors.append(f"{tag}: {rel} has {n} records, manifest says {s['records']}")
                print(f"ok sample {rel} bytes={size} sha256={digest} records={n if n is not None else 'n/a'}")
            except Exception as exc:  # noqa: BLE001 - report any parse failure
                errors.append(f"{tag}: {rel} content check failed: {exc}")
        check_slices(root, ds, entry, errors)
    if total > MAX_TOTAL_BYTES:
        errors.append(f"samples total {total} bytes, above {MAX_TOTAL_BYTES}")
    samples_root = os.path.join(root, "datasets", "samples")
    for dirpath, _, files in os.walk(samples_root):
        for fn in files:
            ap = os.path.normpath(os.path.join(dirpath, fn))
            if ap not in listed:
                errors.append(f"unlisted sample file: {os.path.relpath(ap, root)}")
    print(f"datasets: {', '.join(datasets)}")
    print(f"samples listed: {len(listed)}; total bytes: {total}")
    print(f"UNVERIFIED fields: {len(unverified)}")
    for u in unverified:
        print(f"  {u}")
    if errors:
        for e in errors:
            print(f"FAIL {e}")
        print(f"RESULT: FAIL ({len(errors)} errors)")
        return 1
    print("RESULT: PASS")
    return 0


if __name__ == "__main__":
    sys.exit(main())
