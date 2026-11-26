package scholarchain.rag.runtime

import scholarchain.core.ids.NameKey
import scholarchain.core.storage.{NeptuneLabel, NeptuneLoadContract, NeptuneValue}
import scholarchain.rag.RagFixtures.rid
import scholarchain.rag.runtime.retrieval.ValueText
import scholarchain.storage.graph.GraphNode

import GraphFixture.*

/** Canonical evidence text of stored graph values under neptune-load-v2 (repair 05): no array
  * values, and `Researcher.nameKeys` is one `;`-joined string that renders exactly as stored, the
  * same text the neptune-load-v1 array rendering (`xs.mkString(";")`) produced.
  */
class ValueTextSuite extends munit.FunSuite:
  private val keys = Vector("j carberry", "josiah carberry")
  // The text neptune-load-v1 evidence showed for the array value Vector("j carberry", ...).
  private val v1Rendering = "j carberry;josiah carberry"

  test("a multi-key nameKeys value renders exactly as the v1 array rendering and round-trips") {
    val stored = NameKey.encodeList(keys).toOption.get
    assertEquals(stored, v1Rendering)
    assertEquals(ValueText.of(NeptuneValue.Str(stored)), v1Rendering)
    assertEquals(NameKey.decodeList(ValueText.of(NeptuneValue.Str(stored))), Right(keys))
  }

  test("node fields keep nameKeys verbatim (no splitting, quoting, or re-joining)") {
    val node = GraphNode(
      rid("Josiah Carberry"),
      "Researcher",
      Map(
        "displayName" -> NeptuneValue.Str("Josiah Carberry"),
        "nameKeys" -> NeptuneValue.Str(v1Rendering),
        "identityConfidence" -> NeptuneValue.DoubleV(1.0)
      )
    )
    val f = ValueText.fields(node)
    assertEquals(f.get("nameKeys"), Some(v1Rendering))
    assertEquals(f.get("identityConfidence"), Some("1"))
  }

  test("the fixture's Researcher header is openCypher-scalar and nameKeys loads as a String") {
    val header = NeptuneLoadContract.nodeHeader(NeptuneLabel.Researcher)
    assert(header.contains("nameKeys:String"), header)
    assert(!header.exists(_.contains("[]")), header)
    val ada = GraphFixture.graph().researcherById(Ada).toOption.flatten.get
    assertEquals(ada.properties.get("nameKeys"), Some(NeptuneValue.Str("ada lovelace")))
    assertEquals(ValueText.fields(ada).get("nameKeys"), Some("ada lovelace"))
  }
