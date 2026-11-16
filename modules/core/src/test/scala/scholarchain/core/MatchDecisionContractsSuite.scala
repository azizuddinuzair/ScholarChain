package scholarchain.core

import scholarchain.core.TestData.*
import scholarchain.core.model.*
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.validation.Validators
import scholarchain.core.wire.SchemaVersions

/** Phase 5 Session B step 5a (human ruling, repair 04): match-decision-v4. Typed endpoint kinds are
  * validated exactly like MatchCandidate's, and the match path is the `matchPath` field, not a
  * `MATCH_PATH:` entry in `rulesFired`.
  */
class MatchDecisionContractsSuite extends munit.FunSuite:

  private def hasField(es: Vector[ValidationError], field: String): Boolean = es.exists {
    case InvalidField(f, _) => f == field
    case _                  => false
  }

  private def ok(d: MatchDecision): Unit =
    val es = Validators.matchDecision(d)
    assertEquals(es, Vector.empty, es.map(_.message))

  test("a researcher decision between two mentions is valid (the step 5 gap)") {
    ok(mentionMatchDecision)
    ok(mentionMatchDecision.copy(matchPath = MatchPath.PROBABILISTIC))
  }

  test(
    "a researcher decision between two source author profiles, or mention to profile, is valid"
  ) {
    ok(
      mentionMatchDecision.copy(
        sourceKind = MatchRefKind.SOURCE_AUTHOR_PROFILE,
        sourceId = ProfileOpenAlex,
        targetKind = MatchRefKind.SOURCE_AUTHOR_PROFILE,
        targetId = ProfileOrcid
      )
    )
    ok(
      mentionMatchDecision.copy(
        targetKind = MatchRefKind.SOURCE_AUTHOR_PROFILE,
        targetId = ProfileOrcid,
        matchPath = MatchPath.EXACT_ID
      )
    )
  }

  test("a work decision with typed WORK or SOURCE_RECORD source and WORK target is valid") {
    val work = matchDecision.copy(
      entityKind = MatchEntityKind.WORK,
      sourceKind = MatchRefKind.SOURCE_RECORD,
      sourceId = "dblp-record:" + DblpKey,
      targetKind = MatchRefKind.WORK,
      targetId = WorkDoi,
      matchPath = MatchPath.DETERMINISTIC_BIBLIOGRAPHIC
    )
    ok(work)
  }

  test("typed references fix the endpoint ID form, exactly as for match candidates") {
    val badMention = mentionMatchDecision.copy(sourceId = R1)
    assert(
      Validators.matchDecision(badMention).contains(MalformedStableId("sourceId", R1, "mention ID"))
    )
    val researcherAsMention = matchDecision.copy(targetKind = MatchRefKind.MENTION)
    assert(
      Validators
        .matchDecision(researcherAsMention)
        .contains(MalformedStableId("targetId", R1, "mention ID"))
    )
    val badProfile = mentionMatchDecision.copy(
      targetKind = MatchRefKind.SOURCE_AUTHOR_PROFILE,
      targetId = Mention2024_0
    )
    assert(
      Validators
        .matchDecision(badProfile)
        .contains(MalformedStableId("targetId", Mention2024_0, "source author profile ID"))
    )
  }

  test("endpoint kinds must fit the entity kind, and SOURCE_RECORD is never a target") {
    val asWork = Validators.matchDecision(
      mentionMatchDecision.copy(entityKind = MatchEntityKind.WORK)
    )
    assert(hasField(asWork, "sourceKind") && hasField(asWork, "targetKind"), asWork)
    val sourceRecordTarget = Validators.matchDecision(
      matchDecision.copy(targetKind = MatchRefKind.SOURCE_RECORD)
    )
    assert(hasField(sourceRecordTarget, "targetKind"), sourceRecordTarget)
  }

  test("validation agrees with MatchCandidate on every kind combination") {
    val ids = Map(
      MatchRefKind.WORK -> WorkDoi,
      MatchRefKind.RESEARCHER -> R1,
      MatchRefKind.MENTION -> Mention2024_0,
      MatchRefKind.SOURCE_AUTHOR_PROFILE -> ProfileOrcid,
      MatchRefKind.SOURCE_RECORD -> ("dblp-record:" + DblpKey),
      MatchRefKind.VENUE -> "dblp:conf/example",
      MatchRefKind.INSTITUTION -> "openalex:I1"
    )
    for
      entity <- MatchEntityKind.values
      sk <- MatchRefKind.values
      tk <- MatchRefKind.values
    do
      val sourceId = if sk == MatchRefKind.MENTION then Mention0 else ids(sk)
      val candidate = Validators.matchCandidate(
        matchCandidate.copy(
          entityKind = entity,
          sourceKind = sk,
          sourceId = sourceId,
          targetKind = tk,
          targetId = ids(tk)
        )
      )
      val decision = Validators.matchDecision(
        matchDecision.copy(
          entityKind = entity,
          sourceKind = sk,
          sourceId = sourceId,
          targetKind = tk,
          targetId = ids(tk)
        )
      )
      assertEquals(decision.isEmpty, candidate.isEmpty, s"$entity $sk -> $tk: $decision")
  }

  test("mention-to-mention and profile-to-profile decisions are canonical; self-pairs rejected") {
    val swapped = mentionMatchDecision.copy(sourceId = Mention2024_0, targetId = Mention0)
    assertEquals(
      Validators.matchDecision(swapped),
      Vector(NonCanonicalPairOrder("sourceId/targetId", Mention2024_0, Mention0))
    )
    val self = mentionMatchDecision.copy(targetId = Mention0)
    assertEquals(Validators.matchDecision(self), Vector(SelfPair("sourceId/targetId", Mention0)))
    val swappedProfiles = mentionMatchDecision.copy(
      sourceKind = MatchRefKind.SOURCE_AUTHOR_PROFILE,
      sourceId = ProfileOrcid,
      targetKind = MatchRefKind.SOURCE_AUTHOR_PROFILE,
      targetId = ProfileOpenAlex
    )
    assertEquals(
      Validators.matchDecision(swappedProfiles),
      Vector(NonCanonicalPairOrder("sourceId/targetId", ProfileOrcid, ProfileOpenAlex))
    )
  }

  test("rulesFired may not carry a MATCH_PATH: entry; the path is the matchPath field") {
    val legacy = mentionMatchDecision.copy(rulesFired = Vector("MATCH_PATH:LLM_ADJUDICATED"))
    val es = Validators.matchDecision(legacy)
    assert(hasField(es, "rulesFired"), es)
    assertEquals(es.size, 1, es)
    ok(mentionMatchDecision.copy(rulesFired = Vector("NAME_ONLY_CAP")))
  }

  test("LLM_ADJUDICATED requires the model version and the prompt version in provenance") {
    val noModel = mentionMatchDecision.copy(
      provenance = mentionMatchDecision.provenance.copy(modelVersion = None)
    )
    assert(hasField(Validators.matchDecision(noModel), "provenance.modelVersion"))
    val noPrompt = mentionMatchDecision.copy(
      provenance = mentionMatchDecision.provenance.copy(promptVersion = Some(" "))
    )
    assert(hasField(Validators.matchDecision(noPrompt), "provenance.promptVersion"))
    // Other paths do not require them.
    ok(matchDecision)
    ok(noModel.copy(matchPath = MatchPath.PROBABILISTIC))
  }

  test("a missing match path (null in code) is rejected") {
    assert(
      Validators
        .matchDecision(matchDecision.copy(matchPath = null))
        .contains(BlankField("matchPath"))
    )
  }

  test("match-decision-v1, v2, and v3 schema versions are rejected") {
    Vector("match-decision-v1", "match-decision-v2", "match-decision-v3").foreach { v =>
      val es = Validators.matchDecision(
        matchDecision.copy(
          schemaVersion = v,
          provenance = matchDecision.provenance.copy(schemaVersion = v)
        )
      )
      assert(
        es.contains(UnsupportedSchemaVersion("MatchDecision", v, Set("match-decision-v4"))),
        es
      )
    }
    assertEquals(SchemaVersions.MatchDecision, "match-decision-v4")
  }
