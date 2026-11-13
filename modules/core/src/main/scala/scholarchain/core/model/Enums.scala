package scholarchain.core.model

import upickle.default.ReadWriter

// Shared enumerations. Each case serializes as its exact name (for example "DBLP"), so case
// names are part of the wire contract: renaming a case is a wire change that needs a schema
// version change and updated contract tests.

/** Source dataset of a record. DBLP is the seed; OpenAlex, ORCID, and Crossref are enrichment. */
enum SourceType derives ReadWriter:
  case DBLP, OPENALEX, ORCID, CROSSREF

/** Entity-resolution decision outcome (course spec, "Entity linkage policy"). */
enum MatchOutcome derives ReadWriter:
  case ACCEPTED, REJECTED, UNRESOLVED, CONFLICT

/** What kind of entity a match candidate or decision links. */
enum MatchEntityKind derives ReadWriter:
  case WORK, RESEARCHER, VENUE, INSTITUTION

/** Kind of evidence an [[EvidenceItem]] carries. */
enum EvidenceType derives ReadWriter:
  case SOURCE_RECORD, COAUTHOR_EDGE, GRAPH_PATH, METRIC, MATCH_DECISION, TEXT_CHUNK, COMMUNITY,
    PROFILE

/** Collaboration measures (course spec, "What must be measured"). The per-researcher symbols are
  * P_r, C_r, T_r, A_r, M_r, and W_r; the rest are connectivity, community, and bridge measures.
  */
enum CollaborationMetric derives ReadWriter:
  /** P_r: number of publications attributed to the researcher. */
  case PUBLICATION_COUNT

  /** C_r: number of distinct resolved coauthors. */
  case DISTINCT_COAUTHOR_COUNT

  /** T_r: total coauthor occurrences, summed over publications as (team size - 1). */
  case TOTAL_COAUTHOR_OCCURRENCES

  /** A_r: T_r / P_r. */
  case AVERAGE_COAUTHORS_PER_PAPER

  /** M_r: maximum (team size - 1) over the researcher's publications. */
  case MAXIMUM_COAUTHORS_ON_ONE_PAPER

  /** W_r: sum of joint-publication counts over the researcher's coauthor edges. */
  case WEIGHTED_DEGREE

  /** Joint publication count of one coauthor edge (the edge weight). */
  case JOINT_PUBLICATION_COUNT

  /** d(u,v): shortest coauthorship-path length. */
  case SHORTEST_PATH_LENGTH

  /** componentSize(r): number of researchers in the connected component. */
  case COMPONENT_SIZE

  /** Number of researchers in the researcher's community. */
  case COMMUNITY_SIZE

  /** Betweenness centrality or a documented approximation of it. */
  case APPROXIMATE_BETWEENNESS

  /** Number of coauthor edges whose other endpoint lies in a different community. */
  case CROSS_COMMUNITY_DEGREE

  /** Participation coefficient over communities, in [0, 1]. */
  case PARTICIPATION_COEFFICIENT

  /** K-core number. */
  case CORENESS

/** Operations a normalized [[QueryPlan]] can request. */
enum QueryOperation derives ReadWriter:
  case RANK_RESEARCHERS, RESOLVE_RESEARCHER, GET_METRICS, FIND_PATH, GET_NEIGHBORS, GET_COMPONENT,
    GET_COMMUNITY, BRIDGE_ANALYSIS, TEAM_SIZE_ANALYSIS, SEMANTIC_CONTEXT, TEMPORAL_TREND

/** Outcome of checking one answer claim against the evidence bundle. */
enum VerificationStatus derives ReadWriter:
  /** Every material part of the claim is supported by cited evidence. */
  case VERIFIED

  /** Supported in part; the claim must carry an uncertainty statement. */
  case UNCERTAIN

  /** No supporting evidence was found. */
  case UNSUPPORTED

  /** Cited or retrieved evidence contradicts the claim. */
  case CONTRADICTED

/** Research graph node classes (course spec, "Research graph model"). */
enum NodeType derives ReadWriter:
  case RESEARCHER, AUTHOR_MENTION, WORK, VENUE, INSTITUTION, TOPIC, TEXT_CHUNK, DATASET_SNAPSHOT

/** Research graph edge classes (course spec, "Research graph model"). */
enum EdgeType derives ReadWriter:
  case AUTHORED, RESOLVES_TO, COAUTHORED_WITH, PUBLISHED_IN, AFFILIATED_WITH, HAS_TOPIC,
    DERIVED_FROM, SUPPORTED_BY

  /** COAUTHORED_WITH is undirected: its endpoints are stored in canonical order. */
  def undirected: Boolean = this == EdgeType.COAUTHORED_WITH

/** Work-ID namespaces, in the order [[scholarchain.core.ids.WorkId.authoritative]] prefers. */
enum WorkNamespace(val prefix: String):
  case DOI extends WorkNamespace("doi")
  case ARXIV extends WorkNamespace("arxiv")
  case DBLP extends WorkNamespace("dblp")
  case OPENALEX extends WorkNamespace("openalex")
