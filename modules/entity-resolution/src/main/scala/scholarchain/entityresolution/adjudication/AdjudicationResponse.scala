package scholarchain.entityresolution.adjudication

import scholarchain.core.model.MatchEntityKind

/** The decision an adjudication response states. */
enum LlmDecision:
  case ACCEPT, REJECT, ABSTAIN

/** Enumerated reason codes of an adjudication response. Each fits one decision and the entity kinds
  * listed; any other combination makes the response invalid.
  */
enum LlmReasonCode(val decision: LlmDecision, val kinds: Set[MatchEntityKind]):
  case CONSISTENT_NAME_AND_CONTEXT
      extends LlmReasonCode(LlmDecision.ACCEPT, Set(MatchEntityKind.RESEARCHER))
  case INCOMPATIBLE_NAMES extends LlmReasonCode(LlmDecision.REJECT, Set(MatchEntityKind.RESEARCHER))
  case DIFFERENT_CONTEXT extends LlmReasonCode(LlmDecision.REJECT, Set(MatchEntityKind.RESEARCHER))
  case CONSISTENT_TITLE_AND_AUTHORS
      extends LlmReasonCode(LlmDecision.ACCEPT, Set(MatchEntityKind.WORK))
  case DIFFERENT_WORK extends LlmReasonCode(LlmDecision.REJECT, Set(MatchEntityKind.WORK))
  case INSUFFICIENT_EVIDENCE
      extends LlmReasonCode(
        LlmDecision.ABSTAIN,
        Set(MatchEntityKind.RESEARCHER, MatchEntityKind.WORK)
      )
  case CONFLICTING_EVIDENCE
      extends LlmReasonCode(
        LlmDecision.ABSTAIN,
        Set(MatchEntityKind.RESEARCHER, MatchEntityKind.WORK)
      )

/** A validated adjudication response. It has no free-text field. */
final case class AdjudicationResponse(
    leftId: String,
    rightId: String,
    decision: LlmDecision,
    citedFields: Vector[String],
    reasonCode: LlmReasonCode,
    confidence: Double
)

/** Why a response is invalid. `code` is a fixed token, safe to record; `detail` is for diagnosis
  * only and is never written to a decision record.
  */
final case class ResponseViolation(code: String, detail: String)

object ResponseViolation:
  val MalformedJson = "MALFORMED_JSON"
  val NotAnObject = "NOT_AN_OBJECT"
  val MissingField = "MISSING_FIELD"
  val UnknownField = "UNKNOWN_FIELD"
  val WrongType = "WRONG_TYPE"
  val InvalidDecision = "INVALID_DECISION"
  val InvalidReasonCode = "INVALID_REASON_CODE"
  val ReasonDoesNotFit = "REASON_DOES_NOT_FIT"
  val ConfidenceOutOfRange = "CONFIDENCE_OUT_OF_RANGE"
  val ForeignIdentifier = "FOREIGN_IDENTIFIER"
  val IdentifierMisplaced = "IDENTIFIER_MISPLACED"
  val UnknownCitedField = "UNKNOWN_CITED_FIELD"
  val DuplicateCitedField = "DUPLICATE_CITED_FIELD"
  val NoCitedField = "NO_CITED_FIELD"

/** The strict response schema ([[Json]], JSON Schema draft 2020-12) and its validator.
  *
  * A response is exactly one JSON object with exactly these members, and no other:
  *   - `leftId` (string): must equal the pair's left ID;
  *   - `rightId` (string): must equal the pair's right ID;
  *   - `decision` (string): `ACCEPT`, `REJECT`, or `ABSTAIN`;
  *   - `citedFields` (array of strings): field names present in the rendered INPUT, no duplicates;
  *     at least one for ACCEPT and REJECT, possibly none for ABSTAIN;
  *   - `reasonCode` (string): an [[LlmReasonCode]] that fits the decision and the entity kind;
  *   - `confidence` (number): in [0, 1].
  *
  * There is no free-text field. The JSON Schema is sent to the model server as its output format;
  * the validator checks every rule again, plus the rules a fixed schema cannot express (the
  * identifiers of this pair, the field names of this input, reason-code fit). Every identifier in a
  * response must be an identifier of the pair it was given: `leftId` and `rightId` are the only
  * members that hold identifiers, every other string member is an enumerated code or a field name
  * checked against the input, and unknown members are refused.
  */
