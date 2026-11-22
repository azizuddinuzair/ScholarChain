package scholarchain.rag.runtime.retrieval

import scala.util.Try

import scholarchain.core.model.{CollaborationMetric, PathStatus}
import scholarchain.core.runtime.{QueryEvidence, QueryEvidenceType}
import scholarchain.storage.graph.{GraphNode, GraphRel, GraphStore, RankMetric, TemplateId}

/** Why a retrieval stage produced less than was asked (surfaces as an uncertainty note). */
enum NoteCode:
  case METRICS_ABSENT, PATH_NOT_CONNECTED_WITHIN_DEPTH, PATH_TIE_BREAK_NOT_EXHAUSTIVE,
    COMMUNITY_ABSENT, COMMUNITY_MEMBER_SAMPLE, WORK_ABSENT, INSTITUTION_EVIDENCE_UNAVAILABLE,
    RESEARCHER_UNRESOLVED_SKIPPED, TOPIC_ASSOCIATION_UNCERTAIN, COMMUNITY_CONTEXT_ALL_YEARS_ONLY,
    SEMANTIC_UNAVAILABLE, SEMANTIC_TEXT_SKIPPED, VENUE_FILTER_UNSUPPORTED, BRIDGE_METRICS_ABSENT,
    TEAM_SIZE_ABSENT, ANALYSIS_TARGETS_INSUFFICIENT, ORDERING_WITHDRAWN_EVIDENCE_TRUNCATED

/** One note of a stage. Messages are ScholarChain text built from IDs and codes only. */
final case class RetrievalNote(code: NoteCode, message: String, subjectIds: Vector[String])

/** Output of one retrieval stage: evidence (exact stored values), notes, and template calls. */
final case class StageOutput(
    evidence: Vector[QueryEvidence],
    notes: Vector[RetrievalNote],
    templateCalls: Int
):
  def ++(o: StageOutput): StageOutput =
    StageOutput(evidence ++ o.evidence, notes ++ o.notes, templateCalls + o.templateCalls)

object StageOutput:
  val empty: StageOutput = StageOutput(Vector.empty, Vector.empty, 0)

  def note(code: NoteCode, message: String, subjects: Vector[String], calls: Int): StageOutput =
    StageOutput(Vector.empty, Vector(RetrievalNote(code, message, subjects)), calls)

  /** Runs `f` over `xs` in order, stopping at the first failure. */
  def each[A](xs: Vector[A])(f: A => Either[String, StageOutput]): Either[String, StageOutput] =
    xs.foldLeft[Either[String, StageOutput]](Right(empty))((acc, x) =>
      acc.flatMap(o => f(x).map(o ++ _))
    )

/** Helpers shared by the graph stages. */
private[retrieval] object GraphText:
  def displayName(n: GraphNode): String =
    ValueText.text(n.str("displayName").filter(_.trim.nonEmpty).getOrElse(n.id))

  /** Work IDs of a stored JSON-array string (for example `maximumTeamWorkIds`); empty if malformed.
    */
  def workIds(s: Option[String]): Vector[String] =
    s.flatMap(v => Try(ujson.read(v).arr.toVector.map(_.str)).toOption).getOrElse(Vector.empty)

  def edgeFields(prefix: String, e: GraphRel): Map[String, String] =
    e.properties.toVector
      .map((k, v) => s"$prefix$k" -> ValueText.of(v))
      .filter(_._2.length <= QueryEvidence.MaxFieldValueChars)
      .toMap + (s"${prefix}edgeId" -> e.id)

/** CollaborationMetricsAgent: exact stored metric values (T3, T7) and maximum-team works (T8), each
  * with the metric version (graph policy version), window ID, and graph run ID of its evidence.
  * Only graph templates with typed parameters are called; no value is computed here.
  */
