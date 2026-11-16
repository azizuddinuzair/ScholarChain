package scholarchain.entityresolutionllm

import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

/** Static guards for the `entityResolutionLlm` rules (CLAUDE.md): the network client lives only in
  * the `ollama` package; no main source refers to the gold labels or reads a clock, a random
  * source, or the environment directly; only `core` and `entityResolution` are imported from other
  * ScholarChain modules. Source text scan; a heuristic floor, not a proof.
  */
class ModuleBoundarySuite extends munit.FunSuite:

  private def mainRoot: Path =
    Vector("modules/entity-resolution-llm/src/main/scala", "src/main/scala")
      .map(Paths.get(_))
      .find(Files.isDirectory(_))
      .getOrElse(fail("main source directory not found"))

  private def sources: Vector[(Path, String)] =
    val s = Files.walk(mainRoot)
    try
      s.iterator.asScala
        .filter(_.toString.endsWith(".scala"))
        .map(p => p -> Files.readString(p))
        .toVector
        .sortBy(_._1.toString)
    finally s.close()

  private def rel(p: Path) = mainRoot.relativize(p).toString.replace('\\', '/')

  test("main sources exist") {
    assert(sources.size >= 8, sources.map(_._1).toString)
  }

  test("network APIs appear only in the ollama package") {
    val net =
      Vector("java.net.http", "HttpClient", "java.net.Socket", "URLConnection", "openConnection")
    val hits = for
      (p, t) <- sources
      if !rel(p).startsWith("scholarchain/entityresolutionllm/ollama/")
      tok <- net
      if t.contains(tok)
    yield s"${rel(p)}: $tok"
    assertEquals(hits, Vector.empty)
  }

  test("no gold-label reference, clock, random source, or direct environment read in main") {
    val forbidden = Vector(
      "gold-labels",
      "gold_labels",
      "goldLabels",
      "GoldLabel",
      "splits/",
      "phase-05-split",
      "entityresolutionllm.evaluation",
      "currentTimeMillis",
      "nanoTime",
      ".now(",
      "Random",
      "UUID",
      "getenv",
      "sys.env",
      "anthropic",
      "openai",
      "bedrock",
      "software.amazon",
      "com.amazonaws"
    )
    val hits = for
      (p, t) <- sources
      tok <- forbidden
      if t.contains(tok)
    yield s"${rel(p)}: $tok"
    assertEquals(hits, Vector.empty)
  }

  test("only core and entityResolution are imported from other ScholarChain modules") {
    val imp = raw"import\s+scholarchain\.(\w+)".r
    val modules = sources.flatMap((_, t) => imp.findAllMatchIn(t).map(_.group(1))).toSet
    assertEquals(
      modules -- Set("core", "entityresolution", "entityresolutionllm"),
      Set.empty[String]
    )
  }
