package scholarchain.core.ids

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

import scholarchain.core.model.*
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*

/** Deterministic hashing used by every hashed stable ID.
  *
  * `hash(tag, c1, ..., cn)` is the lowercase hex SHA-256 (java.security.MessageDigest) of
  * `frame(tag) ++ frame(c1) ++ ... ++ frame(cn)`, where `frame(s)` is the 4-byte big-endian length
  * of the UTF-8 bytes of `s` followed by those bytes. Length framing makes the encoding unambiguous
  * (no separator can collide with content). The tag separates ID kinds. No input is a clock, a
  * random value, or a process-specific value. No step depends on the JVM default locale: every case
  * conversion in stable-ID code uses `Locale.ROOT`, and hex encoding uses no `String.format`.
  */
object StableHash:
  def hash(tag: String, components: Seq[String]): String =
    val digest = MessageDigest.getInstance("SHA-256")
    (tag +: components).foreach { c =>
      val bytes = c.getBytes(StandardCharsets.UTF_8)
      val n = bytes.length
      digest.update(Array((n >>> 24).toByte, (n >>> 16).toByte, (n >>> 8).toByte, n.toByte))
      digest.update(bytes)
    }
    toHex(digest.digest())

  /** Lowercase hex SHA-256 of the UTF-8 bytes of `text`, with no framing. */
  def plainSha256(text: String): String =
    toHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)))

  private val HexDigits = "0123456789abcdef"

  private def toHex(bytes: Array[Byte]): String =
    val sb = new StringBuilder(bytes.length * 2)
    bytes.foreach { b =>
      sb.append(HexDigits.charAt((b >>> 4) & 0x0f))
      sb.append(HexDigits.charAt(b & 0x0f))
    }
    sb.toString

/** Regular expressions for every stable-ID form. */
object IdFormats:
  private val Hex64 = "[0-9a-f]{64}"

  /** One code point allowed in a DOI suffix: anything except Unicode whitespace (the Unicode
    * `White_Space` property and the separator categories Zs, Zl, Zp, such as U+00A0, U+2003,
    * U+3000), control characters (Cc, such as tab, line feed, U+0085), format characters (Cf, such
    * as U+200B, U+200D, U+2060, U+FEFF, U+00AD), and unpaired surrogates (Cs). Java's `\S` without
    * `UNICODE_CHARACTER_CLASS` excludes only ASCII whitespace, so it is not used here (finding D1).
    */
  val DoiSuffixChar = raw"[^\p{IsWhite_Space}\p{Z}\p{Cc}\p{Cf}\p{Cs}]"

  val DoiWorkId = raw"doi:10\.\d{4,9}/$DoiSuffixChar+".r
  val ArxivWorkId = raw"arxiv:(\d{4}\.\d{4,5}|[a-z\-]+(\.[A-Z]{2})?/\d{7})".r
  val DblpWorkId = raw"dblp:[A-Za-z0-9][A-Za-z0-9_\-.'+:]*(/[A-Za-z0-9_\-.'+:]+)+".r
  val OpenAlexWorkId = raw"openalex:W\d+".r
  val OrcidResearcherId = raw"orcid:\d{4}-\d{4}-\d{4}-\d{3}[\dX]".r
  val OpenAlexResearcherId = raw"openalex:A\d+".r
  val IdentityVersion = "[a-z0-9][a-z0-9.\\-]*"
  val ScholarChainResearcherId = s"sc:researcher:$IdentityVersion:$Hex64".r

  /** `<namespace>:<local ID>`. The local ID uses the same code-point rule as a DOI suffix
    * ([[DoiSuffixChar]]): no Unicode whitespace, control, format, or unpaired surrogate code point
    * (finding Q2; ASCII-only `\S` accepted U+00A0, U+2003, U+200B, and others).
    */
  val NamespacedId = raw"[a-z][a-z0-9\-]*:$DoiSuffixChar+".r
  val TextHashForm = s"sha256:$Hex64".r

  /** Runtime-local token IDs (query IDs, claim IDs): no whitespace, bounded alphabet. */
  val Token = raw"[A-Za-z0-9][A-Za-z0-9._:\-]*".r

  def hashed(kind: String): scala.util.matching.Regex = s"sc:$kind:$Hex64".r

  val MentionIdForm = hashed("mention")
  val CoauthorEdgeIdForm = hashed("coauthor-edge")
  val ChunkIdForm = hashed("chunk")
  val GraphEdgeIdForm = hashed("graph-edge")
  val EvidenceIdForm = hashed("evidence")
  val EvidenceBundleIdForm = hashed("evidence-bundle")
  val RunIdForm = hashed("run")
  val SourceAuthorProfileIdForm = hashed("source-author-profile")
  val WorkTextIdForm = hashed("work-text")
  val ComponentIdForm = hashed("component")
  val CommunityIdForm = hashed("community")
  val PathEvidenceIdForm = hashed("path-evidence")

  // Phase 7 storage contracts.
  val ResearcherMetricsNodeIdForm = hashed("researcher-metrics")
  val NeptuneRelationshipIdForm = hashed("neptune-rel")
  val VectorKeyForm = hashed("vector")

  /** Graph window IDs: lower-case letters, digits, and '-', starting with a letter or digit. */
  val WindowIdForm = "[a-z0-9][a-z0-9\\-]*".r

  /** A lowercase hex SHA-256 digest with no prefix (file digests in load manifests). */
  val Sha256Hex = Hex64.r

  def isWorkId(s: String): Boolean =
    DoiWorkId.matches(s) || ArxivWorkId.matches(s) || DblpWorkId.matches(s) ||
      OpenAlexWorkId.matches(s)

  def isResearcherId(s: String): Boolean =
    (OrcidResearcherId.matches(s) && Orcid.checksumValid(s.stripPrefix("orcid:"))) ||
      OpenAlexResearcherId.matches(s) || ScholarChainResearcherId.matches(s)

  /** Any stable entity ID that can be a graph node: work, researcher, mention, chunk, or another
    * namespaced entity ID (venue, institution, topic).
    */
  def isEntityId(s: String): Boolean = isWorkId(s) || isResearcherId(s) || NamespacedId.matches(s)

