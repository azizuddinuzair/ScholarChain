package scholarchain.entityresolution.blocking

import scholarchain.core.ids.IdFormats
import scholarchain.core.model.MatchEntityKind
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*

/** Kinds of blocking key. `code` is the stable two-letter tag in the rendered key; renaming a code
  * changes every key and needs a new policy version.
  *
  *   - Primary keys (one per record): `RESEARCHER_NAME`, `WORK_TITLE_YEAR`.
  *   - Refinement keys (fallbacks that split an oversize primary block): researcher
  *     `RESEARCHER_COAUTHOR`, `RESEARCHER_AFFILIATION`; work `WORK_FULL_TITLE`, `WORK_VENUE`.
  *   - Exact-identifier keys (the exact-ID match path, never split): `RESEARCHER_ORCID`,
  *     `RESEARCHER_OPENALEX`, `WORK_DOI`, `WORK_ARXIV`, `WORK_OPENALEX`.
  */
enum BlockingKeyType(val code: String, val kind: MatchEntityKind, val role: KeyRole):
  case RESEARCHER_NAME extends BlockingKeyType("RN", MatchEntityKind.RESEARCHER, KeyRole.PRIMARY)
  case RESEARCHER_COAUTHOR
      extends BlockingKeyType("RC", MatchEntityKind.RESEARCHER, KeyRole.REFINEMENT)
  case RESEARCHER_AFFILIATION
      extends BlockingKeyType("RA", MatchEntityKind.RESEARCHER, KeyRole.REFINEMENT)
  case RESEARCHER_ORCID extends BlockingKeyType("RO", MatchEntityKind.RESEARCHER, KeyRole.EXACT_ID)
  case RESEARCHER_OPENALEX
      extends BlockingKeyType("RX", MatchEntityKind.RESEARCHER, KeyRole.EXACT_ID)
  case WORK_TITLE_YEAR extends BlockingKeyType("WT", MatchEntityKind.WORK, KeyRole.PRIMARY)
  case WORK_FULL_TITLE extends BlockingKeyType("WF", MatchEntityKind.WORK, KeyRole.REFINEMENT)
  case WORK_VENUE extends BlockingKeyType("WV", MatchEntityKind.WORK, KeyRole.REFINEMENT)
  case WORK_DOI extends BlockingKeyType("WD", MatchEntityKind.WORK, KeyRole.EXACT_ID)
  case WORK_ARXIV extends BlockingKeyType("WA", MatchEntityKind.WORK, KeyRole.EXACT_ID)
  case WORK_OPENALEX extends BlockingKeyType("WO", MatchEntityKind.WORK, KeyRole.EXACT_ID)

object BlockingKeyType:
  def fromCode(code: String): Option[BlockingKeyType] = values.find(_.code == code)

/** Role of a blocking key type. */
enum KeyRole:
  case PRIMARY, REFINEMENT, EXACT_ID

/** One blocking key. Rendered as `<policyVersion>/<code>/<value>`, for example `er-v1/RN/singh|m`.
  *
  * Value alphabet: normalized letters and digits, `_` (a space inside a component), `|` (component
  * separator), `=` (refinement segment tag), and `-` (absent component). Exact-ID values are the
  * `core` stable IDs (for example `doi:10.1007/...`), which may contain `/`; [[BlockingKey.parse]]
  * therefore splits on the first two `/` only. The policy version and code never contain `/`.
  *
  * @param policyVersion
  *   entity-resolution policy version that produced the key (configuration
  *   `scholarchain.entityResolution.policyVersion`).
  */
final case class BlockingKey(policyVersion: String, keyType: BlockingKeyType, value: String):
  def kind: MatchEntityKind = keyType.kind
  def render: String = s"$policyVersion/${keyType.code}/$value"

object BlockingKey:
  /** Inverse of [[BlockingKey.render]]. */
  def parse(rendered: String): Either[ValidationError, BlockingKey] =
    rendered.split("/", 3) match
      case Array(pv, code, value)
          if pv.matches(IdFormats.IdentityVersion) && value.nonEmpty &&
            !value.exists(Character.isWhitespace) =>
        BlockingKeyType
          .fromCode(code)
          .map(t => BlockingKey(pv, t, value))
          .toRight(MalformedStableId("blockingKey", rendered, "blocking key type code"))
      case _ =>
        Left(MalformedStableId("blockingKey", rendered, "<policyVersion>/<code>/<value>"))
