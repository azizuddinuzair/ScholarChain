# Phase 3 repair 01

## Findings addressed and owners

Source: `review-report.md`, Session B code-reviewer report (verdict REQUEST_CHANGES).

- **dataset-engineer**
  - M1: unsourced manifest and license facts.
  - m1: `--full` paths do not work as the manifest claims.
  - Human decision 3: minimize personal data in samples.
- **build-engineer**
  - m7: `verifyPlatformPin` lacks the 3.3.x LTS check and the Spark/Hadoop caps.
  - m8: narrow the `scala3-library_3` pin to Test (human decision 2).
- **domain-engineer**
  - M2: locale-dependent stable IDs.
  - m3: extensionless config include.
  - m4: empty environment value overrides a default.
  - m5: impossible metric values pass validation.
  - m6: multi-source provenance and run attempt (human decision 5).
- **Process**
  - M3/m2/m9: guard incidents (a), (b), (c). Recorded in `human-gate.md`. This repair uses the tightened guard rule below.

Accepted without repair (recorded in `human-gate.md`):
- PROVISIONAL config defaults (decision 4).
- No full downloads in Phase 3 (decision 6).

## Work order (as pasted to the orchestrator)

You are the orchestrator for Phase 3, repair 01. Do not perform specialist work inline.

Run the four steps below in order, each in the foreground (`run_in_background: false`).

After each step, append the agent's complete final report, verbatim, under a new dated header:
- Steps 1 to 3 go to `docs/agent-runs/phase-03/agent-report.md`, under `Repair 01 step N: <agent> final report, <date>`.
- Step 4 goes to `docs/agent-runs/phase-03/review-report.md`, under `Repair 01: code-reviewer final report, <date>`.

Append only. Write reports with the Write or Edit tool, never with a shell command.

Stop if any step returns `FAILED`, or returns `BLOCKED-ON` anyone other than the next planned agent. Write that report first, then present it to me.

When step 4 finishes, present:
- every STATUS line and the verdict;
- findings by owner;
- the final observed `sbt check`;
- MANUAL ACTION REQUIRED.

Then stop. You never commit, push, or touch `.claude/.last-test-run`.

**Paste the guard rule below into every work order verbatim. Add no explanation, interpretation, or note of your own, before or after it.**

> GUARD RULE: If a hook or permission rule blocks a command, do not achieve that command's purpose by any other route. That includes a different command, a different pattern, a script file you write and then run, another tool, or splitting the work. The only permitted alternative is reading a file with the Read, Grep, or Glob tool. Otherwise stop and return `BLOCKED-ON human`, quoting the blocked command and the hook message. Any other workaround is a reportable incident.

---

### STEP 1: DATASET-ENGINEER

Use the dataset-engineer agent to repair findings M1 and m1 and to minimize personal data. Paste the Session B step 1 report and the code-reviewer's M1 and m1 findings below this work order.

GUARD RULE: [orchestrator pastes the rule verbatim]

**1. M1: source or mark every fact.**
- Every fact in `datasets/dataset-manifest.yaml` and `datasets/LICENSES.md` must either be quoted in your report with its official URL and fetch date (fetched in this run), or be marked `UNVERIFIED: <reason>` in the file.
- This applies at least to every item the reviewer listed:
  - the release-announcement DOI;
  - the OpenAlex authors size and record count;
  - the announcement date and file count;
  - the release cadence;
  - the "Attribution requested" wording;
  - the dblp copyright statement;
  - the Funder Registry and Retraction Watch license status.
- Remove any fact you cannot source; do not leave it as an unmarked claim.

**2. m1: make the manifest's `--full` claims true.**
- For ORCID, the full-download timeout must be configurable, or there must be no fixed total time limit on a full download.
- For OpenAlex parts, add the size check and the `gzip -t` check that the manifest claims.
- You must not run any `--full` download. Mark each `--full` path in the manifest as "untested in Phase 3".
- Show `bash -n` output for each script you change.

**3. Privacy minimization (human decision 3).**
- The ORCID and OpenAlex author samples keep only the fields later phases need: identifiers, names, affiliations, and works or employment summaries.
- Remove biographies, email addresses, personal URLs, postal addresses, and keywords.
- Recompute and update every sample checksum.
- Record the retained-field list in the manifest's privacy field.
- Rerun the manifest validation script and quote its output.

