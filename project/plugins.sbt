// sbt plugin coordinates with their versions inline (docs/agents.md section 5, decision 18).
// Plugin versions never live in project/Versions.scala.

// Formatting: scalafmtCheckAll, scalafmtSbtCheck, scalafmtAll, scalafmtSbt.
addSbtPlugin("org.scalameta" % "sbt-scalafmt" % "2.6.2")

// Fat jars for the Hadoop and Spark jobs (packageJobs).
addSbtPlugin("com.eed3si9n" % "sbt-assembly" % "2.5.0")

// Staged application layout (lib/ and bin/) for the services container image (dockerLocal).
addSbtPlugin("com.github.sbt" % "sbt-native-packager" % "1.13.0")

// dependencyTree, built into sbt.
addDependencyTreePlugin
