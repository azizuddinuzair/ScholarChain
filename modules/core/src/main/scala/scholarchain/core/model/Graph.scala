package scholarchain.core.model

import upickle.default.ReadWriter

// Phase 6 graph contracts: identity resolution outputs, coauthor-edge support, components,
// communities, paths, distance estimates, temporal rows, semantic-context facts, and the graph run
// and load manifests. Every metric-like row carries its window as `windowId` plus `window` (the
// inclusive start and end years). Window inclusion rule (all graph records): a work belongs to a
// window when its year is in [window.startYear, window.endYear]; a work without a year belongs to
// no window, including the all-years window.

/** A configured analysis window: a window ID (lower-case letters, digits, and '-') and its
  * inclusive years. Used in configuration and in [[GraphRunManifest.windows]].
  */
@upickle.implicits.allowUnknownKeys(false)
final case class NamedWindow(windowId: String, window: TimeWindow) derives ReadWriter

/** Outcome of the merge guard for the cluster of DBLP person names that ACCEPTED researcher
  * decisions connect (the "ACCEPTED-link cluster").
  *
  * Guard order (Phase 6 repair 01): the first matching status applies, in this order: UNMERGED (one
  * name), REJECTED_OVERSIZE, REJECTED_CONFLICT, REJECTED_ID_CONFLICT, REJECTED_HOMONYM, otherwise
  * MERGED. Every REJECTED_* status leaves each name of the cluster as its own researcher.
  * Declaration order of the cases is the wire contract's value list, not the guard order.
  */
enum MergeStatus derives ReadWriter:
  /** The cluster has one DBLP person name: the researcher is that DBLP person alone. */
  case UNMERGED

  /** The cluster has two or more names and passed the guards: all are one researcher. */
  case MERGED

  /** The cluster is larger than the configured maximum: its names stay separate researchers. */
  case REJECTED_OVERSIZE

  /** A CONFLICT decision joins two members of the cluster: its names stay separate researchers. */
  case REJECTED_CONFLICT

  /** The cluster's members carry two or more different validated ORCID iDs: its names stay separate
    * researchers (Phase 6 repair 01, ruling H2: exact ID conflicts do not silently merge).
    */
  case REJECTED_ID_CONFLICT

  /** The cluster contains two or more DBLP person names with different DBLP homonym suffix numbers
    * (for example `Bin Li 0006` and `Bin Li 0017`): its names stay separate researchers (Phase 6
    * repair 01, ruling H1). Names that all share one suffix number do not trigger this status.
    */
  case REJECTED_HOMONYM

/** How a mention reached its researcher ([[MentionResolution]]). */
enum ResolutionPath derives ReadWriter:
  /** By its DBLP person name alone (the base identity was not merged with another). */
  case DBLP_PERSON_NAME

  /** Its DBLP person name was merged with others through ACCEPTED researcher decisions. */
  case ACCEPTED_LINK_MERGE

/** Outcome of a bounded shortest-path search ([[PathEvidence]], [[PathFact]]). */
enum PathStatus derives ReadWriter:
  case CONNECTED, NOT_CONNECTED_WITHIN_MAX_DEPTH

/** Why a researcher pair is in the benchmark path set. */
enum PathSelection derives ReadWriter:
  /** Both researchers are in the top K by all-years distinct coauthors. */
  case TOP_K

  /** Drawn by the seeded random pair rule. */
  case RANDOM

  /** Listed explicitly in configuration. */
  case EXPLICIT

/** Store a load manifest is prepared for. Loaders and format conversion are Phase 7. */
enum LoadTarget derives ReadWriter:
  case NEPTUNE, DYNAMODB, S3_VECTORS, S3

