package scholarchain.entityresolutionllm.runner

import scholarchain.core.ids.MentionId
import scholarchain.core.model.*
import scholarchain.core.wire.SchemaVersions
import scholarchain.entityresolution.adjudication.{AdjudicationInput, AdjudicationPrompt}
import scholarchain.entityresolution.scoring.{Decider, MatchDecisions, PairDecision, PairEvidence}
import scholarchain.entityresolutionllm.LlmTestSupport

/** Building adjudication inputs from source records, and evidence from written decisions. */
class AdjudicationInputsSuite extends munit.FunSuite:

  private val runId = "sc:run:" + "1" * 64

  private def ref(t: SourceType, id: String) = SourceRef(t, id, "s")

  private def prov(t: SourceType, rec: String) =
    Provenance(Vector(ref(t, rec)), runId, None, None, None, SchemaVersions.Work)

  private def author(
      t: SourceType,
      rec: String,
      pos: Int,
      name: String,
      sid: Option[String] = None
  ) =
    AuthorMention(MentionId.of(t, rec, pos), pos, name, name.toLowerCase, None, sid, None)

  private def work(
      t: SourceType,
      rec: String,
      workId: String,
      authors: Vector[AuthorMention],
      venue: Option[String],
      year: Int = 2020
  ) =
    WorkRecord(
      SchemaVersions.Work,
      workId,
      t,
      rec,
      "Graph <i>Embeddings</i>",
      "graph embeddings",
      Some(year),
      venue,
      Some("10.5555/x"),
      None,
      Some("inproceedings"),
      authors,
      Vector.empty,
      None,
      prov(t, rec)
    )

  // Authors deliberately listed out of position order.
  private val w1 = work(
    SourceType.DBLP,
    "conf/t/A20",
    "dblp:conf/t/A20",
    Vector(
      author(SourceType.DBLP, "conf/t/A20", 1, "Ann Lee"),
      author(SourceType.DBLP, "conf/t/A20", 0, "Wei Zhang")
    ),
    Some("sc:venue:known")
  )
  private val w2 = work(
    SourceType.OPENALEX,
    "W9",
    "doi:10.5555/x",
    Vector(
      author(SourceType.OPENALEX, "W9", 0, "W. Zhang", Some("A123")),
      author(SourceType.OPENALEX, "W9", 1, "B. Kim")
    ),
    Some("sc:venue:unknown"),
    2021
  )

  private def mentionsOf(ws: WorkRecord*) =
    ws.flatMap(w => w.authors.map(a => a.mentionId -> (w, a))).toMap

  private val ix = RecordIndex(
    mentionsOf(w1, w2),
    Map.empty,
    Map((w1.source, w1.sourceRecordId) -> w1, (w2.source, w2.sourceRecordId) -> w2),
    Map.empty,
    Map("sc:venue:known" -> "KDD")
  )

  private def decide(ev: PairEvidence): PairDecision =
    Decider.decide(LlmTestSupport.Policy, ev).fold(e => fail(e.mkString), identity)

  private val zhang1 = w1.authors.find(_.position == 0).get.mentionId
  private val zhang2 = w2.authors.head.mentionId

  private val researcherDecision = decide(
    PairEvidence(
      MatchEntityKind.RESEARCHER,
      MatchRefKind.MENTION,
      zhang1,
      MatchRefKind.MENTION,
      zhang2,
      "mf-v2",
      Map("name_jaro_winkler" -> 0.9, "family_name_equal" -> 1.0),
      Vector(ref(SourceType.DBLP, "conf/t/A20"), ref(SourceType.OPENALEX, "W9"))
    )
  )

  test("researcher mention pair: names, ordered coauthors, venue name, years, OpenAlex author ID") {
    val in = AdjudicationInputs.of(researcherDecision, ix, 100).fold(fail(_), identity)
    in match
      case AdjudicationInput.ResearcherPair(l, r) =>
        assertEquals(l.id, zhang1)
        assertEquals(l.rawName, "Wei Zhang")
        assertEquals(l.coauthorRawNames, Vector("Wei Zhang", "Ann Lee"))
        assertEquals(l.venues, Vector("KDD"))
        assertEquals(l.years, Vector(2020))
        assertEquals(l.openAlexAuthorId, None)
        assertEquals(r.openAlexAuthorId, Some("A123"))
        assertEquals(r.venues, Vector.empty, "an unknown venue name is left out, never its ID")
      case other => fail(s"unexpected $other")
  }

  test("the rendered prompt carries records only: no venue ID, score, feature, or decision") {
    val in = AdjudicationInputs.of(researcherDecision, ix, 100).fold(fail(_), identity)
    val req = scholarchain.entityresolution.adjudication.AdjudicationPrompt
      .render(in, AdjudicationPrompt.Budget(64, 2048, 200))
      .fold(fail(_), identity)
    assert(req.user.contains("\"venues\":\"KDD\""), req.user)
    for tok <- Vector("sc:venue", "name_jaro_winkler", "0.9", "UNRESOLVED", "REJECTED", "score")
    do assert(!req.user.contains(tok), s"$tok in ${req.user}")
  }

  test("a mention on a giant team carries no coauthor names") {
    val in = AdjudicationInputs.of(researcherDecision, ix, 1).fold(fail(_), identity)
    in match
      case AdjudicationInput.ResearcherPair(l, r) =>
        assertEquals(l.coauthorRawNames, Vector.empty)
        assertEquals(r.coauthorRawNames, Vector.empty)
      case other => fail(s"unexpected $other")
  }

  test("a missing record is refused, not guessed") {
    val gone = researcherDecision.copy(targetId = MentionId.of(SourceType.DBLP, "conf/t/Z", 0))
    assert(AdjudicationInputs.of(gone, ix, 100).left.exists(_.contains("not found")))
  }

  test("work pair: the WORK target is the provenance record that is not the source record") {
    val d = decide(
      PairEvidence(
        MatchEntityKind.WORK,
        MatchRefKind.SOURCE_RECORD,
        "DBLP:conf/t/A20",
        MatchRefKind.WORK,
        "doi:10.5555/x",
        "mf-v2",
        Map("title_jaro_winkler" -> 0.95),
        Vector(ref(SourceType.DBLP, "conf/t/A20"), ref(SourceType.OPENALEX, "W9"))
      )
    )
    AdjudicationInputs.of(d, ix, 100).fold(fail(_), identity) match
      case AdjudicationInput.WorkPair(l, r) =>
        assertEquals(l.id, "DBLP:conf/t/A20")
        assertEquals(l.dblpKey, Some("conf/t/A20"))
        assertEquals(l.venue, Some("KDD"))
        assertEquals(l.authorRawNames, Vector("Wei Zhang", "Ann Lee"))
        assertEquals(r.id, "doi:10.5555/x")
        assertEquals(r.openAlexId, Some("W9"))
        assertEquals(r.year, Some(2021))
      case other => fail(s"unexpected $other")
  }

  test("evidence of a written decision re-decides to the same decision") {
    val (d, _) = LlmTestSupport.bandRequest()
    val rec = MatchDecisions
      .toRecord(d, "2026-11-16T00:00:00Z", runId)
      .fold(e => fail(e.toString), identity)
    assert(rec.features.contains(Decider.DecisionScoreKey))
    val ev = AdjudicationInputs.evidenceOf(rec)
    assert(!ev.features.contains(Decider.DecisionScoreKey))
    assertEquals(decide(ev), d.copy(sources = SourceRef.canonical(d.sources)))
  }
