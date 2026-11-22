package scholarchain.storage

import scholarchain.core.model.{MatchOutcome, MergeStatus}
import scholarchain.core.runtime.{MatchBasis, ResolutionReason, ResolutionResult, ResolutionStatus}
import scholarchain.core.wire.SchemaVersions
import scholarchain.storage.LocalGraphFixtures.*
import scholarchain.storage.PhaseSixGraph.{id, lbl}
import scholarchain.storage.graph.*

/** The name index (T2 semantics) on the Phase 6 homonym fixture, over the local backend and the
  * Neptune fake: exact name keys, DBLP homonym numbers, every candidate with its fields.
  */
class NameIndexSuite extends munit.FunSuite:
  private lazy val files = phaseSix(Fixtures.GraphRunId)
  private lazy val localGraph = local(files)
  private lazy val fakeGraph = fake(files)
  private def index(g: GraphStore, limit: Int = 100) = NameIndex(g, "all-years", limit, 10)
  private lazy val idx = index(localGraph)

  private def ok[A](e: Either[String, A]): A = e.fold(m => fail(m), identity)
  private def labels(l: NameLookup) = l.candidates.map(c => lbl(c.researcherId))

  test("an exact name key returns the one candidate with every disambiguation field") {
    val l = ok(idx.lookup("Dan Dee"))
    assertEquals((l.nameKey, l.homonymSuffix, l.candidateLimitReached), ("dan dee", None, false))
    val d = l.candidates.head
    assertEquals(labels(l), Vector("D"))
    assertEquals(
      (d.mergeStatus, d.identityStatus, d.matchBasis),
      (MergeStatus.MERGED, MatchOutcome.ACCEPTED, MatchBasis.EXACT_NAME_KEY)
    )
    assertEquals(d.displayName, "Dan Dee")
    // D: works W05, W06, W07 in all-years; one coauthor D1 with 3 joint works.
    assertEquals(d.publicationCount, Some(3L))
    assertEquals(
      d.topCoauthors.map(c => (lbl(c.researcherId), c.displayName, c.jointPublicationCount)),
      Vector(("D1", "Di One", 3L))
    )
    assertEquals((d.orcid, d.institution), (None, None))
  }

  test("a homonym family returns every candidate in ID order with its identity status") {
    val l = ok(idx.lookup("Xi Xu"))
    assertEquals(labels(l), Vector("X2", "X1", "X"))
    assertEquals(
      l.candidates.map(c => (c.mergeStatus, c.identityStatus)),
      Vector(
        (MergeStatus.REJECTED_CONFLICT, MatchOutcome.CONFLICT),
        (MergeStatus.REJECTED_CONFLICT, MatchOutcome.ACCEPTED),
        (MergeStatus.REJECTED_CONFLICT, MatchOutcome.CONFLICT)
      )
    )
    assert(l.candidates.forall(_.matchBasis == MatchBasis.EXACT_NAME_KEY))
    assertEquals(labels(ok(idx.lookup("UMA   un"))), Vector("U", "U2"))
  }

  test("a DBLP homonym number narrows to the researcher that carries it, never to another") {
    val x1 = ok(idx.lookup("Xi Xu 0001"))
    assertEquals((x1.nameKey, x1.homonymSuffix), ("xi xu", Some("0001")))
    assertEquals(labels(x1), Vector("X1"))
    assertEquals(x1.candidates.head.matchBasis, MatchBasis.HOMONYM_SUFFIX)
    // D merged "Dan Dee" and "Dan Dee 0001": the homonym number finds D.
    assertEquals(labels(ok(idx.lookup("Dan Dee 0001"))), Vector("D"))
    // No researcher carries 0007: no candidate (no fall-back to the other Xi Xu researchers).
    assertEquals(ok(idx.lookup("Xi Xu 0007")).candidates, Vector.empty)
    assertEquals(labels(ok(idx.lookup("Oz Ode 0003"))), Vector("O3"))
  }

  test("the candidate limit is reported; no candidate and an empty key are not errors") {
    val two = ok(index(localGraph, 2).lookup("Oz Ode"))
    assertEquals((labels(two), two.candidateLimitReached), (Vector("O", "O3"), true))
    assertEquals(ok(index(localGraph, 4).lookup("Oz Ode")).candidateLimitReached, true)
    assertEquals(ok(index(localGraph, 5).lookup("Oz Ode")).candidateLimitReached, false)
    assertEquals(ok(idx.lookup("Nobody Here")).candidates, Vector.empty)
    val empty = ok(idx.lookup("!!! ---"))
    assertEquals((empty.nameKey, empty.candidates), ("", Vector.empty))
  }

  test("ORCID comes from the ID or externalIds; institution is the first by institution ID") {
    val a1 = ok(idx.lookup("Ann One")).candidates.head
    assertEquals(a1.researcherId, id("A1"))
    assertEquals(a1.orcid, Some("0000-0002-1825-0097"))
    assertEquals(a1.institution, Some("Alpha Institute"))
    assertEquals(ok(idx.lookup("Cy Two")).candidates.head.institution, Some("Alpha Institute"))
    val withIds = GraphNode(
      "openalex:A5",
      "Researcher",
      Map(
        "externalIds" -> scholarchain.core.storage.NeptuneValue.Str(
          """[{"idType":"OPENALEX","value":"A5"},{"idType":"ORCID","value":"0000-0001-5000-258X"}]"""
        )
      )
    )
    assertEquals(NameIndex.orcidOf(withIds), Some("0000-0001-5000-258X"))
    assertEquals(NameIndex.homonymSuffix("Peter He 0001"), Some("0001"))
    assertEquals(NameIndex.homonymSuffix("0001"), None)
    assertEquals(NameIndex.homonymSuffix("Agent 007"), None)
  }

  test("the local backend and the Neptune fake give the same lookups") {
    val names = Vector(
      "Dan Dee",
      "Xi Xu",
      "Xi Xu 0002",
      "Oz Ode",
      "Uma Un",
      "Ann One",
      "Lu Lam 0001",
      "Nobody"
    )
    names.foreach(n => assertEquals(ok(idx.lookup(n)), ok(index(fakeGraph).lookup(n)), n))
  }

  test("candidates satisfy the resolution-result-v1 contract (RESOLVED and AMBIGUOUS examples)") {
    def result(l: NameLookup, status: ResolutionStatus, reasons: Vector[ResolutionReason]) =
      ResolutionResult(
        SchemaVersions.ResolutionResult,
        l.queryName,
        l.nameKey,
        status,
        l.candidates,
        reasons,
        Fixtures.GraphRunId
      )
    val d = ok(idx.lookup("Dan Dee"))
    assertEquals(
      ResolutionResult.validate(
        result(d, ResolutionStatus.RESOLVED, Vector(ResolutionReason.UNIQUE_MATCH))
      ),
      Vector.empty
    )
    val x = ok(idx.lookup("Xi Xu"))
    assertEquals(
      ResolutionResult.validate(
        result(
          x,
          ResolutionStatus.AMBIGUOUS,
          Vector(ResolutionReason.MULTIPLE_CANDIDATES, ResolutionReason.IDENTITY_UNCERTAIN)
        )
      ),
      Vector.empty
    )
  }