/** How one author mention resolves to one canonical researcher (RESOLVES_TO,
  * mention-resolution-v1).
  *
  * @param dblpPersonName
  *   the mention's base identity: the DBLP author name string exactly as written in DBLP, including
  *   any homonym number (for example `Wei Wang 0001`). DBLP disambiguates persons by this string.
  * @param resolutionPath
  *   ACCEPTED_LINK_MERGE exactly when `mergeStatus` is MERGED.
  * @param mergeStatus
  *   merge status of the researcher the mention resolves to.
  * @param acceptedMatchPaths
  *   distinct match paths of the ACCEPTED researcher decisions with this mention as an endpoint, in
  *   [[MatchPath]] declaration order. Never LLM_ADJUDICATED: LLM-adjudicated decisions are treated
  *   as UNRESOLVED and never merge (Phase 5 ruling).
  * @param confidence
  *   confidence in [0, 1] that the mention belongs to the researcher (graph policy).
  * @param resolutionStatus
  *   CONFLICT when a CONFLICT decision touches the mention, else UNRESOLVED when an UNRESOLVED
  *   decision touches it, else ACCEPTED. Never REJECTED.
  * @param acceptedDecisionCount
  *   researcher decisions touching the mention, by outcome (the other three likewise). An
  *   LLM-adjudicated decision counts as UNRESOLVED.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class MentionResolution(
    schemaVersion: String,
    mentionId: String,
    workId: String,
    authorPosition: Int,
    researcherId: String,
    dblpPersonName: String,
    resolutionPath: ResolutionPath,
    mergeStatus: MergeStatus,
    acceptedMatchPaths: Vector[MatchPath],
    confidence: Double,
    resolutionStatus: MatchOutcome,
    acceptedDecisionCount: Long,
    unresolvedDecisionCount: Long,
    conflictDecisionCount: Long,
    rejectedDecisionCount: Long,
    provenance: Provenance
) derives ReadWriter

/** One joint work supporting one coauthor edge (coauthor-edge-support-v1). An edge with
  * `supportRowCount = n` has exactly n support rows with its `edgeId`, one per distinct work.
  *
  * @param year
  *   year of the work; inside `window` (works without a year are in no window).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class CoauthorEdgeSupport(
    schemaVersion: String,
    edgeId: String,
    researcherA: String,
    researcherB: String,
    windowId: String,
    window: TimeWindow,
    workId: String,
    year: Int,
    provenance: Provenance
) derives ReadWriter

/** One bucket of a size histogram: sizes in [minSize, maxSize], or [minSize, infinity) when
  * `maxSize` is None.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class SizeBucket(minSize: Long, maxSize: Option[Long], count: Long) derives ReadWriter

/** Connected-component summary of one window (component-summary-v1). Researchers without a coauthor
  * in the window are singleton components.
  *
  * @param researcherCount
  *   researchers with at least one work in the window.
  * @param largestComponentId
  *   ID of the largest component (ties: smallest component ID); None when `researcherCount` is 0.
  * @param largestComponentFraction
  *   `largestComponentSize / researcherCount` (0 when there are no researchers).
  * @param sizeHistogram
  *   component counts by size bucket: buckets ascending and non-overlapping, counts summing to
  *   `componentCount`.
  * @param iterations
  *   iterations the component algorithm ran.
  * @param converged
  *   false when the iteration cap was reached without convergence (an invariant failure the run
  *   manifest records).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class ComponentSummary(
    schemaVersion: String,
    windowId: String,
    window: TimeWindow,
    researcherCount: Long,
    componentCount: Long,
    largestComponentId: Option[String],
    largestComponentSize: Long,
    largestComponentFraction: Double,
    singletonCount: Long,
    sizeHistogram: Vector[SizeBucket],
    iterations: Int,
    converged: Boolean,
    provenance: Provenance
) derives ReadWriter

/** One label-propagation community in one window (community-v1). Community IDs are not aligned
  * across windows.
  *
  * @param communityId
  *   `CommunityId.of(window, provenance.policyVersion, labelResearcherId)`.
  * @param labelResearcherId
  *   the researcher ID that is the community's final label.
  * @param componentId
  *   the connected component that contains the community (a community never spans components).
  * @param internalJointPublicationCount
  *   sum of `jointPublicationCount` over internal edges.
  * @param crossCommunityEdgeCount
  *   coauthor edges with exactly one endpoint in the community.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class CommunityRecord(
    schemaVersion: String,
    communityId: String,
    windowId: String,
    window: TimeWindow,
    labelResearcherId: String,
    componentId: String,
    memberCount: Long,
    internalEdgeCount: Long,
    internalJointPublicationCount: Long,
    crossCommunityEdgeCount: Long,
    provenance: Provenance
) derives ReadWriter

/** Coauthor edges between two communities of one window, aggregated (community-link-v1). Stored
  * with `communityA < communityB`.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class CommunityLink(
    schemaVersion: String,
    communityA: String,
    communityB: String,
    windowId: String,
    window: TimeWindow,
    edgeCount: Long,
    jointPublicationCount: Long,
    provenance: Provenance
) derives ReadWriter

/** One hop of a path: the coauthor edge between consecutive researchers, with its evidence. */
@upickle.implicits.allowUnknownKeys(false)
final case class PathHop(
    fromResearcherId: String,
    toResearcherId: String,
    edgeId: String,
    jointPublicationCount: Long,
    firstCollaborationYear: Int,
    lastCollaborationYear: Int,
    representativeWorkIds: Vector[String]
) derives ReadWriter

