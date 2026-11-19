package scholarchain.rag

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scholarchain.core.semantic.FactFilesLayout
import scholarchain.core.storage.VectorDocumentType
import scholarchain.rag.RagFixtures.*
import scholarchain.rag.semantic.*

/** Fact-file sets are verified against their manifest before use, and the document source renders
  * them deterministically, failing closed on any row that breaks the contract or the set's order.
  */
class FactFileDocumentsSuite extends munit.FunSuite:
  private val tmp = FunFixture[Path](_ => tempDir("sc-rag-facts"), deleteTree)
  private val mv = fakeEmbedding().embeddingModelVersion

  private def source(set: FactFileSet, audit: Boolean = true) =
    FactFileDocumentSource(set, names, mv, config.embedding.maxRenderedTextChars, audit)

  tmp.test("a verified set renders every row, in document-type then entity order, twice the same") {
    root =>
      writeFactFiles(root, corpus)
      val set = FactFileSet.open(root, GraphRunId).fold(e => fail(e.mkString("; ")), identity)
      val src = source(set)
      val first = src.withDocuments(_.toVector)
      val second = src.withDocuments(_.toVector)
      assertEquals(first, second)
      assertEquals(first.map(_.entityId), corpus.map(_.entityId))
      assertEquals(first.map(_.documentType), corpus.map(_.documentType))
      assert(first.forall(_.graphRunId == GraphRunId))
      assert(first.forall(_.embeddingModelVersion == mv))
      val s = src.stats
      assertEquals(s.documents.values.sum, corpus.size.toLong)
      assertEquals(s.identityUncertain, 2L)
      assertEquals(s.auditViolations, 0L)
      assertEquals(s.auditedDocuments, corpus.size.toLong)
      assert(s.maxCharacters <= config.embedding.maxRenderedTextChars)
  }

  tmp.test("a changed file (same size) is refused by its SHA-256") { root =>
    writeFactFiles(root, corpus)
    val f = root.resolve(FactFilesLayout.filePath(GraphRunId, VectorDocumentType.PAPER_ABSTRACT))
    val bytes = Files.readAllBytes(f)
    val i = bytes.indexOf('G'.toByte)
    bytes(i) = 'H'.toByte
    Files.write(f, bytes)
    val r = FactFileSet.open(root, GraphRunId)
    assert(r.left.exists(_.exists(_.contains("does not have the SHA-256"))), r.toString)
  }

  tmp.test("a manifest of another graph run, or a missing manifest, is refused") { root =>
    writeFactFiles(root, corpus)
    val other = "sc:run:bf9cd6761c921a331f355f02b02fd166fcafbebd6b3421cb3961c845bc8f1d9f"
    assert(FactFileSet.open(root, other).isLeft)
    assert(FactFileSet.open(root, "not-a-run").isLeft)
  }

  tmp.test("rows out of entityId order fail closed before any document is used") { root =>
    writeFactFiles(root, corpus.reverse)
    val set = FactFileSet.open(root, GraphRunId).fold(e => fail(e.mkString), identity)
    val e = intercept[FactRowException](source(set).withDocuments(_.toVector))
    assert(e.getMessage.contains("strictly ascending entityId order"), e.getMessage)
  }

  tmp.test("a row that breaks its fact-file contract fails closed") { root =>
    writeFactFiles(root, corpus)
    val f =
      root.resolve(FactFilesLayout.filePath(GraphRunId, VectorDocumentType.COLLABORATION_PATH))
    val text = Files.readString(f, StandardCharsets.UTF_8)
    // A hop count that no longer matches the hops: same byte length, broken consistency.
    val broken = text.replaceFirst("\"hopCount\":2", "\"hopCount\":3")
    assertNotEquals(broken, text)
    Files.writeString(f, broken)
    // Record the broken file in the manifest, so only the contract (not the checksum) catches it.
    val mp = root.resolve(FactFilesLayout.manifestPath(GraphRunId))
    val m = ujson.read(Files.readString(mp))
    val entry = m("files").arr.find(_("documentType").str == "collaboration-path").get
    entry("sha256") = FactFileSet.sha256Hex(f)
    entry("bytes") = Files.size(f).toDouble
    Files.writeString(mp, ujson.write(m))
    val set = FactFileSet.open(root, GraphRunId).fold(e => fail(e.mkString), identity)
    val e = intercept[FactRowException](source(set).withDocuments(_.toVector))
    assert(e.getMessage.contains("collaboration-path.jsonl line"), e.getMessage)
  }

  tmp.test("a row of another graph run inside the set fails closed") { root =>
    val foreign = researcher("Zed Foreign")
    val other = "sc:run:bf9cd6761c921a331f355f02b02fd166fcafbebd6b3421cb3961c845bc8f1d9f"
    val bad = foreign.copy(
      fact = foreign.fact.copy(provenance = foreign.fact.provenance.copy(runId = other)),
      provenance = foreign.provenance.copy(runId = other)
    )
    writeFactFiles(
      root,
      (corpus :+ FactRow.Researcher(bad)).sortBy(r => (r.documentType.ordinal, r.entityId))
    )
    val set = FactFileSet.open(root, GraphRunId).fold(e => fail(e.mkString), identity)
    val e = intercept[FactRowException](source(set).withDocuments(_.toVector))
    assert(e.getMessage.contains("not the fact files' graph run"), e.getMessage)
  }
