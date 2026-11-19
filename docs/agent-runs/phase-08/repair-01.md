# Phase 8 repair 01

Human architect: Uzair Azizuddin. Date: 2026-11-18.
Source: step 1 report (domain-engineer, BLOCKED-ON human at the contract check). Lightweight mode.

## Human rulings

H1. Paper documents: option (a). paper-abstract-v1 holds one document per all-years work fact: 111,765
documents. The 11,695 works with no author team (Validators.workFact requires at least one author, so they have
no fact row in any window) are not embedded. Reason: they play no part in the coauthorship graph, and their summary
would be a title only. Recorded as a known limitation. The corpus under the selection becomes 321,813 documents
(researcher 163,717; community 38,304; paper 111,765; path 20; institution 7; topic 0).

H2. Fact files may copy fields from other tables of the SAME accepted graph run
(sc:run:e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11), joined by Spark stable IDs, under
these rules:
- The joins happen only in the step 2 Spark fact-files stage (spark-engineer). The rag templates read fact files
  only and never join other tables.
- Each source table's file sizes and SHA-256 are verified against load-manifests/s3.json before it is read. No table
  from any other run is read.
- Allowed copies:
  - researcher profiles: mergeStatus, identityStatus, mergeClusterSize and identityConfidence from the researcher
    node table (needed for the Phase 6 identity-uncertainty rule);
  - paper summaries: author display names in author-position order, through the AUTHORED edges and the researcher
    node table, capped at the first 25 names plus the total author count; venue display name from the venue node
    table;
  - path summaries: per-hop data (endpoints, joint publication count, years, representative works) from the
    path-evidence table;
  - community profiles: venue display names from the venue node table where the community fact carries venue IDs.
- Every copied field keeps its source table and schema version in the fact-file manifest.
- domain-engineer extends fact-file-v1 (not yet released) with these fields and their sources.

## Repair steps

Rerun step 1 in a fresh context with H1 and H2, then run steps 2 to 5 as the work order says, pasting the work
order, this file and the listed prior reports into every later step prompt. STOP after step 5 as before: no step 6
and no Voyage API call until the human approves the dry-run estimate with a token cap.

The orchestrator appends the new step reports to agent-report.md under "Repair 01".

## Addendum — human decisions before step 6 (2026-11-18)
- Corpus total correction (reviewer m5): 163,717 + 38,304 + 111,765 + 20 + 7 = 313,813, not 321,813. The per-index counts were correct.
- Token cap approved: 140,000,000. This is above the ~125M dense-tokenization worst case, below the 150M config cap, and inside the 200M free tier.
- RAG bucket: scholarchain-rag-uzair-2026, used on every --run including resumes (m1). Phase 12 Terraform must create this exact name.
- Voyage usage tier 1 confirmed: payment method on file (Q1). The model echo was checked as "voyage-4" (Q2).
