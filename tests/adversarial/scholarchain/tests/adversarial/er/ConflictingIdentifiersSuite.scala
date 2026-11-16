package scholarchain.tests.adversarial.er

import scholarchain.core.model.{MatchEntityKind, MatchOutcome, MatchPath, SourceType}
import scholarchain.entityresolution.adjudication.AdjudicationRequest
import scholarchain.entityresolution.features.{
  ExtendedFeatures,
  ResearcherContext,
  WorkContext,
  WorkFeatureInput
}
import scholarchain.entityresolution.ids.{ExactIdRules, IdScheme, IdentifierSet}
import scholarchain.entityresolution.scoring.{MatchDecisions, Rules}

/** Work order step 6 item 1: pairs with conflicting authoritative identifiers (DOI, arXiv, ORCID)
  * give CONFLICT, whatever every other piece of evidence says, and are never sent to the LLM. Owner
  * of the behavior under test: `entity-resolution-engineer` (`Decider`, `ExactIdRules`).
  */
class ConflictingIdentifiersSuite extends munit.FunSuite:
  import ErAdversarialSupport.*

  /** Every non-identifier work feature at its most identity-like value. */
  private val perfectWork: Map[String, Double] = Map(
    "title_jaro_winkler" -> 1.0,
    "title_token_jaccard" -> 1.0,
    "title_exact" -> 1.0,
    "year_difference" -> 0.0,
    "shared_venue" -> 1.0,
    "venue_token_jaccard" -> 1.0,
    "venue_compatible" -> 1.0,
    "author_jaccard" -> 1.0,
    "author_count_difference" -> 0.0,
    "author_order_concordance" -> 1.0,
    "first_author_equal" -> 1.0,
    "source_reliability" -> 0.95
  )

  /** Every non-identifier researcher feature at its most identity-like value. */
  private val perfectResearcher: Map[String, Double] = NameOnly ++ Map(
    "name_order_swapped" -> 0.0,
    "shared_coauthor_count" -> 25.0,
    "coauthor_jaccard" -> 1.0,
    "venue_jaccard" -> 1.0,
    "venue_compatible" -> 1.0,
    "year_gap" -> 0.0,
    "affiliation_jaccard" -> 1.0,
    "affiliation_compatible" -> 1.0,
    "author_position_class_equal" -> 1.0,
    "source_reliability" -> 0.95
  )

  private def flags(kind: MatchEntityKind, set: (String, Double)*): Map[String, Double] =
    IdScheme
      .forKind(kind)
      .flatMap(s =>
        Vector(s.agreeFeature -> 0.0, s.conflictFeature -> 0.0, s.invalidFeature -> 0.0)
      )
      .toMap ++ set

  private def assertConflict(d: scholarchain.entityresolution.scoring.PairDecision): Unit =
    assertEquals(d.outcome, MatchOutcome.CONFLICT, d.toString)
    assertEquals(d.path, MatchPath.EXACT_ID, d.toString)
    assertEquals(d.confidence, 1.0)
    assert(!d.llmEligible, d.toString)
    assert(d.rulesFired.contains(Rules.AuthoritativeIdConflict), d.rulesFired.toString)
    val rec = MatchDecisions.toRecord(d, DecidedAt, RunId)
    assert(rec.isRight, rec.toString)
    assertEquals(rec.toOption.get.decision, MatchOutcome.CONFLICT)
    assertEquals(rec.toOption.get.matchPath, MatchPath.EXACT_ID)

  test("a DOI conflict on otherwise identical works is CONFLICT, never ACCEPTED") {
    val d =
      decide(workEvidence(perfectWork ++ flags(MatchEntityKind.WORK, "id_doi_conflict" -> 1.0)))
    assertConflict(d)
    assert(d.reasonCodes.contains("ID_CONFLICT:DOI"), d.reasonCodes.toString)
  }

  test("an arXiv conflict on otherwise identical works is CONFLICT, never ACCEPTED") {
    val d =
      decide(workEvidence(perfectWork ++ flags(MatchEntityKind.WORK, "id_arxiv_conflict" -> 1.0)))
    assertConflict(d)
    assert(d.reasonCodes.contains("ID_CONFLICT:ARXIV"), d.reasonCodes.toString)
  }

  test("an ORCID conflict on otherwise identical researchers is CONFLICT, never ACCEPTED") {
    val d = decide(
      researcherEvidence(
        perfectResearcher ++ flags(MatchEntityKind.RESEARCHER, "id_orcid_conflict" -> 1.0)
      )
    )
    assertConflict(d)
    assert(d.reasonCodes.contains("ID_CONFLICT:ORCID"), d.reasonCodes.toString)
  }

  test("an authoritative conflict wins over an agreeing authoritative or aggregator identifier") {
    val both = decide(
      workEvidence(
        perfectWork ++ flags(
          MatchEntityKind.WORK,
          "id_doi_agree" -> 1.0,
          "id_arxiv_conflict" -> 1.0,
          "id_openalex_agree" -> 1.0,
          "id_dblp_agree" -> 1.0
        )
      )
    )
    assertConflict(both)
    val researcher = decide(
      researcherEvidence(
        perfectResearcher ++ flags(
          MatchEntityKind.RESEARCHER,
          "id_orcid_conflict" -> 1.0,
          "id_openalex_agree" -> 1.0,
          "id_dblp_agree" -> 1.0
        )
      )
    )
    assertConflict(researcher)
  }

  test("an authoritative conflict is CONFLICT under the mf-v2 feature set hadoop writes too") {
    val d = decide(
      workEvidence(
        Map(
          "title_jaro_winkler" -> 1.0,
          "title_token_jaccard" -> 1.0,
          "title_exact" -> 1.0,
          "year_difference" -> 0.0,
          "shared_venue" -> 1.0,
          "author_jaccard" -> 1.0,
          "author_count_difference" -> 0.0,
          "id_doi_conflict" -> 1.0,
          "id_doi_agree" -> 0.0,
          "id_doi_invalid" -> 0.0
        ),
        fs = "mf-v2"
      )
    )
    assertConflict(d)
  }

  test("a conflict pair is refused by the LLM request builder") {
    val d = decide(
      researcherEvidence(NameOnly ++ flags(MatchEntityKind.RESEARCHER, "id_orcid_conflict" -> 1.0))
    )
    assertConflict(d)
    val input = scholarchain.entityresolution.adjudication.AdjudicationInput.ResearcherPair(
      researcherInput(MentionA, Seq("A B")),
      researcherInput(MentionB, Seq("C D"))
    )
    assert(AdjudicationRequest.build(d, input, Llm).isLeft)
  }

  // ---- from raw identifiers through feature computation (independent of the flag spelling) ----

  private def work(id: String, doi: Option[String], arxiv: Option[String] = None) =
    WorkContext(
      WorkFeatureInput(
        id,
        "Scalable Graph Embeddings for Temporal Coauthorship",
        Some(2021),
        Some("ICDE"),
        doi,
        arxiv,
        None,
        None,
        Seq("Ada Lovelace", "Alan Turing")
      ),
      SourceType.CROSSREF
    )

  private def workDecision(a: WorkContext, b: WorkContext) =
    decide(workEvidence(ExtendedFeatures.work(a, b)))

  test("raw records: two different DOIs on identical metadata give CONFLICT") {
    val d = workDecision(
      work("CROSSREF:10.5555/adv.1", Some("10.5555/adv.1")),
      work("doi:10.5555/adv.1", Some("10.5555/adv.2"))
    )
    assertConflict(d)
  }

  test("raw records: two different arXiv IDs on identical metadata give CONFLICT") {
    val d = workDecision(
      work("CROSSREF:10.5555/adv.1", None, Some("2101.00001")),
      work("doi:10.5555/adv.1", None, Some("2101.00002"))
    )
    assertConflict(d)
  }

  test("raw records: an arXiv DOI naming a different arXiv ID gives CONFLICT") {
    val d = workDecision(
      work("CROSSREF:10.5555/adv.1", Some("10.48550/arXiv.2101.00001")),
      work("doi:10.5555/adv.1", None, Some("2101.00002"))
    )
    assertConflict(d)
  }

  test("raw records: two different ORCIDs on identical researchers give CONFLICT") {
    def r(id: String, orcid: String) = ResearcherContext(
      researcherInput(id, Seq("Jian Pei", "Xuemin Lin")).copy(orcid = Some(orcid)),
      SourceType.ORCID
    )
    val f = ExtendedFeatures.researcher(
      r(MentionA, "0000-0002-1825-0097"),
      r(MentionB, "0000-0001-5109-3700")
    )
    assertEquals(f.get("id_orcid_conflict"), Some(1.0), f.toString)
    assertConflict(decide(researcherEvidence(f)))
  }

  test("spelling variants of one DOI are not a conflict (control)") {
    val f = ExactIdRules.flags(
      MatchEntityKind.WORK,
      IdentifierSet.of(IdScheme.DOI -> Some("https://doi.org/10.5555/ADV.1")),
      IdentifierSet.of(IdScheme.DOI -> Some("doi:10.5555/adv.1"))
    )
    assertEquals((f("id_doi_agree"), f("id_doi_conflict")), (1.0, 0.0))
    val d = workDecision(
      work("CROSSREF:10.5555/adv.1", Some("https://doi.org/10.5555/ADV.1")),
      work("doi:10.5555/adv.1", Some("doi:10.5555/adv.1"))
    )
    assertEquals(d.outcome, MatchOutcome.ACCEPTED, d.toString)
    assertEquals(d.path, MatchPath.EXACT_ID)
  }
