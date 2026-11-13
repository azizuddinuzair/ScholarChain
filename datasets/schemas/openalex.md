# OpenAlex schema note

Owner: dataset-engineer. Source: OpenAlex standard-format snapshot 2026-10-14 (`s3://openalex/data/jsonl/`, HTTPS mirror `https://openalex.s3.amazonaws.com/`) and the REST API `https://api.openalex.org`. Schema version: UNVERIFIED. OpenAlex publishes no schema version number, so the release date identifies the schema state.

Samples:
- `datasets/samples/openalex/works-snapshot-2026-10-14-head.jsonl` (snapshot works)
- `datasets/samples/openalex/works-linked-dblp.jsonl` (API works for DBLP-sample DOIs)
- `datasets/samples/openalex/authors-linked-dblp.jsonl` (API authors)

`abstract_inverted_index` is removed from every sample record.

## Layout

- `data/jsonl/<entity>/updated_date=YYYY-MM-DD/part_NNNN.gz`. Each file is gzip JSON Lines with one entity per line and up to 400,000 records per part.
- `data/jsonl/<entity>/manifest.json` lists every part's `url`, `meta.content_length`, and `meta.record_count`, plus the totals and the release `date`.
- `data/jsonl/works/deleted_ids.csv.gz` is the works deletion log.

## Work fields used

| Field | Notes |
|---|---|
| `id` | `https://openalex.org/W...` |
| `doi`, `ids.doi` | `https://doi.org/...`, lower case |
| `title`, `display_name` | |
| `publication_year`, `publication_date` | |
| `type` | for example `article` |
| `authorships[]` | `author_position`, `author.id`, `author.display_name`, `author.orcid`, `raw_author_name`, `raw_orcid`, `institutions[]`, `affiliations[]`, `raw_affiliation_strings`, `countries`, `is_corresponding` |
| `primary_location.source` | venue (source) id and name |
| `topics[]`, `primary_topic` | topic hierarchy ids |
| `referenced_works[]`, `cited_by_count` | citation context |
| `updated_date`, `created_date` | freshness |

## Author fields used

`id` (`https://openalex.org/A...`), `orcid`, `ids`, `observed_orcids`, `display_name`, `display_name_alternatives`, `full_name`, `raw_author_names`, `affiliations[]`, `last_known_institutions[]`, `works_count`, `works_api_url`, `updated_date`. These are the only fields kept in the committed author sample (privacy, Phase 3 human decision 3); `topics[]` and all other author fields are removed.

## Linkage keys

| Linkage key | Derivation |
|---|---|
| `doi` | strip the `https://doi.org/` prefix and lower-case; joins DBLP `ee` DOIs and Crossref `DOI` |
| `openalex_work_id` | `id` suffix `W...` |
| `openalex_author_id` | `authorships[].author.id` suffix `A...` |
| `orcid` | `authorships[].author.orcid` or `raw_orcid`, and author `orcid`; strip `https://orcid.org/`; joins ORCID iDs and DBLP `author/@orcid` |
| `author_position` | positional evidence against the DBLP `author_sequence` (OpenAlex uses `first`, `middle`, and `last`, not an index; the array order gives the index) |
| `title`, `publication_year`, venue | secondary evidence |

OpenAlex author IDs are machine clusters. They are candidates, not ground truth.
