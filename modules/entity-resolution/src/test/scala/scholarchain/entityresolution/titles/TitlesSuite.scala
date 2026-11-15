package scholarchain.entityresolution.titles

import scholarchain.entityresolution.Fixtures.*

class TitlesSuite extends munit.FunSuite:
  import Titles.*

  test("case, trailing period, and punctuation") {
    assertEquals(normalize("Transparency and Translucency."), "transparency and translucency")
    assertEquals(
      normalize("Surface Orientation Histogram (Discrete Version of EGI)."),
      "surface orientation histogram discrete version of egi"
    )
  }

  test("markup tags are removed without a space") {
    assertEquals(normalize("H<sub>2</sub>O Splitting"), "h2o splitting")
    assertEquals(normalize("<i>In vivo</i> Imaging of x<sup>2</sup>"), "in vivo imaging of x2")
    assertEquals(normalize("Fast <tt>grep</tt>."), normalize("Fast grep"))
  }

  test("XML entities are decoded after tag removal") {
    assertEquals(normalize("Fish &amp; Chips &#233;t&#xE9;"), "fish chips ete")
    assertEquals(decodeEntities("&lt;i&gt;"), "<i>")
    assertEquals(decodeEntities("&amp;lt;"), "&lt;")
    assertEquals(normalize("&lt;i&gt;Quoted&lt;/i&gt;"), "i quoted i")
  }

  // m1 (Session B review): J01 passes an entity-decoded title, and `< NP or P >` was stripped.
  test("escaped and decoded angle brackets in titles are text, not markup") {
    assertEquals(normalize("Is P < NP or P > NP?"), "is p np or p np")
    assertEquals(normalize("Is P &lt; NP or P &gt; NP?"), "is p np or p np")
    assertEquals(normalize("P<NP or P>NP"), "p np or p np")
    assertEquals(normalize("x<y and y>z"), "x y and y z")
    assertEquals(normalize("a<b"), "a b")
    assertEquals(normalize("Loops for i<n, j>m"), "loops for i n j m")
    assertEquals(normalize("<<Quoted>> Titles"), "quoted titles")
    assertEquals(normalize("<NP or P>"), "np or p")
    assertEquals(stripMarkup("Is P < NP or P > NP?"), "Is P < NP or P > NP?")
    assertEquals(stripMarkup("A <i and j> B"), "A <i and j> B")
    assertEquals(stripMarkup("A <unknown>B</unknown>"), "A <unknown>B</unknown>")
    assertEquals(stripMarkup("A </i x=\"1\"> B"), "A </i x=\"1\"> B", "end tag with attributes")
  }

  test("real markup elements are still removed, with attributes and namespaces") {
    assertEquals(stripMarkup("H<sub>2</sub>O"), "H2O")
    assertEquals(stripMarkup("<I>Big</I> <br/> <br /> x"), "Big   x")
    assertEquals(stripMarkup("<span class=\"a>b\" id='x'>t</span>"), "t")
    assertEquals(stripMarkup("<jats:italic>in vivo</jats:italic>"), "in vivo")
    assertEquals(
      normalize("<mml:math><mml:mi>O</mml:mi><mml:mo>(</mml:mo><mml:mi>n</mml:mi></mml:math> Sort"),
      "o n sort"
    )
    assertEquals(normalize("P &lt; <i>NP</i>"), "p np")
  }

  test("hyphen variants of a compound word agree") {
    assertEquals(normalize("Real-Time Systems"), normalize("Realtime Systems"))
  }

  test("diacritics and Turkish locale in titles") {
    assertEquals(normalize("Über Gödel"), "uber godel")
    val t = "INTEGRATION OF IDENTIFIERS"
    assertEquals(localeVariants(t).map(normalize).distinct, Vector("integration of identifiers"))
  }

  test("prefix tokens skip stop words") {
    assertEquals(
      prefixTokens("The Art of Computer Programming.", 4),
      Some(Vector("art", "computer", "programming"))
    )
    assertEquals(
      prefixTokens("Transparency and Translucency.", 2),
      Some(Vector("transparency", "translucency"))
    )
    assertEquals(prefixTokens("Of The", 4), Some(Vector("of", "the")))
    assertEquals(prefixTokens("...", 4), None)
  }

  test("venue normalization and keys") {
    assertEquals(
      normalizeVenue("Computer Vision, A Reference Guide"),
      Some("computer vision a reference guide")
    )
    assertEquals(
      venueKey("Computer Vision, A Reference Guide", 3),
      Some("computer_vision_reference")
    )
    assertEquals(normalizeVenue(" - "), None)
  }
