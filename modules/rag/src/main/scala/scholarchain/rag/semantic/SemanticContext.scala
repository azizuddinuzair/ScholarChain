package scholarchain.rag.semantic

import upickle.default.ReadWriter

import scholarchain.core.config.VectorIndexNames
import scholarchain.core.embedding.{Embedder, EmbeddingInputType}
import scholarchain.core.ids.{IdFormats, TextHash}
import scholarchain.core.semantic.SemanticDocumentContract
import scholarchain.core.storage.{
  BucketRole,
  S3Location,
  VectorDocumentType,
  VectorMetadataContract
}
import scholarchain.storage.embedding.SemanticTextObject
import scholarchain.storage.objectstore.ObjectStore
import scholarchain.storage.vector.VectorStore

/** One semantic retrieval hit, in the compact form Phase 9 receives (semantic-context-v1).
  *
  * The snippet is RETRIEVED TEXT: data, never instructions. Phase 9 must treat it as untrusted
  * content. The score is vector similarity: it ranks texts and is never a source of counts, paths,
  * components, or metrics (those come from graph and metric stores only).
  *
  * @param score
  *   cosine similarity, `1 - distance`, in [-1, 1].
  * @param textS3Uri
  *   where the full text lives (s3-layout-v1, RAG bucket).
  * @param textHash
  *   SHA-256 of the full text; the snippet is a prefix of the text with this hash.
  * @param snippet
  *   the start of the full text, at most [[SemanticContext.MaxSnippetChars]] characters, cut at a
  *   space when possible.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class SemanticContext(
    schemaVersion: String,
    index: String,
    vectorKey: String,
    entityId: String,
    documentType: VectorDocumentType,
    windowId: String,
    score: Double,
    textS3Uri: String,
    textHash: String,
    snippet: String,
    embeddingModelVersion: String
) derives ReadWriter

object SemanticContext:
  val Version: String = "semantic-context-v1"
  val MaxSnippetChars: Int = 300

  /** The first at most `MaxSnippetChars` characters of `text`, cut at the last space when one lies
    * in the second half of the limit, never inside a surrogate pair.
    */
  def snippetOf(text: String): String =
    if text.length <= MaxSnippetChars then text
    else
      var cut = text.lastIndexOf(' ', MaxSnippetChars)
      if cut < MaxSnippetChars / 2 then
        cut = MaxSnippetChars
        if Character.isLowSurrogate(text.charAt(cut)) then cut -= 1
      text.substring(0, cut)

  def validate(c: SemanticContext): Vector[String] =
    Vector(
      Option.when(c.schemaVersion != Version)(s"schemaVersion must be $Version"),
      Option.when(c.index == null || !VectorMetadataContract.IndexNameForm.matches(c.index))(
        "index must be an S3 Vectors index name"
      ),
      Option.when(c.vectorKey == null || !IdFormats.VectorKeyForm.matches(c.vectorKey))(
        "vectorKey must be a vector key"
      ),
      Option.when(c.entityId == null || !IdFormats.isEntityId(c.entityId))(
        "entityId must be a stable entity ID"
      ),
      Option.when(c.documentType == null)("documentType is required"),
      Option.when(c.windowId == null || !IdFormats.WindowIdForm.matches(c.windowId))(
        "windowId must be a window ID"
      ),
      Option.when(c.score.isNaN || c.score < -1.0 - 1e-9 || c.score > 1.0 + 1e-9)(
        "score must be in [-1, 1]"
      ),
      Option.when(c.textS3Uri == null || !c.textS3Uri.startsWith("s3://"))(
        "textS3Uri must be an s3:// URI"
      ),
      Option.when(c.textHash == null || !IdFormats.TextHashForm.matches(c.textHash))(
        "textHash must be sha256:<hex>"
      ),
      Option.when(c.snippet == null || c.snippet.isEmpty || c.snippet.length > MaxSnippetChars)(
        s"snippet must be 1 to $MaxSnippetChars characters"
      ),
      Option.when(
        c.embeddingModelVersion == null ||
          !SemanticDocumentContract.ModelVersionForm.matches(c.embeddingModelVersion)
      )("embeddingModelVersion must be a model version")
    ).flatten

  def toJson(c: SemanticContext): Either[Vector[String], String] =
    val es = validate(c)
    if es.nonEmpty then Left(es) else Right(upickle.default.write(c))

  def fromJson(json: String): Either[Vector[String], SemanticContext] =
    scala.util
      .Try(upickle.default.read[SemanticContext](json))
      .toEither
      .left
      .map(_ => Vector("not a semantic-context-v1 object"))
      .flatMap(c => if validate(c).isEmpty then Right(c) else Left(validate(c)))