final class CollaborationMetricsAgent(
    graph: GraphStore,
    factory: EvidenceFactory,
    val graphLimit: Int
):
  /** Compact fields of a ranking row (the ranked value plus the metrics that explain it). */
  val RankingFields: Set[String] = Set(
    "researcherId",
    "windowId",
    "publicationCount",
    "distinctCoauthorCount",
    "totalCoauthorOccurrences",
    "averageCoauthorsPerPaper",
    "maximumCoauthorsOnOnePaper",
    "maximumTeamWorkIds",
    "weightedDegree",
    "communityId",
    "communitySize",
    "crossCommunityDegree",
    "participationCoefficient",
    "coreness"
  )

  /** The METRIC_RECORD of one researcher in one window (T1 for the name, T3 for the metrics). */
  def metricRecord(researcherId: String, windowId: String): Either[String, StageOutput] =
    for
      node <- graph.researcherById(researcherId)
      metrics <- graph.metrics(researcherId, windowId)
      out <- metrics match
        case None =>
          Right(
            StageOutput.note(
              NoteCode.METRICS_ABSENT,
              s"no metrics node for $researcherId in window $windowId",
              Vector(researcherId),
              2
            )
          )
        case Some(m) =>
          val fields = ValueText.fields(m, _ != "graphRunId") ++
            node.map(n => "displayName" -> GraphText.displayName(n))
          factory
            .graph(
              QueryEvidenceType.METRIC_RECORD,
              Vector(researcherId),
              fields,
              Some(windowId),
              TemplateId.T3_METRICS_BY_RESEARCHER_AND_WINDOW,
              Map("researcherId" -> researcherId, "windowId" -> windowId)
            )
            .map(e => StageOutput(Vector(e), Vector.empty, 2))
    yield out

  /** Top `k` researchers of the window by one rankable metric (T7), one METRIC_RECORD each. */
  def rank(metric: CollaborationMetric, windowId: String, k: Int): Either[String, StageOutput] =
    RankMetric.of(metric) match
      case None     => Left(s"$metric is not a rankable metric")
      case Some(rm) =>
        graph.topResearchers(rm, windowId, math.min(k, graphLimit)).flatMap { rows =>
          StageOutput
            .each(rows) { row =>
              val fields = ValueText.fields(row.metrics, RankingFields.contains) ++ Map(
                "rank" -> row.rank.toString,
                "rankMetric" -> metric.toString,
                "rankProperty" -> rm.property,
                "rankValue" -> ValueText.of(row.value),
                "researcherId" -> row.researcher.id,
                "displayName" -> GraphText.displayName(row.researcher)
              )
              factory
                .graph(
                  QueryEvidenceType.METRIC_RECORD,
                  Vector(row.researcher.id),
                  fields,
                  Some(windowId),
                  TemplateId.T7_TOP_RESEARCHERS,
                  Map("metric" -> rm.toString, "windowId" -> windowId, "limit" -> k.toString)
                )
                .map(e => StageOutput(Vector(e), Vector.empty, 0))
            }
            .map(o => o.copy(templateCalls = o.templateCalls + 1))
        }

  /** WORK evidence (T8) for at most `limit` work IDs, in the given order. */
  def works(workIds: Vector[String], limit: Int): Either[String, StageOutput] =
    StageOutput.each(workIds.distinct.take(math.max(0, limit))) { w =>
      graph.workById(w).flatMap {
        case None =>
          Right(
            StageOutput.note(NoteCode.WORK_ABSENT, s"work $w is not in the graph", Vector(w), 1)
          )
        case Some(n) =>
          val fields = ValueText.fields(n, _ != "title") ++
            n.str("title").map(t => "title" -> ValueText.text(t)) + ("workId" -> n.id)
          factory
            .graph(
              QueryEvidenceType.WORK,
              Vector(n.id),
              fields,
              None,
              TemplateId.T8_WORK_BY_ID,
              Map("workId" -> w)
            )
            .map(e => StageOutput(Vector(e), Vector.empty, 1))
      }
    }

  /** Maximum team size (M_r) of one researcher with its stored work IDs and those works. */
  def teamSize(researcherId: String, windowId: String): Either[String, StageOutput] =
    metricRecord(researcherId, windowId).flatMap { out =>
      val ids = out.evidence.headOption
        .flatMap(e => Some(GraphText.workIds(e.fields.get("maximumTeamWorkIds"))))
        .getOrElse(Vector.empty)
      works(ids, graphLimit).map(out ++ _)
    }

  /** The top `k` by maximum team size (T7) and their maximum-team works, at most `graphLimit` works
    * in total, in rank order.
    */
  def topTeamSize(windowId: String, k: Int): Either[String, StageOutput] =
    rank(CollaborationMetric.MAXIMUM_COAUTHORS_ON_ONE_PAPER, windowId, k).flatMap { out =>
      val ids = out.evidence.flatMap(e => GraphText.workIds(e.fields.get("maximumTeamWorkIds")))
      works(ids, graphLimit).map(out ++ _)
    }

  /** The institutions of a researcher (T9), as identity evidence, or a note that none exists. */
  def institutions(researcherId: String): Either[String, StageOutput] =
    graph.institutions(researcherId, graphLimit).flatMap { hits =>
      if hits.isEmpty then
        Right(
          StageOutput.note(
            NoteCode.INSTITUTION_EVIDENCE_UNAVAILABLE,
            s"the graph holds no institution for $researcherId",
            Vector(researcherId),
            1
          )
        )
      else
        val fields = Map(
          "researcherId" -> researcherId,
          "institutionCount" -> hits.size.toString,
          "institutionIds" -> hits.map(_.institution.id).mkString(";"),
          "institutionNames" -> ValueText.text(
            hits.map(h => h.institution.str("name").getOrElse(h.institution.id)).mkString(";")
          )
        ).filter(_._2.length <= QueryEvidence.MaxFieldValueChars)
        factory
          .graph(
            QueryEvidenceType.IDENTITY_RESOLUTION,
            Vector(researcherId),
            fields,
            None,
            TemplateId.T9_INSTITUTIONS_OF_RESEARCHER,
            Map("researcherId" -> researcherId, "limit" -> graphLimit.toString)
          )
          .map(e => StageOutput(Vector(e), Vector.empty, 1))
    }

