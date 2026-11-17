package scholarchain.spark

import org.apache.spark.sql.Row

import scholarchain.core.model.*

/** Maps a written output row (read back from Parquet) to its core record, by field name. Windowed
  * tables store the window as `windowId`, `windowStartYear`, and `windowEndYear` (the `window`
  * directory partition column holds the window ID), and map to `windowId` plus
  * `TimeWindow(windowStartYear, windowEndYear)`.
  */
object RecordRows:
  private def str(r: Row, f: String): String = r.getAs[String](f)
  private def opt(r: Row, f: String): Option[String] = Option(r.getAs[String](f))
  private def int(r: Row, f: String): Int = r.getAs[Int](f)
  private def long(r: Row, f: String): Long = r.getAs[Long](f)
  private def dbl(r: Row, f: String): Double = r.getAs[Double](f)
  private def isNull(r: Row, f: String): Boolean = r.isNullAt(r.fieldIndex(f))
  private def optInt(r: Row, f: String): Option[Int] = Option.unless(isNull(r, f))(int(r, f))
  private def optLong(r: Row, f: String): Option[Long] = Option.unless(isNull(r, f))(long(r, f))
  private def optDbl(r: Row, f: String): Option[Double] = Option.unless(isNull(r, f))(dbl(r, f))
  private def strings(r: Row, f: String): Vector[String] =
    if isNull(r, f) then Vector.empty else r.getSeq[String](r.fieldIndex(f)).toVector
  private def rows(r: Row, f: String): Vector[Row] =
    if isNull(r, f) then Vector.empty else r.getSeq[Row](r.fieldIndex(f)).toVector

  def window(r: Row): TimeWindow = TimeWindow(int(r, "windowStartYear"), int(r, "windowEndYear"))

  def provenance(r: Row): Provenance =
    val p = r.getAs[Row]("provenance")
    Provenance(
      sources = rows(p, "sources").map(s =>
        SourceRef(
          SourceType.valueOf(str(s, "dataset")),
          str(s, "sourceRecordId"),
          str(s, "snapshot")
        )
      ),
      runId = str(p, "runId"),
      policyVersion = opt(p, "policyVersion"),
      modelVersion = opt(p, "modelVersion"),
      promptVersion = opt(p, "promptVersion"),
      schemaVersion = str(p, "schemaVersion")
    )

  def researcher(r: Row): CanonicalResearcher = CanonicalResearcher(
    schemaVersion = str(r, "schemaVersion"),
    researcherId = str(r, "researcherId"),
    displayName = str(r, "displayName"),
    orcid = opt(r, "orcid"),
    openAlexAuthorId = opt(r, "openAlexAuthorId"),
    dblpPersonKey = opt(r, "dblpPersonKey"),
    mentionIds = strings(r, "mentionIds"),
    institutionIds = strings(r, "institutionIds"),
    identityConfidence = dbl(r, "identityConfidence"),
    identityStatus = MatchOutcome.valueOf(str(r, "identityStatus")),
    dblpPersonNames = strings(r, "dblpPersonNames"),
    externalIds = rows(r, "externalIds").map(e => ExternalId(str(e, "idType"), str(e, "value"))),
    mergeStatus = MergeStatus.valueOf(str(r, "mergeStatus")),
    mergeClusterSize = int(r, "mergeClusterSize"),
    internalRejectedPairCount = long(r, "internalRejectedPairCount"),
    acceptedDecisionCount = long(r, "acceptedDecisionCount"),
    unresolvedDecisionCount = long(r, "unresolvedDecisionCount"),
    conflictDecisionCount = long(r, "conflictDecisionCount"),
    rejectedDecisionCount = long(r, "rejectedDecisionCount"),
    provenance = provenance(r)
  )

  def mentionResolution(r: Row): MentionResolution = MentionResolution(
    schemaVersion = str(r, "schemaVersion"),
    mentionId = str(r, "mentionId"),
    workId = str(r, "workId"),
    authorPosition = int(r, "authorPosition"),
    researcherId = str(r, "researcherId"),
    dblpPersonName = str(r, "dblpPersonName"),
    resolutionPath = ResolutionPath.valueOf(str(r, "resolutionPath")),
    mergeStatus = MergeStatus.valueOf(str(r, "mergeStatus")),
    acceptedMatchPaths = strings(r, "acceptedMatchPaths").map(MatchPath.valueOf),
    confidence = dbl(r, "confidence"),
    resolutionStatus = MatchOutcome.valueOf(str(r, "resolutionStatus")),
    acceptedDecisionCount = long(r, "acceptedDecisionCount"),
    unresolvedDecisionCount = long(r, "unresolvedDecisionCount"),
    conflictDecisionCount = long(r, "conflictDecisionCount"),
    rejectedDecisionCount = long(r, "rejectedDecisionCount"),
    provenance = provenance(r)
  )

  def work(r: Row): WorkRecord = WorkRecord(
    schemaVersion = str(r, "schemaVersion"),
    workId = str(r, "workId"),
    source = SourceType.valueOf(str(r, "source")),
    sourceRecordId = str(r, "sourceRecordId"),
    title = str(r, "title"),
    normalizedTitle = str(r, "normalizedTitle"),
    year = optInt(r, "year"),
    venueId = opt(r, "venueId"),
    doi = opt(r, "doi"),
    arxivId = opt(r, "arxivId"),
    publicationType = opt(r, "publicationType"),
    authors = rows(r, "authors").map(a =>
      AuthorMention(
        mentionId = str(a, "mentionId"),
        position = int(a, "position"),
        rawName = str(a, "rawName"),
        normalizedName = str(a, "normalizedName"),
        orcid = opt(a, "orcid"),
        sourceAuthorId = opt(a, "sourceAuthorId"),
        affiliationRaw = opt(a, "affiliationRaw")
      )
    ),
    topicIds = strings(r, "topicIds"),
    abstractTextRef = opt(r, "abstractTextRef"),
    provenance = provenance(r)
  )

  def authorship(r: Row): AuthorshipRecord = AuthorshipRecord(
    schemaVersion = str(r, "schemaVersion"),
    workId = str(r, "workId"),
    mentionId = str(r, "mentionId"),
    researcherId = str(r, "researcherId"),
    authorPosition = int(r, "authorPosition"),
    matchConfidence = dbl(r, "matchConfidence"),
    matchOutcome = MatchOutcome.valueOf(str(r, "matchOutcome")),
    provenance = provenance(r)
  )

  def venue(r: Row): Venue = Venue(
    schemaVersion = str(r, "schemaVersion"),
    venueId = str(r, "venueId"),
    name = str(r, "name"),
    normalizedName = str(r, "normalizedName"),
    venueType = opt(r, "venueType"),
    issns = strings(r, "issns"),
    provenance = provenance(r)
  )

  def topic(r: Row): Topic = Topic(
    schemaVersion = str(r, "schemaVersion"),
    topicId = str(r, "topicId"),
    name = str(r, "name"),
    parentTopicId = opt(r, "parentTopicId"),
    provenance = provenance(r)
  )

  def institution(r: Row): Institution = Institution(
    schemaVersion = str(r, "schemaVersion"),
    institutionId = str(r, "institutionId"),
    name = str(r, "name"),
    rorId = opt(r, "rorId"),
    countryCode = opt(r, "countryCode"),
    provenance = provenance(r)
  )

  def coauthorEdge(r: Row): CoauthorEdge = CoauthorEdge(
    schemaVersion = str(r, "schemaVersion"),
    edgeId = str(r, "edgeId"),
    researcherA = str(r, "researcherA"),
    researcherB = str(r, "researcherB"),
    windowId = str(r, "windowId"),
    window = window(r),
    jointPublicationCount = long(r, "jointPublicationCount"),
    firstCollaborationYear = int(r, "firstCollaborationYear"),
    lastCollaborationYear = int(r, "lastCollaborationYear"),
    representativeWorkIds = strings(r, "representativeWorkIds"),
    supportRowCount = long(r, "supportRowCount"),
    provenance = provenance(r)
  )

  def coauthorEdgeSupport(r: Row): CoauthorEdgeSupport = CoauthorEdgeSupport(
    schemaVersion = str(r, "schemaVersion"),
    edgeId = str(r, "edgeId"),
    researcherA = str(r, "researcherA"),
    researcherB = str(r, "researcherB"),
    windowId = str(r, "windowId"),
    window = window(r),
    workId = str(r, "workId"),
    year = int(r, "year"),
    provenance = provenance(r)
  )

  def componentSummary(r: Row): ComponentSummary = ComponentSummary(
    schemaVersion = str(r, "schemaVersion"),
    windowId = str(r, "windowId"),
    window = window(r),
    researcherCount = long(r, "researcherCount"),
    componentCount = long(r, "componentCount"),
    largestComponentId = opt(r, "largestComponentId"),
    largestComponentSize = long(r, "largestComponentSize"),
    largestComponentFraction = dbl(r, "largestComponentFraction"),
    singletonCount = long(r, "singletonCount"),
    sizeHistogram = rows(r, "sizeHistogram").map(b =>
      SizeBucket(long(b, "minSize"), optLong(b, "maxSize"), long(b, "count"))
    ),
    iterations = int(r, "iterations"),
    converged = r.getAs[Boolean]("converged"),
    provenance = provenance(r)
  )

  def community(r: Row): CommunityRecord = CommunityRecord(
    schemaVersion = str(r, "schemaVersion"),
    communityId = str(r, "communityId"),
    windowId = str(r, "windowId"),
    window = window(r),
    labelResearcherId = str(r, "labelResearcherId"),
    componentId = str(r, "componentId"),
    memberCount = long(r, "memberCount"),
    internalEdgeCount = long(r, "internalEdgeCount"),
    internalJointPublicationCount = long(r, "internalJointPublicationCount"),
    crossCommunityEdgeCount = long(r, "crossCommunityEdgeCount"),
    provenance = provenance(r)
  )

  def communityLink(r: Row): CommunityLink = CommunityLink(
    schemaVersion = str(r, "schemaVersion"),
    communityA = str(r, "communityA"),
    communityB = str(r, "communityB"),
    windowId = str(r, "windowId"),
    window = window(r),
    edgeCount = long(r, "edgeCount"),
    jointPublicationCount = long(r, "jointPublicationCount"),
    provenance = provenance(r)
  )

  private def hop(h: Row): PathHop = PathHop(
    fromResearcherId = str(h, "fromResearcherId"),
    toResearcherId = str(h, "toResearcherId"),
    edgeId = str(h, "edgeId"),
    jointPublicationCount = long(h, "jointPublicationCount"),
    firstCollaborationYear = int(h, "firstCollaborationYear"),
    lastCollaborationYear = int(h, "lastCollaborationYear"),
    representativeWorkIds = strings(h, "representativeWorkIds")
  )

  def pathEvidence(r: Row): PathEvidence = PathEvidence(
    schemaVersion = str(r, "schemaVersion"),
    pathEvidenceId = str(r, "pathEvidenceId"),
    windowId = str(r, "windowId"),
    window = window(r),
    sourceResearcherId = str(r, "sourceResearcherId"),
    targetResearcherId = str(r, "targetResearcherId"),
    selections = strings(r, "selections").map(PathSelection.valueOf),
    maxDepth = int(r, "maxDepth"),
    status = PathStatus.valueOf(str(r, "status")),
    hopCount = optInt(r, "hopCount"),
    researcherIds = strings(r, "researcherIds"),
    hops = rows(r, "hops").map(hop),
    provenance = provenance(r)
  )

  def distanceEstimate(r: Row): DistanceEstimate = DistanceEstimate(
    schemaVersion = str(r, "schemaVersion"),
    windowId = str(r, "windowId"),
    window = window(r),
    componentId = str(r, "componentId"),
    componentSize = long(r, "componentSize"),
    requestedSources = int(r, "requestedSources"),
    sourcesUsed = int(r, "sourcesUsed"),
    seed = long(r, "seed"),
    depthCap = int(r, "depthCap"),
    distanceHistogram = rows(r, "distanceHistogram").map(d =>
      DistanceCount(int(d, "distance"), long(d, "pairCount"))
    ),
    unreachedWithinCap = long(r, "unreachedWithinCap"),
    estimatedAveragePathLength = optDbl(r, "estimatedAveragePathLength"),
    effectiveDiameter90 = optInt(r, "effectiveDiameter90"),
    truncated = r.getAs[Boolean]("truncated"),
    provenance = provenance(r)
  )

  def temporalTrend(r: Row): TemporalTrendRow = TemporalTrendRow(
    schemaVersion = str(r, "schemaVersion"),
    windowId = str(r, "windowId"),
    window = window(r),
    researcherCount = long(r, "researcherCount"),
    workCount = long(r, "workCount"),
    authoredEdgeCount = long(r, "authoredEdgeCount"),
    coauthorEdgeCount = long(r, "coauthorEdgeCount"),
    meanTeamSize = dbl(r, "meanTeamSize"),
    maxTeamSize = long(r, "maxTeamSize"),
    largestComponentFraction = dbl(r, "largestComponentFraction"),
    communityCount = long(r, "communityCount"),
    meanCoreness = dbl(r, "meanCoreness"),
    yearlessWorksExcluded = long(r, "yearlessWorksExcluded"),
    provenance = provenance(r)
  )

  private def point(r: Row, f: String): Option[TemporalPoint] =
    Option.unless(isNull(r, f)) {
      val p = r.getAs[Row](f)
      TemporalPoint(
        distinctCoauthorCount = long(p, "distinctCoauthorCount"),
        averageCoauthorsPerPaper = dbl(p, "averageCoauthorsPerPaper"),
        maximumCoauthorsOnOnePaper = long(p, "maximumCoauthorsOnOnePaper"),
        coreness = optInt(p, "coreness"),
        participationCoefficient = optDbl(p, "participationCoefficient"),
        inLargestComponent = p.getAs[Boolean]("inLargestComponent")
      )
    }

  def researcherTemporalDelta(r: Row): ResearcherTemporalDelta = ResearcherTemporalDelta(
    schemaVersion = str(r, "schemaVersion"),
    researcherId = str(r, "researcherId"),
    allYearsRank = int(r, "allYearsRank"),
    fromWindowId = str(r, "fromWindowId"),
    fromWindow = TimeWindow(int(r, "fromWindowStartYear"), int(r, "fromWindowEndYear")),
    toWindowId = str(r, "toWindowId"),
    toWindow = TimeWindow(int(r, "toWindowStartYear"), int(r, "toWindowEndYear")),
    from = point(r, "from"),
    to = point(r, "to"),
    provenance = provenance(r)
  )

  def researcherFact(r: Row): ResearcherFact = ResearcherFact(
    schemaVersion = str(r, "schemaVersion"),
    researcherId = str(r, "researcherId"),
    windowId = str(r, "windowId"),
    window = window(r),
    displayName = str(r, "displayName"),
    dblpPersonNames = strings(r, "dblpPersonNames"),
    externalIds = rows(r, "externalIds").map(e => ExternalId(str(e, "idType"), str(e, "value"))),
    publicationCount = long(r, "publicationCount"),
    distinctCoauthorCount = long(r, "distinctCoauthorCount"),
    averageCoauthorsPerPaper = dbl(r, "averageCoauthorsPerPaper"),
    maximumCoauthorsOnOnePaper = long(r, "maximumCoauthorsOnOnePaper"),
    weightedDegree = long(r, "weightedDegree"),
    componentId = str(r, "componentId"),
    componentSize = long(r, "componentSize"),
    communityId = opt(r, "communityId"),
    coreness = optInt(r, "coreness"),
    participationCoefficient = optDbl(r, "participationCoefficient"),
    topCoauthors = rows(r, "topCoauthors").map(c =>
      CoauthorCount(str(c, "researcherId"), long(c, "jointPublicationCount"))
    ),
    topVenues = rows(r, "topVenues").map(v => RefCount(str(v, "id"), long(v, "count"))),
    representativeWorkIds = strings(r, "representativeWorkIds"),
    topicIds = strings(r, "topicIds"),
    institutionIds = strings(r, "institutionIds"),
    provenance = provenance(r)
  )

  def communityFact(r: Row): CommunityFact = CommunityFact(
    schemaVersion = str(r, "schemaVersion"),
    communityId = str(r, "communityId"),
    windowId = str(r, "windowId"),
    window = window(r),
    memberCount = long(r, "memberCount"),
    topMembers = rows(r, "topMembers").map(m =>
      MemberDegree(str(m, "researcherId"), long(m, "distinctCoauthorCount"))
    ),
    topVenues = rows(r, "topVenues").map(v => RefCount(str(v, "id"), long(v, "count"))),
    topicIds = strings(r, "topicIds"),
    representativeWorkIds = strings(r, "representativeWorkIds"),
    crossCommunityEdgeCount = long(r, "crossCommunityEdgeCount"),
    provenance = provenance(r)
  )

  def pathFact(r: Row): PathFact = PathFact(
    schemaVersion = str(r, "schemaVersion"),
    pathEvidenceId = str(r, "pathEvidenceId"),
    windowId = str(r, "windowId"),
    window = window(r),
    sourceResearcherId = str(r, "sourceResearcherId"),
    targetResearcherId = str(r, "targetResearcherId"),
    status = PathStatus.valueOf(str(r, "status")),
    hopCount = optInt(r, "hopCount"),
    researcherIds = strings(r, "researcherIds"),
    displayNames = strings(r, "displayNames"),
    totalJointPublicationCount = long(r, "totalJointPublicationCount"),
    firstCollaborationYear = optInt(r, "firstCollaborationYear"),
    lastCollaborationYear = optInt(r, "lastCollaborationYear"),
    representativeWorkIds = strings(r, "representativeWorkIds"),
    provenance = provenance(r)
  )

  def workFact(r: Row): WorkFact = WorkFact(
    schemaVersion = str(r, "schemaVersion"),
    workId = str(r, "workId"),
    windowId = str(r, "windowId"),
    window = window(r),
    title = str(r, "title"),
    year = int(r, "year"),
    venueId = opt(r, "venueId"),
    authorResearcherIds = strings(r, "authorResearcherIds"),
    teamSize = int(r, "teamSize"),
    topicIds = strings(r, "topicIds"),
    provenance = provenance(r)
  )

  def researcherMetrics(r: Row): ResearcherMetrics = ResearcherMetrics(
    schemaVersion = str(r, "schemaVersion"),
    researcherId = str(r, "researcherId"),
    windowId = str(r, "windowId"),
    window = window(r),
    publicationCount = long(r, "publicationCount"),
    distinctCoauthorCount = long(r, "distinctCoauthorCount"),
    totalCoauthorOccurrences = long(r, "totalCoauthorOccurrences"),
    averageCoauthorsPerPaper = dbl(r, "averageCoauthorsPerPaper"),
    maximumCoauthorsOnOnePaper = long(r, "maximumCoauthorsOnOnePaper"),
    maximumTeamWorkIds = strings(r, "maximumTeamWorkIds"),
    maximumTeamWorkCount = long(r, "maximumTeamWorkCount"),
    weightedDegree = long(r, "weightedDegree"),
    componentId = str(r, "componentId"),
    componentSize = long(r, "componentSize"),
    inLargestComponent = r.getAs[Boolean]("inLargestComponent"),
    communityId = opt(r, "communityId"),
    communitySize = optLong(r, "communitySize"),
    approximateBetweenness = optDbl(r, "approximateBetweenness"),
    crossCommunityDegree = optLong(r, "crossCommunityDegree"),
    distinctOtherCommunityCount = optLong(r, "distinctOtherCommunityCount"),
    participationCoefficient = optDbl(r, "participationCoefficient"),
    bridgeScore = optDbl(r, "bridgeScore"),
    coreness = optInt(r, "coreness"),
    provenance = provenance(r)
  )
