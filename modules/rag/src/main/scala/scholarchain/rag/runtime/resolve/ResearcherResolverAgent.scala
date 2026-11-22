package scholarchain.rag.runtime.resolve

import scala.util.Try

import scholarchain.core.ids.NameKey
import scholarchain.core.model.{MatchOutcome, MergeStatus}
import scholarchain.core.runtime.{
  CoauthorSummary,
  MatchBasis,
  QueryEvidence,
  QueryEvidenceType,
  QueryPlan,
  ResolutionCandidate,
  ResolutionReason,
  ResolutionResult,
  ResolutionStatus
}
import scholarchain.core.wire.SchemaVersions
import scholarchain.rag.runtime.retrieval.{EvidenceFactory, ValueText}
import scholarchain.storage.graph.{GraphStore, NameIndex, NameLookup, TemplateId}

/** Resolutions of one plan, the identity evidence built from them, and the stage latency. */
final case class ResolutionStage(
    nameResults: Vector[ResolutionResult],
    idResults: Vector[ResolutionResult],
    evidence: Vector[QueryEvidence],
    latencyMs: Long
):
  def all: Vector[ResolutionResult] = nameResults ++ idResults

  /** Resolved researcher IDs in plan order (names first, then IDs), distinct. */
  def resolvedIds: Vector[String] = all.flatMap(_.resolvedId).distinct

  def ambiguous: Vector[ResolutionResult] = all.filter(_.status == ResolutionStatus.AMBIGUOUS)
  def notFound: Vector[ResolutionResult] = all.filter(_.status == ResolutionStatus.NOT_FOUND)

  /** True when every name and ID of the plan resolved. */
  def complete: Boolean = all.forall(_.status == ResolutionStatus.RESOLVED)

/** ResearcherResolverAgent: researcher names resolve ONLY through the graph name index (T2
  * semantics, [[NameIndex]]); there is no vector or fuzzy fallback, and this class has no vector
  * dependency at all.
  *   - RESOLVED needs exactly one candidate.
  *   - AMBIGUOUS returns every candidate with its disambiguation fields; metrics abstain for it.
  *   - NOT_FOUND (no candidate, or a name that normalizes to nothing) abstains.
  *   - Identity status is always attached: IDENTITY_UNCERTAIN when any candidate is not ACCEPTED
  *     and UNMERGED/MERGED; CANDIDATE_LIMIT_REACHED when T2 returned its full limit.
  *   - Structured researcher IDs resolve through T1 (match basis RESEARCHER_ID).
  *
  * Each RESOLVED or AMBIGUOUS result also yields one IDENTITY_RESOLUTION evidence item (subjects:
  * the candidates), so answers can cite the identity facts.
  */