/** PathFinderAgent: direct coauthors (T4) and bounded shortest paths (T5) within one window, with
  * researcher IDs, edge weights, years, supporting work IDs, and provenance for every hop. Depth,
  * result count, and timeout limits are the templates' (validated in storage's GraphTemplates).
  */
final class PathFinderAgent(
    graph: GraphStore,
    factory: EvidenceFactory,
    graphLimit: Int,
    maxPathDepth: Int
):
  def coauthors(researcherId: String, windowId: String, k: Int): Either[String, StageOutput] =
    val limit = math.min(k, graphLimit)
    graph.coauthors(researcherId, windowId, limit).flatMap { hits =>
      StageOutput
        .each(hits.zipWithIndex) { (h, i) =>
          val fields = GraphText.edgeFields("", h.edge) ++ Map(
            "researcherId" -> researcherId,
            "coauthorId" -> h.coauthor.id,
            "coauthorDisplayName" -> GraphText.displayName(h.coauthor),
            "coauthorRank" -> (i + 1).toString
          )
          factory
            .graph(
              QueryEvidenceType.COAUTHOR_EDGE,
              Vector(researcherId, h.coauthor.id),
              fields,
              Some(windowId),
              TemplateId.T4_COAUTHORS_IN_WINDOW,
              Map("researcherId" -> researcherId, "windowId" -> windowId, "limit" -> limit.toString)
            )
            .map(e => StageOutput(Vector(e), Vector.empty, 0))
        }
        .map(o => o.copy(templateCalls = o.templateCalls + 1))
    }

  def shortestPath(
      sourceId: String,
      targetId: String,
      windowId: String,
      maxDepth: Int
  ): Either[String, StageOutput] =
    val depth = math.min(maxDepth, maxPathDepth)
    graph.shortestPath(sourceId, targetId, windowId, depth).flatMap { p =>
      if p.status != PathStatus.CONNECTED || p.researcherIds.size < 2 then
        Right(
          StageOutput.note(
            NoteCode.PATH_NOT_CONNECTED_WITHIN_DEPTH,
            s"no coauthorship path from $sourceId to $targetId within $depth hops in window $windowId",
            Vector(sourceId, targetId),
            1
          )
        )
      else
        val names =
          p.researcherIds.foldLeft[Either[String, Vector[String]]](Right(Vector.empty))((acc, id) =>
            acc.flatMap(ns =>
              graph.researcherById(id).map(n => ns :+ n.fold(id)(GraphText.displayName))
            )
          )
        names.flatMap { ns =>
          val hops = p.edges.zipWithIndex.flatMap { (e, i) =>
            val pre = s"hop${i + 1}."
            GraphText.edgeFields(pre, e).filter((k, _) => !k.endsWith("supportRowCount")) ++ Map(
              s"${pre}from" -> p.researcherIds(i),
              s"${pre}to" -> p.researcherIds(i + 1)
            )
          }.toMap
          val names = ns.zipWithIndex.map((n, i) => s"name$i" -> n).toMap
          val fields = hops ++ names ++ Map(
            "hopCount" -> (p.researcherIds.size - 1).toString,
            "sourceId" -> sourceId,
            "targetId" -> targetId,
            "windowId" -> windowId,
            "maxDepth" -> depth.toString,
            "pathResearcherIds" -> p.researcherIds.mkString(";"),
            "shortestPathsSeen" -> p.shortestPathsSeen.toString,
            "tieBreakExhaustive" -> p.tieBreakExhaustive.toString
          )
          val notes =
            if p.tieBreakExhaustive then Vector.empty
            else
              Vector(
                RetrievalNote(
                  NoteCode.PATH_TIE_BREAK_NOT_EXHAUSTIVE,
                  "the hop count is exact, but other shortest paths of the same length may exist " +
                    "beyond the candidate cap",
                  Vector(sourceId, targetId)
                )
              )
          factory
            .graph(
              QueryEvidenceType.PATH,
              p.researcherIds,
              fields,
              Some(windowId),
              TemplateId.T5_SHORTEST_PATH,
              Map(
                "sourceId" -> sourceId,
                "targetId" -> targetId,
                "windowId" -> windowId,
                "maxDepth" -> depth.toString
              )
            )
            .map(e => StageOutput(Vector(e), notes, 1 + ns.size))
        }
    }

