# DBLP XML schema note

Owner: dataset-engineer. Source: dblp monthly snapshot release 2026-11-01 (DOI 10.4230/dblp.xml.2026-11-01). Schema: DTD release 2023-06-28 (DOI 10.4230/dblp.xml.dtd.2023-06-28). Sample: `datasets/samples/dblp/dblp-2026-11-01-sample.xml` with `datasets/samples/dblp/dblp.dtd`.

## Document shape

- One XML document: `<?xml version="1.0" encoding="ISO-8859-1"?>`, `<!DOCTYPE dblp SYSTEM "dblp.dtd">`, root `<dblp>`.
- Top-level record elements (DTD 2023-06-28): `article`, `inproceedings`, `proceedings`, `book`, `incollection`, `phdthesis`, `mastersthesis`, `www`, `person`, `data`. Records do not nest. In the release file, consecutive records can share a line (`</incollection><incollection ...>`), so a parser must not assume one record per line.
- Non-ASCII characters appear as named entities, such as `&eacute;`, that the DTD defines. A parser must load the DTD or map the entities itself.

## Fields used

| Field | XML location | Notes |
|---|---|---|
| record type | element name | `data` records can have hundreds of authors (397 in the sample) |
| DBLP key | `key` attribute | stable record identifier, for example `conf/igarss/KrischRBPRWHKDS21` |
| mdate | `mdate` attribute | last modification date of the record |
| publtype | `publtype` attribute | for example `encyclopedia` |
| authors | ordered `author` elements | order is significant; can be absent; homonyms carry a 4-digit suffix (`Manish Singh 0001`) |
| author ORCID | `orcid` attribute on `author` | present for some authors only |
| editors | `editor` elements | mainly on `proceedings` and `book` |
| title | `title` | can contain inline markup and entities; usually ends with a period |
| year | `year` | |
| venue | `booktitle` (conference, collection) or `journal` (article) | |
| electronic edition | `ee` elements | DOI links have the form `https://doi.org/10.x/...` |
| DBLP page | `url` | relative DBLP table-of-contents path |
| crossref | `crossref` | key of the parent proceedings record |

## Identifiers and linkage keys

| Linkage key | Derivation |
|---|---|
| `dblp_key` | `key` attribute, verbatim |
| `doi` | text of each `ee` matching `https?://doi.org/(10\..+)`, lower-cased for matching (OpenAlex and Crossref return DOIs in lower case, while DBLP keeps the publisher's case, for example `10.1109/IGARSS52108.2023.10281729`) |
| `orcid` | `author/@orcid` when present; strong identity evidence for that author mention |
| `normalized_title` | `title` text with entities decoded and markup removed; normalization rules belong to `hadoop-engineer` and `entity-resolution-engineer` |
| `author_sequence` | position of each `author` element (1-based) |
| `year`, `venue` | `year`; `booktitle` or `journal` |

A matching author name is never enough evidence of author identity.
