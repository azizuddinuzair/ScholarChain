// ScholarChain sbt multi-project build. Owned by build-engineer.
// Internal dependency graph (CLAUDE.md, "Module dependency boundaries"):
//   core             -> (nothing)
//   entityResolution -> core
//   hadoop           -> core, entityResolution
//   entityResolutionLlm -> core, entityResolution (no application project depends on it)
//   sparkAnalytics   -> core
//   storage          -> core
//   rag              -> core, storage
//   services         -> core, storage, rag
//   tests            -> every application project, test->compile only (nothing depends on tests)
// Versions: project/Versions.scala (libraries, Scala). Coordinates: project/Dependencies.scala.
// The environment variables read by this build are documented in project/BuildPolicy.scala.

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
lazy val verifySparkClasspath =
  taskKey[Unit](
    "Fails if AWS SDK, hadoop-aws, or LLM client libraries are on the sparkAnalytics Compile " +
      "or Runtime classpath (D25)."
  )
lazy val verifyPlatformPin =
  taskKey[Unit](
    "Fails if Versions.scala3 is not a 3.3.x patch, or if resolved scala-library, " +
      "scala3-library_3, Spark, or Hadoop versions break the target platform pin " +
      "(docs/agents.md section 5, decision 22)."
  )
// The Scala 3 version verifyPlatformPin checks; always Versions.scala3 in the build definition.
// A key (not a literal argument) so that a session-only `set` can prove the 3.3.x rule fails.
lazy val platformPinScala3 = settingKey[String]("Scala 3 version checked by verifyPlatformPin.")
lazy val markTestRun =
  taskKey[Unit](
    "Runs all tests, verifyHadoopClasspath, verifySparkClasspath, and verifyPlatformPin, then " +
      "updates .claude/.last-test-run."
  )
lazy val dockerLocalServices = taskKey[String](
  "Builds the three local service images (scholarchain-<service>:local) from the assembly jar."
)

