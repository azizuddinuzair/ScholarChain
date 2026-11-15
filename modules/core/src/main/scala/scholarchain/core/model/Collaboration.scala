package scholarchain.core.model

import upickle.default.ReadWriter

// Coauthorship, metric, matching, and graph records.

/** One undirected coauthor pair induced by one work, before consolidation. A work with n authors
  * induces n * (n - 1) / 2 candidates. Stored with `researcherA < researcherB`.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class CoauthorPairCandidate(
    schemaVersion: String,
    researcherA: String,
    researcherB: String,
    workId: String,
    year: Option[Int],
    teamSize: Int,
    provenance: Provenance
) derives ReadWriter

/** A consolidated undirected coauthorship edge for one graph window.
  *
  * @param edgeId
  *   `CoauthorEdgeId.of(researcherA, researcherB, window, provenance.policyVersion)`.
  * @param researcherA
  *   lexicographically smaller researcher ID.
  * @param researcherB
  *   lexicographically larger researcher ID.
  * @param jointPublicationCount
  *   number of distinct works in the window that both researchers authored (the edge weight).
  * @param representativeWorkIds
  *   a bounded, non-empty subset of the joint works.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class CoauthorEdge(
    schemaVersion: String,
    edgeId: String,
    researcherA: String,
    researcherB: String,
    window: TimeWindow,
    jointPublicationCount: Long,
    firstCollaborationYear: Int,
    lastCollaborationYear: Int,
    representativeWorkIds: Vector[String],
    provenance: Provenance
) derives ReadWriter

/** Spark-computed collaboration measures for one researcher in one window. The measures are kept
  * separate and never collapsed into one score.
  *
  * @param publicationCount
  *   P_r.
  * @param distinctCoauthorCount
  *   C_r: distinct resolved coauthors.
  * @param totalCoauthorOccurrences
  *   T_r: sum over the researcher's works of (team size - 1), counting unresolved authors.
  * @param averageCoauthorsPerPaper
  *   A_r = T_r / P_r.
  * @param maximumCoauthorsOnOnePaper
  *   M_r: maximum (team size - 1) over the researcher's works.
  * @param maximumTeamWorkIds
  *   the works that reach M_r.
  * @param weightedDegree
  *   W_r: sum of jointPublicationCount over the researcher's coauthor edges. C_r <= W_r <= T_r.
  * @param componentId
  *   connected component containing the researcher.
  * @param componentSize
  *   number of researchers in that component.
  * @param approximateBetweenness
  *   betweenness centrality or its documented approximation (algorithm in provenance policy).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class ResearcherMetrics(
    schemaVersion: String,
    researcherId: String,
    window: TimeWindow,
    publicationCount: Long,
    distinctCoauthorCount: Long,
    totalCoauthorOccurrences: Long,
    averageCoauthorsPerPaper: Double,
    maximumCoauthorsOnOnePaper: Long,
    maximumTeamWorkIds: Vector[String],
    weightedDegree: Long,
    componentId: String,
    componentSize: Long,
    communityId: Option[String],
    approximateBetweenness: Option[Double],
    crossCommunityDegree: Option[Long],
    participationCoefficient: Option[Double],
    coreness: Option[Int],
    provenance: Provenance
) derives ReadWriter

/** A candidate link produced by blocking, before a decision (match-candidate-v3).
  *
  * v3 adds typed endpoint references (`sourceKind`, `targetKind`), so a candidate can link a
  * mention to another mention or to a source author profile before any researcher ID exists (Phase
  * 4 J06). Allowed kinds by `entityKind` (validated):
  *   - WORK: source WORK or SOURCE_RECORD; target WORK.
  *   - RESEARCHER: source MENTION, SOURCE_AUTHOR_PROFILE, RESEARCHER, or SOURCE_RECORD; target
  *     MENTION, SOURCE_AUTHOR_PROFILE, or RESEARCHER.
  *   - VENUE: source VENUE or SOURCE_RECORD; target VENUE.
  *   - INSTITUTION: source INSTITUTION or SOURCE_RECORD; target INSTITUTION.
  *
  * A MENTION-to-MENTION or SOURCE_AUTHOR_PROFILE-to-SOURCE_AUTHOR_PROFILE candidate is undirected
  * and stored in canonical order (`sourceId < targetId`, see `CanonicalPair`).
  *
  * @param sourceKind
  *   typed reference kind of `sourceId`.
  * @param targetKind
  *   typed reference kind of `targetId`; never SOURCE_RECORD.
  * @param score
  *   blocking or similarity confidence in [0, 1].
  */
@upickle.implicits.allowUnknownKeys(false)
final case class MatchCandidate(
    schemaVersion: String,
    entityKind: MatchEntityKind,
    sourceKind: MatchRefKind,
    sourceId: String,
    targetKind: MatchRefKind,
    targetId: String,
    blockingKey: String,
    features: Map[String, Double],
    score: Double,
    provenance: Provenance
) derives ReadWriter

/** An entity-resolution decision. The policy version, run ID, and (when applicable) model and
  * prompt versions are in `provenance`; validation requires `provenance.policyVersion`.
  *
  * @param sourceId
  *   source record or mention ID being resolved.
  * @param targetId
  *   candidate target ID.
  * @param features
  *   features used, by name.
  * @param rulesFired
  *   deterministic rules that fired.
  * @param confidence
  *   decision confidence in [0, 1].
  * @param decidedAt
  *   ISO-8601 instant of the decision. Recorded data only; never an input to any stable ID.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class MatchDecision(
    schemaVersion: String,
    entityKind: MatchEntityKind,
    sourceId: String,
    targetId: String,
    features: Map[String, Double],
    rulesFired: Vector[String],
    decision: MatchOutcome,
    confidence: Double,
    reasonCodes: Vector[String],
    decidedAt: String,
    provenance: Provenance
) derives ReadWriter

/** A research graph node. */
@upickle.implicits.allowUnknownKeys(false)
final case class GraphNode(
    schemaVersion: String,
    nodeId: String,
    nodeType: NodeType,
    properties: Map[String, String],
    provenance: Provenance
) derives ReadWriter

/** A research graph edge. For undirected types (COAUTHORED_WITH), `fromId < toId`.
  *
  * @param edgeId
  *   `GraphEdgeId.of(edgeType, fromId, toId, provenance.policyVersion, sourceEvidence)`.
  * @param sourceEvidence
  *   IDs of the source records or evidence supporting the edge (for example work IDs).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class GraphEdge(
    schemaVersion: String,
    edgeId: String,
    edgeType: EdgeType,
    fromId: String,
    toId: String,
    sourceEvidence: Vector[String],
    properties: Map[String, String],
    provenance: Provenance
) derives ReadWriter
