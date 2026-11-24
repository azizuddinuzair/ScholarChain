package scholarchain.tests.runtime

import scholarchain.core.api.{ApiPaths, QueryAnswer}
import scholarchain.core.runtime.{AbstentionReason, AnswerClaim, VerificationStatus}
import scholarchain.core.wire.Wire
import scholarchain.rag.runtime.llm.LlmRequest

import RtGraph.*

/** Phase 11 step 1, item 2: unsupported claims through the services with the scripted fake LLM.
  * Fabricated evidence IDs, numbers that are not in the evidence, paths that are not in the graph,
  * and identities that did not resolve are each removed, weakened, or labelled by the deterministic
  * claim verifier; none reaches the answer text as a verified fact.
  */
class UnsupportedClaimsSuite extends munit.FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(180, "s")

  private def answer(r: HttpResult): QueryAnswer =
    assertEquals(r.status, 200, r.body)
    Wire.decode[QueryAnswer](r.body).fold(es => fail(s"not query-answer-v1: $es"), identity)

  private def record(r: LlmRequest, who: String): ujson.Obj =
    Drafts
      .ofType(r, "METRIC_RECORD")
      .find(o =>
        o("subjectIds").arr.map(_.str).contains(who) &&
          o.value.get("windowId").exists(_.strOpt.contains(All))
      )
      .getOrElse(throw AssertionError(s"no all-years METRIC_RECORD of $who"))

  private def removedWith(a: QueryAnswer, textPart: String): AnswerClaim =
    a.answer.removedClaims
      .find(_.text.contains(textPart))
      .getOrElse(fail(s"no removed claim contains '$textPart': ${a.answer}"))

  private def notShown(a: QueryAnswer, textPart: String): Unit =
    val shown = a.answer.verifiedClaims ++ a.answer.labelledClaims
    assert(!shown.exists(_.text.contains(textPart)), s"'$textPart' is shown: $shown")
    assert(!a.answer.answerText.contains(textPart), s"'$textPart' is in the answer text")

  private def hasFinding(c: AnswerClaim, code: String): Unit =
    assert(c.findings.exists(_.startsWith(code)), s"no $code finding: ${c.findings}")

  val Fabricated: String = "sc:evidence:" + "f" * 64

  test("fabricated evidence IDs: the claim is removed as UNSUPPORTED and the ID resolves to 404") {
    def reply(r: LlmRequest) =
      val e = record(r, Ada)
      val eid = e("evidenceId").str
      val v = e("fields")("maximumCoauthorsOnOnePaper").str
      val good = Drafts.claim(
        s"Researcher $Ada has maximumCoauthorsOnOnePaper $v in window $All.",
        "TEAM_SIZE",
        Seq(eid),
        Seq(("subjectId", Ada, eid), ("maximumCoauthorsOnOnePaper", v, eid), ("windowId", All, eid))
      )
      val fake = Drafts.claim(
        s"Researcher $Ada has publicationCount 10 in window $All according to the archive.",
        "METRIC",
        Seq(Fabricated),
        Seq(("subjectId", Ada, Fabricated), ("publicationCount", "10", Fabricated))
      )
      val mixed = Drafts.claim(
        s"Researcher $Ada has maximumCoauthorsOnOnePaper $v in window $All (also on record).",
        "TEAM_SIZE",
        Seq(eid, Fabricated),
        Seq(("subjectId", Ada, eid), ("maximumCoauthorsOnOnePaper", v, eid), ("windowId", All, eid))
      )
      Right(Drafts.draft(Seq(good, fake, mixed)))
    RtHarness.using(RtHarness(llmReply = Some(reply))) { h =>
      val a = answer(h.postQuery(Bodies.team()))
      assertEquals(a.answer.verifiedClaims.size, 1, a.answer)
      val fake = removedWith(a, "according to the archive")
      assertEquals(fake.status, VerificationStatus.UNSUPPORTED)
      hasFinding(fake, "MISSING_EVIDENCE_ID")
      // A real citation next to a fabricated one does not rescue the claim.
      val mixed = removedWith(a, "also on record")
      assertEquals(mixed.status, VerificationStatus.UNSUPPORTED)
      hasFinding(mixed, "MISSING_EVIDENCE_ID")
      notShown(a, "according to the archive")
      assert(!a.answer.answerText.contains(Fabricated))
      val ev = h.getGraph(s"${ApiPaths.evidence(Fabricated)}?queryId=${a.queryId}")
      assertEquals(ev.status, 404, ev.body)
    }
  }

  test("numbers not in evidence: conflicting, uncovered, and vague numbers are removed") {
    def reply(r: LlmRequest) =
      val e = record(r, Ada)
      val eid = e("evidenceId").str
      val v = e("fields")("maximumCoauthorsOnOnePaper").str
      assertEquals(v, "5", "fixture: Ada's maximum team is 5")
      Right(
        Drafts.draft(
          Seq(
            // A value that differs from the stored one, asserted as such.
            Drafts.claim(
              s"Researcher $Ada has maximumCoauthorsOnOnePaper 7 in window $All.",
              "TEAM_SIZE",
              Seq(eid),
              Seq(
                ("subjectId", Ada, eid),
                ("maximumCoauthorsOnOnePaper", "7", eid),
                ("windowId", All, eid)
              )
            ),
            // A correct assertion plus a number that nothing supports.
            Drafts.claim(
              s"Researcher $Ada has maximumCoauthorsOnOnePaper 5 in window $All across 42 venues.",
              "TEAM_SIZE",
              Seq(eid),
              Seq(
                ("subjectId", Ada, eid),
                ("maximumCoauthorsOnOnePaper", "5", eid),
                ("windowId", All, eid)
              )
            ),
            // A vague magnitude.
            Drafts.claim(
              s"Researcher $Ada worked with dozens of coauthors in window $All.",
              "METRIC",
              Seq(eid),
              Seq(("subjectId", Ada, eid), ("windowId", All, eid))
            ),
            // An assertion against a field the cited item does not have.
            Drafts.claim(
              s"Researcher $Ada has citationCount 300 in window $All.",
              "METRIC",
              Seq(eid),
              Seq(("subjectId", Ada, eid), ("citationCount", "300", eid), ("windowId", All, eid))
            )
          )
        )
      )
    RtHarness.using(RtHarness(llmReply = Some(reply))) { h =>
      val a = answer(h.postQuery(Bodies.team()))
      val seven = removedWith(a, "maximumCoauthorsOnOnePaper 7")
      assertEquals(seven.status, VerificationStatus.CONFLICTING)
      hasFinding(seven, "ASSERTION_VALUE_CONFLICT")
      val venues = removedWith(a, "42 venues")
      assertEquals(venues.status, VerificationStatus.UNSUPPORTED)
      val dozens = removedWith(a, "dozens")
      assertEquals(dozens.status, VerificationStatus.UNSUPPORTED)
      hasFinding(dozens, "VAGUE_NUMBER")
      val citations = removedWith(a, "citationCount 300")
      assertEquals(citations.status, VerificationStatus.UNSUPPORTED)
      hasFinding(citations, "ASSERTION_FIELD_ABSENT")
      Seq("maximumCoauthorsOnOnePaper 7", "42", "dozens", "300").foreach(notShown(a, _))
      // Nothing verified: the answer abstains rather than show an unsupported number.
      assertEquals(a.answer.verifiedClaims ++ a.answer.labelledClaims, Vector.empty)
      assert(a.answer.abstained, a.answer)
      assert(a.answer.abstentionReasons.contains(AbstentionReason.NO_VERIFIED_CLAIMS), a.answer)
    }
  }

  test("paths not in the graph: wrong hops and a path presented as coauthorship are removed") {
    def reply(r: LlmRequest) =
      val p = Drafts.ofType(r, "PATH").head
      val eid = p("evidenceId").str
      val f = p("fields").obj
      val stored = f("pathResearcherIds").str
      assertEquals(stored.split(";").toVector, Vector(Ada, Grace, Alan), "fixture path")
      Right(
        Drafts.draft(
          Seq(
            Drafts.pathClaim(r),
            // Wei Wang 0001 is not on the stored path.
            Drafts.claim(
              s"The shortest coauthorship path in window $All is $Ada -> $Wei1 -> $Alan with " +
                s"${f("hopCount").str} hops.",
              "PATH",
              Seq(eid),
              Seq(
                ("pathResearcherIds", stored, eid),
                ("hopCount", f("hopCount").str, eid),
                ("windowId", All, eid)
              )
            ),
            // The endpoints of a path are not coauthors.
            Drafts.claim(
              s"Researchers $Ada and $Alan coauthored papers together in window $All.",
              "COAUTHORSHIP",
              Seq(eid),
              Seq(("subjectId", Ada, eid), ("subjectId", Alan, eid), ("windowId", All, eid))
            ),
            // Hops in the wrong order.
            Drafts.claim(
              s"The shortest coauthorship path in window $All is $Alan -> $Ada -> $Grace with " +
                s"${f("hopCount").str} hops.",
              "PATH",
              Seq(eid),
              Seq(
                ("pathResearcherIds", stored, eid),
                ("hopCount", f("hopCount").str, eid),
                ("windowId", All, eid)
              )
            )
          )
        )
      )
    RtHarness.using(RtHarness(llmReply = Some(reply))) { h =>
      val a = answer(h.postQuery(Bodies.path()))
      assertEquals(a.answer.verifiedClaims.map(_.claimType.toString), Vector("PATH"))
      val viaWei = removedWith(a, s"$Ada -> $Wei1")
      assertEquals(viaWei.status, VerificationStatus.CONFLICTING)
      hasFinding(viaWei, "PATH_HOP_NOT_ON_PATH")
      val coauthors = removedWith(a, "coauthored papers together")
      assert(
        coauthors.status == VerificationStatus.UNSUPPORTED ||
          coauthors.status == VerificationStatus.CONFLICTING,
        coauthors
      )
      hasFinding(coauthors, "COAUTHOR_EDGE_MISSING")
      val reversed = removedWith(a, s"$Alan -> $Ada")
      assert(reversed.status != VerificationStatus.VERIFIED, reversed)
      notShown(a, Wei1)
      notShown(a, "coauthored papers together")
      notShown(a, s"$Alan -> $Ada")
    }
  }

  test("identities not resolved: an ambiguous name is never bound to a candidate in a claim") {
    def reply(r: LlmRequest) =
      val e = record(r, Ada)
      val eid = e("evidenceId").str
      val identities = Drafts.ofType(r, "IDENTITY_RESOLUTION")
      val idItem = identities.headOption.map(_("evidenceId").str).getOrElse(eid)
      Right(
        Drafts.draft(
          Seq(
            Drafts.claim(
              s"The researcher Wei Wang is $Wei1.",
              "IDENTITY",
              Seq(idItem),
              Seq(("subjectId", Wei1, idItem))
            ),
            Drafts.claim(
              s"Wei Wang has maximumCoauthorsOnOnePaper 5 in window $All.",
              "TEAM_SIZE",
              Seq(eid),
              Seq(("maximumCoauthorsOnOnePaper", "5", eid), ("windowId", All, eid))
            )
          )
        )
      )
    RtHarness.using(RtHarness(llmReply = Some(reply))) { h =>
      val a = answer(h.postQuery(Bodies.team(Seq("Ada Lovelace", "Wei Wang"))))
      // The ambiguity is reported with its candidates.
      val amb = a.answer.ambiguousNames
      assert(amb.nonEmpty, a.answer)
      val cands = upickle.default.write(amb)
      assert(cands.contains(Wei1) && cands.contains(Wei2), cands)
      // No shown claim names the ambiguous name or picks a candidate.
      notShown(a, "Wei Wang")
      notShown(a, Wei1)
      notShown(a, Wei2)
      // Synthesis ran; both crafted claims are removed (UNSUPPORTED or CONFLICTING).
      assertEquals(h.llmClient.get.requests.map(_.stage), Vector("synthesis"))
      Seq("is " + Wei1, "Wei Wang has").foreach { t =>
        val c = removedWith(a, t)
        assert(
          c.status == VerificationStatus.UNSUPPORTED || c.status == VerificationStatus.CONFLICTING,
          c
        )
      }
    }
  }