/** ORCID iD checks (ISO 7064 MOD 11-2 check character). */
object Orcid:
  private val Form = raw"\d{4}-\d{4}-\d{4}-\d{3}[\dX]".r

  def checksumValid(orcid: String): Boolean =
    Form.matches(orcid) && {
      val digits = orcid.filter(_ != '-')
      val total = digits.take(15).foldLeft(0)((acc, ch) => (acc + (ch - '0')) * 2)
      val result = (12 - total % 11) % 11
      val expected = if result == 10 then 'X' else ('0' + result).toChar
      digits(15) == expected
    }

  /** Accepts `0000-...`, `orcid:0000-...`, or an `https://orcid.org/` URL. */
  def normalize(raw: String): Either[ValidationError, String] =
    val bare = raw.trim
      .stripPrefix("https://orcid.org/")
      .stripPrefix("http://orcid.org/")
      .stripPrefix("orcid:")
      .toUpperCase(Locale.ROOT)
    if checksumValid(bare) then Right(bare)
    else Left(MalformedStableId("orcid", raw, "ORCID iD with a valid check character"))

/** Work IDs: `<namespace>:<authoritative source ID>`, never hashed, never time-dependent.
  *
  *   - `doi:<doi>`: DOI without resolver prefix, lowercased with `Locale.ROOT` (DOIs are
  *     case-insensitive; the root locale keeps `I` -> `i` on every JVM, including Turkish ones).
  *   - `arxiv:<id>`: arXiv identifier without version suffix.
  *   - `dblp:<key>`: DBLP record key, verbatim.
  *   - `openalex:W<digits>`: OpenAlex work ID without URL prefix.
  */
object WorkId:
  def of(namespace: WorkNamespace, sourceId: String): Either[ValidationError, String] =
    val raw = sourceId.trim
    val candidate = namespace match
      case WorkNamespace.DOI =>
        val lower = raw.toLowerCase(Locale.ROOT)
        val bare = Seq(
          "https://doi.org/",
          "http://doi.org/",
          "https://dx.doi.org/",
          "http://dx.doi.org/",
          "doi:"
        ).foldLeft(lower)((s, p) => s.stripPrefix(p))
        s"doi:$bare"
      case WorkNamespace.ARXIV =>
        s"arxiv:${raw.stripPrefix("arXiv:").stripPrefix("arxiv:").replaceAll("v\\d+$", "")}"
      case WorkNamespace.DBLP     => s"dblp:$raw"
      case WorkNamespace.OPENALEX =>
        s"openalex:${raw.stripPrefix("https://openalex.org/").toUpperCase(Locale.ROOT)}"
    if IdFormats.isWorkId(candidate) && candidate.startsWith(namespace.prefix + ":") then
      Right(candidate)
    else Left(MalformedStableId("workId", sourceId, s"${namespace.prefix} work identifier"))

  /** Chooses the authoritative work ID among the identifiers a source record carries, in the fixed
    * order DOI, arXiv, DBLP key, OpenAlex ID (cross-source identifiers first, so the same work read
    * from different datasets gets the same ID). A present but malformed identifier is an error,
    * never silently skipped.
    */
  def authoritative(
      doi: Option[String],
      arxivId: Option[String],
      dblpKey: Option[String],
      openAlexId: Option[String]
  ): Either[ValidationError, String] =
    val ordered = Seq(
      WorkNamespace.DOI -> doi,
      WorkNamespace.ARXIV -> arxivId,
      WorkNamespace.DBLP -> dblpKey,
      WorkNamespace.OPENALEX -> openAlexId
    )
    ordered.collectFirst { case (ns, Some(v)) if v.trim.nonEmpty => of(ns, v) } match
      case Some(result) => result
      case None         => Left(BlankField("workId (no DOI, arXiv ID, DBLP key, or OpenAlex ID)"))

