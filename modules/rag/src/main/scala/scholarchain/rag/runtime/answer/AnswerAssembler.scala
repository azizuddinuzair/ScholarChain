package scholarchain.rag.runtime.answer

import scholarchain.core.runtime.{
  AbstentionReason,
  AnswerClaim,
  AnswerResponse,
  ResolutionResult,
  VerificationStatus
}
import scholarchain.core.wire.SchemaVersions

/** Answer assembly (answer-assembly-v1). The answer text is built only from claim texts
  * (`AnswerResponse.renderAnswer`): VERIFIED claims are shown, PARTIALLY_SUPPORTED claims are shown
  * with their label, UNSUPPORTED and CONFLICTING claims are removed from the text and listed
  * separately with their status and findings. No other text reaches `answerText`; uncertainty notes
  * are ScholarChain text built from codes, IDs, and configured values, never model prose.
  */
object AnswerAssembler:
  val Version: String = "answer-assembly-v1"

  /** Uncertainty notes kept per answer (each at most `AnswerDraft.MaxNoteChars`). */
  val MaxNotes: Int = 50

  private val MaxNoteChars = scholarchain.core.runtime.AnswerDraft.MaxNoteChars

  /** Distinct, non-blank notes without control characters, each cut to the note bound. */
  def cleanNotes(notes: Vector[String]): Vector[String] =
    notes
      .map(n => Option(n).getOrElse("").map(c => if c.isControl then ' ' else c).trim)
      .filter(_.nonEmpty)
      .map(n => if n.length <= MaxNoteChars then n else n.take(MaxNoteChars - 3) + "...")
      .distinct
      .take(MaxNotes)

  def assemble(
      queryId: String,
      windowId: Option[String],
      claims: Vector[AnswerClaim],
      abstentionReasons: Vector[AbstentionReason],
      ambiguousNames: Vector[ResolutionResult],
      notes: Vector[String],
      availableWindowIds: Vector[String],
      evidenceBundleId: Option[String],
      graphRunId: String,
      promptVersions: Map[String, String],
      modelVersions: Map[String, String]
  ): Either[String, AnswerResponse] =
    val verified = claims.filter(_.status == VerificationStatus.VERIFIED)
    val labelled = claims.filter(_.status == VerificationStatus.PARTIALLY_SUPPORTED)
    val removed = claims.filter(c =>
      c.status == VerificationStatus.UNSUPPORTED || c.status == VerificationStatus.CONFLICTING
    )
    val reasons = abstentionReasons.distinct
    val response = AnswerResponse(
      SchemaVersions.AnswerResponse,
      queryId,
      windowId,
      AnswerResponse.renderAnswer(verified, labelled),
      verified,
      labelled,
      removed,
      reasons.nonEmpty,
      reasons,
      ambiguousNames,
      cleanNotes(notes),
      availableWindowIds,
      evidenceBundleId,
      graphRunId,
      promptVersions,
      modelVersions
    )
    AnswerResponse.validate(response) match
      case Vector() => Right(response)
      case es       => Left("answer response is invalid: " + es.map(_.message).mkString("; "))
