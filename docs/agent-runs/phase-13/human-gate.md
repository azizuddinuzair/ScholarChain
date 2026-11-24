# Phase 13 human gate: Create reproducible build, deployment and experiment automation (run together with Phase 12)

Date: 2026-11-23. Human architect and ratifier: Uzair Azizuddin.
Mode: LIGHTWEIGHT. Owning agents: build-engineer (step 3: container images, ignore rules, sbt dockerLocal),
infra-engineer (step 4: scripts; repair 01 step A: cleanup ordering, evidence handling, load-graph.sh). Reviewer:
code-reviewer (resume step 5 REQUEST_CHANGES with majors M1-M4; repair 01 step B APPROVE). Constitutional files changed:
none. Status: ACCEPTED. Work order, resume and repair records: docs/agent-runs/phase-12/ (prompt.md is copied here).

## 1. Starting state
Same session as Phase 12; Phase 12 accepted commit in docs/agent-runs/phase-12/commit.txt.

## 2. What was reviewed
The step 3, step 4 and repair step A reports, the step 5 and repair step B reviews, and the dry-run replays
(docs/agent-runs/phase-13/dryrun-human.log, run with a non-existent AWS profile so no AWS call was possible).

## 3. Human rulings
- 2026-11-23 16:49: build-engineer's edits to build.sbt and project/DockerLocal.scala accepted (its own territory,
  outside the step's listed scope; they fix sbt dockerLocal for the new images).
- repair-01.md R1-R5 and R8 (see the Phase 12 gate).

## 4. Manual changes (disclosure)
- chmod +x on scripts/*.sh before the commit. No human edits to agent-owned file contents.

## 5. Process incidents
- I13. During step 3 the orchestrator's own stop was let through with the stop-hook warning while the subagent was
  still running (decision 24, known limitation Q1); the subagent's sbt check then passed after its last edit.
- I14. Step 3's first sbt check failed one test (QueryApiSuite returned 504 instead of 200 while swap was heavily used);
  the rerun passed. Carried to Phase 11 as a suspected timing flake under memory pressure.
- The host crash and rerun of repair step A are recorded in the Phase 12 gate (I11).

## 6. Run results
- Three images build locally (scholarchain-query-api, -evidence-graph-api, -job-worker; 699 MB each).
- bash scripts/check.sh PASS after the last edit (sbt check 1,708 tests, 0 failed; hook tests 392/392).
- Dry-run and help replays: docs/agent-runs/phase-13/dryrun-human.log.

## 7. Decisions taken at the gate
- Accept Phase 13 at the commit in commit.txt.
- Pipeline inputs: the DBLP slice files for 10,000 and 50,000 works do not exist; dataset-engineer produces them as
  Phase 14 step 0 before the EMR runs.

## 8. Known limitations
- r1: cleanup does not name which record folder is missing. r2: cleanup trusts evidence manifests that are not yet
  committed (commit evidence/<stamp>/ before cleanup). r3: an archive run that fails halfway blocks cleanup until fixed
  by hand. Carried minors from the first review that were not one-line changes.
- The QueryApiSuite timing flake (I14).

## Ratification statement
I, Uzair Azizuddin, reviewed the step 3, step 4 and repair reports, the reviews and the dry-run replays. I accept the
Phase 13 automation and container images at the commit recorded below, with the rulings, incidents and limitations
recorded in this file.

## Accepted commit
c3e3610ed3d5468476980c5a44d83b8aaa170899 (also in commit.txt).
