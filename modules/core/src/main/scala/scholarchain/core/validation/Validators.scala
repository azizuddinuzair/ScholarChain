package scholarchain.core.validation

import java.time.Instant

import scala.util.Try
import scala.util.matching.Regex

import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.wire.SchemaVersions

/** Record validators. Each returns every violation found (empty when valid). Wire encoding and
  * decoding (`scholarchain.core.wire.Wire`) always run them.
  */
object Validators:

  /** Accumulates violations for one record. */
  final class Checks(val recordType: String):
    private val errors = Vector.newBuilder[ValidationError]
    def add(e: ValidationError): Unit = errors += e
    def addAll(es: Iterable[ValidationError]): Unit = errors ++= es
    def result: Vector[ValidationError] = errors.result()

    def nonBlank(field: String, value: String): Unit =
      if value == null || value.trim.isEmpty then add(BlankField(field))

    def nonBlankOpt(field: String, value: Option[String]): Unit =
      value.foreach(v => nonBlank(field, v))

    def confidence(field: String, value: Double): Unit =
      if !(value >= 0.0 && value <= 1.0) then add(ConfidenceOutOfRange(field, value))

    def id(field: String, value: String, expected: String)(ok: String => Boolean): Unit =
      if value == null || !ok(value) then
        add(MalformedStableId(field, String.valueOf(value), expected))

    def matches(field: String, value: String, expected: String, r: Regex): Unit =
      id(field, value, expected)(r.matches)

    def workId(field: String, value: String): Unit =
      id(field, value, "work ID")(IdFormats.isWorkId)

    def researcherId(field: String, value: String): Unit =
      id(field, value, "researcher ID")(IdFormats.isResearcherId)

    def entityId(field: String, value: String): Unit =
      id(field, value, "namespaced entity ID")(IdFormats.isEntityId)

    def token(field: String, value: String): Unit =
      matches(field, value, "token ID", IdFormats.Token)

    def window(field: String, w: TimeWindow): Unit =
      if w.startYear > w.endYear then add(InvalidTimeWindow(field, w.startYear, w.endYear))

    def require(cond: Boolean, field: String, reason: => String): Unit =
      if !cond then add(InvalidField(field, reason))

    def schema(found: String, current: String): Unit =
      if found == null || found.isEmpty then add(MissingSchemaVersion(recordType))
      else if !SchemaVersions.supported(current).contains(found) then
        add(UnsupportedSchemaVersion(recordType, found, SchemaVersions.supported(current)))

    /** Provenance must be present, complete, list at least one source reference (distinct, in
      * canonical order), and agree with the record's schema version.
      */
    def provenance(recordSchemaVersion: String, p: Provenance): Unit =
      if p == null then add(MissingProvenance(recordType))
      else
        if p.sources == null || p.sources.isEmpty then
          add(InvalidField("provenance.sources", "must list at least one source reference"))
        else
          p.sources.zipWithIndex.foreach { (ref, i) =>
            val f = s"provenance.sources[$i]"
            if ref == null then add(BlankField(f))
            else
              if ref.dataset == null then add(BlankField(s"$f.dataset"))
              nonBlank(s"$f.sourceRecordId", ref.sourceRecordId)
              nonBlank(s"$f.snapshot", ref.snapshot)
          }
          if !p.sources.contains(null) && p.sources.forall(_.dataset != null) then
            require(
              p.sources == SourceRef.canonical(p.sources),
              "provenance.sources",
              "must be distinct and in canonical order (dataset, sourceRecordId, snapshot)"
            )
        matches("provenance.runId", p.runId, "run ID", IdFormats.RunIdForm)
        nonBlankOpt("provenance.policyVersion", p.policyVersion)
        nonBlankOpt("provenance.modelVersion", p.modelVersion)
        nonBlankOpt("provenance.promptVersion", p.promptVersion)
        if p.schemaVersion != recordSchemaVersion then
          add(SchemaVersionMismatch(recordType, recordSchemaVersion, p.schemaVersion))

    def policyVersionRequired(p: Provenance): Unit =
      if p != null && p.policyVersion.isEmpty then
        add(InvalidField("provenance.policyVersion", "required for this record type"))

  private def checked(recordType: String)(body: Checks => Unit): Vector[ValidationError] =
    val c = Checks(recordType)
    body(c)
    c.result

  private def yearOk(y: Int): Boolean = y >= 1000 && y <= 9999

  def provenance(p: Provenance, recordSchemaVersion: String): Vector[ValidationError] =
    checked("Provenance")(_.provenance(recordSchemaVersion, p))

  def timeWindow(w: TimeWindow): Vector[ValidationError] =
    checked("TimeWindow")(_.window("window", w))

  def authorMention(m: AuthorMention, field: String): Vector[ValidationError] =
    checked("AuthorMention") { c =>
      c.matches(s"$field.mentionId", m.mentionId, "mention ID", IdFormats.MentionIdForm)
      c.require(m.position >= 0, s"$field.position", "must be >= 0")
      c.nonBlank(s"$field.rawName", m.rawName)
      c.nonBlank(s"$field.normalizedName", m.normalizedName)
      m.orcid.foreach(o =>
        c.id(s"$field.orcid", o, "ORCID iD with a valid check character")(Orcid.checksumValid)
      )
      c.nonBlankOpt(s"$field.sourceAuthorId", m.sourceAuthorId)
    }

  def work(r: WorkRecord): Vector[ValidationError] = checked("WorkRecord") { c =>
    c.schema(r.schemaVersion, SchemaVersions.Work)
    c.provenance(r.schemaVersion, r.provenance)
    c.workId("workId", r.workId)
    c.nonBlank("sourceRecordId", r.sourceRecordId)
    c.nonBlank("title", r.title)
    c.nonBlank("normalizedTitle", r.normalizedTitle)
    r.year.foreach(y => c.require(yearOk(y), "year", s"$y is not a four-digit year"))
    r.venueId.foreach(c.entityId("venueId", _))
    r.topicIds.foreach(c.entityId("topicIds", _))
    r.doi.foreach(d => c.id("doi", d, "DOI")(v => WorkId.of(WorkNamespace.DOI, v).isRight))
    // A WorkRecord is read from exactly one source record.
    if r.provenance != null && r.provenance.sources != null && r.provenance.sources.nonEmpty then
      c.require(
        r.provenance.sources.size == 1,
        "provenance.sources",
        "a WorkRecord is read from exactly one source record"
      )
      val ref = r.provenance.sources.head
      if ref != null then
        c.require(r.source == ref.dataset, "source", "must equal provenance.sources[0].dataset")
        c.require(
          r.sourceRecordId == ref.sourceRecordId,
          "sourceRecordId",
          "must equal provenance.sources[0].sourceRecordId"
        )
    r.authors.zipWithIndex.foreach((m, i) => c.addAll(authorMention(m, s"authors[$i]")))
    c.require(
      r.authors.map(_.position) == r.authors.indices.toVector,
      "authors",
      "positions must be 0..n-1 in order"
    )
    c.require(
      r.authors.map(_.mentionId).distinct.size == r.authors.size,
      "authors",
      "duplicate mentionId"
    )
  }

  def canonicalResearcher(r: CanonicalResearcher): Vector[ValidationError] =
    checked("CanonicalResearcher") { c =>
      c.schema(r.schemaVersion, SchemaVersions.CanonicalResearcher)
      c.provenance(r.schemaVersion, r.provenance)
      c.researcherId("researcherId", r.researcherId)
      c.nonBlank("displayName", r.displayName)
      r.orcid.foreach(o =>
        c.id("orcid", o, "ORCID iD with a valid check character")(Orcid.checksumValid)
      )
      r.openAlexAuthorId.foreach(a =>
        c.id("openAlexAuthorId", a, "OpenAlex author ID")(v => ResearcherId.fromOpenAlex(v).isRight)
      )
      c.nonBlankOpt("dblpPersonKey", r.dblpPersonKey)
      c.require(r.mentionIds.nonEmpty, "mentionIds", "must not be empty")
      r.mentionIds.foreach(c.matches("mentionIds", _, "mention ID", IdFormats.MentionIdForm))
      r.institutionIds.foreach(c.entityId("institutionIds", _))
      c.confidence("identityConfidence", r.identityConfidence)
    }

  def authorship(r: AuthorshipRecord): Vector[ValidationError] = checked("AuthorshipRecord") { c =>
    c.schema(r.schemaVersion, SchemaVersions.Authorship)
    c.provenance(r.schemaVersion, r.provenance)
    c.workId("workId", r.workId)
    c.matches("mentionId", r.mentionId, "mention ID", IdFormats.MentionIdForm)
    c.researcherId("researcherId", r.researcherId)
    c.require(r.authorPosition >= 0, "authorPosition", "must be >= 0")
    c.confidence("matchConfidence", r.matchConfidence)
    c.policyVersionRequired(r.provenance)
  }

  def publicationTeam(r: PublicationTeam): Vector[ValidationError] = checked("PublicationTeam") {
    c =>
      c.schema(r.schemaVersion, SchemaVersions.PublicationTeam)
      c.provenance(r.schemaVersion, r.provenance)
      c.workId("workId", r.workId)
      r.year.foreach(y => c.require(yearOk(y), "year", s"$y is not a four-digit year"))
      c.require(r.teamSize >= 1, "teamSize", "must be >= 1")
      r.researcherIds.foreach(c.researcherId("researcherIds", _))
      c.require(
        r.researcherIds.size <= r.teamSize,
        "researcherIds",
        "has more researchers than author positions"
      )
      c.require(
        r.researcherIds == r.researcherIds.distinct.sorted,
        "researcherIds",
        "must be distinct and sorted ascending"
      )
  }

  def coauthorPairCandidate(r: CoauthorPairCandidate): Vector[ValidationError] =
    checked("CoauthorPairCandidate") { c =>
      c.schema(r.schemaVersion, SchemaVersions.CoauthorPairCandidate)
      c.provenance(r.schemaVersion, r.provenance)
      c.researcherId("researcherA", r.researcherA)
      c.researcherId("researcherB", r.researcherB)
      CanonicalPair.check("researcherA/researcherB", r.researcherA, r.researcherB).foreach(c.add)
      c.workId("workId", r.workId)
      r.year.foreach(y => c.require(yearOk(y), "year", s"$y is not a four-digit year"))
      c.require(r.teamSize >= 2, "teamSize", "a coauthor pair needs a team of at least 2")
    }

  def coauthorEdge(r: CoauthorEdge): Vector[ValidationError] = checked("CoauthorEdge") { c =>
    c.schema(r.schemaVersion, SchemaVersions.CoauthorEdge)
    c.provenance(r.schemaVersion, r.provenance)
    c.policyVersionRequired(r.provenance)
    c.researcherId("researcherA", r.researcherA)
    c.researcherId("researcherB", r.researcherB)
    val pairError = CanonicalPair.check("researcherA/researcherB", r.researcherA, r.researcherB)
    pairError.foreach(c.add)
    c.window("window", r.window)
    c.require(r.jointPublicationCount >= 1, "jointPublicationCount", "must be >= 1")
    c.require(
      r.firstCollaborationYear <= r.lastCollaborationYear,
      "firstCollaborationYear",
      "must be <= lastCollaborationYear"
    )
    c.require(
      r.window.contains(r.firstCollaborationYear) && r.window.contains(r.lastCollaborationYear),
      "firstCollaborationYear/lastCollaborationYear",
      s"must lie inside window ${r.window.label}"
    )
    c.require(r.representativeWorkIds.nonEmpty, "representativeWorkIds", "must not be empty")
    r.representativeWorkIds.foreach(c.workId("representativeWorkIds", _))
    c.require(
      r.representativeWorkIds.distinct.size.toLong <= r.jointPublicationCount,
      "representativeWorkIds",
      "has more distinct works than jointPublicationCount"
    )
    c.matches("edgeId", r.edgeId, "coauthor edge ID", IdFormats.CoauthorEdgeIdForm)
    for
      p <- Option(r.provenance)
      policy <- p.policyVersion
      if pairError.isEmpty && r.window.startYear <= r.window.endYear
      expected <- CoauthorEdgeId.of(r.researcherA, r.researcherB, r.window, policy).toOption
      if expected != r.edgeId && IdFormats.CoauthorEdgeIdForm.matches(r.edgeId)
    do c.add(StableIdMismatch("edgeId", r.edgeId, expected))
  }

  /** ResearcherMetrics invariants. With P = publicationCount, C = distinctCoauthorCount, T =
    * totalCoauthorOccurrences, A = averageCoauthorsPerPaper, M = maximumCoauthorsOnOnePaper, W =
    * weightedDegree:
    *   - every count is non-negative and P >= 1;
    *   - C <= W <= T (every edge has weight >= 1; every joint work adds one occurrence);
    *   - W <= C * P (no edge weight exceeds P);
    *   - A = T / P (within 1e-9 relative);
    *   - M <= T <= M * P, so A <= M (the maximum is at least the average);
    *   - maximumTeamWorkIds names works when M > 0, is distinct, and has at most P entries;
    *   - componentSize >= C + 1, and componentSize = 1 when C = 0;
    *   - betweenness finite and >= 0; crossCommunityDegree in [0, C]; participationCoefficient in
    *     [0, 1]; both need a communityId; coreness in [0, C].
    *
    * M > C is allowed: T and M count every author position, resolved or not (see
    * `PublicationTeam.teamSize`), while C counts distinct resolved coauthors only.
    */
  def researcherMetrics(r: ResearcherMetrics): Vector[ValidationError] =
    checked("ResearcherMetrics") { c =>
      c.schema(r.schemaVersion, SchemaVersions.ResearcherMetrics)
      c.provenance(r.schemaVersion, r.provenance)
      c.researcherId("researcherId", r.researcherId)
      c.window("window", r.window)
      c.require(r.publicationCount >= 1, "publicationCount", "must be >= 1")
      c.require(r.distinctCoauthorCount >= 0, "distinctCoauthorCount", "must be >= 0")
      c.require(r.totalCoauthorOccurrences >= 0, "totalCoauthorOccurrences", "must be >= 0")
      c.require(r.weightedDegree >= 0, "weightedDegree", "must be >= 0")
      c.require(r.maximumCoauthorsOnOnePaper >= 0, "maximumCoauthorsOnOnePaper", "must be >= 0")
      c.require(r.componentSize >= 1, "componentSize", "must be >= 1")
      c.require(
        r.distinctCoauthorCount <= r.weightedDegree,
        "weightedDegree",
        "must be >= distinctCoauthorCount (every edge has weight >= 1)"
      )
      c.require(
        r.weightedDegree <= r.totalCoauthorOccurrences,
        "totalCoauthorOccurrences",
        "must be >= weightedDegree"
      )
      if r.distinctCoauthorCount >= 0 && r.publicationCount >= 1 then
        c.require(
          BigInt(r.weightedDegree) <= BigInt(r.distinctCoauthorCount) * BigInt(r.publicationCount),
          "weightedDegree",
          "must be <= distinctCoauthorCount * publicationCount (no edge weight exceeds P_r)"
        )
      c.require(
        r.maximumCoauthorsOnOnePaper <= r.totalCoauthorOccurrences,
        "maximumCoauthorsOnOnePaper",
        "must be <= totalCoauthorOccurrences"
      )
      if r.maximumCoauthorsOnOnePaper >= 0 && r.publicationCount >= 1 then
        c.require(
          BigInt(r.totalCoauthorOccurrences) <=
            BigInt(r.maximumCoauthorsOnOnePaper) * BigInt(r.publicationCount),
          "maximumCoauthorsOnOnePaper",
          "must be >= averageCoauthorsPerPaper (T_r <= M_r * P_r)"
        )
      if r.publicationCount >= 1 then
        val expected = r.totalCoauthorOccurrences.toDouble / r.publicationCount.toDouble
        c.require(
          math.abs(r.averageCoauthorsPerPaper - expected) <= 1e-9 * math.max(1.0, expected),
          "averageCoauthorsPerPaper",
          "must equal totalCoauthorOccurrences / publicationCount"
        )
      c.require(
        r.maximumCoauthorsOnOnePaper <= 0 || r.maximumTeamWorkIds.nonEmpty,
        "maximumTeamWorkIds",
        "must name the works that reach maximumCoauthorsOnOnePaper"
      )
      r.maximumTeamWorkIds.foreach(c.workId("maximumTeamWorkIds", _))
      c.require(
        r.maximumTeamWorkIds.distinct.size == r.maximumTeamWorkIds.size,
        "maximumTeamWorkIds",
        "must not contain duplicates"
      )
      c.require(
        r.maximumTeamWorkIds.size.toLong <= r.publicationCount,
        "maximumTeamWorkIds",
        "has more works than publicationCount"
      )
      c.token("componentId", r.componentId)
      c.require(
        r.componentSize >= r.distinctCoauthorCount + 1,
        "componentSize",
        "must be >= distinctCoauthorCount + 1"
      )
      c.require(
        r.distinctCoauthorCount != 0 || r.componentSize == 1,
        "componentSize",
        "must be 1 for a researcher without coauthors"
      )
      r.communityId.foreach(c.token("communityId", _))
      r.approximateBetweenness.foreach(b =>
        c.require(b >= 0.0 && !b.isInfinite, "approximateBetweenness", "must be finite and >= 0")
      )
      r.crossCommunityDegree.foreach { d =>
        c.require(
          d >= 0 && d <= r.distinctCoauthorCount,
          "crossCommunityDegree",
          "must be in [0, C_r]"
        )
        c.require(r.communityId.isDefined, "crossCommunityDegree", "needs a communityId")
      }
      r.participationCoefficient.foreach { p =>
        c.require(p >= 0.0 && p <= 1.0, "participationCoefficient", "must be in [0, 1]")
        c.require(r.communityId.isDefined, "participationCoefficient", "needs a communityId")
      }
      r.coreness.foreach(k =>
        c.require(
          k >= 0 && k.toLong <= r.distinctCoauthorCount,
          "coreness",
          "must be in [0, C_r] (a k-core member has degree >= k)"
        )
      )
    }

  def venue(r: Venue): Vector[ValidationError] = checked("Venue") { c =>
    c.schema(r.schemaVersion, SchemaVersions.Venue)
    c.provenance(r.schemaVersion, r.provenance)
    c.entityId("venueId", r.venueId)
    c.nonBlank("name", r.name)
    c.nonBlank("normalizedName", r.normalizedName)
  }

  def institution(r: Institution): Vector[ValidationError] = checked("Institution") { c =>
    c.schema(r.schemaVersion, SchemaVersions.Institution)
    c.provenance(r.schemaVersion, r.provenance)
    c.entityId("institutionId", r.institutionId)
    c.nonBlank("name", r.name)
    c.nonBlankOpt("rorId", r.rorId)
    r.countryCode.foreach(cc =>
      c.require(cc.matches("[A-Z]{2}"), "countryCode", "must be an ISO 3166-1 alpha-2 code")
    )
  }

  def topic(r: Topic): Vector[ValidationError] = checked("Topic") { c =>
    c.schema(r.schemaVersion, SchemaVersions.Topic)
    c.provenance(r.schemaVersion, r.provenance)
    c.entityId("topicId", r.topicId)
    c.nonBlank("name", r.name)
    r.parentTopicId.foreach(c.entityId("parentTopicId", _))
  }

  private def features(c: Checks, fs: Map[String, Double]): Unit =
    fs.foreach { (k, v) =>
      c.nonBlank("features key", k)
      c.require(!v.isNaN && !v.isInfinite, s"features.$k", "must be finite")
    }

  /** Checks that `value` has the ID form its typed reference kind requires. */
  private def refId(c: Checks, field: String, kind: MatchRefKind, value: String): Unit =
    kind match
      case MatchRefKind.WORK                             => c.workId(field, value)
      case MatchRefKind.RESEARCHER                       => c.researcherId(field, value)
      case MatchRefKind.VENUE | MatchRefKind.INSTITUTION => c.entityId(field, value)
      case MatchRefKind.MENTION => c.matches(field, value, "mention ID", IdFormats.MentionIdForm)
      case MatchRefKind.SOURCE_AUTHOR_PROFILE =>
        c.matches(
          field,
          value,
          "source author profile ID",
          IdFormats.SourceAuthorProfileIdForm
        )
      case MatchRefKind.SOURCE_RECORD => c.nonBlank(field, value)

  /** Endpoint kinds allowed for each entity kind (see the MatchCandidate scaladoc). */
  private def allowedRefKinds(kind: MatchEntityKind): (Set[MatchRefKind], Set[MatchRefKind]) =
    import MatchRefKind.*
    kind match
      case MatchEntityKind.WORK       => (Set(WORK, SOURCE_RECORD), Set(WORK))
      case MatchEntityKind.RESEARCHER =>
        (
          Set(MENTION, SOURCE_AUTHOR_PROFILE, RESEARCHER, SOURCE_RECORD),
          Set(MENTION, SOURCE_AUTHOR_PROFILE, RESEARCHER)
        )
      case MatchEntityKind.VENUE       => (Set(VENUE, SOURCE_RECORD), Set(VENUE))
      case MatchEntityKind.INSTITUTION => (Set(INSTITUTION, SOURCE_RECORD), Set(INSTITUTION))

  /** Typed endpoint checks shared by MatchCandidate (v3 and later) and MatchDecision (v4 and
    * later): allowed kinds per entity kind, ID form per kind, canonical order for undirected
    * same-kind pairs (MENTION or SOURCE_AUTHOR_PROFILE on both ends), and no self-pairs.
    */
  private def typedEndpoints(
      c: Checks,
      entityKind: MatchEntityKind,
      sourceKind: MatchRefKind,
      sourceId: String,
      targetKind: MatchRefKind,
      targetId: String
  ): Unit =
    val (sourceKinds, targetKinds) = allowedRefKinds(entityKind)
    c.require(
      sourceKinds.contains(sourceKind),
      "sourceKind",
      s"$sourceKind is not a source kind for entityKind $entityKind"
    )
    c.require(
      targetKinds.contains(targetKind),
      "targetKind",
      s"$targetKind is not a target kind for entityKind $entityKind"
    )
    refId(c, "sourceId", sourceKind, sourceId)
    refId(c, "targetId", targetKind, targetId)
    val undirected = sourceKind == targetKind &&
      (sourceKind == MatchRefKind.MENTION || sourceKind == MatchRefKind.SOURCE_AUTHOR_PROFILE)
    if undirected then CanonicalPair.check("sourceId/targetId", sourceId, targetId).foreach(c.add)
    else if sourceId == targetId then c.add(SelfPair("sourceId/targetId", sourceId))

  def matchCandidate(r: MatchCandidate): Vector[ValidationError] = checked("MatchCandidate") { c =>
    c.schema(r.schemaVersion, SchemaVersions.MatchCandidate)
    c.provenance(r.schemaVersion, r.provenance)
    typedEndpoints(c, r.entityKind, r.sourceKind, r.sourceId, r.targetKind, r.targetId)
    c.nonBlank("blockingKey", r.blockingKey)
    c.matches(
      "featureSetVersion",
      r.featureSetVersion,
      "feature set version (lower-case letters, digits, '.', and '-')",
      IdFormats.IdentityVersion.r
    )
    features(c, r.features)
    if r.score == null then c.add(BlankField("score"))
    else r.score.foreach(s => c.confidence("score", s))
  }

  // ---- mention-level records (Phase 4) -----------------------------------------------------

  /** Records read from exactly one work or author source record list exactly one provenance source.
    * Returns that source when the provenance has exactly one well-formed source.
    */
  private def singleSource(c: Checks, p: Provenance): Option[SourceRef] =
    if p == null || p.sources == null || p.sources.isEmpty then None
    else
      c.require(
        p.sources.size == 1,
        "provenance.sources",
        s"a ${c.recordType} is read from exactly one source record"
      )
      p.sources match
        case Vector(ref) if ref != null && ref.dataset != null && ref.sourceRecordId != null =>
          Some(ref)
        case _ => None

  /** Checks a mention ID's form and, when the work source is known, that it equals
    * `MentionId.of(source.dataset, source.sourceRecordId, position)`.
    */
  private def mentionAt(
      c: Checks,
      field: String,
      mentionId: String,
      source: Option[SourceRef],
      position: Int
  ): Unit =
    c.matches(field, mentionId, "mention ID", IdFormats.MentionIdForm)
    for
      src <- source
      if position >= 0 && mentionId != null && IdFormats.MentionIdForm.matches(mentionId)
      expected = MentionId.of(src.dataset, src.sourceRecordId, position)
      if expected != mentionId
    do c.add(StableIdMismatch(field, mentionId, expected))

  private def yearOpt(c: Checks, year: Option[Int]): Unit =
    year.foreach(y => c.require(yearOk(y), "year", s"$y is not a four-digit year"))

  def authorPaper(r: AuthorPaperRecord): Vector[ValidationError] =
    checked("AuthorPaperRecord") { c =>
      c.schema(r.schemaVersion, SchemaVersions.AuthorPaper)
      c.provenance(r.schemaVersion, r.provenance)
      val source = singleSource(c, r.provenance)
      c.workId("workId", r.workId)
      c.require(r.authorPosition >= 0, "authorPosition", "must be >= 0")
      c.require(r.teamSize >= 1, "teamSize", "must be >= 1")
      c.require(r.authorPosition < r.teamSize, "authorPosition", "must be < teamSize")
      mentionAt(c, "mentionId", r.mentionId, source, r.authorPosition)
      c.nonBlank("rawName", r.rawName)
      c.nonBlank("normalizedName", r.normalizedName)
      yearOpt(c, r.year)
      r.orcid.foreach(o =>
        c.id("orcid", o, "ORCID iD with a valid check character")(Orcid.checksumValid)
      )
      c.nonBlankOpt("sourceAuthorId", r.sourceAuthorId)
      c.nonBlankOpt("affiliationRaw", r.affiliationRaw)
    }

  def mentionTeam(r: MentionTeam): Vector[ValidationError] = checked("MentionTeam") { c =>
    c.schema(r.schemaVersion, SchemaVersions.MentionTeam)
    c.provenance(r.schemaVersion, r.provenance)
    val source = singleSource(c, r.provenance)
    c.workId("workId", r.workId)
    yearOpt(c, r.year)
    c.require(r.teamSize >= 1, "teamSize", "must be >= 1")
    c.require(r.mentionIds.size == r.teamSize, "teamSize", "must equal the number of mentionIds")
    c.require(
      r.mentionIds.distinct.size == r.mentionIds.size,
      "mentionIds",
      "duplicate mentionId"
    )
    r.mentionIds.zipWithIndex.foreach((m, i) => mentionAt(c, s"mentionIds[$i]", m, source, i))
  }

  def mentionPairCandidate(r: MentionPairCandidate): Vector[ValidationError] =
    checked("MentionPairCandidate") { c =>
      c.schema(r.schemaVersion, SchemaVersions.MentionPairCandidate)
      c.provenance(r.schemaVersion, r.provenance)
      val source = singleSource(c, r.provenance)
      c.workId("workId", r.workId)
      yearOpt(c, r.year)
      c.require(r.teamSize >= 2, "teamSize", "a coauthor pair needs a team of at least 2")
      CanonicalPair.check("mentionA/mentionB", r.mentionA, r.mentionB).foreach(c.add)
      c.require(
        r.positionA >= 0 && r.positionA < r.teamSize,
        "positionA",
        "must be in [0, teamSize)"
      )
      c.require(
        r.positionB >= 0 && r.positionB < r.teamSize,
        "positionB",
        "must be in [0, teamSize)"
      )
      c.require(r.positionA != r.positionB, "positionA/positionB", "must differ")
      mentionAt(c, "mentionA", r.mentionA, source, r.positionA)
      mentionAt(c, "mentionB", r.mentionB, source, r.positionB)
    }

  private val OpenAlexAuthorBare: Regex = raw"A\d+".r

  def sourceAuthorProfile(r: SourceAuthorProfile): Vector[ValidationError] =
    checked("SourceAuthorProfile") { c =>
      c.schema(r.schemaVersion, SchemaVersions.SourceAuthorProfile)
      c.provenance(r.schemaVersion, r.provenance)
      singleSource(c, r.provenance).foreach(src =>
        c.require(
          src.dataset == r.sourceType,
          "sourceType",
          "must equal provenance.sources[0].dataset"
        )
      )
      SourceAuthorProfileId.normalize(r.sourceType, r.sourceAuthorId) match
        case Left(e)                                             => c.add(e)
        case Right(normalized) if normalized != r.sourceAuthorId =>
          c.add(
            InvalidField("sourceAuthorId", s"must be in normalized form ('$normalized')")
          )
        case Right(_) => ()
      c.matches(
        "profileId",
        r.profileId,
        "source author profile ID",
        IdFormats.SourceAuthorProfileIdForm
      )
      for
        expected <- SourceAuthorProfileId.of(r.sourceType, r.sourceAuthorId).toOption
        if r.profileId != null && IdFormats.SourceAuthorProfileIdForm.matches(r.profileId)
        if expected != r.profileId
      do c.add(StableIdMismatch("profileId", r.profileId, expected))
      c.nonBlankOpt("displayName", r.displayName)
      c.nonBlankOpt("givenNames", r.givenNames)
      c.nonBlankOpt("familyName", r.familyName)
      r.nameVariants.foreach(c.nonBlank("nameVariants", _))
      c.require(
        r.nameVariants.distinct.size == r.nameVariants.size,
        "nameVariants",
        "must not contain duplicates"
      )
      r.orcid.foreach(o =>
        c.id("orcid", o, "ORCID iD with a valid check character")(Orcid.checksumValid)
      )
      r.openAlexAuthorId.foreach(a =>
        c.matches("openAlexAuthorId", a, "OpenAlex author ID (A<digits>)", OpenAlexAuthorBare)
      )
      if r.sourceType == SourceType.ORCID then
        c.require(
          r.orcid.contains(r.sourceAuthorId),
          "orcid",
          "an ORCID profile states its own iD (must equal sourceAuthorId)"
        )
      if r.sourceType == SourceType.OPENALEX then
        c.require(
          r.openAlexAuthorId.contains(r.sourceAuthorId),
          "openAlexAuthorId",
          "an OpenAlex profile states its own author ID (must equal sourceAuthorId)"
        )
      r.affiliations.zipWithIndex.foreach { (a, i) =>
        val f = s"affiliations[$i]"
        c.nonBlank(s"$f.organizationName", a.organizationName)
        a.institutionId.foreach(c.entityId(s"$f.institutionId", _))
        c.nonBlankOpt(s"$f.department", a.department)
        c.nonBlankOpt(s"$f.role", a.role)
        a.startYear.foreach(y =>
          c.require(yearOk(y), s"$f.startYear", s"$y is not a four-digit year")
        )
        a.endYear.foreach(y => c.require(yearOk(y), s"$f.endYear", s"$y is not a four-digit year"))
        for s <- a.startYear; e <- a.endYear if s > e do
          c.add(InvalidTimeWindow(s"$f.startYear/endYear", s, e))
      }
      r.externalIds.zipWithIndex.foreach { (e, i) =>
        c.nonBlank(s"externalIds[$i].idType", e.idType)
        c.nonBlank(s"externalIds[$i].value", e.value)
      }
      c.require(
        r.externalIds == ExternalId.canonical(r.externalIds),
        "externalIds",
        "must be distinct and in canonical order (idType, value)"
      )
    }

  def workText(r: WorkText): Vector[ValidationError] = checked("WorkText") { c =>
    c.schema(r.schemaVersion, SchemaVersions.WorkText)
    c.provenance(r.schemaVersion, r.provenance)
    singleSource(c, r.provenance).foreach { src =>
      c.require(
        src.dataset == r.sourceType,
        "sourceType",
        "must equal provenance.sources[0].dataset"
      )
      c.require(
        src.sourceRecordId == r.sourceRecordId,
        "sourceRecordId",
        "must equal provenance.sources[0].sourceRecordId"
      )
    }
    c.workId("workId", r.workId)
    c.nonBlank("text", r.text)
    c.nonBlank("sourceRecordId", r.sourceRecordId)
    c.nonBlank("reuseBasis", r.reuseBasis)
    c.matches("textHash", r.textHash, "text hash", IdFormats.TextHashForm)
    if r.text != null then
      c.require(r.textHash == TextHash.of(r.text), "textHash", "must equal TextHash.of(text)")
    c.matches("workTextId", r.workTextId, "work text ID", IdFormats.WorkTextIdForm)
    if r.workTextId != null && IdFormats.WorkTextIdForm.matches(r.workTextId) then
      val expected = WorkTextId.of(r.workId, r.textType, r.sourceType, r.sourceRecordId, r.textHash)
      if expected != r.workTextId then c.add(StableIdMismatch("workTextId", r.workTextId, expected))
  }

  def reject(r: RejectRecord): Vector[ValidationError] = checked("RejectRecord") { c =>
    c.schema(r.schemaVersion, SchemaVersions.Reject)
    c.token("stageId", r.stageId)
    c.nonBlankOpt("sourceRecordKey", r.sourceRecordKey)
    c.nonBlankOpt("inputName", r.inputName)
    c.require(
      r.sourceRecordKey.isDefined || r.byteOffset.isDefined,
      "sourceRecordKey/byteOffset",
      "a reject names its source record by key or by byte offset"
    )
    r.byteOffset.foreach { o =>
      c.require(o >= 0, "byteOffset", "must be >= 0")
      c.require(r.inputName.isDefined, "inputName", "required with byteOffset")
    }
    c.nonBlank("detail", r.detail)
    if r.detail != null then
      c.require(
        r.detail.length <= RejectRecord.MaxDetailLength,
        "detail",
        s"must be at most ${RejectRecord.MaxDetailLength} characters"
      )
    r.excerpt.foreach(e =>
      c.require(
        e.length <= RejectRecord.MaxExcerptLength,
        "excerpt",
        s"must be at most ${RejectRecord.MaxExcerptLength} characters"
      )
    )
    r.rawHash.foreach(c.matches("rawHash", _, "text hash", IdFormats.TextHashForm))
    c.matches("runId", r.runId, "run ID", IdFormats.RunIdForm)
    c.nonBlank("snapshot", r.snapshot)
  }

  def matchDecision(r: MatchDecision): Vector[ValidationError] = checked("MatchDecision") { c =>
    c.schema(r.schemaVersion, SchemaVersions.MatchDecision)
    c.provenance(r.schemaVersion, r.provenance)
    c.policyVersionRequired(r.provenance)
    typedEndpoints(c, r.entityKind, r.sourceKind, r.sourceId, r.targetKind, r.targetId)
    if r.matchPath == null then c.add(BlankField("matchPath"))
    else if r.matchPath == MatchPath.LLM_ADJUDICATED && r.provenance != null then
      c.require(
        r.provenance.modelVersion.exists(_.trim.nonEmpty),
        "provenance.modelVersion",
        "is required when matchPath is LLM_ADJUDICATED"
      )
      c.require(
        r.provenance.promptVersion.exists(_.trim.nonEmpty),
        "provenance.promptVersion",
        "is required when matchPath is LLM_ADJUDICATED"
      )
    r.rulesFired.foreach(rule =>
      c.require(
        rule == null || !rule.startsWith(MatchDecision.LegacyMatchPathPrefix),
        "rulesFired",
        s"'$rule': the match path is the matchPath field, not a ${MatchDecision.LegacyMatchPathPrefix} entry"
      )
    )
    c.matches(
      "featureSetVersion",
      r.featureSetVersion,
      "feature set version (lower-case letters, digits, '.', and '-')",
      IdFormats.IdentityVersion.r
    )
    features(c, r.features)
    c.confidence("confidence", r.confidence)
    c.require(r.reasonCodes.nonEmpty, "reasonCodes", "must not be empty")
    r.reasonCodes.foreach(c.nonBlank("reasonCodes", _))
    r.rulesFired.foreach(c.nonBlank("rulesFired", _))
    c.require(Try(Instant.parse(r.decidedAt)).isSuccess, "decidedAt", "must be an ISO-8601 instant")
  }

  def graphNode(r: GraphNode): Vector[ValidationError] = checked("GraphNode") { c =>
    c.schema(r.schemaVersion, SchemaVersions.GraphNode)
    c.provenance(r.schemaVersion, r.provenance)
    c.entityId("nodeId", r.nodeId)
    r.properties.keys.foreach(c.nonBlank("properties key", _))
  }

  def graphEdge(r: GraphEdge): Vector[ValidationError] = checked("GraphEdge") { c =>
    c.schema(r.schemaVersion, SchemaVersions.GraphEdge)
    c.provenance(r.schemaVersion, r.provenance)
    c.policyVersionRequired(r.provenance)
    c.entityId("fromId", r.fromId)
    c.entityId("toId", r.toId)
    val endpointError =
      if r.edgeType.undirected then CanonicalPair.check("fromId/toId", r.fromId, r.toId)
      else if r.fromId == r.toId then Some(SelfPair("fromId/toId", r.fromId))
      else None
    endpointError.foreach(c.add)
    c.require(r.sourceEvidence.nonEmpty, "sourceEvidence", "must not be empty")
    r.sourceEvidence.foreach(c.nonBlank("sourceEvidence", _))
    c.matches("edgeId", r.edgeId, "graph edge ID", IdFormats.GraphEdgeIdForm)
    for
      p <- Option(r.provenance)
      policy <- p.policyVersion
      if endpointError.isEmpty
      expected <- GraphEdgeId.of(r.edgeType, r.fromId, r.toId, policy, r.sourceEvidence).toOption
      if expected != r.edgeId && IdFormats.GraphEdgeIdForm.matches(r.edgeId)
    do c.add(StableIdMismatch("edgeId", r.edgeId, expected))
  }

  private def metricValue(c: Checks, field: String, m: MetricValue): Unit =
    c.require(!m.value.isNaN && !m.value.isInfinite, s"$field.value", "must be finite")
    c.entityId(s"$field.subjectId", m.subjectId)
    c.window(s"$field.window", m.window)

  def evidenceItem(r: EvidenceItem): Vector[ValidationError] = checked("EvidenceItem") { c =>
    c.schema(r.schemaVersion, SchemaVersions.EvidenceItem)
    c.provenance(r.schemaVersion, r.provenance)
    c.matches("evidenceId", r.evidenceId, "evidence ID", IdFormats.EvidenceIdForm)
    r.workId.foreach(c.workId("workId", _))
    r.researcherIds.foreach(c.researcherId("researcherIds", _))
    r.edgeIds.foreach(e =>
      c.id("edgeIds", e, "coauthor or graph edge ID")(v =>
        IdFormats.CoauthorEdgeIdForm.matches(v) || IdFormats.GraphEdgeIdForm.matches(v)
      )
    )
    c.nonBlank("sourceUri", r.sourceUri)
    r.chunkId.foreach(c.matches("chunkId", _, "chunk ID", IdFormats.ChunkIdForm))
    r.graphPath.foreach { path =>
      c.require(path.size >= 2, "graphPath", "must have at least two nodes")
      path.foreach(c.entityId("graphPath", _))
    }
    r.metric.foreach(metricValue(c, "metric", _))
    c.require(
      !r.score.isNaN && !r.score.isInfinite && r.score >= 0.0,
      "score",
      "must be finite and >= 0"
    )
    r.textHash.foreach(c.matches("textHash", _, "text hash", IdFormats.TextHashForm))
    r.text.foreach { t =>
      c.require(r.textHash.contains(TextHash.of(t)), "textHash", "must equal TextHash.of(text)")
    }
    r.evidenceType match
      case EvidenceType.TEXT_CHUNK =>
        c.require(
          r.chunkId.isDefined && r.textHash.isDefined,
          "chunkId",
          "TEXT_CHUNK needs chunkId and textHash"
        )
      case EvidenceType.GRAPH_PATH =>
        c.require(r.graphPath.isDefined, "graphPath", "GRAPH_PATH needs graphPath")
      case EvidenceType.METRIC => c.require(r.metric.isDefined, "metric", "METRIC needs metric")
      case EvidenceType.COAUTHOR_EDGE =>
        c.require(r.edgeIds.nonEmpty, "edgeIds", "COAUTHOR_EDGE needs edgeIds")
      case EvidenceType.SOURCE_RECORD =>
        c.require(r.workId.isDefined, "workId", "SOURCE_RECORD needs workId")
      case _ => ()
  }

  def evidenceBundle(r: EvidenceBundle): Vector[ValidationError] = checked("EvidenceBundle") { c =>
    c.schema(r.schemaVersion, SchemaVersions.EvidenceBundle)
    c.provenance(r.schemaVersion, r.provenance)
    c.token("queryId", r.queryId)
    r.items.foreach(i => c.addAll(evidenceItem(i)))
    val ids = r.items.map(_.evidenceId)
    c.require(ids.distinct.size == ids.size, "items", "duplicate evidenceId")
    c.matches("bundleId", r.bundleId, "evidence bundle ID", IdFormats.EvidenceBundleIdForm)
    val expected = EvidenceBundleId.of(r.queryId, ids)
    if IdFormats.EvidenceBundleIdForm.matches(r.bundleId) && expected != r.bundleId then
      c.add(StableIdMismatch("bundleId", r.bundleId, expected))
  }

  def queryPlan(r: QueryPlan): Vector[ValidationError] = checked("QueryPlan") { c =>
    c.schema(r.schemaVersion, SchemaVersions.QueryPlan)
    c.token("queryId", r.queryId)
    c.require(r.operations.nonEmpty, "operations", "must not be empty")
    c.window("window", r.window)
    r.researcherIds.foreach(c.researcherId("researcherIds", _))
    c.require(r.graphLimit >= 1, "graphLimit", "must be >= 1")
    c.require(r.vectorLimit >= 0, "vectorLimit", "must be >= 0")
    c.require(r.maxPathDepth >= 1, "maxPathDepth", "must be >= 1")
    c.require(
      !r.operations.contains(QueryOperation.RANK_RESEARCHERS) || r.rankingMetric.isDefined,
      "rankingMetric",
      "RANK_RESEARCHERS needs a rankingMetric"
    )
    c.nonBlankOpt("plannerPromptVersion", r.plannerPromptVersion)
    c.nonBlankOpt("plannerModelVersion", r.plannerModelVersion)
  }

  def answerClaim(r: AnswerClaim): Vector[ValidationError] = checked("AnswerClaim") { c =>
    c.schema(r.schemaVersion, SchemaVersions.AnswerClaim)
    c.token("claimId", r.claimId)
    c.nonBlank("text", r.text)
    r.evidenceIds.foreach(c.matches("evidenceIds", _, "evidence ID", IdFormats.EvidenceIdForm))
    r.verificationStatus match
      case VerificationStatus.VERIFIED =>
        c.require(r.evidenceIds.nonEmpty, "evidenceIds", "a VERIFIED claim must cite evidence")
      case VerificationStatus.UNCERTAIN =>
        c.require(
          r.uncertainty.exists(_.trim.nonEmpty),
          "uncertainty",
          "an UNCERTAIN claim must state its uncertainty"
        )
      case _ => ()
  }

  def answerResponse(r: AnswerResponse): Vector[ValidationError] = checked("AnswerResponse") { c =>
    c.schema(r.schemaVersion, SchemaVersions.AnswerResponse)
    c.token("queryId", r.queryId)
    c.nonBlank("summary", r.summary)
    c.window("window", r.window)
    c.matches(
      "evidenceBundleId",
      r.evidenceBundleId,
      "evidence bundle ID",
      IdFormats.EvidenceBundleIdForm
    )
    r.claims.foreach(cl => c.addAll(answerClaim(cl)))
    val claimIds = r.claims.map(_.claimId)
    c.require(claimIds.distinct.size == claimIds.size, "claims", "duplicate claimId")
    r.researchers.zipWithIndex.foreach { (rr, i) =>
      c.researcherId(s"researchers[$i].researcherId", rr.researcherId)
      c.require(rr.rank >= 1, s"researchers[$i].rank", "must be >= 1")
      rr.maximumTeamWorkIds.foreach(c.workId(s"researchers[$i].maximumTeamWorkIds", _))
      rr.bridgeMetric.foreach(metricValue(c, s"researchers[$i].bridgeMetric", _))
      rr.claimIds.foreach(id =>
        c.require(claimIds.contains(id), s"researchers[$i].claimIds", s"unknown claimId '$id'")
      )
    }
  }

  def runManifest(r: RunManifest): Vector[ValidationError] = checked("RunManifest") { c =>
    c.schema(r.schemaVersion, SchemaVersions.RunManifest)
    c.nonBlank("pipeline", r.pipeline)
    c.nonBlank("codeVersion", r.codeVersion)
    c.matches("configHash", r.configHash, "config hash (sha256:<64 hex>)", IdFormats.TextHashForm)
    c.require(r.attempt >= 1, "attempt", "must be >= 1")
    c.matches("runId", r.runId, "run ID", IdFormats.RunIdForm)
    for
      expected <- RunId.of(r.inputs, r.attempt).toOption
      if IdFormats.RunIdForm.matches(r.runId) && expected != r.runId
    do c.add(StableIdMismatch("runId", r.runId, expected))
  }
