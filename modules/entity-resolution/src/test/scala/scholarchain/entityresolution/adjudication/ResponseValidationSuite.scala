package scholarchain.entityresolution.adjudication

import scholarchain.core.model.MatchEntityKind
import scholarchain.entityresolution.ErTestSupport.*

/** Adversarial LLM responses: every one must be refused with a fixed violation code. */
class ResponseValidationSuite extends munit.FunSuite:

  private val work =
    ResponseSchema.Expectation(MatchEntityKind.WORK, WorkSource, WorkTarget, Set("title", "year"))
  private val researcher =
    ResponseSchema.Expectation(
      MatchEntityKind.RESEARCHER,
      MentionA,
      MentionB,
      Set("name", "coauthors")
    )

  private def q(s: String) = AdjudicationPrompt.jsonString(s)

  private def body(
      left: String = q(WorkSource),
      right: String = q(WorkTarget),
      decision: String = q("ACCEPT"),
      cited: String = """["title"]""",
      reason: String = q("CONSISTENT_TITLE_AND_AUTHORS"),
      confidence: String = "0.9",
      extra: String = ""
  ) =
    s"""{"leftId":$left,"rightId":$right,"decision":$decision,"citedFields":$cited,""" +
      s""""reasonCode":$reason,"confidence":$confidence$extra}"""

  private def codes(e: ResponseSchema.Expectation, raw: String): Vector[String] =
    ResponseSchema.validate(e, raw) match
      case Left(vs) => vs.map(_.code)
      case Right(r) => fail(s"accepted: $r")

  private def refused(raw: String, code: String, e: ResponseSchema.Expectation = work): Unit =
    val cs = codes(e, raw)
    assert(cs.contains(code), s"$raw -> $cs")

  test("a well-formed ACCEPT is accepted with every field") {
    val r = ResponseSchema.validate(work, "  " + body() + "\n").toOption.get
    assertEquals(
      r,
      AdjudicationResponse(
        WorkSource,
        WorkTarget,
        LlmDecision.ACCEPT,
        Vector("title"),
        LlmReasonCode.CONSISTENT_TITLE_AND_AUTHORS,
        0.9
      )
    )
    assert(ResponseSchema.validate(work, body(confidence = "1")).isRight)
  }

  test("the LLM can abstain, with or without cited fields") {
    val r = ResponseSchema
      .validate(
        work,
        body(
          decision = q("ABSTAIN"),
          cited = "[]",
          reason = q("INSUFFICIENT_EVIDENCE"),
          confidence = "0.2"
        )
      )
      .toOption
      .get
    assertEquals(
      (r.decision, r.citedFields, r.reasonCode),
      (LlmDecision.ABSTAIN, Vector.empty, LlmReasonCode.INSUFFICIENT_EVIDENCE)
    )
    assert(
      ResponseSchema
        .validate(work, body(decision = q("ABSTAIN"), reason = q("CONFLICTING_EVIDENCE")))
        .isRight
    )
  }

  test("an invented identifier is refused") {
    refused(body(left = q("doi:10.9999/invented")), ResponseViolation.ForeignIdentifier)
    refused(body(right = q("sc:mention:" + "9" * 64)), ResponseViolation.ForeignIdentifier)
    refused(body(left = q("")), ResponseViolation.ForeignIdentifier)
    refused(body(right = q(WorkTarget + " ")), ResponseViolation.ForeignIdentifier)
  }

  test("pair identifiers in the wrong places are refused") {
    val cs = codes(work, body(left = q(WorkTarget), right = q(WorkSource)))
    assertEquals(
      cs,
      Vector(ResponseViolation.IdentifierMisplaced, ResponseViolation.IdentifierMisplaced)
    )
    refused(body(right = q(WorkSource)), ResponseViolation.IdentifierMisplaced)
  }

  test("an unknown cited field name is refused, including names absent from this input") {
    refused(body(cited = """["abstract"]"""), ResponseViolation.UnknownCitedField)
    refused(body(cited = """["venue"]"""), ResponseViolation.UnknownCitedField)
    refused(
      body(cited = """["title","doi:10.9999/invented"]"""),
      ResponseViolation.UnknownCitedField
    )
    refused(body(cited = """["Title"]"""), ResponseViolation.UnknownCitedField)
    refused(body(cited = """["title","title"]"""), ResponseViolation.DuplicateCitedField)
    refused(body(cited = "[]"), ResponseViolation.NoCitedField)
  }

  test("extra fields are refused, including free text") {
    refused(body(extra = ""","explanation":"same title""""), ResponseViolation.UnknownField)
    refused(body(extra = ""","reasoning":"...""""), ResponseViolation.UnknownField)
    refused(body(extra = ""","pair":{"leftId":"x"}"""), ResponseViolation.UnknownField)
    refused(body(extra = ""","mergedId":"doi:10.1/new""""), ResponseViolation.UnknownField)
  }

  test("wrong types are refused") {
    refused(body(confidence = q("0.9")), ResponseViolation.WrongType)
    refused(body(confidence = "null"), ResponseViolation.WrongType)
    refused(body(confidence = "[0.9]"), ResponseViolation.WrongType)
    refused(body(decision = "true"), ResponseViolation.WrongType)
    refused(body(cited = q("title")), ResponseViolation.WrongType)
    refused(body(cited = "[1]"), ResponseViolation.WrongType)
    refused(body(cited = """[["title"]]"""), ResponseViolation.WrongType)
    refused(body(left = "123"), ResponseViolation.WrongType)
    refused(body(reason = """{"code":"DIFFERENT_WORK"}"""), ResponseViolation.WrongType)
  }

  test("missing fields, unknown enum values, and misfitting reason codes are refused") {
    refused("""{"leftId":"a"}""", ResponseViolation.MissingField)
    refused(body(decision = q("accept")), ResponseViolation.InvalidDecision)
    refused(body(decision = q("MERGE")), ResponseViolation.InvalidDecision)
    refused(body(reason = q("SAME_DOI")), ResponseViolation.InvalidReasonCode)
    refused(body(reason = q("DIFFERENT_WORK")), ResponseViolation.ReasonDoesNotFit)
    refused(body(reason = q("CONSISTENT_NAME_AND_CONTEXT")), ResponseViolation.ReasonDoesNotFit)
    refused(
      s"""{"leftId":${q(MentionA)},"rightId":${q(
          MentionB
        )},"decision":"REJECT","citedFields":["name"],""" +
        """"reasonCode":"DIFFERENT_WORK","confidence":0.8}""",
      ResponseViolation.ReasonDoesNotFit,
      researcher
    )
  }

  test("confidence outside [0, 1] is refused") {
    for c <- Vector("1.5", "-0.1", "1e400", "1.0000000001") do
      refused(body(confidence = c), ResponseViolation.ConfidenceOutOfRange)
    refused(body(confidence = "NaN"), ResponseViolation.MalformedJson)
  }

  test("malformed JSON, duplicate keys, code fences, prose, and non-objects are refused") {
    refused(body().dropRight(1), ResponseViolation.MalformedJson)
    refused(body(extra = ""","decision":"REJECT""""), ResponseViolation.MalformedJson)
    refused("```json\n" + body() + "\n```", ResponseViolation.MalformedJson)
    refused("Sure! " + body(), ResponseViolation.MalformedJson)
    refused(body() + body(), ResponseViolation.MalformedJson)
    refused("", ResponseViolation.MalformedJson)
    refused("[" + body() + "]", ResponseViolation.NotAnObject)
    refused(q("ACCEPT"), ResponseViolation.NotAnObject)
  }

  test("every violation is reported, not only the first") {
    val cs = codes(
      work,
      body(left = q("x"), confidence = "2", cited = """["nope"]""", extra = ""","note":"n"""")
    )
    assertEquals(
      cs.toSet,
      Set(
        ResponseViolation.UnknownField,
        ResponseViolation.ForeignIdentifier,
        ResponseViolation.UnknownCitedField,
        ResponseViolation.ConfidenceOutOfRange
      )
    )
  }

  test("JSON escapes of the pair identifiers are the same identifiers") {
    val escaped = "\"" + WorkSource.flatMap(c => f"\\u${c.toInt}%04x") + "\""
    assert(ResponseSchema.validate(work, body(left = escaped)).isRight)
  }
