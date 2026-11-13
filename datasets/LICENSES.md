# ScholarChain dataset license records

Owner: dataset-engineer. All terms below were re-fetched from the official sources on 2026-11-13 between 03:03Z and 03:05Z (UTC), in the Phase 3 repair 01 step 1 rerun. In Phase 3 repair 02 step 1, the DBLP README.txt, the ORCID Public Data File Use Policy, the figshare article metadata, and the two Crossref pages were fetched again on 2026-11-13 between 04:16Z and 04:17Z (UTC), and every quotation from them below was checked against that fetched text; those quotations carry the repair 02 fetch time beside them. The authoritative per-field record is `datasets/dataset-manifest.yaml`. These records summarize the terms and are not legal advice. Anything that could not be verified is marked `UNVERIFIED:`.

## DBLP

- **License:** CC0 1.0 Universal. ODC-BY 1.0 also applies as a secondary license.
- **Source:** `https://dblp.org/xml/README.txt` ("dblp - Legal Information", "Version of November 22nd, 2019"). It says the metadata "is released under the CC0 1.0 Public Domain Dedication license" and that "all metadata is also released under Open Data Commons ODC-BY 1.0 license as a secondary license" (README.txt fetched 2026-11-13T04:17Z UTC). The DROPS artifact pages for release 2026-11-01 (`https://drops.dagstuhl.de/entities/artifact/10.4230/dblp.xml.2026-11-01`) and DTD 2023-06-28 (`https://drops.dagstuhl.de/entities/artifact/10.4230/dblp.xml.dtd.2023-06-28`) both state "Creative Commons Zero v1.0 Universal".
- **Attribution:** README.txt: "you are free to copy, distribute, use, modify, transform, build upon, and produce derived works from our data, even for commercial purposes, all without asking permission. Of course, we are always happy if you provide a link to us as the source of the data." (fetched 2026-11-13T04:17Z UTC)
- **Committed samples:** `datasets/samples/dblp/*` (records copied verbatim, and the DTD).

## OpenAlex

- **License:** CC0 1.0 Universal.
- **Source:** `https://openalex.s3.amazonaws.com/LICENSE.txt` (the snapshot bucket root) contains the "Creative Commons Legal Code / CC0 1.0 Universal" text.
- **UNVERIFIED:** no separate data-license statement for the REST API was fetched. API records are treated as the same CC0 data.
- **Committed samples:** `datasets/samples/openalex/*`. `abstract_inverted_index` is removed from works as a precaution. The author sample is a field-minimised extract (privacy, Phase 3 human decision 3); the retained fields are listed in the manifest.

## ORCID

- **License:** CC0 1.0 Universal, with community norms.
- **Sources:** `https://info.orcid.org/public-data-file-use-policy/`: "The Public Data File is available under a Creative Commons CC0 1.0 Universal public domain dedication." (fetched 2026-11-13T04:16Z UTC). The figshare article metadata (`https://api.figshare.com/v2/articles/34697766`, fetched 2026-11-13T04:16Z UTC) states license "CC0".
- **Conditions (policy, `https://info.orcid.org/public-data-file-use-policy/`, fetched 2026-11-13T04:16Z UTC):** "ORCID can only waive rights that it owns; therefore, (i) the waiver does not apply to resources that are listed by links in an ORCID record, for example, journal articles, and (ii) the underlying data elements remain subject to any rights of the individuals featured, including rights of privacy and publicity." Also: "the CC0 waiver does not apply to use of the ORCID, Inc. name, the ORCID® service mark, and other ORCID marks and logos."
- **Requested norms (policy, same URL, fetched 2026-11-13T04:16Z UTC):**
  - "give attribution to ORCID as the source of the Public Data File and link back to this page".
  - "Do not modify any data so as to make it false, incomplete, defamatory, or misleading."
  - "do not use email to send junk mail, chain mail, spam, pyramid schemes, or other unsolicited bulk mail".
- **Committed samples:** `datasets/samples/orcid/*.xml` are **field-minimised extracts, not complete ORCID records** (privacy, Phase 3 human decision 3 and the repair 01 ruling). They are labelled as such in `datasets/samples/orcid/README.md` and the manifest, so the deliberate removal is not presented as complete data. Summaries containing a public email address were excluded before minimisation. The locked-record error document is kept unchanged.
- **Attribution:** ORCID Public Data File 2026, https://doi.org/10.23640/07243.34697766.v1, used under CC0. See https://info.orcid.org/public-data-file-use-policy/.

## Crossref

- **License (Crossref licence table):** "Bibliographic metadata, including references": "Facts, not subject to copyright". "Crossref-generated data": "CC0". "Open Funder Registry, Retraction Watch database": "CC0". "Abstracts": "Copyright held by publisher or author".
- **Source:** `https://www.crossref.org/documentation/retrieve-metadata/` (fetched 2026-11-13T04:17Z UTC; the licence table above is from the same page and fetch), Licensing section: "Almost all of the metadata we hold is reusable without restriction, with the exception of abstracts which are subject to publisher or author copyright. The majority of metadata is considered to be ‘facts’ which are not copyrightable and are thus in the public domain (CC0)."
- **Torrent listing:** the Academic Torrents page that `https://doi.org/10.13003/nggf-vt1j` resolves to (`https://academictorrents.com/details/b5ee0e102689b3e67023dd024694c0f5f124646f`) gives the license as "https://academictorrents.com/nolicensespecified" (no license specified). The Crossref Licensing section above remains the license source.
- **Committed samples:** `datasets/samples/crossref/works-linked-dblp.jsonl`. The `abstract` field is removed from every record.
- **API etiquette:** use the polite pool via the `mailto` parameter, read from the `CROSSREF_MAILTO` environment variable. The access-and-authentication page lists: Public pool rate limit 5, concurrency 1; Polite pool 10 and 3; and "we strongly recommend providing a mailto parameter in all requests".