/** Shortest unweighted coauthorship path between two researchers, found by bounded BFS
  * (path-evidence-v1).
  *
  * @param pathEvidenceId
  *   `PathEvidenceId.of(window, provenance.policyVersion, sourceResearcherId, targetResearcherId,
  *   maxDepth)`.
  * @param selections
  *   why the pair is in the benchmark set: distinct, in declaration order, non-empty.
  * @param maxDepth
  *   the search bound in hops.
  * @param hopCount
  *   path length when CONNECTED (in [1, maxDepth]); None otherwise.
  * @param researcherIds
  *   the path's researchers from source to target (`hopCount + 1` distinct IDs) when CONNECTED;
  *   empty otherwise.
  * @param hops
  *   one hop per consecutive researcher pair when CONNECTED; empty otherwise.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class PathEvidence(
    schemaVersion: String,
    pathEvidenceId: String,
    windowId: String,
    window: TimeWindow,
    sourceResearcherId: String,
    targetResearcherId: String,
    selections: Vector[PathSelection],
    maxDepth: Int,
    status: PathStatus,
    hopCount: Option[Int],
    researcherIds: Vector[String],
    hops: Vector[PathHop],
    provenance: Provenance
) derives ReadWriter

/** Number of (source, target) pairs at one hop distance. */
@upickle.implicits.allowUnknownKeys(false)
final case class DistanceCount(distance: Int, pairCount: Long) derives ReadWriter

/** Sampled distance distribution in one component (distance-estimate-v1): BFS from `sourcesUsed`
  * seeded sample sources, truncated at `depthCap` hops.
  *
  * @param distanceHistogram
  *   reached pairs by distance: distances strictly ascending in [1, depthCap], counts >= 1.
  * @param unreachedWithinCap
  *   (source, target) pairs in the component not reached within `depthCap`.
  * @param estimatedAveragePathLength
  *   mean distance over reached pairs; None when no pair was reached.
  * @param effectiveDiameter90
  *   smallest distance d with at least 90% of reached pairs at distance <= d; None when no pair was
  *   reached. Both statistics ignore unreached pairs, so they are truncated when `truncated`.
  * @param truncated
  *   true exactly when `unreachedWithinCap > 0`.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class DistanceEstimate(
    schemaVersion: String,
    windowId: String,
    window: TimeWindow,
    componentId: String,
    componentSize: Long,
    requestedSources: Int,
    sourcesUsed: Int,
    seed: Long,
    depthCap: Int,
    distanceHistogram: Vector[DistanceCount],
    unreachedWithinCap: Long,
    estimatedAveragePathLength: Option[Double],
    effectiveDiameter90: Option[Int],
    truncated: Boolean,
    provenance: Provenance
) derives ReadWriter

/** Graph-level trend values for one window (temporal-trend-v1). Team size is the number of distinct
  * canonical researchers on a work.
  *
  * @param yearlessWorksExcluded
  *   works without a year, excluded from every window (the same count in every row).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class TemporalTrendRow(
    schemaVersion: String,
    windowId: String,
    window: TimeWindow,
    researcherCount: Long,
    workCount: Long,
    authoredEdgeCount: Long,
    coauthorEdgeCount: Long,
    meanTeamSize: Double,
    maxTeamSize: Long,
    largestComponentFraction: Double,
    communityCount: Long,
    meanCoreness: Double,
    yearlessWorksExcluded: Long,
    provenance: Provenance
) derives ReadWriter

/** One researcher's values in one window, for [[ResearcherTemporalDelta]]. */
@upickle.implicits.allowUnknownKeys(false)
final case class TemporalPoint(
    distinctCoauthorCount: Long,
    averageCoauthorsPerPaper: Double,
    maximumCoauthorsOnOnePaper: Long,
    coreness: Option[Int],
    participationCoefficient: Option[Double],
    inLargestComponent: Boolean
) derives ReadWriter

