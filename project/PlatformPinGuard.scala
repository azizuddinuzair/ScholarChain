import sbt._
import sbt.Keys._

// Target platform pin (docs/agents.md section 5, decision 22; closes Phase 3 Session A finding
// m2). `verify` inspects resolved classpaths and fails the build with an actionable message if:
//   1. a resolved scala-library on a cluster-facing classpath (hadoop Runtime, sparkAnalytics
//      Compile, sparkAnalytics Runtime) is newer than BuildPolicy.clusterScalaLibraryCeiling;
//   2. a resolved scala3-library_3 on any checked classpath differs from Versions.scala3;
//   3. a resolved Spark artifact (organization org.apache.spark) is not
//      BuildPolicy.sparkMajorMinor.x, or a resolved Hadoop artifact (organization
//      org.apache.hadoop, exact) is not BuildPolicy.hadoopMajorMinor.x;
//   4. Versions.scala3 is not a plain BuildPolicy.scala3LtsMajorMinor.PATCH release
//      (Phase 3 repair 01, m7);
//   5. a resolved Spark artifact is newer than BuildPolicy.sparkVersionCeiling, or a resolved
//      Hadoop artifact is newer than BuildPolicy.hadoopVersionCeiling (Phase 3 repair 01, m7).
//      Comparison uses numeric components only, so a suffixed revision such as 4.1.1-rc1
//      compares equal to 4.1.1.
// The check is deterministic: it reads only resolved module IDs, never the network or time.
object PlatformPinGuard {

  final case class Resolved(label: String, organization: String, name: String, revision: String)

  // Leading numeric components of a revision: "2.13.17" -> List(2, 13, 17); "4.1.1-rc1" ->
  // List(4, 1, 1). Components after the first non-numeric one are ignored.
  def numericParts(revision: String): List[Int] =
    revision
      .split("[.-]")
      .toList
      .takeWhile(_.nonEmpty)
      .map(_.takeWhile(_.isDigit))
      .takeWhile(_.nonEmpty)
      .map(_.toInt)

  // Positive when a is newer than b. Missing components count as 0.
  def compareRevisions(a: String, b: String): Int = {
    val (x, y) = (numericParts(a), numericParts(b))
    val n = math.max(x.size, y.size)
    x.padTo(n, 0)
      .zip(y.padTo(n, 0))
      .collectFirst { case (p, q) if p != q => p.compare(q) }
      .getOrElse(0)
  }

  def hasMajorMinor(revision: String, majorMinor: String): Boolean =
    numericParts(revision).take(2) == numericParts(majorMinor).take(2) &&
      numericParts(revision).size >= 2

  // True only for a plain MAJOR.MINOR.PATCH revision whose major.minor is `majorMinor`.
  def isPlainPatchOf(revision: String, majorMinor: String): Boolean =
    revision.matches("""\d+\.\d+\.\d+""") && hasMajorMinor(revision, majorMinor)

  def resolved(label: String, classpath: Classpath): Seq[Resolved] =
    classpath.flatMap(_.get(moduleID.key)).map { m =>
      Resolved(label, m.organization, m.name, m.revision)
    }

  private def show(r: Resolved): String =
    s"${r.label}: ${r.organization}:${r.name}:${r.revision}"

