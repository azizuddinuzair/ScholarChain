package scholarchain.tests.adversarial.er

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.Locale

import scala.jdk.CollectionConverters.*

/** Work order step 6 item 5, narrowed by Phase 5 Session B repair-05 ruling 2 (step 6b): a static
  * leakage scan. It fails when any file under any `src/main` tree in the repository references the
  * gold labels (`gold-labels`) or a dev or test split file of the gold set (gold-label rule in
  * `CLAUDE.md`: no code under any `src/main` reads gold-label material, receives its contents, or
  * takes its path as configuration). For the hidden review-queue mapping file
  * (`review-queue-system-decisions.csv`) it fails when any `src/main` file other than the
  * review-queue writer (`ReviewFiles.scala`) names it, or when any `src/main` read call refers to
  * it.
  *
  * Every file under every `src/main` is scanned (sources and resources, any extension), as text,
  * case-insensitively, with `_` and camel-case boundaries treated like `-`, so that `gold_labels`,
  * `goldLabels`, and `gold labels` are caught too. Split-file patterns match file references (a
  * file extension, a split path key, or a path under `evaluation/entity-resolution/`), not rule
  * prose such as "tuned on the dev split". Build output under `target/` is skipped.
  */
class GoldLeakageScanSuite extends munit.FunSuite:
  import ErAdversarialSupport.repoRoot

  private val skippedDirs = Set("target", ".git", ".bsp", ".idea", ".metals", "node_modules")

  /** Every regular file under a directory named `main` whose parent is named `src`. */
  private lazy val mainFiles: Vector[Path] =
    val out = Vector.newBuilder[Path]
    Files.walkFileTree(
      repoRoot,
      new java.nio.file.SimpleFileVisitor[Path]:
        override def preVisitDirectory(
            d: Path,
            a: java.nio.file.attribute.BasicFileAttributes
        ) =
          if skippedDirs.contains(d.getFileName.toString) then
            java.nio.file.FileVisitResult.SKIP_SUBTREE
          else java.nio.file.FileVisitResult.CONTINUE
        override def visitFile(f: Path, a: java.nio.file.attribute.BasicFileAttributes) =
          val rel = repoRoot.relativize(f).iterator.asScala.map(_.toString).toVector
          if a.isRegularFile && rel.sliding(2).exists(_ == Vector("src", "main")) then out += f
          java.nio.file.FileVisitResult.CONTINUE
    )
    out.result().sorted

  /** Lower-cased text with camel-case boundaries and `_` folded to `-`. */
  private def fold(line: String): String =
    line
      .replaceAll("([a-z0-9])([A-Z])", "$1-$2")
      .toLowerCase(Locale.ROOT)
      .replaceAll("_+", "-")

  private def hits(patterns: Vector[scala.util.matching.Regex]): Vector[String] =
    mainFiles.flatMap { f =>
      val text = new String(Files.readAllBytes(f), StandardCharsets.UTF_8)
      text.linesIterator.zipWithIndex.collect {
        case (line, i) if patterns.exists(_.findFirstIn(fold(line)).isDefined) =>
          s"${repoRoot.relativize(f)}:${i + 1}: ${line.trim.take(160)}"
      }
    }

  /** The gold-label file name (`gold-labels`, `gold_labels`, `goldLabels`), not rule prose. */
  private val goldLabels = Vector("gold-labels".r)

  private val ext = "\\.(csv|tsv|jsonl|json|parquet|txt|gz)"

  /** File references only: rule prose such as "the dev split" is not a file reference. */
  private val splitFiles = Vector(
    s"(gold|labels?|pairs?|split)[-/]?(dev|test)[-a-z0-9]*$ext".r,
    s"(dev|test)[-/]?(gold|labels?|pairs?|split|half)[-a-z0-9]*$ext".r,
    "(dev|test)-split-(path|file|dir)".r,
    "split=(dev|test)".r,
    "evaluation/entity-resolution/[^\\s\"']*(dev|test)".r
  )

  private val mappingFile = Vector("review-queue-system-decisions".r, "system-decisions\\.csv".r)

  test("the scan sees every application module's src/main tree") {
    val roots = mainFiles.map(f => repoRoot.relativize(f).toString.split("/src/main/")(0)).toSet
    for m <- Vector(
        "modules/core",
        "modules/hadoop",
        "modules/entity-resolution",
        "modules/entity-resolution-llm"
      )
    do assert(roots.contains(m), s"$m not scanned; roots: $roots")
  }

  test("the folding catches every spelling of the forbidden names (scanner self-test)") {
    for s <- Vector(
        "evaluation/entity-resolution/gold-labels.csv",
        "GOLD_LABELS",
        "goldLabels",
        "GoldLabelsPath"
      )
    do assert(goldLabels.exists(_.findFirstIn(fold(s)).isDefined), s)
    for s <- Vector(
        "gold-dev.csv",
        "gold_test.csv",
        "GOLD_DEV.CSV",
        "devSplitPath",
        "split=test",
        "test-labels.csv",
        "dev-split.jsonl",
        "pairs/test.csv",
        "evaluation/entity-resolution/dev/pairs.csv"
      )
    do assert(splitFiles.exists(_.findFirstIn(fold(s)).isDefined), s)
    // Rule prose that names no file is not a split-file reference.
    for s <- Vector("dev/test split (a stable hash of this ID", "chosen on the dev split, gold")
    do assert(!splitFiles.exists(_.findFirstIn(fold(s)).isDefined), s)
    for s <- Vector("review-queue-system-decisions.csv", "REVIEW_QUEUE_SYSTEM_DECISIONS")
    do assert(mappingFile.exists(_.findFirstIn(fold(s)).isDefined), s)
  }

  test("no file under any src/main references the gold labels") {
    val h = hits(goldLabels)
    assert(h.isEmpty, h.mkString("\n"))
  }

  test("no file under any src/main references a dev or test split file of the gold set") {
    val h = hits(splitFiles)
    assert(h.isEmpty, h.mkString("\n"))
  }

  // Phase 5 Session B, repair-05 ruling 2 (D2): exactly one src/main file, the review-queue writer,
  // may name the mapping file; no src/main code may read it.
  private val mappingWriter =
    "modules/entity-resolution-llm/src/main/scala/scholarchain/entityresolutionllm/runner/ReviewFiles.scala"

  /** A reference to the mapping file: its name (folded), the writer's `MappingFile` constant, or
    * `ReviewFiles.all`, which includes it.
    */
  private def namesMapping(text: String): Boolean =
    mappingFile.exists(_.findFirstIn(fold(text)).isDefined) ||
      "\\bMappingFile\\b".r.findFirstIn(text).isDefined ||
      "\\bReviewFiles\\s*\\.\\s*all\\b".r.findFirstIn(text).isDefined

  /** A call that opens or reads file content (writes, moves, and existence checks are not reads).
    */
  private val readCall =
    ("Files\\s*\\.\\s*(read[A-Za-z]*|newBufferedReader|newInputStream|newByteChannel|lines)\\b|" +
      "Source\\s*\\.\\s*from[A-Za-z]*\\b|\\b(FileInputStream|FileReader|RandomAccessFile)\\b|" +
      "\\bFileChannel\\s*\\.\\s*open\\b").r

  /** Each read call in a src/main file, with the call's line and the two following lines (so a call
    * split over lines is judged with its argument): (relative path, line number, window).
    */
  private lazy val readWindows: Vector[(String, Int, String)] =
    mainFiles.flatMap { f =>
      val lines = new String(Files.readAllBytes(f), StandardCharsets.UTF_8).linesIterator.toVector
      lines.indices.collect {
        case i if readCall.findFirstIn(lines(i)).isDefined =>
          (repoRoot.relativize(f).toString, i + 1, lines.slice(i, i + 3).mkString("\n"))
      }
    }

  test("mapping-file scanner self-test: references and reads are recognised") {
    for s <- Vector(
        "review-queue-system-decisions.csv",
        "REVIEW_QUEUE_SYSTEM_DECISIONS",
        "Files.readString(dir.resolve(MappingFile))",
        "ReviewFiles.all(dir).map(Files.readString(_))"
      )
    do assert(namesMapping(s), s)
    for s <- Vector("review-queue.csv", "ManifestFile", "MappingHeader", "allFiles")
    do assert(!namesMapping(s), s)
    for s <- Vector(
        "Files.readString(p)",
        "Files.readAllLines(p)",
        "Files.newBufferedReader(p)",
        "Files.newInputStream(p)",
        "Files.lines(p)",
        "scala.io.Source.fromFile(p.toString)",
        "new java.io.FileInputStream(f)",
        "new FileReader(f)"
      )
    do assert(readCall.findFirstIn(s).isDefined, s)
    for s <- Vector(
        "Files.writeString(p, text)",
        "Files.move(tmp, p)",
        "Files.exists(p)",
        "Files.isRegularFile(p)"
      )
    do assert(readCall.findFirstIn(s).isEmpty, s)
  }

  test("only the review-queue writer names the review-queue mapping file") {
    val h = hits(mappingFile)
    val files = h.map(_.takeWhile(_ != ':')).distinct
    assert(files.forall(_ == mappingWriter), h.mkString("\n"))
    val constantUsers = mainFiles.filter { f =>
      "\\bMappingFile\\b".r
        .findFirstIn(new String(Files.readAllBytes(f), StandardCharsets.UTF_8))
        .isDefined
    }
    assert(
      constantUsers.forall(f => repoRoot.relativize(f).toString == mappingWriter),
      s"MappingFile used outside the writer: ${constantUsers.map(repoRoot.relativize)}"
    )
  }

  test("no src/main code reads the review-queue mapping file") {
    val reads = readWindows.collect {
      case (p, n, w) if namesMapping(w) => s"$p:$n: ${w.linesIterator.next().trim.take(160)}"
    }
    assert(reads.isEmpty, reads.mkString("\n"))
    // In the writer, every read call reads the manifest, never the mapping file.
    val writerReads = readWindows.filter(_._1 == mappingWriter)
    for (p, n, w) <- writerReads do
      assert(w.contains("ManifestFile"), s"$p:$n reads something other than the manifest:\n$w")
  }