/** Researcher IDs.
  *
  *   - `orcid:<iD>` when an ORCID iD has been validated by the entity-resolution policy.
  *   - `openalex:A<digits>` when an OpenAlex author ID has been validated by that policy.
  *   - otherwise `sc:researcher:<identityVersion>:<hash>`, with `hash =
  *     StableHash.hash("scholarchain:researcher-identity", Seq(identityVersion, anchor))`. The
  *     anchor is a deterministic, timestamp-free key chosen by the entity-resolution policy (for
  *     example a DBLP person key or the smallest member mention ID of the identity cluster).
  */
object ResearcherId:
  def fromOrcid(orcid: String): Either[ValidationError, String] =
    Orcid.normalize(orcid).map(o => s"orcid:$o")

  def fromOpenAlex(authorId: String): Either[ValidationError, String] =
    val id =
      s"openalex:${authorId.trim.stripPrefix("https://openalex.org/").toUpperCase(Locale.ROOT)}"
    if IdFormats.OpenAlexResearcherId.matches(id) then Right(id)
    else Left(MalformedStableId("researcherId", authorId, "OpenAlex author ID (A<digits>)"))

  def scholarChainIdentity(
      identityVersion: String,
      anchor: String
  ): Either[ValidationError, String] =
    if !identityVersion.matches(IdFormats.IdentityVersion) then
      Left(MalformedStableId("identityVersion", identityVersion, "identity version"))
    else if anchor.trim.isEmpty then Left(BlankField("anchor"))
    else
      val h = StableHash.hash("scholarchain:researcher-identity", Seq(identityVersion, anchor))
      Right(s"sc:researcher:$identityVersion:$h")

/** Author mention IDs: `sc:mention:<hash>`, `hash = StableHash.hash("scholarchain:mention",
  * Seq(source.toString, sourceRecordId, position.toString))`.
  */
object MentionId:
  def of(source: SourceType, sourceRecordId: String, position: Int): String =
    "sc:mention:" + StableHash.hash(
      "scholarchain:mention",
      Seq(source.toString, sourceRecordId, position.toString)
    )

/** Source author profile IDs: `sc:source-author-profile:<hash>`, `hash =
  * StableHash.hash("scholarchain:source-author-profile", Seq(sourceType.toString, id))`, where `id`
  * is the normalized source author ID ([[SourceAuthorProfileId.normalize]]): for ORCID the bare iD
  * with a valid check character (`0000-0002-1825-0097`, `X` uppercased with `Locale.ROOT`); for
  * OpenAlex `A<digits>` (URL prefix removed, uppercased with `Locale.ROOT`). Only ORCID and
  * OpenAlex author records are profiles. No snapshot or clock is an input, so the same author
  * record keeps its ID across snapshots. A profile ID is never a researcher ID: it names source
  * data, not an identity outcome.
  */
object SourceAuthorProfileId:
  def normalize(sourceType: SourceType, sourceAuthorId: String): Either[ValidationError, String] =
    sourceType match
      case SourceType.ORCID    => Orcid.normalize(sourceAuthorId)
      case SourceType.OPENALEX =>
        val id = sourceAuthorId.trim.stripPrefix("https://openalex.org/").toUpperCase(Locale.ROOT)
        if raw"A\d+".r.matches(id) then Right(id)
        else
          Left(
            MalformedStableId("sourceAuthorId", sourceAuthorId, "OpenAlex author ID (A<digits>)")
          )
      case other =>
        Left(InvalidField("sourceType", s"$other author records are not source author profiles"))

  def of(sourceType: SourceType, sourceAuthorId: String): Either[ValidationError, String] =
    normalize(sourceType, sourceAuthorId).map(id =>
      "sc:source-author-profile:" + StableHash.hash(
        "scholarchain:source-author-profile",
        Seq(sourceType.toString, id)
      )
    )

