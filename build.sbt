// ScholarChain sbt multi-project build. Owned by build-engineer.
// Internal dependency graph (CLAUDE.md, "Module dependency boundaries"):
//   core             -> (nothing)
//   entityResolution -> core
//   hadoop           -> core, entityResolution
//   sparkAnalytics   -> core
//   storage          -> core
//   rag              -> core, storage
//   services         -> core, storage, rag
//   tests            -> every application project, test->compile only (nothing depends on tests)
// Versions: project/Versions.scala (libraries, Scala). Coordinates: project/Dependencies.scala.
// The only environment variable read by this build is documented in project/BuildPolicy.scala.

ThisBuild / organization := "scholarchain"
ThisBuild / version := "0.1.0"
ThisBuild / scalaVersion := Versions.scala3

ThisBuild / scalacOptions ++= Seq(
  "-release",
  "17",
  "-encoding",
  "utf8",
  "-deprecation",
  "-feature",
  "-unchecked"
)
ThisBuild / javacOptions ++= Seq("--release", "17", "-encoding", "UTF-8")

Global / onChangedBuildSource := ReloadOnSourceChanges

lazy val testAll = taskKey[Unit]("Runs Test/test in every aggregated project.")
lazy val verifyHadoopClasspath =
  taskKey[Unit](
    "Fails if AWS SDK, hadoop-aws, or LLM client libraries are on the entityResolution or " +
      "hadoop Compile or Runtime classpath."
  )
lazy val markTestRun =
  taskKey[Unit]("Runs all tests and verifyHadoopClasspath, then updates .claude/.last-test-run.")
lazy val dockerLocalServices = taskKey[String]("Builds the local services container image.")

// Settings shared by every project.
lazy val commonSettings: Seq[Setting[_]] = Seq(
  Test / testOptions ++= BuildPolicy.awsLiveTestOptions
)

// Projects that are not packaged as fat jars.
lazy val noAssembly: Seq[Setting[_]] = Seq(assembly / aggregate := false)

// Fat-jar merge rules shared by the two job jars.
lazy val jobAssemblySettings: Seq[Setting[_]] = Seq(
  assembly / test := {},
  assembly / assemblyMergeStrategy := {
    val previous = (assembly / assemblyMergeStrategy).value
    locally {
      case x if x.endsWith("module-info.class") => MergeStrategy.discard
      case x                                    => previous(x)
    }
  }
)

def module(id: String, dir: String): Project =
  Project(id, file(dir)).settings(commonSettings)

lazy val core = module("core", "modules/core")
  .settings(libraryDependencies ++= Dependencies.core)

lazy val entityResolution = module("entityResolution", "modules/entity-resolution")
  .dependsOn(core)
  .settings(libraryDependencies ++= Dependencies.entityResolution)

lazy val hadoop = module("hadoop", "modules/hadoop")
  .dependsOn(core, entityResolution)
  .settings(
    libraryDependencies ++= Dependencies.hadoop,
    // Carried risk: nothing reaching hadoop through entityResolution may bring an AWS SDK,
    // hadoop-aws, or LLM client. No exclusions hide them: verifyHadoopClasspath fails the build
    // if one appears on the entityResolution or hadoop classpath.
    jobAssemblySettings,
    // The MapReduce task classpath has no Scala: bundle scala-library and scala3-library_3.
    assembly / assemblyJarName := s"scholarchain-hadoop-${version.value}.jar"
  )

lazy val sparkAnalytics = module("sparkAnalytics", "modules/spark")
  .dependsOn(core)
  .settings(
    libraryDependencies ++= Dependencies.sparkAnalytics,
    BuildPolicy.sparkTestSettings,
    jobAssemblySettings,
    // Spark and Hadoop are Provided (never bundled). EMR supplies scala-library 2.13, so it is
    // excluded; scala3-library_3 is bundled because the cluster does not have it.
    assembly / assemblyExcludedJars := (assembly / fullClasspath).value.filter { entry =>
      entry.data.getName.startsWith("scala-library-")
    },
    assembly / assemblyJarName := s"scholarchain-spark-${version.value}.jar"
  )