/** A researcher's values in two consecutive dated windows (researcher-temporal-delta-v1). Written
  * only for the top K researchers by all-years distinct coauthors. A point is None when the
  * researcher has no work in that window. Community IDs are not aligned across windows, so no
  * community membership is compared.
  *
  * @param allYearsRank
  *   rank (1-based) by all-years distinct coauthors, ties by smallest researcher ID.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class ResearcherTemporalDelta(
    schemaVersion: String,
    researcherId: String,
    allYearsRank: Int,
    fromWindowId: String,
    fromWindow: TimeWindow,
    toWindowId: String,
    toWindow: TimeWindow,
    from: Option[TemporalPoint],
    to: Option[TemporalPoint],
    provenance: Provenance
) derives ReadWriter

/** A coauthor and the number of joint works, in a fact record. */
@upickle.implicits.allowUnknownKeys(false)
final case class CoauthorCount(researcherId: String, jointPublicationCount: Long) derives ReadWriter

/** An entity ID (venue, topic) and a count, in a fact record. */
@upickle.implicits.allowUnknownKeys(false)
final case class RefCount(id: String, count: Long) derives ReadWriter

/** A community member and its distinct coauthor count in the window. */
@upickle.implicits.allowUnknownKeys(false)
final case class MemberDegree(researcherId: String, distinctCoauthorCount: Long) derives ReadWriter

/** Structured facts about one researcher in one window, for semantic context (researcher-fact-v1).
  * Facts only: no prose. Topics and institutions come only from ACCEPTED links.
  *
  * @param topCoauthors
  *   by jointPublicationCount descending, then researcher ID ascending.
  * @param topVenues
  *   by count descending, then venue ID ascending.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class ResearcherFact(
    schemaVersion: String,
    researcherId: String,
    windowId: String,
    window: TimeWindow,
    displayName: String,
    dblpPersonNames: Vector[String],
    externalIds: Vector[ExternalId],
    publicationCount: Long,
    distinctCoauthorCount: Long,
    averageCoauthorsPerPaper: Double,
    maximumCoauthorsOnOnePaper: Long,
    weightedDegree: Long,
    componentId: String,
    componentSize: Long,
    communityId: Option[String],
    coreness: Option[Int],
    participationCoefficient: Option[Double],
    topCoauthors: Vector[CoauthorCount],
    topVenues: Vector[RefCount],
    representativeWorkIds: Vector[String],
    topicIds: Vector[String],
    institutionIds: Vector[String],
    provenance: Provenance
) derives ReadWriter

/** Structured facts about one community in one window (community-fact-v1).
  *
  * @param topMembers
  *   by distinctCoauthorCount descending, then researcher ID ascending.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class CommunityFact(
    schemaVersion: String,
    communityId: String,
    windowId: String,
    window: TimeWindow,
    memberCount: Long,
    topMembers: Vector[MemberDegree],
    topVenues: Vector[RefCount],
    topicIds: Vector[String],
    representativeWorkIds: Vector[String],
    crossCommunityEdgeCount: Long,
    provenance: Provenance
) derives ReadWriter

/** Structured facts about one benchmark path (path-fact-v1). `displayNames(i)` names
  * `researcherIds(i)`.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class PathFact(
    schemaVersion: String,
    pathEvidenceId: String,
    windowId: String,
    window: TimeWindow,
    sourceResearcherId: String,
    targetResearcherId: String,
    status: PathStatus,
    hopCount: Option[Int],
    researcherIds: Vector[String],
    displayNames: Vector[String],
    totalJointPublicationCount: Long,
    firstCollaborationYear: Option[Int],
    lastCollaborationYear: Option[Int],
    representativeWorkIds: Vector[String],
    provenance: Provenance
) derives ReadWriter

/** Structured facts about one work in one window (work-fact-v1).
  *
  * @param year
  *   the work's year, inside `window`.
  * @param authorResearcherIds
  *   distinct canonical researchers in first-author-position order.
  * @param teamSize
  *   number of distinct canonical researchers (`authorResearcherIds.size`).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class WorkFact(
    schemaVersion: String,
    workId: String,
    windowId: String,
    window: TimeWindow,
    title: String,
    year: Int,
    venueId: Option[String],
    authorResearcherIds: Vector[String],
    teamSize: Int,
    topicIds: Vector[String],
    provenance: Provenance
) derives ReadWriter

/** Result of one invariant check of a graph run. */
@upickle.implicits.allowUnknownKeys(false)
final case class InvariantResult(name: String, passed: Boolean, detail: String) derives ReadWriter

