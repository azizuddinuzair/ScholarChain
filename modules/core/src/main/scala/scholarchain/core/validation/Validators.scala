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
      if w == null then add(BlankField(field))
      else if w.startYear > w.endYear then add(InvalidTimeWindow(field, w.startYear, w.endYear))

    def windowId(field: String, value: String): Unit =
      matches(field, value, "window ID (lower-case letters, digits, '-')", IdFormats.WindowIdForm)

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
      c.require(
        r.mentionIds.distinct.size == r.mentionIds.size,
        "mentionIds",
        "must not contain duplicates"
      )
      r.institutionIds.foreach(c.entityId("institutionIds", _))
      c.confidence("identityConfidence", r.identityConfidence)
      c.policyVersionRequired(r.provenance)
      // DBLP person names (base identities).
      r.dblpPersonNames.foreach(c.nonBlank("dblpPersonNames", _))
      c.require(r.dblpPersonNames.nonEmpty, "dblpPersonNames", "must not be empty")
      c.require(
        r.dblpPersonNames == r.dblpPersonNames.distinct.sorted,
        "dblpPersonNames",
        "must be distinct and sorted ascending"
      )
      // Merge status and cluster size.
      val names = r.dblpPersonNames.size
      r.mergeStatus match
        case MergeStatus.MERGED =>
          c.require(names >= 2, "dblpPersonNames", "a MERGED researcher has at least two names")
          c.require(
            r.mergeClusterSize == names,
            "mergeClusterSize",
            "must equal the number of dblpPersonNames when MERGED"
          )
        case MergeStatus.UNMERGED =>
          c.require(names == 1, "dblpPersonNames", "an UNMERGED researcher has exactly one name")
          c.require(r.mergeClusterSize == 1, "mergeClusterSize", "must be 1 when UNMERGED")
        case MergeStatus.REJECTED_OVERSIZE | MergeStatus.REJECTED_CONFLICT |
            MergeStatus.REJECTED_ID_CONFLICT | MergeStatus.REJECTED_HOMONYM =>
          c.require(names == 1, "dblpPersonNames", s"a ${r.mergeStatus} researcher has one name")
          c.require(
            r.mergeClusterSize >= 2,
            "mergeClusterSize",
            s"must be >= 2 when ${r.mergeStatus} (a rejected cluster has several names)"
          )
        case null => c.add(BlankField("mergeStatus"))
      decisionCounts(
        c,
        r.identityStatus,
        "identityStatus",
        r.acceptedDecisionCount,
        r.unresolvedDecisionCount,
        r.conflictDecisionCount,
        r.rejectedDecisionCount
      )
      c.require(r.internalRejectedPairCount >= 0, "internalRejectedPairCount", "must be >= 0")
      c.require(
        r.internalRejectedPairCount <= r.rejectedDecisionCount,
        "internalRejectedPairCount",
        "must be <= rejectedDecisionCount"
      )
      // External IDs and the researcher ID rule (CanonicalResearcherId).
      researcherExternalIds(c, "externalIds", r.externalIds)
      val orcids = r.externalIds.filter(_.idType == ExternalIdTypes.Orcid).map(_.value)
      val openAlex = r.externalIds.filter(_.idType == ExternalIdTypes.OpenAlex).map(_.value)
      c.require(
        r.orcid == (if orcids.size == 1 then orcids.headOption else None),
        "orcid",
        "must be the single ORCID in externalIds, or None when there is not exactly one"
      )
      c.require(
        r.openAlexAuthorId == (if openAlex.size == 1 then openAlex.headOption else None),
        "openAlexAuthorId",
        "must be the single OPENALEX ID in externalIds, or None when there is not exactly one"
      )
      if r.researcherId != null then
        if r.researcherId.startsWith("orcid:") then
          c.require(
            orcids == Vector(r.researcherId.stripPrefix("orcid:")) && openAlex.size <= 1,
            "researcherId",
            "an orcid: researcher ID needs exactly that one ORCID and at most one OPENALEX ID"
          )
        else if r.researcherId.startsWith("openalex:") then
          c.require(
            orcids.isEmpty && openAlex == Vector(r.researcherId.stripPrefix("openalex:")),
            "researcherId",
            "an openalex: researcher ID needs no ORCID and exactly that one OPENALEX ID"
          )
        else if IdFormats.ScholarChainResearcherId.matches(r.researcherId) &&
          r.dblpPersonNames.nonEmpty && !r.dblpPersonNames.exists(n => n == null || n.isBlank)
        then
          val version = r.researcherId.stripPrefix("sc:researcher:").takeWhile(_ != ':')
          for
            a <- CanonicalResearcherId.anchor(r.dblpPersonNames).toOption
            expected <- ResearcherId.scholarChainIdentity(version, a).toOption
            if expected != r.researcherId
          do c.add(StableIdMismatch("researcherId", r.researcherId, expected))
    }

  /** The identity status implied by decision counts: CONFLICT when any CONFLICT decision touches
    * the subject, else UNRESOLVED when any UNRESOLVED decision does, else ACCEPTED. Counts are >= 0.
    */
  private def decisionCounts(
      c: Checks,
      status: MatchOutcome,
      statusField: String,
      accepted: Long,
      unresolved: Long,
      conflict: Long,
      rejected: Long
  ): Unit =
    c.require(accepted >= 0, "acceptedDecisionCount", "must be >= 0")
    c.require(unresolved >= 0, "unresolvedDecisionCount", "must be >= 0")
    c.require(conflict >= 0, "conflictDecisionCount", "must be >= 0")
    c.require(rejected >= 0, "rejectedDecisionCount", "must be >= 0")
    val expected =
      if conflict > 0 then MatchOutcome.CONFLICT
      else if unresolved > 0 then MatchOutcome.UNRESOLVED
      else MatchOutcome.ACCEPTED
    c.require(
      status == expected,
      statusField,
      s"must be $expected: CONFLICT when a CONFLICT decision touches it, else UNRESOLVED when an " +
        "UNRESOLVED decision does, else ACCEPTED"
    )

  /** Researcher external IDs: idType ORCID (bare iD, valid check character) or OPENALEX
    * (`A<digits>`), distinct and in canonical order.
    */
  private def researcherExternalIds(c: Checks, field: String, ids: Vector[ExternalId]): Unit =
    ids.zipWithIndex.foreach { (e, i) =>
      val f = s"$field[$i]"
      if e == null then c.add(BlankField(f))
      else
        e.idType match
          case ExternalIdTypes.Orcid =>
            c.id(s"$f.value", e.value, "ORCID iD with a valid check character")(Orcid.checksumValid)
          case ExternalIdTypes.OpenAlex =>
            c.matches(s"$f.value", e.value, "OpenAlex author ID (A<digits>)", OpenAlexAuthorBare)
          case other =>
            c.add(
              InvalidField(
                s"$f.idType",
                s"'$other' is not a researcher external ID type " +
                  s"(${ExternalIdTypes.all.toVector.sorted.mkString(", ")})"
              )
            )
    }
    if !ids.contains(null) then
      c.require(
        ids == ExternalId.canonical(ids),
        field,
        "must be distinct and in canonical order (idType, value)"
      )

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
    c.windowId("windowId", r.windowId)
    c.window("window", r.window)
    c.require(r.jointPublicationCount >= 1, "jointPublicationCount", "must be >= 1")
    c.require(
      r.supportRowCount == r.jointPublicationCount,
      "supportRowCount",
      "must equal jointPublicationCount (one support row per joint work)"
    )
    c.require(
      r.representativeWorkIds.distinct.size == r.representativeWorkIds.size,
      "representativeWorkIds",
      "must not contain duplicates"
    )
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

  /** ResearcherMetrics invariants (v3). With P = publicationCount, C = distinctCoauthorCount, T =
    * totalCoauthorOccurrences, A = averageCoauthorsPerPaper, M = maximumCoauthorsOnOnePaper, W =
    * weightedDegree:
    *   - every count is non-negative and P >= 1;
    *   - C <= W <= T (every edge has weight >= 1; every joint work adds one occurrence);
    *   - W <= C * P (no edge weight exceeds P);
    *   - A = T / P (within 1e-9 relative);
    *   - M <= T <= M * P, so A <= M (the maximum is at least the average);
    *   - M <= C: T and M count distinct canonical researchers (n_w - 1), so a work's coauthors are
    *     among the researcher's distinct coauthors;
    *   - maximumTeamWorkCount in [1, P]; maximumTeamWorkIds non-empty, distinct, sorted ascending,
    *     and at most maximumTeamWorkCount entries;
    *   - componentSize >= C + 1, and componentSize = 1 when C = 0; componentId and communityId have
    *     the `ComponentId` and `CommunityId` forms;
    *   - communitySize in [1, componentSize]; crossCommunityDegree in [0, C];
    *     distinctOtherCommunityCount in [0, crossCommunityDegree], 0 exactly when
    *     crossCommunityDegree is 0; every community field needs a communityId;
    *   - participationCoefficient in [0, 1 - 1/C] (0 when C <= 1, and 0 when crossCommunityDegree
    *     is 0); bridgeScore equals participationCoefficient;
    *   - betweenness finite and >= 0; coreness in [0, C].
    */
  def researcherMetrics(r: ResearcherMetrics): Vector[ValidationError] =
    checked("ResearcherMetrics") { c =>
      c.schema(r.schemaVersion, SchemaVersions.ResearcherMetrics)
      c.provenance(r.schemaVersion, r.provenance)
      c.policyVersionRequired(r.provenance)
      c.researcherId("researcherId", r.researcherId)
      c.windowId("windowId", r.windowId)
      c.window("window", r.window)
      c.require(
        r.maximumCoauthorsOnOnePaper <= r.distinctCoauthorCount,
        "maximumCoauthorsOnOnePaper",
        "must be <= distinctCoauthorCount (n_w counts distinct canonical researchers)"
      )
      c.require(
        r.maximumTeamWorkCount >= 1 && r.maximumTeamWorkCount <= r.publicationCount,
        "maximumTeamWorkCount",
        "must be in [1, publicationCount] (at least one work reaches the maximum)"
      )
      c.require(
        r.maximumTeamWorkIds.size.toLong <= r.maximumTeamWorkCount,
        "maximumTeamWorkIds",
        "has more works than maximumTeamWorkCount"
      )
      c.require(
        r.maximumTeamWorkIds == r.maximumTeamWorkIds.sorted,
        "maximumTeamWorkIds",
        "must be sorted ascending"
      )
      c.matches("componentId", r.componentId, "component ID", IdFormats.ComponentIdForm)
      r.communityId.foreach(c.matches("communityId", _, "community ID", IdFormats.CommunityIdForm))
      r.communitySize.foreach { s =>
        c.require(
          s >= 1 && s <= r.componentSize,
          "communitySize",
          "must be in [1, componentSize] (a community lies inside one component)"
        )
        c.require(r.communityId.isDefined, "communitySize", "needs a communityId")
      }
      r.distinctOtherCommunityCount.foreach { d =>
        c.require(r.communityId.isDefined, "distinctOtherCommunityCount", "needs a communityId")
        c.require(d >= 0, "distinctOtherCommunityCount", "must be >= 0")
        r.crossCommunityDegree.foreach { x =>
          c.require(
            d <= x && ((d == 0) == (x == 0)),
            "distinctOtherCommunityCount",
            "must be in [0, crossCommunityDegree], and 0 exactly when crossCommunityDegree is 0"
          )
        }
      }
      r.participationCoefficient.foreach { p =>
        val cr = r.distinctCoauthorCount
        if cr <= 1 then c.require(p == 0.0, "participationCoefficient", "must be 0 when C_r <= 1")
        else
          c.require(
            p <= 1.0 - 1.0 / cr.toDouble + 1e-12,
            "participationCoefficient",
            "must be <= 1 - 1/C_r"
          )
        r.crossCommunityDegree.foreach { x =>
          if x == 0 then
            c.require(
              math.abs(p) <= 1e-12,
              "participationCoefficient",
              "must be 0 when every coauthor is in the researcher's own community"
            )
        }
      }
      r.bridgeScore.foreach { b =>
        c.require(
          r.participationCoefficient.contains(b),
          "bridgeScore",
          "must equal participationCoefficient"
        )
      }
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
        r.maximumTeamWorkIds.nonEmpty,
        "maximumTeamWorkIds",
        "must name the works that reach maximumCoauthorsOnOnePaper (at least one)"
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

  // ---- Phase 6 graph records -----------------------------------------------------------------

  /** Common checks of a graph data record: schema, provenance with a graph policy version, and its
    * window (`windowId` form, start <= end). Returns the policy version when present.
    */
  private def graphRecord(
      c: Checks,
      schemaVersion: String,
      current: String,
      p: Provenance,
      windowId: String,
      window: TimeWindow
  ): Option[String] =
    c.schema(schemaVersion, current)
    c.provenance(schemaVersion, p)
    c.policyVersionRequired(p)
    c.windowId("windowId", windowId)
    c.window("window", window)
    Option(p).flatMap(_.policyVersion)

  private def windowOk(w: TimeWindow): Boolean = w != null && w.startYear <= w.endYear

  private def nonNegative(c: Checks, fields: (String, Long)*): Unit =
    fields.foreach((f, v) => c.require(v >= 0, f, "must be >= 0"))

  private def distinctSorted(c: Checks, field: String, xs: Vector[String]): Unit =
    c.require(xs == xs.distinct.sorted, field, "must be distinct and sorted ascending")

  private def finiteIn(c: Checks, field: String, v: Double, lo: Double, hi: Double): Unit =
    c.require(!v.isNaN && v >= lo && v <= hi, field, s"must be in [$lo, $hi]")

  /** Recomputes a coauthor edge ID and reports a mismatch (when the inputs are well formed). */
  private def edgeIdMatches(
      c: Checks,
      field: String,
      edgeId: String,
      a: String,
      b: String,
      window: TimeWindow,
      policy: Option[String]
  ): Unit =
    c.matches(field, edgeId, "coauthor edge ID", IdFormats.CoauthorEdgeIdForm)
    for
      pv <- policy
      if windowOk(window) && edgeId != null && IdFormats.CoauthorEdgeIdForm.matches(edgeId)
      expected <- CoauthorEdgeId.of(a, b, window, pv).toOption
      if expected != edgeId
    do c.add(StableIdMismatch(field, edgeId, expected))

  def mentionResolution(r: MentionResolution): Vector[ValidationError] =
    checked("MentionResolution") { c =>
      c.schema(r.schemaVersion, SchemaVersions.MentionResolution)
      c.provenance(r.schemaVersion, r.provenance)
      c.policyVersionRequired(r.provenance)
      c.matches("mentionId", r.mentionId, "mention ID", IdFormats.MentionIdForm)
      c.workId("workId", r.workId)
      c.require(r.authorPosition >= 0, "authorPosition", "must be >= 0")
      c.researcherId("researcherId", r.researcherId)
      c.nonBlank("dblpPersonName", r.dblpPersonName)
      c.require(
        (r.resolutionPath == ResolutionPath.ACCEPTED_LINK_MERGE) ==
          (r.mergeStatus == MergeStatus.MERGED),
        "resolutionPath",
        "must be ACCEPTED_LINK_MERGE exactly when mergeStatus is MERGED"
      )
      c.require(
        !r.acceptedMatchPaths.contains(MatchPath.LLM_ADJUDICATED),
        "acceptedMatchPaths",
        "must not contain LLM_ADJUDICATED (LLM-adjudicated decisions count as UNRESOLVED)"
      )
      c.require(
        !r.acceptedMatchPaths.contains(null) &&
          r.acceptedMatchPaths == r.acceptedMatchPaths.distinct.sortBy(_.ordinal),
        "acceptedMatchPaths",
        "must be distinct and in MatchPath declaration order"
      )
      c.require(
        r.acceptedMatchPaths.isEmpty || r.acceptedDecisionCount >= 1,
        "acceptedMatchPaths",
        "must be empty when no ACCEPTED decision touches the mention"
      )
      c.require(
        r.acceptedMatchPaths.nonEmpty || r.acceptedDecisionCount == 0,
        "acceptedMatchPaths",
        "must list the paths of the ACCEPTED decisions that touch the mention"
      )
      c.confidence("confidence", r.confidence)
      decisionCounts(
        c,
        r.resolutionStatus,
        "resolutionStatus",
        r.acceptedDecisionCount,
        r.unresolvedDecisionCount,
        r.conflictDecisionCount,
        r.rejectedDecisionCount
      )
    }

  def coauthorEdgeSupport(r: CoauthorEdgeSupport): Vector[ValidationError] =
    checked("CoauthorEdgeSupport") { c =>
      val policy = graphRecord(
        c,
        r.schemaVersion,
        SchemaVersions.CoauthorEdgeSupport,
        r.provenance,
        r.windowId,
        r.window
      )
      c.researcherId("researcherA", r.researcherA)
      c.researcherId("researcherB", r.researcherB)
      val pairError = CanonicalPair.check("researcherA/researcherB", r.researcherA, r.researcherB)
      pairError.foreach(c.add)
      c.workId("workId", r.workId)
      if windowOk(r.window) then
        c.require(r.window.contains(r.year), "year", s"must lie inside window ${r.window.label}")
      if pairError.isEmpty then
        edgeIdMatches(c, "edgeId", r.edgeId, r.researcherA, r.researcherB, r.window, policy)
      else c.matches("edgeId", r.edgeId, "coauthor edge ID", IdFormats.CoauthorEdgeIdForm)
    }

  private def sizeHistogram(c: Checks, field: String, buckets: Vector[SizeBucket]): Unit =
    buckets.zipWithIndex.foreach { (b, i) =>
      val f = s"$field[$i]"
      c.require(b.minSize >= 1, s"$f.minSize", "must be >= 1")
      b.maxSize.foreach(m => c.require(m >= b.minSize, s"$f.maxSize", "must be >= minSize"))
      c.require(b.count >= 0, s"$f.count", "must be >= 0")
    }
    buckets.sliding(2).foreach {
      case Vector(a, b) =>
        c.require(
          a.maxSize.exists(_ < b.minSize),
          field,
          "buckets must be ascending and non-overlapping (only the last may be open-ended)"
        )
      case _ => ()
    }

  def componentSummary(r: ComponentSummary): Vector[ValidationError] =
    checked("ComponentSummary") { c =>
      graphRecord(
        c,
        r.schemaVersion,
        SchemaVersions.ComponentSummary,
        r.provenance,
        r.windowId,
        r.window
      )
      nonNegative(
        c,
        "researcherCount" -> r.researcherCount,
        "componentCount" -> r.componentCount,
        "largestComponentSize" -> r.largestComponentSize,
        "singletonCount" -> r.singletonCount
      )
      c.require(r.iterations >= 0, "iterations", "must be >= 0")
      c.require(
        r.componentCount <= r.researcherCount,
        "componentCount",
        "must be <= researcherCount"
      )
      c.require(
        r.singletonCount <= r.componentCount,
        "singletonCount",
        "must be <= componentCount"
      )
      c.require(
        r.largestComponentSize <= r.researcherCount,
        "largestComponentSize",
        "must be <= researcherCount"
      )
      c.require(
        (r.researcherCount == 0) == (r.componentCount == 0) &&
          (r.researcherCount == 0) == r.largestComponentId.isEmpty &&
          (r.researcherCount == 0) == (r.largestComponentSize == 0),
        "largestComponentId",
        "must be present, with a positive size and component count, exactly when there are " +
          "researchers"
      )
      r.largestComponentId.foreach(
        c.matches("largestComponentId", _, "component ID", IdFormats.ComponentIdForm)
      )
      val expected =
        if r.researcherCount > 0 then r.largestComponentSize.toDouble / r.researcherCount else 0.0
      c.require(
        math.abs(r.largestComponentFraction - expected) <= 1e-9,
        "largestComponentFraction",
        "must equal largestComponentSize / researcherCount"
      )
      sizeHistogram(c, "sizeHistogram", r.sizeHistogram)
      c.require(
        r.sizeHistogram.map(_.count).sum == r.componentCount,
        "sizeHistogram",
        "bucket counts must sum to componentCount"
      )
    }

  def community(r: CommunityRecord): Vector[ValidationError] =
    checked("CommunityRecord") { c =>
      val policy =
        graphRecord(
          c,
          r.schemaVersion,
          SchemaVersions.Community,
          r.provenance,
          r.windowId,
          r.window
        )
      c.researcherId("labelResearcherId", r.labelResearcherId)
      c.matches("componentId", r.componentId, "component ID", IdFormats.ComponentIdForm)
      c.matches("communityId", r.communityId, "community ID", IdFormats.CommunityIdForm)
      for
        pv <- policy
        if windowOk(r.window) && r.communityId != null &&
          IdFormats.CommunityIdForm.matches(r.communityId)
        expected <- CommunityId.of(r.window, pv, r.labelResearcherId).toOption
        if expected != r.communityId
      do c.add(StableIdMismatch("communityId", r.communityId, expected))
      c.require(r.memberCount >= 1, "memberCount", "must be >= 1")
      nonNegative(
        c,
        "internalEdgeCount" -> r.internalEdgeCount,
        "crossCommunityEdgeCount" -> r.crossCommunityEdgeCount
      )
      c.require(
        BigInt(r.internalEdgeCount) * 2 <= BigInt(r.memberCount) * BigInt(r.memberCount - 1),
        "internalEdgeCount",
        "must be <= memberCount * (memberCount - 1) / 2"
      )
      c.require(
        r.internalJointPublicationCount >= r.internalEdgeCount,
        "internalJointPublicationCount",
        "must be >= internalEdgeCount (every edge has weight >= 1)"
      )
    }

  def communityLink(r: CommunityLink): Vector[ValidationError] =
    checked("CommunityLink") { c =>
      graphRecord(
        c,
        r.schemaVersion,
        SchemaVersions.CommunityLink,
        r.provenance,
        r.windowId,
        r.window
      )
      c.matches("communityA", r.communityA, "community ID", IdFormats.CommunityIdForm)
      c.matches("communityB", r.communityB, "community ID", IdFormats.CommunityIdForm)
      CanonicalPair.check("communityA/communityB", r.communityA, r.communityB).foreach(c.add)
      c.require(r.edgeCount >= 1, "edgeCount", "must be >= 1")
      c.require(
        r.jointPublicationCount >= r.edgeCount,
        "jointPublicationCount",
        "must be >= edgeCount"
      )
    }

  private def pathHop(
      c: Checks,
      f: String,
      h: PathHop,
      window: TimeWindow,
      policy: Option[String]
  ): Unit =
    c.researcherId(s"$f.fromResearcherId", h.fromResearcherId)
    c.researcherId(s"$f.toResearcherId", h.toResearcherId)
    if h.fromResearcherId == h.toResearcherId then
      c.add(SelfPair(s"$f.fromResearcherId/toResearcherId", h.fromResearcherId))
    else
      edgeIdMatches(c, s"$f.edgeId", h.edgeId, h.fromResearcherId, h.toResearcherId, window, policy)
    c.require(h.jointPublicationCount >= 1, s"$f.jointPublicationCount", "must be >= 1")
    c.require(
      h.firstCollaborationYear <= h.lastCollaborationYear,
      s"$f.firstCollaborationYear",
      "must be <= lastCollaborationYear"
    )
    if windowOk(window) then
      c.require(
        window.contains(h.firstCollaborationYear) && window.contains(h.lastCollaborationYear),
        s"$f.firstCollaborationYear/lastCollaborationYear",
        s"must lie inside window ${window.label}"
      )
    c.require(h.representativeWorkIds.nonEmpty, s"$f.representativeWorkIds", "must not be empty")
    h.representativeWorkIds.foreach(c.workId(s"$f.representativeWorkIds", _))
    c.require(
      h.representativeWorkIds.distinct.size == h.representativeWorkIds.size &&
        h.representativeWorkIds.size.toLong <= h.jointPublicationCount,
      s"$f.representativeWorkIds",
      "must be distinct and at most jointPublicationCount"
    )

  /** Shared path-shape checks of [[PathEvidence]] and [[PathFact]]. */
  private def pathShape(
      c: Checks,
      source: String,
      target: String,
      status: PathStatus,
      hopCount: Option[Int],
      researcherIds: Vector[String],
      maxDepth: Option[Int]
  ): Unit =
    c.researcherId("sourceResearcherId", source)
    c.researcherId("targetResearcherId", target)
    if source == target then c.add(SelfPair("sourceResearcherId/targetResearcherId", source))
    researcherIds.foreach(c.researcherId("researcherIds", _))
    status match
      case PathStatus.CONNECTED =>
        hopCount match
          case None    => c.add(InvalidField("hopCount", "required when CONNECTED"))
          case Some(n) =>
            c.require(
              n >= 1 && maxDepth.forall(n <= _),
              "hopCount",
              "must be in [1, maxDepth] when CONNECTED"
            )
            c.require(
              researcherIds.size == n + 1,
              "researcherIds",
              "must list hopCount + 1 researchers when CONNECTED"
            )
        c.require(
          researcherIds.headOption.contains(source) && researcherIds.lastOption.contains(target),
          "researcherIds",
          "must start at the source and end at the target"
        )
        c.require(
          researcherIds.distinct.size == researcherIds.size,
          "researcherIds",
          "must not repeat a researcher (a shortest path is simple)"
        )
      case PathStatus.NOT_CONNECTED_WITHIN_MAX_DEPTH =>
        c.require(hopCount.isEmpty, "hopCount", "must be None when not connected")
        c.require(researcherIds.isEmpty, "researcherIds", "must be empty when not connected")
      case null => c.add(BlankField("status"))

  def pathEvidence(r: PathEvidence): Vector[ValidationError] =
    checked("PathEvidence") { c =>
      val policy = graphRecord(
        c,
        r.schemaVersion,
        SchemaVersions.PathEvidence,
        r.provenance,
        r.windowId,
        r.window
      )
      c.require(r.maxDepth >= 1, "maxDepth", "must be >= 1")
      c.require(
        r.selections.nonEmpty && !r.selections.contains(null) &&
          r.selections == r.selections.distinct.sortBy(_.ordinal),
        "selections",
        "must be non-empty, distinct, and in PathSelection declaration order"
      )
      pathShape(
        c,
        r.sourceResearcherId,
        r.targetResearcherId,
        r.status,
        r.hopCount,
        r.researcherIds,
        Some(r.maxDepth)
      )
      if r.status == PathStatus.CONNECTED then
        c.require(
          r.hops.size == r.hopCount.getOrElse(-1),
          "hops",
          "must have hopCount entries when CONNECTED"
        )
        r.hops.zipWithIndex.foreach { (h, i) =>
          val f = s"hops[$i]"
          pathHop(c, f, h, r.window, policy)
          c.require(
            r.researcherIds.lift(i).contains(h.fromResearcherId) &&
              r.researcherIds.lift(i + 1).contains(h.toResearcherId),
            f,
            "must join researcherIds(i) to researcherIds(i + 1)"
          )
        }
      else c.require(r.hops.isEmpty, "hops", "must be empty when not connected")
      c.matches(
        "pathEvidenceId",
        r.pathEvidenceId,
        "path evidence ID",
        IdFormats.PathEvidenceIdForm
      )
      for
        pv <- policy
        if windowOk(r.window) && r.pathEvidenceId != null &&
          IdFormats.PathEvidenceIdForm.matches(r.pathEvidenceId)
        expected <- PathEvidenceId
          .of(r.window, pv, r.sourceResearcherId, r.targetResearcherId, r.maxDepth)
          .toOption
        if expected != r.pathEvidenceId
      do c.add(StableIdMismatch("pathEvidenceId", r.pathEvidenceId, expected))
    }

  def distanceEstimate(r: DistanceEstimate): Vector[ValidationError] =
    checked("DistanceEstimate") { c =>
      graphRecord(
        c,
        r.schemaVersion,
        SchemaVersions.DistanceEstimate,
        r.provenance,
        r.windowId,
        r.window
      )
      c.matches("componentId", r.componentId, "component ID", IdFormats.ComponentIdForm)
      c.require(r.componentSize >= 1, "componentSize", "must be >= 1")
      c.require(r.requestedSources >= 1, "requestedSources", "must be >= 1")
      c.require(
        r.sourcesUsed >= 0 && r.sourcesUsed <= r.requestedSources &&
          r.sourcesUsed.toLong <= r.componentSize,
        "sourcesUsed",
        "must be in [0, min(requestedSources, componentSize)]"
      )
      c.require(r.depthCap >= 1, "depthCap", "must be >= 1")
      c.require(r.unreachedWithinCap >= 0, "unreachedWithinCap", "must be >= 0")
      c.require(
        r.truncated == (r.unreachedWithinCap > 0),
        "truncated",
        "must be true exactly when unreachedWithinCap > 0"
      )
      val h = r.distanceHistogram
      h.zipWithIndex.foreach { (d, i) =>
        c.require(
          d.distance >= 1 && d.distance <= r.depthCap,
          s"distanceHistogram[$i].distance",
          "must be in [1, depthCap]"
        )
        c.require(d.pairCount >= 1, s"distanceHistogram[$i].pairCount", "must be >= 1")
      }
      c.require(
        h.map(_.distance) == h.map(_.distance).distinct.sorted,
        "distanceHistogram",
        "distances must be strictly ascending"
      )
      val reached = h.map(d => BigInt(d.pairCount)).sum
      c.require(
        reached + r.unreachedWithinCap <=
          BigInt(r.sourcesUsed) * BigInt(math.max(0L, r.componentSize - 1)),
        "distanceHistogram",
        "reached plus unreached pairs must be <= sourcesUsed * (componentSize - 1)"
      )
      if h.isEmpty then
        c.require(
          r.estimatedAveragePathLength.isEmpty && r.effectiveDiameter90.isEmpty,
          "estimatedAveragePathLength",
          "must be None (with effectiveDiameter90) when no pair was reached"
        )
      else if h.forall(_.pairCount >= 1) then
        val mean = h.map(d => BigDecimal(d.distance) * BigDecimal(d.pairCount)).sum /
          BigDecimal(reached)
        c.require(
          r.estimatedAveragePathLength.exists(a => math.abs(a - mean.toDouble) <= 1e-9),
          "estimatedAveragePathLength",
          "must equal the mean distance over reached pairs"
        )
        val cumulative = h.scanLeft(BigInt(0))(_ + _.pairCount).tail
        val p90 = h.zip(cumulative).collectFirst {
          case (d, cum) if cum * 10 >= reached * 9 => d.distance
        }
        c.require(
          r.effectiveDiameter90 == p90,
          "effectiveDiameter90",
          "must be the smallest distance covering at least 90% of reached pairs"
        )
    }

  def temporalTrend(r: TemporalTrendRow): Vector[ValidationError] =
    checked("TemporalTrendRow") { c =>
      graphRecord(
        c,
        r.schemaVersion,
        SchemaVersions.TemporalTrend,
        r.provenance,
        r.windowId,
        r.window
      )
      nonNegative(
        c,
        "researcherCount" -> r.researcherCount,
        "workCount" -> r.workCount,
        "authoredEdgeCount" -> r.authoredEdgeCount,
        "coauthorEdgeCount" -> r.coauthorEdgeCount,
        "maxTeamSize" -> r.maxTeamSize,
        "communityCount" -> r.communityCount,
        "yearlessWorksExcluded" -> r.yearlessWorksExcluded
      )
      finiteIn(c, "largestComponentFraction", r.largestComponentFraction, 0.0, 1.0)
      c.require(
        r.communityCount <= r.researcherCount,
        "communityCount",
        "must be <= researcherCount"
      )
      c.require(
        r.authoredEdgeCount >= r.workCount,
        "authoredEdgeCount",
        "must be >= workCount (every work has an author)"
      )
      if r.workCount == 0 then
        c.require(
          r.meanTeamSize == 0.0 && r.maxTeamSize == 0,
          "meanTeamSize",
          "must be 0 (with maxTeamSize) when there are no works"
        )
      else
        c.require(
          !r.meanTeamSize.isNaN && r.meanTeamSize >= 1.0 && r.meanTeamSize <= r.maxTeamSize.toDouble,
          "meanTeamSize",
          "must be in [1, maxTeamSize]"
        )
      finiteIn(c, "meanCoreness", r.meanCoreness, 0.0, Double.MaxValue)
    }

  private def temporalPoint(c: Checks, field: String, p: TemporalPoint): Unit =
    c.require(p.distinctCoauthorCount >= 0, s"$field.distinctCoauthorCount", "must be >= 0")
    c.require(
      !p.averageCoauthorsPerPaper.isNaN && p.averageCoauthorsPerPaper >= 0.0,
      s"$field.averageCoauthorsPerPaper",
      "must be >= 0"
    )
    c.require(
      p.maximumCoauthorsOnOnePaper >= 0 &&
        p.maximumCoauthorsOnOnePaper <= p.distinctCoauthorCount,
      s"$field.maximumCoauthorsOnOnePaper",
      "must be in [0, distinctCoauthorCount]"
    )
    p.coreness.foreach(k =>
      c.require(
        k >= 0 && k.toLong <= p.distinctCoauthorCount,
        s"$field.coreness",
        "must be in [0, distinctCoauthorCount]"
      )
    )
    p.participationCoefficient.foreach(finiteIn(c, s"$field.participationCoefficient", _, 0.0, 1.0))

  def researcherTemporalDelta(r: ResearcherTemporalDelta): Vector[ValidationError] =
    checked("ResearcherTemporalDelta") { c =>
      c.schema(r.schemaVersion, SchemaVersions.ResearcherTemporalDelta)
      c.provenance(r.schemaVersion, r.provenance)
      c.policyVersionRequired(r.provenance)
      c.researcherId("researcherId", r.researcherId)
      c.require(r.allYearsRank >= 1, "allYearsRank", "must be >= 1")
      c.windowId("fromWindowId", r.fromWindowId)
      c.windowId("toWindowId", r.toWindowId)
      c.window("fromWindow", r.fromWindow)
      c.window("toWindow", r.toWindow)
      c.require(r.fromWindowId != r.toWindowId, "toWindowId", "must differ from fromWindowId")
      if windowOk(r.fromWindow) && windowOk(r.toWindow) then
        c.require(
          r.fromWindow.endYear < r.toWindow.startYear,
          "fromWindow/toWindow",
          "fromWindow must end before toWindow starts (consecutive dated windows)"
        )
      c.require(
        r.from.isDefined || r.to.isDefined,
        "from/to",
        "at least one window must have a value"
      )
      r.from.foreach(temporalPoint(c, "from", _))
      r.to.foreach(temporalPoint(c, "to", _))
    }

  private def rankedCounts[A](
      c: Checks,
      field: String,
      xs: Vector[A],
      id: A => String,
      count: A => Long,
      checkId: String => Unit
  ): Unit =
    xs.foreach(x => checkId(id(x)))
    xs.zipWithIndex.foreach((x, i) => c.require(count(x) >= 1, s"$field[$i]", "count must be >= 1"))
    c.require(xs.map(id).distinct.size == xs.size, field, "must not repeat an ID")
    c.require(
      xs == xs.sortBy(x => (-count(x), id(x))),
      field,
      "must be ordered by count descending, then ID ascending"
    )

  def researcherFact(r: ResearcherFact): Vector[ValidationError] =
    checked("ResearcherFact") { c =>
      graphRecord(
        c,
        r.schemaVersion,
        SchemaVersions.ResearcherFact,
        r.provenance,
        r.windowId,
        r.window
      )
      c.researcherId("researcherId", r.researcherId)
      c.nonBlank("displayName", r.displayName)
      r.dblpPersonNames.foreach(c.nonBlank("dblpPersonNames", _))
      c.require(r.dblpPersonNames.nonEmpty, "dblpPersonNames", "must not be empty")
      distinctSorted(c, "dblpPersonNames", r.dblpPersonNames)
      researcherExternalIds(c, "externalIds", r.externalIds)
      c.require(r.publicationCount >= 1, "publicationCount", "must be >= 1")
      nonNegative(
        c,
        "distinctCoauthorCount" -> r.distinctCoauthorCount,
        "maximumCoauthorsOnOnePaper" -> r.maximumCoauthorsOnOnePaper,
        "weightedDegree" -> r.weightedDegree
      )
      c.require(
        !r.averageCoauthorsPerPaper.isNaN && r.averageCoauthorsPerPaper >= 0.0,
        "averageCoauthorsPerPaper",
        "must be >= 0"
      )
      c.matches("componentId", r.componentId, "component ID", IdFormats.ComponentIdForm)
      c.require(
        r.componentSize >= r.distinctCoauthorCount + 1,
        "componentSize",
        "must be >= distinctCoauthorCount + 1"
      )
      r.communityId.foreach(c.matches("communityId", _, "community ID", IdFormats.CommunityIdForm))
      r.coreness.foreach(k =>
        c.require(
          k >= 0 && k.toLong <= r.distinctCoauthorCount,
          "coreness",
          "must be in [0, distinctCoauthorCount]"
        )
      )
      r.participationCoefficient.foreach(finiteIn(c, "participationCoefficient", _, 0.0, 1.0))
      rankedCounts(
        c,
        "topCoauthors",
        r.topCoauthors,
        _.researcherId,
        _.jointPublicationCount,
        c.researcherId("topCoauthors", _)
      )
      c.require(
        !r.topCoauthors.exists(_.researcherId == r.researcherId),
        "topCoauthors",
        "must not list the researcher itself"
      )
      c.require(
        r.topCoauthors.size.toLong <= r.distinctCoauthorCount,
        "topCoauthors",
        "must have at most distinctCoauthorCount entries"
      )
      rankedCounts(c, "topVenues", r.topVenues, _.id, _.count, c.entityId("topVenues", _))
      r.representativeWorkIds.foreach(c.workId("representativeWorkIds", _))
      c.require(
        r.representativeWorkIds.distinct.size == r.representativeWorkIds.size &&
          r.representativeWorkIds.size.toLong <= r.publicationCount,
        "representativeWorkIds",
        "must be distinct and at most publicationCount"
      )
      r.topicIds.foreach(c.entityId("topicIds", _))
      distinctSorted(c, "topicIds", r.topicIds)
      r.institutionIds.foreach(c.entityId("institutionIds", _))
      distinctSorted(c, "institutionIds", r.institutionIds)
    }

  def communityFact(r: CommunityFact): Vector[ValidationError] =
    checked("CommunityFact") { c =>
      graphRecord(
        c,
        r.schemaVersion,
        SchemaVersions.CommunityFact,
        r.provenance,
        r.windowId,
        r.window
      )
      c.matches("communityId", r.communityId, "community ID", IdFormats.CommunityIdForm)
      c.require(r.memberCount >= 1, "memberCount", "must be >= 1")
      c.require(r.crossCommunityEdgeCount >= 0, "crossCommunityEdgeCount", "must be >= 0")
      r.topMembers.foreach(m =>
        c.require(m.distinctCoauthorCount >= 0, "topMembers", "distinctCoauthorCount must be >= 0")
      )
      r.topMembers.foreach(m => c.researcherId("topMembers", m.researcherId))
      c.require(
        r.topMembers.map(_.researcherId).distinct.size == r.topMembers.size,
        "topMembers",
        "must not repeat a researcher"
      )
      c.require(
        r.topMembers == r.topMembers.sortBy(m => (-m.distinctCoauthorCount, m.researcherId)),
        "topMembers",
        "must be ordered by distinctCoauthorCount descending, then researcher ID ascending"
      )
      c.require(
        r.topMembers.size.toLong <= r.memberCount,
        "topMembers",
        "must have at most memberCount entries"
      )
      rankedCounts(c, "topVenues", r.topVenues, _.id, _.count, c.entityId("topVenues", _))
      r.topicIds.foreach(c.entityId("topicIds", _))
      distinctSorted(c, "topicIds", r.topicIds)
      r.representativeWorkIds.foreach(c.workId("representativeWorkIds", _))
      c.require(
        r.representativeWorkIds.distinct.size == r.representativeWorkIds.size,
        "representativeWorkIds",
        "must not contain duplicates"
      )
    }

  def pathFact(r: PathFact): Vector[ValidationError] =
    checked("PathFact") { c =>
      graphRecord(c, r.schemaVersion, SchemaVersions.PathFact, r.provenance, r.windowId, r.window)
      c.matches(
        "pathEvidenceId",
        r.pathEvidenceId,
        "path evidence ID",
        IdFormats.PathEvidenceIdForm
      )
      pathShape(
        c,
        r.sourceResearcherId,
        r.targetResearcherId,
        r.status,
        r.hopCount,
        r.researcherIds,
        None
      )
      c.require(
        r.displayNames.size == r.researcherIds.size,
        "displayNames",
        "must name every researcher in researcherIds"
      )
      r.displayNames.foreach(c.nonBlank("displayNames", _))
      r.representativeWorkIds.foreach(c.workId("representativeWorkIds", _))
      c.require(
        r.representativeWorkIds.distinct.size == r.representativeWorkIds.size,
        "representativeWorkIds",
        "must not contain duplicates"
      )
      if r.status == PathStatus.CONNECTED then
        c.require(
          r.totalJointPublicationCount >= r.hopCount.getOrElse(0).toLong,
          "totalJointPublicationCount",
          "must be >= hopCount (every hop has a joint work)"
        )
        c.require(
          r.firstCollaborationYear.isDefined && r.lastCollaborationYear.isDefined,
          "firstCollaborationYear/lastCollaborationYear",
          "required when CONNECTED"
        )
        for f <- r.firstCollaborationYear; l <- r.lastCollaborationYear do
          c.require(f <= l, "firstCollaborationYear", "must be <= lastCollaborationYear")
          if windowOk(r.window) then
            c.require(
              r.window.contains(f) && r.window.contains(l),
              "firstCollaborationYear/lastCollaborationYear",
              s"must lie inside window ${r.window.label}"
            )
      else
        c.require(
          r.totalJointPublicationCount == 0 && r.firstCollaborationYear.isEmpty &&
            r.lastCollaborationYear.isEmpty && r.representativeWorkIds.isEmpty,
          "totalJointPublicationCount",
          "must be 0, with no years and no works, when not connected"
        )
    }

  def workFact(r: WorkFact): Vector[ValidationError] =
    checked("WorkFact") { c =>
      graphRecord(c, r.schemaVersion, SchemaVersions.WorkFact, r.provenance, r.windowId, r.window)
      c.workId("workId", r.workId)
      c.nonBlank("title", r.title)
      if windowOk(r.window) then
        c.require(r.window.contains(r.year), "year", s"must lie inside window ${r.window.label}")
      r.venueId.foreach(c.entityId("venueId", _))
      c.require(r.authorResearcherIds.nonEmpty, "authorResearcherIds", "must not be empty")
      r.authorResearcherIds.foreach(c.researcherId("authorResearcherIds", _))
      c.require(
        r.authorResearcherIds.distinct.size == r.authorResearcherIds.size,
        "authorResearcherIds",
        "must not contain duplicates"
      )
      c.require(
        r.teamSize == r.authorResearcherIds.size,
        "teamSize",
        "must equal the number of distinct canonical researchers"
      )
      r.topicIds.foreach(c.entityId("topicIds", _))
      distinctSorted(c, "topicIds", r.topicIds)
    }

  private def namedWindows(c: Checks, field: String, ws: Vector[NamedWindow]): Unit =
    ws.zipWithIndex.foreach { (w, i) =>
      c.windowId(s"$field[$i].windowId", w.windowId)
      c.window(s"$field[$i].window", w.window)
    }
    c.require(
      ws.map(_.windowId).distinct.size == ws.size,
      field,
      "window IDs must be distinct"
    )

  def graphRunManifest(r: GraphRunManifest): Vector[ValidationError] =
    checked("GraphRunManifest") { c =>
      c.schema(r.schemaVersion, SchemaVersions.GraphRunManifest)
      c.matches(
        "graphPolicyVersion",
        r.graphPolicyVersion,
        "policy version (lower-case letters, digits, '.', and '-')",
        IdFormats.IdentityVersion.r
      )
      c.nonBlank("codeVersion", r.codeVersion)
      c.matches("configHash", r.configHash, "config hash (sha256:<64 hex>)", IdFormats.TextHashForm)
      c.require(r.inputRuns.nonEmpty, "inputRuns", "must name at least one input run")
      r.inputRuns.toVector.sortBy(_._1).foreach { (k, v) =>
        c.nonBlank("inputRuns key", k)
        c.matches(s"inputRuns.$k", v, "run ID", IdFormats.RunIdForm)
      }
      c.require(
        r.inputSchemaVersions
          .get(GraphRunManifest.MatchDecisionInput)
          .contains(GraphRunManifest.RequiredMatchDecisionSchema),
        s"inputSchemaVersions.${GraphRunManifest.MatchDecisionInput}",
        s"must be ${GraphRunManifest.RequiredMatchDecisionSchema}"
      )
      c.require(
        r.inputPolicyVersions.get(GraphRunManifest.EntityResolutionPolicy).exists(!_.isBlank),
        s"inputPolicyVersions.${GraphRunManifest.EntityResolutionPolicy}",
        "must name the entity-resolution policy version"
      )
      (r.inputSchemaVersions ++ r.inputPolicyVersions ++ r.parameters).foreach((k, _) =>
        c.nonBlank("map key", k)
      )
      c.require(r.windows.nonEmpty, "windows", "must list at least one window")
      namedWindows(c, "windows", r.windows)
      r.counters.toVector
        .sortBy(_._1)
        .foreach((k, v) => c.require(v >= 0, s"counters.$k", "must be >= 0"))
      r.invariants.foreach(i => c.nonBlank("invariants.name", i.name))
      c.require(
        r.invariants.map(_.name).distinct.size == r.invariants.size,
        "invariants",
        "invariant names must be distinct"
      )
      r.stageMetrics.zipWithIndex.foreach { (s, i) =>
        nonNegative(
          c,
          s"stageMetrics[$i].stageId" -> s.stageId.toLong,
          s"stageMetrics[$i].attemptId" -> s.attemptId.toLong,
          s"stageMetrics[$i].numTasks" -> s.numTasks.toLong,
          s"stageMetrics[$i].shuffleReadBytes" -> s.shuffleReadBytes,
          s"stageMetrics[$i].shuffleWriteBytes" -> s.shuffleWriteBytes,
          s"stageMetrics[$i].durationMs" -> s.durationMs
        )
      }
      c.matches("graphRunId", r.graphRunId, "run ID", IdFormats.RunIdForm)
      for
        expected <- GraphRunId.of(r.inputRuns, r.configHash, r.graphPolicyVersion).toOption
        if r.graphRunId != null && IdFormats.RunIdForm.matches(r.graphRunId) &&
          expected != r.graphRunId
      do c.add(StableIdMismatch("graphRunId", r.graphRunId, expected))
    }

  /** A relative path with '/' separators, no empty, '.', or '..' segment, no scheme or drive. */
  private def relativePath(c: Checks, field: String, p: String): Unit =
    val ok = p != null && p.nonEmpty && !p.startsWith("/") && !p.contains('\\') &&
      !p.matches("^[A-Za-z][A-Za-z0-9+.\\-]*:.*") &&
      p.split("/", -1).forall(s => s.nonEmpty && s != "." && s != "..") &&
      p.forall(ch => ch > ' ' && ch != '\u007f')
    c.require(ok, field, "must be a relative path with no '.', '..', or empty segment")

  def loadManifest(r: LoadManifest): Vector[ValidationError] =
    checked("LoadManifest") { c =>
      c.schema(r.schemaVersion, SchemaVersions.LoadManifest)
      c.matches("graphRunId", r.graphRunId, "run ID", IdFormats.RunIdForm)
      if r.target == null then c.add(BlankField("target"))
      c.require(r.tables.nonEmpty, "tables", "must list at least one table")
      r.tables.zipWithIndex.foreach { (t, i) =>
        val f = s"tables[$i]"
        c.token(s"$f.tableName", t.tableName)
        relativePath(c, s"$f.path", t.path)
        c.require(
          SchemaVersions.all.contains(t.schemaVersion),
          s"$f.schemaVersion",
          "must be a current core schema version"
        )
        t.partitionColumns.foreach(c.token(s"$f.partitionColumns", _))
        c.require(
          t.partitionColumns.distinct.size == t.partitionColumns.size,
          s"$f.partitionColumns",
          "must be distinct"
        )
        c.require(t.rowCount >= 0, s"$f.rowCount", "must be >= 0")
        c.require(t.rowCount == 0 || t.files.nonEmpty, s"$f.files", "rows need at least one file")
        t.files.zipWithIndex.foreach { (file, j) =>
          val ff = s"$f.files[$j]"
          relativePath(c, s"$ff.path", file.path)
          c.require(
            t.path != null && file.path != null && file.path.startsWith(t.path + "/"),
            s"$ff.path",
            "must lie under the table path"
          )
          c.matches(s"$ff.sha256", file.sha256, "SHA-256 (64 lower-case hex)", IdFormats.Sha256Hex)
          c.require(file.bytes >= 0, s"$ff.bytes", "must be >= 0")
        }
        c.require(
          t.files.map(_.path).distinct.size == t.files.size,
          s"$f.files",
          "file paths must be distinct"
        )
      }
      c.require(
        r.tables.map(_.tableName).distinct.size == r.tables.size,
        "tables",
        "table names must be distinct"
      )
    }
