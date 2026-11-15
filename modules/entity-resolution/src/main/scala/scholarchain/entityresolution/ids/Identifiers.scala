package scholarchain.entityresolution.ids

import scholarchain.core.ids.{ResearcherId, WorkId}
import scholarchain.core.model.WorkNamespace
import scholarchain.core.validation.ValidationError

/** Identifier normalization for entity resolution.
  *
  * Every function delegates the final normalization and format check to the `core` stable-ID
  * functions ([[scholarchain.core.ids.WorkId]], [[scholarchain.core.ids.ResearcherId]]), which use
  * `Locale.ROOT`. This object adds only the source spellings that `core` does not accept (arXiv and
  * OpenAlex URL forms, `orcid.org/` without a scheme, a `DOI:` label with a space) and the arXiv
  * DOI mapping. A malformed identifier is returned as a `Left`, never dropped silently.
  */
object Identifiers:

  /** DataCite prefix of DOIs that arXiv assigns to its own preprints: `10.48550/arXiv.<id>`. */
  val ArxivDoiPrefix = "doi:10.48550/arxiv."

  private val DoiLabel = "(?i)^doi:\\s+".r
  private val ArxivUrl = "(?i)^(https?://)?(www\\.|export\\.)?arxiv\\.org/(abs|pdf)/".r
  private val ArxivLabel = "(?i)^arxiv:".r
  private val PdfSuffix = "(?i)\\.pdf$".r
  private val OrcidHost = "(?i)^(https?://)?(www\\.)?orcid\\.org/".r
  private val OpenAlexHost =
    "(?i)^(https?://)?(api\\.)?openalex\\.org/((works|authors)/)?".r
  private val OpenAlexLabel = "(?i)^openalex:".r

  /** DOI work ID `doi:<lowercased DOI>` from a bare DOI, `doi:` label, or resolver URL. */
  def doi(raw: String): Either[ValidationError, String] =
    WorkId.of(WorkNamespace.DOI, DoiLabel.replaceFirstIn(raw.trim, "doi:"))

  /** arXiv work ID `arxiv:<id>` without version, from an ID, `arXiv:` label, or abs/pdf URL. */
  def arxiv(raw: String): Either[ValidationError, String] =
    val noUrl = ArxivUrl.replaceFirstIn(raw.trim, "")
    val noLabel = ArxivLabel.replaceFirstIn(noUrl, "")
    WorkId.of(WorkNamespace.ARXIV, PdfSuffix.replaceFirstIn(noLabel, ""))

  /** The arXiv work ID named by an arXiv-assigned DOI (`doi:10.48550/arxiv.2101.00001` ->
    * `arxiv:2101.00001`), when the DOI work ID is one and the ID is well formed.
    */
  def arxivFromDoi(doiWorkId: String): Option[String] =
    if doiWorkId.startsWith(ArxivDoiPrefix) then
      arxiv(doiWorkId.stripPrefix(ArxivDoiPrefix)).toOption
    else None

  /** OpenAlex work ID `openalex:W<digits>` from an ID, label, or URL. */
  def openAlexWork(raw: String): Either[ValidationError, String] =
    WorkId.of(WorkNamespace.OPENALEX, stripOpenAlex(raw))

  /** OpenAlex author ID `openalex:A<digits>` from an ID, label, or URL. */
  def openAlexAuthor(raw: String): Either[ValidationError, String] =
    ResearcherId.fromOpenAlex(stripOpenAlex(raw))

  /** ORCID researcher ID `orcid:<iD>`, checksum-validated (ISO 7064 MOD 11-2) by `core`. */
  def orcid(raw: String): Either[ValidationError, String] =
    ResearcherId.fromOrcid(OrcidHost.replaceFirstIn(raw.trim, ""))

  /** DBLP work ID `dblp:<key>`, verbatim key. */
  def dblpWork(key: String): Either[ValidationError, String] =
    WorkId.of(WorkNamespace.DBLP, key)

  private def stripOpenAlex(raw: String): String =
    OpenAlexLabel.replaceFirstIn(OpenAlexHost.replaceFirstIn(raw.trim, ""), "")
