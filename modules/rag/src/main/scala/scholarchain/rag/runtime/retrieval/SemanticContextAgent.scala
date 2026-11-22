package scholarchain.rag.runtime.retrieval

import java.nio.file.Path
import java.time.Instant

import scholarchain.core.config.{
  EmbeddingEstimate,
  PaidCall,
  PaidRunCheck,
  ScholarChainConfig,
  VectorIndexNames
}
import scholarchain.rag.embedding.VoyageEmbedder
import scholarchain.core.embedding.{Embedder, EmbeddingInputType, EmbeddingRequestOutcome}
import scholarchain.core.ids.IdFormats
import scholarchain.core.runtime.{QueryEvidence, SemanticEvidenceRef}
import scholarchain.core.semantic.SemanticDocumentContract
import scholarchain.core.storage.VectorDocumentType
import scholarchain.storage.embedding.SpendLedger
import scholarchain.storage.objectstore.TextStore
import scholarchain.storage.vector.{VectorMatchV2, VectorStore}

/** The query-embedding ledger: Voyage query tokens go to their own spend-ledger-v1 file (input type
  * QUERY), separate from the LLM ledger, with a token cap per phase
  * (`queryEmbedding.tokenCapPerPhase`, 50,000). Before each call the conservative estimate of the
  * text must fit under the cap given the ledger's running total; after each call the provider usage
  * tokens are recorded.
  */
final class QueryEmbeddingLedger(
    ledger: SpendLedger,
    tokenCap: Long,
    estimate: EmbeddingEstimate,
    now: () => Instant
):
  def cumulativeTokens: Long = ledger.cumulativeTokens
  def path: Path = ledger.path

  /** None when a call of `text` fits under the cap; otherwise the reason (no call is made). */
  def admits(text: String): Option[String] =
    val est = estimate.conservativeTokens(text.length.toLong)
    Option.when(ledger.cumulativeTokens + est > tokenCap)(
      s"the query-embedding token cap ($tokenCap per phase) would be passed " +
        s"(${ledger.cumulativeTokens} used, about $est needed)"
    )

  def record(outcome: EmbeddingRequestOutcome, tokens: Long): Either[String, Unit] =
    ledger.append(now(), EmbeddingInputType.QUERY, None, 1, 1, outcome, tokens).map(_ => ())

object QueryEmbeddingLedger:
  /** Opens (or continues) the ledger of `ledgerRunId` at `path`. Query embeddings within the free
    * allowance cost nothing; the ledger records the configured price rule all the same.
    */
  def open(
      config: ScholarChainConfig,
      path: Path,
      ledgerRunId: String
  ): Either[String, QueryEmbeddingLedger] =
    SpendLedger
      .open(
        path,
        ledgerRunId,
        config.embedding.freeAllowanceTokens,
        config.embedding.pricePerMillionTokensUsd
      )
      .map(l =>
        QueryEmbeddingLedger(
          l,
          config.queryEmbedding.tokenCapPerPhase,
          config.embedding.estimate,
          () => Instant.now()
        )
      )

/** What one query asks of the semantic stage.
  *
  * @param queryText
  *   the text embedded once (the question, or the topic text for topic candidates).
  * @param entityTargets
  *   resolved entities whose own vectors are looked up by an `entityId` filter (top 1 each).
  * @param similarityTypes
  *   indexes searched by similarity to the query text.
  * @param topicCandidates
  *   for SEMANTIC_TOPIC_CANDIDATES: how many researcher-profile candidates to return.
  * @param planWindowId
  *   the plan's window (community context of another window is labelled, never matched to it).
  */
final case class SemanticRequest(
    queryText: String,
    entityTargets: Vector[(VectorDocumentType, String)],
    similarityTypes: Vector[VectorDocumentType],
    topicCandidates: Option[Int],
    planWindowId: String
)

/** The semantic stage's result: SEMANTIC_CONTEXT items, notes, the input type and tokens used, and
  * the researcher IDs proposed as topic candidates (vector scores only; never identity proof).
  */
final case class SemanticStage(
    evidence: Vector[QueryEvidence],
    notes: Vector[RetrievalNote],
    inputType: EmbeddingInputType,
    embeddingTokens: Long,
    topicCandidateIds: Vector[String]
)

