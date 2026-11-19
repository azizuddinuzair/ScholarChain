package scholarchain.rag.embedding

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scala.util.Try

import upickle.default.ReadWriter

import scholarchain.core.ids.IdFormats
import scholarchain.core.storage.VectorDocumentType

/** One known-answer smoke query: the expected entity's document should be in the top K of the index
  * of `documentType`.
  *
  * @param why
  *   where the expected entity and the query text come from (fact-file fields), for the record.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class KnownAnswerQuery(
    id: String,
    text: String,
    documentType: String,
    expectedEntityId: String,
    why: String
) derives ReadWriter

/** A versioned list of known-answer smoke queries for one graph run (known-answer-queries-v1). */
@upickle.implicits.allowUnknownKeys(false)
final case class KnownAnswerQueries(
    schemaVersion: String,
    graphRunId: String,
    topK: Int,
    queries: Vector[KnownAnswerQuery]
) derives ReadWriter

object KnownAnswerQueries:
  val Version: String = "known-answer-queries-v1"
  val MinQueries: Int = 10
  val MaxQueries: Int = 100
  val MaxQueryChars: Int = 500
  private val QueryIdForm = "[a-z0-9][a-z0-9\\-]{0,62}".r

  def validate(q: KnownAnswerQueries, maxTopK: Int): Vector[String] =
    val qs = Option(q.queries).getOrElse(Vector.empty)
    Vector(
      Option.when(q.schemaVersion != Version)(s"schemaVersion must be $Version"),
      Option.when(q.graphRunId == null || !IdFormats.RunIdForm.matches(q.graphRunId))(
        "graphRunId must be a run ID"
      ),
      Option.when(q.topK < 1 || q.topK > maxTopK)(s"topK must be in [1, $maxTopK]"),
      Option.when(qs.size < MinQueries || qs.size > MaxQueries)(
        s"there must be $MinQueries to $MaxQueries queries"
      ),
      Option.when(qs.map(_.id).distinct.size != qs.size)("query IDs must be distinct")
    ).flatten ++ qs.zipWithIndex.flatMap { (k, i) =>
      Vector(
        Option.when(k.id == null || !QueryIdForm.matches(k.id))(s"queries[$i].id is malformed"),
        Option.when(k.text == null || k.text.isBlank || k.text.length > MaxQueryChars)(
          s"queries[$i].text must be 1 to $MaxQueryChars characters"
        ),
        Option.when(VectorDocumentType.fromWireName(k.documentType).isEmpty)(
          s"queries[$i].documentType is not a document type"
        ),
        Option.when(k.expectedEntityId == null || !IdFormats.isEntityId(k.expectedEntityId))(
          s"queries[$i].expectedEntityId must be a stable entity ID"
        ),
        Option.when(k.why == null || k.why.isBlank)(s"queries[$i].why is required")
      ).flatten
    }

  def load(path: Path, maxTopK: Int): Either[Vector[String], KnownAnswerQueries] =
    if !Files.isRegularFile(path) then Left(Vector(s"$path does not exist"))
    else
      Try(
        upickle.default.read[KnownAnswerQueries](Files.readString(path, StandardCharsets.UTF_8))
      ).toEither.left
        .map(_ => Vector(s"$path is not a $Version file"))
        .flatMap(q =>
          validate(q, maxTopK) match
            case Vector() => Right(q)
            case es       => Left(es)
        )
