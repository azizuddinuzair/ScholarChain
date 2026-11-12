import sbt._
import sbt.Keys._

// Carried risk (docs/agents.md section 6): the hadoop -> entityResolution edge must never put an
// AWS SDK client, hadoop-aws, or an LLM client library (or their transitive dependencies) on the
// hadoop classpath. Nothing is silently excluded from the edge. Instead `verify` inspects the
// resolved entityResolution and hadoop Compile and Runtime classpaths and fails the build with an
// actionable message if any forbidden library appears on any of them.
object HadoopClasspathGuard {

  // Forbidden organizations: an exact match or any sub-organization (prefix followed by ".").
  val forbiddenOrganizationPrefixes: Seq[String] = Seq(
    "software.amazon", // AWS SDK for Java v2 (software.amazon.awssdk), CRT, event streams
    "com.amazonaws", // AWS SDK for Java v1
    "com.anthropic",
    "com.openai",
    "dev.langchain4j",
    "io.cequence",
    "com.theokanning.openai-gpt3-java",
    "io.github.sashirestela",
    "com.google.genai",
    "com.google.cloud.vertexai",
    "io.github.ollama4j"
  )

  // Forbidden fragments of a module name, or of a file name for unmanaged jars.
  val forbiddenNameFragments: Seq[String] = Seq(
    "hadoop-aws",
    "aws-java-sdk",
    "awssdk",
    "bedrock",
    "openai",
    "anthropic",
    "langchain4j",
    "vertexai",
    "genai",
    "ollama"
  )

  private def orgForbidden(org: String): Boolean =
    forbiddenOrganizationPrefixes.exists(p => org == p || org.startsWith(p + "."))

  private def nameForbidden(name: String): Boolean = {
    val lower = name.toLowerCase
    forbiddenNameFragments.exists(lower.contains)
  }

  def violations(classpath: Classpath): Seq[String] =
    classpath.flatMap { entry =>
      val fileName = entry.data.getName
      entry.get(moduleID.key) match {
        case Some(m) if orgForbidden(m.organization) || nameForbidden(m.name) =>
          Some(s"${m.organization}:${m.name}:${m.revision} ($fileName)")
        case Some(_)                         => None
        case None if nameForbidden(fileName) => Some(s"unmanaged classpath entry $fileName")
        case None                            => None
      }
    }.distinct

  // Each classpath is labelled "<project>/<Config>", for example "entityResolution/Compile".
  def verify(log: Logger, classpaths: Seq[(String, Classpath)]): Unit = {
    val found = classpaths.map { case (label, cp) =>
      val v = violations(cp)
      log.info(
        s"verifyHadoopClasspath: $label classpath has ${cp.size} entries, ${v.size} forbidden"
      )
      label -> v
    }
    val bad = found.filter(_._2.nonEmpty)
    if (bad.nonEmpty) {
      val detail = bad
        .map { case (label, v) => s"  $label:\n" + v.map("    - " + _).mkString("\n") }
        .mkString("\n")
      throw new MessageOnlyException(
        "verifyHadoopClasspath FAILED: AWS SDK (software.amazon.awssdk, com.amazonaws), " +
          "hadoop-aws, or LLM client libraries are on a classpath that hadoop uses through the " +
          "hadoop -> entityResolution edge (docs/agents.md section 6, carried risk).\n" +
          detail + "\n" +
          "LLM and AWS clients belong behind a port in entityResolution with implementations in " +
          "a module hadoop does not depend on. Remove the library from entityResolution (owner: " +
          "entity-resolution-engineer) or core (owner: domain-engineer), define a port (trait) " +
          "in entityResolution, and place the client implementation in a module outside the " +
          "hadoop dependency graph (a new module needs a ratified CLAUDE.md change via " +
          "factory-engineer). Inspect with: sbt entityResolution/dependencyTree hadoop/dependencyTree"
      )
    }
    log.info("verifyHadoopClasspath: OK (no AWS SDK, hadoop-aws, or LLM client libraries)")
  }
}
