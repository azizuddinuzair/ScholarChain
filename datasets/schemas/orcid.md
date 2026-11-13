# ORCID Public Data File schema note

Owner: dataset-engineer. Source: ORCID Public Data File 2026 (`ORCID_2026_10_summaries.tar.gz`, figshare article 34697766, DOI 10.23640/07243.34697766.v1). Schema version: UNVERIFIED. The XSD lives in the ORCID GitHub repository, which was not fetched in this run. Samples: `datasets/samples/orcid/<iD>.xml`, one record summary per file, as field-minimised extracts, not complete records (privacy, Phase 3 human decision 3; see `datasets/samples/orcid/README.md`). Error documents are kept byte-for-byte.

## Layout

- Summaries archive members are named `ORCID_2026_10_summaries/<last 3 characters of iD>/<iD>.xml`. The figshare description says `summaries/...`, but the observed member names differ.
- The 11 activities archives (`ORCID_2026_10_activities_<checksum digit>.tar.gz`) are laid out as `<checksum>/<3 digits>/<iD>/<activity type>/<iD>_<activity type>_<putcode>.xml`. They are not sampled.
- A locked record is stored as an `error:error` document (`error:response-code` 409), not as a `record:record`. See sample `0000-0001-5029-1000.xml`.

## Fields used (namespaces under `http://www.orcid.org/ns/`)

| Field | XML location |
|---|---|
| ORCID iD | `record:record/@path`, `common:orcid-identifier/common:path` |
| given names, family name | `person:person/person:name/personal-details:given-names`, `personal-details:family-name` |
| other names | `other-name:other-names` |
| external identifiers | `external-identifier:external-identifiers/.../common:external-id-type`, `common:external-id-value` |
| employments, educations | `activities:activities-summary/activities:employments`, `activities:educations` (organization names and dates when public) |
| work summaries | `activities:works/.../work:work-summary` with `common:external-ids` (type `doi` and others) |


Upstream summaries may also hold email, researcher-url, address, keyword, biography, history, preferences, and other activity sections. The committed samples remove all of them (only employments and educations are kept among affiliation types). The sample also excludes summaries with a public `email:email`. Emails are never a linkage key.

## Linkage keys

| Linkage key | Derivation |
|---|---|
| `orcid` | iD of four groups of four characters, the last of which may be X (`0000-0001-5001-3000`); joins DBLP `author/@orcid` and OpenAlex `author.orcid` after stripping `https://orcid.org/` |
| `doi` | work-summary external ids of type `doi`, lower-cased |
| `given_names`, `family_name`, `other_names` | name evidence only, never identity on its own |
| affiliation organization names | compatibility evidence |
