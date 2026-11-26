package scholarchain.core

import scholarchain.core.TestData.*
import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.storage.*
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*

/** neptune-load-v2, name-key-v1, and the Phase 7 stable IDs. Golden values marked GOLDEN come from
  * the independent implementation in modules/core/src/test/resources/golden/ids.py.
  */
class NeptuneLoadContractSuite extends munit.FunSuite:

  // GOLDEN
  private val MetricsNode =
    "sc:researcher-metrics:436aa473d6a7861892796740766c03dadd4a7388d273f390966425cc27e46d28"
  private val AuthoredRel =
    "sc:neptune-rel:b1aecda439f69c84f0045c296e95162090cc53f23838a358e60557512298a63b"
  private val HasMetricsRel =
    "sc:neptune-rel:a006ebf9ce0e7e111abc7730f67cd32b0fa5d6fe11d3f97207674c4f4f2cce68"
  private val PublishedInRel =
    "sc:neptune-rel:3c3f4fef75ba04145aa8cbd550c61a5f3235922b9848d671d2f91e4b4f44320d"
  private val VectorKeyValue =
    "sc:vector:8c9ba3544fbf21533191e71e472866f2a60a0ebaa3112dca8b1f53ce2115a1f1"

  private def ok[A](e: Either[Vector[ValidationError], A]): A =
    e.fold(es => fail(es.map(_.message).mkString("; ")), identity)

  // ---- stable IDs ---------------------------------------------------------------------------------

  test("Phase 7 ID formulas match their independently computed golden values") {
    assertEquals(ResearcherMetricsNodeId.of(R1, WindowId), Right(MetricsNode))
    assertEquals(
      NeptuneRelationshipId.of("AUTHORED", R1, WorkDoi, Some(Mention0)),
      Right(AuthoredRel)
    )
    assertEquals(
      NeptuneRelationshipId.of("HAS_METRICS", R1, MetricsNode, None),
      Right(HasMetricsRel)
    )
    assertEquals(
      NeptuneRelationshipId.of("PUBLISHED_IN", WorkDoi, "dblp-venue:conf/example", None),
      Right(PublishedInRel)
    )
    assertEquals(
      VectorKey.of("researcher-profile", R1, WindowId, "test-embedding-v1", ExcerptHash),
      Right(VectorKeyValue)
    )
    assert(IdFormats.ResearcherMetricsNodeIdForm.matches(MetricsNode))
    assert(IdFormats.NeptuneRelationshipIdForm.matches(AuthoredRel))
    assert(IdFormats.VectorKeyForm.matches(VectorKeyValue))
  }

  test("Phase 7 IDs are deterministic, directional, and reject malformed input") {
    assertEquals(ResearcherMetricsNodeId.of(R1, WindowId), ResearcherMetricsNodeId.of(R1, WindowId))
    assertNotEquals(ResearcherMetricsNodeId.of(R1, "all-years"), Right(MetricsNode))
    assert(ResearcherMetricsNodeId.of("not-a-researcher", WindowId).isLeft)
    assert(ResearcherMetricsNodeId.of(R1, "All Years").isLeft)
    // Direction and discriminator change the relationship ID.
    assertNotEquals(
      NeptuneRelationshipId.of("AUTHORED", WorkDoi, R1, Some(Mention0)),
      Right(AuthoredRel)
    )
    assertNotEquals(
      NeptuneRelationshipId.of("AUTHORED", R1, WorkDoi, Some(Mention1)),
      Right(AuthoredRel)
    )
    assertNotEquals(NeptuneRelationshipId.of("AUTHORED", R1, WorkDoi, None), Right(AuthoredRel))
    assertEquals(
      NeptuneRelationshipId.of("AUTHORED", R1, R1, None),
      Left(SelfPair("startId/endId", R1))
    )
    assert(NeptuneRelationshipId.of("authored", R1, WorkDoi, None).isLeft)
    assert(NeptuneRelationshipId.of("AUTHORED", R1, WorkDoi, Some(" ")).isLeft)
    // A vector key changes with the text or the model: one key never names two texts.
    assertNotEquals(
      VectorKey.of("researcher-profile", R1, WindowId, "test-embedding-v1", AbstractHash),
      Right(VectorKeyValue)
    )
    assertNotEquals(
      VectorKey.of("researcher-profile", R1, WindowId, "test-embedding-v2", ExcerptHash),
      Right(VectorKeyValue)
    )
    assert(VectorKey.of("researcher-profile", R1, WindowId, "m", "sha256:xyz").isLeft)
  }

  // ---- name keys ------------------------------------------------------------------------------------

  test(
    "NameKey.normalize: accented, hyphenated, suffixed, and full-width names (golden from ids.py)"
  ) {
    val cases = Vector(
      "Wei Wang 0001" -> "wei wang",
      "Wei Wang" -> "wei wang",
      "José García-Márquez" -> "jose garcia marquez",
      "Jean-Pierre O'Brien" -> "jean pierre obrien",
      "Søren Kierkegaard" -> "soren kierkegaard",
      "Łukasz Żuk" -> "lukasz zuk",
      "  Müller,   Hans " -> "muller hans",
      "Ｗｅｉ　Ｗａｎｇ" -> "wei wang",
      "A;B" -> "a b",
      "İsmail Yılmaz" -> "ismail yilmaz",
      "Wei Wang 001" -> "wei wang 001",
      "Wei 0001 Wang" -> "wei 0001 wang",
      "0001" -> "0001",
      "---" -> "",
      "Zoë​Smith" -> "zoesmith",
      "Æsir Straße" -> "aesir strasse",
      "Dvořák, Antonín 0042" -> "dvorak antonin"
    )
    cases.foreach((in, expected) => assertEquals(NameKey.normalize(in), expected, in))
    assertEquals(NameKey.normalize(null), "")
    // A homonym-suffixed DBLP name and the plain name share one key.
    assertEquals(
      NameKey.keysOf(Vector("Wei Wang 0001", "Wei Wang", "WEI WANG")),
      Vector("wei wang")
    )
  }

  test("NameKey output holds only letters, digits, and single spaces: never ';' or '\"'") {
    val hostile = Vector(
      "a;b;c",
      "\"Quoted\" Name",
      "Tab\tName\nNewline\r",
      "x\u0000y",
      "Ｍａｒｉａ；Ｓｍｉｔｈ",
      "Ångström ½ ²",
      "名前 漢字",
      "  ",
      "‍‍"
    )
    hostile.foreach { in =>
      val k = NameKey.normalize(in)
      assert(!k.contains(";") && !k.contains("\""), s"$in -> $k")
      assert(k.matches("[\\p{L}\\p{Nd}]+( [\\p{L}\\p{Nd}]+)*|"), s"$in -> '$k'")
      assertEquals(k, k.toLowerCase(java.util.Locale.ROOT), in)
    }
  }

  // ---- headers and typing rule --------------------------------------------------------------------

  test("node and relationship headers are frozen (neptune-load-v2)") {
    import NeptuneLoadContract.{nodeHeader, relHeader}
    assertEquals(NeptuneLoadContract.Version, "neptune-load-v2")
    assertEquals(
      nodeHeader(NeptuneLabel.Researcher),
      Vector(
        ":ID",
        ":LABEL",
        "displayName:String",
        "dblpPersonNames:String",
        "nameKeys:String",
        "externalIds:String",
        "mergeStatus:String",
        "identityStatus:String",
        "identityConfidence:Double",
        "graphRunId:String"
      )
    )
    assertEquals(
      nodeHeader(NeptuneLabel.Work),
      Vector(
        ":ID",
        ":LABEL",
        "title:String",
        "year:Int",
        "venueId:String",
        "doi:String",
        "dblpKey:String"
      )
    )
    assertEquals(
      nodeHeader(NeptuneLabel.Venue),
      Vector(":ID", ":LABEL", "name:String", "venueType:String", "issns:String")
    )
    assertEquals(
      nodeHeader(NeptuneLabel.Topic),
      Vector(":ID", ":LABEL", "name:String", "parentTopicId:String")
    )
    assertEquals(
      nodeHeader(NeptuneLabel.Institution),
      Vector(":ID", ":LABEL", "name:String", "rorId:String", "countryCode:String")
    )
    assertEquals(
      nodeHeader(NeptuneLabel.ResearcherMetrics),
      Vector(
        ":ID",
        ":LABEL",
        "researcherId:String",
        "windowId:String",
        "windowStartYear:Int",
        "windowEndYear:Int",
        "publicationCount:Long",
        "distinctCoauthorCount:Long",
        "totalCoauthorOccurrences:Long",
        "averageCoauthorsPerPaper:Double",
        "maximumCoauthorsOnOnePaper:Long",
        "maximumTeamWorkIds:String",
        "maximumTeamWorkCount:Long",
        "weightedDegree:Long",
        "componentId:String",
        "componentSize:Long",
        "inLargestComponent:Bool",
        "communityId:String",
        "communitySize:Long",
        "approximateBetweenness:Double",
        "crossCommunityDegree:Long",
        "distinctOtherCommunityCount:Long",
        "participationCoefficient:Double",
        "bridgeScore:Double",
        "coreness:Int",
        "graphRunId:String"
      )
    )
    val relPrefix = Vector(":ID", ":START_ID", ":END_ID", ":TYPE")
    assertEquals(
      relHeader(NeptuneRelType.AUTHORED),
      relPrefix ++ Vector(
        "authorPosition:Int",
        "mentionId:String",
        "matchConfidence:Double",
        "matchOutcome:String"
      )
    )
    assertEquals(
      relHeader(NeptuneRelType.COAUTHORED_WITH),
      relPrefix ++ Vector(
        "windowId:String",
        "jointPublicationCount:Long",
        "firstCollaborationYear:Int",
        "lastCollaborationYear:Int",
        "representativeWorkIds:String",
        "supportRowCount:Long"
      )
    )
    assertEquals(relHeader(NeptuneRelType.HAS_METRICS), relPrefix :+ "windowId:String")
    Vector(NeptuneRelType.PUBLISHED_IN, NeptuneRelType.HAS_TOPIC, NeptuneRelType.AFFILIATED_WITH)
      .foreach(t => assertEquals(relHeader(t), relPrefix, t.toString))
    assertEquals(
      NeptuneRelType.values.map(t => (t.toString, t.start, t.end)).toVector,
      Vector(
        ("AUTHORED", NeptuneLabel.Researcher, NeptuneLabel.Work),
        ("COAUTHORED_WITH", NeptuneLabel.Researcher, NeptuneLabel.Researcher),
        ("HAS_METRICS", NeptuneLabel.Researcher, NeptuneLabel.ResearcherMetrics),
        ("PUBLISHED_IN", NeptuneLabel.Work, NeptuneLabel.Venue),
        ("HAS_TOPIC", NeptuneLabel.Work, NeptuneLabel.Topic),
        ("AFFILIATED_WITH", NeptuneLabel.Researcher, NeptuneLabel.Institution)
      )
    )
    assertEquals(
      NeptuneLoadContract.nodeHeaderLine(NeptuneLabel.Topic),
      ":ID,:LABEL,name:String,parentTopicId:String"
    )
  }

  test("openCypher typing rule: no header of any node or edge label has an array or other type") {
    // Window repair 05 (R1, R2): the openCypher bulk loader rejects array types ("Array is not
    // supported in opencypher in user header fieldnameKeys:String[]"). Every header type must be
    // one of the scalar openCypher types; system columns carry no type.
    val headers =
      NeptuneLabel.values.toVector.map(l => l.toString -> NeptuneLoadContract.nodeHeader(l)) ++
        NeptuneRelType.values.toVector.map(t => t.toString -> NeptuneLoadContract.relHeader(t))
    assertEquals(headers.size, NeptuneLabel.values.length + NeptuneRelType.values.length)
    val system = Set(":ID", ":LABEL", ":START_ID", ":END_ID", ":TYPE")
    headers.foreach { (element, header) =>
      header.foreach { h =>
        assert(!h.contains("[]"), s"$element header '$h' has an array type")
        if !system.contains(h) then
          val parts = h.split(':')
          assertEquals(parts.length, 2, s"$element header '$h' must be name:Type")
          assert(parts(0).nonEmpty, s"$element header '$h' has no name")
          assert(
            NeptuneLoadContract.OpenCypherScalarTypes.contains(parts(1)),
            s"$element header '$h' uses type '${parts(1)}', not a scalar openCypher type"
          )
      }
      assert(!NeptuneLoadContract.nodeHeaderLine(NeptuneLabel.Researcher).contains("[]"))
    }
    // The type enum itself has no array type, so no column can declare one.
    assertEquals(
      NeptuneType.values.map(_.csvName).toSet,
      NeptuneLoadContract.OpenCypherScalarTypes
    )
    assert(NeptuneType.values.forall(t => !t.csvName.contains("[]")))
    // nameKeys is a String column; a present value must be a valid name-key list string.
    assertEquals(
      NeptuneLoadContract.nodeColumns(NeptuneLabel.Researcher).find(_.name == "nameKeys"),
      Some(NeptuneColumn("nameKeys", NeptuneType.STRING, required = false))
    )
    val researcher = ok(NeptuneLoadContract.researcherNode(canonicalResearcher))
    Vector("a;;b", ";a", "a;", ";").foreach { bad =>
      val row = researcher.copy(values = researcher.values.updated(2, Some(NeptuneValue.Str(bad))))
      assert(
        NeptuneLoadContract.validate(row).exists(_.message.contains("empty element")),
        s"nameKeys '$bad' must be refused"
      )
    }
    val two = researcher.copy(values =
      researcher.values.updated(2, Some(NeptuneValue.Str("j carberry;josiah carberry")))
    )
    assertEquals(NeptuneLoadContract.validate(two), Vector.empty)
    // A list-like value in any other String column is just a string (no list check there).
    val w = ok(NeptuneLoadContract.workNode(work))
    val semiTitle = w.copy(values = w.values.updated(0, Some(NeptuneValue.Str("a;;b"))))
    assertEquals(NeptuneLoadContract.validate(semiTitle), Vector.empty)
  }

  test("name-key list string: encode/decode round trip and refusals") {
    import NameKey.{decodeList, encodeList}
    assertEquals(NameKey.ListDelimiter, ";")
    assertEquals(NeptuneLoadContract.NameKeysDelimiter, ";")
    val lists = Vector(
      Vector("josiah carberry"),
      Vector("j carberry", "josiah carberry"),
      NameKey.keysOf(Vector("Wei Wang 0001", "Wéi Wang", "W. Wang", "名前 漢字", "Ｍａｒｉａ；Ｓｍｉｔｈ")),
      NameKey.keysOf(Vector("a;b;c", "\"Quoted\" Name", "O'Brien, Pat"))
    )
    lists.foreach { ks =>
      val encoded = encodeList(ks).fold(e => fail(e), identity)
      assertEquals(decodeList(encoded), Right(ks), encoded)
      assertEquals(encoded.count(_ == ';'), ks.size - 1, encoded)
    }
    assertEquals(
      encodeList(Vector("j carberry", "josiah carberry")),
      Right("j carberry;josiah carberry")
    )
    // Every name key, however hostile the source name, survives the round trip as one element.
    val hostile = Vector("a;b", "x;;y;", ";", "Ｍａｒｉａ；Ｓｍｉｔｈ", "Tab\tName;\n")
    val keys = NameKey.keysOf(hostile)
    assert(keys.nonEmpty)
    assertEquals(encodeList(keys).flatMap(decodeList), Right(keys))
    // Refusals: empty list (written as absent), empty element, element holding the delimiter.
    assert(encodeList(Vector.empty).isLeft)
    assert(encodeList(Vector("a", "")).isLeft)
    assert(encodeList(Vector("a;b")).isLeft)
    assert(encodeList(null).isLeft)
    Vector("", ";", "a;", ";a", "a;;b").foreach(t => assert(decodeList(t).isLeft, t))
    assert(decodeList(null).isLeft)
    // Exact-match semantics documented for lookups: the key "wei" is not in "wei wang".
    assertEquals(decodeList("wei wang;x").map(_.contains("wei")), Right(false))
  }

  // ---- rows from core records ---------------------------------------------------------------------

  private val GraphRunHex = GraphRunIdValue.stripPrefix("sc:run:")

  test("Researcher node: frozen line with JSON lists, nameKeys, merge and identity status") {
    val row = ok(NeptuneLoadContract.researcherNode(canonicalResearcher))
    assertEquals(row.id, R1) // the stable ID Spark wrote
    assertEquals(
      ok(NeptuneLoadContract.line(row)),
      "orcid:0000-0002-1825-0097,Researcher,Josiah Carberry," +
        "\"[\"\"Josiah Carberry\"\",\"\"Josiah Carberry 0001\"\"]\"," +
        "josiah carberry," +
        "\"[{\"\"idType\"\":\"\"OPENALEX\"\",\"\"value\"\":\"\"A5023888391\"\"}," +
        "{\"\"idType\"\":\"\"ORCID\"\",\"\"value\"\":\"\"0000-0002-1825-0097\"\"}]\"," +
        s"MERGED,UNRESOLVED,0.99,sc:run:$GraphRunHex"
    )
    // Phase 6 rulings: identity uncertainty reaches the store.
    val conflict =
      ok(NeptuneLoadContract.fields(ok(NeptuneLoadContract.researcherNode(idConflictResearcher))))
    val header = NeptuneLoadContract.nodeHeader(NeptuneLabel.Researcher)
    assertEquals(conflict(header.indexOf("mergeStatus:String")), "REJECTED_ID_CONFLICT")
    assertEquals(conflict(header.indexOf("identityStatus:String")), "ACCEPTED")
    assertEquals(conflict(header.indexOf("externalIds:String")), "[]")
    assertEquals(conflict(header.indexOf("nameKeys:String")), "example author two")
    // Several keys: one String field, keys joined by ';' in keysOf order.
    val multi = canonicalResearcher.copy(dblpPersonNames = Vector("Josiah Carberry", "J. Carberry"))
    val multiFields = ok(NeptuneLoadContract.fields(ok(NeptuneLoadContract.researcherNode(multi))))
    assertEquals(multiFields(header.indexOf("nameKeys:String")), "j carberry;josiah carberry")
    assertEquals(
      NameKey.decodeList(multiFields(header.indexOf("nameKeys:String"))),
      Right(NameKey.keysOf(multi.dblpPersonNames))
    )
    // Names without any letter or digit give no nameKeys: the property is absent (empty field).
    val noKeys = unmergedResearcher.copy(dblpPersonNames = Vector("---"))
    val noKeyFields = ok(NeptuneLoadContract.fields(ok(NeptuneLoadContract.researcherNode(noKeys))))
    assertEquals(noKeyFields(header.indexOf("nameKeys:String")), "")
  }

  test("Researcher node requires a researcher ID and a graph run ID") {
    val badId = NeptuneLoadContract.researcherNode(canonicalResearcher.copy(researcherId = "bob"))
    assert(badId.left.exists(_.exists(_.isInstanceOf[MalformedStableId])), badId)
    val badRun = NeptuneLoadContract.researcherNode(
      canonicalResearcher.copy(provenance = canonicalResearcher.provenance.copy(runId = "run-1"))
    )
    assert(badRun.left.exists(_.exists(_.message.contains("graphRunId"))), badRun)
  }

  test("Work node: frozen line, dblpKey only for DBLP works, absent values are empty fields") {
    val row = ok(NeptuneLoadContract.workNode(work))
    assertEquals(
      ok(NeptuneLoadContract.line(row)),
      "doi:10.5555/scholarchain.test.0001,Work,An Example Work for Contract Tests,2023," +
        "dblp-venue:conf/example,10.5555/scholarchain.test.0001,conf/example/Example2023"
    )
    val sparse = work.copy(source = SourceType.OPENALEX, year = None, venueId = None, doi = None)
    assertEquals(
      ok(NeptuneLoadContract.line(ok(NeptuneLoadContract.workNode(sparse)))),
      "doi:10.5555/scholarchain.test.0001,Work,An Example Work for Contract Tests,,,,"
    )
    assert(NeptuneLoadContract.workNode(work.copy(title = "  ")).isLeft)
  }

  test("hostile titles survive RFC 4180 quoting and parse back to the same values") {
    val titles = Vector(
      "Commas, everywhere, really",
      "Embedded \"double\" quotes and a trailing quote\"",
      "Line one\nline two\r\nline three",
      "Non-ASCII: Ünïcödé — 数据 — émoji 😀",
      "Back\\slash \\\" is not an escape",
      " leading and trailing spaces ",
      "\"",
      "a,\"b\",c\n"
    )
    val header = NeptuneLoadContract.nodeHeaderLine(NeptuneLabel.Work)
    titles.foreach { t =>
      val row = ok(NeptuneLoadContract.workNode(work.copy(title = t)))
      val fields = ok(NeptuneLoadContract.fields(row))
      val doc = header + Rfc4180.RecordTerminator + ok(NeptuneLoadContract.line(row)) +
        Rfc4180.RecordTerminator
      val parsed = Rfc4180.parse(doc).fold(e => fail(s"$t: $e"), identity)
      assertEquals(parsed, Vector(NeptuneLoadContract.nodeHeader(NeptuneLabel.Work), fields), t)
      assertEquals(parsed(1)(2), t)
    }
    // Quotes are doubled, never backslash-escaped.
    assertEquals(Rfc4180.formatField("say \"hi\""), "\"say \"\"hi\"\"\"")
    assertEquals(Rfc4180.formatField("plain"), "plain")
    assertEquals(Rfc4180.formatField(""), "")
  }

  test("the RFC 4180 reader is strict") {
    assertEquals(Rfc4180.parse("a,b\r\nc,d"), Right(Vector(Vector("a", "b"), Vector("c", "d"))))
    assertEquals(Rfc4180.parse("\"x\"\"y\",\n"), Right(Vector(Vector("x\"y", ""))))
    assertEquals(Rfc4180.parse(""), Right(Vector.empty))
    Vector("a\"b\n", "\"a\"b\n", "\"abc\n", "a\rb\n").foreach { bad =>
      assert(Rfc4180.parse(bad).isLeft, bad)
    }
  }

  test("COAUTHORED_WITH: edge ID, canonical endpoints, support pointer, representative works") {
    val row = ok(NeptuneLoadContract.coauthoredWith(coauthorEdge))
    assertEquals((row.id, row.startId, row.endId), (EdgeId, R1, R2))
    assertEquals(
      ok(NeptuneLoadContract.line(row)),
      s"$EdgeId,$R1,$R2,COAUTHORED_WITH,y2021-2025,2,2023,2024," +
        "\"[\"\"doi:10.5555/scholarchain.test.0001\"\",\"\"dblp:conf/example/Example2024\"\"]\",2"
    )
    val swapped = coauthorEdge.copy(researcherA = R2, researcherB = R1)
    assert(
      NeptuneLoadContract
        .coauthoredWith(swapped)
        .left
        .exists(_.exists(_.isInstanceOf[NonCanonicalPairOrder]))
    )
    assert(NeptuneLoadContract.coauthoredWith(coauthorEdge.copy(edgeId = "e1")).isLeft)
  }

  test("ResearcherMetrics node and HAS_METRICS: one node per researcher and window") {
    val node = ok(NeptuneLoadContract.researcherMetricsNode(metrics))
    assertEquals(node.id, MetricsNode)
    val fields = ok(NeptuneLoadContract.fields(node))
    val header = NeptuneLoadContract.nodeHeader(NeptuneLabel.ResearcherMetrics)
    assertEquals(fields.size, header.size)
    def at(h: String) = fields(header.indexOf(h))
    assertEquals(at("researcherId:String"), R1)
    assertEquals(at("windowStartYear:Int"), "2021")
    assertEquals(at("averageCoauthorsPerPaper:Double"), "2.0")
    assertEquals(at("maximumTeamWorkIds:String"), s"""["$WorkDblp2024","$WorkDoi"]""")
    assertEquals(at("inLargestComponent:Bool"), "true")
    assertEquals(at("approximateBetweenness:Double"), "") // None: property absent
    assertEquals(at("participationCoefficient:Double"), "0.5")
    assertEquals(at("graphRunId:String"), GraphRunIdValue)
    val rel = ok(NeptuneLoadContract.hasMetrics(metrics))
    assertEquals((rel.id, rel.startId, rel.endId), (HasMetricsRel, R1, MetricsNode))
    assertEquals(ok(NeptuneLoadContract.fields(rel)).last, WindowId)
  }

  test("AUTHORED, PUBLISHED_IN, HAS_TOPIC, AFFILIATED_WITH rows and IDs") {
    val authored = ok(NeptuneLoadContract.authored(authorship))
    assertEquals(
      ok(NeptuneLoadContract.line(authored)),
      s"$AuthoredRel,$R1,$WorkDoi,AUTHORED,0,$Mention0,0.99,ACCEPTED"
    )
    assert(NeptuneLoadContract.authored(authorship.copy(mentionId = "m-1")).isLeft)
    val published = NeptuneLoadContract.publishedIn(work).map(ok)
    assertEquals(
      published.map(r => (r.id, r.startId, r.endId)),
      Some((PublishedInRel, WorkDoi, "dblp-venue:conf/example"))
    )
    assertEquals(NeptuneLoadContract.publishedIn(work.copy(venueId = None)), None)
    val topics = NeptuneLoadContract.hasTopic(
      work.copy(topicIds = Vector("openalex:T1", "openalex:T1", "openalex:T2"))
    )
    assertEquals(topics.map(ok).map(_.endId), Vector("openalex:T1", "openalex:T2"))
    assertEquals(NeptuneLoadContract.hasTopic(work), Vector.empty)
    val affiliated = NeptuneLoadContract.affiliatedWith(canonicalResearcher).map(ok)
    assertEquals(affiliated.map(r => (r.startId, r.endId)), Vector((R1, "ror:example-institution")))
    assertEquals(NeptuneLoadContract.affiliatedWith(unmergedResearcher), Vector.empty)
  }

  test("Venue, Topic, and Institution nodes") {
    assertEquals(
      ok(NeptuneLoadContract.line(ok(NeptuneLoadContract.venueNode(venue)))),
      "dblp-venue:conf/example,Venue,Example Conference,conference,[]"
    )
    assertEquals(
      ok(NeptuneLoadContract.line(ok(NeptuneLoadContract.topicNode(topic)))),
      "openalex:T10001,Topic,Distributed Systems,"
    )
    assertEquals(
      ok(NeptuneLoadContract.line(ok(NeptuneLoadContract.institutionNode(institution)))),
      "ror:example-institution,Institution,Example Institution,example-institution,US"
    )
  }

  test("row validation: arity, required values, blank strings, non-finite doubles, empty arrays") {
    val row = ok(NeptuneLoadContract.researcherMetricsNode(metrics))
    def errs(r: NeptuneNodeRow) = NeptuneLoadContract.validate(r).map(_.message)
    assert(errs(row.copy(values = row.values.dropRight(1))).exists(_.contains("values for")))
    assert(
      errs(row.copy(values = row.values.updated(0, None))).exists(_.contains("must not be blank"))
    )
    assert(errs(row.copy(values = row.values.updated(1, Some(NeptuneValue.Str(""))))).nonEmpty)
    assert(
      errs(row.copy(values = row.values.updated(7, Some(NeptuneValue.DoubleV(Double.NaN)))))
        .exists(_.contains("finite"))
    )
    assert(errs(row.copy(values = row.values.updated(4, Some(NeptuneValue.IntV(1))))).nonEmpty)
    assert(errs(row.copy(id = "")).nonEmpty)
    val researcher = ok(NeptuneLoadContract.researcherNode(canonicalResearcher))
    assert(
      errs(
        researcher.copy(values = researcher.values.updated(2, Some(NeptuneValue.Str(";"))))
      )
        .exists(_.contains("empty element"))
    )
    val rel = ok(NeptuneLoadContract.hasMetrics(metrics))
    assert(
      NeptuneLoadContract.validate(rel.copy(endId = rel.startId)).exists(_.isInstanceOf[SelfPair])
    )
    // Doubles are written without an exponent and read back exactly.
    Vector(1e-7, 0.99, 2.0, 123456789.125).foreach { d =>
      val text = NeptuneLoadContract.encodeValue(NeptuneValue.DoubleV(d))
      assert(!text.contains("E"), text)
      assertEquals(text.toDouble, d)
    }
  }