/** Work text IDs: `sc:work-text:<hash>`, `hash = StableHash.hash("scholarchain:work-text",
  * Seq(workId, textType.toString, sourceType.toString, sourceRecordId, textHash))`, where `textHash
  * = TextHash.of(text)`. The ID is content-addressed: changed text gets a new ID.
  */
object WorkTextId:
  def of(
      workId: String,
      textType: WorkTextType,
      sourceType: SourceType,
      sourceRecordId: String,
      textHash: String
  ): String =
    "sc:work-text:" + StableHash.hash(
      "scholarchain:work-text",
      Seq(workId, textType.toString, sourceType.toString, sourceRecordId, textHash)
    )

/** Coauthor edge IDs: `sc:coauthor-edge:<hash>`, `hash = StableHash.hash("scholarchain:coauthor-
  * edge", Seq(a, b, window.startYear, window.endYear, policyVersion))` where `(a, b)` is the
  * canonical ordering of the two researcher IDs ([[CanonicalPair]]). Argument order does not change
  * the ID; self-pairs are rejected.
  */
object CoauthorEdgeId:
  def of(
      researcher1: String,
      researcher2: String,
      window: TimeWindow,
      policyVersion: String
  ): Either[ValidationError, String] =
    for
      pair <- CanonicalPair.of(researcher1, researcher2)
      _ <-
        if window.startYear > window.endYear then
          Left(InvalidTimeWindow("window", window.startYear, window.endYear))
        else Right(())
      _ <- if policyVersion.trim.isEmpty then Left(BlankField("policyVersion")) else Right(())
    yield "sc:coauthor-edge:" + StableHash.hash(
      "scholarchain:coauthor-edge",
      Seq(pair._1, pair._2, window.startYear.toString, window.endYear.toString, policyVersion)
    )

/** DBLP person names: the base identity of the Phase 6 identity model.
  *
  * A DBLP author element's text is the DBLP person name, including the homonym number DBLP adds to
  * disambiguate persons who share a name (for example `Wei Wang 0001`). The base identity is that
  * string as written (Hadoop's `AuthorPaperRecord.rawName` for DBLP mentions), never normalized, so
  * two DBLP persons never share a base identity.
  */
object DblpPersonName:
  /** A trailing DBLP homonym number: whitespace, then exactly four digits, at the end. */
  private val Homonym = raw"^(.*\S)\s+(\d{4})$$".r

  /** The base identity of a DBLP mention: its raw name, unchanged. Blank names are rejected. */
  def baseIdentity(rawName: String): Either[ValidationError, String] =
    if rawName == null || rawName.trim.isEmpty then Left(BlankField("dblpPersonName"))
    else Right(rawName)

  /** The homonym number of a DBLP person name (for example `0001`), or None. */
  def homonymNumber(name: String): Option[String] = name match
    case Homonym(_, n) => Some(n)
    case _             => None

  /** The name without its homonym number (the name itself when it has none). */
  def withoutHomonymNumber(name: String): String = name match
    case Homonym(base, _) => base
    case _                => name

/** Canonical researcher IDs of a merged identity (Phase 6).
  *
  * Inputs: the researcher's DBLP person names (its base identities, at least one), the validated
  * ORCID iDs and OpenAlex author IDs attached to it, and `sharedExternalIds`, the researcher-ID
  * forms (`orcid:<iD>`, `openalex:A<digits>`) that more than one researcher of the same run
  * carries.
  *
  * Rule:
  *   1. If the researcher carries two or more distinct ORCID iDs, or two or more distinct OpenAlex
  *      author IDs, its external identity is ambiguous: step 3.
  *   2. Otherwise the candidate is `orcid:<iD>` when it has one ORCID iD, else `openalex:A<digits>`
  *      when it has one OpenAlex author ID. A candidate that is not in `sharedExternalIds` is the
  *      ID. A shared candidate never falls back to the other type: step 3.
  *   3. Otherwise `ResearcherId.scholarChainIdentity(identityVersion, "dblp-person:" + n)`, where
  *      `n` is the smallest DBLP person name under `String.compareTo`.
  *
  * No timestamp, run ID, or order of the inputs is used, and two researchers of one run never get
  * the same ID: the anchor names are disjoint, and a shared external ID is never used.
  */
