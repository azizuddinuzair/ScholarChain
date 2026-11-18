// Library dependency version values only (docs/agents.md section 5, decisions 1 and 18).
// No coordinates live here; they are in project/Dependencies.scala.
// No sbt, sbt plugin, or scalafmt versions live here; they are in project/build.properties,
// project/plugins.sbt, and .scalafmt.conf.
// Created by build-engineer in Phase 2. After Phase 2 ratification, dependency-updater is the
// sole writer of this file, including adding and removing entries.
object Versions {

  // Scala 3 LTS compiler (human decision, Phase 2 repair 2, R3). Stay on 3.3.x: Scala 3.8+ ships
  // a Scala-3-compiled standard library that conflicts with the Scala 2.13 scala-library that
  // Spark provides on EMR. 3.3.7 is the newest 3.3.x patch whose scala3-library_3 POM depends on
  // scala-library 2.13.17 or lower (it pins 2.13.16); 3.3.8 and 3.3.9 pin 2.13.18, newer than
  // the 2.13.17 that emr-spark-8.1.0 provides. Do not raise this past the cluster's scala-library.
  val scala3 = "3.3.7"

  // Cluster-provided runtime (Amazon EMR emr-spark-8.1.0). Used in Provided and Test scope only.
  val spark = "4.1.1"
  val hadoop = "3.4.2"

  // The single JSON library for the codebase.
  val upickle = "4.4.3"

  // The single test framework for the codebase (Test scope only).
  val munit = "1.3.6"

  // Logging implementation for runtime projects (Runtime scope only).
  val logback = "1.5.38"

  // HOCON configuration loader (com.typesafe:config), a plain Java library with no dependencies
  // outside Test scope. Human decision, Phase 3 Session B.
  val typesafeConfig = "1.4.10"

  // AWS SDK for Java 2.x (software.amazon.awssdk): s3, dynamodb, neptunedata and s3vectors share
  // this one version. Phase 7 step 4. Compile scope on storage and its dependents only.
  val awsSdkV2 = "2.46.12"
}