/** SemanticContextAgent: embeds the query text ONCE with the Phase 8 embedder (input type `query`
  * when the corpus used `document`, otherwise the corpus input type; recorded in the bundle),
  * queries the vector store (exact cosine search over the in-process subset in the baseline) with
  * filters on filterable keys only, reads each hit's text by its `textKey` (hash-verified by the
  * text store), and returns SEMANTIC_CONTEXT evidence with scores, keys, and text.
  *
  * Rules:
  *   - Vector similarity never resolves an identity and never supplies a count, path, or metric:
  *     items carry a `contextLabel`, and topic candidates are labelled uncertain.
  *   - Community vectors exist for the all-years window only (Phase 9 decision 2): they are
  *     labelled "all-years community context", attached only to all-years community IDs, and when
  *     the plan window is another window a COMMUNITY_CONTEXT_ALL_YEARS_ONLY note says they do not
  *     describe that window's communities.
  *   - At most `vectorLimit` items in total; entity targets first, then by score descending, then
  *     by vector key.
  */
final class SemanticContextAgent(
    embedder: Embedder,
    vectors: VectorStore,
    texts: TextStore,
    indexes: VectorIndexNames,
    factory: EvidenceFactory,
    ledger: QueryEmbeddingLedger,
    inputType: EmbeddingInputType,
    allYearsWindowId: String,
    vectorLimit: Int
):
  import SemanticContextAgent.*

  private def indexOf(t: VectorDocumentType): String = SemanticDocumentContract.indexFor(t, indexes)

  private def filter(extra: (String, String)*): Map[String, String] =
    Map("embeddingModelVersion" -> embedder.embeddingModelVersion) ++ extra

  private def label(m: VectorMatchV2, mode: String): String =
    if mode == TopicMode then TopicLabel
    else if m.metadata.documentType == VectorDocumentType.COLLABORATION_COMMUNITY then
      if m.metadata.windowId == allYearsWindowId then AllYearsCommunityLabel
      else s"community context of window ${m.metadata.windowId}"
    else GeneralLabel

  private def item(
      m: VectorMatchV2,
      index: String,
      mode: String
  ): Either[String, Option[QueryEvidence]] =
    texts.read(m.metadata.textKey, m.metadata.textHash) match
      case Left(e) => Left(s"semantic text of ${m.key}: $e")
      case Right(t) if t.length > QueryEvidence.MaxTextChars => Right(None)
      case Right(t)                                          =>
        val ref = SemanticEvidenceRef(
          math.max(-1.0, math.min(1.0, m.score)),
          index,
          m.key,
          m.metadata.textKey,
          m.metadata.embeddingModelVersion,
          m.metadata.textHash,
          m.metadata.windowId
        )
        val fields = Map(
          "documentType" -> m.metadata.documentType.wireName,
          "entityId" -> m.metadata.entityId,
          "describesWindowId" -> m.metadata.windowId,
          "contextLabel" -> label(m, mode),
          "retrievalMode" -> mode
        )
        factory
          .semantic(m.metadata.entityId, fields, ref, t, m.metadata.sourceDataset, m.metadata.runId)
          .map(Some(_))

  /** Runs the stage. Fails closed: an embedding failure, a cap, or a store error is a Left. */
  def retrieve(req: SemanticRequest): Either[String, SemanticStage] =
    val q = Option(req.queryText).map(_.trim).getOrElse("")
    if q.isEmpty then Left("the semantic query text is blank")
    else
      ledger.admits(q) match
        case Some(why) => Left(why)
        case None      =>
          embedder.embed(Vector(q), inputType) match
            case Left(f) =>
              val outcome =
                if f.isTransient then EmbeddingRequestOutcome.TRANSIENT_FAILURE
                else EmbeddingRequestOutcome.PERMANENT_FAILURE
              ledger.record(outcome, 0L).flatMap(_ => Left(s"query embedding failed: ${f.message}"))
            case Right(batch) =>
              for
                _ <- ledger.record(EmbeddingRequestOutcome.SUCCEEDED, batch.totalTokens)
                _ <- Embedder.checkBatch(1, embedder.dimension, batch).left.map(_.message)
                stage <- search(req, batch.vectors.head.toVector, batch.totalTokens)
              yield stage

  private def search(
      req: SemanticRequest,
      qv: Vector[Float],
      tokens: Long
  ): Either[String, SemanticStage] =
    val profileIndex = indexOf(VectorDocumentType.RESEARCHER_PROFILE)
    // Community vectors exist for all-years IDs only; other targets are looked up by entity.
    val targets = req.entityTargets.distinct.take(vectorLimit)
    val entityHits = targets.foldLeft[Either[String, Vector[(VectorMatchV2, String, String)]]](
      Right(Vector.empty)
    ) { case (acc, (t, id)) =>
      acc.flatMap(xs =>
        vectors
          .queryVectorsV2(indexOf(t), qv, 1, filter("entityId" -> id))
          .map(hs => xs ++ hs.map(h => (h, indexOf(t), EntityMode)))
      )
    }
    val topicHits = req.topicCandidates match
      case None    => Right(Vector.empty)
      case Some(k) =>
        vectors
          .queryVectorsV2(profileIndex, qv, math.max(1, math.min(k, vectorLimit)), filter())
          .map(_.map(h => (h, profileIndex, TopicMode)))
    val simHits = req.similarityTypes.distinct
      .foldLeft[Either[String, Vector[(VectorMatchV2, String, String)]]](
        Right(Vector.empty)
      ) { (acc, t) =>
        acc.flatMap(xs =>
          vectors
            .queryVectorsV2(indexOf(t), qv, vectorLimit, filter())
            .map(hs => xs ++ hs.map(h => (h, indexOf(t), SimilarityMode)))
        )
      }
    for
      e <- entityHits
      tp <- topicHits
      s <- simHits
      ranked = (e ++ (tp ++ s).sortBy((h, _, _) => (-h.score, h.key)))
        .distinctBy(_._1.key)
        .take(vectorLimit)
      items <- ranked.foldLeft[Either[String, Vector[(QueryEvidence, String)]]](
        Right(Vector.empty)
      ) { case (acc, (h, ix, mode)) =>
        acc.flatMap(xs => item(h, ix, mode).map(o => xs ++ o.map(_ -> mode)))
      }
    yield
      val skipped = ranked.size - items.size
      val topicIds = items.collect {
        case (ev, TopicMode) if IdFormats.isResearcherId(ev.subjectIds.head) => ev.subjectIds.head
      }
      val community =
        items.exists((ev, _) => ev.fields.get("contextLabel").contains(AllYearsCommunityLabel))
      val notes = Vector(
        Option.when(skipped > 0)(
          RetrievalNote(
            NoteCode.SEMANTIC_TEXT_SKIPPED,
            s"$skipped semantic texts exceed the evidence text bound",
            Vector.empty
          )
        ),
        Option.when(req.topicCandidates.isDefined)(
          RetrievalNote(
            NoteCode.TOPIC_ASSOCIATION_UNCERTAIN,
            "topic candidates come from vector similarity over the vector subset; every topic " +
              "association is uncertain and is not a graph fact",
            topicIds
          )
        ),
        Option.when(community && req.planWindowId != allYearsWindowId)(
          RetrievalNote(
            NoteCode.COMMUNITY_CONTEXT_ALL_YEARS_ONLY,
            s"community context describes all-years communities only, not the communities of " +
              s"window ${req.planWindowId}",
            Vector.empty
          )
        )
      ).flatten
      SemanticStage(items.map(_._1), notes, inputType, tokens, topicIds)

object SemanticContextAgent:
  val EntityMode: String = "entity-filter"
  val SimilarityMode: String = "similarity"
  val TopicMode: String = "topic-candidate"

  val GeneralLabel: String = "semantic context (vector similarity; not a graph fact)"
  val AllYearsCommunityLabel: String = "all-years community context"
  val TopicLabel: String = "topic association from vector similarity (uncertain)"

  /** The Phase 8 Voyage embedder for runtime query embeddings, after the startup and paid-call
    * checks (switches.embeddingProvider must be the corpus provider; no placeholder; the model
    * confirmation and key variables present). Its input type is `queryEmbedding.queryInputType`.
    */
  def voyageEmbedder(
      config: ScholarChainConfig,
      env: Map[String, String]
  ): Either[String, Embedder] =
    for
      _ <- config.switches
        .startupCheck(config.embedding)
        .left
        .map(_.map(_.message).mkString("; "))
      _ <- PaidRunCheck
        .check(config, env, PaidCall.VOYAGE_QUERY_EMBEDDING)
        .left
        .map(_.map(_.message).mkString("; "))
      e <- VoyageEmbedder.create(config.embedding, env.get)
    yield e