object CanonicalResearcherId:
  val AnchorPrefix: String = "dblp-person:"

  /** The `sc:researcher` anchor of a researcher with these DBLP person names. */
  def anchor(dblpPersonNames: Seq[String]): Either[ValidationError, String] =
    if dblpPersonNames.isEmpty then Left(InvalidField("dblpPersonNames", "must not be empty"))
    else
      dblpPersonNames.find(n => n == null || n.trim.isEmpty) match
        case Some(_) => Left(BlankField("dblpPersonNames"))
        case None    => Right(AnchorPrefix + dblpPersonNames.min)

  private def openAlex(raw: String): Either[ValidationError, String] =
    ResearcherId.fromOpenAlex(raw).map(_.stripPrefix("openalex:"))

  def of(
      identityVersion: String,
      dblpPersonNames: Seq[String],
      orcids: Seq[String],
      openAlexAuthorIds: Seq[String],
      sharedExternalIds: Seq[String]
  ): Either[ValidationError, String] =
    def all[A](xs: Seq[String], f: String => Either[ValidationError, A]) =
      xs.foldLeft[Either[ValidationError, Vector[A]]](Right(Vector.empty)) { (acc, x) =>
        for a <- acc; v <- f(x) yield a :+ v
      }
    for
      a <- anchor(dblpPersonNames)
      os <- all(orcids, Orcid.normalize).map(_.distinct)
      xs <- all(openAlexAuthorIds, openAlex).map(_.distinct)
      fallback <- ResearcherId.scholarChainIdentity(identityVersion, a)
    yield
      val shared = sharedExternalIds.toSet
      val candidate =
        if os.size > 1 || xs.size > 1 then None
        else os.headOption.map("orcid:" + _).orElse(xs.headOption.map("openalex:" + _))
      candidate.filterNot(shared.contains).getOrElse(fallback)

/** Shared input checks of the graph ID functions below. */
private object GraphIdParts:
  /** Window hash components: start year, end year (as in [[CoauthorEdgeId]]). */
  def windowComponents(window: TimeWindow): Either[ValidationError, Seq[String]] =
    if window.startYear > window.endYear then
      Left(InvalidTimeWindow("window", window.startYear, window.endYear))
    else Right(Seq(window.startYear.toString, window.endYear.toString))

  def policy(policyVersion: String): Either[ValidationError, String] =
    if policyVersion == null || policyVersion.trim.isEmpty then Left(BlankField("policyVersion"))
    else Right(policyVersion)

  def nonBlankId(field: String, value: String): Either[ValidationError, String] =
    if value == null || value.trim.isEmpty then Left(BlankField(field)) else Right(value)

import GraphIdParts.*

/** Component IDs: `sc:component:<hash>`, `hash = StableHash.hash("scholarchain:component",
  * Seq(window.startYear, window.endYear, policyVersion, representative))`, where `representative`
  * is the smallest researcher ID in the component (`String.compareTo`).
  */
object ComponentId:
  def of(
      window: TimeWindow,
      policyVersion: String,
      smallestResearcherId: String
  ): Either[ValidationError, String] =
    for
      w <- windowComponents(window)
      p <- policy(policyVersion)
      r <- nonBlankId("smallestResearcherId", smallestResearcherId)
    yield "sc:component:" + StableHash.hash("scholarchain:component", w ++ Seq(p, r))

/** Community IDs: `sc:community:<hash>`, `hash = StableHash.hash("scholarchain:community",
  * Seq(window.startYear, window.endYear, policyVersion, label))`, where `label` is the researcher
  * ID that is the community's final label-propagation label.
  */
object CommunityId:
  def of(
      window: TimeWindow,
      policyVersion: String,
      labelResearcherId: String
  ): Either[ValidationError, String] =
    for
      w <- windowComponents(window)
      p <- policy(policyVersion)
      r <- nonBlankId("labelResearcherId", labelResearcherId)
    yield "sc:community:" + StableHash.hash("scholarchain:community", w ++ Seq(p, r))

/** Path evidence IDs: `sc:path-evidence:<hash>`, `hash =
  * StableHash.hash("scholarchain:path-evidence", Seq(window.startYear, window.endYear,
  * policyVersion, source, target, maxDepth))`. Direction matters (the BFS runs from `source`, and
  * smallest-ID parent tie-breaks depend on it); a self-pair and `maxDepth < 1` are rejected.
  */
object PathEvidenceId:
  def of(
      window: TimeWindow,
      policyVersion: String,
      sourceResearcherId: String,
      targetResearcherId: String,
      maxDepth: Int
  ): Either[ValidationError, String] =
    for
      w <- windowComponents(window)
      p <- policy(policyVersion)
      s <- nonBlankId("sourceResearcherId", sourceResearcherId)
      t <- nonBlankId("targetResearcherId", targetResearcherId)
      _ <- if s == t then Left(SelfPair("sourceResearcherId/targetResearcherId", s)) else Right(())
      _ <- if maxDepth < 1 then Left(InvalidField("maxDepth", "must be >= 1")) else Right(())
    yield "sc:path-evidence:" + StableHash.hash(
      "scholarchain:path-evidence",
      w ++ Seq(p, s, t, maxDepth.toString)
    )