/** CommunityAnalystAgent: community membership and size (T3), a bounded member sample (T6), and the
  * researcher's bridge metrics (participation coefficient, cross-community degree, approximate
  * betweenness, coreness) from the same metric record, so direct degree and structural bridge
  * importance are reported as separate stored values.
  */
final class CommunityAnalystAgent(
    graph: GraphStore,
    factory: EvidenceFactory,
    metrics: CollaborationMetricsAgent,
    graphLimit: Int
):
  def community(researcherId: String, windowId: String): Either[String, StageOutput] =
    metrics.metricRecord(researcherId, windowId).flatMap { out =>
      val communityId = out.evidence.headOption.flatMap(_.fields.get("communityId"))
      communityId match
        case None =>
          Right(
            out ++ StageOutput.note(
              NoteCode.COMMUNITY_ABSENT,
              s"no community for $researcherId in window $windowId",
              Vector(researcherId),
              0
            )
          )
        case Some(c) =>
          val size = out.evidence.headOption.flatMap(_.fields.get("communitySize"))
          communityRecord(c, windowId, size).map(out ++ _)
    }

  /** The COMMUNITY_RECORD of one community (T6 member sample), with the stored community size
    * copied from the metric record it was found in (`communitySize`, when present).
    */
  def communityRecord(
      communityId: String,
      windowId: String,
      communitySize: Option[String]
  ): Either[String, StageOutput] =
    val c = communityId
    graph.communityMembers(c, windowId, graphLimit).flatMap { members =>
      val ids = members.map(_.researcher.id)
      // The largest prefix of the ID-ordered members that fits one evidence field.
      val sample = ids.inits
        .find(_.mkString(";").length <= QueryEvidence.MaxFieldValueChars)
        .getOrElse(Vector.empty)
      val fields = Map(
        "communityId" -> c,
        "windowId" -> windowId,
        "memberSampleIds" -> sample.mkString(";"),
        "memberSampleCount" -> sample.size.toString,
        "memberSampleOrder" -> "researcherId ascending",
        "memberLimit" -> graphLimit.toString
      ) ++ communitySize.map("communitySize" -> _)
      factory
        .graph(
          QueryEvidenceType.COMMUNITY_RECORD,
          Vector(c),
          fields,
          Some(windowId),
          TemplateId.T6_COMMUNITY_MEMBERS,
          Map("communityId" -> c, "windowId" -> windowId, "limit" -> graphLimit.toString)
        )
        .map { e =>
          val note = StageOutput.note(
            NoteCode.COMMUNITY_MEMBER_SAMPLE,
            s"community $c lists a sample of ${sample.size} members, not all members",
            Vector(c),
            0
          )
          StageOutput(Vector(e), Vector.empty, 1) ++ note
        }
    }