/** Spark metrics of one stage attempt, from a SparkListener. Durations are measurements only and
  * are never an input to any ID.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class StageMetric(
    stageId: Int,
    attemptId: Int,
    name: String,
    numTasks: Int,
    shuffleReadBytes: Long,
    shuffleWriteBytes: Long,
    durationMs: Long
) derives ReadWriter

/** Manifest of one graph run (graph-run-manifest-v1). Like [[RunManifest]], it is the root of
  * provenance and carries no [[Provenance]]: every graph record's `provenance.runId` is
  * `graphRunId`.
  *
  * @param graphRunId
  *   `GraphRunId.of(inputRuns, configHash, graphPolicyVersion)`.
  * @param inputRuns
  *   input run ID by role (for example `hadoop`, `entityResolution`); at least one.
  * @param inputSchemaVersions
  *   schema version by input name; must hold `matchDecision` ->
  *   [[GraphRunManifest.RequiredMatchDecisionSchema]].
  * @param inputPolicyVersions
  *   policy version by name; must hold a non-blank `entityResolution`.
  * @param counters
  *   named counters, each >= 0.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class GraphRunManifest(
    schemaVersion: String,
    graphRunId: String,
    graphPolicyVersion: String,
    codeVersion: String,
    configHash: String,
    inputRuns: Map[String, String],
    inputSchemaVersions: Map[String, String],
    inputPolicyVersions: Map[String, String],
    windows: Vector[NamedWindow],
    parameters: Map[String, String],
    counters: Map[String, Long],
    invariants: Vector[InvariantResult],
    stageMetrics: Vector[StageMetric]
) derives ReadWriter

object GraphRunManifest:
  /** Key of the match-decision schema version in `inputSchemaVersions`. */
  val MatchDecisionInput: String = "matchDecision"

  /** Key of the entity-resolution policy version in `inputPolicyVersions`. */
  val EntityResolutionPolicy: String = "entityResolution"

  /** The only match-decision schema a graph run accepts. */
  val RequiredMatchDecisionSchema: String = scholarchain.core.wire.SchemaVersions.MatchDecision

/** One output file of a load table. `path` is relative to the graph output root. */
@upickle.implicits.allowUnknownKeys(false)
final case class LoadFile(path: String, sha256: String, bytes: Long) derives ReadWriter

/** One table a loader reads. `path` is relative to the graph output root; every file lies under it.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class LoadTable(
    tableName: String,
    path: String,
    schemaVersion: String,
    partitionColumns: Vector[String],
    rowCount: Long,
    files: Vector[LoadFile]
) derives ReadWriter

/** What one store's loader must read from one graph run (load-manifest-v1). No provenance: it is an
  * operational record naming `graphRunId`.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class LoadManifest(
    schemaVersion: String,
    graphRunId: String,
    target: LoadTarget,
    tables: Vector[LoadTable]
) derives ReadWriter