/** Graph run IDs: `sc:run:<hash>` (the run ID form every provenance uses), `hash =
  * StableHash.hash("scholarchain:graph-run", Seq(graphPolicyVersion, configHash) ++
  * map(inputRuns))`, where `map(m) = Seq(m.size) ++ (entries sorted by key, each as key then
  * value)`. The tag differs from [[RunId]]'s, so a graph run ID never equals a pipeline run ID for
  * the same strings. No timestamp, code version, or host value is an input: the same input runs,
  * configuration, and graph policy give the same graph run ID.
  */
object GraphRunId:
  def of(
      inputRuns: Map[String, String],
      configHash: String,
      graphPolicyVersion: String
  ): Either[ValidationError, String] =
    val badRun = inputRuns.toVector.sortBy(_._1).find((_, v) => !IdFormats.RunIdForm.matches(v))
    if inputRuns.isEmpty then Left(InvalidField("inputRuns", "must name at least one input run"))
    else if inputRuns.keys.exists(_.trim.isEmpty) then Left(BlankField("inputRuns key"))
    else if badRun.isDefined then
      Left(MalformedStableId(s"inputRuns.${badRun.get._1}", badRun.get._2, "run ID"))
    else if configHash == null || !IdFormats.TextHashForm.matches(configHash) then
      Left(MalformedStableId("configHash", String.valueOf(configHash), "config hash"))
    else if graphPolicyVersion == null || !graphPolicyVersion.matches(IdFormats.IdentityVersion)
    then
      Left(
        MalformedStableId(
          "graphPolicyVersion",
          String.valueOf(graphPolicyVersion),
          "policy version"
        )
      )
    else
      val runs =
        inputRuns.size.toString +: inputRuns.toSeq.sortBy(_._1).flatMap((k, v) => Seq(k, v))
      Right(
        "sc:run:" + StableHash.hash(
          "scholarchain:graph-run",
          Seq(graphPolicyVersion, configHash) ++ runs
        )
      )

/** ResearcherMetrics node IDs (neptune-load-v1, unchanged in v2):`sc:researcher-metrics:<hash>`,
  * `hash = StableHash.hash("scholarchain:researcher-metrics", Seq(researcherId, windowId))`. One
  * node per researcher and window. The researcher ID must be a well-formed researcher ID and the
  * window ID a window ID; no run ID or clock is an input, so reloading the same metrics row gives
  * the same node.
  */
object ResearcherMetricsNodeId:
  def of(researcherId: String, windowId: String): Either[ValidationError, String] =
    if researcherId == null || !IdFormats.isResearcherId(researcherId) then
      Left(MalformedStableId("researcherId", String.valueOf(researcherId), "researcher ID"))
    else if windowId == null || !IdFormats.WindowIdForm.matches(windowId) then
      Left(MalformedStableId("windowId", String.valueOf(windowId), "window ID"))
    else
      Right(
        "sc:researcher-metrics:" +
          StableHash.hash("scholarchain:researcher-metrics", Seq(researcherId, windowId))
      )

/** Neptune relationship IDs (neptune-load-v1, unchanged in v2) for relationship types whose source
  * rows carry no stable ID of their own (every type except COAUTHORED_WITH, whose ID is the
  * coauthor edge ID): `sc:neptune-rel:<hash>`, `hash =
  * StableHash.hash("scholarchain:neptune-relationship", Seq(relationshipType, startId, endId, n) ++
  * discriminator)`, where `n` is 0 or 1 (whether a discriminator is given). Direction matters
  * (start then end). The discriminator separates relationships between the same two nodes, for
  * example the mention ID of an AUTHORED relationship (one per author mention). Self-relationships
  * and blank IDs are rejected.
  */