// Settings shared by every project.
lazy val commonSettings: Seq[Setting[_]] = Seq(
  Test / testOptions ++= BuildPolicy.awsLiveTestOptions
  // No dependencyOverrides (Phase 3 repair 01, m8): sbt applies dependencyOverrides to every
  // configuration, and a `Test /`-scoped override is ignored by update. The Scala 3 library pin
  // for the Test-only framework lives on its Test edge in project/Dependencies.scala
  // (testFramework), so Compile and Runtime drift still reaches verifyPlatformPin.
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

// Runnable services jar: several entry points, so no Main-Class in the manifest. The AWS SDK
// brings several Netty jars, each with its own META-INF/io.netty.versions.properties (version
// metadata only); the first copy is kept.
lazy val servicesAssemblySettings: Seq[Setting[_]] = Seq(
  assembly / test := {},
  assembly / mainClass := None,
  assembly / assemblyMergeStrategy := {
    val previous = (assembly / assemblyMergeStrategy).value
    locally {
      case x if x.endsWith("module-info.class")                     => MergeStrategy.discard
      case x if x.endsWith("META-INF/io.netty.versions.properties") => MergeStrategy.first
      case x                                                        => previous(x)
    }
  }
)

def module(id: String, dir: String): Project =
  Project(id, file(dir)).settings(commonSettings)

// core tests change the JVM default locale (Turkish-locale cases). core and entityResolution
// tests run in their own forked JVMs, isolated from other projects' suites, and their suites run
// one at a time (Phase 4 repair 03, step 3e; repair 04, ruling 2).
lazy val core = module("core", "modules/core")
  .settings(
    libraryDependencies ++= Dependencies.core,
    Test / fork := true,
    Test / parallelExecution := false
  )

lazy val entityResolution = module("entityResolution", "modules/entity-resolution")
  .dependsOn(core)
  .settings(
    libraryDependencies ++= Dependencies.entityResolution,
    Test / fork := true,
    Test / parallelExecution := false
  )

lazy val hadoop = module("hadoop", "modules/hadoop")
  .dependsOn(core, entityResolution)
  .settings(
    libraryDependencies ++= Dependencies.hadoop,
    // Carried risk: nothing reaching hadoop through entityResolution may bring an AWS SDK,
    // hadoop-aws, or LLM client. No exclusions hide them: verifyHadoopClasspath fails the build
    // if one appears on the entityResolution or hadoop classpath.
    jobAssemblySettings,
    // The MapReduce task classpath has no Scala: bundle scala-library and scala3-library_3.
    assembly / assemblyJarName := s"scholarchain-hadoop-${version.value}.jar",
    // Phase 4 carried item: fork Test/run and Test/runMain so that sbt's temporary bg-jobs jar
    // copies outlive Hadoop's JVM-exit shutdown hook. The forked JVM keeps the unforked
    // behavior: working directory is the repository root (JOBS.md relative paths, user.dir),
    // the environment is inherited, and heap and encoding match .jvmopts.
    Test / run / fork := true,
    Test / run / baseDirectory := (ThisBuild / baseDirectory).value,
    Test / run / javaOptions ++= Seq("-Xmx2g", "-Dfile.encoding=UTF-8")
  )

// LLM adjudication (decision 23): adapters, adjudication cache store, batch runner, and the
// gold-set evaluation harness under src/test. Depends on core and entityResolution only; no
// application project depends on it (only tests, test->compile). Not packaged as a fat jar.
lazy val entityResolutionLlm = module("entityResolutionLlm", "modules/entity-resolution-llm")
  .dependsOn(core, entityResolution)
  .settings(
    libraryDependencies ++= Dependencies.entityResolutionLlm,
    noAssembly,
    Test / fork := true
  )

lazy val sparkAnalytics = module("sparkAnalytics", "modules/spark")
  .dependsOn(core)
  .settings(
    libraryDependencies ++= Dependencies.sparkAnalytics,
    BuildPolicy.sparkTestSettings,
    // Local runMain on Java 17: forked, Spark module options, bounded heap
    // (SCHOLARCHAIN_SPARK_DRIVER_MEMORY), Provided jars on the run classpath.
    BuildPolicy.sparkRunSettings,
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
    // Runnable jar for the three services (Phase 10 step 2; packaging only, images come in
    // Phases 12-13): `sbt services/assembly` writes
    // modules/services/target/scala-<scalaVersion>/scholarchain-services-<version>.jar with the
    // Runtime classpath (core, storage, rag, their libraries, logback) bundled. The jar has no
    // Main-Class: each service is started by naming its own main class,
    // `java -Xmx1g -cp <jar> <main class>`; `sbt services/Compile/discoveredMainClasses` lists them.
    servicesAssemblySettings,
    assembly / assemblyJarName := s"scholarchain-services-${version.value}.jar",
    // `sbt dockerLocal`: builds the assembly jar, then one local image per service
    // (scholarchain-<service>:local) from docker/services/Dockerfile, selected by --target.
    dockerLocalServices := {
      val jar = assembly.value
      val root = (ThisBuild / baseDirectory).value
      DockerLocal
        .build(
          streams.value.log,
          root,
          root / "docker" / "services" / "Dockerfile",
          jar,
          DockerLocal.serviceTargets
        )
        .mkString(",")
    }
  )

// Cross-module tests. Sources are owned by test-engineer under tests/**.
// Every edge is test-only (test->compile): the tests project has no Compile sources, and its
// Compile classpath carries no application project.
lazy val tests = module("tests", "tests")
  .dependsOn(
    Seq(
      core,
      entityResolution,
      entityResolutionLlm,
      hadoop,
      sparkAnalytics,
      storage,
      rag,
      services
    )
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

lazy val allProjects: Seq[Project] =
  Seq(
    core,
    entityResolution,
    entityResolutionLlm,
    hadoop,
    sparkAnalytics,
    storage,
    rag,
    services,
    tests
  )

lazy val aggregatedProjects: Seq[ProjectReference] = allProjects.map(p => p: ProjectReference)

// A resolved dependency classpath labelled "<project>/<Config>", for verifyPlatformPin.
def labelledClasspath(p: Project, c: Configuration): Def.Initialize[Task[(String, Classpath)]] =
  Def.task(s"${p.id}/${c.name}" -> (p / c / dependencyClasspath).value)

// Joins labelled classpath tasks into one task over all of them.
def joinClasspaths(
    xs: Seq[Def.Initialize[Task[(String, Classpath)]]]
): Def.Initialize[Task[Seq[(String, Classpath)]]] =
  Def.Initialize.join(xs)(_.join)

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
    // D25: no AWS SDK or LLM client on the sparkAnalytics classpath (Runtime is what
    // sparkAnalytics/assembly bundles; Compile adds the Provided Spark and Hadoop libraries).
    verifySparkClasspath := SparkClasspathGuard.verify(
      streams.value.log,
      Seq(
        "sparkAnalytics/Compile" -> (sparkAnalytics / Compile / dependencyClasspath).value,
        "sparkAnalytics/Runtime" -> (sparkAnalytics / Runtime / dependencyClasspath).value
      )
    ),
    platformPinScala3 := Versions.scala3,
    // Decision 22: resolved scala-library (cluster-facing classpaths), scala3-library_3, Spark,
    // and Hadoop versions must match the target platform. Policy constants: BuildPolicy.
    verifyPlatformPin := PlatformPinGuard.verify(
      streams.value.log,
      joinClasspaths(
        Seq(
          labelledClasspath(hadoop, Runtime),
          labelledClasspath(sparkAnalytics, Compile),
          labelledClasspath(sparkAnalytics, Runtime)
        )
      ).value,
      joinClasspaths(
        allProjects.flatMap(p => Seq(Compile, Runtime, Test).map(c => labelledClasspath(p, c)))
      ).value,
      platformPinScala3.value
    ),
    // Decision 21: the only writer of .claude/.last-test-run. Within the same invocation it runs
    // every aggregated test (testAll), then verifyHadoopClasspath (ordered after testAll), then
    // verifySparkClasspath (ordered after verifyHadoopClasspath), then verifyPlatformPin (ordered
    // after verifySparkClasspath), and writes the marker only if all succeed. A test failure, a
    // classpath violation, or a platform pin violation fails the task before the marker is
    // written. Running markTestRun on its own runs the tests and checks too.
    markTestRun := {
      val _ = verifyPlatformPin
        .dependsOn(verifySparkClasspath.dependsOn(verifyHadoopClasspath.dependsOn(testAll)))
        .value
      val marker = (ThisBuild / baseDirectory).value / ".claude" / ".last-test-run"
      IO.write(marker, s"tests passed ${java.time.Instant.now()}\n")
      streams.value.log.info(s"markTestRun: updated $marker")
    }
  )

addCommandAlias("fmt", "; scalafmtAll; scalafmtSbt")
addCommandAlias(
  "check",
  "; scalafmtCheckAll; scalafmtSbtCheck; compile; Test/compile; verifyPlatformPin; markTestRun"
)
addCommandAlias("packageJobs", "; hadoop/assembly; sparkAnalytics/assembly")
addCommandAlias("dockerLocal", "; services/dockerLocalServices")
