package scholarchain.entityresolution.scoring

import scholarchain.core.config.{BlockingConfig, ConfigLoader, EntityResolutionConfig}
import scholarchain.core.model.{
  MatchCandidate,
  MatchEntityKind,
  MatchDecision,
  MatchOutcome,
  MatchPath,
  MatchRefKind,
  Provenance,
  SourceRef,
  SourceType
}
import scholarchain.core.validation.Validators
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.entityresolution.ErTestSupport.*
import scholarchain.entityresolution.features.*

class ScoringPolicySuite extends munit.FunSuite:

  private val R = MatchEntityKind.RESEARCHER
  private val W = MatchEntityKind.WORK

  private def ev(kind: MatchEntityKind, f: Map[String, Double], fsv: String = "mf-v3") =
    if kind == W then PairEvidence(W, SrcRecord, WorkSource, WorkKind, WorkTarget, fsv, f, Sources)
    else PairEvidence(R, Mention, MentionA, Mention, MentionB, fsv, f, Sources)

  private val SrcRecord = MatchRefKind.SOURCE_RECORD
  private val WorkKind = MatchRefKind.WORK
  private val Mention = MatchRefKind.MENTION

  private def decide(kind: MatchEntityKind, f: Map[String, Double], p: ScoringPolicy = Policy) =
    Decider.decide(p, ev(kind, f)).fold(e => fail(e.mkString("; ")), identity)

  private val strongName = Map(
    "name_jaro_winkler" -> 1.0,
    "name_token_jaccard" -> 1.0,
    "family_name_equal" -> 1.0,
    "given_names_compatible" -> 1.0
  )
  private val strongTitle =
    Map("title_jaro_winkler" -> 1.0, "title_token_jaccard" -> 1.0, "title_exact" -> 1.0)

  test("policy construction: registered version and threshold invariant") {
    assert(ScoringPolicy.of("er-v1", 0.93, 0.35, 0.65, 0.93).isRight)
    assert(
      ScoringPolicy.of("er-v9", 0.93, 0.35, 0.65, 0.93).left.exists(_.exists(_.contains("er-v9")))
    )
    val bad = Vector(
      (0.5, 0.6, 0.55, 0.55),
      (0.9, 0.3, 0.2, 0.8),
      (0.9, 0.3, 0.4, 0.95),
      (0.9, 0.3, 0.6, 0.5),
      (0.5, 0.5, 0.5, 0.5),
      (1.1, 0.3, 0.4, 0.5),
      (0.9, -0.1, 0.4, 0.5),
      (Double.NaN, 0.3, 0.4, 0.5)
    )
    for (a, r, lo, hi) <- bad do
      assert(ScoringPolicy.of("er-v1", a, r, lo, hi).isLeft, (a, r, lo, hi).toString)
  }

  test(
    "policy from the file-only configuration, and config/scholarchain.conf names a registered version"
  ) {
    val cfg = EntityResolutionConfig(
      "er-v1",
      0.9,
      0.3,
      0.6,
      0.8,
      BlockingConfig(1, 1, Vector.empty, Vector.empty, 1, 1),
      Llm
    )
    val p = ScoringPolicy.fromConfig(cfg).toOption.get
    assertEquals(
      (p.acceptThreshold, p.rejectThreshold, p.llmBandMin, p.llmBandMax),
      (0.9, 0.3, 0.6, 0.8)
    )
    val env = Map(
      "SCHOLARCHAIN_ENVIRONMENT" -> "test-env",
      "AWS_REGION" -> "test-region",
      "SCHOLARCHAIN_RAW_BUCKET" -> "r",
      "SCHOLARCHAIN_CURATED_BUCKET" -> "c",
      "SCHOLARCHAIN_GRAPH_BUCKET" -> "g",
      "SCHOLARCHAIN_RAG_BUCKET" -> "a",
      "SCHOLARCHAIN_NEPTUNE_ENDPOINT" -> "n",
      "SCHOLARCHAIN_DYNAMODB_METRICS_TABLE" -> "m",
      "SCHOLARCHAIN_DYNAMODB_EVIDENCE_TABLE" -> "e",
      "SCHOLARCHAIN_VECTOR_BUCKET" -> "v",
      "SCHOLARCHAIN_EMBEDDING_MODEL_ID" -> "x",
      "SCHOLARCHAIN_SYNTHESIS_MODEL_ID" -> "y",
      "SCHOLARCHAIN_VERIFICATION_MODEL_ID" -> "z"
    )
    val loaded =
      ConfigLoader.load(env, repoRoot).fold(e => fail(e.map(_.message).mkString("; ")), identity)
    val fromFile = ScoringPolicy.fromConfig(loaded.entityResolution)
    assert(fromFile.isRight, fromFile.toString)
    assertEquals(fromFile.toOption.get.policyVersion, loaded.entityResolution.policyVersion)
  }

  test("every weight feature name is a feature mf-v3 can produce") {
    val known = Set(
      // mf-v2 researcher and work scalars
      "name_jaro_winkler",
      "name_token_jaccard",
      "family_name_equal",
      "given_names_compatible",
      "dblp_suffix_conflict",
      "year_gap",
      "venue_jaccard",
      "coauthor_jaccard",
      "shared_coauthor_count",
      "affiliation_jaccard",
      "title_jaro_winkler",
      "title_token_jaccard",
      "title_exact",
      "year_difference",
      "shared_venue",
      "author_jaccard",
      "author_count_difference",
      // mf-v3 additions
      "initials_equal",
      "initials_prefix_compatible",
      "name_order_swapped",
      "author_position_class_equal",
      "affiliation_best_jaccard",
      "affiliation_compatible",
      "venue_compatible",
      "first_author_equal",
      "author_order_concordance",
      "venue_token_jaccard",
      "id_repository_agree",
      "id_repository_conflict"
    )
    for d <- PolicyDefinitions.all.values; ws <- Vector(d.researcher, d.work) do
      assertEquals(ws.featureNames -- known, Set.empty[String])
  }

  test("an authoritative identifier conflict is CONFLICT, whatever the other evidence") {
    val w = decide(
      W,
      strongTitle ++ Map(
        "id_doi_conflict" -> 1.0,
        "id_openalex_agree" -> 1.0,
        "author_jaccard" -> 1.0
      )
    )
    assertEquals(
      (w.outcome, w.path, w.confidence),
      (MatchOutcome.CONFLICT, MatchPath.EXACT_ID, 1.0)
    )
    assertEquals(w.rulesFired, Vector(Rules.AuthoritativeIdConflict))
    assert(w.reasonCodes.contains("ID_CONFLICT:DOI"))
    val r = decide(R, strongName + ("id_orcid_conflict" -> 1.0) + ("shared_coauthor_count" -> 3.0))
    assertEquals(r.outcome, MatchOutcome.CONFLICT)
    assert(!r.llmEligible)
  }

  test(
    "exact identifier agreement accepts; any other disagreement or a contradiction is CONFLICT"
  ) {
    val ok = decide(R, strongName + ("id_orcid_agree" -> 1.0))
    assertEquals(
      (ok.outcome, ok.path, ok.confidence),
      (MatchOutcome.ACCEPTED, MatchPath.EXACT_ID, 1.0)
    )
    assertEquals(ok.reasonCodes, Vector("ID_AGREE:ORCID"))
    val agg = decide(R, strongName + ("id_openalex_agree" -> 1.0))
    assertEquals((agg.outcome, agg.path), (MatchOutcome.ACCEPTED, MatchPath.EXACT_ID))
    val mixed = decide(R, strongName + ("id_orcid_agree" -> 1.0) + ("id_openalex_conflict" -> 1.0))
    assertEquals(mixed.outcome, MatchOutcome.CONFLICT)
    assert(mixed.rulesFired.contains(Rules.AggregatorIdConflict))
    val names =
      Map("id_orcid_agree" -> 1.0, "family_name_equal" -> 0.0, "given_names_compatible" -> 0.0)
    assertEquals(decide(R, names).outcome, MatchOutcome.CONFLICT)
    assert(decide(R, names).reasonCodes.contains(ReasonCodes.NameContradictsId))
    assertEquals(decide(R, names + ("name_order_swapped" -> 1.0)).outcome, MatchOutcome.ACCEPTED)
    val homonym =
      decide(R, strongName + ("id_orcid_agree" -> 1.0) + ("dblp_suffix_conflict" -> 1.0))
    assertEquals(homonym.outcome, MatchOutcome.CONFLICT)
    val title = decide(W, Map("id_doi_agree" -> 1.0, "title_token_jaccard" -> 0.1))
    assertEquals(title.outcome, MatchOutcome.CONFLICT)
    assert(title.reasonCodes.contains(ReasonCodes.TitleContradictsId))
    assertEquals(
      decide(W, Map("id_doi_agree" -> 1.0, "title_token_jaccard" -> 0.5)).outcome,
      MatchOutcome.ACCEPTED
    )
  }

  test("a repository URL agreement is evidence, not an exact rule") {
    val d = decide(
      W,
      Map("id_repository_agree" -> 1.0, "title_jaro_winkler" -> 0.5, "year_difference" -> 5.0)
    )
    assertEquals(d.path, MatchPath.PROBABILISTIC)
  }

  test("different DBLP homonym numbers: deterministic REJECTED") {
    val d =
      decide(R, strongName + ("dblp_suffix_conflict" -> 1.0) + ("shared_coauthor_count" -> 3.0))
    assertEquals(
      (d.outcome, d.path),
      (MatchOutcome.REJECTED, MatchPath.DETERMINISTIC_BIBLIOGRAPHIC)
    )
    assertEquals(d.confidence, PolicyDefinitions.ErV1.homonymRejectConfidence)
  }

  test("deterministic bibliographic accept, and its limits") {
    val base = strongTitle ++ Map("year_difference" -> 1.0, "author_jaccard" -> 0.5)
    val d = decide(W, base)
    assertEquals(
      (d.outcome, d.path, d.confidence),
      (MatchOutcome.ACCEPTED, MatchPath.DETERMINISTIC_BIBLIOGRAPHIC, 0.98)
    )
    assertEquals(decide(W, base + ("year_difference" -> 2.0)).path, MatchPath.PROBABILISTIC)
    assertEquals(decide(W, base + ("author_jaccard" -> 0.49)).path, MatchPath.PROBABILISTIC)
    assertEquals(decide(W, base - "author_jaccard").path, MatchPath.PROBABILISTIC)
    val dblp = decide(W, base + ("id_dblp_conflict" -> 1.0))
    assertNotEquals(
      dblp.outcome,
      MatchOutcome.ACCEPTED,
      "an aggregator disagreement is never merged"
    )
  }

  test("name-only and title-only evidence is capped below the accept threshold") {
    val nameOnly = strongName ++ Map("initials_equal" -> 1.0, "dblp_suffix_conflict" -> 0.0)
    val ws = PolicyDefinitions.ErV1.researcher
    assert(Decider.score(ws, nameOnly) > 0.93, "the uncapped score would accept")
    val d = decide(R, nameOnly)
    assertEquals(d.outcome, MatchOutcome.UNRESOLVED)
    assertEquals(d.score, Some(Math.nextDown(0.93)))
    assert(d.rulesFired.contains(Rules.NameOnlyEvidenceCap))
    assert(d.reasonCodes.contains(ReasonCodes.NameOnlyEvidence))
    assert(d.llmEligible)
    assertEquals(
      decide(R, nameOnly + ("shared_coauthor_count" -> 2.0)).outcome,
      MatchOutcome.ACCEPTED
    )
    assert(Decider.score(PolicyDefinitions.ErV1.work, strongTitle) > 0.93)
    val t = decide(W, strongTitle)
    assertEquals(t.outcome, MatchOutcome.UNRESOLVED)
    assert(t.reasonCodes.contains(ReasonCodes.TitleOnlyEvidence))
  }

  // er-rules-2 (repair 05, ruling 1): year proximity is compatibility, never corroboration, and
  // only a real corroborator lifts the name-only or title-only cap.
  private val commonName = strongName ++ Map(
    "initials_equal" -> 1.0,
    "initials_prefix_compatible" -> 1.0,
    "dblp_suffix_conflict" -> 0.0
  )

  private def assertCapped(kind: MatchEntityKind, f: Map[String, Double], label: String) =
    val ws = PolicyDefinitions.ErV1.weights(kind).get
    assert(Decider.score(ws, f) >= 0.93, s"$label: the uncapped score must accept to test the cap")
    val d = decide(kind, f)
    assertEquals(d.outcome, MatchOutcome.UNRESOLVED, s"$label: $d")
    assertEquals(d.score, Some(Math.nextDown(0.93)), label)
    val rule =
      if kind == R then Rules.NameOnlyEvidenceCap else Rules.TitleOnlyEvidenceCap
    assert(d.rulesFired.contains(rule), s"$label: ${d.rulesFired}")
    d

  private def assertLifted(kind: MatchEntityKind, f: Map[String, Double], label: String) =
    val d = decide(kind, f)
    assertEquals(d.outcome, MatchOutcome.ACCEPTED, s"$label: $d")
    assert(!d.rulesFired.contains(Rules.NameOnlyEvidenceCap), label)
    assert(!d.rulesFired.contains(Rules.TitleOnlyEvidenceCap), label)
    d

  test("D1: an identical name plus the same year and author position is capped, not ACCEPTED") {
    assertCapped(
      R,
      commonName ++ Map("year_gap" -> 0.0, "author_position_class_equal" -> 1.0),
      "name + year_gap 0 + position"
    )
    assertCapped(R, commonName + ("year_gap" -> 0.0), "name + year_gap 0")
    assertCapped(
      R,
      commonName ++ Map("year_gap" -> 0.0, "source_reliability" -> 0.95),
      "name + year + reliability"
    )
  }

  test("year proximity still lowers a score: it is a compatibility feature") {
    val ws = PolicyDefinitions.ErV1.researcher
    val base = midFeatures
    assert(Decider.score(ws, base + ("year_gap" -> 20.0)) < Decider.score(ws, base))
    val wws = PolicyDefinitions.ErV1.work
    assert(
      Decider.score(wws, strongTitle + ("year_difference" -> 6.0)) < Decider.score(wws, strongTitle)
    )
  }

  test("known but disjoint context is no corroborator: the cap still applies") {
    assertCapped(
      R,
      commonName ++ Map(
        "shared_coauthor_count" -> 0.0,
        "coauthor_jaccard" -> 0.0,
        "venue_jaccard" -> 0.0,
        "venue_compatible" -> 0.0,
        "affiliation_jaccard" -> 0.0,
        "affiliation_best_jaccard" -> 0.0,
        "affiliation_compatible" -> 0.0,
        "year_gap" -> 0.0
      ),
      "disjoint researcher context"
    )
    assertCapped(
      W,
      strongTitle ++ Map(
        "year_difference" -> 0.0,
        "author_count_difference" -> 0.0,
        "shared_venue" -> 0.0,
        "venue_token_jaccard" -> 0.0,
        "id_repository_agree" -> 0.0
      ),
      "disjoint work context"
    )
    // Disjoint authors pull the score down by their weights; they still corroborate nothing.
    val none = scholarchain.entityresolution.ids.ExactIdRules.verdict(W, Map.empty)
    val disjoint =
      Map("author_jaccard" -> 0.0, "first_author_equal" -> 0.0, "venue_compatible" -> 0.0)
    assertEquals(Corroboration.of(W, strongTitle ++ disjoint, none), Vector.empty)
  }

  test("a shared venue alone, or a shared affiliation alone, does not lift the cap") {
    assertCapped(R, commonName ++ Map("venue_jaccard" -> 1.0), "venue only")
    assertCapped(R, commonName ++ Map("venue_compatible" -> 1.0), "venue flag only")
    assertCapped(R, commonName ++ Map("affiliation_jaccard" -> 1.0), "affiliation only")
    assertCapped(
      R,
      commonName ++ Map("affiliation_compatible" -> 1.0, "venue_jaccard" -> 0.0),
      "affiliation plus disjoint venue"
    )
  }

  test("real researcher corroborators lift the cap") {
    assertLifted(R, commonName + ("shared_coauthor_count" -> 1.0), "one shared coauthor")
    assertLifted(R, commonName + ("coauthor_jaccard" -> 0.5), "coauthor overlap")
    assertLifted(
      R,
      commonName ++ Map("venue_jaccard" -> 0.5, "affiliation_jaccard" -> 0.5),
      "venue and affiliation"
    )
    assertLifted(
      R,
      commonName ++ Map("venue_compatible" -> 1.0, "affiliation_compatible" -> 1.0),
      "venue and affiliation flags"
    )
    // A researcher identifier agreement is decided earlier, on the EXACT_ID path, so the matching
    // identifier corroborator is checked on the rule itself.
    val agreeing = scholarchain.entityresolution.ids.ExactIdVerdict(
      Vector(scholarchain.entityresolution.ids.IdScheme.ORCID),
      Vector.empty,
      Vector.empty,
      Vector.empty,
      Vector.empty
    )
    assertEquals(
      Corroboration.of(R, commonName, agreeing),
      Vector(Corroboration.MatchingIdentifier)
    )
  }

  test("works: year and author-count difference never corroborate; authors, venue, ids do") {
    assertCapped(W, strongTitle + ("year_difference" -> 0.0), "title + same year")
    assertCapped(W, strongTitle + ("author_count_difference" -> 0.0), "title + author count")
    assertLifted(W, strongTitle + ("first_author_equal" -> 1.0), "title + first author")
    assertLifted(W, strongTitle + ("shared_venue" -> 1.0), "title + shared venue")
    assertLifted(W, strongTitle + ("venue_token_jaccard" -> 0.5), "title + venue overlap")
    assertLifted(W, strongTitle + ("id_repository_agree" -> 1.0), "title + repository URL")
    // author_jaccard >= 0.5 with title_exact would be the deterministic rule; stay below it.
    val d = decide(W, strongTitle ++ Map("author_jaccard" -> 0.3, "year_difference" -> 3.0))
    assertEquals(d.path, MatchPath.PROBABILISTIC)
    assert(!d.rulesFired.contains(Rules.TitleOnlyEvidenceCap), d.rulesFired.toString)
  }

  test("corroborators are reported in a fixed order and are empty for name-only evidence") {
    val none = scholarchain.entityresolution.ids.ExactIdRules.verdict(R, Map.empty)
    assertEquals(Corroboration.of(R, commonName + ("year_gap" -> 0.0), none), Vector.empty)
    assertEquals(
      Corroboration.of(
        R,
        Map("shared_coauthor_count" -> 2.0, "venue_jaccard" -> 0.2, "affiliation_jaccard" -> 0.2),
        none
      ),
      Vector(Corroboration.SharedCoauthor, Corroboration.SharedVenueAndAffiliation)
    )
  }

  test("an aggregator disagreement: CONFLICT when the score would accept, never LLM-eligible") {
    val strong = strongName ++ Map("shared_coauthor_count" -> 3.0, "id_openalex_conflict" -> 1.0)
    val d = decide(R, strong)
    assertEquals((d.outcome, d.path), (MatchOutcome.CONFLICT, MatchPath.PROBABILISTIC))
    assert(d.reasonCodes.contains(ReasonCodes.IdDisagreementWithStrongEvidence))
    val f =
      Map("name_jaro_winkler" -> 0.95, "coauthor_jaccard" -> 0.1, "id_openalex_conflict" -> 1.0)
    val s = Decider.score(PolicyDefinitions.ErV1.researcher, f)
    val mid = decide(R, f, policy(0.99, 0.01, 0.02, 0.98))
    assertEquals(mid.outcome, MatchOutcome.UNRESOLVED, s.toString)
    assert(!mid.llmEligible)
    assert(mid.reasonCodes.contains(ReasonCodes.IdDisagreementBlocksMerge))
  }

  // coauthor_jaccard 0.1 is a real (corroborating) overlap that adds nothing to the score (it is
  // the term's center), so the threshold tests below are not affected by the name-only cap.
  private val midFeatures =
    Map("name_jaro_winkler" -> 0.95, "family_name_equal" -> 1.0, "coauthor_jaccard" -> 0.1)

  test("score to outcome at each threshold boundary") {
    val s = Decider.score(PolicyDefinitions.ErV1.researcher, midFeatures)
    assert(s > 0.05 && s < 0.95, s.toString)
    assertEquals(
      decide(R, midFeatures, policy(s, 0.01, 0.02, s)).outcome,
      MatchOutcome.ACCEPTED,
      "score == accept"
    )
    val atReject = decide(R, midFeatures, policy(0.99, s, s, 0.98))
    assertEquals(atReject.outcome, MatchOutcome.UNRESOLVED, "score == reject is not rejected")
    assert(atReject.llmEligible, "score == llmBandMin is in the band")
    assertEquals(
      decide(R, midFeatures, policy(0.99, Math.nextUp(s), 0.98, 0.98)).outcome,
      MatchOutcome.REJECTED
    )
    assert(decide(R, midFeatures, policy(0.99, 0.01, 0.02, s)).llmEligible, "score == llmBandMax")
    val above = decide(R, midFeatures, policy(0.99, 0.01, 0.02, Math.nextDown(s)))
    assert(!above.llmEligible)
    assert(above.reasonCodes.contains(ReasonCodes.ScoreOutsideLlmBand))
    val below = decide(R, midFeatures, policy(0.99, 0.01, Math.nextUp(s), 0.98))
    assert(!below.llmEligible)
  }

  test("confidence is the confidence in the recorded outcome") {
    val s = Decider.score(PolicyDefinitions.ErV1.researcher, midFeatures)
    assertEqualsDouble(decide(R, midFeatures, policy(s, 0.01, 0.02, s)).confidence, s, 0.0)
    assertEqualsDouble(
      decide(R, midFeatures, policy(0.99, Math.nextUp(s), 0.98, 0.98)).confidence,
      1.0 - s,
      0.0
    )
    val u = decide(R, midFeatures, policy(0.99, 0.01, 0.02, 0.98))
    assertEqualsDouble(u.confidence, 1.0 - math.abs(2.0 * s - 1.0), 0.0)
    assertEquals(u.score, Some(s))
  }

  test("absent is unknown, not zero; reliability shrinks evidence toward the prior") {
    val ws = PolicyDefinitions.ErV1.researcher
    val base = Map("name_jaro_winkler" -> 0.95)
    assert(Decider.score(ws, base + ("coauthor_jaccard" -> 0.0)) < Decider.score(ws, base))
    val strong = strongName + ("shared_coauthor_count" -> 3.0)
    val prior = 1.0 / (1.0 + math.exp(-ws.bias))
    val full = Decider.score(ws, strong + ("source_reliability" -> 1.0))
    val half = Decider.score(ws, strong + ("source_reliability" -> 0.5))
    assert(math.abs(half - prior) < math.abs(full - prior))
    assertEquals(Decider.score(ws, strong), full, "absent reliability counts as 1")
  }

  test("mf-v2 candidates from modules/hadoop are decided by feature name") {
    val c = MatchCandidate(
      SchemaVersions.MatchCandidate,
      R,
      MatchRefKind.MENTION,
      MentionA,
      MatchRefKind.MENTION,
      MentionB,
      "RN|singh|m",
      MatchFeatures.FeatureSetVersion,
      MatchFeatures
        .researcher(
          ResearcherFeatureInput("a", "Manish Singh 0001", None, None, None, Nil, Nil, Nil, Nil),
          ResearcherFeatureInput("b", "Manish Singh 0002", None, None, None, Nil, Nil, Nil, Nil)
        )
        .toFeatureMap,
      Some(1.0),
      Provenance(Sources, RunId, Some("er-v1"), None, None, SchemaVersions.MatchCandidate)
    )
    val d = Decider.decide(Policy, PairEvidence.fromCandidate(c)).toOption.get
    assertEquals((d.outcome, d.featureSetVersion), (MatchOutcome.REJECTED, "mf-v2"))
  }

  test("evidence that cannot be decided is refused with every reason") {
    val bad = PairEvidence(
      MatchEntityKind.VENUE,
      MatchRefKind.VENUE,
      "x",
      MatchRefKind.VENUE,
      "x",
      "mf-v9",
      Map("a" -> Double.NaN, "decision_score" -> 1.0),
      Vector.empty
    )
    val errs = Decider.decide(Policy, bad).left.toOption.get
    assertEquals(errs.size, 6, errs.mkString("; "))
  }

  test("decisions are deterministic") {
    val f = midFeatures + ("venue_jaccard" -> 0.3)
    assertEquals(Decider.decide(Policy, ev(R, f)), Decider.decide(Policy, ev(R, f)))
  }

  test("MatchDecision records carry every required field and pass core validation") {
    val d = decide(W, strongTitle ++ Map("year_difference" -> 3.0, "author_jaccard" -> 0.2))
    val rec = MatchDecisions
      .toRecord(d, DecidedAt, RunId)
      .fold(e => fail(e.map(_.message).mkString), identity)
    assertEquals(rec.schemaVersion, "match-decision-v4")
    assertEquals(
      (rec.sourceKind, rec.sourceId, rec.targetKind, rec.targetId, rec.featureSetVersion),
      (SrcRecord, WorkSource, WorkKind, WorkTarget, "mf-v3")
    )
    assertEquals(rec.features(Decider.DecisionScoreKey), d.score.get)
    assertEquals(rec.features - Decider.DecisionScoreKey, d.features)
    assertEquals(rec.matchPath, MatchPath.PROBABILISTIC)
    assertEquals(rec.rulesFired, "SCORING_RULES:er-rules-2" +: d.rulesFired)
    assert(!rec.rulesFired.exists(_.startsWith(MatchDecision.LegacyMatchPathPrefix)))
    assertEquals(
      (rec.decision, rec.confidence, rec.reasonCodes),
      (d.outcome, d.confidence, d.reasonCodes)
    )
    assertEquals(rec.decidedAt, DecidedAt)
    assertEquals(rec.provenance.runId, RunId)
    assertEquals(rec.provenance.policyVersion, Some("er-v1"))
    assertEquals((rec.provenance.modelVersion, rec.provenance.promptVersion), (None, None))
    assertEquals(
      rec.provenance.sources,
      Sources.sortBy(s => (s.dataset.toString, s.sourceRecordId))
    )
    assert(Wire.encode(rec).isRight)
    val exact = decide(W, Map("id_doi_agree" -> 1.0))
    assert(
      !MatchDecisions
        .toRecord(exact, DecidedAt, RunId)
        .toOption
        .get
        .features
        .contains(Decider.DecisionScoreKey)
    )
  }

  test("match-decision-v4: a RESEARCHER decision between two mentions is written and valid") {
    val d = decide(R, strongName + ("id_orcid_agree" -> 1.0))
    val rec = MatchDecisions
      .toRecord(d, DecidedAt, RunId)
      .fold(e => fail(e.map(_.message).mkString("; ")), identity)
    assertEquals(
      (rec.sourceKind, rec.sourceId, rec.targetKind, rec.targetId),
      (Mention, MentionA, Mention, MentionB)
    )
    assertEquals((rec.matchPath, rec.decision), (MatchPath.EXACT_ID, MatchOutcome.ACCEPTED))
    assertEquals(rec.rulesFired, Vector("SCORING_RULES:er-rules-2", Rules.ExactIdAgreement))
    assertEquals(Validators.matchDecision(rec), Vector.empty)
    val profile = d.copy(
      targetKind = MatchRefKind.SOURCE_AUTHOR_PROFILE,
      targetId = "sc:source-author-profile:" + "3" * 64
    )
    assert(MatchDecisions.toRecord(profile, DecidedAt, RunId).isRight)
  }

  test("match-decision-v4: every path is the matchPath field, never a rulesFired entry") {
    val decisions = Vector(
      decide(W, Map("id_doi_conflict" -> 1.0)),
      decide(R, strongName + ("dblp_suffix_conflict" -> 1.0) + ("year_gap" -> 1.0)),
      decide(W, strongTitle ++ Map("year_difference" -> 0.0, "author_jaccard" -> 1.0)),
      decide(R, midFeatures)
    )
    assertEquals(
      decisions.map(_.path),
      Vector(
        MatchPath.EXACT_ID,
        MatchPath.DETERMINISTIC_BIBLIOGRAPHIC,
        MatchPath.DETERMINISTIC_BIBLIOGRAPHIC,
        MatchPath.PROBABILISTIC
      )
    )
    decisions.foreach { d =>
      val rec = MatchDecisions
        .toRecord(d, DecidedAt, RunId)
        .fold(e => fail(e.map(_.message).mkString("; ")), identity)
      assertEquals(rec.matchPath, d.path)
      assert(!rec.rulesFired.exists(_.startsWith("MATCH_PATH:")), rec.rulesFired.toString)
      assertEquals(d.scoringRulesVersion, ScoringRules.Version)
      assertEquals(rec.rulesFired.head, "SCORING_RULES:er-rules-2", rec.rulesFired.toString)
      assertEquals(rec.rulesFired.tail, d.rulesFired)
      assertEquals(rec.provenance.policyVersion, Some("er-v1"))
    }
  }

  test("endpoint kinds the candidate did not allow are refused by core, not repaired") {
    val d = decide(R, strongName + ("id_orcid_agree" -> 1.0))
    val wrong = d.copy(targetKind = MatchRefKind.WORK)
    assert(MatchDecisions.toRecord(wrong, DecidedAt, RunId).isLeft)
    val reversed = d.copy(sourceId = MentionB, targetId = MentionA)
    assert(MatchDecisions.toRecord(reversed, DecidedAt, RunId).isLeft, "canonical order")
  }

  test("candidate-pair IDs are stable, typed, and distinct per endpoint") {
    val e = ev(R, strongName)
    val id = CandidatePairId.of(e)
    assert(CandidatePairId.isValid(id), id)
    assertEquals(id, CandidatePairId.of(e.copy(features = Map.empty)))
    assertEquals(id, CandidatePairId.of(Decider.decide(Policy, e).toOption.get))
    assertNotEquals(id, CandidatePairId.of(e.copy(targetId = "sc:mention:" + "4" * 64)))
    assertNotEquals(id, CandidatePairId.of(e.copy(targetKind = MatchRefKind.RESEARCHER)))
    assertEquals(
      id,
      CandidatePairId.of(e.copy(sources = e.sources.reverse.map(_.copy(snapshot = "other")))),
      "source record order and snapshot are not inputs"
    )
    val dblp = SourceRef(SourceType.DBLP, "conf/a/B1", "2026-11-01")
    val crossref = SourceRef(SourceType.CROSSREF, "10.1/x", "api")
    val work = CandidatePairId.of(
      MatchEntityKind.WORK,
      MatchRefKind.SOURCE_RECORD,
      "CROSSREF:10.1/x",
      MatchRefKind.WORK,
      "doi:10.1/x",
      Vector(crossref, dblp)
    )
    // Frozen value: the formula is part of the gold-label contract (review queue and labels).
    assertEquals(work, "er-pair:3cb459b56ffd287ea4234b0e32484049d87018ac674d34fb68842af3b0cfdf04")
    val sameDoiOtherRecord = CandidatePairId.of(
      MatchEntityKind.WORK,
      MatchRefKind.SOURCE_RECORD,
      "CROSSREF:10.1/x",
      MatchRefKind.WORK,
      "doi:10.1/x",
      Vector(crossref, SourceRef(SourceType.OPENALEX, "W1", "api"))
    )
    assertNotEquals(work, sameDoiOtherRecord, "a shared WORK target ID is told apart by its record")
    assert(!CandidatePairId.isValid("er-pair:XYZ"))
  }
