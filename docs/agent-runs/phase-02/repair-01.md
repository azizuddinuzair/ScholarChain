# Phase 2 repair 01

## Trigger
Attempt 1 (2026-11-12): build-engineer returned BLOCKED-ON human before writing any file.
Evidence (agent-report.md, attempt 1): `java -version` and `sbt --script-version` both
returned "command not found"; no JDK under /usr/lib/jvm, ~/.sdkman, or coursier; JAVA_HOME unset.
code-reviewer was not run; no review-report.md was written.

## Owner and classification
Owner: human. Classification: missing local toolchain prerequisite, not a defect in any agent artifact.
The work order's JDK gate behaved as designed.

## Manual action taken (2026-11-12, human, outside Claude Code)
- Installed Amazon Corretto 17 JDK in WSL2 (Ubuntu 26.04) from the apt.corretto.aws repo,
  package java-17-amazon-corretto-jdk.
- Installed the sbt launcher from the repo.scala-sbt.org apt repo, with the signing key
  dearmored into a signed-by keyring (/usr/share/keyrings/sbt-keyring.gpg) for Ubuntu 26.04 apt.
- Set JAVA_HOME=/usr/lib/jvm/java-17-amazon-corretto in ~/.bashrc.
- Enabled Docker Desktop WSL integration for this distro (Settings > Resources > WSL Integration).
- WSL failed to restart after `wsl --shutdown` (Wsl/Service/E_UNEXPECTED); recovered by rebooting.
  Verified afterwards that the uncommitted docs/agent-runs/phase-02/ files were intact (git status).

## Observed after install (new shell)
  java -version:        openjdk version "17.0.21" 2026-10-20 LTS, Corretto-17.0.21.0.11 (build 17.0.21+11-LTS)
  javac -version:       javac 17.0.21
  JAVA_HOME:            /usr/lib/jvm/java-17-amazon-corretto
  sbt --script-version: 2.0.12 (sbt 2 runner script; launches the sbt version pinned in project/build.properties)
  sbt -batch about (scratch dir /tmp/sbtcheck, sbt.version=1.12.14, deleted afterwards):
                        "This is sbt 1.12.14", launched on Amazon.com Inc. Java 17.0.21
  docker version:       Client 29.1.3 / Server Docker Desktop 4.55.0 (Engine 29.1.3), WSL 2 backend
  docker run --rm hello-world: succeeded

## Rerun instruction (pasted to a fresh orchestrator session ahead of prompt.md)
This is Phase 2 attempt 2. docs/agent-runs/phase-02/agent-report.md already holds attempt 1.
Do not overwrite it: append build-engineer's attempt 2 report below the existing content under a
new dated header "Attempt 2". Create review-report.md as usual. The work order below is unchanged.

## Disclosure
In attempt 1 the orchestrator converted the HTML escapes `-&gt;` and `&gt;` from the agent
notification back to `->` and `>` when writing agent-report.md. No other changes were made to the
report text.




## Rerun evidence
Attempt 2 (fresh session, prompt.md unchanged): build-engineer STATUS COMPLETE; java -version
17.0.21 (Corretto), sbt 1.12.15; sbt Test/compile [success]; sbt check exit 0; marker created
by markTestRun (agent-report.md, "Attempt 2"). code-reviewer: APPROVE (review-report.md, first
section).