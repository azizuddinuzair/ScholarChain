Step 1. Use the build-engineer agent to apply these Phase 2 repairs. Foreground; wait for the report. Edit only build-engineer-owned files (project/Versions.scala is still build-engineer's until Phase 2 ratification).

R3. Set scalaVersion in project/Versions.scala to the newest Scala 3.3.x LTS patch whose scala-library dependency is 2.13.17 or lower (the EMR emr-spark-8.1.0 cluster provides 2.13.17). Prove it with the resolved dependency tree for sparkAnalytics and hadoop, showing the scala-library version. Report which patch you chose and why.
Q1. Remove the silent exclusions of AWS SDK and LLM client libraries from the hadoop -> entityResolution edge. Instead, extend verifyHadoopClasspath (keep the name) so it also inspects the entityResolution Compile and Runtime classpaths and fails with an actionable message if software.amazon.awssdk, com.amazonaws, hadoop-aws, or any LLM client library appears. Message must state: LLM and AWS clients belong behind a port in entityResolution with implementations in a module hadoop does not depend on.
m1. Make the tests project's dependencies on application projects test-only (test->compile, or test->test where test helpers are needed).
m2. In docker/services/Dockerfile, application files are owned by root and read-only; only the runtime user executes them.
m3. .gitignore: add secrets/, *.tfvars (keep !*.tfvars.example), *.tfplan, tfplan.
m4. Scope the *.xml.gz ignore rule to the dataset download directories only, so committed samples under datasets/samples/ are not ignored.
m6. In your report, quote sbt output verbatim, including per-project test lines.

Inspect .gitignore with the Read tool. Run sbt check last, after your final edit, and show stat of .claude/.last-test-run before and after. Write agent-report.md (append under a dated header) whatever the status.

Step 2. After Step 1, use the code-reviewer agent, foreground, read-only, limited to the repair-02 changes: verify R3 (scala-library version from the reported dependency tree), Q1 (check would actually fail on an AWS or LLM library in entityResolution; no silent exclusion remains), m1-m4, and that sbt check output is verbatim. Return APPROVE or REQUEST_CHANGES. Append to review-report.md whatever the verdict.