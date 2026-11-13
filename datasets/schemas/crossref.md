# Crossref schema note

Owner: dataset-engineer. Source: the Crossref REST API `https://api.crossref.org/works/{doi}`, message-version 1.0.0. Bulk equivalent: the annual Public Data File (JSON Lines, March 2026, DOI 10.13003/nggf-vt1j), which is not downloaded. Sample: `datasets/samples/crossref/works-linked-dblp.jsonl`. Each line is `{"message-version": ..., "message": {...}}`, with `message.abstract` removed.

## Fields used (`message.*`)

| Field | Notes |
|---|---|
| `DOI` | lower case in responses |
| `type` | for example `proceedings-article`, `book-chapter` |
| `title[]`, `subtitle[]`, `short-title[]` | arrays |
| `author[]` | `given`, `family`, `sequence` (`first` or `additional`), `affiliation[]`, `ORCID` (when deposited; absent in all 8 sample records), `authenticated-orcid` |
| `container-title[]`, `short-container-title[]`, `event` | venue |
| `issued`, `published`, `published-print` | `date-parts` arrays such as `[[2023, 7, 16]]` |
| `publisher`, `member`, `prefix` | |
| `reference[]`, `reference-count`, `is-referenced-by-count` | citation context |
| `license[]`, `link[]`, `funder[]` | when deposited |
| `indexed`, `deposited`, `created` | timestamps for incremental retrieval |

## Linkage keys

| Linkage key | Derivation |
|---|---|
| `doi` | `DOI`, lower-cased; joins DBLP `ee` DOIs and OpenAlex `doi` |
| `title` | `title[0]` |
| `author_sequence` | array order of `author[]` (`sequence` only distinguishes first from additional) |
| `orcid` | `author[].ORCID` with `https://orcid.org/` stripped, when present |
| `year` | `issued.date-parts[0][0]` |
| venue | `container-title[0]` |

Abstracts are under publisher or author copyright, so they never enter committed samples.