object ResponseSchema:

  val Keys: Vector[String] =
    Vector("leftId", "rightId", "decision", "citedFields", "reasonCode", "confidence")

  val Json: String =
    """{
      |  "$schema": "https://json-schema.org/draft/2020-12/schema",
      |  "type": "object",
      |  "additionalProperties": false,
      |  "required": ["leftId", "rightId", "decision", "citedFields", "reasonCode", "confidence"],
      |  "properties": {
      |    "leftId": {"type": "string"},
      |    "rightId": {"type": "string"},
      |    "decision": {"type": "string", "enum": ["ACCEPT", "REJECT", "ABSTAIN"]},
      |    "citedFields": {"type": "array", "items": {"type": "string"}, "uniqueItems": true},
      |    "reasonCode": {
      |      "type": "string",
      |      "enum": [
      |        "CONSISTENT_NAME_AND_CONTEXT",
      |        "INCOMPATIBLE_NAMES",
      |        "DIFFERENT_CONTEXT",
      |        "CONSISTENT_TITLE_AND_AUTHORS",
      |        "DIFFERENT_WORK",
      |        "INSUFFICIENT_EVIDENCE",
      |        "CONFLICTING_EVIDENCE"
      |      ]
      |    },
      |    "confidence": {"type": "number", "minimum": 0, "maximum": 1}
      |  }
      |}""".stripMargin

  /** What the validator needs to know about the request. */
  final case class Expectation(
      entityKind: MatchEntityKind,
      leftId: String,
      rightId: String,
      fieldNames: Set[String]
  )

  /** Validates one raw response. Every violation is reported, not only the first. */
  def validate(
      e: Expectation,
      raw: String
  ): Either[Vector[ResponseViolation], AdjudicationResponse] =
    StrictJson.parse(raw) match
      case Left(err) =>
        Left(
          Vector(
            ResponseViolation(ResponseViolation.MalformedJson, s"${err.message} at ${err.offset}")
          )
        )
      case Right(JValue.JObj(members)) => validateObject(e, members.toMap)
      case Right(_)                    =>
        Left(Vector(ResponseViolation(ResponseViolation.NotAnObject, "top-level value")))

  private def validateObject(
      e: Expectation,
      m: Map[String, JValue]
  ): Either[Vector[ResponseViolation], AdjudicationResponse] =
    import ResponseViolation.*
    val v = Vector.newBuilder[ResponseViolation]
    def add(code: String, detail: String): Unit = v += ResponseViolation(code, detail)

    m.keys.toVector.sorted.filterNot(Keys.contains).foreach(k => add(UnknownField, k))
    Keys.filterNot(m.contains).foreach(k => add(MissingField, k))

    def str(k: String): Option[String] = m.get(k) match
      case Some(JValue.JStr(s)) => Some(s)
      case Some(_)              => add(WrongType, s"$k must be a string"); None
      case None                 => None

    def identifier(k: String, expected: String, other: String): Option[String] =
      str(k).flatMap { s =>
        if s == expected then Some(s)
        else
          if s == other then add(IdentifierMisplaced, k)
          else add(ForeignIdentifier, k)
          None
      }

    val left = identifier("leftId", e.leftId, e.rightId)
    val right = identifier("rightId", e.rightId, e.leftId)
    val decision = str("decision").flatMap { s =>
      val d = LlmDecision.values.find(_.toString == s)
      if d.isEmpty then add(InvalidDecision, "decision")
      d
    }
    val reason = str("reasonCode").flatMap { s =>
      val r = LlmReasonCode.values.find(_.toString == s)
      if r.isEmpty then add(InvalidReasonCode, "reasonCode")
      r
    }
    for d <- decision; r <- reason do
      if r.decision != d || !r.kinds.contains(e.entityKind) then
        add(ReasonDoesNotFit, s"$r with $d for ${e.entityKind}")

    val cited: Option[Vector[String]] = m.get("citedFields") match
      case Some(JValue.JArr(items)) =>
        val names = items.collect { case JValue.JStr(s) => s }
        if names.size != items.size then
          add(WrongType, "citedFields must hold strings only")
          None
        else
          names.filterNot(e.fieldNames.contains).distinct.foreach(n => add(UnknownCitedField, n))
          if names.distinct.size != names.size then add(DuplicateCitedField, "citedFields")
          if names.isEmpty && decision.exists(_ != LlmDecision.ABSTAIN) then
            add(NoCitedField, "citedFields")
          Some(names)
      case Some(_) => add(WrongType, "citedFields must be an array"); None
      case None    => None

    val confidence: Option[Double] = m.get("confidence") match
      case Some(JValue.JNum(_, n)) =>
        if n < BigDecimal(0) || n > BigDecimal(1) then
          add(ConfidenceOutOfRange, "confidence")
          None
        else Some(n.toDouble)
      case Some(_) => add(WrongType, "confidence must be a number"); None
      case None    => None

    val violations = v.result()
    if violations.nonEmpty then Left(violations)
    else
      (for
        l <- left
        r <- right
        d <- decision
        c <- cited
        rc <- reason
        cf <- confidence
      yield AdjudicationResponse(l, r, d, c, rc, cf))
        .toRight(Vector(ResponseViolation(MissingField, "incomplete response")))
