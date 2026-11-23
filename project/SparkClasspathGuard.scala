import sbt._
import sbt.Keys._

// D25 (Phase 10 step 2): no AWS SDK client, hadoop-aws, or LLM client library (or their
// transitive dependencies) may reach the sparkAnalytics classpath. On EMR, Spark jobs reach S3
// through the cluster's file system (Hadoop FileSystem URIs), never through a bundled AWS SDK,
// and no Spark job calls an LLM. `verify` inspects the resolved sparkAnalytics Compile and
// Runtime classpaths (Runtime is what the packaged job jar bundles; Compile also covers the
// Provided Spark and Hadoop libraries) and fails the build if any forbidden library appears.
// The forbidden organizations and name fragments are the same as for verifyHadoopClasspath
// (HadoopClasspathGuard), so both guards share one definition and one heuristic limit: libraries
// are matched by organization and name, and unmanaged jars by file-name fragment.
object SparkClasspathGuard {

  // Each classpath is labelled "<project>/<Config>", for example "sparkAnalytics/Runtime".
  def verify(log: Logger, classpaths: Seq[(String, Classpath)]): Unit = {
    val found = classpaths.map { case (label, cp) =>
      val v = HadoopClasspathGuard.violations(cp)
      log.info(
        s"verifySparkClasspath: $label classpath has ${cp.size} entries, ${v.size} forbidden"
      )
      label -> v
    }
    val bad = found.filter(_._2.nonEmpty)
    if (bad.nonEmpty) {
      val detail = bad
        .map { case (label, v) => s"  $label:\n" + v.map("    - " + _).mkString("\n") }
        .mkString("\n")
      throw new MessageOnlyException(
        "verifySparkClasspath FAILED: AWS SDK (software.amazon.awssdk, com.amazonaws), " +
          "hadoop-aws, or LLM client libraries are on a sparkAnalytics classpath (D25).\n" +
          detail + "\n" +
          "Spark jobs read and write through Hadoop FileSystem / Spark URIs (s3://, hdfs://, " +
          "file://) and never bundle an AWS SDK or LLM client. Remove the library from " +
          "sparkAnalytics (owner of coordinates: build-engineer, project/Dependencies.scala) or " +
          "core (owner: domain-engineer). Inspect with: sbt sparkAnalytics/dependencyTree"
      )
    }
    log.info("verifySparkClasspath: OK (no AWS SDK, hadoop-aws, or LLM client libraries)")
  }
}