object NeptuneRelationshipId:
  private val TypeForm = "[A-Z][A-Z_]*".r

  def of(
      relationshipType: String,
      startId: String,
      endId: String,
      discriminator: Option[String]
  ): Either[ValidationError, String] =
    if relationshipType == null || !TypeForm.matches(relationshipType) then
      Left(
        MalformedStableId(
          "relationshipType",
          String.valueOf(relationshipType),
          "relationship type"
        )
      )
    else if startId == null || startId.trim.isEmpty then Left(BlankField("startId"))
    else if endId == null || endId.trim.isEmpty then Left(BlankField("endId"))
    else if startId == endId then Left(SelfPair("startId/endId", startId))
    else if discriminator.exists(d => d == null || d.trim.isEmpty) then
      Left(BlankField("discriminator"))
    else
      Right(
        "sc:neptune-rel:" + StableHash.hash(
          "scholarchain:neptune-relationship",
          Seq(relationshipType, startId, endId, discriminator.size.toString) ++ discriminator
        )
      )

/** Vector keys (s3-vectors-metadata-v1): `sc:vector:<hash>`, `hash =
  * StableHash.hash("scholarchain:vector", Seq(documentType, entityId, windowId,
  * embeddingModelVersion, textHash))`. The key is content-addressed: the same key always names the
  * same text embedded by the same model, so a key can never silently refer to different text, and a
  * reload of unchanged vectors writes the same keys.
  */
object VectorKey:
  private val DocumentTypeForm = "[a-z][a-z0-9\\-]*".r

  def of(
      documentType: String,
      entityId: String,
      windowId: String,
      embeddingModelVersion: String,
      textHash: String
  ): Either[ValidationError, String] =
    if documentType == null || !DocumentTypeForm.matches(documentType) then
      Left(MalformedStableId("documentType", String.valueOf(documentType), "document type"))
    else if entityId == null || !IdFormats.isEntityId(entityId) then
      Left(MalformedStableId("entityId", String.valueOf(entityId), "entity ID"))
    else if windowId == null || !IdFormats.WindowIdForm.matches(windowId) then
      Left(MalformedStableId("windowId", String.valueOf(windowId), "window ID"))
    else if embeddingModelVersion == null || embeddingModelVersion.trim.isEmpty then
      Left(BlankField("embeddingModelVersion"))
    else if textHash == null || !IdFormats.TextHashForm.matches(textHash) then
      Left(MalformedStableId("textHash", String.valueOf(textHash), "text hash"))
    else
      Right(
        "sc:vector:" + StableHash.hash(
          "scholarchain:vector",
          Seq(documentType, entityId, windowId, embeddingModelVersion, textHash)
        )
      )

/** Embedding run IDs (embedding-run-manifest-v1, Phase 8): `sc:run:<hash>`, `hash =
  * StableHash.hash("scholarchain:embedding-run", Seq(graphRunId, factFilesManifestSha256,
  * templateVersion, embeddingModelVersion))`. The inputs fix exactly which texts are embedded by
  * which model, so a resumed run (after a cap stop or a failure) keeps its ID and its vectors keep
  * one `runId`. No clock, attempt counter, or host value is an input. The tag differs from the
  * pipeline and graph run tags, so the ID never equals another run kind's ID for the same strings.
  */
object EmbeddingRunId:
  def of(
      graphRunId: String,
      factFilesManifestSha256: String,
      templateVersion: String,
      embeddingModelVersion: String
  ): Either[ValidationError, String] =
    if graphRunId == null || !IdFormats.RunIdForm.matches(graphRunId) then
      Left(MalformedStableId("graphRunId", String.valueOf(graphRunId), "run ID"))
    else if factFilesManifestSha256 == null || !IdFormats.Sha256Hex.matches(factFilesManifestSha256)
    then
      Left(
        MalformedStableId(
          "factFilesManifestSha256",
          String.valueOf(factFilesManifestSha256),
          "SHA-256 (64 lower-case hex)"
        )
      )
    else if templateVersion == null || !templateVersion.matches(IdFormats.IdentityVersion) then
      Left(MalformedStableId("templateVersion", String.valueOf(templateVersion), "version"))
    else if embeddingModelVersion == null || embeddingModelVersion.trim.isEmpty then
      Left(BlankField("embeddingModelVersion"))
    else
      Right(
        "sc:run:" + StableHash.hash(
          "scholarchain:embedding-run",
          Seq(graphRunId, factFilesManifestSha256, templateVersion, embeddingModelVersion)
        )
      )

/** Text hashes: `sha256:<lowercase hex SHA-256 of the UTF-8 text>` (no framing). */
object TextHash:
  def of(text: String): String = "sha256:" + StableHash.plainSha256(text)

/** Chunk or profile IDs: `sc:chunk:<hash>`, `hash = StableHash.hash("scholarchain:chunk",
  * Seq(entityId, sourceVersion, documentType, ordinal or "", textHash))`, where `textHash =
  * TextHash.of(text)`.
  */