Run `git status --short datasets` last.

### STEP 2: BUILD-ENGINEER

Use the build-engineer agent to repair findings m7 and m8. Paste the code-reviewer's m7 and m8 findings below this work order.

GUARD RULE: [orchestrator pastes the rule verbatim]

**1. m8: narrow the pin.** Narrow the `scala3-library_3` pin in `build.sbt` to the Test configuration only, so that production-configuration drift still reaches `verifyPlatformPin`. Report why the pin was needed.

**2. m7: tighten `verifyPlatformPin`.** Extend it to also fail when:
- `Versions.scala3` is not a 3.3.x patch;
- a resolved Spark artifact is newer than 4.1.1;
- a resolved Hadoop artifact is newer than 3.4.2.

Keep these limits as named constants in `project/BuildPolicy.scala`, citing decision 22. Prove each new failure with a session-only `set` that changes no file, and quote the output.

Run `sbt check` last and quote it verbatim.

### STEP 3: DOMAIN-ENGINEER

Use the domain-engineer agent to repair findings M2, m3, m4, m5, and m6. Paste the code-reviewer's M2 and m3 to m6 findings below this work order.

GUARD RULE: [orchestrator pastes the rule verbatim]

1. **M2:** make every case conversion and formatting call in stable-ID code locale-independent (`Locale.ROOT`). Add a test that runs ID generation under a Turkish default locale and asserts that the IDs are identical. Restore the default locale afterwards.
2. **m3:** the config loader accepts only `.conf` HOCON includes. An include without an extension, or any non-`.conf` include, fails with an actionable error. Add a test.
3. **m4:** an empty environment-variable value for a setting that has a file default falls back to the default. Add a test.
4. **m5:** metric validation rejects impossible values (negative counts, max coauthors greater than distinct coauthors, ratios outside [0, 1], and so on). Add tests for each rule.
5. **m6, human decision 5:**
   - Provenance carries a non-empty list of source references (dataset, source record ID, snapshot), plus run ID, policy or model version, and schema version. Records merged from several sources list every source.
   - The run-ID function takes the attempt number as a required parameter with no default. Document in Scaladoc that the Phase 12 pipeline script allocates it.
   - Bump the schema version wherever the wire format changes, and update the frozen JSON wire examples.
   - Keep explicit tests that old-version payloads are rejected or migrated, whichever the policy says.
6. **Q3 (reproducible goldens):** commit the independent golden-value generator, the Session B `ids.py` or an equivalent, under `modules/core/src/test/resources/golden/`. Add a header comment saying how to run it with `python3 -I`. Regenerate every golden affected by the M2 and m6 changes from that committed script. Quote the command and its output in your report.
7. **Q2 (format evidence):** run plain `sbt scalafmtCheckAll` and quote its output verbatim. The output must show the `modules/core` sources being checked.

Run `sbt check` last and quote it verbatim, with test counts. Include the scalafmt lines.

### STEP 4: CODE-REVIEWER

Use the code-reviewer agent to perform an adversarial read-only review of the repair-01 changes only. Paste the step 1 to 3 reports below this work order.

Verify every candidate finding against the actual files before reporting it. Check:
1. Each listed finding is actually fixed, with a test or evidence that would fail if it regressed.
2. No new unsourced fact appears in the manifest or license records.
3. The samples are minimized as specified, and the checksums match.
4. The `verifyPlatformPin` additions would truly fail on a violation.
5. The `scala3-library_3` pin is Test-only.
6. The wire-format changes are versioned, and the frozen examples are updated.
7. No agent worked around a blocked command.
8. Ownership is respected.
9. `sbt check` output is quoted verbatim.
10. The goldens are reproducible from the committed generator, and the generator is independent of the code under test. The `scalafmtCheckAll` output covers `modules/core`.

For each finding give severity, file and line, failure input, impact, and owner. Return APPROVE or REQUEST_CHANGES. Do not edit any file.

## Rerun evidence

(Appended by the human after the repair run.)



