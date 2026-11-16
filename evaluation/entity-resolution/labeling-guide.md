# Entity-resolution labelling guide (Phase 5)

This guide is for the human labeller. You label candidate pairs from
`review-queue.csv` as SAME, DIFFERENT, or UNSURE. Your labels become the gold set that Session C
uses to measure the entity-resolution system. No agent writes or reads your labels outside test
code (gold-label rule in `CLAUDE.md`).

## 1. Files

| File | What it is | Open it? |
|---|---|---|
| `review-queue.csv` | The pairs to label: one row per pair, with source fields only. | Yes. Do not edit it. |
| `gold-labels.template.csv` | The header of the label file. | Yes. Copy it. |
| `gold-labels.csv` | Your labels. Only you create and edit it. | Yes (you create it). |
| `review-queue-system-decisions.csv` | The system's decision, score, features, and stratum for each row. | **No. Do not open it while labelling.** |
| `review-queue-manifest.json` | Sampling seed, strata, and counts. | **No. Do not open it while labelling.** |

Do not open the two hidden files until you have finished labelling every row you intend to label.
They reveal what the system decided, and seeing it would bias your labels.

## 2. How to record labels

1. Copy `gold-labels.template.csv` to `gold-labels.csv` in this directory. Its header is
   `candidate_pair_id,label,notes`.
2. For each row of `review-queue.csv` that you label, add one line to `gold-labels.csv`:
   - `candidate_pair_id`: copied exactly from the queue row (it starts with `er-pair:`).
   - `label`: exactly `SAME`, `DIFFERENT`, or `UNSURE` (upper case).
   - `notes`: optional free text. Quote it if it contains a comma. Use it for anything unusual,
     for example "DOIs differ but same paper" or "record not found on one side".
3. One line per pair, no duplicates. Leaving a pair out is allowed; it is then simply not in the
   gold set. Please try to label every row.

UNSURE rows are excluded from precision, recall, and F1, and their number is reported separately.
Use UNSURE honestly: it is better than a guess.

## 3. Reading a queue row

Each row has `queue_row`, `candidate_pair_id`, `entity_kind` (RESEARCHER or WORK), and the same
fields for the `left_` side and the `right_` side:

| Field | Meaning |
|---|---|
| `kind` | MENTION (an author position on one publication), SOURCE_AUTHOR_PROFILE (an ORCID or OpenAlex author record), SOURCE_RECORD (a publication record from Crossref or OpenAlex), or WORK (a publication). |
| `id`, `dataset`, `source_record_id` | Where the record comes from (DBLP, CROSSREF, OPENALEX, ORCID) and its key in that dataset, so you can look it up. |
| `name`, `name_variants` | Researchers: the name as written in the source, and other spellings an author profile lists. |
| `title`, `year`, `venue` | Works: the publication. Mentions: the publication the author appears on. |
| `coauthors_or_authors` | Mentions: the other authors of that publication. Works: all authors in order. |
| `affiliations` | Affiliations as written in the source (with years for author profiles). |
| `identifiers` | `orcid=`, `doi=`, `arxiv=`, `work_id=`, and similar, as the source states them. |
| `author_position` | Mentions: position of the author on the publication, for example `2 of 5`. |
| `record_found` | `no` when the source record could not be found in the inputs; label from the other fields, or UNSURE. |

A researcher pair compares two mentions (two author positions, usually on two different
publications), or a mention and an author profile. The question is whether the two refer to the
same person. A work pair compares a source record (Crossref or OpenAlex) with a work (usually a
DBLP record); the question is whether they are the same publication.

Spreadsheet safety: a cell that starts with `=`, `+`, `-`, `@`, or a tab has a leading `'` added,
so that a spreadsheet does not run it as a formula. Ignore that leading `'`.

## 4. Criteria

A similar name or title alone is never enough for SAME. Look for independent evidence.

### Researcher pairs

SAME when the evidence shows one person:
- Both sides carry the same ORCID iD; or
- The names are compatible (allowing initials, a different name order, diacritics, hyphens, and a
  middle name present on one side only) **and** at least one piece of context agrees: a shared
  coauthor, the same affiliation, or the same research area and venue family in plausible years.