  // clusterFacing: classpaths whose scala-library must not exceed the cluster ceiling.
  // all: every checked classpath (scala3-library_3, Spark, and Hadoop rules).
  def violations(
      clusterFacing: Seq[(String, Classpath)],
      all: Seq[(String, Classpath)],
      expectedScala3: String,
      scalaLibraryCeiling: String,
      sparkMajorMinor: String,
      hadoopMajorMinor: String,
      scala3LtsMajorMinor: String,
      sparkCeiling: String,
      hadoopCeiling: String
  ): Seq[String] = {
    val facing = clusterFacing.flatMap { case (l, cp) => resolved(l, cp) }
    val everything = all.flatMap { case (l, cp) => resolved(l, cp) }

    val scala3Lts =
      if (isPlainPatchOf(expectedScala3, scala3LtsMajorMinor)) Nil
      else Seq(s"Versions.scala3 ($expectedScala3) is not a Scala $scala3LtsMajorMinor.x LTS patch")

    val scalaLibrary = facing
      .filter(r => r.organization == "org.scala-lang" && r.name == "scala-library")
      .filter(r => compareRevisions(r.revision, scalaLibraryCeiling) > 0)
      .map(r => s"scala-library newer than the cluster ceiling $scalaLibraryCeiling: ${show(r)}")

    val scala3Library = everything
      .filter(r => r.organization == "org.scala-lang" && r.name == "scala3-library_3")
      .filter(_.revision != expectedScala3)
      .map(r => s"scala3-library_3 differs from Versions.scala3 ($expectedScala3): ${show(r)}")

    val spark = everything
      .filter(_.organization == "org.apache.spark")
      .filterNot(r => hasMajorMinor(r.revision, sparkMajorMinor))
      .map(r => s"Spark artifact is not $sparkMajorMinor.x: ${show(r)}")

    val hadoop = everything
      .filter(_.organization == "org.apache.hadoop")
      .filterNot(r => hasMajorMinor(r.revision, hadoopMajorMinor))
      .map(r => s"Hadoop artifact is not $hadoopMajorMinor.x: ${show(r)}")

    val sparkAboveCeiling = everything
      .filter(_.organization == "org.apache.spark")
      .filter(r => compareRevisions(r.revision, sparkCeiling) > 0)
      .map(r => s"Spark artifact newer than the release ceiling $sparkCeiling: ${show(r)}")

    val hadoopAboveCeiling = everything
      .filter(_.organization == "org.apache.hadoop")
      .filter(r => compareRevisions(r.revision, hadoopCeiling) > 0)
      .map(r => s"Hadoop artifact newer than the release ceiling $hadoopCeiling: ${show(r)}")

    (scala3Lts ++ scalaLibrary ++ scala3Library ++ spark ++ hadoop ++ sparkAboveCeiling ++
      hadoopAboveCeiling).distinct
  }

  def verify(
      log: Logger,
      clusterFacing: Seq[(String, Classpath)],
      all: Seq[(String, Classpath)],
      expectedScala3: String
  ): Unit = {
    val v = violations(
      clusterFacing,
      all,
      expectedScala3,
      BuildPolicy.clusterScalaLibraryCeiling,
      BuildPolicy.sparkMajorMinor,
      BuildPolicy.hadoopMajorMinor,
      BuildPolicy.scala3LtsMajorMinor,
      BuildPolicy.sparkVersionCeiling,
      BuildPolicy.hadoopVersionCeiling
    )
    if (v.nonEmpty) {
      throw new MessageOnlyException(
        s"verifyPlatformPin FAILED: the resolved build does not match the target platform " +
          s"${BuildPolicy.targetEmrRelease} (docs/agents.md section 5, decision 22).\n" +
          v.map("  - " + _).mkString("\n") + "\n" +
          "Fix: keep Versions.scala3 a Scala 3.3.x LTS patch whose scala3-library_3 POM depends " +
          s"on scala-library <= ${BuildPolicy.clusterScalaLibraryCeiling}; keep Versions.spark " +
          s"at ${BuildPolicy.sparkMajorMinor}.x <= ${BuildPolicy.sparkVersionCeiling} and " +
          s"Versions.hadoop at ${BuildPolicy.hadoopMajorMinor}.x <= " +
          s"${BuildPolicy.hadoopVersionCeiling} (owner of project/Versions.scala: " +
          "dependency-updater). If a library pulls a newer scala-library, Spark, or Hadoop " +
          "transitively, change its coordinates or scope in project/Dependencies.scala (owner: " +
          "build-engineer). Changing the target EMR release is a human decision. Inspect with: " +
          "sbt hadoop/dependencyTree sparkAnalytics/dependencyTree"
      )
    }
    log.info(
      s"verifyPlatformPin: OK (${all.size} classpaths; Versions.scala3 $expectedScala3 is a " +
        s"${BuildPolicy.scala3LtsMajorMinor}.x patch; scala3-library_3 $expectedScala3; " +
        s"scala-library <= ${BuildPolicy.clusterScalaLibraryCeiling} on cluster-facing " +
        s"classpaths; Spark ${BuildPolicy.sparkMajorMinor}.x <= " +
        s"${BuildPolicy.sparkVersionCeiling}; Hadoop ${BuildPolicy.hadoopMajorMinor}.x <= " +
        s"${BuildPolicy.hadoopVersionCeiling})"
    )
  }
}
