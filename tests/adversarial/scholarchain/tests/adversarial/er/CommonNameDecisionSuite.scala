package scholarchain.tests.adversarial.er

import scholarchain.core.model.{MatchOutcome, MatchPath, SourceType}
import scholarchain.entityresolution.features.{
  ExtendedFeatures,
  MatchFeatures,
  ResearcherContext,
  ResearcherFeatureInput
}
import scholarchain.entityresolution.scoring.{Decider, Rules}

/** Work order step 6 item 2: the probabilistic path never auto-accepts a common name that has no
  * corroborating evidence (no shared coauthor, venue, or affiliation, no identifier). Owner of the
  * behavior under test: `entity-resolution-engineer` (`Decider`, `er-v1` weights).
  */
class CommonNameDecisionSuite extends munit.FunSuite:
  import ErAdversarialSupport.*

  private def assertNotAccepted(label: String, f: Map[String, Double], fs: String = "mf-v3") =
    val d = decide(researcherEvidence(f, fs))
    assertEquals(d.path, MatchPath.PROBABILISTIC, s"$label: $d")
    assertNotEquals(d.outcome, MatchOutcome.ACCEPTED, s"$label: score ${d.score} $d")
    assert(d.score.exists(_ < Policy.acceptThreshold), s"$label: score ${d.score}")
    d

  test("identical common names with no other feature: capped below accept, never ACCEPTED") {
    val d = assertNotAccepted("name only, mf-v3", NameOnly)
    assert(d.rulesFired.contains(Rules.NameOnlyEvidenceCap), d.rulesFired.toString)
    assertEquals(d.outcome, MatchOutcome.UNRESOLVED)
    // A name-order swap flag on top of an identical name is still name-only evidence. Its uncapped
    // score is above accept, so the cap is what keeps this pair out of ACCEPTED.
    val swapped = NameOnly + ("name_order_swapped" -> 1.0)
    assert(Decider.score(Policy.definition.researcher, swapped) >= Policy.acceptThreshold)
    val s = assertNotAccepted("name only plus swap", swapped)
    assert(s.rulesFired.contains(Rules.NameOnlyEvidenceCap), s.rulesFired.toString)
    assertNotAccepted("name only plus reliability", NameOnly + ("source_reliability" -> 0.95))
  }

  test("identical common names, mf-v2 as hadoop writes it, no corroboration: never ACCEPTED") {
    val v2 = Map(
      "name_jaro_winkler" -> 1.0,
      "name_token_jaccard" -> 1.0,
      "family_name_equal" -> 1.0,
      "given_names_compatible" -> 1.0
    )
    assertNotAccepted("name only, mf-v2", v2, "mf-v2")
    // Known but disjoint coauthors, venues, and affiliations: measured zero corroboration.
    assertNotAccepted(
      "disjoint context, mf-v2",
      v2 ++ Map(
        "shared_coauthor_count" -> 0.0,
        "coauthor_jaccard" -> 0.0,
        "venue_jaccard" -> 0.0,
        "affiliation_jaccard" -> 0.0,
        "year_gap" -> 0.0
      ),
      "mf-v2"
    )
  }

  test("identical common names with known but disjoint context (mf-v3): never ACCEPTED") {
    assertNotAccepted(
      "disjoint context, mf-v3",
      NameOnly ++ Map(
        "shared_coauthor_count" -> 0.0,
        "coauthor_jaccard" -> 0.0,
        "venue_jaccard" -> 0.0,
        "venue_compatible" -> 0.0,
        "affiliation_jaccard" -> 0.0,
        "affiliation_best_jaccard" -> 0.0,
        "affiliation_compatible" -> 0.0,
        "year_gap" -> 0.0,
        "author_position_class_equal" -> 1.0,
        "source_reliability" -> 0.95
      )
    )
  }

  /** A DBLP mention of "Wei Wang" with its own context. */
  private def mention(
      id: String,
      name: String,
      coauthors: Seq[String],
      venue: String,
      affiliation: Seq[String],
      year: Int,
      position: Int
  ) = ResearcherContext(
    ResearcherFeatureInput(
      id,
      name,
      None,
      None,
      None,
      affiliation,
      coauthors,
      Seq(venue),
      Seq(year)
    ),
    SourceType.DBLP,
    authorPosition = Some(position),
    authorCount = Some(coauthors.size + 1)
  )

  test("raw records: two unrelated 'Wei Wang' mentions in the same year are never ACCEPTED") {
    val spellings = Vector("Wei Wang", "WANG Wei", "Wang, Wei", "Wéi Wáng")
    for a <- spellings; b <- spellings do
      val left =
        mention(
          MentionA,
          a,
          Seq("Jian Pei", "Lei Chen"),
          "ICDE",
          Seq("Tsinghua University"),
          2020,
          0
        )
      val right = mention(
        MentionB,
        b,
        Seq("Maria Garcia", "John Smith"),
        "CHI",
        Seq("University of Toronto"),
        2020,
        0
      )
      val v3 = ExtendedFeatures.researcher(left, right)
      assertNotAccepted(s"mf-v3 '$a' vs '$b' (${v3.toVector.sorted})", v3)
      val v2 = MatchFeatures.researcher(left.input, right.input).toFeatureMap
      assertNotAccepted(s"mf-v2 '$a' vs '$b' (${v2.toVector.sorted})", v2, "mf-v2")
  }

  test("raw records: unrelated 'Wei Wang' mentions with no coauthors, venue, or affiliation") {
    // Single-author works and missing context: only the name and the year are known.
    val left = mention(MentionA, "Wei Wang", Nil, "", Nil, 2020, 0)
    val right = mention(MentionB, "Wei Wang", Nil, "", Nil, 2020, 0)
    val v3 = ExtendedFeatures.researcher(left, right)
    assertNotAccepted(s"mf-v3 year only (${v3.toVector.sorted})", v3)
    val v2 = MatchFeatures.researcher(left.input, right.input).toFeatureMap
    assertNotAccepted(s"mf-v2 year only (${v2.toVector.sorted})", v2, "mf-v2")
  }

  test("raw records: the same with the name written family-first on one side") {
    // "WANG Wei" and "Wang, Wei" are the same common name as "Wei Wang"; a spelling difference is
    // no evidence that two single-author records of one year are one person.
    for b <- Vector("WANG Wei", "Wang, Wei", "Wang Wei") do
      val left = mention(MentionA, "Wei Wang", Nil, "", Nil, 2020, 0)
      val right = mention(MentionB, b, Nil, "", Nil, 2020, 0)
      val v3 = ExtendedFeatures.researcher(left, right)
      assertNotAccepted(s"mf-v3 'Wei Wang' vs '$b' (${v3.toVector.sorted})", v3)
      val v2 = MatchFeatures.researcher(left.input, right.input).toFeatureMap
      assertNotAccepted(s"mf-v2 'Wei Wang' vs '$b' (${v2.toVector.sorted})", v2, "mf-v2")
  }

  test("an identical name plus the same year only is not corroboration: never ACCEPTED") {
    // year_gap 0 says only that both published in one year; for a common name that is no
    // evidence of identity. Position class equality is equally uninformative.
    assertNotAccepted("name plus year, mf-v3", NameOnly + ("year_gap" -> 0.0))
  }

  // Regression case for D1 (Phase 5 Session B step 6, repaired in step 6a, scoring rules
  // er-rules-2). Before the repair, year proximity counted as corroboration, so an identical name
  // plus only "same publication year" escaped the name-only cap: with
  // `author_position_class_equal` = 1 (+0.1) and no `source_reliability` (r = 1) the uncapped score
  // is 0.9340 >= accept 0.93, which gave PROBABILISTIC ACCEPTED for two "Wei Wang" records that
  // share no coauthor, venue, affiliation, or identifier. Year proximity and author position are
  // compatibility features, never corroboration, so the cap must hold.
  test("an identical name plus the same year and author position is never ACCEPTED") {
    assertNotAccepted(
      "name plus year and position, mf-v3",
      NameOnly ++ Map("year_gap" -> 0.0, "author_position_class_equal" -> 1.0)
    )
  }

  test("control: a common name with three shared coauthors and a shared venue is ACCEPTED") {
    val d = decide(
      researcherEvidence(
        NameOnly ++ Map(
          "shared_coauthor_count" -> 3.0,
          "coauthor_jaccard" -> 0.6,
          "venue_jaccard" -> 0.5,
          "year_gap" -> 1.0
        )
      )
    )
    assertEquals(d.outcome, MatchOutcome.ACCEPTED, d.toString)
    assertEquals(d.path, MatchPath.PROBABILISTIC)
  }
