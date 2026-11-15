package scholarchain.entityresolution

import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

/** Static guard for CLAUDE.md and role laws 4 and 5: the main sources that `hadoop` calls make no
  * Hadoop, Spark, AWS, network, LLM, clock, random, environment, or file-system calls, use no JVM
  * default-locale case conversion, and never refer to the gold labels. Source text scan; it is a
  * heuristic floor, not a proof (indirect calls through `core` are covered by core's own rules).
  */
class PuritySuite extends munit.FunSuite:

  private def mainRoot: Path =
    Vector("modules/entity-resolution/src/main/scala", "src/main/scala")
      .map(Paths.get(_))
      .find(Files.isDirectory(_))
      .getOrElse(fail("entity-resolution main source directory not found"))

  private def sources: Vector[(Path, String)] =
    val stream = Files.walk(mainRoot)
    try
      stream.iterator.asScala
        .filter(p => p.toString.endsWith(".scala"))
        .map(p => p -> Files.readString(p))
        .toVector
        .sortBy(_._1.toString)
    finally stream.close()

  private val forbidden: Vector[(String, String)] = Vector(
    "org.apache.hadoop" -> "Hadoop",
    "org.apache.spark" -> "Spark",
    "software.amazon" -> "AWS SDK v2",
    "com.amazonaws" -> "AWS SDK v1",
    "java.net" -> "network",
    "java.net.http" -> "network",
    "sttp" -> "HTTP client",
    "okhttp" -> "HTTP client",
    "anthropic" -> "LLM client",
    "openai" -> "LLM client",
    "bedrock" -> "LLM client",
    "Random" -> "random",
    "UUID" -> "random",
    "currentTimeMillis" -> "clock",
    "nanoTime" -> "clock",
    ".now(" -> "clock",
    "Clock" -> "clock",
    "getenv" -> "environment",
    "sys.env" -> "environment",
    "sys.props" -> "system properties",
    "java.io" -> "file system",
    "java.nio.file" -> "file system",
    "scala.io" -> "file system",
    "Locale.getDefault" -> "default locale",
    "gold-labels" -> "gold labels (law 4)",
    "gold_labels" -> "gold labels (law 4)"
  )

  test("main sources exist") {
    assert(sources.size >= 8, s"found ${sources.size} sources under $mainRoot")
  }

  test("no forbidden dependency, clock, random, environment, I/O, or gold-label reference") {
    val hits = for
      (path, text) <- sources
      (token, why) <- forbidden
      if text.contains(token)
    yield s"$path: '$token' ($why)"
    assertEquals(hits, Vector.empty)
  }

  test("every case conversion names Locale.ROOT") {
    val call = raw"\.to(Lower|Upper)Case\((?!Locale\.ROOT\))".r
    val hits = for
      (path, text) <- sources
      m <- call.findAllMatchIn(text)
    yield s"$path: offset ${m.start}"
    assertEquals(hits, Vector.empty)
  }

  test("no test in this module changes the JVM default locale (shared with parallel suites)") {
    val testRoot = Vector("modules/entity-resolution/src/test/scala", "src/test/scala")
      .map(Paths.get(_))
      .find(Files.isDirectory(_))
      .getOrElse(fail("entity-resolution test source directory not found"))
    val token = "Locale." + "setDefault" // split so this file does not match itself
    val stream = Files.walk(testRoot)
    val hits =
      try
        stream.iterator.asScala
          .filter(_.toString.endsWith(".scala"))
          .filter(p => Files.readString(p).contains(token))
          .map(_.toString)
          .toVector
      finally stream.close()
    assertEquals(hits, Vector.empty)
  }

  test("only core is imported from other ScholarChain modules") {
    val imp = raw"import\s+scholarchain\.(\w+)".r
    val modules = sources.flatMap((_, t) => imp.findAllMatchIn(t).map(_.group(1))).toSet
    assertEquals(modules -- Set("core", "entityresolution"), Set.empty[String])
  }
