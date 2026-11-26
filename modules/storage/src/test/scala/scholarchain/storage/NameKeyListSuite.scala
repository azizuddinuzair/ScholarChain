package scholarchain.storage

import java.nio.file.Files

import scholarchain.core.ids.NameKey
import scholarchain.core.storage.*
import scholarchain.storage.graph.*

/** Window repair 05 (R1, R2, R5), storage side: neptune-load-v2 load files carry openCypher scalar
  * header types only, `Researcher.nameKeys` is one `;`-joined String (core `NameKey.encodeList` /
  * `decodeList`), and template T2 matches one whole element of it exactly, on the local backend,
  * the Neptune fake, and in the openCypher text.
  */
class NameKeyListSuite extends munit.FunSuite:
  import LocalGraphFixtures.*

  private def ok[A](e: Either[String, A]): A = e.fold(m => fail(m), identity)

  private val SystemColumns = Set(":ID", ":LABEL", ":START_ID", ":END_ID", ":TYPE")

  private def assertScalarHeader(where: String, header: Vector[String]): Unit =
    assert(!header.exists(_.contains("[]")), s"$where: $header")
    header.filterNot(SystemColumns).foreach { h =>
      val (_, tpe) = GraphValues.parseHeader(h).fold(e => fail(s"$where: $e"), identity)
      assert(NeptuneLoadContract.OpenCypherScalarTypes.contains(tpe.csvName), s"$where: $h")
    }

  // ---- R2 / R5 (a): header test ------------------------------------------------------------------

  test("every header the storage side reads is openCypher-scalar: no '[]', scalar types only") {
    NeptuneLabel.values.foreach(l =>
      assertScalarHeader(l.toString, NeptuneLoadContract.nodeHeader(l))
    )
    NeptuneRelType.values.foreach(t =>
      assertScalarHeader(t.toString, NeptuneLoadContract.relHeader(t))
    )
    // The first line of every fixture file both backends load.
    (PhaseSixGraph.files(Fixtures.GraphRunId) ++ diamond(Fixtures.GraphRunId)).foreach {
      (path, text) =>
        val header = ok(Rfc4180.parse(text.linesIterator.next())).head
        assertScalarHeader(path, header)
    }
    assert(
      NeptuneLoadContract.nodeHeader(NeptuneLabel.Researcher).contains("nameKeys:String"),
      NeptuneLoadContract.nodeHeaderLine(NeptuneLabel.Researcher)
    )
    // The storage header parser knows no array type at all.
    assert(GraphValues.parseHeader("nameKeys:String[]").isLeft)
    assert(NeptuneType.values.forall(t => !t.csvName.contains("[]")))
  }

  test("refused by the local backend: a neptune-load-v1 Researcher header and a v1 manifest") {
    val v1Header = diamond(Fixtures.GraphRunId).map { (p, t) =>
      if p.contains("Researcher") then p -> t.replaceFirst("nameKeys:String,", "nameKeys:String[],")
      else p -> t
    }
    assert(v1Header.exists(_._2.contains("nameKeys:String[]")))
    val root1 = Files.createTempDirectory("namekeys-v1-header")
    writeRun(root1, Fixtures.GraphRunId, v1Header)
    LocalGraphStore.load(root1, Fixtures.GraphRunId, Fixtures.storage.neptune, None) match
      case Right(_) => fail("a String[] header was accepted")
      case Left(m)  => assert(m.contains("header"), m)

    val root2 = Files.createTempDirectory("namekeys-v1-manifest")
    writeRun(root2, Fixtures.GraphRunId, diamond(Fixtures.GraphRunId))
    val manifest = root2.resolve(s"run=${Fixtures.GraphHex}").resolve("load-files-manifest.json")
    val json = Files.readString(manifest)
    assert(json.contains(StorageContractVersions.NeptuneLoad), json)
    Files.writeString(
      manifest,
      json.replace(StorageContractVersions.NeptuneLoad, "neptune-load-v1")
    )
    assert(LocalGraphStore.load(root2, Fixtures.GraphRunId, Fixtures.storage.neptune, None).isLeft)
  }

  // ---- R5 (b): delimited encoding round trip through the storage parser -------------------------

  test("round trip: encodeList -> load-file line -> RFC 4180 -> storage parser -> decodeList") {
    val lists = Vector(
      Vector("dan dee"),
      Vector("j carberry", "josiah carberry"),
      Vector("an", "ann", "ann lee", "lee"),
      Vector("zoe", "ze", "zoe 2")
    )
    val cols = NeptuneLoadContract.nodeColumns(NeptuneLabel.Researcher)
    val nkIdx = cols.indexWhere(_.name == "nameKeys")
    lists.foreach { keys =>
      val stored = NameKey.encodeList(keys).fold(e => fail(e), identity)
      assertEquals(stored.count(_ == ';'), keys.size - 1)
      val row = NeptuneNodeRow(
        NeptuneLabel.Researcher,
        did("S"),
        cols.map(c =>
          c.name match
            case "nameKeys"           => Some(NeptuneValue.Str(stored))
            case "displayName"        => Some(NeptuneValue.Str("x"))
            case "dblpPersonNames"    => Some(NeptuneValue.Str("[\"x\"]"))
            case "externalIds"        => Some(NeptuneValue.Str("[]"))
            case "identityConfidence" => Some(NeptuneValue.DoubleV(1.0))
            case "mergeStatus"        => Some(NeptuneValue.Str("UNMERGED"))
            case "identityStatus"     => Some(NeptuneValue.Str("ACCEPTED"))
            case "graphRunId"         => Some(NeptuneValue.Str(Fixtures.GraphRunId))
            case _                    => None
        )
      )
      val line = NeptuneLoadContract.line(row).fold(es => fail(es.mkString), identity)
      val fields = ok(Rfc4180.parse(line.stripSuffix("\n"))).head
      val parsed = ok(GraphValues.fromCsv(cols(nkIdx).tpe, fields(nkIdx + 2)))
      assertEquals(parsed, Some(NeptuneValue.Str(stored)))
      val node = GraphNode(did("S"), "Researcher", Map("nameKeys" -> parsed.get))
      assertEquals(node.nameKeys, keys)
      assertEquals(NameKeyList.decode(stored), Some(keys))
    }
    // Malformed stored strings never decode into keys.
    Vector(";a", "a;", "a;;b", ";", "").foreach(bad => assertEquals(NameKeyList.decode(bad), None))
  }

  // ---- R5 (c): T2 exact delimited match ----------------------------------------------------------

  /** Stored lists with keys that are prefixes, suffixes, and substrings of one another. */
  private val Stored = Map(
    "S" -> "ann lee;dia s",
    "A" -> "ann",
    "B" -> "lee",
    "C" -> "an;bo lee;dia c",
    "D" -> "nn le"
  )
  private val files = diamond(Fixtures.GraphRunId, Stored)
  private lazy val local = LocalGraphFixtures.local(files)
  private lazy val fake = LocalGraphFixtures.fake(files)

  private val Expected = Vector(
    "ann lee" -> Vector("S"),
    "dia s" -> Vector("S"),
    "ann" -> Vector("A"),
    "lee" -> Vector("B"),
    "an" -> Vector("C"),
    "bo lee" -> Vector("C"),
    "dia c" -> Vector("C"),
    "nn le" -> Vector("D"),
    "dia" -> Vector.empty,
    "le" -> Vector.empty,
    "bo" -> Vector.empty,
    "ann lee dia s" -> Vector.empty,
    "dia t" -> Vector("T")
  )

  test("T2 exact match on the local backend and the Neptune fake: no prefix/suffix/substring hit") {
    Seq("local" -> (local: GraphStore), "fake" -> (fake: GraphStore)).foreach { (name, g) =>
      Expected.foreach { (key, labels) =>
        val got = ok(g.researchersByNameKey(key, 50)).map(_.id)
        assertEquals(got, labels.map(did).sorted, s"$name: $key")
      }
    }
  }

  test("the stored nameKeys property stays the stored Str; GraphNode.nameKeys decodes it") {
    Seq("local" -> (local: GraphStore), "fake" -> (fake: GraphStore)).foreach { (name, g) =>
      val s = ok(g.researcherById(did("S"))).getOrElse(fail(s"$name: S missing"))
      assertEquals(s.properties.get("nameKeys"), Some(NeptuneValue.Str("ann lee;dia s")), name)
      assertEquals(s.nameKeys, Vector("ann lee", "dia s"), name)
      val c = ok(g.researcherById(did("C"))).getOrElse(fail(s"$name: C missing"))
      assertEquals(c.nameKeys, Vector("an", "bo lee", "dia c"), name)
    }
  }

  test("the local backend refuses a malformed stored name-key list") {
    val bad = files.map { (p, t) =>
      if p.contains("Researcher") then p -> t.replace("ann lee;dia s", "ann lee;;dia s") else p -> t
    }
    assert(bad.exists(_._2.contains("ann lee;;dia s")))
    val root = Files.createTempDirectory("namekeys-malformed")
    writeRun(root, Fixtures.GraphRunId, bad)
    LocalGraphStore.load(root, Fixtures.GraphRunId, Fixtures.storage.neptune, None) match
      case Right(_) => fail("a malformed nameKeys list was accepted")
      case Left(m)  => assert(m.contains("nameKeys"), m)
  }

  test("T2 openCypher text: exact delimited match on parameters only, never IN or interpolation") {
    val text = GraphTemplates.CypherTexts(TemplateId.T2_RESEARCHERS_BY_NAME_KEY)
    assert(!text.contains(" IN r.nameKeys"), text)
    Seq(
      "r.nameKeys = $nameKey",
      "r.nameKeys STARTS WITH $nameKeyPrefix",
      "r.nameKeys ENDS WITH $nameKeySuffix",
      "r.nameKeys CONTAINS $nameKeyInfix",
      "LIMIT $limit"
    ).foreach(part => assert(text.contains(part), s"missing '$part' in $text"))
    assert(!text.contains(";"), text)
    val q = ok(GraphTemplates(Fixtures.storage.neptune).researchersByNameKey("ann lee", 7))
    assertEquals(q.text, text)
    assertEquals(
      q.parameters,
      ujson.Obj(
        "nameKey" -> "ann lee",
        "nameKeyPrefix" -> "ann lee;",
        "nameKeySuffix" -> ";ann lee",
        "nameKeyInfix" -> ";ann lee;",
        "limit" -> 7
      )
    )
    // A key that is not a normalized name key never reaches a query (so ';' never does either).
    assert(GraphTemplates(Fixtures.storage.neptune).researchersByNameKey("ann;lee", 7).isLeft)
  }

  test("the T2 rule equals list membership of the decoded keys, for every small list and key") {
    val alphabet = Vector("a", "b", "ab", "ba", "a b", "aa", "b a")
    val lists = (1 to 3).flatMap(n => alphabet.combinations(n).map(_.sorted))
    val queries = alphabet :+ "a b a"
    lists.foreach { keys =>
      val stored = NameKey.encodeList(keys).fold(e => fail(e), identity)
      queries.foreach { k =>
        assertEquals(NameKeyList.containsExact(stored, k), keys.contains(k), s"$stored / $k")
      }
    }
    assert(!NameKeyList.containsExact("ann lee", ""))
  }