object ChunkId:
  def of(
      entityId: String,
      sourceVersion: String,
      documentType: String,
      ordinal: Option[Int],
      text: String
  ): String =
    "sc:chunk:" + StableHash.hash(
      "scholarchain:chunk",
      Seq(entityId, sourceVersion, documentType, ordinal.fold("")(_.toString), TextHash.of(text))
    )

/** Graph edge IDs: `sc:graph-edge:<hash>`, `hash = StableHash.hash("scholarchain:graph-edge",
  * Seq(edgeType, e1, e2, policyVersion, n, s1, ..., sn))`. For undirected edge types `(e1, e2)` is
  * the canonical order of the endpoints; for directed types it is `(fromId, toId)`. `s1..sn` are
  * the distinct source-evidence IDs sorted ascending, so evidence order does not change the ID.
  */
object GraphEdgeId:
  def of(
      edgeType: EdgeType,
      fromId: String,
      toId: String,
      policyVersion: String,
      sourceEvidence: Seq[String]
  ): Either[ValidationError, String] =
    val endpoints =
      if edgeType.undirected then CanonicalPair.of(fromId, toId)
      else if fromId == toId then Left(SelfPair("endpoints", fromId))
      else Right((fromId, toId))
    endpoints.map { case (e1, e2) =>
      val evidence = sourceEvidence.distinct.sorted
      "sc:graph-edge:" + StableHash.hash(
        "scholarchain:graph-edge",
        Seq(edgeType.toString, e1, e2, policyVersion, evidence.size.toString) ++ evidence
      )
    }

/** Evidence IDs: `sc:evidence:<hash>`, `hash = StableHash.hash("scholarchain:evidence",
  * Seq(evidenceType, sourceVersion, contentHash, n, subject1, ..., subjectn))`. Subject order is
  * kept, because a path's order is part of its meaning.
  */
object EvidenceId:
  def of(
      evidenceType: EvidenceType,
      subjectIds: Seq[String],
      sourceVersion: String,
      contentHash: String
  ): String =
    "sc:evidence:" + StableHash.hash(
      "scholarchain:evidence",
      Seq(evidenceType.toString, sourceVersion, contentHash, subjectIds.size.toString) ++
        subjectIds
    )

/** Evidence bundle IDs: `sc:evidence-bundle:<hash>`, `hash =
  * StableHash.hash("scholarchain:evidence-bundle", Seq(queryId, n, e1, ..., en))` over the distinct
  * evidence IDs sorted ascending.
  */
object EvidenceBundleId:
  def of(queryId: String, evidenceIds: Seq[String]): String =
    val ids = evidenceIds.distinct.sorted
    "sc:evidence-bundle:" + StableHash.hash(
      "scholarchain:evidence-bundle",
      Seq(queryId, ids.size.toString) ++ ids
    )

/** Run IDs: `sc:run:<hash>`, computed from the run content and an explicit attempt number, and
  * nothing else: `hash = StableHash.hash("scholarchain:run", Seq(schemaVersion, pipeline,
  * codeVersion, configHash, attempt) ++ map(inputSnapshots) ++ map(policyVersions) ++
  * map(parameters))`, where `map(m) = Seq(m.size) ++ (entries sorted by key, each as key then
  * value)`. No clock, random value, or host value is an input.
  *
  * The attempt number is a required parameter with no default, so no caller can silently reuse an
  * earlier run ID by forgetting it. Core never allocates attempts: the Phase 13 automation scripts
  * (infra-engineer) allocate the attempt number (the next unused number for the same run content)
  * and passes it to the job, which records it in [[RunManifest.attempt]]. A deliberate re-execution
  * with identical inputs therefore gets a new run ID.
  */
object RunId:
  /** @param inputs
    *   run content (every [[RunManifest]] field except `runId` and `attempt`).
    * @param attempt
    *   attempt number allocated by the Phase 13 automation scripts (infra-engineer); must be >= 1.
    */
  def of(inputs: RunInputs, attempt: Int): Either[ValidationError, String] =
    if attempt < 1 then Left(InvalidField("attempt", "must be >= 1"))
    else
      def map(m: Map[String, String]): Seq[String] =
        m.size.toString +: m.toSeq.sortBy(_._1).flatMap((k, v) => Seq(k, v))
      Right(
        "sc:run:" + StableHash.hash(
          "scholarchain:run",
          Seq(
            inputs.schemaVersion,
            inputs.pipeline,
            inputs.codeVersion,
            inputs.configHash,
            attempt.toString
          ) ++ map(inputs.inputSnapshots) ++ map(inputs.policyVersions) ++
            map(inputs.parameters)
        )
      )
