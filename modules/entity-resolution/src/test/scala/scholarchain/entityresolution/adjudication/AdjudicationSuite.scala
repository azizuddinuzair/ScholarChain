package scholarchain.entityresolution.adjudication

import scholarchain.core.model.{MatchEntityKind, MatchOutcome, MatchPath, MatchRefKind}
import scholarchain.entityresolution.ErTestSupport.*
import scholarchain.entityresolution.features.WorkFeatureInput
import scholarchain.entityresolution.scoring.*

/** Cache key, request building, the port contract, and abstention handling. */
class AdjudicationSuite extends munit.FunSuite:

  private val bandFeatures =
    Map("title_jaro_winkler" -> 0.9, "year_difference" -> 1.0, "author_jaccard" -> 0.5)

  private def decision(
      f: Map[String, Double] = bandFeatures,
      p: ScoringPolicy = policy(0.99, 0.01, 0.02, 0.98)
  ) =
    Decider
      .decide(
        p,
        PairEvidence(
          MatchEntityKind.WORK,
          MatchRefKind.SOURCE_RECORD,
          WorkSource,
          MatchRefKind.WORK,
          WorkTarget,
          "mf-v3",
          f,
          Sources
        )
      )
      .toOption
      .get

  private val bandPolicy = policy(0.99, 0.01, 0.02, 0.98)

  private def work(id: String, title: String) =
    WorkFeatureInput(
      id,
      title,
      Some(2020),
      Some("ICDE"),
      None,
      None,
      None,
      None,
      Seq("Ann Lee", "Bo Chen")
    )

  private val input =
    AdjudicationInput.WorkPair(work(WorkSource, "Deep Nets"), work(WorkTarget, "Deep Networks"))

  private def request(d: PairDecision = decision()) =
    AdjudicationRequest.build(d, input, Llm).fold(e => fail(e.mkString("; ")), identity)

  private def response(
      decision: String,
      reason: String,
      confidence: Double,
      cited: String = """["title","authors"]""",
      left: String = WorkSource
  ) =
    s"""{"leftId":"$left","rightId":"$WorkTarget","decision":"$decision","citedFields":$cited,""" +
      s""""reasonCode":"$reason","confidence":$confidence}"""

  private def run(raw: String, d: PairDecision = decision()) =
    val req = request(d)
    val outcome = Adjudication.interpret(req, AdjudicationReply.Responded(raw, Digest))
    Adjudication
      .applyOutcome(bandPolicy, d, req, outcome)
      .fold(e => fail(e.mkString("; ")), identity)

  test("fixture: the pair is UNRESOLVED and LLM-eligible") {
    val d = decision()
    assertEquals(
      (d.outcome, d.path, d.llmEligible),
      (MatchOutcome.UNRESOLVED, MatchPath.PROBABILISTIC, true)
    )
  }

  test("cache key: input hash, prompt version, model digest, and policy version") {
    val req = request()
    val k = req.cacheKey
    assertEquals(k.inputHash, req.prompt.inputHash)
    assertEquals(
      (k.promptVersion, k.modelDigest, k.policyVersion),
      ("adjudicate-v1", Digest, "er-v1")
    )
    assert(k.id.matches("[0-9a-f]{64}"))
    val h = "sha256:" + "0" * 64
    val base = AdjudicationCacheKey.of(h, "adjudicate-v1", Digest, "er-v1").toOption.get
    val variants = Vector(
      AdjudicationCacheKey.of("sha256:" + "1" * 64, "adjudicate-v1", Digest, "er-v1"),
      AdjudicationCacheKey.of(h, "adjudicate-v2", Digest, "er-v1"),
      AdjudicationCacheKey.of(h, "adjudicate-v1", "f" * 64, "er-v1"),
      AdjudicationCacheKey.of(h, "adjudicate-v1", Digest, "er-v2")
    ).map(_.toOption.get.id)
    assertEquals((variants :+ base.id).distinct.size, 5, "every component changes the key")
    assertEquals(
      AdjudicationCacheKey.of(h, "adjudicate-v1", Digest, "er-v1").toOption.get.id,
      base.id
    )
  }

  test("cache key components are validated") {
    val h = "sha256:" + "0" * 64
    assert(AdjudicationCacheKey.of("md5:abc", "adjudicate-v1", Digest, "er-v1").isLeft)
    assert(AdjudicationCacheKey.of(h, "Adjudicate V1", Digest, "er-v1").isLeft)
    assert(
      AdjudicationCacheKey
        .of(h, "adjudicate-v1", Digest.toUpperCase(java.util.Locale.ROOT), "er-v1")
        .isLeft
    )
    assert(AdjudicationCacheKey.of(h, "adjudicate-v1", Digest.drop(1), "er-v1").isLeft)
    assert(AdjudicationCacheKey.of(h, "adjudicate-v1", Digest, "").isLeft)
  }

  test("a request is built only for an LLM-eligible decision and for exactly its pair") {
    val accepted = decision(Map("id_doi_agree" -> 1.0))
    assert(AdjudicationRequest.build(accepted, input, Llm).isLeft)
    val conflict = decision(Map("id_doi_conflict" -> 1.0))
    assert(AdjudicationRequest.build(conflict, input, Llm).isLeft)
    val outside = decision(bandFeatures, policy(0.99, 0.01, 0.98, 0.98))
    assert(!outside.llmEligible)
    assert(AdjudicationRequest.build(outside, input, Llm).isLeft)
    val otherPair =
      AdjudicationInput.WorkPair(work(WorkSource, "a"), work("doi:10.1000/other", "b"))
    assert(AdjudicationRequest.build(decision(), otherPair, Llm).isLeft)
    assert(
      AdjudicationRequest.build(decision(), input, Llm.copy(numCtx = 400)).isLeft,
      "prompt too large"
    )
    val req = request()
    assertEquals(
      (req.leftId, req.rightId, req.model, req.responseSchema),
      (WorkSource, WorkTarget, "qwen2.5:3b", ResponseSchema.Json)
    )
    assertEquals(req.modelVersion, s"qwen2.5:3b@$Digest")
  }

  test("a port implementation is called with the request and its reply is interpreted") {
    var seen = Vector.empty[String]
    val port = new AdjudicationPort:
      def adjudicate(r: AdjudicationRequest): AdjudicationReply =
        seen :+= r.cacheKey.id
        AdjudicationReply.Responded(response("REJECT", "DIFFERENT_WORK", 0.95), Digest)
    val req = request()
    val outcome = Adjudication.interpret(req, port.adjudicate(req))
    assertEquals(seen, Vector(req.cacheKey.id))
    assert(outcome.isInstanceOf[AdjudicationOutcome.Valid])
  }

  test("a served digest other than the pinned one counts as no response") {
    val req = request()
    val o = Adjudication.interpret(
      req,
      AdjudicationReply.Responded(response("ACCEPT", "CONSISTENT_TITLE_AND_AUTHORS", 0.9), "e" * 64)
    )
    assertEquals(o, AdjudicationOutcome.NotAnswered(UnavailableReason.DIGEST_MISMATCH))
  }

  test("ACCEPT and REJECT decide the pair on the LLM_ADJUDICATED path; nothing else changes") {
    val d = decision()
    val a = run(response("ACCEPT", "CONSISTENT_TITLE_AND_AUTHORS", 0.9))
    assertEquals(
      (a.outcome, a.path, a.confidence),
      (MatchOutcome.ACCEPTED, MatchPath.LLM_ADJUDICATED, 0.9)
    )
    assertEquals(
      (a.sourceId, a.targetId, a.features, a.sources, a.score),
      (d.sourceId, d.targetId, d.features, d.sources, d.score)
    )
    assertEquals(
      (a.modelVersion, a.promptVersion),
      (Some(s"qwen2.5:3b@$Digest"), Some("adjudicate-v1"))
    )
    assertEquals(a.rulesFired, d.rulesFired :+ Rules.LlmAdjudication)
    assert(!a.rulesFired.exists(_.startsWith("MATCH_PATH:")))
    assert(
      a.reasonCodes.containsSlice(
        Vector("LLM_ACCEPT", "LLM_REASON:CONSISTENT_TITLE_AND_AUTHORS", "LLM_CITED_FIELD:title")
      )
    )
    assert(!a.llmEligible)
    val r = run(response("REJECT", "DIFFERENT_WORK", 0.8))
    assertEquals((r.outcome, r.confidence), (MatchOutcome.REJECTED, 0.8))
    val rec = MatchDecisions
      .toRecord(a, DecidedAt, RunId)
      .fold(e => fail(e.map(_.message).mkString("; ")), identity)
    assertEquals(rec.matchPath, MatchPath.LLM_ADJUDICATED)
    assertEquals(a.scoringRulesVersion, "er-rules-2")
    assertEquals(rec.rulesFired.headOption, Some("SCORING_RULES:er-rules-2"))
    assertEquals(
      (rec.provenance.modelVersion, rec.provenance.promptVersion),
      (Some(s"qwen2.5:3b@$Digest"), Some("adjudicate-v1"))
    )
    val abstained = run(response("ABSTAIN", "INSUFFICIENT_EVIDENCE", 0.3, "[]"))
    assert(MatchDecisions.toRecord(abstained, DecidedAt, RunId).isRight)
  }

  test(
    "abstention: ABSTAIN, low confidence, an invalid response, and no response leave the pair UNRESOLVED"
  ) {
    val d = decision()
    val abstain = run(response("ABSTAIN", "INSUFFICIENT_EVIDENCE", 0.3, "[]"))
    assertEquals(
      (abstain.outcome, abstain.path, abstain.confidence),
      (MatchOutcome.UNRESOLVED, MatchPath.LLM_ADJUDICATED, d.confidence)
    )
    assert(abstain.reasonCodes.contains(ReasonCodes.LlmAbstain))
    val low = run(response("ACCEPT", "CONSISTENT_TITLE_AND_AUTHORS", 0.69))
    assertEquals(low.outcome, MatchOutcome.UNRESOLVED)
    assert(
      low.reasonCodes.containsSlice(Vector(ReasonCodes.LlmLowConfidence, ReasonCodes.LlmAccept))
    )
    val invented =
      run(response("ACCEPT", "CONSISTENT_TITLE_AND_AUTHORS", 0.99, left = "doi:10.9/invented"))
    assertEquals(invented.outcome, MatchOutcome.UNRESOLVED)
    assert(
      invented.reasonCodes.containsSlice(
        Vector(ReasonCodes.LlmResponseInvalid, "LLM_INVALID:FOREIGN_IDENTIFIER")
      )
    )
    assert(!invented.reasonCodes.exists(_.contains("invented")), "model text is never recorded")
    val req = request()
    val none = Adjudication
      .applyOutcome(
        bandPolicy,
        d,
        req,
        Adjudication.interpret(req, AdjudicationReply.Unavailable(UnavailableReason.TIMEOUT))
      )
      .toOption
      .get
    assertEquals(
      (none.outcome, none.path, none.modelVersion),
      (MatchOutcome.UNRESOLVED, MatchPath.PROBABILISTIC, None)
    )
    assert(none.reasonCodes.contains("LLM_UNAVAILABLE:TIMEOUT"))
    assert(none.llmEligible, "no answer: still eligible for a later attempt")
  }

  test("an outcome can never be applied outside the band, twice, or to another pair") {
    val req = request()
    val valid = Adjudication.interpret(
      req,
      AdjudicationReply.Responded(response("ACCEPT", "CONSISTENT_TITLE_AND_AUTHORS", 0.9), Digest)
    )
    val conflict = decision(Map("id_doi_conflict" -> 1.0))
    assert(Adjudication.applyOutcome(bandPolicy, conflict, req, valid).isLeft)
    val once = Adjudication.applyOutcome(bandPolicy, decision(), req, valid).toOption.get
    assert(Adjudication.applyOutcome(bandPolicy, once, req, valid).isLeft)
    val other = decision().copy(targetId = "doi:10.1000/other")
    assert(Adjudication.applyOutcome(bandPolicy, other, req, valid).isLeft)
  }