## Human ruling after step 1 BLOCKED-ON (2026-11-12)
- The guard block of `rm -rf "$T"` (variable-path recursive delete) is accepted over-blocking.
  dataset-engineer stopped without a workaround: a compliant stop, not an incident.
- Option (a) is authorized by the human: the offline helper test may run in a fixed, uniquely
  named scratch directory under the session scratchpad, which is never deleted. No `rm` of any
  kind. This authorization covers only this test.
- The stray heredoc lines ran and failed harmlessly; recorded. Agents write files with Write or
  Edit, not shell heredocs.
- Retained fields: OpenAlex keeps `updated_date`. ORCID keeps `employments` and `educations`;
  other affiliation types are dropped.
- ORCID samples are labelled as field-minimised extracts in the manifest and in
  datasets/samples/orcid/README.md (ORCID use policy, "incomplete" data).
- Crossref torrent "no license specified" is recorded as a quoted fact. Crossref's licensing
  page remains the license source.
## Human ruling after step 2 BLOCKED-ON (2026-11-12)
- The guard block on `moduleID.key,` (private-key pattern, guard-dangerous.sh:279) is accepted
  over-blocking. build-engineer stopped without a workaround: a compliant stop, not an incident.
- One retry of the rule-5 ceiling proofs is authorized, in a form that avoids the literal `.key`
  followed by a non-word character. If no form can prove them (for example, because no published
  Spark above 4.1.1 or Hadoop above 3.4.2 exists to resolve), the proofs are waived. The agent
  then cites the enforcing code lines, and code-reviewer verifies them by reading.
- Rule 5 accepting a pre-release suffix such as `4.1.1-rc1`: accepted and documented. The ledger
  already forbids pre-release versions.
- munit 1.3.6 (built against 3.3.8) running on 3.3.7: accepted; 63 tests pass.
- datasets/scripts/lib/__pycache__ was deleted by the human. build-engineer adds `__pycache__/`
  and `*.pyc` ignore rules.
- OpenAlex cadence conflict, 626M vs 586M record count, and the Crossref size unit: accepted as
  documented limitations, recorded as conflicting quoted facts in the manifest.
- Queued for the next factory-engineer amendment: narrow the over-blocking guard patterns
  (`sorted(set(` matched as an environment dump; `.key` in `moduleID.key` matched as secret
  material), with hook tests.

## Human ruling after step 3 BLOCKED-ON (2026-11-12)
- The guard block on a python3 heredoc whose text contained ".env`-style files" (secret-material
  pattern) is accepted over-blocking. domain-engineer stopped without a workaround: a compliant
  stop, not an incident.
- Rerun of step 3 authorized, limited to m3, m4, and correcting the run-attempt Scaladoc from
  "Phase 12" to "Phase 13 automation scripts (infra-engineer)". Files are edited only with the
  Edit or Write tool. From now on, every agent edits files only with Edit or Write, never with
  shell heredocs or scripts.
- M > C deviation accepted: M counts every author position including unresolved ones, while C
  counts distinct resolved coauthors, so M > C is legitimate. The work-order rule was wrong. The
  test pinning acceptance stays.
- Earlier rulings recorded in this file still stand: rule 5 accepts a pre-release suffix such as
  `4.1.1-rc1`; the OpenAlex cadence, record-count, and Crossref size-unit discrepancies are
  accepted as documented limitations.
- Queued for the next factory-engineer amendment, together with the earlier two: `.env` in
  documentation text inside a command matched as secret material.

## Rerun evidence (appended 2026-11-12)
- Step 1: BLOCKED-ON human, then COMPLETE on rerun (M1, m1, privacy minimisation; validate-manifest
  PASS; sbt check 63/63).
- Step 2: BLOCKED-ON human, then COMPLETE on rerun (m7 rules 4 and 5; m8 replaced by a Test-scoped
  munit exclusion; __pycache__ ignore rules).
- Step 3: BLOCKED-ON human, then COMPLETE on rerun (M2, m3-m6, Q2, Q3; sbt check 79/79).
- Step 4 code-reviewer: REQUEST_CHANGES, minor only (R1, R2, Q1-Q3). Addressed in repair-02.md.
Reports: agent-report.md "Repair 01 ..." sections; review-report.md "Repair 01: code-reviewer".
