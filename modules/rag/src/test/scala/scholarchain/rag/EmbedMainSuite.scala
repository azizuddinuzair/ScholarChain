package scholarchain.rag

import java.nio.file.{Files, Path}

import scala.collection.mutable.ArrayBuffer

import scholarchain.core.config.*
import scholarchain.core.embedding.*
import scholarchain.core.semantic.FactFilesLayout
import scholarchain.core.storage.{BucketRole, S3Location}
import scholarchain.rag.RagFixtures.*
import scholarchain.rag.embedding.EmbedMain
import scholarchain.storage.embedding.{
  EmbeddingRunLayout,
  RunnerClock,
  SemanticTextObject,
  SpendLedger
}
import scholarchain.storage.objectstore.LocalObjectBackend
import scholarchain.storage.vector.LocalVectorBackend

/** EmbedMain wiring: argument refusals (no paid path without an explicit cap), a dry run that never
  * builds an embedder and writes nothing, and full fake-provider runs that write texts and vectors
  * to the local stores, stop at the cap, and resume without re-embedding.
  */
class EmbedMainSuite extends munit.FunSuite:
  private val tmp = FunFixture[Path](_ => tempDir("sc-rag-embedmain"), deleteTree)

  /** A virtual clock (no real sleeping) for the throttle and retries. */
  final class VirtualClock extends RunnerClock:
    var now = 1_795_000_000_000L
    def nowMs(): Long = now
    def sleep(ms: Long): Unit = now += ms

  /** A factory that counts its calls and records every embedding request. */
  final class CountingFactory:
    var calls = 0
    val requests = ArrayBuffer.empty[(Vector[String], EmbeddingInputType)]
    val factory: EmbedMain.EmbedderFactory = (c, env) =>
      calls += 1
      EmbedMain.defaultFactory(c, env).map { inner =>
        new Embedder:
          def embeddingModelVersion: String = inner.embeddingModelVersion
          def dimension: Int = inner.dimension
          def embed(t: Vector[String], k: EmbeddingInputType) =
            requests += ((t, k))
            inner.embed(t, k)
      }

  private def cfg(
      root: Path,
      embedding: EmbeddingConfig = fakeEmbedding().copy(maxInputsPerRequest = 4)
  ) =
    config.copy(
      embedding = embedding,
      embeddingOutput =
        EmbeddingOutputConfig(root.resolve("out").toString, root.resolve("facts").toString)
    )

  private def exec(
      args: Seq[String],
      c: ScholarChainConfig,
      f: CountingFactory,
      env: Map[String, String] = Map.empty
  ) =
    val out = ArrayBuffer.empty[String]
    val code = EmbedMain.execute(args, c, env.get, out += _, f.factory, VirtualClock(), () => 0.5)
    (code, out.mkString("\n"))

  private def runRoot(root: Path) = root.resolve("out").resolve(FactFilesLayout.runDir(GraphRunId))

  test("arguments: --run and --smoke-queries refuse without an explicit --cap-tokens") {
    assert(EmbedMain.parseArgs(Seq("--run", "--graph-run-id", GraphRunId)).isLeft)
    assert(
      EmbedMain.parseArgs(Seq("--smoke-queries", "q.json", "--graph-run-id", GraphRunId)).isLeft
    )
    assert(
      EmbedMain.parseArgs(Seq("--run", "--graph-run-id", GraphRunId, "--cap-tokens", "0")).isLeft
    )
    assert(
      EmbedMain.parseArgs(Seq("--run", "--graph-run-id", GraphRunId, "--cap-tokens", "abc")).isLeft
    )
    assert(
      EmbedMain
        .parseArgs(Seq("--run", "--dry-run", "--graph-run-id", GraphRunId, "--cap-tokens", "5"))
        .isLeft
    )
    assert(
      EmbedMain
        .parseArgs(
          Seq("--run", "--graph-run-id", GraphRunId, "--cap-tokens", "5", "--cap-tokens", "6")
        )
        .isLeft
    )
    assert(
      EmbedMain
        .parseArgs(Seq("--run", "--graph-run-id", GraphRunId, "--cap-tokens", "5", "--force"))
        .isLeft
    )
    assert(EmbedMain.parseArgs(Seq("--dry-run")).isLeft)
    assertEquals(
      EmbedMain
        .parseArgs(Seq("--run", "--graph-run-id", GraphRunId, "--cap-tokens", "5"))
        .map(_.capTokens),
      Right(Some(5L))
    )
    assert(EmbedMain.parseArgs(Seq("--dry-run", "--graph-run-id", GraphRunId)).isRight)
    assertEquals(
      EmbedMain
        .parseArgs(Seq("--dry-run", "--samples", "2", "--graph-run-id", GraphRunId))
        .map(_.samples),
      Right(2)
    )
    assert(
      EmbedMain.parseArgs(Seq("--dry-run", "--samples", "6", "--graph-run-id", GraphRunId)).isLeft
    )
    assert(
      EmbedMain
        .parseArgs(
          Seq("--dry-run", "--samples", "1", "--samples", "1", "--graph-run-id", GraphRunId)
        )
        .isLeft
    )
    assert(
      EmbedMain
        .parseArgs(
          Seq("--run", "--samples", "1", "--graph-run-id", GraphRunId, "--cap-tokens", "5")
        )
        .isLeft
    )
  }

  tmp.test("--run with a cap above the configured tokenCap is refused before any embedder exists") {
    root =>
      writeFactFiles(root.resolve("facts"), corpus)
      val f = CountingFactory()
      val cap = (config.embedding.tokenCap + 1).toString
      val (code, out) = exec(
        Seq("--run", "--graph-run-id", GraphRunId, "--cap-tokens", cap, "--rag-bucket", Bucket),
        cfg(root),
        f
      )
      assertEquals(code, 2, out)
      assert(out.contains("exceeds the configured embedding.tokenCap"), out)
      assertEquals(f.calls, 0)
  }

  tmp.test("every mode refuses without a RAG bucket name") { root =>
    writeFactFiles(root.resolve("facts"), corpus)
    val f = CountingFactory()
    val (code, out) = exec(Seq("--dry-run", "--graph-run-id", GraphRunId), cfg(root), f)
    assertEquals(code, 2, out)
    assert(out.contains("no RAG bucket name"), out)
  }

  tmp.test(
    "the dry run builds no embedder, writes nothing, and reports every index and the total"
  ) { root =>
    writeFactFiles(root.resolve("facts"), corpus)
    val f = CountingFactory()
    // The Voyage provider with no key in the environment: a dry run must still work.
    val (code, out) = exec(
      Seq("--dry-run", "--samples", "1", "--graph-run-id", GraphRunId, "--rag-bucket", Bucket),
      cfg(root, config.embedding),
      f
    )
    assertEquals(code, 0, out)
    assertEquals(f.calls, 0)
    // One sample per document type plus the first profile with uncertain identity.
    assertEquals(out.linesIterator.count(_.startsWith("--- sample ")), 6, out)
    assert(
      out.contains("Identity: not fully resolved; this name may cover more than one person"),
      out
    )
    assert(!Files.exists(root.resolve("out")), "the dry run wrote to the output root")
    val json = ujson.read(
      out.linesIterator.dropWhile(!_.startsWith("{")).takeWhile(_ != "}").mkString("\n") + "\n}"
    )
    val total = json("dryRun")("total")
    assertEquals(total("documents").num.toLong, corpus.size.toLong)
    assertEquals(total("pendingDocuments").num.toLong, corpus.size.toLong)
    assert(total("conservativeTokens").num >= total("typicalTokens").num)
    assertEquals(json("dryRun")("perIndex").arr.size, 5)
    assertEquals(json("dryRun")("embeddingModelVersion").str, "voyage-4/1024/float")
    assertEquals(json("rendering")("numberAudit")("documentsWithUnsupportedNumbers").num, 0.0)
    assert(out.contains("index | documents | already embedded"), out)
    assert(out.linesIterator.exists(_.startsWith("total | ")), out)
  }

  tmp.test("--run with the Voyage provider and no key refuses to start and makes no request") {
    root =>
      writeFactFiles(root.resolve("facts"), corpus)
      val f = CountingFactory()
      val (code, out) =
        exec(
          Seq(
            "--run",
            "--graph-run-id",
            GraphRunId,
            "--cap-tokens",
            "1000",
            "--rag-bucket",
            Bucket
          ),
          cfg(root, config.embedding),
          f
        )
      assertEquals(code, 2, out)
      assert(out.contains("SCHOLARCHAIN_VOYAGE_API_KEY is not set"), out)
      assertEquals(f.requests.size, 0)
      assertEquals(f.calls, 1)
  }

  tmp.test(
    "a fake-provider run writes every text and vector; each textS3Uri resolves to its text"
  ) { root =>
    writeFactFiles(root.resolve("facts"), corpus)
    val f = CountingFactory()
    val c = cfg(root)
    val (code, out) = exec(
      Seq("--run", "--graph-run-id", GraphRunId, "--cap-tokens", "100000", "--rag-bucket", Bucket),
      c,
      f
    )
    assertEquals(code, 0, out)
    assert(f.requests.forall((t, k) => t.size <= 4 && k == EmbeddingInputType.DOCUMENT))
    assertEquals(f.requests.map(_._1.size).sum, corpus.size)
    val layout = EmbeddingRunLayout(runRoot(root))
    val (objects, _) = LocalObjectBackend.store(layout.objectStoreRoot, config.storage.retry)
    val (_, backend) = LocalVectorBackend.store(
      layout.vectorStoreRoot,
      config.storage.s3Vectors,
      c.embedding.dimension,
      config.storage.retry
    )
    val idx = names.all
    assertEquals(idx.map(backend.size).sum, corpus.size)
    idx.foreach { ix =>
      val metaFile = layout.vectorStoreRoot.resolve(ix).resolve("metadata.jsonl")
      if Files.exists(metaFile) then
        Files.readAllLines(metaFile).forEach { line =>
          val m = ujson.read(line)("metadata")
          val uri = m("textS3Uri").str
          assert(uri.startsWith(s"s3://$Bucket/texts/$ix/run_id=$GraphHex/"), uri)
          val obj = objects
            .get(S3Location(BucketRole.RAG, uri.stripPrefix(s"s3://$Bucket/")))
            .toOption
            .flatten
            .get
          val text =
            SemanticTextObject.decode(IArray.genericWrapArray(obj.bytes).toArray).toOption.get
          assertEquals(scholarchain.core.ids.TextHash.of(text), m("textHash").str)
          assertEquals(m("embeddingModelVersion").str, c.embedding.embeddingModelVersion)
          assert(m.obj.values.forall(_.str.length <= 256))
        }
    }
    val ledger = SpendLedger.read(layout.spendLedgerPath).toOption.get
    assertEquals(ledger.size, f.requests.size)
    // A second run finds every key stored and makes no request.
    val before = f.requests.size
    val (code2, out2) = exec(
      Seq("--run", "--graph-run-id", GraphRunId, "--cap-tokens", "100000", "--rag-bucket", Bucket),
      c,
      f
    )
    assertEquals(code2, 0, out2)
    assertEquals(f.requests.size, before)
  }

  tmp.test("a run stopped at the cap resumes without re-embedding finished documents") { root =>
    writeFactFiles(root.resolve("facts"), corpus)
    val f = CountingFactory()
    val c = cfg(root)
    // A cap that admits the first request (four researcher profiles) but not the whole corpus.
    val set =
      scholarchain.rag.semantic.FactFileSet.open(root.resolve("facts"), GraphRunId).toOption.get
    val docs = scholarchain.rag.semantic
      .FactFileDocumentSource(
        set,
        names,
        c.embedding.embeddingModelVersion,
        c.embedding.maxRenderedTextChars,
        false
      )
      .withDocuments(_.toVector)
    def est(ds: Seq[scholarchain.core.semantic.SemanticDocument]) =
      ds.map(d => c.embedding.estimate.conservativeTokens(d.renderedText.length.toLong)).sum
    val cap = est(docs.take(4)) + 10
    assert(cap < est(docs) / 2, s"$cap")
    val (code, out) = exec(
      Seq(
        "--run",
        "--graph-run-id",
        GraphRunId,
        "--cap-tokens",
        cap.toString,
        "--rag-bucket",
        Bucket
      ),
      c,
      f
    )
    assertEquals(code, 3, out)
    val firstTexts = f.requests.flatMap(_._1).toSet
    assert(firstTexts.nonEmpty && firstTexts.size < corpus.size, s"${firstTexts.size}")
    val ledger1 = SpendLedger.read(EmbeddingRunLayout(runRoot(root)).spendLedgerPath).toOption.get
    assert(ledger1.last.cumulativeTokens <= cap)
    val n = f.requests.size
    val (code2, out2) = exec(
      Seq("--run", "--graph-run-id", GraphRunId, "--cap-tokens", "100000", "--rag-bucket", Bucket),
      c,
      f
    )
    assertEquals(code2, 0, out2)
    val secondTexts = f.requests.drop(n).flatMap(_._1)
    assertEquals(secondTexts.toSet.intersect(firstTexts), Set.empty[String])
    assertEquals(firstTexts.size + secondTexts.size, corpus.size)
  }

  tmp.test("smoke queries embed with input type query, keep their own ledger, and report hits") {
    root =>
      writeFactFiles(root.resolve("facts"), corpus)
      val f = CountingFactory()
      val c = cfg(root, fakeEmbedding().copy(maxInputsPerRequest = 16))
      exec(
        Seq(
          "--run",
          "--graph-run-id",
          GraphRunId,
          "--cap-tokens",
          "100000",
          "--rag-bucket",
          Bucket
        ),
        c,
        f
      )
      val runLedgerBefore =
        SpendLedger.read(EmbeddingRunLayout(runRoot(root)).spendLedgerPath).toOption.get
      // The fake embedder maps equal texts to equal vectors, so querying with a document's own text
      // must find that document first.
      val set =
        scholarchain.rag.semantic.FactFileSet.open(root.resolve("facts"), GraphRunId).toOption.get
      val docs = scholarchain.rag.semantic
        .FactFileDocumentSource(
          set,
          names,
          c.embedding.embeddingModelVersion,
          c.embedding.maxRenderedTextChars,
          false
        )
        .withDocuments(_.toVector)
      val queries = docs
        .take(10)
        .zipWithIndex
        .map((d, i) =>
          ujson.Obj(
            "id" -> f"q$i%02d",
            "text" -> d.renderedText.take(500),
            "documentType" -> d.documentType.wireName,
            "expectedEntityId" -> d.entityId,
            "why" -> "fixture document text"
          )
        )
      val file = root.resolve("queries.json")
      Files.writeString(
        file,
        ujson.write(
          ujson.Obj(
            "schemaVersion" -> "known-answer-queries-v1",
            "graphRunId" -> GraphRunId,
            "topK" -> 5,
            "queries" -> ujson.Arr.from(queries)
          )
        )
      )
      val n = f.requests.size
      val (code, out) = exec(
        Seq(
          "--smoke-queries",
          file.toString,
          "--graph-run-id",
          GraphRunId,
          "--cap-tokens",
          "100000",
          "--rag-bucket",
          Bucket
        ),
        c,
        f
      )
      assertEquals(code, 0, out)
      assertEquals(f.requests.size, n + 1)
      assertEquals(f.requests.last._2, EmbeddingInputType.QUERY)
      val results = ujson.read(
        Files.readString(runRoot(root).resolve("smoke-queries/attempt=001/results.json"))
      )
      // Texts cut at 500 characters may differ from the document; full-length ones must rank first.
      val full = docs.take(10).zipWithIndex.filter(_._1.renderedText.length <= 500).map(_._2)
      full.foreach(i => assertEquals(results("results")(i)("rank").num, 1.0, out))
      // The embedding run's ledger is untouched; the query request is in its own ledger.
      assertEquals(
        SpendLedger.read(EmbeddingRunLayout(runRoot(root)).spendLedgerPath).toOption.get,
        runLedgerBefore
      )
      assertEquals(
        SpendLedger
          .read(runRoot(root).resolve("smoke-queries/spend-ledger.jsonl"))
          .toOption
          .get
          .size,
        1
      )
  }
