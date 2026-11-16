package scholarchain.core

import scholarchain.core.TestData.*
import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.validation.Validators
import scholarchain.core.wire.SchemaVersions

/** Phase 4 step 3d: mention-level contracts (AuthorPaperRecord, MentionTeam, MentionPairCandidate,
  * SourceAuthorProfile, WorkText, RejectRecord) and typed MatchCandidate endpoints (v3).
  */
class MentionContractsSuite extends munit.FunSuite:

  private def hasField(es: Vector[ValidationError], field: String): Boolean = es.exists {
    case InvalidField(f, _) => f == field
    case _                  => false
  }

  // ---- samples ------------------------------------------------------------------------------

  test("every mention-level sample record is valid") {
    val results = Map(
      "matchCandidate" -> Validators.matchCandidate(matchCandidate),
      "mentionMatchCandidate" -> Validators.matchCandidate(mentionMatchCandidate),
      "profileMatchCandidate" -> Validators.matchCandidate(profileMatchCandidate),
      "authorPaper" -> Validators.authorPaper(authorPaper),
      "mentionTeam" -> Validators.mentionTeam(mentionTeam),
      "mentionPair" -> Validators.mentionPairCandidate(mentionPair),
      "orcidProfile" -> Validators.sourceAuthorProfile(orcidProfile),
      "openAlexProfile" -> Validators.sourceAuthorProfile(openAlexProfile),
      "workText" -> Validators.workText(workText),
      "reject" -> Validators.reject(reject)
    )
    results.foreach((name, es) => assertEquals(es, Vector.empty, s"$name: ${es.map(_.message)}"))
  }

  // ---- stable IDs ---------------------------------------------------------------------------

  test("new stable ID formulas match their independently computed golden values") {
    assertEquals(MentionId.of(SourceType.DBLP, DblpKey2024, 0), Mention2024_0)
    assertEquals(SourceAuthorProfileId.of(SourceType.ORCID, OrcidId), Right(ProfileOrcid))
    assertEquals(
      SourceAuthorProfileId.of(SourceType.OPENALEX, OpenAlexAuthor),
      Right(ProfileOpenAlex)
    )
    assertEquals(TextHash.of(AbstractText), AbstractHash)
    assertEquals(
      WorkTextId
        .of(WorkDoi, WorkTextType.ABSTRACT, SourceType.OPENALEX, OpenAlexWorkRecord, AbstractHash),
      WorkTextIdValue
    )
    assertEquals(TextHash.of(RejectRaw), RejectRawHash)
  }

  test("source author profile ID normalizes its input and depends on the source type") {
    assertEquals(
      SourceAuthorProfileId.of(SourceType.ORCID, "https://orcid.org/0000-0002-1825-0097"),
      Right(ProfileOrcid)
    )
    assertEquals(
      SourceAuthorProfileId.of(SourceType.ORCID, "orcid:0000-0002-1825-0097"),
      Right(ProfileOrcid)
    )
    assertEquals(
      SourceAuthorProfileId.of(SourceType.OPENALEX, "https://openalex.org/a5023888391"),
      Right(ProfileOpenAlex)
    )
    assert(SourceAuthorProfileId.of(SourceType.ORCID, "0000-0002-1825-0098").isLeft)
    assert(SourceAuthorProfileId.of(SourceType.OPENALEX, "W1").isLeft)
    assertEquals(
      SourceAuthorProfileId.of(SourceType.DBLP, "homepages/example/1"),
      Left(InvalidField("sourceType", "DBLP author records are not source author profiles"))
    )
    assert(SourceAuthorProfileId.of(SourceType.CROSSREF, OrcidId).isLeft)
    // A profile ID never collides with a researcher ID form.
    assert(!IdFormats.isResearcherId(ProfileOrcid))
  }

  test("work text ID is content-addressed: any input change gives a new ID") {
    val base =
      WorkTextId.of(
        WorkDoi,
        WorkTextType.ABSTRACT,
        SourceType.OPENALEX,
        OpenAlexWorkRecord,
        AbstractHash
      )
    assertNotEquals(
      WorkTextId
        .of(WorkDoi, WorkTextType.ABSTRACT, SourceType.OPENALEX, OpenAlexWorkRecord, ExcerptHash),
      base
    )
    assertNotEquals(
      WorkTextId
        .of(WorkDoi, WorkTextType.ABSTRACT, SourceType.CROSSREF, OpenAlexWorkRecord, AbstractHash),
      base
    )
    assertNotEquals(
      WorkTextId.of(
        WorkDblp2024,
        WorkTextType.ABSTRACT,
        SourceType.OPENALEX,
        OpenAlexWorkRecord,
        AbstractHash
      ),
      base
    )
  }

  // ---- MentionPairCandidate -----------------------------------------------------------------

  test("mention pairs: canonical order is required and self-pairs are rejected") {
    assert(Mention2 < Mention1)
    val swapped =
      mentionPair.copy(mentionA = Mention1, positionA = 1, mentionB = Mention2, positionB = 2)
    assertEquals(
      Validators.mentionPairCandidate(swapped),
      Vector(NonCanonicalPairOrder("mentionA/mentionB", Mention1, Mention2))
    )
    val self = mentionPair.copy(mentionB = Mention2, positionB = 2)
    val es = Validators.mentionPairCandidate(self)
    assert(es.contains(SelfPair("mentionA/mentionB", Mention2)), es)
    assert(es.contains(InvalidField("positionA/positionB", "must differ")), es)
  }

  test("mention pairs: positions must belong to their mentions and lie inside the team") {
    // Positions swapped relative to the mentions: each mention ID no longer matches its position.
    val wrong = mentionPair.copy(positionA = 1, positionB = 2)
    val es = Validators.mentionPairCandidate(wrong)
    assert(es.contains(StableIdMismatch("mentionA", Mention2, Mention1)), es)
    assert(es.contains(StableIdMismatch("mentionB", Mention1, Mention2)), es)
    assert(hasField(Validators.mentionPairCandidate(mentionPair.copy(positionA = 3)), "positionA"))
    assert(hasField(Validators.mentionPairCandidate(mentionPair.copy(positionB = -1)), "positionB"))
    assert(hasField(Validators.mentionPairCandidate(mentionPair.copy(teamSize = 1)), "teamSize"))
  }

  test("mention pairs: malformed IDs, bad year, and missing or multi-source provenance") {
    val bad = Validators.mentionPairCandidate(mentionPair.copy(mentionA = "sc:mention:XYZ"))
    assert(bad.contains(MalformedStableId("mentionA", "sc:mention:XYZ", "mention ID")), bad)
    assert(
      Validators
        .mentionPairCandidate(mentionPair.copy(workId = "doi:bad"))
        .contains(MalformedStableId("workId", "doi:bad", "work ID"))
    )
    assert(hasField(Validators.mentionPairCandidate(mentionPair.copy(year = Some(23))), "year"))
    assert(
      Validators
        .mentionPairCandidate(mentionPair.copy(provenance = null))
        .contains(MissingProvenance("MentionPairCandidate"))
    )
    val extra = SourceRef(SourceType.OPENALEX, "W1", Snapshot)
    val two = mentionPair.copy(provenance =
      mentionPair.provenance.copy(sources =
        SourceRef.canonical(mentionPair.provenance.sources :+ extra)
      )
    )
    assert(
      Validators
        .mentionPairCandidate(two)
        .contains(
          InvalidField(
            "provenance.sources",
            "a MentionPairCandidate is read from exactly one source record"
          )
        )
    )
  }

  test("mention pairs: mention IDs must come from the provenance work source record") {
    val other = mentionPair.copy(provenance =
      mentionPair.provenance.copy(sources =
        Vector(SourceRef(SourceType.DBLP, DblpKey2024, Snapshot))
      )
    )
    val es = Validators.mentionPairCandidate(other)
    assert(
      es.contains(
        StableIdMismatch("mentionA", Mention2, MentionId.of(SourceType.DBLP, DblpKey2024, 2))
      ),
      es
    )
  }

  // ---- AuthorPaperRecord --------------------------------------------------------------------

  test("author-paper records: mention ID, position, names, ORCID, and team size are checked") {
    assert(
      Validators
        .authorPaper(authorPaper.copy(authorPosition = 2))
        .contains(StableIdMismatch("mentionId", Mention1, Mention2))
    )
    val beyond = Validators.authorPaper(authorPaper.copy(authorPosition = 3))
    assert(beyond.contains(InvalidField("authorPosition", "must be < teamSize")), beyond)
    assert(Validators.authorPaper(authorPaper.copy(rawName = " ")).contains(BlankField("rawName")))
    assert(
      Validators
        .authorPaper(authorPaper.copy(normalizedName = ""))
        .contains(BlankField("normalizedName"))
    )
    val badOrcid = "0000-0002-1825-0098"
    assert(
      Validators
        .authorPaper(authorPaper.copy(orcid = Some(badOrcid)))
        .contains(MalformedStableId("orcid", badOrcid, "ORCID iD with a valid check character"))
    )
    assertEquals(
      Validators.authorPaper(
        authorPaper.copy(mentionId = Mention0, authorPosition = 0, orcid = Some(OrcidId))
      ),
      Vector.empty
    )
    assert(
      Validators
        .authorPaper(authorPaper.copy(provenance = null))
        .contains(MissingProvenance("AuthorPaperRecord"))
    )
    assert(hasField(Validators.authorPaper(authorPaper.copy(teamSize = 0)), "teamSize"))
  }

  test("author-paper records reject an unsupported schema version") {
    val v = "author-paper-v0"
    val es = Validators.authorPaper(
      authorPaper.copy(
        schemaVersion = v,
        provenance = authorPaper.provenance.copy(schemaVersion = v)
      )
    )
    assert(
      es.contains(
        UnsupportedSchemaVersion("AuthorPaperRecord", v, Set(SchemaVersions.AuthorPaper))
      ),
      es
    )
  }

  // ---- MentionTeam --------------------------------------------------------------------------

  test("mention teams: order is preserved, positions map to mentions, team size matches") {
    val reordered =
      Validators.mentionTeam(mentionTeam.copy(mentionIds = Vector(Mention1, Mention0, Mention2)))
    assert(reordered.contains(StableIdMismatch("mentionIds[0]", Mention1, Mention0)), reordered)
    assert(reordered.contains(StableIdMismatch("mentionIds[1]", Mention0, Mention1)), reordered)
    val sorted = mentionTeam.mentionIds.sorted
    assertNotEquals(sorted, mentionTeam.mentionIds)
    assert(Validators.mentionTeam(mentionTeam.copy(mentionIds = sorted)).nonEmpty)
    assert(
      Validators
        .mentionTeam(mentionTeam.copy(teamSize = 4))
        .contains(InvalidField("teamSize", "must equal the number of mentionIds"))
    )
    val dup =
      Validators.mentionTeam(mentionTeam.copy(mentionIds = Vector(Mention0, Mention0, Mention2)))
    assert(dup.contains(InvalidField("mentionIds", "duplicate mentionId")), dup)
    val empty = Validators.mentionTeam(mentionTeam.copy(mentionIds = Vector.empty, teamSize = 0))
    assert(empty.contains(InvalidField("teamSize", "must be >= 1")), empty)
  }

  test("mention teams: same written name at two positions gives two distinct mentions") {
    // Mention IDs depend on position, not on the name, so namesakes on one work stay distinct.
    val a = MentionId.of(SourceType.DBLP, DblpKey, 0)
    val b = MentionId.of(SourceType.DBLP, DblpKey, 1)
    assertNotEquals(a, b)
    val pairOfNamesakes = authorPaper.copy(mentionId = Mention0, authorPosition = 0)
    assertEquals(
      Validators.authorPaper(pairOfNamesakes.copy(rawName = "Example Author One")),
      Vector.empty
    )
    assertEquals(Validators.authorPaper(authorPaper), Vector.empty)
    val single = mentionTeam.copy(mentionIds = Vector(Mention0), teamSize = 1)
    assertEquals(Validators.mentionTeam(single), Vector.empty)
  }

  // ---- MatchCandidate v3 --------------------------------------------------------------------

  test("match candidates: typed references fix the endpoint ID form") {
    val badMention = profileMatchCandidate.copy(sourceId = R1)
    assert(
      Validators
        .matchCandidate(badMention)
        .contains(MalformedStableId("sourceId", R1, "mention ID"))
    )
    val badProfile = profileMatchCandidate.copy(targetId = R1)
    assert(
      Validators
        .matchCandidate(badProfile)
        .contains(MalformedStableId("targetId", R1, "source author profile ID"))
    )
    val researcherAsMention = matchCandidate.copy(targetKind = MatchRefKind.MENTION)
    assert(
      Validators
        .matchCandidate(researcherAsMention)
        .contains(MalformedStableId("targetId", R1, "mention ID"))
    )
  }

  test("match candidates: endpoint kinds must fit the entity kind") {
    val es = Validators.matchCandidate(
      mentionMatchCandidate.copy(entityKind = MatchEntityKind.WORK)
    )
    assert(hasField(es, "sourceKind") && hasField(es, "targetKind"), es)
    val sourceRecordTarget = Validators.matchCandidate(
      matchCandidate.copy(targetKind = MatchRefKind.SOURCE_RECORD)
    )
    assert(hasField(sourceRecordTarget, "targetKind"), sourceRecordTarget)
    val workCandidate = MatchCandidate(
      SchemaVersions.MatchCandidate,
      MatchEntityKind.WORK,
      MatchRefKind.SOURCE_RECORD,
      "dblp-record:" + DblpKey,
      MatchRefKind.WORK,
      WorkDoi,
      "WD|10.5555/scholarchain.test.0001",
      "mf-v2",
      Map.empty,
      Some(1.0),
      prov(SchemaVersions.MatchCandidate, Some("er-v1"))
    )
    assertEquals(Validators.matchCandidate(workCandidate), Vector.empty)
  }

  test("match candidates: mention-to-mention pairs are canonical; self-pairs are rejected") {
    val swapped = mentionMatchCandidate.copy(sourceId = Mention2024_0, targetId = Mention0)
    assertEquals(
      Validators.matchCandidate(swapped),
      Vector(NonCanonicalPairOrder("sourceId/targetId", Mention2024_0, Mention0))
    )
    val self = mentionMatchCandidate.copy(targetId = Mention0)
    assertEquals(Validators.matchCandidate(self), Vector(SelfPair("sourceId/targetId", Mention0)))
    // Directed kinds (mention to researcher) are not canonicalized.
    assert(R1 < Mention0)
    assertEquals(Validators.matchCandidate(matchCandidate), Vector.empty)
  }

  test("match candidates: v1, v2, and v3 schema versions are rejected") {
    Vector("match-candidate-v1", "match-candidate-v2", "match-candidate-v3").foreach { v =>
      val es = Validators.matchCandidate(
        matchCandidate.copy(
          schemaVersion = v,
          provenance = matchCandidate.provenance.copy(schemaVersion = v)
        )
      )
      assert(
        es.contains(UnsupportedSchemaVersion("MatchCandidate", v, Set("match-candidate-v4"))),
        es
      )
    }
  }

  // ---- MatchCandidate v4: feature set version and optional score (Phase 5) ------------------

  test("match candidates: a missing score (None) is valid and distinct from a measured zero") {
    assertEquals(Validators.matchCandidate(unscoredMatchCandidate), Vector.empty)
    val zero = unscoredMatchCandidate.copy(score = Some(0.0))
    assertEquals(Validators.matchCandidate(zero), Vector.empty)
    assertNotEquals(zero, unscoredMatchCandidate)
  }

  test("match candidates: a present score must be in [0, 1]") {
    Vector(-0.01, 1.01, Double.NaN, Double.PositiveInfinity).foreach { s =>
      val es = Validators.matchCandidate(mentionMatchCandidate.copy(score = Some(s)))
      assert(es.size == 1 && es.head.message.startsWith("score: confidence"), s"$s: $es")
    }
    Vector(0.0, 1.0).foreach { s =>
      assertEquals(Validators.matchCandidate(mentionMatchCandidate.copy(score = Some(s))), Vector())
    }
  }

  test("match candidates: the feature set version is required and is a version token") {
    Vector("", " ", "MF-V2", "mf v2", "-mf", "mf-v2\n").foreach { v =>
      val es = Validators.matchCandidate(mentionMatchCandidate.copy(featureSetVersion = v))
      assert(
        es.size == 1 && es.head.message.startsWith("featureSetVersion: "),
        s"'$v': $es"
      )
    }
    assertEquals(
      Validators.matchCandidate(mentionMatchCandidate.copy(featureSetVersion = "mf-v3.1")),
      Vector.empty
    )
  }

  test("match candidates: provenance.modelVersion is independent of the feature set version") {
    val withModel = mentionMatchCandidate.copy(
      provenance = mentionMatchCandidate.provenance.copy(modelVersion = Some("qwen2.5:3b"))
    )
    assertEquals(Validators.matchCandidate(withModel), Vector.empty)
    assertEquals(withModel.featureSetVersion, "mf-v2")
  }

  // ---- SourceAuthorProfile ------------------------------------------------------------------

  test("profiles: profile ID must be computed from source type and normalized source author ID") {
    val other = "sc:source-author-profile:" + "0" * 64
    assert(
      Validators
        .sourceAuthorProfile(orcidProfile.copy(profileId = other))
        .contains(StableIdMismatch("profileId", other, ProfileOrcid))
    )
    assert(
      Validators
        .sourceAuthorProfile(orcidProfile.copy(profileId = "profile-1"))
        .contains(MalformedStableId("profileId", "profile-1", "source author profile ID"))
    )
    val unnormalized = orcidProfile.copy(sourceAuthorId = "https://orcid.org/" + OrcidId)
    assert(
      Validators
        .sourceAuthorProfile(unnormalized)
        .contains(InvalidField("sourceAuthorId", s"must be in normalized form ('$OrcidId')"))
    )
  }

  test("profiles: only ORCID and OpenAlex sources; source type matches provenance") {
    val dblp = orcidProfile.copy(
      sourceType = SourceType.DBLP,
      provenance = orcidProfile.provenance.copy(sources =
        Vector(SourceRef(SourceType.DBLP, OrcidId, Snapshot))
      )
    )
    assert(
      Validators
        .sourceAuthorProfile(dblp)
        .contains(InvalidField("sourceType", "DBLP author records are not source author profiles"))
    )
    val mismatch = orcidProfile.copy(provenance =
      orcidProfile.provenance.copy(sources =
        Vector(SourceRef(SourceType.OPENALEX, OrcidId, Snapshot))
      )
    )
    assert(
      Validators
        .sourceAuthorProfile(mismatch)
        .contains(InvalidField("sourceType", "must equal provenance.sources[0].dataset"))
    )
  }

  test("profiles: self-identifier, names, affiliations, and external IDs are checked") {
    assert(hasField(Validators.sourceAuthorProfile(orcidProfile.copy(orcid = None)), "orcid"))
    assert(
      hasField(
        Validators.sourceAuthorProfile(openAlexProfile.copy(openAlexAuthorId = None)),
        "openAlexAuthorId"
      )
    )
    assert(
      Validators
        .sourceAuthorProfile(
          openAlexProfile.copy(openAlexAuthorId = Some("https://openalex.org/A1"))
        )
        .exists(_.isInstanceOf[MalformedStableId])
    )
    assert(
      Validators
        .sourceAuthorProfile(orcidProfile.copy(displayName = Some(" ")))
        .contains(BlankField("displayName"))
    )
    assert(
      hasField(
        Validators.sourceAuthorProfile(orcidProfile.copy(nameVariants = Vector("A", "A"))),
        "nameVariants"
      )
    )
    val badYears = orcidProfile.affiliations(1).copy(startYear = Some(2014), endYear = Some(2013))
    assert(
      Validators
        .sourceAuthorProfile(orcidProfile.copy(affiliations = Vector(badYears)))
        .contains(InvalidTimeWindow("affiliations[0].startYear/endYear", 2014, 2013))
    )
    val blankOrg = orcidProfile.affiliations(0).copy(organizationName = "")
    assert(
      Validators
        .sourceAuthorProfile(orcidProfile.copy(affiliations = Vector(blankOrg)))
        .contains(BlankField("affiliations[0].organizationName"))
    )
    val unordered = Vector(ExternalId("Scopus Author ID", "2"), ExternalId("ResearcherID", "1"))
    assert(
      hasField(
        Validators.sourceAuthorProfile(orcidProfile.copy(externalIds = unordered)),
        "externalIds"
      )
    )
    assertEquals(
      Validators.sourceAuthorProfile(
        orcidProfile.copy(externalIds = ExternalId.canonical(unordered))
      ),
      Vector.empty
    )
    assert(
      Validators
        .sourceAuthorProfile(orcidProfile.copy(provenance = null))
        .contains(MissingProvenance("SourceAuthorProfile"))
    )
  }

  // ---- WorkText -----------------------------------------------------------------------------

  test("work text: hash, ID, source fields, and reuse basis are checked") {
    val changed = Validators.workText(workText.copy(text = "changed text"))
    assert(changed.contains(InvalidField("textHash", "must equal TextHash.of(text)")), changed)
    val other = "sc:work-text:" + "0" * 64
    assert(
      Validators
        .workText(workText.copy(workTextId = other))
        .contains(StableIdMismatch("workTextId", other, WorkTextIdValue))
    )
    assert(Validators.workText(workText.copy(reuseBasis = " ")).contains(BlankField("reuseBasis")))
    assert(Validators.workText(workText.copy(text = "")).contains(BlankField("text")))
    val wrongSource = Validators.workText(workText.copy(sourceRecordId = "W2"))
    assert(
      wrongSource.contains(
        InvalidField("sourceRecordId", "must equal provenance.sources[0].sourceRecordId")
      ),
      wrongSource
    )
    assert(
      Validators
        .workText(workText.copy(sourceType = SourceType.CROSSREF))
        .contains(InvalidField("sourceType", "must equal provenance.sources[0].dataset"))
    )
    assert(
      Validators.workText(workText.copy(provenance = null)).contains(MissingProvenance("WorkText"))
    )
  }

  // ---- RejectRecord -------------------------------------------------------------------------

  test("rejects: a source reference by key or by byte offset is required") {
    val none = reject.copy(sourceRecordKey = None, inputName = None, byteOffset = None)
    assert(hasField(Validators.reject(none), "sourceRecordKey/byteOffset"))
    assertEquals(Validators.reject(reject.copy(inputName = None, byteOffset = None)), Vector.empty)
    assertEquals(Validators.reject(reject.copy(sourceRecordKey = None)), Vector.empty)
    assert(
      Validators
        .reject(reject.copy(inputName = None))
        .contains(InvalidField("inputName", "required with byteOffset"))
    )
    assert(
      Validators
        .reject(reject.copy(byteOffset = Some(-1L)))
        .contains(InvalidField("byteOffset", "must be >= 0"))
    )
  }

  test("rejects: detail and excerpt are bounded; no payload beyond the bounded excerpt") {
    val maxDetail = "d" * RejectRecord.MaxDetailLength
    assertEquals(Validators.reject(reject.copy(detail = maxDetail)), Vector.empty)
    assert(hasField(Validators.reject(reject.copy(detail = maxDetail + "d")), "detail"))
    assert(Validators.reject(reject.copy(detail = " ")).contains(BlankField("detail")))
    val maxExcerpt = "e" * RejectRecord.MaxExcerptLength
    assertEquals(Validators.reject(reject.copy(excerpt = Some(maxExcerpt))), Vector.empty)
    assert(hasField(Validators.reject(reject.copy(excerpt = Some(maxExcerpt + "e"))), "excerpt"))
  }

  test("rejects: run ID, snapshot, stage ID, raw hash, and schema version are checked") {
    assert(
      Validators
        .reject(reject.copy(runId = "run-1"))
        .contains(MalformedStableId("runId", "run-1", "run ID"))
    )
    assert(Validators.reject(reject.copy(snapshot = "")).contains(BlankField("snapshot")))
    assert(
      Validators
        .reject(reject.copy(stageId = "J01 dblp"))
        .contains(MalformedStableId("stageId", "J01 dblp", "token ID"))
    )
    assert(
      Validators
        .reject(reject.copy(rawHash = Some("abc")))
        .contains(MalformedStableId("rawHash", "abc", "text hash"))
    )
    assert(
      Validators
        .reject(reject.copy(schemaVersion = "reject-v0"))
        .contains(UnsupportedSchemaVersion("RejectRecord", "reject-v0", Set("reject-v1")))
    )
  }

  test("rejects: every reason code serializes to its own distinct name") {
    val names = RejectReason.values.toVector.map(r => upickle.default.write(r))
    assertEquals(names.distinct.size, RejectReason.values.length)
    assert(names.contains("\"CONTRACT_VALIDATION_FAILED\""), names)
  }