final class ResearcherResolverAgent(
    graph: GraphStore,
    index: NameIndex,
    factory: EvidenceFactory,
    allYearsWindowId: String,
    candidateLimit: Int,
    topCoauthorLimit: Int,
    clockMs: () => Long = () => System.nanoTime() / 1000000L
):
  private def reasons(
      candidates: Vector[ResolutionCandidate],
      status: ResolutionStatus,
      limitReached: Boolean,
      invalid: Boolean
  ): Vector[ResolutionReason] =
    val base = status match
      case ResolutionStatus.RESOLVED  => ResolutionReason.UNIQUE_MATCH
      case ResolutionStatus.AMBIGUOUS => ResolutionReason.MULTIPLE_CANDIDATES
      case ResolutionStatus.NOT_FOUND =>
        if invalid then ResolutionReason.INVALID_NAME else ResolutionReason.NO_CANDIDATE
    Vector(
      Some(base),
      Option.when(candidates.exists(!_.identityCertain))(ResolutionReason.IDENTITY_UNCERTAIN),
      Option.when(limitReached)(ResolutionReason.CANDIDATE_LIMIT_REACHED)
    ).flatten

  private def statusOf(n: Int): ResolutionStatus =
    if n == 1 then ResolutionStatus.RESOLVED
    else if n >= 2 then ResolutionStatus.AMBIGUOUS
    else ResolutionStatus.NOT_FOUND

  private def checked(r: ResolutionResult): Either[String, ResolutionResult] =
    val es = ResolutionResult.validate(r)
    if es.isEmpty then Right(r)
    else Left("resolution result is invalid: " + es.map(_.message).mkString("; "))

  /** Resolves one name through the name index. */
  def resolveName(name: String): Either[String, ResolutionResult] =
    val formOk = name != null && QueryPlan.NameForm.matches(name) && name == name.trim
    if !formOk || NameKey.normalize(name).isEmpty then
      checked(
        ResolutionResult(
          SchemaVersions.ResolutionResult,
          String.valueOf(name),
          NameKey.normalize(String.valueOf(name)),
          ResolutionStatus.NOT_FOUND,
          Vector.empty,
          Vector(ResolutionReason.INVALID_NAME),
          factory.graphRunId
        )
      )
    else
      index.lookup(name).flatMap { (l: NameLookup) =>
        val cs = l.candidates.sortBy(_.researcherId)
        val status = statusOf(cs.size)
        checked(
          ResolutionResult(
            SchemaVersions.ResolutionResult,
            name,
            l.nameKey,
            status,
            cs,
            reasons(cs, status, l.candidateLimitReached, invalid = false),
            factory.graphRunId
          )
        )
      }

  /** Resolves one structured researcher ID through T1. */
  def resolveId(researcherId: String): Either[String, ResolutionResult] =
    graph.researcherById(researcherId).flatMap { node =>
      val candidate: Either[String, Option[ResolutionCandidate]] = node match
        case None    => Right(None)
        case Some(n) =>
          for
            merge <- n
              .str("mergeStatus")
              .flatMap(s => Try(MergeStatus.valueOf(s)).toOption)
              .toRight(s"${n.id}: mergeStatus missing or unknown")
            identity <- n
              .str("identityStatus")
              .flatMap(s => Try(MatchOutcome.valueOf(s)).toOption)
              .toRight(s"${n.id}: identityStatus missing or unknown")
            coauthors <- graph.coauthors(n.id, allYearsWindowId, topCoauthorLimit)
            metrics <- graph.metrics(n.id, allYearsWindowId)
            institutions <- graph.institutions(n.id, 1)
          yield Some(
            ResolutionCandidate(
              n.id,
              n.str("displayName").filter(_.trim.nonEmpty).getOrElse(n.id),
              merge,
              identity,
              NameIndex.orcidOf(n),
              institutions.headOption.flatMap(_.institution.str("name")).filter(_.trim.nonEmpty),
              coauthors.flatMap(h =>
                h.edge
                  .long("jointPublicationCount")
                  .filter(_ >= 1)
                  .map(c =>
                    CoauthorSummary(
                      h.coauthor.id,
                      h.coauthor
                        .str("displayName")
                        .filter(_.trim.nonEmpty)
                        .getOrElse(h.coauthor.id),
                      c
                    )
                  )
              ),
              metrics.flatMap(_.long("publicationCount")),
              MatchBasis.RESEARCHER_ID
            )
          )
      candidate.flatMap { c =>
        val cs = c.toVector
        val status = statusOf(cs.size)
        checked(
          ResolutionResult(
            SchemaVersions.ResolutionResult,
            researcherId,
            NameKey.normalize(researcherId),
            status,
            cs,
            reasons(cs, status, limitReached = false, invalid = false),
            factory.graphRunId
          )
        )
      }
    }

  /** The IDENTITY_RESOLUTION evidence of a RESOLVED or AMBIGUOUS result. */
  def evidenceOf(r: ResolutionResult, byId: Boolean): Either[String, Option[QueryEvidence]] =
    if r.candidates.isEmpty then Right(None)
    else
      val base = Map(
        "queryName" -> ValueText.text(r.queryName),
        "nameKey" -> r.nameKey,
        "resolutionStatus" -> r.status.toString,
        "candidateCount" -> r.candidates.size.toString,
        "reasonCodes" -> r.reasonCodes.map(_.toString).mkString(";")
      )
      val single = r.candidates match
        case Vector(c) =>
          Map(
            "researcherId" -> c.researcherId,
            "displayName" -> ValueText.text(c.displayName),
            "mergeStatus" -> c.mergeStatus.toString,
            "identityStatus" -> c.identityStatus.toString,
            "matchBasis" -> c.matchBasis.toString
          ) ++ c.orcid.map("orcid" -> _) ++ c.institution.map(i =>
            "institution" -> ValueText.text(i)
          ) ++
            c.publicationCount.map(p => "allYearsPublicationCount" -> p.toString)
        case _ => Map.empty[String, String]
      val (template, params) =
        if byId then (TemplateId.T1_RESEARCHER_BY_ID, Map("researcherId" -> r.queryName))
        else
          (
            TemplateId.T2_RESEARCHERS_BY_NAME_KEY,
            Map("nameKey" -> r.nameKey, "limit" -> candidateLimit.toString)
          )
      factory
        .graph(
          QueryEvidenceType.IDENTITY_RESOLUTION,
          r.candidates.map(_.researcherId),
          base ++ single,
          None,
          template,
          params
        )
        .map(Some(_))

  /** Resolves every name and ID of the plan. */
  def resolveAll(plan: QueryPlan): Either[String, ResolutionStage] =
    val t0 = clockMs()
    def all[A, B](xs: Vector[A])(f: A => Either[String, B]): Either[String, Vector[B]] =
      xs.foldLeft[Either[String, Vector[B]]](Right(Vector.empty))((acc, x) =>
        acc.flatMap(bs => f(x).map(bs :+ _))
      )
    for
      names <- all(plan.researcherNames)(resolveName)
      ids <- all(plan.researcherIds)(resolveId)
      ev1 <- all(names)(r => evidenceOf(r, byId = false))
      ev2 <- all(ids)(r => evidenceOf(r, byId = true))
    yield ResolutionStage(names, ids, (ev1 ++ ev2).flatten, clockMs() - t0)
