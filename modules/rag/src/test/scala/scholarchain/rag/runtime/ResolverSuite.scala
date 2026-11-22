package scholarchain.rag.runtime

import scholarchain.core.runtime.{
  MatchBasis,
  PlanSource,
  QueryEvidenceType,
  QueryOperation,
  QueryPlan,
  ResolutionReason,
  ResolutionStatus
}
import scholarchain.core.wire.SchemaVersions
import scholarchain.rag.runtime.resolve.ResearcherResolverAgent
import scholarchain.storage.graph.NameIndex

import GraphFixture.*

/** ResearcherResolverAgent over the homonym fixture: names resolve only through the graph name
  * index; AMBIGUOUS returns every candidate; NOT_FOUND abstains; identity status always surfaces.
  */
class ResolverSuite extends munit.FunSuite:
  private lazy val graph = RecordingGraph(GraphFixture.graph())

  private def resolver = ResearcherResolverAgent(
    graph,
    NameIndex(graph, All, 100, 10),
    GraphFixture.factory,
    All,
    100,
    10
  )

  test("a unique name resolves with its candidate fields and UNIQUE_MATCH") {
    val r = resolver.resolveName("Ada Lovelace").toOption.get
    assertEquals(r.status, ResolutionStatus.RESOLVED)
    assertEquals(r.resolvedId, Some(Ada))
    assertEquals(r.reasonCodes, Vector(ResolutionReason.UNIQUE_MATCH))
    val c = r.candidates.head
    assertEquals((c.publicationCount, c.institution), (Some(10L), Some("Example University")))
    assertEquals(c.topCoauthors.map(_.researcherId), Vector(Grace, Wei1))
    assertEquals(c.matchBasis, MatchBasis.EXACT_NAME_KEY)
  }

  test("homonyms are AMBIGUOUS with every candidate and identity uncertainty; nothing is chosen") {
    val r = resolver.resolveName("Wei Wang").toOption.get
    assertEquals(r.status, ResolutionStatus.AMBIGUOUS)
    assertEquals(r.resolvedId, None)
    assertEquals(r.candidates.map(_.researcherId).toSet, Set(Wei1, Wei2))
    assertEquals(r.candidates.map(_.researcherId), r.candidates.map(_.researcherId).sorted)
    assertEquals(
      r.reasonCodes,
      Vector(ResolutionReason.MULTIPLE_CANDIDATES, ResolutionReason.IDENTITY_UNCERTAIN)
    )
  }

  test("a DBLP homonym number narrows to that researcher only") {
    val r = resolver.resolveName("Wei Wang 0001").toOption.get
    assertEquals((r.status, r.resolvedId), (ResolutionStatus.RESOLVED, Some(Wei1)))
    assertEquals(r.candidates.head.matchBasis, MatchBasis.HOMONYM_SUFFIX)
    val none = resolver.resolveName("Wei Wang 0007").toOption.get
    assertEquals(none.status, ResolutionStatus.NOT_FOUND)
    assertEquals(none.reasonCodes, Vector(ResolutionReason.NO_CANDIDATE))
  }

  test("an unknown name is NOT_FOUND; there is no fuzzy or vector fallback") {
    val r = resolver.resolveName("Ada Lovelac").toOption.get
    assertEquals((r.status, r.candidates), (ResolutionStatus.NOT_FOUND, Vector.empty))
  }

  test("a resolved researcher with uncertain identity carries IDENTITY_UNCERTAIN") {
    val r = resolver.resolveName("Carol Danvers").toOption.get
    assertEquals(r.status, ResolutionStatus.RESOLVED)
    assertEquals(
      r.reasonCodes,
      Vector(ResolutionReason.UNIQUE_MATCH, ResolutionReason.IDENTITY_UNCERTAIN)
    )
  }

  test("an invalid name (database syntax) is NOT_FOUND with INVALID_NAME and reaches no template") {
    val before = graph.calls.size
    val r = resolver.resolveName("x') MATCH (n) DELETE n").toOption.get
    assertEquals(
      (r.status, r.reasonCodes),
      (ResolutionStatus.NOT_FOUND, Vector(ResolutionReason.INVALID_NAME))
    )
    assertEquals(graph.calls.size, before)
  }

  test("a structured researcher ID resolves through T1 with match basis RESEARCHER_ID") {
    val r = resolver.resolveId(Grace).toOption.get
    assertEquals((r.status, r.resolvedId), (ResolutionStatus.RESOLVED, Some(Grace)))
    assertEquals(r.candidates.head.matchBasis, MatchBasis.RESEARCHER_ID)
    assertEquals(resolver.resolveId(RagIds.missing).toOption.get.status, ResolutionStatus.NOT_FOUND)
  }

  test("resolveAll builds identity evidence for resolved and ambiguous names, in plan order") {
    val plan = new QueryPlan(
      SchemaVersions.QueryPlan,
      "qry-r",
      Vector(QueryOperation.RESEARCHER_PROFILE),
      Vector("Ada Lovelace", "Wei Wang", "Nobody Here"),
      Vector.empty,
      All,
      Vector.empty,
      None,
      Vector.empty,
      false,
      false,
      false,
      false,
      None,
      None,
      None,
      None,
      None,
      PlanSource.STRUCTURED,
      None,
      None
    )
    val st = resolver.resolveAll(plan).toOption.get
    assertEquals(
      st.nameResults.map(_.status),
      Vector(ResolutionStatus.RESOLVED, ResolutionStatus.AMBIGUOUS, ResolutionStatus.NOT_FOUND)
    )
    assertEquals(st.resolvedIds, Vector(Ada))
    assertEquals(
      st.evidence.map(_.evidenceType),
      Vector(QueryEvidenceType.IDENTITY_RESOLUTION, QueryEvidenceType.IDENTITY_RESOLUTION)
    )
    val ada = st.evidence.head
    assertEquals(ada.fields("researcherId"), Ada)
    assertEquals(ada.fields("identityStatus"), "ACCEPTED")
    assertEquals(ada.graph.map(_.templateId), Some("T2_RESEARCHERS_BY_NAME_KEY"))
    assertEquals(st.evidence(1).subjectIds.toSet, Set(Wei1, Wei2))
    assert(!st.complete)
  }

  test("only T1, T2, T3, T4, and T9 are used by resolution") {
    resolver.resolveName("Grace Hopper")
    assert(graph.calls.map(_._1).toSet.subsetOf(Set("T1", "T2", "T3", "T4", "T9")))
  }

object RagIds:
  val missing: String = scholarchain.rag.RagFixtures.rid("Not In Graph")