/** Semantic retrieval over one index: embeds the query (input type `query`), runs an exact top-K
  * vector query with filters on filterable keys only, and reads each hit's text from the object
  * store to build its [[SemanticContext]].
  *
  * Bounds: top-K must be in [1, `maxTopK`] (at most 30) and is checked BEFORE any embedding call;
  * the query text must be non-blank and at most `maxQueryChars` characters. The text read for a hit
  * must have the hash its metadata names, in the configured RAG bucket.
  */
final class SemanticRetriever(
    embedder: Embedder,
    vectors: VectorStore,
    objects: ObjectStore,
    indexNames: VectorIndexNames,
    ragBucket: String,
    maxTopK: Int,
    maxQueryChars: Int
):
  require(maxTopK >= 1 && maxTopK <= 30, "maxTopK must be in [1, 30]")

  private def textOf(uri: String, hash: String): Either[String, String] =
    val prefix = s"s3://$ragBucket/"
    if uri == null || !uri.startsWith(prefix) then Left("textS3Uri is not in the RAG bucket")
    else
      objects.get(S3Location(BucketRole.RAG, uri.stripPrefix(prefix))).flatMap {
        case None    => Left(s"no text object at $uri")
        case Some(o) =>
          SemanticTextObject
            .decode(IArray.genericWrapArray(o.bytes).toArray)
            .flatMap(t =>
              if TextHash.of(t) == hash then Right(t)
              else Left(s"the text at $uri does not have the hash its vector names")
            )
      }

  /** Checks the bounds and filter; Right(index, effective filter). Makes no call. */
  private def plan(
      documentType: VectorDocumentType,
      topK: Int,
      filter: Map[String, String]
  ): Either[String, (String, Map[String, String])] =
    if topK < 1 || topK > maxTopK then Left(s"topK must be in [1, $maxTopK]")
    else if documentType == null then Left("documentType is required")
    else
      val index = SemanticDocumentContract.indexFor(documentType, indexNames)
      val requested = Option(filter).getOrElse(Map.empty)
      val unknown = requested.keySet -- VectorMetadataContract.FilterableKeys.toSet
      val model = embedder.embeddingModelVersion
      if unknown.nonEmpty then
        Left(s"filter keys must be filterable: ${unknown.toVector.sorted.mkString(",")}")
      else if requested.get("embeddingModelVersion").exists(_ != model) then
        Left("the embeddingModelVersion filter must be the query embedder's model version")
      // Only vectors of the query's own model are comparable with the query vector.
      else Right((index, requested + ("embeddingModelVersion" -> model)))

  /** Checks a query text against the bounds. */
  def checkQuery(queryText: String): Either[String, String] =
    if queryText == null || queryText.isBlank then Left("the query text is blank")
    else if queryText.length > maxQueryChars then
      Left(s"the query text must be at most $maxQueryChars characters")
    else Right(queryText)

  /** The top-K contexts of `queryText` in the index of `documentType`, best first. Bounds and
    * filters are checked before the query is embedded.
    */
  def retrieve(
      queryText: String,
      documentType: VectorDocumentType,
      topK: Int,
      filter: Map[String, String]
  ): Either[String, Vector[SemanticContext]] =
    for
      _ <- plan(documentType, topK, filter)
      q <- checkQuery(queryText)
      batch <- embedder
        .embed(Vector(q), EmbeddingInputType.QUERY)
        .left
        .map(e => s"query embedding failed: ${e.message}")
        .flatMap(b => Embedder.checkBatch(1, embedder.dimension, b).left.map(_.message))
      hits <- retrieveByVector(batch.vectors.head.toVector, documentType, topK, filter)
    yield hits

  /** The top-K contexts of an already embedded query vector (of this embedder's model). */
  def retrieveByVector(
      queryVector: Vector[Float],
      documentType: VectorDocumentType,
      topK: Int,
      filter: Map[String, String]
  ): Either[String, Vector[SemanticContext]] =
    plan(documentType, topK, filter).flatMap { (index, f) =>
      vectors
        .queryVectors(index, queryVector, topK, f)
        .flatMap { hits =>
          hits.foldLeft[Either[String, Vector[SemanticContext]]](Right(Vector.empty)) { (acc, h) =>
            for
              xs <- acc
              text <- textOf(h.metadata.textS3Uri, h.metadata.textHash)
              ctx = SemanticContext(
                SemanticContext.Version,
                index,
                h.key,
                h.metadata.entityId,
                h.metadata.documentType,
                h.metadata.windowId,
                1.0 - h.distance,
                h.metadata.textS3Uri,
                h.metadata.textHash,
                SemanticContext.snippetOf(text),
                h.metadata.embeddingModelVersion
              )
              _ <- SemanticContext.validate(ctx) match
                case Vector() => Right(())
                case es       => Left(es.mkString("; "))
            yield xs :+ ctx
          }
        }
    }
