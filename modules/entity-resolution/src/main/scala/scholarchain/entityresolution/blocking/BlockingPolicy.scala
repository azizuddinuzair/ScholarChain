package scholarchain.entityresolution.blocking

import scholarchain.core.ids.IdFormats
import scholarchain.core.model.MatchEntityKind
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*

/** Blocking and bounded-block policy. Every value comes from configuration through the caller; this
  * module holds no default and reads no file. Construct only with [[BlockingPolicy.of]], which
  * validates the ranges below.
  *
  * @param policyVersion
  *   entity-resolution policy version written into every key (`IdFormats.IdentityVersion` form, for
  *   example `er-v1`).
  * @param maxBlockSize
  *   largest block, in records, that is emitted as one group. Range 2 to 100,000.
  * @param maxSplitInputSize
  *   largest block, in records, that the splitter will try to split. A larger block is emitted as
  *   an oversize marker at once, so the caller can stop buffering after this many records. Range
  *   `maxBlockSize` to 10,000,000.
  * @param researcherFallbackOrder
  *   researcher refinement key types, most preferred first; distinct; may be empty.
  * @param workFallbackOrder
  *   work refinement key types, most preferred first; distinct; may be empty.
  * @param titlePrefixTokens
  *   number of non-stop-word title tokens in the work primary key. Range 1 to 20.
  * @param maxCoauthorSegments
  *   most coauthor refinement segments emitted per researcher mention. Range 1 to 64.
  */
final case class BlockingPolicy private (
    policyVersion: String,
    maxBlockSize: Int,
    maxSplitInputSize: Int,
    researcherFallbackOrder: Vector[BlockingKeyType],
    workFallbackOrder: Vector[BlockingKeyType],
    titlePrefixTokens: Int,
    maxCoauthorSegments: Int
):
  /** Fallback order for a primary key type; exact-ID and refinement keys have none. */
  def fallbacksFor(keyType: BlockingKeyType): Vector[BlockingKeyType] =
    keyType.role match
      case KeyRole.PRIMARY =>
        if keyType.kind == MatchEntityKind.RESEARCHER then researcherFallbackOrder
        else workFallbackOrder
      case _ => Vector.empty

object BlockingPolicy:
  val MaxBlockSizeRange: Range.Inclusive = 2 to 100000
  val MaxSplitInputUpperBound: Int = 10000000
  val TitlePrefixTokensRange: Range.Inclusive = 1 to 20
  val MaxCoauthorSegmentsRange: Range.Inclusive = 1 to 64

  /** Number of venue tokens in a work venue refinement segment (formula constant, policy v1). */
  val VenueKeyTokens: Int = 3

  /** Number of affiliation tokens in a researcher affiliation segment (formula constant, v1). */
  val AffiliationKeyTokens: Int = 2

  /** Hex characters of the SHA-256 of the full normalized title in a full-title segment. */
  val FullTitleHashChars: Int = 16

  def of(
      policyVersion: String,
      maxBlockSize: Int,
      maxSplitInputSize: Int,
      researcherFallbackOrder: Seq[BlockingKeyType],
      workFallbackOrder: Seq[BlockingKeyType],
      titlePrefixTokens: Int,
      maxCoauthorSegments: Int
  ): Either[Vector[ValidationError], BlockingPolicy] =
    val errors = Vector.newBuilder[ValidationError]
    if !policyVersion.matches(IdFormats.IdentityVersion) then
      errors += MalformedStableId("policyVersion", policyVersion, "policy version")
    if !MaxBlockSizeRange.contains(maxBlockSize) then
      errors += InvalidField("maxBlockSize", s"must be in 2..100000, was $maxBlockSize")
    if maxSplitInputSize < maxBlockSize || maxSplitInputSize > MaxSplitInputUpperBound then
      errors += InvalidField(
        "maxSplitInputSize",
        s"must be in maxBlockSize..$MaxSplitInputUpperBound, was $maxSplitInputSize"
      )
    def checkOrder(field: String, order: Seq[BlockingKeyType], kind: MatchEntityKind): Unit =
      order.foreach { t =>
        if t.kind != kind || t.role != KeyRole.REFINEMENT then
          errors += InvalidField(field, s"${t.toString} is not a $kind refinement key type")
      }
      if order.distinct.size != order.size then errors += InvalidField(field, "has duplicates")
    checkOrder("researcherFallbackOrder", researcherFallbackOrder, MatchEntityKind.RESEARCHER)
    checkOrder("workFallbackOrder", workFallbackOrder, MatchEntityKind.WORK)
    if !TitlePrefixTokensRange.contains(titlePrefixTokens) then
      errors += InvalidField("titlePrefixTokens", s"must be in 1..20, was $titlePrefixTokens")
    if !MaxCoauthorSegmentsRange.contains(maxCoauthorSegments) then
      errors += InvalidField("maxCoauthorSegments", s"must be in 1..64, was $maxCoauthorSegments")
    val all = errors.result()
    if all.nonEmpty then Left(all)
    else
      Right(
        new BlockingPolicy(
          policyVersion,
          maxBlockSize,
          maxSplitInputSize,
          researcherFallbackOrder.toVector,
          workFallbackOrder.toVector,
          titlePrefixTokens,
          maxCoauthorSegments
        )
      )

  /** Parses a fallback order written as comma-separated type names (for example
    * `RESEARCHER_COAUTHOR,RESEARCHER_AFFILIATION`), as configuration stores it. Blank gives empty.
    */
  def parseOrder(field: String, text: String): Either[ValidationError, Vector[BlockingKeyType]] =
    val names = text.split(',').toVector.map(_.trim).filter(_.nonEmpty)
    names.foldLeft[Either[ValidationError, Vector[BlockingKeyType]]](Right(Vector.empty)) {
      (acc, name) =>
        acc.flatMap { xs =>
          BlockingKeyType.values
            .find(_.toString == name)
            .map(xs :+ _)
            .toRight(InvalidField(field, s"unknown blocking key type '$name'"))
        }
    }
