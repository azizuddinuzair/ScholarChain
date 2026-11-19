package scholarchain.storage

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scala.collection.mutable.ArrayBuffer

import scholarchain.core.config.{EmbeddingConfig, EmbeddingProvider, EmbeddingThrottle}
import scholarchain.core.embedding.*
import scholarchain.core.ids.TextHash
import scholarchain.core.model.{Provenance, SourceRef, SourceType}
import scholarchain.core.semantic.{SemanticDocument, SemanticDocumentContract}
import scholarchain.core.storage.*
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.storage.Fixtures.*
import scholarchain.storage.embedding.*
import scholarchain.storage.objectstore.*
import scholarchain.storage.vector.*

/** The embedding batch runner with a deterministic fake embedder: request limits, the token cap
  * before and after each request, resume, collisions, retries, the throttle, ledger and manifest
  * totals, text locations, and a dry run that makes no embedding call.
  */
class EmbeddingBatchRunnerSuite extends munit.FunSuite:
  private val tmp = FunFixture[Path](
    _ => Files.createTempDirectory("sc-embedding-runner"),
    d => Files.walk(d).sorted(java.util.Comparator.reverseOrder()).forEach(Files.delete(_))
  )

  private val Dim = 8
  private val Template = "semantic-templates-v1"
  private val Bucket = "scholarchain-local-rag"
  private val names = storage.s3Vectors.indexes

  /** The configured embedding section with the fake provider, a small dimension, and small limits
    * so tests exercise packing (every other value is the versioned file's).
    */
  private val baseConfig: EmbeddingConfig = config.embedding.copy(
    provider = EmbeddingProvider.FAKE,
    dimension = Dim,
    maxInputsPerRequest = 4,
    maxTokensPerRequest = 100
  )
  private val ModelVersion = baseConfig.embeddingModelVersion

  // ---- test doubles ------------------------------------------------------------------------------

  final class VirtualClock(var now: Long = 1_795_000_000_000L) extends RunnerClock:
    val sleeps = ArrayBuffer.empty[Long]
    def nowMs(): Long = now
    def sleep(ms: Long): Unit =
      sleeps += ms
      now += ms

  /** A fake embedder over [[HashingEmbedder]] that records each request (texts and clock time) and
    * can be scripted to fail.
    */
  final class RecordingEmbedder(
      clock: VirtualClock,
      script: Int => Option[EmbeddingFailure] = _ => None
  ) extends Embedder:
    private val inner = HashingEmbedder(ModelVersion, Dim, 4)
    val requests = ArrayBuffer.empty[(Long, Vector[String], EmbeddingInputType)]
    val tokens = ArrayBuffer.empty[Long]
    def embeddingModelVersion: String = inner.embeddingModelVersion
    def dimension: Int = inner.dimension
    def embed(
        texts: Vector[String],
        t: EmbeddingInputType
    ): Either[EmbeddingFailure, EmbeddingBatch] =
      val n = requests.size
      requests += ((clock.now, texts, t))
      clock.now += 50 // provider latency
      script(n) match
        case Some(f) => Left(f)
        case None    =>
          val r = inner.embed(texts, t)
          r.foreach(b => tokens += b.totalTokens)
          r

  private def researcher(i: Int) = "sc:researcher:sc-id-v1:" + Digests.sha256Hex(s"researcher-$i")
  private def work(i: Int) = s"doi:10.5555/scholarchain.test.${"%04d".format(i)}"

  private def doc(
      i: Int,
      t: VectorDocumentType = VectorDocumentType.RESEARCHER_PROFILE,
      text: String = "",
      model: String = ModelVersion
  ): SemanticDocument =
    val entity = if t == VectorDocumentType.PAPER_ABSTRACT then work(i) else researcher(i)
    val body =
      if text.nonEmpty then text
      else s"${t.wireName} $i. " + ("Josiah Carberry wrote about provenance. " * (1 + i % 5))
    SemanticDocumentContract
      .create(
        SemanticDocumentContract.indexFor(t, names),
        t,
        entity,
        "all-years",
        SourceType.DBLP,
        Vector(entity),
        Template,
        body,
        GraphRunId,
        model,
        Provenance(
          Vector(SourceRef(SourceType.DBLP, s"homepages/$i", "2026-11-01")),
          GraphRunId,
          Some("graph-v1"),
          Some(model),
          Some(Template),
          SchemaVersions.SemanticDocument
        )
      )
      .fold(es => fail(es.map(_.message).mkString("; ")), identity)

  private val corpus: Vector[SemanticDocument] =
    (0 until 13).map(doc(_)).toVector ++
      (0 until 6).map(doc(_, VectorDocumentType.PAPER_ABSTRACT)).toVector

  private final case class World(
      dir: Path,
      objects: ObjectStore,
      objectBackend: LocalObjectBackend,
      vectors: CheckedVectorStore,
      vectorBackend: LocalVectorBackend,
      clock: VirtualClock
  ):
    val layout: EmbeddingRunLayout = EmbeddingRunLayout(dir.resolve("run"))
    def spec(cap: Long = baseConfig.tokenCap): EmbeddingRunSpec =
      EmbeddingRunSpec(GraphRunId, Sha, Template, Bucket, cap, layout)
    def runner(cfg: EmbeddingConfig = baseConfig): EmbeddingBatchRunner =
      EmbeddingBatchRunner(
        cfg,
        names,
        objects,
        vectors,
        storage.s3Vectors.batchSize,
        clock,
        () => 0.5
      )

  /** Local stores under the run layout, reopened from disk each time (as a new process would). */
  private def world(dir: Path, clock: VirtualClock = VirtualClock()): World =
    val layout = EmbeddingRunLayout(dir.resolve("run"))
    val (o, ob) = LocalObjectBackend.store(layout.objectStoreRoot, storage.retry)
    val (v, vb) =
      LocalVectorBackend.store(layout.vectorStoreRoot, storage.s3Vectors, Dim, storage.retry)
    World(dir, o, ob, v, vb, clock)

  private def conservative(d: SemanticDocument) =
    baseConfig.estimate.conservativeTokens(d.renderedText.length.toLong)

  private def ok[A](e: Either[EmbeddingRunError, A]): A = e.fold(err => fail(err.message), identity)

  // ---- tests -------------------------------------------------------------------------------------

  tmp.test("requests never exceed the input and token limits and never mix indexes") { dir =>
    val w = world(dir)
    val e = RecordingEmbedder(w.clock)
    val r = ok(w.runner().run(w.spec(), DocumentSource.of(corpus), e))
    assertEquals(r.status, EmbeddingRunStatus.COMPLETED, r.problems)
    assert(e.requests.size > 2)
    val byText = corpus.map(d => d.renderedText -> d).toMap
    e.requests.foreach { (_, texts, t) =>
      assertEquals(t, EmbeddingInputType.DOCUMENT)
      assert(texts.size <= baseConfig.maxInputsPerRequest, texts.size)
      val ds = texts.map(byText)
      assert(ds.map(conservative).sum <= baseConfig.maxTokensPerRequest)
      assertEquals(ds.map(_.index).distinct.size, 1)
    }
    assert(e.tokens.forall(_ <= baseConfig.maxTokensPerRequest))
    assertEquals(e.requests.flatMap(_._2).sorted.toVector, corpus.map(_.renderedText).sorted)
    assertEquals(r.embedded, corpus.size.toLong)
    assertEquals(w.vectorBackend.size(names.researcherProfile), 13)
    assertEquals(w.vectorBackend.size(names.paperAbstract), 6)
  }

  tmp.test("the cap stops the run before it is exceeded; a rerun resumes without re-embedding") {
    dir =>
      val w = world(dir)
      val e1 = RecordingEmbedder(w.clock)
      val total = corpus.map(conservative).sum
      val cap = total / 2
      val r1 = ok(w.runner().run(w.spec(cap), DocumentSource.of(corpus), e1))
      assertEquals(r1.status, EmbeddingRunStatus.STOPPED_AT_CAP)
      assert(r1.problems.exists(_.contains("resumable")), r1.problems)
      assert(r1.manifest.get.totalTokens <= cap)
      assert(r1.embedded > 0 && r1.embedded < corpus.size)
      // Before each request the conservative estimate had to fit under the cap.
      val ledger1 = SpendLedger.read(w.layout.spendLedgerPath).toOption.get
      assert(ledger1.last.cumulativeTokens <= cap)
      assert(ledger1.forall(_.outcome == EmbeddingRequestOutcome.SUCCEEDED))

      // A new process: stores reopened from disk, a larger cap.
      val w2 = world(dir, w.clock)
      val e2 = RecordingEmbedder(w2.clock)
      val r2 = ok(w2.runner().run(w2.spec(), DocumentSource.of(corpus), e2))
      assertEquals(r2.status, EmbeddingRunStatus.COMPLETED, r2.problems)
      assertEquals(r2.attempt, 2)
      val first = e1.requests.flatMap(_._2).toSet
      val second = e2.requests.flatMap(_._2).toVector
      assert(second.forall(t => !first.contains(t)), "no finished document is embedded again")
      assertEquals(first.size + second.size, corpus.size)
      val m = r2.manifest.get
      assertEquals(m.inputCounts.map(c => c.alreadyEmbedded + c.embedded).sum, corpus.size.toLong)
      assertEquals(
        m.inputCounts.map(_.alreadyEmbedded).sum,
        0L,
        "earlier invocations are this run's"
      )
      assertEquals(m.startedAt, r1.manifest.get.startedAt)
      val ledger = SpendLedger.read(w.layout.spendLedgerPath).toOption.get
      assertEquals(
        EmbeddingRecords.validateLedger(
          ledger,
          baseConfig.freeAllowanceTokens,
          baseConfig.pricePerMillionTokensUsd
        ),
        Vector.empty
      )
      assertEquals(EmbeddingRecords.manifestAgreesWithLedger(m, ledger), Vector.empty)
      assertEquals(m.totalTokens, (e1.tokens ++ e2.tokens).sum)

      // A third run has nothing left to do and makes no request.
      val e3 = RecordingEmbedder(w.clock)
      val r3 = ok(world(dir, w.clock).runner().run(w.spec(), DocumentSource.of(corpus), e3))
      assertEquals((r3.status, e3.requests.size, r3.attempt), (EmbeddingRunStatus.COMPLETED, 0, 3))
  }

  tmp.test("after a response the usage-reported tokens are checked against the cap") { dir =>
    val w = world(dir)
    // An embedder that reports more tokens than the conservative estimate.
    val greedy = new Embedder:
      private val inner = HashingEmbedder(ModelVersion, Dim, 4)
      def embeddingModelVersion: String = ModelVersion
      def dimension: Int = Dim
      def embed(texts: Vector[String], t: EmbeddingInputType) =
        inner.embed(texts, t).map(b => b.copy(totalTokens = 1000L))
    val r = ok(w.runner().run(w.spec(1500L), DocumentSource.of(corpus), greedy))
    assertEquals(r.status, EmbeddingRunStatus.STOPPED_AT_CAP)
    assertEquals(r.requests, 2L, "the second response passes the cap and stops the run")
    assert(r.problems.exists(_.contains("passed the cap")), r.problems)
    assertEquals(r.manifest, None, "a manifest over its cap is never written")
    assertEquals(
      SpendLedger.read(w.layout.spendLedgerPath).map(_.last.cumulativeTokens),
      Right(2000L)
    )
    // Already above the cap: a rerun with the same cap is refused before any request.
    assert(
      world(dir, w.clock).runner().run(w.spec(1500L), DocumentSource.of(corpus), greedy).isLeft
    )
  }

  tmp.test(
    "a changed text under an existing vector key is impossible; a forged collision is refused"
  ) { dir =>
    val w = world(dir)
    val d = corpus.head
    val changed = d.copy(renderedText = d.renderedText + " changed")
    assert(SemanticDocumentContract.validate(changed).nonEmpty, "the key includes the text hash")
    val e = RecordingEmbedder(w.clock)
    val refused = w.runner().run(w.spec(), DocumentSource.of(Vector(changed)), e)
    assert(refused.left.exists(_.message.contains("textHash")), refused)
    val rehashed = doc(0, text = d.renderedText + " changed")
    assertNotEquals(rehashed.vectorKey, d.vectorKey)

    // Another writer planted a vector under d's key whose metadata names a different text.
    val forged = SemanticDocumentContract
      .vectorMetadata(d, Bucket, OtherRunId)
      .toOption
      .get
      .copy(textHash = TextHash.of("other text"))
    w.vectorBackend.put(
      d.index,
      Vector(RawVector(d.vectorKey, Vector.fill(Dim)(0.1f), VectorMetadataCodec.toMap(forged)))
    )
    val r = w.runner().run(w.spec(), DocumentSource.of(corpus), e)
    assert(r.left.exists(_.message.contains("collision")), r)
    assertEquals(e.requests.size, 0)
  }

  tmp.test("a different object at a text key is a Conflict: the vector is not written") { dir =>
    val w = world(dir)
    val d = corpus.head
    val loc = SemanticDocumentContract.textLocation(d).toOption.get
    w.objects.put(
      loc,
      "forged".getBytes(StandardCharsets.UTF_8),
      ObjectProvenance(GraphRunId, Template, "x")
    )
    val e = RecordingEmbedder(w.clock)
    val r = ok(w.runner().run(w.spec(), DocumentSource.of(corpus), e))
    assertEquals(r.status, EmbeddingRunStatus.STOPPED_ON_FAILURE)
    assertEquals(r.textReport.conflicts, 1L)
    assert(!w.vectorBackend.contains(d.index, d.vectorKey))
    assert(r.failedDocuments > 0)
    assertEquals(r.manifest.get.inputCounts.map(_.failed).sum, r.failedDocuments)
  }

  tmp.test(
    "transient failures are retried with backoff and Retry-After; permanent ones stop and are recorded"
  ) { dir =>
    val w = world(dir)
    val e = RecordingEmbedder(
      w.clock,
      {
        case 0 => Some(EmbeddingFailure.Transient("HTTP 429", None))
        case 1 => Some(EmbeddingFailure.Transient("HTTP 503", Some(7000L)))
        case _ => None
      }
    )
    val r = ok(w.runner().run(w.spec(), DocumentSource.of(corpus), e))
    assertEquals(r.status, EmbeddingRunStatus.COMPLETED, r.problems)
    assertEquals((r.retries, r.failures), (2L, 2L))
    // Retry 1: full jitter of min(20 s, 500 ms) at draw 0.5; retry 2: the Retry-After hint wins.
    assert(w.clock.sleeps.contains(250L), w.clock.sleeps)
    assert(w.clock.sleeps.contains(7000L), w.clock.sleeps)
    val lines = SpendLedger.read(w.layout.spendLedgerPath).toOption.get
    assertEquals(
      lines.take(3).map(l => (l.attempt, l.outcome)),
      Vector(
        (1, EmbeddingRequestOutcome.TRANSIENT_FAILURE),
        (2, EmbeddingRequestOutcome.TRANSIENT_FAILURE),
        (3, EmbeddingRequestOutcome.SUCCEEDED)
      )
    )
    assertEquals(r.manifest.get.retries, 2L)

    val w2 = world(dir.resolve("permanent"))
    val p =
      RecordingEmbedder(w2.clock, n => Option.when(n == 1)(EmbeddingFailure.Permanent("HTTP 400")))
    val pr = ok(w2.runner().run(w2.spec(), DocumentSource.of(corpus), p))
    assertEquals(pr.status, EmbeddingRunStatus.STOPPED_ON_FAILURE)
    assertEquals(p.requests.size, 2, "a permanent failure is not retried")
    assert(pr.problems.exists(_.contains("HTTP 400")))
    assertEquals(pr.failedDocuments, p.requests(1)._2.size.toLong)
    assertEquals(
      SpendLedger.read(w2.layout.spendLedgerPath).map(_.map(_.outcome).last),
      Right(EmbeddingRequestOutcome.PERMANENT_FAILURE)
    )

    val w3 = world(dir.resolve("exhausted"))
    val t = RecordingEmbedder(w3.clock, _ => Some(EmbeddingFailure.Transient("timeout", None)))
    val tr = ok(w3.runner().run(w3.spec(), DocumentSource.of(corpus), t))
    assertEquals(tr.status, EmbeddingRunStatus.STOPPED_ON_FAILURE)
    assertEquals(t.requests.size, baseConfig.retry.maxAttempts)
    assertEquals(tr.manifest.get.failures, baseConfig.retry.maxAttempts.toLong)
  }

  tmp.test("an embedder that throws, or returns a wrong vector count, is a permanent failure") {
    dir =>
      val w = world(dir)
      val short = new Embedder:
        def embeddingModelVersion: String = ModelVersion
        def dimension: Int = Dim
        def embed(texts: Vector[String], t: EmbeddingInputType) =
          Right(EmbeddingBatch(Vector(IArray.fill(Dim)(0.5f)), 3L))
      val r = ok(w.runner().run(w.spec(), DocumentSource.of(corpus), short))
      assertEquals(r.status, EmbeddingRunStatus.STOPPED_ON_FAILURE)
      assert(r.problems.exists(_.contains("vectors for")), r.problems)
      assertEquals(w.vectorBackend.size(names.researcherProfile), 0)
  }

  tmp.test("the throttle keeps every 60-second window within the configured requests per minute") {
    dir =>
      val w = world(dir)
      val cfg =
        baseConfig.copy(throttle = EmbeddingThrottle(2, baseConfig.throttle.tokensPerMinute))
      val e = RecordingEmbedder(w.clock)
      val r = ok(w.runner(cfg).run(w.spec(), DocumentSource.of(corpus), e))
      assertEquals(r.status, EmbeddingRunStatus.COMPLETED)
      val times = e.requests.map(_._1).toVector
      times.foreach(t => assert(times.count(x => x >= t && x < t + 60000L) <= 2, times))
      assert(r.throttleWaitMs > 0L)
      val tokenCfg = baseConfig.copy(throttle = EmbeddingThrottle(500, 100L))
      val w2 = world(dir.resolve("tokens"))
      val e2 = RecordingEmbedder(w2.clock)
      ok(w2.runner(tokenCfg).run(w2.spec(), DocumentSource.of(corpus), e2))
      // Usage-reported tokens per request, at its send time: never more than 100 in any window.
      val sent = e2.requests.map(_._1).toVector.zip(e2.tokens.toVector)
      assertEquals(sent.size, e2.requests.size)
      sent.foreach((t, _) =>
        assert(sent.filter((x, _) => x >= t && x < t + 60000L).map(_._2).sum <= 100L, sent)
      )
  }

  tmp.test("ledger and manifest totals equal the sum of the requests; RunLedger rows are written") {
    dir =>
      val w = world(dir)
      val e = RecordingEmbedder(w.clock)
      val r = ok(w.runner().run(w.spec(), DocumentSource.of(corpus), e))
      val lines = SpendLedger.read(w.layout.spendLedgerPath).toOption.get
      assertEquals(lines.size, e.requests.size)
      assertEquals(lines.map(_.tokens), e.tokens.toVector)
      assertEquals(lines.map(_.documents), e.requests.map(_._2.size).toVector)
      val m = Wire
        .decode[EmbeddingRunManifest](Files.readString(r.manifestPath.get))
        .fold(es => fail(es.map(_.message).mkString("; ")), identity)
      assertEquals(m, r.manifest.get)
      assertEquals((m.requests, m.totalTokens), (e.requests.size.toLong, e.tokens.sum))
      assertEquals(m.estimatedTokens, corpus.map(conservative).sum)
      assertEquals(m.embeddingModelVersion, ModelVersion)
      assertEquals(m.actualDollars, 0.0)
      assertEquals(r.manifestSha256.get, Digests.sha256Hex(Files.readAllBytes(r.manifestPath.get)))
      val rows =
        Files.readAllLines(r.runLedgerPath.get).toArray.toVector.map(l => ujson.read(l.toString))
      assertEquals(
        rows.map(_("entryKey").str),
        Vector("manifest", "step#001", "load#s3", "load#s3_vectors")
      )
      assert(rows.forall(_("runId").str == r.embeddingRunId))
      assertEquals(rows(3)("itemCount").num.toLong, corpus.size.toLong)
      assertEquals(r.runLedger.flatMap(RunLedgerItem.validate), Vector.empty)
      // Manifests are never overwritten: the attempt directory exists, a fresh one is used next time.
      assert(Files.isDirectory(w.layout.attemptDir(1)))
  }

  tmp.test("every vector's textS3Uri resolves to its text in the local object store") { dir =>
    val w = world(dir)
    ok(w.runner().run(w.spec(), DocumentSource.of(corpus), RecordingEmbedder(w.clock)))
    corpus.foreach { d =>
      val m = w.vectors.getMetadata(d.index, Vector(d.vectorKey)).toOption.get(d.vectorKey)
      assertEquals(
        m.runId,
        w.runner().dryRun(w.spec(), DocumentSource.of(corpus)).toOption.get.embeddingRunId
      )
      assert(m.textS3Uri.startsWith(s"s3://$Bucket/texts/${d.index}/run_id=$GraphHex/"))
      val key = m.textS3Uri.stripPrefix(s"s3://$Bucket/")
      val obj = w.objects.get(S3Location(BucketRole.RAG, key)).toOption.flatten.get
      assertEquals(SemanticTextObject.decode(obj.byteArray), Right(d.renderedText))
      assertEquals(TextHash.of(d.renderedText), m.textHash)
      assertEquals(obj.provenance.runId, GraphRunId)
      assert(m.all.forall(_._2.length <= VectorMetadataContract.MaxMetadataStringChars))
    }
    assert(
      Files.isRegularFile(
        w.layout.objectStoreRoot
          .resolve("rag")
          .resolve(SemanticDocumentContract.textLocation(corpus.head).toOption.get.key)
      )
    )
  }

  tmp.test("the dry run makes zero embedding calls, writes nothing, and predicts the run") { dir =>
    val w = world(dir)
    val report = ok(w.runner().dryRun(w.spec(), DocumentSource.of(corpus)))
    assert(!Files.exists(w.layout.root), "a dry run writes nothing")
    val rp = report.perIndex.find(_.index == names.researcherProfile).get
    val researchers = corpus.filter(_.index == names.researcherProfile)
    assertEquals(rp.documents, 13L)
    assertEquals(rp.pendingCharacters, researchers.map(_.renderedText.length.toLong).sum)
    assertEquals(rp.conservativeTokens, researchers.map(conservative).sum)
    assertEquals(
      rp.typicalTokens,
      researchers.map(d => baseConfig.estimate.typicalTokens(d.renderedText.length.toLong)).sum
    )
    assert(rp.conservativeTokens >= rp.typicalTokens)
    assertEquals(report.total.documents, corpus.size.toLong)
    assertEquals(report.total.conservativeDollars, 0.0)
    assert(report.conservativeFitsCap)
    assertEquals(report.toJson("total")("documents").num.toLong, corpus.size.toLong)
    // The run packs exactly as predicted.
    val e = RecordingEmbedder(w.clock)
    ok(w.runner().run(w.spec(), DocumentSource.of(corpus), e))
    assertEquals(report.total.requests, e.requests.size.toLong)
    // After the run, nothing is pending.
    val after = ok(w.runner().dryRun(w.spec(), DocumentSource.of(corpus)))
    assertEquals(
      (after.total.pendingDocuments, after.total.alreadyEmbedded, after.total.requests),
      (0L, corpus.size.toLong, 0L)
    )
    assertEquals(after.tokensAlreadySpent, e.tokens.sum)
    // Duration at the throttle and dollars beyond the free allowance.
    val tiny =
      baseConfig.copy(freeAllowanceTokens = 0L, pricePerMillionTokensUsd = 1_000_000.0 / 1000.0)
    val fresh = world(dir.resolve("fresh"))
    val priced = ok(
      EmbeddingBatchRunner(tiny, names, fresh.objects, fresh.vectors, 500, w.clock, () => 0.5)
        .dryRun(
          EmbeddingRunSpec(
            GraphRunId,
            Sha,
            Template,
            Bucket,
            1000L,
            EmbeddingRunLayout(dir.resolve("fresh"))
          ),
          DocumentSource.of(corpus)
        )
    )
    assert(priced.total.conservativeTokens > 0L && priced.total.requests > 0L)
    assertEqualsDouble(
      priced.total.conservativeDollars,
      priced.total.conservativeTokens / 1000.0,
      1e-9
    )
    assertEqualsDouble(
      priced.total.conservativeSeconds,
      60.0 * math.max(
        priced.total.requests / 500.0,
        priced.total.conservativeTokens / tiny.throttle.tokensPerMinute.toDouble
      ),
      1e-9
    )
  }

  tmp.test(
    "refusals before any request: invalid documents, duplicates, a cap above the configured cap, a foreign ledger"
  ) { dir =>
    val w = world(dir)
    val e = RecordingEmbedder(w.clock)
    val long = doc(99, text = "x" * (baseConfig.maxRenderedTextChars + 1))
    assert(
      w.runner()
        .run(w.spec(), DocumentSource.of(corpus :+ long), e)
        .left
        .exists(_.message.contains("at most"))
    )
    assert(
      w.runner()
        .run(w.spec(), DocumentSource.of(corpus :+ corpus.head), e)
        .left
        .exists(_.message.contains("repeated"))
    )
    val otherModel = doc(1, model = "fake:other/8/float")
    assert(w.runner().run(w.spec(), DocumentSource.of(Vector(otherModel)), e).isLeft)
    assert(w.runner().run(w.spec(baseConfig.tokenCap + 1), DocumentSource.of(corpus), e).isLeft)
    assert(w.runner().run(w.spec(0L), DocumentSource.of(corpus), e).isLeft)
    assert(
      w.runner()
        .run(w.spec().copy(templateVersion = "semantic-templates-v2"), DocumentSource.of(corpus), e)
        .isLeft
    )
    val wrongDim = HashingEmbedder(ModelVersion, Dim + 1, 4)
    assert(w.runner().run(w.spec(), DocumentSource.of(corpus), wrongDim).isLeft)
    assertEquals(e.requests.size, 0)
    // A ledger of another embedding run in the same root is refused.
    ok(w.runner().run(w.spec(), DocumentSource.of(corpus.take(2)), e))
    val other = w.spec().copy(factFilesManifestSha256 = "b" * 64)
    assert(
      w.runner().run(other, DocumentSource.of(corpus), e).left.exists(_.message.contains("another"))
    )
  }
