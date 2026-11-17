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

/** A consolidated undirected coauthorship edge for one graph window (coauthor-edge-v3).
  *
  * v3 added `windowId` and the support pointer `supportRowCount`.
  *
  * @param edgeId
  *   `CoauthorEdgeId.of(researcherA, researcherB, window, provenance.policyVersion)`.
  * @param researcherA
  *   lexicographically smaller researcher ID.
  * @param researcherB
  *   lexicographically larger researcher ID.
  * @param windowId
  *   ID of the configured window (lower-case letters, digits, and '-').
  * @param jointPublicationCount
  *   number of distinct works in the window that both researchers authored (the edge weight).
  * @param representativeWorkIds
  *   a bounded, non-empty, distinct subset of the joint works.
  * @param supportRowCount
  *   support pointer: the edge's joint works are the [[CoauthorEdgeSupport]] rows
  *   (coauthor-edge-support-v1) with this `edgeId`, exactly `supportRowCount` of them; equals
  *   `jointPublicationCount`.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class CoauthorEdge(
    schemaVersion: String,
    edgeId: String,
    researcherA: String,
    researcherB: String,
    windowId: String,
    window: TimeWindow,
    jointPublicationCount: Long,
    firstCollaborationYear: Int,
    lastCollaborationYear: Int,
    representativeWorkIds: Vector[String],
    supportRowCount: Long,
    provenance: Provenance
) derives ReadWriter

/** Spark-computed collaboration measures for one researcher in one window (researcher-metrics-v3).
  * The measures are kept separate and never collapsed into one score.
  *
  * Team of a work w: its set of distinct canonical researchers; n_w is that set's size (two
  * mentions on one work that resolve to one researcher count once).
  *
  * v3 added `windowId`, `maximumTeamWorkCount`, `inLargestComponent`, `communitySize`,
  * `distinctOtherCommunityCount`, and `bridgeScore`; T_r and M_r now count distinct canonical
  * researchers (n_w), not author positions; `maximumTeamWorkIds` is sorted and never empty.
  *
  * @param publicationCount
  *   P_r: distinct works in the window.
  * @param distinctCoauthorCount
  *   C_r: distinct coauthors.
  * @param totalCoauthorOccurrences
  *   T_r = sum over the researcher's works of (n_w - 1), from team records.
  * @param averageCoauthorsPerPaper
  *   A_r = T_r / P_r.
  * @param maximumCoauthorsOnOnePaper
  *   M_r = maximum of (n_w - 1) over the researcher's works.
  * @param maximumTeamWorkIds
  *   works that reach M_r, sorted ascending, capped by configuration (at least one).
  * @param maximumTeamWorkCount
  *   number of works that reach M_r, before the cap.
  * @param weightedDegree
  *   W_r = sum of jointPublicationCount over the researcher's coauthor edges. C_r <= W_r <= T_r;
  *   W_r = T_r when every team is fully expanded into pairs.
  * @param componentId
  *   connected component containing the researcher (`ComponentId`).
  * @param componentSize
  *   number of researchers in that component.
  * @param inLargestComponent
  *   whether that component is the window's largest.
  * @param communityId
  *   label-propagation community (`CommunityId`); community IDs are not aligned across windows.
  * @param communitySize
  *   number of researchers in that community; at most `componentSize`.
  * @param approximateBetweenness
  *   reserved; None in Phase 6 (no betweenness is computed).
  * @param crossCommunityDegree
  *   coauthors in a community other than the researcher's own.
  * @param distinctOtherCommunityCount
  *   distinct communities, other than its own, among the researcher's coauthors.
  * @param participationCoefficient
  *   PC_r = 1 - sum over communities c of (k_rc / k_r)^2, k_r = C_r, k_rc = coauthors in c (own
  *   community included). 0 when C_r <= 1. Depends on label propagation; not path-based.
  * @param bridgeScore
  *   equals `participationCoefficient` (Phase 6 bridge measure); read it alongside C_r.
  * @param coreness
  *   k-core number by iterated neighbour h-index.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class ResearcherMetrics(
    schemaVersion: String,
    researcherId: String,
    windowId: String,
    window: TimeWindow,
    publicationCount: Long,
    distinctCoauthorCount: Long,
    totalCoauthorOccurrences: Long,
    averageCoauthorsPerPaper: Double,
    maximumCoauthorsOnOnePaper: Long,
    maximumTeamWorkIds: Vector[String],
    maximumTeamWorkCount: Long,
    weightedDegree: Long,
    componentId: String,
    componentSize: Long,
    inLargestComponent: Boolean,
    communityId: Option[String],
    communitySize: Option[Long],
    approximateBetweenness: Option[Double],
    crossCommunityDegree: Option[Long],
    distinctOtherCommunityCount: Option[Long],
    participationCoefficient: Option[Double],
    bridgeScore: Option[Double],
    coreness: Option[Int],
    provenance: Provenance
) derives ReadWriter

/** A candidate link produced by blocking, before a decision (match-candidate-v4).
  *
  * v3 added typed endpoint references (`sourceKind`, `targetKind`), so a candidate can link a
  * mention to another mention or to a source author profile before any researcher ID exists (Phase
  * 4 J06). v4 (Phase 5) adds `featureSetVersion`, so `provenance.modelVersion` is free for a model
  * (for example the LLM adjudication model), and makes `score` optional, so a missing primary
  * feature (`None`) is distinct from a measured zero (`Some(0.0)`). Allowed kinds by `entityKind`
  * (validated):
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
  * @param featureSetVersion
  *   version of the deterministic feature set that computed `features` and `score` (a version
  *   token: lower-case letters, digits, '.', and '-'). It fixes the meaning of every feature name.
  * @param features
  *   computed features by name. A feature whose input is missing is absent from the map, never
  *   written as 0.0.
  * @param score
  *   primary blocking or similarity score in [0, 1], or `None` when the feature it is computed from
  *   could not be computed (for example a name or title that normalizes to empty). `Some(0.0)` is a
  *   measured zero. Written as `null` on the wire when absent.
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
    featureSetVersion: String,
    features: Map[String, Double],
    score: Option[Double],
    provenance: Provenance
) derives ReadWriter

/** An entity-resolution decision. The policy version, run ID, and (when applicable) model and
  * prompt versions are in `provenance`; validation requires `provenance.policyVersion`.
  *
  * v3 (Phase 5 Session B, human ruling in repair 03) adds `featureSetVersion`, so the deterministic
  * feature set that produced `features` is recorded next to them, while `provenance.modelVersion`
  * holds the LLM adjudication model when one decided.
  *
  * v4 (Phase 5 Session B step 5a, human ruling in repair 04) adds typed endpoint kinds
  * (`sourceKind`, `targetKind`), validated exactly like [[MatchCandidate]]'s (same allowed kinds
  * per `entityKind`, same ID form per kind, same canonical order for MENTION-to-MENTION and
  * SOURCE_AUTHOR_PROFILE-to-SOURCE_AUTHOR_PROFILE pairs), so a researcher decision between two
  * mentions or two source author profiles is valid without inventing a researcher ID. It also adds
  * `matchPath`, which replaces the `MATCH_PATH:<path>` entry in `rulesFired`.
  *
  * @param sourceKind
  *   typed reference kind of `sourceId`.
  * @param sourceId
  *   source record, mention, profile, or entity ID being resolved.
  * @param targetKind
  *   typed reference kind of `targetId`; never SOURCE_RECORD.
  * @param targetId
  *   candidate target ID.
  * @param featureSetVersion
  *   version of the deterministic feature set that computed `features` (a version token: lower-case
  *   letters, digits, '.', and '-'). It fixes the meaning of every feature name.
  * @param features
  *   features used, by name.
  * @param rulesFired
  *   deterministic rules that fired. No entry may start with `MATCH_PATH:`; the path is
  *   `matchPath`.
  * @param matchPath
  *   how the decision was reached. LLM_ADJUDICATED requires `provenance.modelVersion` and
  *   `provenance.promptVersion`.
  * @param confidence
  *   decision confidence in [0, 1].
  * @param decidedAt
  *   ISO-8601 instant of the decision. Recorded data only; never an input to any stable ID.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class MatchDecision(
    schemaVersion: String,
    entityKind: MatchEntityKind,
    sourceKind: MatchRefKind,
    sourceId: String,
    targetKind: MatchRefKind,
    targetId: String,
    featureSetVersion: String,
    features: Map[String, Double],
    rulesFired: Vector[String],
    matchPath: MatchPath,
    decision: MatchOutcome,
    confidence: Double,
    reasonCodes: Vector[String],
    decidedAt: String,
    provenance: Provenance
) derives ReadWriter

object MatchDecision:
  /** Prefix of the retired `rulesFired` match-path entry (match-decision-v3 era). Since v4 the
    * match path is the `matchPath` field, and validation rejects any `rulesFired` entry with this
    * prefix.
    */
  val LegacyMatchPathPrefix: String = "MATCH_PATH:"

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
