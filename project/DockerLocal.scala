import sbt._

import scala.sys.process.{Process, ProcessLogger}

// Builds local container images from the hand-written Dockerfile under docker/**.
// Local images only: no registry, no push, no cloud endpoint.
object DockerLocal {

  /** The three services: Dockerfile target (equal to the image name suffix). */
  val serviceTargets: Seq[String] = Seq("query-api", "evidence-graph-api", "job-worker")

  /** Builds one image per service target from the services assembly jar and returns the tags. */
  def build(
      log: Logger,
      repoRoot: File,
      dockerfile: File,
      servicesJar: File,
      targets: Seq[String]
  ): Seq[String] = {
    if (!servicesJar.isFile)
      throw new MessageOnlyException(s"dockerLocal: services jar not found at $servicesJar")
    val jarRel = IO
      .relativize(repoRoot, servicesJar)
      .getOrElse(throw new MessageOnlyException(s"$servicesJar is outside $repoRoot"))
    targets.map { target =>
      val tag = s"scholarchain-$target:local"
      val cmd = Seq(
        "docker",
        "build",
        "--file",
        dockerfile.getAbsolutePath,
        "--target",
        target,
        "--build-arg",
        s"SERVICES_JAR=$jarRel",
        "--tag",
        tag,
        repoRoot.getAbsolutePath
      )
      log.info(s"dockerLocal: ${cmd.mkString(" ")}")
      // docker writes build progress to stderr; log both streams at info and rely on the exit code.
      val exit =
        Process(cmd, repoRoot).!(ProcessLogger(line => log.info(line), line => log.info(line)))
      if (exit != 0)
        throw new MessageOnlyException(s"dockerLocal: docker build of $target exited $exit")
      tag
    }
  }
}