DIFFERENT when the evidence shows two people:
- The names are incompatible: different family names (other than a known spelling variant),
  different full given names (for example `Wei` and `Wenjie`), or different DBLP homonym numbers
  (`Wei Zhang 0001` and `Wei Zhang 0002` are different people in DBLP); or
- Both sides carry ORCID iDs and they differ; or
- The names are compatible but the contexts clearly exclude one person (unrelated fields, no
  shared coauthors, and affiliations or years that do not fit one career).

UNSURE when the names are compatible and nothing else decides, for example a common name with no
shared coauthor, no affiliation, and venues that neither match nor conflict.

### Work pairs

SAME when both describe one publication:
- The titles match after ignoring case, punctuation, markup, and a subtitle present on one side,
  **and** the author lists are compatible (same people, allowing name variants and a missing or
  extra author), **and** the years differ by at most one; or
- Both carry the same DOI and nothing contradicts it.
- A preprint (for example arXiv or CoRR) and the published version of the same paper, with the same
  title and authors, count as SAME.

DIFFERENT when they are distinct publications:
- Different titles, or the same generic title (`Introduction`, `Preface`, `Editorial`) with
  different authors or venues; or
- A conference paper and a later extended journal version with a changed title, or a different
  author list, or more than a year apart; or
- An erratum, a review of a book, or front matter of proceedings compared with a paper.

UNSURE when you cannot tell, for example a generic title with no authors on one side.

If two identifiers on the sides disagree (two different DOIs) but everything else shows the same
paper, label what you believe and write the reason in `notes`.

## 5. Worked examples (invented data, not from the queue)

1. RESEARCHER. Left: `Wenjie Zhang`, coauthors `Rafael Moreno`, venue `Workshop on Data Systems`,
   2021. Right: `W. Zhang`, coauthors `Rafael Moreno; Ines Duarte`, same venue, 2024.
   Compatible names, shared coauthor, same venue: **SAME**.
2. RESEARCHER. Left: `Wei Zhang 0001`, Right: `Wei Zhang 0002`. DBLP marks them as different
   people: **DIFFERENT**.
3. RESEARCHER. Left: `Maria Garcia`, marine biology journal, 2005, coauthor `Jonas Berg`. Right:
   `Maria Garcia`, robotics symposium, 2019, coauthor `Kenji Sato`. Same common name, unrelated
   fields, no overlap: **DIFFERENT** if you are confident the fields exclude one person, otherwise
   **UNSURE**. A name match alone is never SAME.
4. RESEARCHER. Left: `J. Smith`, no coauthors, no affiliation, venue `Journal A`. Right:
   `John Smith`, venue `Journal B`. Nothing decides: **UNSURE**.
5. WORK. Left (Crossref): `Learning Sparse Graph Embeddings for Link Prediction`, 2024, authors
   `Astrid Lindqvist; Tomas Okafor`. Right (DBLP): `Learning sparse graph embeddings for link
   prediction.`, 2024, authors `Astrid Lindqvist; T. Okafor`, same DOI. **SAME**.
6. WORK. Left: `Introduction`, 2011, authors `A. Rossi`. Right: `Introduction`, 2015, authors
   `B. Chen; C. Duarte`. **DIFFERENT**.
7. WORK. Left: `Fast Joins`, 2019, conference. Right: `Fast Joins Revisited: An Extended Study`,
   2021, journal, one more author. Extended version with a changed title and two years apart:
   **DIFFERENT**.

## 6. What happens next

Session C splits your labelled pairs into a dev half and a test half by a stable hash of
`candidate_pair_id`. Thresholds may be tuned on the dev half only; the test half is used once for
the reported metrics (precision, recall, F1, confusion matrix, and coverage, per match path).
UNSURE rows are counted and excluded from those metrics. Because the queue over-samples pairs near
the decision thresholds, metrics are reported per stratum and with the recorded inclusion
probabilities.
