package scholarchain.rag

import java.nio.file.Path

import scholarchain.core.embedding.*
import scholarchain.core.semantic.SemanticDocument
import scholarchain.core.storage.VectorDocumentType
import scholarchain.rag.RagFixtures.*
import scholarchain.rag.semantic.*
import scholarchain.storage.embedding.*
import scholarchain.storage.objectstore.LocalObjectBackend
import scholarchain.storage.vector.LocalVectorBackend

/** Retrieval smoke tests on the fixture with the deterministic fake embedder and the local stores:
  * self-retrieval, documentType and windowId filters, the top-K bound, and the semantic-context
  * record Phase 9 receives.
  */
class RetrievalSmokeSuite extends munit.FunSuite:
  private val Dim = 16
  private val ec = fakeEmbedding(Dim)

  /** Counts embedding calls so tests can show a refusal happened before any call. */
  final class Counting(inner: Embedder) extends Embedder:
    var calls = 0
    def embeddingModelVersion: String = inner.embeddingModelVersion
    def dimension: Int = inner.dimension
    def embed(t: Vector[String], k: EmbeddingInputType) =
      calls += 1
      inner.embed(t, k)

  private def docOf(row: FactRow): SemanticDocument =
    val r = SemanticTemplates.render(row, ec.maxRenderedTextChars).fold(e => fail(e), identity)
    FactFileDocumentSource
      .document(row, r, names, ec.embeddingModelVersion, GraphRunId)
      .fold(e => fail(e.mkString), identity)

  /** The all-years corpus plus dated-window researcher and paper documents. */
  private lazy val docs: Vector[SemanticDocument] =
    corpus.map(docOf) ++ Vector(
      FactRow.Researcher(researcher("Ada Lovelace", windowId = Dated, window = DatedWindow)),
      FactRow.Researcher(researcher("Wei Zhang", windowId = Dated, window = DatedWindow)),
      FactRow.Paper(
        paper(1, "Graph Methods for Coauthorship Networks", windowId = Dated, window = DatedWindow)
      )
    ).map(docOf)

  private val stores = FunFixture[(Path, SemanticRetriever, Counting)](
    _ =>
      val root = tempDir("sc-rag-retrieval")
      val layout = EmbeddingRunLayout(root)
      val (objects, _) = LocalObjectBackend.store(layout.objectStoreRoot, config.storage.retry)
      val (vectors, _) =
        LocalVectorBackend.store(
          layout.vectorStoreRoot,
          config.storage.s3Vectors,
          Dim,
          config.storage.retry
        )
      val runner =
        EmbeddingBatchRunner(ec, names, objects, vectors, 500, RunnerClock.system, () => 0.5)
      val embedder = HashingEmbedder(ec.embeddingModelVersion, Dim, 4)
      val spec = EmbeddingRunSpec(
        GraphRunId,
        sha("manifest"),
        SemanticTemplates.Version,
        Bucket,
        1_000_000L,
        layout
      )
      val result =
        runner.run(spec, DocumentSource.of(docs), embedder).fold(e => fail(e.message), identity)
      assertEquals(result.status, EmbeddingRunStatus.COMPLETED)
      val counting = Counting(embedder)
      val retriever = SemanticRetriever(
        counting,
        vectors,
        objects,
        names,
        Bucket,
        config.storage.s3Vectors.maxTopK,
        2000
      )
      (root, retriever, counting)
    ,
    (root, _, _) => deleteTree(root)
  )

  stores.test("a researcher profile retrieves itself first") { (_, retriever, _) =>
    docs.filter(_.documentType == VectorDocumentType.RESEARCHER_PROFILE).foreach { d =>
      val hits = retriever
        .retrieve(d.renderedText, d.documentType, 5, Map("windowId" -> d.windowId))
        .fold(e => fail(e), identity)
      assertEquals(hits.head.entityId, d.entityId)
      assertEquals(hits.head.vectorKey, d.vectorKey)
      assert(math.abs(hits.head.score - 1.0) < 1e-5, hits.head.score.toString)
      assert(hits.map(_.score) == hits.map(_.score).sorted.reverse)
    }
  }

  stores.test("the windowId filter keeps only that window") { (_, retriever, _) =>
    val ada = docs.find(d => d.windowId == Dated && d.renderedText.contains("Ada Lovelace")).get
    val dated = retriever
      .retrieve(
        ada.renderedText,
        VectorDocumentType.RESEARCHER_PROFILE,
        30,
        Map("windowId" -> Dated)
      )
      .toOption
      .get
    assertEquals(dated.size, 2)
    assert(dated.forall(_.windowId == Dated))
    assertEquals(dated.head.entityId, ada.entityId)
    val all = retriever
      .retrieve(
        ada.renderedText,
        VectorDocumentType.RESEARCHER_PROFILE,
        30,
        Map("windowId" -> AllYears)
      )
      .toOption
      .get
    assertEquals(all.size, 5)
    assert(all.forall(_.windowId == AllYears))
    assert(
      retriever
        .retrieve(
          ada.renderedText,
          VectorDocumentType.RESEARCHER_PROFILE,
          30,
          Map("windowId" -> "y1900-1901")
        )
        .toOption
        .get
        .isEmpty
    )
  }

  stores.test("the documentType filter and index selection work") { (_, retriever, _) =>
    val q = "Graph Methods for Coauthorship Networks"
    val papers = retriever
      .retrieve(q, VectorDocumentType.PAPER_ABSTRACT, 10, Map("documentType" -> "paper-abstract"))
      .toOption
      .get
    assertEquals(papers.size, 4)
    assert(papers.forall(_.documentType == VectorDocumentType.PAPER_ABSTRACT))
    // The researcher index holds no paper documents.
    assert(
      retriever
        .retrieve(
          q,
          VectorDocumentType.RESEARCHER_PROFILE,
          10,
          Map("documentType" -> "paper-abstract")
        )
        .toOption
        .get
        .isEmpty
    )
    val summaries = retriever
      .retrieve("Graph neural networks", VectorDocumentType.TOPIC_INSTITUTION_SUMMARY, 5, Map.empty)
      .toOption
      .get
    assertEquals(
      summaries.map(_.documentType).distinct,
      Vector(VectorDocumentType.TOPIC_INSTITUTION_SUMMARY)
    )
  }

  stores.test(
    "top-K above 30, a non-filterable key, or a foreign model filter is refused before any embedding call"
  ) { (_, retriever, counting) =>
    assert(
      retriever
        .retrieve("x", VectorDocumentType.RESEARCHER_PROFILE, 31, Map.empty)
        .left
        .exists(_.contains("topK"))
    )
    assert(retriever.retrieve("x", VectorDocumentType.RESEARCHER_PROFILE, 0, Map.empty).isLeft)
    assert(
      retriever
        .retrieve("x", VectorDocumentType.RESEARCHER_PROFILE, 5, Map("textS3Uri" -> "s3://x/y"))
        .isLeft
    )
    assert(
      retriever
        .retrieve(
          "x",
          VectorDocumentType.RESEARCHER_PROFILE,
          5,
          Map("embeddingModelVersion" -> "voyage-4/1024/float")
        )
        .isLeft
    )
    assert(retriever.retrieve("   ", VectorDocumentType.RESEARCHER_PROFILE, 5, Map.empty).isLeft)
    assert(
      retriever.retrieve("x" * 2001, VectorDocumentType.RESEARCHER_PROFILE, 5, Map.empty).isLeft
    )
    assertEquals(counting.calls, 0)
  }

  stores.test(
    "each hit is a valid semantic-context-v1 record whose snippet starts its stored text"
  ) { (_, retriever, _) =>
    val d = docs.head
    val hits = retriever.retrieve(d.renderedText, d.documentType, 5, Map.empty).toOption.get
    hits.foreach { h =>
      assertEquals(SemanticContext.validate(h), Vector.empty)
      assert(h.snippet.length <= SemanticContext.MaxSnippetChars)
      val full = docs.find(_.vectorKey == h.vectorKey).get
      assert(full.renderedText.startsWith(h.snippet))
      assertEquals(h.textHash, full.textHash)
      assertEquals(h.embeddingModelVersion, ec.embeddingModelVersion)
      assert(h.textS3Uri.startsWith(s"s3://$Bucket/texts/${h.index}/run_id=$GraphHex/"))
      assertEquals(SemanticContext.fromJson(SemanticContext.toJson(h).toOption.get), Right(h))
    }
  }

  test("semantic-context-v1 validation bounds the snippet, score, and identifiers") {
    val ok = SemanticContext(
      SemanticContext.Version,
      "researcher-profile-v1",
      "sc:vector:" + sha("k"),
      rid("Ada Lovelace"),
      VectorDocumentType.RESEARCHER_PROFILE,
      AllYears,
      0.87,
      s"s3://$Bucket/texts/researcher-profile-v1/run_id=$GraphHex/${sha("t")}.json",
      "sha256:" + sha("t"),
      "Researcher profile: Ada Lovelace.",
      "voyage-4/1024/float"
    )
    assertEquals(SemanticContext.validate(ok), Vector.empty)
    assert(SemanticContext.validate(ok.copy(snippet = "x" * 301)).nonEmpty)
    assert(SemanticContext.validate(ok.copy(snippet = "")).nonEmpty)
    assert(SemanticContext.validate(ok.copy(score = 1.5)).nonEmpty)
    assert(SemanticContext.validate(ok.copy(score = Double.NaN)).nonEmpty)
    assert(SemanticContext.validate(ok.copy(entityId = "Ada Lovelace")).nonEmpty)
    assert(SemanticContext.validate(ok.copy(textS3Uri = "https://example.org/x")).nonEmpty)
    assert(SemanticContext.toJson(ok.copy(snippet = "x" * 301)).isLeft)
    assert(SemanticContext.fromJson("""{"schemaVersion":"semantic-context-v1"}""").isLeft)
    // Unknown fields are refused (allowUnknownKeys false).
    val withExtra = ujson.read(SemanticContext.toJson(ok).toOption.get)
    withExtra("renderedText") = "the full text must not travel in the compact record"
    assert(SemanticContext.fromJson(ujson.write(withExtra)).isLeft)
    // Snippets are at most 300 characters, cut at a space when possible.
    val long = ("word " * 200).trim
    val s = SemanticContext.snippetOf(long)
    assert(s.length <= 300 && long.startsWith(s) && !s.endsWith(" "))
    assertEquals(SemanticContext.snippetOf("short"), "short")
  }
