import sbt._

import scala.sys.process.{Process, ProcessLogger}

// Builds a local container image from a hand-written Dockerfile under docker/**.
// Local images only: no registry, no push, no cloud endpoint.
object DockerLocal {

  def build(
      log: Logger,
      repoRoot: File,
      dockerfile: File,
      stageDir: File,
      tag: String
  ): String = {
    if (!stageDir.isDirectory)
      throw new MessageOnlyException(s"dockerLocal: staged application not found at $stageDir")
    val stageRel = IO
      .relativize(repoRoot, stageDir)
      .getOrElse(throw new MessageOnlyException(s"$stageDir is outside $repoRoot"))
    val cmd = Seq(
      "docker",
      "build",
      "--file",
      dockerfile.getAbsolutePath,
      "--build-arg",
      s"STAGE_DIR=$stageRel",
      "--tag",
      tag,
      repoRoot.getAbsolutePath
    )
    log.info(s"dockerLocal: ${cmd.mkString(" ")}")
    // docker writes build progress to stderr; log both streams at info and rely on the exit code.
    val exit =
      Process(cmd, repoRoot).!(ProcessLogger(line => log.info(line), line => log.info(line)))
    if (exit != 0) throw new MessageOnlyException(s"dockerLocal: docker build exited $exit")
    tag
  }
}
