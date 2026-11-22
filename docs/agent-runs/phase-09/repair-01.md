# Phase 9 repair 01

Date: 2026-11-21. Human architect: Uzair Azizuddin.
Trigger: step 6 code-reviewer REQUEST_CHANGES (major M1, M2, M3; minor m1-m5).
Owner of all items: rag-engineer, one fresh context, one sbt check at the end. Then code-reviewer re-reviews
the repair only (one round, read-only). Step 7 stays blocked until that re-review and the human's approval.
Report rule: full repository-relative paths in FILES lists; target/ outputs in BUILD OUTPUTS.

## Blockers (repair these only)
- H1 (M1) Ambiguous identities. Candidates of an AMBIGUOUS name are never presented to synthesis as resolvable
  identities; they appear in the answer only through the deterministic candidates list. The verifier marks
  UNSUPPORTED any claim that asserts, implies or selects an identity for an AMBIGUOUS or NOT_FOUND name, or that
  cites an IDENTITY_RESOLUTION record whose status is not RESOLVED as support for an identity.
- H2 (M2) Subject binding. Every assertion carries the subject entity ID (researcher, pair, community, path) and
  must equal the entity of the cited evidence record. Each researcher named in the claim text must map, through
  the bundle's resolved display names, to the subject of an assertion in that claim. Claim types bind evidence
  types: a direct-collaboration claim must cite a COAUTHOR_EDGE with both endpoints; a path presented as direct
  coauthorship, or a value taken from another researcher's record, is CONFLICTING.
- H3 (M3) Numbers in words. Spelled numbers (zero to ninety-nine, hundred, thousand, dozen), ordinals (first to
  tenth, and "top N") and ranking phrases are numeric tokens: each must be covered by an assertion (ranks by an
  assertion citing the ordering evidence), otherwise UNSUPPORTED. The synthesis prompt asks for digits (new
  prompt version), but the verifier must not rely on the prompt.
- H4 (m1) The off-path hop test must fail if the off-path check is removed (assert the specific finding code).
Each of H1-H3 adds the reviewer's failing example as a test that fails without the fix (check by reasoning in
the report which assertion would break), plus one variant.

## Report-only diagnostic (no code change unless it is a one-line config fix, which needs my approval first)
- D1 Topic recall@5 = 0. Report the input_type used for the Phase 8 documents and for query embeddings, and
  rerun the 2 topic questions' semantic retrieval with the alternative query input_type, within at most 5,000
  Voyage tokens (inside the 50,000 phase cap). Report recall@5 and MRR for both.

## Human decisions on the other checkpoint items
- Requests with a bad shape (blank or over 2,000 characters) keep abstaining with an audit record; Phase 10
  rejects them as 4xx before the workflow.
- The old audit constructor cleanup is skipped and carried as a minor.

## Carried minors (known limitations, not repaired)
- m2 prompt text not bound to its version number by a hash.
- m3 pre-call token estimate undercounts; at most one call can overrun a cap.
- m4 a billed reply that fails to parse is ledgered at $0 (same pattern as Phase 8 m3).
- m5 a DBLP-homonym name with more than 100 researchers can return NOT_FOUND (fails safe).
- Community member lists truncated in one evidence field (3 of 36 graph checks differ only by truncation).
