package scholarchain.tests.adversarial.er

import scholarchain.core.model.{MatchOutcome, MatchPath}
import scholarchain.entityresolution.adjudication.*
import scholarchain.entityresolution.scoring.{MatchDecisions, PairDecision, ReasonCodes}

/** Work order step 6 item 3: bad LLM responses, through the adjudication port with a test double.
  * An invented identifier, an unknown field name, malformed JSON, and a timeout are all rejected
  * (the pair stays UNRESOLVED with its score, confidence, features, sources, and endpoints
  * unchanged); an ABSTAIN stays UNRESOLVED. Owner of the behavior under test:
  * `entity-resolution-engineer` (`Adjudication`, `ResponseSchema`).
  */
class BadLlmResponseSuite extends munit.FunSuite:
  import ErAdversarialSupport.*

  /** One full pass: port, interpret, apply, write. Returns the decision and the outcome. */
  private def run(reply: AdjudicationRequest => AdjudicationReply) =
    val (before, req) = bandRequest()
    val port = new ScriptedPort(reply)
    val outcome = Adjudication.interpret(req, port.adjudicate(req))
    assertEquals(port.calls.get, 1)
    val after = Adjudication
      .applyOutcome(Policy, before, req, outcome)
      .fold(e => fail(e.mkString("; ")), identity)
    val rec = MatchDecisions.toRecord(after, DecidedAt, RunId)
    assert(rec.isRight, rec.toString)
    (before, after, outcome)

  /** The response changed nothing that matters: the pair is UNRESOLVED and its evidence is kept. */
  private def assertRejected(before: PairDecision, after: PairDecision): Unit =
    assertEquals(after.outcome, MatchOutcome.UNRESOLVED, after.toString)
    assertEquals(after.confidence, before.confidence)
    assertEquals(after.score, before.score)
    assertEquals(after.features, before.features)
    assertEquals(after.sources, before.sources)
    assertEquals(
      (after.entityKind, after.sourceKind, after.sourceId, after.targetKind, after.targetId),
      (before.entityKind, before.sourceKind, before.sourceId, before.targetKind, before.targetId)
    )
    assertEquals(after.policyVersion, before.policyVersion)

  private def assertInvalid(
      label: String,
      body: AdjudicationRequest => String,
      code: String
  ): Unit =
    val (before, after, outcome) = run(r => AdjudicationReply.Responded(body(r), r.modelDigest))
    outcome match
      case AdjudicationOutcome.Invalid(vs) =>
        assert(vs.map(_.code).contains(code), s"$label: expected $code, got ${vs.map(_.code)}")
      case other => fail(s"$label: expected Invalid($code), got $other")
    assertRejected(before, after)
    assertEquals(after.path, MatchPath.LLM_ADJUDICATED, label)
    assert(after.reasonCodes.contains(ReasonCodes.LlmResponseInvalid), after.reasonCodes.toString)
    assert(after.reasonCodes.contains(ReasonCodes.llmViolation(code)), after.reasonCodes.toString)

  test("control: a valid ACCEPT through the port is applied") {
    val (_, after, outcome) = run(r => AdjudicationReply.Responded(response(r), r.modelDigest))
    assert(outcome.isInstanceOf[AdjudicationOutcome.Valid], outcome.toString)
    assertEquals(after.outcome, MatchOutcome.ACCEPTED)
    assertEquals(after.path, MatchPath.LLM_ADJUDICATED)
  }

  // ---- invented identifiers ------------------------------------------------------------------

  test("an invented leftId is rejected") {
    assertInvalid(
      "invented leftId",
      r => response(r, "leftId" -> ujson.Str("sc:mention:" + "f" * 64).render()),
      ResponseViolation.ForeignIdentifier
    )
  }

  test("an invented rightId is rejected") {
    assertInvalid(
      "invented rightId",
      r => response(r, "rightId" -> ujson.Str("sc:researcher:" + "0" * 64).render()),
      ResponseViolation.ForeignIdentifier
    )
  }

  test("a pair ID that differs only by case, whitespace, or a lookalike character is rejected") {
    for (label, f) <- Vector[(String, String => String)](
        "upper case" -> (_.toUpperCase),
        "trailing space" -> (_ + " "),
        "leading space" -> (" " + _),
        "zero-width space" -> (_ + "​"),
        "Cyrillic a" -> (_.replace('a', 'а'))
      )
    do
      assertInvalid(
        label,
        r => response(r, "leftId" -> ujson.Str(f(r.leftId)).render()),
        ResponseViolation.ForeignIdentifier
      )
  }

  test("an extra identifier member (a merge target the model made up) is rejected") {
    assertInvalid(
      "canonicalId",
      r => response(r, "canonicalId" -> ujson.Str("sc:researcher:" + "1" * 64).render()),
      ResponseViolation.UnknownField
    )
  }

  test("an identifier smuggled into citedFields is rejected") {
    assertInvalid(
      "identifier as cited field",
      r => response(r, "citedFields" -> s"""["name",${ujson.Str(r.leftId).render()}]"""),
      ResponseViolation.UnknownCitedField
    )
  }

  // ---- unknown field names -------------------------------------------------------------------

  test("a cited field name that is not in the input is rejected") {
    for name <- Vector("orcid", "decision_score", "label", "gold", "Name", "name ", "features") do
      assertInvalid(
        s"cited '$name'",
        r => response(r, "citedFields" -> s"""["name",${ujson.Str(name).render()}]"""),
        ResponseViolation.UnknownCitedField
      )
  }

  test("an unknown response member is rejected") {
    for (k, v) <- Vector(
        "explanation" -> "\"same person\"",
        "reasoning" -> "\"...\"",
        "newName" -> "\"Wei Wang\"",
        "Decision" -> "\"ACCEPT\""
      )
    do assertInvalid(s"member $k", r => response(r, k -> v), ResponseViolation.UnknownField)
  }

  // ---- malformed JSON ------------------------------------------------------------------------

  test("malformed JSON is rejected") {
    val bodies = Vector[(String, AdjudicationRequest => String)](
      "empty" -> (_ => ""),
      "truncated" -> (r => response(r).dropRight(1)),
      "trailing comma" -> (r => response(r).dropRight(1) + ",}"),
      "single quotes" -> (r => response(r).replace('"', '\'')),
      "code fence" -> (r => "```json\n" + response(r) + "\n```"),
      "prose before" -> (r => "Here is my answer: " + response(r)),
      "two objects" -> (r => response(r) + response(r)),
      "NaN confidence" -> (r => response(r, "confidence" -> "NaN")),
      "duplicate decision key" -> (r => response(r).dropRight(1) + ",\"decision\":\"REJECT\"}")
    )
    for (label, body) <- bodies do assertInvalid(label, body, ResponseViolation.MalformedJson)
  }

  test("a JSON value of the wrong shape is rejected") {
    assertInvalid("array", r => "[" + response(r) + "]", ResponseViolation.NotAnObject)
    assertInvalid("string", r => ujson.Str(response(r)).render(), ResponseViolation.NotAnObject)
    assertInvalid(
      "missing decision",
      r => response(r, "decision" -> null),
      ResponseViolation.MissingField
    )
    assertInvalid(
      "confidence as string",
      r => response(r, "confidence" -> "\"0.95\""),
      ResponseViolation.WrongType
    )
    assertInvalid(
      "confidence above 1",
      r => response(r, "confidence" -> "1.5"),
      ResponseViolation.ConfidenceOutOfRange
    )
  }

  // ---- timeout and other non-answers --------------------------------------------------------

  test("a timeout is rejected: the decision is unchanged and stays UNRESOLVED") {
    val (before, after, outcome) =
      run(_ => AdjudicationReply.Unavailable(UnavailableReason.TIMEOUT))
    assertEquals(outcome, AdjudicationOutcome.NotAnswered(UnavailableReason.TIMEOUT))
    assertRejected(before, after)
    assertEquals(after.path, MatchPath.PROBABILISTIC)
    assertEquals(after.modelVersion, None)
    assert(
      after.reasonCodes.contains(ReasonCodes.llmUnavailable("TIMEOUT")),
      after.reasonCodes.toString
    )
  }

  test("every other non-answer leaves the pair UNRESOLVED") {
    for reason <- UnavailableReason.values.toVector do
      val (before, after, _) = run(_ => AdjudicationReply.Unavailable(reason))
      assertRejected(before, after)
  }

  // ---- abstention ------------------------------------------------------------------------------

  test("an ABSTAIN stays UNRESOLVED") {
    for code <- Vector("INSUFFICIENT_EVIDENCE", "CONFLICTING_EVIDENCE") do
      val (before, after, outcome) = run(r =>
        AdjudicationReply.Responded(
          response(
            r,
            "decision" -> "\"ABSTAIN\"",
            "reasonCode" -> s"\"$code\"",
            "confidence" -> "1"
          ),
          r.modelDigest
        )
      )
      assert(outcome.isInstanceOf[AdjudicationOutcome.Valid], outcome.toString)
      assertRejected(before, after)
      assert(after.reasonCodes.contains(ReasonCodes.LlmAbstain), after.reasonCodes.toString)
  }

  test("an ABSTAIN with no cited field stays UNRESOLVED") {
    val (before, after, _) = run(r =>
      AdjudicationReply.Responded(
        response(
          r,
          "decision" -> "\"ABSTAIN\"",
          "reasonCode" -> "\"INSUFFICIENT_EVIDENCE\"",
          "citedFields" -> "[]"
        ),
        r.modelDigest
      )
    )
    assertRejected(before, after)
  }

  test("an ACCEPT below the policy's minimum LLM confidence stays UNRESOLVED") {
    val low = Policy.definition.llmMinConfidence - 0.01
    val (before, after, _) =
      run(r =>
        AdjudicationReply.Responded(response(r, "confidence" -> low.toString), r.modelDigest)
      )
    assertRejected(before, after)
    assert(after.reasonCodes.contains(ReasonCodes.LlmLowConfidence), after.reasonCodes.toString)
  }

  test("a valid response for another pair (swapped IDs) is rejected") {
    assertInvalid(
      "swapped",
      r =>
        response(
          r,
          "leftId" -> ujson.Str(r.rightId).render(),
          "rightId" -> ujson.Str(r.leftId).render()
        ),
      ResponseViolation.IdentifierMisplaced
    )
  }

  test("a response served under another digest is not applied") {
    val (before, after, outcome) = run(r => AdjudicationReply.Responded(response(r), "0" * 64))
    assertEquals(outcome, AdjudicationOutcome.NotAnswered(UnavailableReason.DIGEST_MISMATCH))
    assertRejected(before, after)
    assertEquals(after.path, MatchPath.PROBABILISTIC)
  }
