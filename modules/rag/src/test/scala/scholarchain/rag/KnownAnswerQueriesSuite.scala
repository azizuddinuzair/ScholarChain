package scholarchain.rag

import java.nio.file.Files

import scholarchain.rag.RagFixtures.*
import scholarchain.rag.embedding.KnownAnswerQueries

/** The step 6 known-answer smoke-query list: valid known-answer-queries-v1, at least ten queries,
  * for the accepted graph run, with top-K inside the query bound.
  */
class KnownAnswerQueriesSuite extends munit.FunSuite:
  private val file =
    repoRoot.resolve("modules/rag/src/test/resources/smoke/known-answer-queries-v1.json")
  private val AcceptedRun =
    "sc:run:e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11"

  test("the committed list is valid and names the accepted graph run") {
    val q = KnownAnswerQueries
      .load(file, config.storage.s3Vectors.maxTopK)
      .fold(e => fail(e.mkString("; ")), identity)
    assertEquals(q.graphRunId, AcceptedRun)
    assert(q.queries.size >= 10)
    assertEquals(q.topK, 5)
    assert(q.queries.size <= config.embedding.maxInputsPerRequest)
    assertEquals(q.queries.map(_.expectedEntityId).distinct.size, q.queries.size)
    assert(q.queries.map(_.documentType).toSet.size >= 4)
  }

  test("an invalid list is refused") {
    val q = KnownAnswerQueries.load(file, 30).toOption.get
    assert(KnownAnswerQueries.validate(q.copy(topK = 31), 30).nonEmpty)
    assert(KnownAnswerQueries.validate(q.copy(queries = q.queries.take(9)), 30).nonEmpty)
    assert(
      KnownAnswerQueries.validate(q.copy(queries = q.queries.map(_.copy(id = "dup"))), 30).nonEmpty
    )
    assert(
      KnownAnswerQueries
        .validate(
          q.copy(queries = q.queries.updated(0, q.queries(0).copy(expectedEntityId = "Ada"))),
          30
        )
        .nonEmpty
    )
    assert(
      KnownAnswerQueries
        .validate(
          q.copy(queries = q.queries.updated(0, q.queries(0).copy(documentType = "nope"))),
          30
        )
        .nonEmpty
    )
    val bad = Files.createTempFile("sc-kaq", ".json")
    try
      Files.writeString(bad, """{"schemaVersion":"known-answer-queries-v1","extra":1}""")
      assert(KnownAnswerQueries.load(bad, 30).isLeft)
    finally Files.delete(bad)
  }