lazy val storage = module("storage", "modules/storage")
  .dependsOn(core)
  .settings(libraryDependencies ++= Dependencies.storage, noAssembly)

lazy val rag = module("rag", "modules/rag")
  .dependsOn(core, storage)
  .settings(libraryDependencies ++= Dependencies.rag, noAssembly)

lazy val services = module("services", "modules/services")
  .enablePlugins(JavaAppPackaging)
  .dependsOn(core, storage, rag)
  .settings(
    libraryDependencies ++= Dependencies.services,
    noAssembly,
    dockerLocalServices := {
      val stageDir = (Universal / stage).value
      val root = (ThisBuild / baseDirectory).value
      DockerLocal.build(
        streams.value.log,
        root,
        root / "docker" / "services" / "Dockerfile",
        stageDir,
        s"scholarchain/services:${version.value}-local"
      )
    }
  )

// Cross-module tests. Sources are owned by test-engineer under tests/**.
// Every edge is test-only (test->compile): the tests project has no Compile sources, and its
// Compile classpath carries no application project.
lazy val tests = module("tests", "tests")
  .dependsOn(
    Seq(core, entityResolution, hadoop, sparkAnalytics, storage, rag, services)
      .map(p => p % "test->compile"): _*
  )
  .settings(
    libraryDependencies ++= Dependencies.tests,
    BuildPolicy.sparkTestSettings,
    noAssembly,
    publish / skip := true,
    Compile / unmanagedSourceDirectories := Nil,
    Compile / unmanagedResourceDirectories := Nil,
    Test / unmanagedSourceDirectories := Seq(
      "contracts",
      "integration",
      "end-to-end",
      "adversarial"
    )
      .map(baseDirectory.value / _),
    Test / unmanagedResourceDirectories := Nil
  )

lazy val aggregatedProjects: Seq[ProjectReference] =
  Seq(core, entityResolution, hadoop, sparkAnalytics, storage, rag, services, tests)

lazy val root = (project in file("."))
  .aggregate(aggregatedProjects: _*)
  .settings(
    name := "scholarchain",
    publish / skip := true,
    noAssembly,
    // Static dependency on every aggregated project's Test/test (visible in `inspect tree`).
    testAll := aggregatedProjects.map(p => p / Test / test).join.map(_ => ()).value,
    verifyHadoopClasspath := HadoopClasspathGuard.verify(
      streams.value.log,
      Seq(
        "entityResolution/Compile" -> (entityResolution / Compile / dependencyClasspath).value,
        "entityResolution/Runtime" -> (entityResolution / Runtime / dependencyClasspath).value,
        "hadoop/Compile" -> (hadoop / Compile / dependencyClasspath).value,
        "hadoop/Runtime" -> (hadoop / Runtime / dependencyClasspath).value
      )
    ),
    // Decision 21: the only writer of .claude/.last-test-run. Within the same invocation it runs
    // every aggregated test (testAll), then verifyHadoopClasspath (ordered after testAll), and
    // writes the marker only if both succeed. A test failure or a classpath violation fails the
    // task before the marker is written. Running markTestRun on its own runs the tests too.
    markTestRun := {
      val _ = verifyHadoopClasspath.dependsOn(testAll).value
      val marker = (ThisBuild / baseDirectory).value / ".claude" / ".last-test-run"
      IO.write(marker, s"tests passed ${java.time.Instant.now()}\n")
      streams.value.log.info(s"markTestRun: updated $marker")
    }
  )

addCommandAlias("fmt", "; scalafmtAll; scalafmtSbt")
addCommandAlias(
  "check",
  "; scalafmtCheckAll; scalafmtSbtCheck; compile; Test/compile; markTestRun"
)
addCommandAlias("packageJobs", "; hadoop/assembly; sparkAnalytics/assembly")
addCommandAlias("dockerLocal", "; services/dockerLocalServices")
